package com.datacollect.realtime;

import com.datacollect.common.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/** 持有者标识按进程分配。重启后不能接管上个进程的内存作业。 */
@Service
public class StreamExecutions {
    private final JdbcTemplate jdbc;
    private final UUID holder = UUID.randomUUID();

    public StreamExecutions(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public void reserve(Long job, Long owner, UUID operation, UUID execution) {
        var rows = jdbc.queryForList("SELECT status,created_by FROM rt_stream_job WHERE id=? FOR UPDATE",job);
        if (rows.isEmpty()) throw new BusinessException(404,"实时作业不存在");
        var row = rows.get(0);
        if (owner == null || (row.get("created_by") != null && !owner.equals(row.get("created_by"))))
            throw new BusinessException(403,"无权启动该作业");
        if (!"STOPPED".equals(row.get("status"))) throw new BusinessException(409,"作业正在运行或状态待核实");
        UUID step = null;
        if (operation != null) {
            var ops = jdbc.queryForList("""
                    SELECT o.step_id FROM ai_operation o JOIN ai_run r ON r.id=o.run_id
                     LEFT JOIN ai_plan p ON p.id=r.plan_id
                     WHERE o.id=? AND o.owner_id=? AND o.tool='realtime_start' AND o.state='pending'
                       AND o.receipt->>'reserved' IS DISTINCT FROM 'true' AND r.state='running'
                       AND (r.plan_id IS NULL OR p.state IN ('planned','running'))
                    """,operation,owner);
            if (ops.isEmpty()) throw new BusinessException(409,"启动操作已失效");
            step = (UUID) ops.get(0).get("step_id");
        }
        jdbc.update("""
                INSERT INTO ai_stream_execution(execution_id,job_id,owner_id,operation_id,step_id,holder_id,state)
                VALUES(?,?,?,?,?,?,'running')
                """,execution,job,owner,operation,step,holder);
        jdbc.update("UPDATE rt_stream_job SET status='RUNNING',created_by=COALESCE(created_by,?),updated_at=now() WHERE id=?",owner,job);
    }

    /** 指令和助手请求在同一个事务提交，只有对应批次的持有者能够领取。 */
    @Transactional
    public void requestStop(Long job, Long owner, UUID execution) {
        requestStop(job,owner,execution,null);
    }

    @Transactional
    public void requestStop(Long job, Long owner, UUID execution, UUID operation) {
        if (execution == null) throw new BusinessException(400,"缺少执行批次");
        // Persist the target before the holder can observe the command, even if the MCP response is lost.
        if (operation!=null && jdbc.update("""
                UPDATE ai_operation o SET receipt=jsonb_build_object('data',jsonb_build_object(
                    'executionId',?::text,'instanceRef',?::text,'stopState','requested')),updated_at=now()
                  FROM ai_run r LEFT JOIN ai_plan p ON p.id=r.plan_id
                 WHERE o.run_id=r.id AND r.state='running' AND (r.plan_id IS NULL OR p.state IN ('planned','running'))
                   AND o.id=? AND o.owner_id=? AND o.tool='realtime_stop' AND o.state='pending'
                   AND o.receipt->>'reserved' IS DISTINCT FROM 'true'
                """,execution,"stream:"+job,operation,owner)!=1) throw new BusinessException(409,"停止操作已失效");
        if (jdbc.update("""
                UPDATE ai_stream_execution e SET stop_requested_at=COALESCE(stop_requested_at,clock_timestamp())
                  FROM rt_stream_job j
                 WHERE e.job_id=j.id AND j.id=? AND j.created_by=? AND e.owner_id=j.created_by
                   AND e.execution_id=? AND e.state='running' AND e.ended_at IS NULL
                   AND e.heartbeat_at>now()-interval '30 seconds'
                """,job,owner,execution)!=1) {
            if (jdbc.queryForList("SELECT 1 FROM rt_stream_job WHERE id=? AND created_by=?",job,owner).isEmpty())
                throw new BusinessException(404,"作业不存在或无权控制");
            throw new BusinessException(409,"批次已变化或执行节点状态待核实");
        }
    }

    public List<UUID> heartbeat(List<UUID> local) {
        jdbc.update("""
                UPDATE ai_stream_execution SET state='unknown'
                WHERE ended_at IS NULL AND state='running' AND heartbeat_at<now()-interval '30 seconds'
                """);
        if (local.isEmpty()) return List.of();
        // 仅确认实际仍在本机内存的上下文。失联后重新确认，已派发的指令不重发。
        return jdbc.queryForList("""
                WITH live AS (
                    UPDATE ai_stream_execution SET heartbeat_at=clock_timestamp(),state='running'
                     WHERE holder_id=? AND ended_at IS NULL AND execution_id=ANY(?::uuid[])
                     RETURNING execution_id,stop_requested_at,dispatched_at)
                SELECT execution_id FROM live WHERE stop_requested_at IS NOT NULL AND dispatched_at IS NULL
                """,UUID.class,holder,local.toArray(UUID[]::new));
    }

    public boolean claim(UUID execution) {
        return jdbc.update("""
                UPDATE ai_stream_execution SET dispatched_at=clock_timestamp()
                WHERE holder_id=? AND execution_id=? AND state='running' AND ended_at IS NULL
                  AND stop_requested_at IS NOT NULL AND dispatched_at IS NULL
                """,holder,execution)==1;
    }

    @Transactional
    public void finish(Long job, UUID execution, String state, String metrics) {
        if (jdbc.update("""
                UPDATE ai_stream_execution SET ended_at=clock_timestamp(),state=?,end_reason=?
                 WHERE job_id=? AND execution_id=? AND holder_id=? AND ended_at IS NULL
                """,state,switch (state) {
                    case "cancelled" -> "user_stop";
                    case "failed" -> "source_failure";
                    default -> "completed";
                },job,execution,holder)==1) {
            jdbc.update("UPDATE rt_stream_job SET status='STOPPED',metrics_json=?::jsonb,updated_at=now() WHERE id=?",metrics,job);
        }
    }
}
