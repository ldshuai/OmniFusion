package com.datacollect.ai.execution;

import com.datacollect.ai.gateway.DeerFlowSessionClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.UUID;

/** One short autocommit lease per notification. Never hold plan locks over HTTP. */
@Service
public class UpstreamCancellation {
    private static final Logger log = LoggerFactory.getLogger(UpstreamCancellation.class);
    private final JdbcTemplate jdbc;
    private final DeerFlowSessionClient gateway;

    public UpstreamCancellation(JdbcTemplate jdbc, DeerFlowSessionClient gateway) {
        this.jdbc = jdbc;
        this.gateway = gateway;
    }

    // Network timeouts must not block job heartbeats on the shared Spring scheduler.
    private final java.util.concurrent.ExecutorService worker = java.util.concurrent.Executors.newSingleThreadExecutor();
    private final java.util.concurrent.atomic.AtomicBoolean busy = new java.util.concurrent.atomic.AtomicBoolean();

    @jakarta.annotation.PreDestroy
    void close() { worker.shutdownNow(); }

    @Scheduled(fixedDelay = 1000)
    public void schedule() {
        if (!busy.compareAndSet(false,true)) return;
        worker.execute(() -> {
            try { drain(); }
            catch (RuntimeException ex) { log.warn("上游停止通知核查延后 {}",ex.getClass().getSimpleName()); }
            finally { busy.set(false); }
        });
    }

    public void drain() {
        for (int n=0; n<16; n++) {
            var rows = jdbc.queryForList("""
                    WITH due AS (
                        SELECT owner_id,request_id FROM ai_control_request
                        WHERE result->>'upstreamState'='pending' AND check_after<=now()
                        ORDER BY check_after LIMIT 1 FOR UPDATE SKIP LOCKED
                    )
                    UPDATE ai_control_request q SET check_after=now()+interval '30 seconds',attempts=attempts+1
                    FROM due d,ai_run r,ai_conversation c WHERE (q.owner_id,q.request_id)=(d.owner_id,d.request_id)
                    AND q.run_id=r.id AND r.conversation_id=c.id AND r.state='cancelled'
                    RETURNING q.owner_id,q.request_id,q.attempts,c.thread_id,r.upstream_run_id
                    """);
            if (rows.isEmpty()) return;
            var row = rows.get(0);
            int attempt = (int)row.get("attempts");
            UUID request = (UUID)row.get("request_id");
            Long owner = (Long)row.get("owner_id");
            String upstream = (String)row.get("upstream_run_id");
            boolean ok = upstream!=null && gateway.cancelConfirmed((String)row.get("thread_id"),upstream,owner);
            String state = ok ? "acknowledged" : attempt>=8 ? "failed" : "pending";
            int changed = jdbc.update("""
                    UPDATE ai_control_request SET result=jsonb_set(result,'{upstreamState}',to_jsonb(?::text)),
                        updated_at=now(),check_after=now()+? * interval '1 second'
                    WHERE owner_id=? AND request_id=? AND attempts=? AND result->>'upstreamState'='pending'
                    """,state,1 << Math.min(6,attempt),owner,request,attempt);
            if (changed>0 && "failed".equals(state)) log.warn("上游停止通知待人工核查 requestId={}",request);
        }
    }

    @org.springframework.transaction.annotation.Transactional
    public void receivedId(UUID run, String upstream) {
        // The run update serializes with cancellation. Wake an expired waiting task even after restart.
        var stopped = jdbc.queryForList("""
                UPDATE ai_run SET upstream_run_id=?,updated_at=now() WHERE id=? AND upstream_run_id IS NULL
                RETURNING state
                """,String.class,upstream,run);
        if (stopped.contains("cancelled")) jdbc.update("""
                UPDATE ai_control_request SET check_after=now(),attempts=0,
                  result=jsonb_set(result,'{upstreamState}','"pending"'),updated_at=now()
                WHERE run_id=? AND result->>'upstreamState' IN ('pending','failed')
                """,run);
    }
}
