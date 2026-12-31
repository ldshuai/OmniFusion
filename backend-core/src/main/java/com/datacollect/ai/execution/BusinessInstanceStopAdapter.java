package com.datacollect.ai.execution;

import com.datacollect.common.BusinessException;
import com.datacollect.realtime.StreamExecutions;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Stops only the execution identified by the original start receipt. The holder consumes the command after commit. */
@Service
public class BusinessInstanceStopAdapter {
    private static final String ACTION = "instance_stop";
    private static final Set<String> ACTIVE = Set.of("running","accepted");
    private final JdbcTemplate jdbc;
    private final ControlRequests requests;
    private final StreamExecutions executions;

    private final TransactionTemplate tx;

    public BusinessInstanceStopAdapter(JdbcTemplate jdbc, ControlRequests requests, StreamExecutions executions,
                                       TransactionTemplate tx) {
        this.tx = tx;
        this.jdbc = jdbc;
        this.requests = requests;
        this.executions = executions;
    }

    private static UUID id(Object raw, String key) {
        if (raw instanceof String s && s.length()==36) {
            try {
                UUID value = UUID.fromString(s);
                if (value.toString().equalsIgnoreCase(s)) return value;
            } catch (IllegalArgumentException ignored) {}
        }
        throw new BusinessException(400, "缺少或无效的 " + key);
    }

    private static Long job(String ref) {
        if (ref != null && ref.matches("stream:[1-9][0-9]{0,18}")) {
            try { return Long.valueOf(ref.substring(7)); } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    private Map<String,Object> find(Long owner, Long job, UUID operation, UUID step) {
        var rows = jdbc.queryForList("""
                SELECT e.*,s.state AS step_state,s.plan_id,o.run_id,r.conversation_id,
                       (j.created_by=e.owner_id AND j.status='RUNNING') AS owns_job,
                       e.heartbeat_at>now()-interval '30 seconds' AS live,
                       q.request_id,q.result->>'stopState' AS stop_state
                  FROM ai_stream_execution e
                  LEFT JOIN rt_stream_job j ON j.id=e.job_id
                  JOIN ai_operation o ON o.id=e.operation_id AND o.step_id=e.step_id AND o.owner_id=e.owner_id
                  JOIN ai_step s ON s.id=e.step_id
                  JOIN ai_plan p ON p.id=s.plan_id AND p.owner_id=e.owner_id
                  JOIN ai_run r ON r.id=o.run_id AND r.plan_id=s.plan_id
                  JOIN ai_conversation a ON a.id=p.conversation_id AND a.owner_id=e.owner_id AND a.deleted_at IS NULL
                  JOIN ai_conversation b ON b.id=r.conversation_id AND b.owner_id=e.owner_id AND b.deleted_at IS NULL
                  LEFT JOIN LATERAL (
                    SELECT request_id,result FROM ai_control_request
                     WHERE execution_id=e.execution_id AND action='instance_stop' AND owner_id=e.owner_id
                     ORDER BY created_at DESC LIMIT 1
                  ) q ON true
                 WHERE e.owner_id=? AND e.job_id=? AND e.operation_id=? AND e.step_id=?
                   AND o.tool='realtime_start' AND s.instance_ref='stream:'||e.job_id::text
                   AND o.receipt->'data'->>'instanceRef'=s.instance_ref
                   AND o.receipt->'data'->>'executionId'=e.execution_id::text
                """,owner,job,operation,step);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private String blocked(Map<String,Object> row) {
        if (row==null) return "缺少可核实的启动批次，仅可查看";
        if (row.get("ended_at")!=null) return "该执行批次已结束";
        if (!Boolean.TRUE.equals(row.get("owns_job"))) return "作业不存在或无权控制";
        if (!"running".equals(row.get("state")) || !Boolean.TRUE.equals(row.get("live")))
            return "执行节点状态待核实";
        if (row.get("stop_requested_at")!=null) return "停止请求已提交，正在核实";
        if (!ACTIVE.contains(row.get("step_state"))) return "当前步骤不在执行中";
        return null;
    }

    public void decorate(Long owner, Map<String,Object> step) {
        Long job = job((String)step.get("instanceRef"));
        Map<String,Object> row = null;
        if (job!=null && step.get("operationId")!=null)
            row = find(owner,job,id(step.get("operationId"),"operationId"),id(step.get("id"),"stepId"));
        String reason = job==null ? "该类型暂不支持停止" : blocked(row);
        var control = new LinkedHashMap<String,Object>();
        control.put("supported",job!=null);
        control.put("allowed",reason==null);
        control.put("canStop",reason==null);
        control.put("reason",reason);
        control.put("requestId",row==null ? null : row.get("request_id"));
        control.put("stopState",job==null ? "unsupported" : row==null ? null : row.get("stop_state"));
        step.put("executionId",row==null ? null : row.get("execution_id"));
        step.put("stopControl",control);
    }

    @Transactional
    public Map<String,Object> stop(Long owner, String ref, Map<String,Object> body) {
        Long job = job(ref);
        if (job==null) throw new BusinessException(400,"仅支持有效的实时作业引用");
        UUID request = id(body.get("requestId"),"requestId");
        UUID operation = id(body.get("operationId"),"operationId");
        UUID step = id(body.get("stepId"),"stepId");
        UUID execution = id(body.get("executionId"),"executionId");
        var candidate = find(owner,job,operation,step);
        if (candidate==null) throw new BusinessException(404,"未找到可控制的启动记录");
        if (candidate.get("ended_at")==null && !Boolean.TRUE.equals(candidate.get("owns_job")))
            throw new BusinessException(404,"作业不存在或无权控制");
        var previous = requests.replay(owner,request,ACTION,ref,body);
        if (previous!=null) return previous;
        UUID plan = (UUID)candidate.get("plan_id");
        UUID conversation = (UUID)candidate.get("conversation_id");
        UUID run = (UUID)candidate.get("run_id");
        UUID home = PlanStateTransitions.lockPlan(jdbc,plan,owner);
        PlanStateTransitions.lockConversations(jdbc,owner,home,conversation);
        jdbc.queryForList("SELECT id FROM ai_run WHERE id=? FOR UPDATE",run);
        jdbc.queryForList("SELECT id FROM ai_step WHERE id=? FOR UPDATE",step);
        jdbc.queryForList("SELECT id FROM ai_operation WHERE id=? FOR UPDATE",operation);
        jdbc.queryForList("SELECT execution_id FROM ai_stream_execution WHERE operation_id=? FOR UPDATE",operation);
        var row = find(owner,job,operation,step);
        if (row==null || !execution.equals(row.get("execution_id")) ||
                !jdbc.queryForList("SELECT 1 FROM ai_stream_execution WHERE job_id=? AND started_at>?",job,row.get("started_at")).isEmpty())
            throw new BusinessException(409,"执行批次已变化，请刷新后重新确认");

        Map<String,Object> result;
        UUID primary = execution;
        if (row.get("request_id") instanceof UUID existing && !"failed".equals(row.get("stop_state"))) {
            // Reserve the caller's key too. Only the canonical row owns the unique unresolved intent.
            result = requests.read(jdbc.queryForMap("""
                    SELECT result FROM ai_control_request WHERE owner_id=? AND request_id=? FOR UPDATE
                    """,owner,existing).get("result"));
            primary = null;
        } else if (row.get("ended_at")!=null) {
            result = result(request,execution,(String)row.get("state"));
        } else {
            if (row.get("stop_requested_at")==null) {
                String reason = blocked(row);
                if (reason!=null) throw new BusinessException(409,reason);
                executions.requestStop(job,owner,execution);
            }
            result = result(request,execution,(String)row.get("state"));
        }
        requests.record(owner,request,ACTION,ref,body,conversation,run,plan,primary,result);
        if (primary!=null && row.get("ended_at")==null) PlanStateTransitions.refresh(jdbc,plan);
        return result;
    }

    private Map<String,Object> result(UUID request, UUID execution, String state) {
        String stop = switch (state) {
            case "cancelled" -> "stopped";
            case "succeeded" -> "already_finished";
            case "failed" -> "failed";
            case "running" -> "requested";
            default -> "unknown";
        };
        String message = switch (stop) {
            case "stopped" -> "本批次已提前停止";
            case "already_finished" -> "本批次已自然完成";
            case "failed" -> "本批次执行故障，未确认人工停止";
            case "requested" -> "已请求停止，等待执行节点确认";
            default -> "停止结果待核实，请勿重复操作";
        };
        return Map.of("requestId",request.toString(),"executionId",execution.toString(),"stopState",stop,"message",message);
    }

    /** Poll only durable facts. A crash after claim can never trigger a second dispatch. */
    @Scheduled(fixedDelay=1500)
    public void reconcile() {
        var due = jdbc.queryForList("""
                SELECT owner_id,request_id,plan_id FROM ai_control_request
                 WHERE action='instance_stop' AND result->>'stopState' IN ('requested','unknown')
                   AND execution_id IS NOT NULL AND check_after<=now()
                 ORDER BY check_after LIMIT 100
                """);
        for (var item : due) {
            tx.executeWithoutResult(status -> check((Long)item.get("owner_id"),
                    (UUID)item.get("request_id"),(UUID)item.get("plan_id")));
        }
    }

    private void check(Long owner, UUID request, UUID plan) {
        // The plan lock also serializes aliases with their canonical request.
        var rows = jdbc.queryForList("""
                SELECT e.execution_id,e.state FROM ai_control_request q
                  JOIN ai_stream_execution e ON e.execution_id=q.execution_id
                  JOIN ai_plan p ON p.id=q.plan_id
                 WHERE q.owner_id=? AND q.request_id=? AND q.check_after<=now()
                   AND q.result->>'stopState' IN ('requested','unknown')
                 FOR UPDATE OF p SKIP LOCKED
                """,owner,request);
        if (rows.isEmpty()) return;
        UUID execution = (UUID)rows.get(0).get("execution_id");
        var result = result(request,execution,(String)rows.get(0).get("state"));
        int changed = jdbc.update("""
                UPDATE ai_control_request SET result=result||jsonb_build_object('stopState',?::text,'message',?::text),
                  updated_at=now(), check_after=now()+interval '2 seconds'
                 WHERE owner_id=? AND action='instance_stop' AND result->>'requestId'=? AND
                   (execution_id=? OR execution_id IS NULL) AND result->>'stopState' IN ('requested','unknown')
                """,result.get("stopState"),result.get("message"),owner,request.toString(),execution);
        if (changed!=0 && !Set.of("requested","unknown").contains(result.get("stopState")))
            PlanStateTransitions.refresh(jdbc,plan);
    }
}
