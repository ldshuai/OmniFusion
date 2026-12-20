package com.datacollect.ai.execution;

import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * 幂等操作账本（P06）。
 * 使用 INSERT ... ON CONFLICT DO NOTHING 抢占 action_key；同键异摘要返回 409。
 */
@Service
public class OperationLedger {

    public record ClaimResult(UUID operationId, boolean acquired, String state, String receiptJson) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public OperationLedger(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    @org.springframework.transaction.annotation.Transactional
    public ClaimResult claim(Long ownerId, UUID runId, UUID stepId, String actionKey,
                             String tool, String targetRef, Map<String, Object> input, UUID basisMessageId) {
        var active = jdbc.queryForList("""
            SELECT r.id FROM ai_run r JOIN ai_conversation c ON c.id=r.conversation_id
            WHERE r.id=? AND c.owner_id=? AND r.state='running' AND c.deleted_at IS NULL FOR UPDATE OF r
            """,runId,ownerId);
        if (active.isEmpty() || basisMessageId==null) throw new BusinessException(409,"运行或原始消息已失效");
        String digest = digestInput(tool, targetRef, input);
        UUID newId = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO ai_operation (id, owner_id, run_id, step_id, action_key, tool, target_ref, input_digest, basis_message_id, state, receipt) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'pending', '{}'::jsonb) " +
                "ON CONFLICT (owner_id, action_key) DO NOTHING",
                newId, ownerId, runId, stepId, actionKey, tool, targetRef, digest, basisMessageId
        );

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT id, input_digest, state, receipt FROM ai_operation WHERE owner_id = ? AND action_key = ?",
                ownerId, actionKey
        );
        UUID opId = (UUID) row.get("id");
        String existingDigest = String.valueOf(row.get("input_digest"));
        if (!digest.equals(existingDigest)) {
            throw new BusinessException(409, "同一 action_key 绑定了不同的操作参数，禁止覆盖执行");
        }
        boolean acquired = opId.equals(newId);
        if (acquired && stepId!=null && jdbc.update("""
            UPDATE ai_step s SET state='running',updated_at=now()
              FROM ai_plan p JOIN ai_run r ON r.plan_id=p.id
             WHERE r.id=? AND s.id=? AND s.plan_id=p.id AND p.owner_id=?
               AND p.state IN ('planned','running') AND s.intent->>'tool'=? AND s.state='pending'
            """,runId,stepId,ownerId,tool)!=1) throw new BusinessException(409,"步骤已执行或已取消");
        return new ClaimResult(opId, acquired, String.valueOf(row.get("state")), String.valueOf(row.get("receipt")));
    }

    public void markOutcome(UUID operationId, String state, Map<String, Object> receipt) {
        String json;
        try {
            json = objectMapper.writeValueAsString(receipt == null ? Map.of() : receipt);
        } catch (Exception e) {
            throw new IllegalStateException("无法序列化操作回执",e);
        }
        jdbc.update(
                "UPDATE ai_operation SET state = ?, receipt = CAST(? AS JSONB), updated_at = NOW() WHERE id = ? AND state IN ('pending','accepted','unknown')",
                state, json, operationId
        );
    }

    public List<Map<String, Object>> listUnknownOperations(int limit) {
        return jdbc.queryForList(
                "SELECT id, owner_id, run_id, step_id, action_key, tool, target_ref, receipt, updated_at " +
                "FROM ai_operation WHERE state IN ('unknown','accepted') AND step_id IS NULL AND COALESCE(receipt->>'instanceRef',receipt#>>'{data,instanceRef}') IS NOT NULL ORDER BY updated_at ASC LIMIT ?",
                Math.min(100, Math.max(1, limit))
        );
    }

    public int markStalePendingAsUnknown(int staleSeconds) {
        int sec = Math.max(30, staleSeconds);
        return jdbc.update(
                "UPDATE ai_operation SET state = 'unknown', updated_at = NOW() " +
                "WHERE state = 'pending' AND updated_at < NOW() - (? * INTERVAL '1 second')",
                sec
        );
    }

    public UUID findBasisMessageId(UUID runId) {
        return jdbc.queryForObject("""
                SELECT COALESCE(p.basis_message_id,r.basis_message_id) FROM ai_run r
                LEFT JOIN ai_plan p ON p.id=r.plan_id WHERE r.id=? AND r.state='running'
                """, UUID.class, runId);
    }

    public UUID resolveStep(UUID run, Long owner, String tool, UUID requested) {
        var plans = jdbc.queryForList("""
            SELECT r.plan_id FROM ai_run r JOIN ai_conversation c ON c.id=r.conversation_id
            WHERE r.id=? AND r.state='running' AND c.owner_id=? AND c.deleted_at IS NULL
            """, run,owner);
        if (plans.isEmpty()) throw new BusinessException(403,"运行已结束");
        if (plans.get(0).get("plan_id")==null || tool.equals("plan_cancel")) {
            if (requested!=null) throw new BusinessException(409,"步骤未绑定到当前运行");
            return null;
        }
        List<UUID> ids = jdbc.queryForList("""
            SELECT s.id FROM ai_step s JOIN ai_plan p ON p.id=s.plan_id
            WHERE p.id=? AND p.owner_id=? AND p.state IN ('planned','running')
              AND s.intent->>'tool'=? AND s.state='pending'
              AND NOT EXISTS (SELECT 1 FROM jsonb_array_elements_text(s.depends_on) dep(key)
                WHERE NOT EXISTS (SELECT 1 FROM ai_step d WHERE d.plan_id=p.id
                    AND d.step_key=dep.key AND d.state='succeeded'))
            """,UUID.class, plans.get(0).get("plan_id"),owner,tool);
        if (requested!=null && ids.contains(requested)) return requested;
        if (requested==null && ids.size()==1) return ids.get(0);
        throw new BusinessException(409,"计划已终止、依赖未完成或步骤不唯一，请核对计划回执");
    }

    @org.springframework.transaction.annotation.Transactional
    public void bindStepOutcome(UUID stepId, String state, String instanceRef, Map<String, Object> error) {
        if (stepId==null) return;
        String errJson;
        try { errJson=error==null ? null : objectMapper.writeValueAsString(error); }
        catch (Exception e) { throw new IllegalArgumentException("无法序列化步骤结果",e); }
        int n=jdbc.update("""
            UPDATE ai_step SET state=?, instance_ref=COALESCE(?,instance_ref),
              last_error=CAST(? AS jsonb),updated_at=now()
            WHERE id=? AND state IN ('running','accepted','unknown')
            """,state,instanceRef,errJson,stepId);
        if(n==0) return;
        jdbc.update("""
            UPDATE ai_plan p SET state=CASE
              WHEN EXISTS(SELECT 1 FROM ai_step s WHERE s.plan_id=p.id AND s.state='failed') THEN 'failed'
              WHEN NOT EXISTS(SELECT 1 FROM ai_step s WHERE s.plan_id=p.id AND s.state<>'succeeded') THEN 'succeeded'
              ELSE 'running' END, updated_at=now()
            WHERE p.id=(SELECT plan_id FROM ai_step WHERE id=?) AND p.state<>'cancelled'
            """,stepId);
    }

    public String computeShortDigest(Object input) {
        try {
            String raw = objectMapper.writer().with(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValueAsString(input == null ? Map.of() : input);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] bytes = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < bytes.length; i++) sb.append(String.format("%02x", bytes[i]));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("无法计算操作摘要",e);
        }
    }

    private String digestInput(String tool, String targetRef, Map<String, Object> input) {
        try {
            String raw = tool + "|" + String.valueOf(targetRef) + "|" + objectMapper.writer().with(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValueAsString(input == null ? Map.of() : new TreeMap<>(input));
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] bytes = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : bytes) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compute operation digest", e);
        }
    }
}
