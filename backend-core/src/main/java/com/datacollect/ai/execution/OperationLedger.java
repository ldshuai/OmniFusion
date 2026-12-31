package com.datacollect.ai.execution;

import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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

    @Transactional
    public ClaimResult claim(Long ownerId, UUID runId, UUID stepId, String actionKey,
                             String tool, String targetRef, Map<String, Object> input, UUID basisMessageId) {
        UUID planId = lockDispatchTarget(ownerId, runId, stepId, tool);
        if (basisMessageId == null || !basisMessageId.equals(findBasisMessageId(runId)))
            throw new BusinessException(409,"原始消息已失效");
        if (stepId != null && !("step:" + stepId).equals(actionKey))
            throw new BusinessException(409, "步骤动作标识已失效");
        if (stepId != null && jdbc.queryForList(
                "SELECT id FROM ai_operation WHERE owner_id=? AND action_key=?", ownerId, actionKey).isEmpty())
            resolveStep(runId, ownerId, tool, stepId);
        String digest = digestInput(tool, targetRef, input);
        UUID newId = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO ai_operation (id, owner_id, run_id, step_id, action_key, tool, target_ref, input_digest, basis_message_id, state, receipt) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'pending', jsonb_build_object('reserved',true)) " +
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
        if (acquired && stepId != null) PlanStateTransitions.refresh(jdbc, planId);
        return new ClaimResult(opId, acquired, String.valueOf(row.get("state")), String.valueOf(row.get("receipt")));
    }

    private UUID lockDispatchTarget(Long owner, UUID runId, UUID stepId, String tool) {
        var rows = jdbc.queryForList("SELECT plan_id,conversation_id FROM ai_run WHERE id=?", runId);
        if (rows.isEmpty()) throw new BusinessException(409, "运行已失效");
        UUID plan = (UUID) rows.get(0).get("plan_id");
        UUID conversation = (UUID) rows.get(0).get("conversation_id");
        UUID source = plan == null ? conversation : PlanStateTransitions.lockPlan(jdbc, plan, owner);
        PlanStateTransitions.lockConversations(jdbc, owner, source, conversation);
        if (jdbc.queryForList("""
            SELECT id FROM ai_run WHERE id=? AND conversation_id=? AND state='running'
            AND plan_id IS NOT DISTINCT FROM ? FOR UPDATE
            """, runId, conversation, plan).isEmpty()) throw new BusinessException(409, "运行或计划绑定已失效");
        if (stepId == null) {
            if (plan != null) throw new BusinessException(409, "请按照计划步骤执行");
        } else if (jdbc.queryForList("""
                SELECT s.id FROM ai_step s JOIN ai_plan p ON p.id=s.plan_id
                WHERE s.id=? AND p.id=? AND p.state IN ('planned','running') AND s.intent->>'tool'=?
                FOR UPDATE OF s
                """, stepId, plan, tool).isEmpty()) throw new BusinessException(409, "计划或步骤已失效");
        return plan;
    }

    /** 原子跨过派发边界，此后只能按已提交或结果未知处理，不得重新领取。 */
    @Transactional
    public void beginDispatch(Long owner, UUID runId, UUID stepId, String tool, UUID operation) {
        lockDispatchTarget(owner, runId, stepId, tool);
        if (jdbc.update("""
                UPDATE ai_operation SET receipt='{}',updated_at=now()
                WHERE id=? AND run_id=? AND owner_id=? AND tool=? AND step_id IS NOT DISTINCT FROM ?
                  AND state='pending' AND receipt @> '{"reserved":true}'
                  AND (step_id IS NULL OR EXISTS (SELECT 1 FROM ai_step s WHERE s.id=step_id AND s.state='running'))
                """, operation, runId, owner, tool, stepId) != 1)
            throw new BusinessException(409, "领取已失效，禁止派发");
    }

    @Transactional
    public void markOutcome(UUID operationId, String state, Map<String, Object> receipt) {
        complete(operationId, state, receipt, null, null, false);
    }

    @Transactional
    public void complete(UUID operationId, String state, Map<String,Object> receipt, String ref,
                         Map<String,Object> error, boolean reconciliation) {
        var target = lockOutcomeTarget(operationId);
        if (target == null) return;
        UUID plan=target.plan();
        UUID step=target.step();
        String json;
        try {
            json = objectMapper.writeValueAsString(receipt == null ? Map.of() : receipt);
        } catch (Exception e) {
            throw new IllegalStateException("无法序列化操作回执",e);
        }
        int changed = jdbc.update("""
                UPDATE ai_operation SET state=?, receipt=CASE WHEN ? THEN receipt ||
                    CASE WHEN receipt->'data' IS NULL THEN CAST(? AS jsonb) ELSE CAST(? AS jsonb)-'data' END
                    ELSE CAST(? AS jsonb) END, updated_at=now()
                WHERE id=? AND state IN ('pending','accepted','unknown')
                """, state, reconciliation, json, json, json, operationId);
        if (changed == 0) {
            // A short-lived stream can finish before its original start acknowledgment arrives.
            if (!reconciliation && "accepted".equals(state) && jdbc.update("""
                    UPDATE ai_operation SET receipt=(receipt-'data') || ?::jsonb, updated_at=now()
                    WHERE id=? AND tool='realtime_start' AND receipt->>'reconciled'='true'
                      AND receipt->>'executionId'=(?::jsonb#>>'{data,executionId}')
                      AND receipt#>>'{data,result}' IS NULL
                    """, json,operationId,json)==1) return;
            org.slf4j.LoggerFactory.getLogger(OperationLedger.class).warn(
                    "忽略已结束操作的迟到回执 operation={} state={}", operationId, state);
            return;
        }
        if (step != null) writeStepOutcome(step, state, ref, error);
        PlanStateTransitions.refresh(jdbc, plan);
    }

    public List<Map<String, Object>> listUnknownOperations(int limit) {
        return jdbc.queryForList(
                "SELECT id, owner_id, run_id, step_id, action_key, tool, target_ref, receipt, updated_at " +
                "FROM ai_operation WHERE state IN ('unknown','accepted') AND step_id IS NULL AND COALESCE(receipt->>'instanceRef',receipt#>>'{data,instanceRef}') IS NOT NULL ORDER BY updated_at ASC LIMIT ?",
                Math.min(100, Math.max(1, limit))
        );
    }

    private record OutcomeTarget(UUID plan, UUID step) {}

    private OutcomeTarget lockOutcomeTarget(UUID operation) {
        var rows = jdbc.queryForList("""
                SELECT o.step_id,r.plan_id FROM ai_operation o LEFT JOIN ai_run r ON r.id=o.run_id WHERE o.id=?
                """,operation);
        if (rows.isEmpty()) return null;
        UUID step = (UUID) rows.get(0).get("step_id");
        UUID plan = step == null ? (UUID) rows.get(0).get("plan_id") : lockStep(step);
        if (step == null && plan != null)
            jdbc.queryForList("SELECT id FROM ai_plan WHERE id=? FOR UPDATE",plan);
        return new OutcomeTarget(plan,step);
    }

    @Transactional
    public boolean expirePending(UUID operation) {
        var target=lockOutcomeTarget(operation);
        if (target==null) return false;
        // Expire only the exact stale claim. A concurrent beginDispatch renews updated_at.
        var states=jdbc.queryForList("""
                UPDATE ai_operation SET
                    state=CASE WHEN receipt @> '{"reserved":true}' THEN 'cancelled' ELSE 'unknown' END,
                    receipt=CASE WHEN receipt @> '{"reserved":true}' THEN '{"dispatched":false}' ELSE receipt END,
                    updated_at=now()
                WHERE id=? AND state='pending' AND updated_at<now()-interval '2 minutes'
                RETURNING state
                """,String.class,operation);
        if (states.isEmpty()) return false;
        String state=states.get(0);
        if (target.step()!=null) writeStepOutcome(target.step(),state,null,
                Map.of("safeMessage","cancelled".equals(state) ? "领取超时，未提交业务操作" : "已提交操作的结果待核实"));
        PlanStateTransitions.refresh(jdbc,target.plan());
        return true;
    }

    public UUID findBasisMessageId(UUID runId) {
        return jdbc.queryForList("""
                SELECT COALESCE(p.basis_message_id,r.basis_message_id) FROM ai_run r
                LEFT JOIN ai_plan p ON p.id=r.plan_id WHERE r.id=? AND r.state='running'
                """, UUID.class, runId).stream().filter(Objects::nonNull).findFirst().orElse(null);
    }

    public UUID resolveStep(UUID run, Long owner, String tool, UUID requested) {
        var plans = jdbc.queryForList("""
            SELECT r.plan_id FROM ai_run r JOIN ai_conversation c ON c.id=r.conversation_id
            WHERE r.id=? AND r.state='running' AND c.owner_id=? AND c.deleted_at IS NULL
            """, run,owner);
        if (plans.isEmpty()) throw new BusinessException(403,"运行已结束");
        if (plans.get(0).get("plan_id")==null) {
            if (requested!=null) throw new BusinessException(409,"步骤未绑定到当前运行");
            return null;
        }
        List<UUID> ids = jdbc.queryForList("""
            SELECT s.id FROM ai_step s JOIN ai_plan p ON p.id=s.plan_id
            WHERE p.id=? AND p.owner_id=? AND p.state IN ('planned','running')
              AND s.intent->>'tool'=? AND
            """ + PlanStateTransitions.CLAIMABLE, UUID.class, plans.get(0).get("plan_id"),owner,tool);
        if (requested!=null && ids.contains(requested)) return requested;
        if (requested==null && ids.size()==1) return ids.get(0);
        throw new BusinessException(409,"计划已终止、依赖未完成或步骤不唯一，请核对计划回执");
    }

    @Transactional
    public void bindStepOutcome(UUID stepId, String state, String instanceRef, Map<String, Object> error) {
        if (stepId==null) return;
        UUID plan = lockStep(stepId);
        if (writeStepOutcome(stepId, state, instanceRef, error)) PlanStateTransitions.refresh(jdbc, plan);
    }

    private UUID lockStep(UUID stepId) {
        UUID plan = jdbc.queryForObject("""
                SELECT p.id FROM ai_plan p JOIN ai_step s ON p.id=s.plan_id WHERE s.id=? FOR UPDATE OF p
                """, UUID.class, stepId);
        jdbc.queryForObject("SELECT id FROM ai_step WHERE id=? FOR UPDATE", UUID.class, stepId);
        return plan;
    }

    private boolean writeStepOutcome(UUID stepId, String state, String instanceRef, Map<String,Object> error) {
        String errJson;
        try { errJson=error==null ? null : objectMapper.writeValueAsString(error); }
        catch (Exception e) { throw new IllegalArgumentException("无法序列化步骤结果",e); }
        int n=jdbc.update("""
            UPDATE ai_step SET state=?, instance_ref=COALESCE(?,instance_ref),
              last_error=CAST(? AS jsonb),updated_at=now()
            WHERE id=? AND state IN ('running','accepted','unknown')
            """,state,instanceRef,errJson,stepId);
        return n != 0;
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
