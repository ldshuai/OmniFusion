package com.datacollect.ai.execution;

import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * 复杂任务计划与跨会话恢复服务（P06: M214-M218）。
 * 强校验步骤依赖 DAG 无环、禁止改写已完成步骤、支持取消未开始步骤与跨会话继续。
 */
@Service
public class PlanService {

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public PlanService(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public Map<String,Object> createForRun(UUID runId, Long owner, UUID conversation, String goal, List<Map<String,Object>> steps) {
        if (steps == null || steps.isEmpty()) throw new BusinessException(400, "计划缺少执行步骤");
        for (var step : steps) {
            if (!(step.get("intent") instanceof Map<?,?> intent) || !(intent.get("tool") instanceof String tool) || tool.isBlank())
                throw new BusinessException(400,"每个执行步骤必须指定 intent.tool");
        }
        var plan = createPlan(owner, conversation, goal, steps);
        UUID id = UUID.fromString(plan.get("id").toString());
        if (jdbc.update("""
            UPDATE ai_run SET plan_id=? WHERE id=? AND conversation_id=? AND state='running' AND plan_id IS NULL
            """, id, runId, conversation) != 1) throw new BusinessException(409,"运行已结束或已绑定计划");
        jdbc.update("UPDATE ai_plan SET basis_message_id=(SELECT basis_message_id FROM ai_run WHERE id=?) WHERE id=?",runId,id);
        return plan;
    }

    @Transactional
    public Map<String, Object> createPlan(Long ownerId, UUID conversationId, String goal, List<Map<String, Object>> steps) {
        if (goal == null || goal.isBlank()) {
            throw new BusinessException(400, "计划目标不能为空");
        }
        List<Map<String, Object>> safeSteps = steps == null ? List.of() : steps;
        validateAcyclic(safeSteps);

        UUID planId = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO ai_plan (id, conversation_id, owner_id, goal, revision, state) VALUES (?, ?, ?, ?, 1, 'planned')",
                planId, conversationId, ownerId, goal.trim()
        );
        for (Map<String, Object> s : safeSteps) {
            String key = String.valueOf(s.getOrDefault("stepKey", s.getOrDefault("key", "")));
            if (key.isBlank()) throw new BusinessException(400, "步骤缺少 stepKey");
            String deps = toJson(s.getOrDefault("dependsOn", List.of()));
            String intent = toJson(s.getOrDefault("intent", Map.of()));
            jdbc.update(
                    "INSERT INTO ai_step (id, plan_id, step_key, depends_on, intent, state) VALUES (?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB), 'pending')",
                    UUID.randomUUID(), planId, key, deps, intent
            );
        }
        return getPlan(ownerId, planId);
    }

    public Map<String, Object> getPlan(Long ownerId, UUID planId) {
        List<Map<String, Object>> plans = jdbc.queryForList(
                "SELECT id, conversation_id, owner_id, goal, revision, state, created_at, updated_at " +
                "FROM ai_plan WHERE id = ? AND owner_id = ?",
                planId, ownerId
        );
        if (plans.isEmpty()) throw new BusinessException(404, "计划不存在或无权访问");
        Map<String, Object> p = plans.get(0);
        List<Map<String, Object>> steps = jdbc.queryForList(
                "SELECT s.id, s.step_key, s.depends_on, s.intent, s.state, s.instance_ref, s.last_error, s.updated_at, " +
                "  (SELECT o.id FROM ai_operation o WHERE o.step_id = s.id ORDER BY o.updated_at DESC LIMIT 1) AS op_id, " +
                "  (SELECT o.state FROM ai_operation o WHERE o.step_id = s.id ORDER BY o.updated_at DESC LIMIT 1) AS op_state, " +
                "  (SELECT o.receipt FROM ai_operation o WHERE o.step_id = s.id ORDER BY o.updated_at DESC LIMIT 1) AS op_receipt " +
                "FROM ai_step s WHERE s.plan_id = ? ORDER BY s.created_at ASC, s.step_key ASC",
                planId
        );
        List<Map<String, Object>> stepViews = new ArrayList<>();
        for (Map<String, Object> s : steps) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("id", String.valueOf(s.get("id")));
            v.put("stepKey", s.get("step_key"));
            v.put("dependsOn", parseList(s.get("depends_on")));
            v.put("intent", parseMap(s.get("intent")));
            v.put("state", s.get("state"));
            v.put("instanceRef", s.get("instance_ref"));
            v.put("operationId", s.get("op_id") == null ? null : String.valueOf(s.get("op_id")));
            v.put("operationState", s.get("op_state"));
            v.put("resultSummary", parseMap(s.get("op_receipt")));
            v.put("lastError", parseMap(s.get("last_error")));
            stepViews.add(v);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", String.valueOf(p.get("id")));
        out.put("conversationId", String.valueOf(p.get("conversation_id")));
        out.put("goal", p.get("goal"));
        out.put("revision", p.get("revision"));
        out.put("state", p.get("state"));
        out.put("steps", stepViews);
        return out;
    }

    @Transactional
    public Map<String, Object> updatePendingSteps(Long ownerId, UUID planId, long expectedRevision, List<Map<String, Object>> updates) {
        Map<String, Object> current = getPlan(ownerId, planId);
        if ("cancelled".equals(current.get("state"))) {
            throw new BusinessException(409, "计划已取消，禁止修改步骤");
        }
        long rev = ((Number) current.get("revision")).longValue();
        if (rev != expectedRevision) {
            throw new BusinessException(409, "计划版本已变化，请重读后调整");
        }
        for (Map<String, Object> u : (updates == null ? List.<Map<String, Object>>of() : updates)) {
            String key = String.valueOf(u.getOrDefault("stepKey", "")).trim();
            if (key.isBlank()) throw new BusinessException(400,"缺少步骤标识");
            if (!(u.get("intent") instanceof Map<?,?> intent) || !(intent.get("tool") instanceof String tool) || tool.isBlank())
                throw new BusinessException(400,"调整步骤必须指定 intent.tool");
            // 仅允许调整尚未执行的 pending 步骤；对非 pending 步骤显式拒绝 409
            int touched = jdbc.update(
                    "UPDATE ai_step SET intent = CAST(? AS JSONB), updated_at = NOW() " +
                    "WHERE plan_id = ? AND step_key = ? AND state = 'pending'",
                    toJson(u.getOrDefault("intent", Map.of())), planId, key
            );
            if (touched == 0) {
                throw new BusinessException(409, "步骤不存在或已开始执行，无法修改: " + key);
            }
        }
        int bumped = jdbc.update(
                "UPDATE ai_plan SET revision = revision + 1, updated_at = NOW() WHERE id = ? AND owner_id = ? AND revision = ?",
                planId, ownerId, expectedRevision
        );
        if (bumped == 0) {
            throw new BusinessException(409, "计划已被并发更新，请刷新后重试");
        }
        return getPlan(ownerId, planId);
    }

    public Map<String, Object> getResults(Long ownerId, UUID planId) {
        return getResults(ownerId, planId, null);
    }

    public Map<String, Object> getResults(Long ownerId, UUID planId, String stepIdOrKey) {
        Map<String, Object> plan = getPlan(ownerId, planId);
        List<Map<String, Object>> ops;
        if (stepIdOrKey != null && !stepIdOrKey.isBlank()) {
            String filter = stepIdOrKey.trim();
            ops = jdbc.queryForList(
                    "SELECT o.id, o.step_id, s.step_key, o.action_key, o.tool, o.target_ref, o.state, o.receipt " +
                    "FROM ai_operation o JOIN ai_step s ON o.step_id = s.id " +
                    "WHERE s.plan_id = ? AND o.owner_id = ? AND (CAST(s.id AS TEXT) = ? OR s.step_key = ?) " +
                    "ORDER BY o.created_at ASC",
                    planId, ownerId, filter, filter
            );
        } else {
            ops = jdbc.queryForList(
                    "SELECT o.id, o.step_id, s.step_key, o.action_key, o.tool, o.target_ref, o.state, o.receipt " +
                    "FROM ai_operation o JOIN ai_step s ON o.step_id = s.id " +
                    "WHERE s.plan_id = ? AND o.owner_id = ? ORDER BY o.created_at ASC",
                    planId, ownerId
            );
        }
        return Map.of("plan", plan, "operations", ops);
    }

    @Transactional
    public Map<String, Object> cancelPlan(Long ownerId, UUID planId) {
        getPlan(ownerId, planId);
        int cancelledSteps = jdbc.update(
                "UPDATE ai_step SET state = 'cancelled', updated_at = NOW() WHERE plan_id = ? AND state = 'pending'",
                planId
        );
        jdbc.update(
                "UPDATE ai_plan SET state = 'cancelled', revision = revision + 1, updated_at = NOW() WHERE id = ? AND owner_id = ?",
                planId, ownerId
        );
        return Map.of("planId", planId.toString(), "cancelledPendingSteps", cancelledSteps, "state", "cancelled");
    }

    @Transactional
    public boolean cancelActiveRun(Long ownerId, UUID runId) {
        var runs = jdbc.queryForList("""
                UPDATE ai_run r SET state='cancelled',updated_at=now() FROM ai_conversation c
                WHERE r.id=? AND r.conversation_id=c.id AND c.owner_id=? AND r.state='running'
                RETURNING r.plan_id
                """, runId, ownerId);
        if (runs.isEmpty()) return false;
        if (runs.get(0).get("plan_id") instanceof UUID planId) cancelPlan(ownerId, planId);
        return true;
    }

    public Map<String, Object> continueInConversation(Long ownerId, UUID planId, UUID targetConversationId, long expectedRevision) {
        return continueInConversation(ownerId, planId, targetConversationId, expectedRevision, null);
    }

    @Transactional
    @SuppressWarnings("unchecked")
    public Map<String, Object> continueInConversation(Long ownerId, UUID planId, UUID targetConversationId, long expectedRevision, String userText) {
        Map<String, Object> plan = getPlan(ownerId, planId);
        if ("cancelled".equals(plan.get("state"))) {
            throw new BusinessException(409, "计划已取消，无法继续执行");
        }
        long rev = ((Number) plan.get("revision")).longValue();
        if (rev != expectedRevision) {
            throw new BusinessException(409, "计划版本冲突，请先刷新计划状态");
        }
        Integer ownsConv = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ai_conversation WHERE id = ? AND owner_id = ? AND deleted_at IS NULL",
                Integer.class, targetConversationId, ownerId
        );
        if (ownsConv == null || ownsConv == 0) {
            throw new BusinessException(403, "目标会话不存在或无权继续");
        }
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM ai_step WHERE plan_id=? AND state IN ('accepted','running','unknown'))
                OR EXISTS(SELECT 1 FROM ai_operation o JOIN ai_step s ON s.id=o.step_id
                          WHERE s.plan_id=? AND o.state IN ('pending','unknown','accepted'))
                """, Boolean.class, planId, planId))) throw new BusinessException(409, "原步骤尚在执行或待对账");
        if ("succeeded".equals(plan.get("state"))) throw new BusinessException(409, "计划已完成");
        int bumped = jdbc.update(
                "UPDATE ai_plan SET state = 'running', revision = revision + 1, updated_at = NOW() " +
                "WHERE id = ? AND owner_id = ? AND revision = ? AND state NOT IN ('succeeded','cancelled')",
                planId, ownerId, expectedRevision
        );
        if (bumped == 0) {
            throw new BusinessException(409, "计划状态已变更，请刷新后重试");
        }

        List<Map<String, Object>> steps = (List<Map<String, Object>>) plan.getOrDefault("steps", List.of());
        List<String> doneKeys = new ArrayList<>();
        List<String> remainingKeys = new ArrayList<>();
        for (Map<String, Object> s : steps) {
            String sk = String.valueOf(s.get("stepKey"));
            String st = String.valueOf(s.get("state"));
            if ("succeeded".equals(st)) doneKeys.add(sk);
            else if (!"cancelled".equals(st)) remainingKeys.add(sk + "(" + st + ")");
        }
        StringBuilder prompt = new StringBuilder("继续执行任务计划 ").append(planId)
                .append("（目标：").append(plan.get("goal")).append("）。");
        if (!doneKeys.isEmpty()) {
            prompt.append("已完成步骤（禁止重复执行）：").append(String.join(", ", doneKeys)).append("。");
        }
        if (!remainingKeys.isEmpty()) {
            prompt.append("待继续步骤：").append(String.join(", ", remainingKeys)).append("。");
        }
        if (userText != null && !userText.isBlank()) {
            prompt.append("用户补充要求：").append(userText.trim());
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("planId", planId.toString());
        out.put("conversationId", targetConversationId.toString());
        out.put("ownerId", ownerId);
        out.put("revision", rev + 1);
        out.put("status", "continuing");
        out.put("continuationPrompt", prompt.toString());
        out.put("steps", steps);
        return out;
    }

    /**
     * 拓扑排序检测步骤依赖 DAG 无环。
     */
    public static void validateAcyclic(List<Map<String, Object>> steps) {
        Set<String> nodes = new LinkedHashSet<>();
        Map<String, List<String>> deps = new HashMap<>();
        for (Map<String, Object> s : steps) {
            String key = String.valueOf(s.getOrDefault("stepKey", s.getOrDefault("key", ""))).trim();
            if (key.isEmpty()) continue;
            if (!nodes.add(key)) {
                throw new BusinessException(400, "重复的步骤标识: " + key);
            }
            List<String> list = new ArrayList<>();
            if (s.get("dependsOn") instanceof List<?> raw) {
                for (Object d : raw) list.add(String.valueOf(d));
            }
            deps.put(key, list);
        }
        Map<String, Integer> color = new HashMap<>(); // 0=unvisited, 1=visiting, 2=done
        for (String node : nodes) {
            if (hasCycle(node, deps, nodes, color)) {
                throw new BusinessException(400, "任务计划依赖存在循环，无法保存");
            }
        }
    }

    private static boolean hasCycle(String u, Map<String, List<String>> deps, Set<String> nodes, Map<String, Integer> color) {
        int c = color.getOrDefault(u, 0);
        if (c == 1) return true;
        if (c == 2) return false;
        color.put(u, 1);
        for (String v : deps.getOrDefault(u, List.of())) {
            if (!nodes.contains(v)) {
                throw new BusinessException(400, "步骤 " + u + " 依赖了不存在的步骤: " + v);
            }
            if (hasCycle(v, deps, nodes, color)) return true;
        }
        color.put(u, 2);
        return false;
    }

    private String toJson(Object o) {
        try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "{}"; }
    }

    private Map<String, Object> parseMap(Object o) {
        if (o == null) return Map.of();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return Map.of(); }
    }

    private List<String> parseList(Object o) {
        if (o == null) return List.of();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); }
    }
}
