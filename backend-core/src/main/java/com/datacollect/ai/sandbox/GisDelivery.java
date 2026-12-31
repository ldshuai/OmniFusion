package com.datacollect.ai.sandbox;

import com.datacollect.ai.conversation.ConversationService;
import com.datacollect.common.BusinessException;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;

@Component
public class GisDelivery {
    private static final org.slf4j.Logger log=LoggerFactory.getLogger(GisDelivery.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final GisJobs jobs;
    private final GisAccess access;
    private final ConversationService conversations;

    public GisDelivery(JdbcTemplate jdbc,TransactionTemplate tx,GisJobs jobs,GisAccess access,
                       ConversationService conversations) {
        this.jdbc=jdbc;
        this.tx=tx;
        this.jobs=jobs;
        this.access=access;
        this.conversations=conversations;
    }

    // The unique pending row survives HTTP disconnects and a busy conversation.
    @Scheduled(fixedDelay=2000)
    public void drain() {
        if (!access.enabled()) return;
        var pending=jdbc.queryForList("""
            SELECT p.job_id FROM ai_gis_resume p JOIN ai_gis_job j USING(job_id)
            WHERE NOT EXISTS(SELECT 1 FROM ai_run WHERE conversation_id=j.conversation_id AND state='running')
            ORDER BY p.created_at LIMIT 32
            """, UUID.class);
        for (UUID job:pending) {
            try { tx.executeWithoutResult(t->resume(job)); }
            catch (RuntimeException ex) { log.warn("GIS delivery deferred for {} ({})",job,ex.getClass().getSimpleName()); }
        }
    }

    private void resume(UUID job) {
        var rows=jdbc.queryForList("""
            SELECT j.*,c.agent,c.deleted_at,c.owner_id AS current_owner,c.thread_id AS current_thread,r.without_memory,
                   j.snapshot->>'error' AS error_code
            FROM ai_gis_job j JOIN ai_conversation c ON c.id=j.conversation_id JOIN ai_run r ON r.id=j.origin_run_id
            WHERE j.job_id=? AND j.delivery_state='pending_resume' AND j.completed_at IS NOT NULL
            FOR UPDATE OF j,c SKIP LOCKED
            """,job);
        if (rows.isEmpty()) return;
        var row=rows.get(0);
        UUID conversation=(UUID)row.get("conversation_id");
        // The candidate snapshot predates the lock. This also protects the notice-only path.
        if (!jdbc.queryForList("SELECT id FROM ai_run WHERE conversation_id=? AND state='running'",conversation).isEmpty()) return;
        long owner=(long)row.get("owner_id");
        boolean allowed=row.get("deleted_at")==null && Objects.equals(row.get("owner_id"),row.get("current_owner"))
                && Objects.equals(row.get("thread_id"),row.get("current_thread"))
                && Set.of("data-governance","data-governance-private").contains(row.get("agent"));
        try { access.actor(owner); }
        catch (BusinessException denied) { allowed=false; }
        if (!allowed) {
            jdbc.update("UPDATE ai_gis_job SET delivery_state='suppressed' WHERE job_id=?",job);
        } else if (row.get("resume_run_id")!=null || !GisArtifacts.forJob(jdbc,job).isEmpty()) {
            UUID message=conversations.saveGisNotice((UUID)row.get("conversation_id"),job,
                    (String)row.get("execution_state"),(String)row.get("error_code"));
            jdbc.update("UPDATE ai_gis_job SET delivery_state='delivered',message_id=?,delivered_at=now() WHERE job_id=?",
                    message,job);
        } else {
            var run=conversations.startGisResume(owner,(UUID)row.get("conversation_id"),job,
                    (String)row.get("execution_state"),(boolean)row.get("without_memory"));
            if (run==null) return;
            jdbc.update("UPDATE ai_gis_job SET delivery_state='resuming',resume_run_id=? WHERE job_id=?",run,job);
        }
        jdbc.update("DELETE FROM ai_gis_resume WHERE job_id=?",job);
        conversations.wakeAfterGisDelivery(conversation);
    }

    // Snapshot requests can block on an offline Runner. Keep the shared heartbeat scheduler free.
    private final java.util.concurrent.ExecutorService recovery=java.util.concurrent.Executors.newSingleThreadExecutor();
    private final java.util.concurrent.atomic.AtomicBoolean reconciling=new java.util.concurrent.atomic.AtomicBoolean();

    @jakarta.annotation.PreDestroy
    void close() { recovery.shutdownNow(); }

    @Scheduled(fixedDelayString="${GIS_RECONCILE_INTERVAL_SECONDS:60}", timeUnit=java.util.concurrent.TimeUnit.SECONDS)
    public void scheduleRecovery() {
        if (!access.enabled() || !reconciling.compareAndSet(false,true)) return;
        recovery.execute(()->{
            try { reconcile(); }
            catch (RuntimeException ex) { log.warn("GIS recovery deferred ({})",ex.getClass().getSimpleName()); }
            finally { reconciling.set(false); }
        });
    }

    public void reconcile() {
        if (!access.enabled()) return;
        // A dead Core cannot complete its run. Live instances renew every 25 seconds.
        jdbc.queryForList("""
            SELECT r.id FROM ai_run r
            WHERE state='running' AND updated_at < now()-interval '3 minutes'
            AND EXISTS (SELECT 1 FROM ai_gis_job j WHERE (j.origin_run_id=r.id OR j.resume_run_id=r.id)
                AND j.delivery_state IN ('waiting','pending_resume','inline','resuming'))
            """,UUID.class).forEach(conversations::expireGisRun);
        jdbc.update("""
            WITH interrupted AS (
                UPDATE ai_gis_job j SET delivery_state=CASE WHEN r.state='failed' THEN 'pending_resume' ELSE 'suppressed' END
                FROM ai_run r WHERE j.delivery_state='resuming' AND r.id=j.resume_run_id AND r.state<>'running'
                RETURNING j.job_id,j.delivery_state
            )
            INSERT INTO ai_gis_resume(job_id) SELECT job_id FROM interrupted WHERE delivery_state='pending_resume'
            ON CONFLICT DO NOTHING
            """);
        var overdue=jdbc.queryForList("""
            SELECT job_id FROM ai_gis_job j WHERE (delivery_state='waiting' AND wait_until<=now())
            OR (delivery_state='inline' AND message_id IS NULL AND
                NOT EXISTS(SELECT 1 FROM ai_run WHERE id=j.origin_run_id AND state='running'))
            """,UUID.class);
        overdue.forEach(jobs::background);
        var stale=jdbc.queryForList("""
            SELECT job_id FROM ai_gis_job WHERE execution_state IN ('queued','running')
            AND (snapshot_gap OR last_heartbeat_at < now()-interval '90 seconds') ORDER BY last_heartbeat_at LIMIT 32
            """,UUID.class);
        for (UUID job:stale) {
            try { jobs.reconcile(job); }
            catch (RuntimeException e) { log.warn("GIS snapshot unavailable for {}",job); }
        }
    }
}
