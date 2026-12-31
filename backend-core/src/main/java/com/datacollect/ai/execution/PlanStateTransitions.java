package com.datacollect.ai.execution;

import com.datacollect.common.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

/** 调用者在同一事务内按计划、会话、运行、步骤、操作顺序加锁。 */
public final class PlanStateTransitions {
    private PlanStateTransitions() {}

    // 同时用于展示、继续、工具解析和锁内领取。历史动作即使失败也不得重领。
    static final String CLAIMABLE = """
            s.state='pending' AND NULLIF(trim(s.intent->>'tool'),'') IS NOT NULL
            AND NOT EXISTS (SELECT 1 FROM jsonb_array_elements_text(s.depends_on) dep(key)
                WHERE NOT EXISTS (SELECT 1 FROM ai_step d WHERE d.plan_id=s.plan_id
                    AND d.step_key=dep.key AND d.state='succeeded'))
            AND NOT EXISTS (SELECT 1 FROM ai_operation o WHERE o.owner_id=p.owner_id
                AND (o.step_id=s.id OR o.action_key='step:' || s.id::text))
            """;

    static UUID lockPlan(JdbcTemplate jdbc, UUID id, Long owner) {
        var rows = jdbc.queryForList("SELECT conversation_id FROM ai_plan WHERE id=? AND owner_id=? FOR UPDATE",
                UUID.class, id, owner);
        if (rows.isEmpty()) throw new BusinessException(404, "计划不存在或无权访问");
        return rows.get(0);
    }

    static void lockConversations(JdbcTemplate jdbc, Long owner, UUID source, UUID target) {
        var ids = jdbc.queryForList("""
                SELECT id FROM ai_conversation WHERE id IN (?,?) AND owner_id=? AND deleted_at IS NULL
                ORDER BY id FOR UPDATE
                """, UUID.class, source, target, owner);
        if (!ids.contains(source) || !ids.contains(target)) throw new BusinessException(403, "会话不存在或无权继续");
    }

    static boolean unsettled(JdbcTemplate jdbc, UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM ai_step WHERE plan_id=? AND state IN ('accepted','running','unknown'))
                OR EXISTS (SELECT 1 FROM ai_operation o JOIN ai_step s ON s.id=o.step_id
                           WHERE s.plan_id=? AND o.state IN ('pending','unknown','accepted'))
                OR EXISTS (SELECT 1 FROM ai_operation o JOIN ai_run r ON r.id=o.run_id
                           WHERE r.plan_id=? AND o.step_id IS NULL AND o.state IN ('pending','unknown','accepted'))
                OR EXISTS (SELECT 1 FROM ai_control_request WHERE plan_id=? AND action='instance_stop'
                           AND result->>'stopState' IN ('requested','unknown'))
                """, Boolean.class, id, id, id, id));
    }

    static boolean active(JdbcTemplate jdbc, UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM ai_run WHERE plan_id=? AND state IN ('running','waiting_approval'))",
                Boolean.class, id));
    }

    /** 每次有效的运行绑定或步骤变化递增一次版本，终态只允许补记真实业务结果。 */
    public static void refresh(JdbcTemplate jdbc, UUID planId) {
        if (planId == null) return;
        String current = jdbc.queryForObject("SELECT state FROM ai_plan WHERE id=? FOR UPDATE", String.class, planId);
        if ("succeeded".equals(current) || "cancelled".equals(current)) return;
        var states = jdbc.queryForList("SELECT state FROM ai_step WHERE plan_id=?", String.class, planId);
        String next = current;
        if (!states.isEmpty() && !unsettled(jdbc, planId)) {
            if (states.stream().allMatch("succeeded"::equals)) next = "succeeded";
            else if (active(jdbc, planId)) next = "running";
            else if (states.contains("failed") || states.contains("cancelled")) next = "failed";
            else next = "planned";
        }
        jdbc.update("UPDATE ai_plan SET state=?,revision=revision+1,updated_at=now() WHERE id=?", next, planId);
    }

    /** 仅释放有明确未派发标记的领取。旧记录和已跨过派发边界的操作必须保留对账。 */
    public static void cancelReserved(JdbcTemplate jdbc, UUID planId, UUID runId) {
        jdbc.queryForList("SELECT id FROM ai_step WHERE plan_id=? ORDER BY id FOR UPDATE", UUID.class, planId);
        jdbc.update("""
                WITH reserved AS (
                    SELECT o.id FROM ai_operation o LEFT JOIN ai_step s ON s.id=o.step_id
                    WHERE (o.run_id=? OR s.plan_id=?) AND o.state='pending' AND o.receipt @> '{"reserved":true}'
                    ORDER BY o.id FOR UPDATE OF o
                ), released AS (
                    UPDATE ai_operation SET state='cancelled',receipt='{"dispatched":false}',updated_at=now()
                    WHERE id IN (SELECT id FROM reserved) RETURNING step_id
                )
                UPDATE ai_step SET state='cancelled',updated_at=now()
                WHERE id IN (SELECT step_id FROM released) AND state='running'
                """, runId, planId);
    }
}
