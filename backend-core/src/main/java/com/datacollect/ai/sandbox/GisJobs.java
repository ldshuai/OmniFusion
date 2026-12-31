package com.datacollect.ai.sandbox;

import com.datacollect.common.BusinessException;
import com.datacollect.governance.mcp.ToolRegistry.ToolCallContext;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

@Service
public class GisJobs {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final GisAccess access;
    private final SandboxStagingService staging;
    private final GisRunnerClient runner;
    private final int waitSeconds;
    private final Map<UUID,CompletableFuture<Void>> waiting=new ConcurrentHashMap<>();

    public GisJobs(JdbcTemplate jdbc, TransactionTemplate tx, ObjectMapper json, GisAccess access,
                   SandboxStagingService staging, GisRunnerClient runner,
                   @Value("${GIS_INLINE_WAIT_SECONDS:20}") int waitSeconds) {
        this.jdbc=jdbc;
        this.tx=tx;
        this.json=json;
        this.access=access;
        this.staging=staging;
        this.runner=runner;
        this.waitSeconds=waitSeconds;
    }

    private Map<String,Object> owned(ToolCallContext ctx,UUID job) {
        var location=staging.locate(ctx);
        access.actor(location.owner());
        var rows=jdbc.queryForList("""
            SELECT * FROM ai_gis_job j WHERE job_id=? AND owner_id=? AND conversation_id=? AND thread_id=?
            AND NOT EXISTS(SELECT 1 FROM ai_gis_job other WHERE other.resume_run_id=? AND other.job_id<>j.job_id)
            """,job,location.owner(),location.conversation(),location.thread(),GisAccess.id(ctx.requestId()));
        if (rows.size()!=1) throw new BusinessException(404,"当前会话没有此任务");
        return rows.get(0);
    }

    public Map<String,Object> status(ToolCallContext ctx,UUID job) {
        var row=owned(ctx,job);
        Map<String,Object> result;
        try { result=json.readValue(row.get("snapshot").toString(),new TypeReference<>() {}); }
        catch (Exception e) { throw new BusinessException(500,"GIS 快照异常"); }
        result.put("jobId",job.toString());
        result.put("execution_state",row.get("execution_state"));
        result.put("delivery_state",row.get("delivery_state"));
        return result;
    }

    public Map<String,Object> execute(ToolCallContext ctx,Map<String,Object> args) throws Exception {
        if (!access.accepting()) throw new BusinessException(403,"GIS 未启用");
        UUID job=GisAccess.id(args.get("jobId"));
        var row=owned(ctx,job);
        String script=(String)args.get("script");
        int timeout=((Number)args.getOrDefault("timeoutSeconds",900)).intValue();
        if (script==null || script.isBlank() || script.getBytes(StandardCharsets.UTF_8).length>90000
                || timeout<1 || timeout>3600) throw new BusinessException("脚本或超时时间无效");
        String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest((timeout+"\n"+script).getBytes(StandardCharsets.UTF_8)));
        Map<String,Object> payload=Map.of("jobId",job,"ownerId",ctx.ownerId(),"userId",access.userId(),
                "threadId",row.get("thread_id"),"script",script,"timeoutSeconds",timeout);
        int changed;
        try {
            changed=jdbc.update("""
                UPDATE ai_gis_job SET execution_state='queued',delivery_state='waiting',request_digest=?,
                    origin_run_id=?,wait_until=clock_timestamp()+?*interval '1 second',last_heartbeat_at=now()
                WHERE job_id=? AND execution_state='staged'
                """,digest,GisAccess.id(ctx.requestId()),waitSeconds,job);
        } catch (DuplicateKeyException busy) {
            throw new BusinessException(409,"已有 GIS 任务在执行");
        }
        if (changed==0) {
            if (!digest.equals(owned(ctx,job).get("request_digest"))) throw new BusinessException(409,"同一任务的提交内容不一致");
            return status(ctx,job);
        }
        var signal=new CompletableFuture<Void>();
        waiting.put(job,signal);
        try {
            try { event(job,runner.submit(payload)); }
            catch (RuntimeException uncertain) { reconcile(job); }
            // The DB is authoritative even when the callback arrived on a different node.
            Long remaining=jdbc.queryForObject("""
                SELECT CASE WHEN delivery_state='waiting' THEN
                GREATEST(0,ceil(extract(epoch FROM wait_until-clock_timestamp())*1000))::bigint
                ELSE 0 END FROM ai_gis_job WHERE job_id=?
                """,Long.class,job);
            if (remaining!=null && remaining>0) {
                try { signal.get(remaining,TimeUnit.MILLISECONDS); }
                catch (TimeoutException ignored) { }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
            background(job);
            return status(ctx,job);
        } finally { waiting.remove(job,signal); }
    }

    static String route(String delivery, Instant now, Instant cutoff, boolean active) {
        if (!"waiting".equals(delivery)) return delivery;
        return active && now.isBefore(cutoff) ? "inline" : "pending_resume";
    }

    Instant databaseNow() {
        return jdbc.queryForObject("SELECT clock_timestamp()",Timestamp.class).toInstant();
    }

    public void event(UUID job,GisEvent event) {
        event.validate(job);
        boolean terminal=GisEvent.FINAL.contains(event.state());
        Boolean accepted=tx.execute(transaction -> {
            if (terminal) lockConversation(job);
            var rows=jdbc.queryForList("""
                SELECT j.*, EXISTS(SELECT 1 FROM ai_run r WHERE r.id=j.origin_run_id AND r.state='running') active
                FROM ai_gis_job j WHERE job_id=? FOR UPDATE
                """,job);
            if (rows.isEmpty()) throw new BusinessException(404,"任务不存在");
            var row=rows.get(0);
            String prev=(String)row.get("execution_state");
            if ("staged".equals(prev) || GisEvent.FINAL.contains(prev) ||
                    (long)row.get("last_sequence")>=event.sequence() ||
                    ("running".equals(prev) && "queued".equals(event.state()))) return false;
            if (jdbc.update("""
                INSERT INTO ai_gis_event(event_id,job_id,sequence,state) VALUES (?,?,?,?) ON CONFLICT DO NOTHING
                """,event.eventId(),job,event.sequence(),event.state())==0) return false;
            String delivery=(String)row.get("delivery_state");
            if (terminal) {
                Instant now=databaseNow();
                delivery=route(delivery,now,((Timestamp)row.get("wait_until")).toInstant(),(boolean)row.get("active"));
            }
            String snapshot;
            try { snapshot=json.writeValueAsString(event.safe()); }
            catch (Exception e) { throw new BusinessException("无效快照"); }
            jdbc.update("""
                UPDATE ai_gis_job SET execution_state=?,delivery_state=?,last_sequence=?,last_heartbeat_at=now(),snapshot_gap=(? > last_sequence+1),
                completed_at=CASE WHEN ? THEN now() END,snapshot=?::jsonb WHERE job_id=?
                """,event.state(),delivery,event.sequence(),event.sequence(),terminal,snapshot,job);
            if (terminal && "pending_resume".equals(delivery)) enqueue(job);
            return true;
        });
        if (terminal && Boolean.TRUE.equals(accepted)) {
            var signal=waiting.get(job);
            if (signal!=null) signal.complete(null);
        }
    }

    // A terminal callback and a timeout both compete with new conversation admissions.
    private void lockConversation(UUID job) {
        jdbc.queryForList("""
                SELECT c.id FROM ai_conversation c JOIN ai_gis_job j ON j.conversation_id=c.id
                WHERE j.job_id=? FOR UPDATE OF c
                """,job);
    }

    void background(UUID job) {
        tx.executeWithoutResult(t -> {
            lockConversation(job);
            jdbc.update("""
                UPDATE ai_gis_job SET delivery_state='pending_resume' WHERE job_id=? AND
                (delivery_state='waiting' OR (delivery_state='inline' AND message_id IS NULL AND
                    NOT EXISTS (SELECT 1 FROM ai_run WHERE id=origin_run_id AND state='running')))
                """,job);
            enqueue(job);
        });
    }

    private void enqueue(UUID job) {
        jdbc.update("""
            INSERT INTO ai_gis_resume(job_id) SELECT job_id FROM ai_gis_job
            WHERE job_id=? AND delivery_state='pending_resume' AND completed_at IS NOT NULL
            ON CONFLICT DO NOTHING
            """,job);
    }

    void reconcile(UUID job) {
        try {
            GisEvent snapshot=runner.snapshot(job);
            event(job,snapshot);
            jdbc.update("UPDATE ai_gis_job SET snapshot_gap=false,last_heartbeat_at=now() WHERE job_id=? AND last_sequence=?",
                    job,snapshot.sequence());
        }
        catch (org.springframework.web.client.HttpClientErrorException.NotFound missing) {
            // Never resend a script after an ambiguous transport failure.
            event(job,new GisEvent(UUID.randomUUID(),job,Long.MAX_VALUE,"unknown",null,null,"MISSING_SNAPSHOT",null));
        } catch (org.springframework.web.client.RestClientException offline) {
            // Preserve the original claim until the next exceptional reconciliation.
        }
    }
}
