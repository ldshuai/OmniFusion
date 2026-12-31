package com.datacollect.ai.execution;

import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * 复杂任务计划与跨会话恢复服务（P06: M214-M218）。
 * 强校验步骤依赖 DAG 无环、禁止改写已完成步骤、支持取消未开始步骤与跨会话继续。
 */
@Service
public class PlanService {

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private ExecutionControlService controls;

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
        PlanStateTransitions.lockConversations(jdbc, owner, conversation, conversation);
        if (jdbc.update("""
            UPDATE ai_run SET plan_id=? WHERE id=? AND conversation_id=? AND state='running' AND plan_id IS NULL
            """, id, runId, conversation) != 1) throw new BusinessException(409,"运行已结束或已绑定计划");
        jdbc.update("UPDATE ai_plan SET state='running',basis_message_id=(SELECT basis_message_id FROM ai_run WHERE id=?) WHERE id=?",runId,id);
        return getPlan(owner, id);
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
        PlanStateTransitions.lockConversations(jdbc, ownerId, conversationId, conversationId);
        for (Map<String, Object> s : safeSteps) {
            String key = String.valueOf(s.getOrDefault("stepKey", s.getOrDefault("key", "")));
            if (key.isBlank()) throw new BusinessException(400, "步骤缺少 stepKey");
            if (s.containsKey("dependsOn") && !(s.get("dependsOn") instanceof List<?>))
                throw new BusinessException(400, "步骤依赖必须为数组");
            String deps = toJson(s.getOrDefault("dependsOn", List.of()));
            String intent = toJson(s.getOrDefault("intent", Map.of()));
            jdbc.update(
                    "INSERT INTO ai_step (id, plan_id, step_key, depends_on, intent, state) VALUES (?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB), 'pending')",
                    UUID.randomUUID(), planId, key, deps, intent
            );
        }
        return getPlan(ownerId, planId);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Map<String, Object> getPlan(Long ownerId, UUID planId) {
        Map<String, Object> plan = loadPlan(ownerId, planId);
        String reason = continueBlockedReason(planId, plan.get("state"));
        plan.put("canContinue", reason == null);
        plan.put("continueBlockedReason", reason);
        if (controls != null) controls.decorate(ownerId, plan);
        return plan;
    }

    // 步骤详情只包含最近一条回执，继续执行还需要检查更早的未决操作。
    private String continueBlockedReason(UUID planId, Object state) {
        if ("cancelled".equals(state)) return "计划已取消，无法继续执行";
        if ("succeeded".equals(state)) return "计划已完成";
        if (PlanStateTransitions.unsettled(jdbc, planId)) return "仍有步骤正在执行或操作结果待确认，请稍后刷新";
        if (PlanStateTransitions.active(jdbc, planId)) return "计划已有活动运行，请等待回答结束";
        if (jdbc.queryForList("SELECT 1 FROM ai_step WHERE plan_id=? LIMIT 1", planId).isEmpty())
            return "等待生成步骤，请先创建包含执行步骤的计划";
        var ready = jdbc.queryForList("""
                SELECT 1 FROM ai_step s JOIN ai_plan p ON p.id=s.plan_id WHERE p.id=? AND
                """ + PlanStateTransitions.CLAIMABLE + " LIMIT 1", planId);
        return ready.isEmpty() ? "前置步骤未完成，请调整计划" : null;
    }

    private Map<String, Object> loadPlan(Long ownerId, UUID planId) {
        List<Map<String, Object>> plans = jdbc.queryForList(
                "SELECT id, conversation_id, owner_id, goal, revision, state, created_at, updated_at " +
                "FROM ai_plan WHERE id = ? AND owner_id = ? AND EXISTS " +
                "(SELECT 1 FROM ai_conversation c WHERE c.id=ai_plan.conversation_id AND c.owner_id=ai_plan.owner_id AND c.deleted_at IS NULL)",
                planId, ownerId
        );
        if (plans.isEmpty()) throw new BusinessException(404, "计划不存在或无权访问");
        Map<String, Object> p = plans.get(0);
        List<Map<String, Object>> steps = jdbc.queryForList("""
                SELECT s.id, s.step_key, s.depends_on, s.intent, s.state, s.instance_ref, s.last_error,
                       op.id AS op_id, op.state AS op_state, op.receipt AS op_receipt
                FROM ai_step s
                LEFT JOIN LATERAL (
                    SELECT id, state, receipt FROM ai_operation
                    WHERE step_id = s.id AND owner_id = ?
                    ORDER BY updated_at DESC, created_at DESC, id DESC LIMIT 1
                ) op ON TRUE
                WHERE s.plan_id = ? ORDER BY s.created_at ASC, s.step_key ASC
                """, ownerId, planId);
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
    public Map<String,Object> updateFromTool(Long owner, UUID runId, UUID planId, long rev, List<Map<String,Object>> steps) {
        UUID source = PlanStateTransitions.lockPlan(jdbc, planId, owner);
        UUID target = jdbc.queryForObject("SELECT conversation_id FROM ai_run WHERE id=?",UUID.class,runId);
        PlanStateTransitions.lockConversations(jdbc, owner, source, target);
        if (jdbc.queryForList("""
                SELECT id FROM ai_run WHERE id=? AND state='running' AND (plan_id IS NULL OR plan_id=?) FOR UPDATE
                """,runId,planId).isEmpty()) throw new BusinessException(409,"运行已结束或不属于该计划");
        return updatePendingSteps(owner,planId,rev,steps);
    }

    public Map<String,Object> cancelFromTool(Long owner, UUID runId, Map<String,Object> args) {
        UUID planId;
        try { planId=UUID.fromString(String.valueOf(args.get("planId"))); }
        catch (IllegalArgumentException ex) { throw new BusinessException(400,"计划 ID 无效"); }
        // 仅信任当前运行的原始用户消息，模型生成的参数和历史计划的 basis 均不能代表本次授权。
        String command = "取消计划 " + planId + " 版本 " + args.get("revision") +
                (args.get("expectedRunId")==null ? " 无绑定" :
                        " 同时停止会话 " + args.get("expectedRunConversationId") + " 运行 " + args.get("expectedRunId"));
        if (jdbc.queryForList("""
                SELECT r.id FROM ai_run r JOIN ai_conversation c ON c.id=r.conversation_id
                JOIN ai_message m ON m.id=r.basis_message_id AND m.conversation_id=c.id
                WHERE r.id=? AND r.state='running' AND c.owner_id=? AND c.deleted_at IS NULL
                    AND m.role='user' AND trim(m.body)=?
                """,runId,owner,command).isEmpty())
            throw new BusinessException(403,"缺少针对当前计划版本和绑定的用户授权，请在任务面板确认");
        var body = new LinkedHashMap<>(args);
        body.remove("planId");
        return controls.cancelPlanFromTool(owner,planId,body,runId);
    }

    @Transactional
    public Map<String, Object> updatePendingSteps(Long ownerId, UUID planId, long expectedRevision, List<Map<String, Object>> updates) {
        UUID source = PlanStateTransitions.lockPlan(jdbc, planId, ownerId);
        PlanStateTransitions.lockConversations(jdbc, ownerId, source, source);
        jdbc.queryForList("SELECT id FROM ai_step WHERE plan_id=? ORDER BY id FOR UPDATE", UUID.class, planId);
        Map<String, Object> current = loadPlan(ownerId, planId);
        if (Set.of("cancelled","succeeded").contains(current.get("state"))) {
            throw new BusinessException(409, "计划已结束，禁止修改步骤");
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
                    "WHERE plan_id = ? AND step_key = ? AND state = 'pending' " +
                    "AND NOT EXISTS (SELECT 1 FROM ai_operation o WHERE o.step_id=ai_step.id OR o.action_key='step:' || ai_step.id::text)",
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
    public Map<String, Object> continueInConversation(Long ownerId, UUID planId, UUID targetConversationId, long expectedRevision) {
        return continueInConversation(ownerId, planId, targetConversationId, expectedRevision, null);
    }

    @Transactional
    @SuppressWarnings("unchecked")
    public Map<String, Object> continueInConversation(Long ownerId, UUID planId, UUID targetConversationId, long expectedRevision, String userText) {
        UUID source = PlanStateTransitions.lockPlan(jdbc, planId, ownerId);
        PlanStateTransitions.lockConversations(jdbc, ownerId, source, targetConversationId);
        Map<String, Object> plan = loadPlan(ownerId, planId);
        long rev = ((Number) plan.get("revision")).longValue();
        if (rev != expectedRevision) {
            throw new BusinessException(409, "计划版本冲突，请先刷新计划状态");
        }
        String reason = continueBlockedReason(planId, plan.get("state"));
        if (reason != null) throw new BusinessException(409, reason);
        if (!jdbc.queryForList("SELECT id FROM ai_run WHERE conversation_id=? AND state='running' FOR UPDATE",
                targetConversationId).isEmpty()) throw new BusinessException(409, "目标会话正在生成回答，请稍后重试");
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
            if ("pending".equals(st)) remainingKeys.add(sk);
            else doneKeys.add(sk + "(" + st + ")");
        }
        StringBuilder prompt = new StringBuilder("继续执行任务计划 ").append(planId)
                .append("（目标：").append(plan.get("goal")).append("）。");
        if (!doneKeys.isEmpty()) {
            prompt.append("已结束步骤（禁止重复执行）：").append(String.join(", ", doneKeys)).append("。");
        }
        if (!remainingKeys.isEmpty()) {
            prompt.append("待继续步骤（仅当前置步骤全部成功时执行）：").append(String.join(", ", remainingKeys)).append("。");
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
