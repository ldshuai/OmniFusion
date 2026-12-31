package com.datacollect.ai.conversation;

import com.datacollect.ai.execution.UpstreamCancellation;
import com.datacollect.ai.gateway.DeerFlowSessionClient;
import com.datacollect.ai.gateway.DeerFlowSessionClient.DispatchIdentity;
import com.datacollect.ai.gateway.DeerFlowSessionClient.RunEvidence;
import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

/**
 * The transaction creating ai_run is the sole producer. Only ready can enter the POST path.
 * After sending, even a process death before the first byte is handled by read-only verification.
 */
@Service
public class RunDispatchService {
    private static final Logger log = LoggerFactory.getLogger(RunDispatchService.class);
    private static final int LIMIT = 8;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final FollowUpAccess access;
    private final DeerFlowSessionClient gateway;
    private final UpstreamCancellation cancellations;
    private final ObjectProvider<ConversationService> conversations;
    private final boolean enabled;
    private final UUID worker = UUID.randomUUID();
    private final ExecutorService pool = Executors.newFixedThreadPool(LIMIT);
    private final Semaphore capacity = new Semaphore(LIMIT);
    private final Set<Lease> active = ConcurrentHashMap.newKeySet();

    public RunDispatchService(JdbcTemplate jdbc, TransactionTemplate tx, ObjectMapper json, FollowUpAccess access,
                              DeerFlowSessionClient gateway, UpstreamCancellation cancellations,
                              ObjectProvider<ConversationService> conversations,
                              @Value("${omni.follow-up.dispatch-enabled:false}") boolean enabled) {
        this.jdbc=jdbc;
        this.tx=tx;
        this.json=json;
        this.access=access;
        this.gateway=gateway;
        this.cancellations=cancellations;
        this.conversations=conversations;
        this.enabled=enabled;
    }

    record Snapshot(long owner, UUID conversation, String thread, String project, String agent, String model,
                    String prompt, Map<String,Object> page, List<String> files, List<String> scopes, UUID gisEvent,
                    Map<String,Object> humanInputResponse, List<Map<String,Object>> resumeResponses) {}
    record Lease(UUID run, long generation, DispatchIdentity identity) {}

    boolean enabled() { return enabled; }

    void create(UUID run, long owner, UUID conversation, Map<String,Object> conv, String model, String prompt,
                Map<String,Object> page, List<String> files, List<String> scopes, String origin) {
        create(run, owner, conversation, conv, model, prompt, page, files, scopes, origin, null);
    }

    void create(UUID run, long owner, UUID conversation, Map<String,Object> conv, String model, String prompt,
                Map<String,Object> page, List<String> files, List<String> scopes, String origin,
                Map<String,Object> humanInputResponse) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("Missing admission transaction");
        Map<String,Object> safePage=new LinkedHashMap<>();
        for (var k:List.of("pageRef","tabId","revision","dirty","selection","routeKey","targetRef","withoutMemory","conversationId","approvalMode")) {
            if (page.get(k)!=null) safePage.put(k,page.get(k));
        }
        UUID job = page.get("gisEvent") instanceof UUID id ? id : null;
        String thread=(String)conv.get("thread_id");
        Snapshot snapshot=new Snapshot(owner,conversation,thread,(String)conv.get("project_id"),(String)conv.get("agent"),
                model,prompt,safePage,files,scopes,job,humanInputResponse,null);
        try {
            String body=json.writeValueAsString(snapshot);
            var sha=MessageDigest.getInstance("SHA-256");
            String digest=HexFormat.of().formatHex(sha.digest(body.getBytes(StandardCharsets.UTF_8)));
            String scope=gateway.dispatchScope()+"|"+owner+"|"+conversation+"|"+thread+"|"+run;
            String key=HexFormat.of().formatHex(sha.digest(scope.getBytes(StandardCharsets.UTF_8)));
            jdbc.update("""
                    INSERT INTO ai_run_dispatch(run_id,conversation_id,owner_id,origin,admission_key,request_digest,snapshot)
                    VALUES(?,?,?,?,?,?,?::jsonb)
                    """,run,conversation,owner,origin,key,digest,body);
        } catch (java.io.IOException | java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("无法持久化运行请求",e);
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { wake(run); }
        });
    }

    /**
     * 为审批恢复开启新一轮派发波次（wave + 1），重置 admission_key 与 upstream_run_id，
     * 避免与首轮 DeerFlow run_id 发生 Upstream identity conflict。
     */
    void prepareResume(UUID run, long owner, UUID conversation, String thread, String project, String agent,
                       String model, Map<String, Object> page, List<String> scopes,
                       List<Map<String, Object>> resumeResponses) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Missing approval resume transaction");
        }
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT wave, snapshot FROM ai_run_dispatch WHERE run_id = ? FOR UPDATE", run);
        int nextWave = existing.isEmpty() ? 1 : (((Number) existing.get(0).get("wave")).intValue() + 1);
        Map<String, Object> safePage = new LinkedHashMap<>();
        List<String> files = List.of();
        if (!existing.isEmpty() && existing.get(0).get("snapshot") != null) {
            try {
                Snapshot prev = json.readValue(existing.get(0).get("snapshot").toString(), Snapshot.class);
                if (prev.page != null) safePage.putAll(prev.page);
                if (prev.files != null) files = prev.files;
            } catch (Exception ignored) {}
        }
        if (page != null) {
            for (var k : List.of("pageRef","tabId","revision","dirty","selection","routeKey","targetRef","withoutMemory","conversationId","approvalMode")) {
                if (page.get(k) != null) safePage.put(k, page.get(k));
            }
        }
        Snapshot snapshot = new Snapshot(owner, conversation, thread, project, agent, model, "",
                safePage, files, scopes, null, null, resumeResponses);
        try {
            String body = json.writeValueAsString(snapshot);
            var sha = MessageDigest.getInstance("SHA-256");
            String digest = HexFormat.of().formatHex(sha.digest(body.getBytes(StandardCharsets.UTF_8)));
            String scope = gateway.dispatchScope() + "|" + owner + "|" + conversation + "|" + thread + "|" + run + "|w" + nextWave;
            String key = HexFormat.of().formatHex(sha.digest(scope.getBytes(StandardCharsets.UTF_8)));
            if (existing.isEmpty()) {
                jdbc.update("""
                        INSERT INTO ai_run_dispatch(run_id,conversation_id,owner_id,origin,admission_key,request_digest,snapshot,wave)
                        VALUES(?,?,?,'approval_resume',?,?,?::jsonb,?)
                        """, run, conversation, owner, key, digest, body, nextWave);
            } else {
                jdbc.update("""
                        UPDATE ai_run_dispatch
                        SET admission_key=?, request_digest=?, snapshot=?::jsonb, wave=?,
                            state='ready', interaction_state='unknown', upstream_run_id=NULL,
                            lease_owner=NULL, lease_until=NULL, attempt=0, next_at=now(),
                            last_error=NULL, generation=generation+1, updated_at=now()
                        WHERE run_id=?
                        """, key, digest, body, nextWave, run);
            }
        } catch (java.io.IOException | java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("无法持久化审批恢复派发请求", e);
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { wake(run); }
        });
    }

    @jakarta.annotation.PreDestroy
    void shutdown() { pool.shutdownNow(); }

    @Scheduled(fixedDelay=1500)
    void scan() {
        // Existing jobs must still be reconciled after admission is switched off.
        // A terminal write outside the normal dispatcher (e.g. the GIS timeout)
        // can win before the ready task is claimed. Never POST it, even if its
        // scheduled retry is far in the future. Sending/attached need evidence.
        jdbc.update("""
                UPDATE ai_run_dispatch d SET state='cancelled',interaction_state='clear',snapshot='{}',
                    generation=generation+1,lease_until=NULL,lease_owner=NULL,updated_at=now()
                FROM ai_run r WHERE d.run_id=r.id AND d.state='ready' AND r.state IN ('failed','cancelled')
                """);
        if (capacity.availablePermits()==0) return;
        jdbc.queryForList("""
                SELECT run_id FROM ai_run_dispatch
                WHERE (state NOT IN ('settled','cancelled') OR interaction_state NOT IN ('clear','pending_approval'))
                  AND next_at<=now() AND (lease_until IS NULL OR lease_until<=now())
                ORDER BY next_at LIMIT ?
                """,UUID.class,capacity.availablePermits()).forEach(this::wake);
    }

    private void wake(UUID run) {
        if (!capacity.tryAcquire()) return;
        try {
            pool.execute(() -> {
                try { process(run); }
                catch (Exception ex) { log.warn("派发任务等待重试 run={} reason={}",run,ex.getClass().getSimpleName()); }
                finally { capacity.release(); }
            });
        } catch (RejectedExecutionException e) {
            capacity.release();
            log.warn("派发工作器不可用，保留已提交任务 run={}",run);
        }
    }

    @Scheduled(fixedDelay=20000)
    void renew() {
        for (Lease lease:active) jdbc.update("""
                UPDATE ai_run_dispatch SET lease_until=now()+interval '60 seconds'
                WHERE run_id=? AND lease_owner=? AND generation=? AND lease_until>clock_timestamp()
                """,lease.run,worker,lease.generation);
    }

    void process(UUID run) {
        var rows=jdbc.queryForList("""
                WITH due AS (SELECT run_id FROM ai_run_dispatch
                    WHERE run_id=? AND (state NOT IN ('settled','cancelled') OR interaction_state NOT IN ('clear','pending_approval'))
                    AND next_at<=now() AND (lease_until IS NULL OR lease_until<=now()) FOR UPDATE SKIP LOCKED)
                UPDATE ai_run_dispatch d SET lease_owner=?,generation=generation+1,attempt=attempt+1,
                    lease_until=now()+interval '60 seconds',updated_at=now()
                FROM due WHERE d.run_id=due.run_id RETURNING d.*
                """,run,worker);
        if (rows.isEmpty()) return;
        var row=rows.get(0);
        var lease=new Lease(run,(long)row.get("generation"),
                new DispatchIdentity((String)row.get("admission_key"),run.toString(),(String)row.get("request_digest")));
        active.add(lease);
        try {
            var snapshot=json.readValue(row.get("snapshot").toString(),Snapshot.class);
            if (snapshot.gisEvent!=null) snapshot.page.put("gisEvent",snapshot.gisEvent);
            if ("ready".equals(row.get("state"))) {
                send(lease,snapshot);
            } else {
                reconcile(lease,snapshot,(String)row.get("upstream_run_id"));
            }
        } catch (Exception ex) {
            int attempt=(int)row.get("attempt");
            if (attempt==10) log.warn("派发多次核查未完成 run={} reason={}",run,ex.getClass().getSimpleName());
            long seconds=attempt>=10 ? 120 : Math.min(30,1L<<Math.min(5,attempt-1));
            jdbc.update("""
                    UPDATE ai_run_dispatch SET lease_owner=NULL,lease_until=NULL,
                        state=CASE WHEN state IN ('sending','attached') THEN 'verifying' ELSE state END,
                        last_error=?,next_at=now()+(? + random())*interval '1 second',updated_at=now()
                    WHERE run_id=? AND lease_owner=? AND generation=? AND lease_until>clock_timestamp()
                    """,ex.getClass().getSimpleName(),seconds,run,worker,lease.generation);
        } finally {
            active.remove(lease);
        }
    }

    private void send(Lease lease, Snapshot payload) {
        ConversationService service=conversations.getObject();
        try {
            var current=access.currentScopes(payload.owner);
            if (payload.scopes.isEmpty() || !current.containsAll(payload.scopes))
                throw new BusinessException(403,"原工具权限已变更");
            gateway.resolveAndValidateModel(payload.model);
            tx.executeWithoutResult(status -> {
                if (jdbc.queryForList("""
                        SELECT id FROM ai_conversation WHERE id=? AND owner_id=? AND thread_id=?
                        AND project_id IS NOT DISTINCT FROM ? AND agent=? AND deleted_at IS NULL AND NOT archived FOR UPDATE
                        """,payload.conversation,payload.owner,payload.thread,payload.project,payload.agent).isEmpty())
                    throw new BusinessException(403,"原会话已变更");
                boolean isResume = payload.resumeResponses != null && !payload.resumeResponses.isEmpty();
                if (!isResume) {
                    if (jdbc.update("""
                            UPDATE ai_run SET upstream_dispatched=true WHERE id=? AND conversation_id=? AND state='running'
                            AND upstream_dispatched=false
                            """,lease.run,payload.conversation)!=1) throw new IllegalStateException("Run changed");
                    service.validateOwnedAttachments(payload.owner,payload.conversation,payload.files);
                    // A referenced resource can disappear after placement and before the first network write.
                    var refs=jdbc.queryForList("""
                            SELECT payload->'resourceRefs' FROM ai_conversation_inbox
                            WHERE dispatched_run_id=? AND mode='follow_up'
                            """,String.class,lease.run);
                    for(String encoded:refs){
                        try {
                            List<Map<String,Object>> raw=json.readValue(encoded,new com.fasterxml.jackson.core.type.TypeReference<>(){});
                            var checked=service.normalizeAndCheckResourceRefs(raw);
                            if(checked.size()!=raw.size() || checked.stream().anyMatch(r->Boolean.TRUE.equals(r.get("stale"))))
                                throw new BusinessException(409,"资源引用已失效");
                        } catch(com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException invalid) {
                            throw new BusinessException(409,"资源引用无效");
                        }
                    }
                } else {
                    if (jdbc.queryForList("SELECT 1 FROM ai_run WHERE id=? AND conversation_id=? AND state='running' FOR UPDATE",
                            lease.run, payload.conversation).isEmpty()) {
                        throw new IllegalStateException("Run changed");
                    }
                }
                if (jdbc.update("""
                        UPDATE ai_run_dispatch SET state='sending',updated_at=now()
                        WHERE run_id=? AND state='ready' AND lease_owner=? AND generation=? AND lease_until>clock_timestamp()
                        """,lease.run,worker,lease.generation)!=1) throw new IllegalStateException("Lost dispatch lease");
            });
        } catch (BusinessException denied) {
            if (denied.getCode()>=500) throw denied;
            service.failDispatch(lease,"运行条件已变更，请核对权限、模型、附件和会话后重试");
            return;
        }
        service.executeDispatched(lease,payload,null);
    }

    private void reconcile(Lease lease,Snapshot payload,String upstream) {
        var evidence=gateway.inspectRun(payload.thread,payload.owner,lease.identity,upstream);
        if (upstream==null) attach(lease,evidence.upstreamId());
        if (!evidence.terminal()) throw new IllegalStateException("Awaiting terminal run");
        if (!jdbc.queryForList("SELECT id FROM ai_run WHERE id=? AND state='running'",lease.run).isEmpty()) {
            conversations.getObject().executeDispatched(lease,payload,evidence);
        } else {
            tx.executeWithoutResult(status -> {
                jdbc.queryForList("SELECT id FROM ai_conversation WHERE id=? FOR UPDATE",payload.conversation);
                // The checkpoint belongs to the thread. While a reply is in flight it may already
                // describe the next question. Only the reply's own terminal evidence can transfer it.
                if (!jdbc.queryForList("""
                        SELECT 1 FROM ai_conversation_inbox i JOIN ai_run_dispatch reply ON reply.run_id=i.dispatched_run_id
                        WHERE i.conversation_id=? AND i.mode='direct' AND i.target_run_id=?
                          AND (reply.state NOT IN ('settled','cancelled') OR reply.interaction_state<>'clear')
                        LIMIT 1
                        """,payload.conversation,lease.run).isEmpty()) {
                    deferCheck(lease);
                    return;
                }
                if (jdbc.update("""
                        UPDATE ai_run_dispatch SET lease_owner=NULL,lease_until=NULL,next_at=now()+interval '10 seconds',
                            last_error=NULL,updated_at=now()
                        WHERE run_id=? AND state='settled' AND interaction_state=? AND lease_owner=?
                          AND generation=? AND lease_until>clock_timestamp()
                        """,lease.run,evidence.interaction(),worker,lease.generation)==1) return;
                jdbc.update("""
                    UPDATE ai_inbox_schedule SET wake_at=now(),inbox_revision=inbox_revision+1 WHERE conversation_id=?
                    """,payload.conversation);
                settle(lease,evidence.interaction());
                // The original POST can finish before its delayed ID reaches a local stop.
                // The verified terminal result closes notification retries, not the business task.
                if (Set.of("success","error","timeout").contains(evidence.status())) {
                    jdbc.update("""
                            UPDATE ai_control_request q SET updated_at=now(),
                                result=result || jsonb_build_object('upstreamState','failed','upstreamTerminal',?::text)
                            FROM ai_run r
                            WHERE q.run_id=r.id AND r.id=? AND r.state='cancelled' AND r.upstream_run_id=?
                              AND q.result->>'upstreamState' IN ('pending','failed')
                              AND NOT jsonb_exists(q.result,'upstreamTerminal')
                            """,evidence.status(),lease.run,evidence.upstreamId());
                }
            });
        }
    }

    private void deferCheck(Lease lease) {
        jdbc.update("""
                UPDATE ai_run_dispatch SET lease_owner=NULL,lease_until=NULL,next_at=now()+interval '10 seconds'
                WHERE run_id=? AND lease_owner=? AND generation=? AND lease_until>clock_timestamp()
                """,lease.run,worker,lease.generation);
    }

    void attach(Lease lease,String upstream) {
        tx.executeWithoutResult(status -> {
            var ids=jdbc.queryForList("SELECT upstream_run_id FROM ai_run WHERE id=? FOR UPDATE",String.class,lease.run);
            if (ids.isEmpty() || (ids.get(0)!=null && !upstream.equals(ids.get(0))))
                throw new IllegalStateException("Upstream identity conflict");
            if (jdbc.update("""
                    UPDATE ai_run_dispatch SET upstream_run_id=?,state='attached',updated_at=now()
                    WHERE run_id=? AND lease_owner=? AND generation=? AND lease_until>clock_timestamp()
                        AND state IN ('sending','verifying','attached') AND (upstream_run_id IS NULL OR upstream_run_id=?)
                    """,upstream,lease.run,worker,lease.generation,upstream)!=1)
                throw new IllegalStateException("Lost dispatch lease");
            cancellations.receivedId(lease.run,upstream);
        });
    }

    void attachResume(Lease lease, String upstream) {
        tx.executeWithoutResult(status -> {
            if (jdbc.update("""
                    UPDATE ai_run_dispatch SET upstream_run_id=?, state='attached', updated_at=now()
                    WHERE run_id=? AND lease_owner=? AND generation=? AND lease_until>clock_timestamp()
                        AND state IN ('sending','verifying','attached')
                        AND (upstream_run_id IS NULL OR upstream_run_id=?)
                    """, upstream, lease.run, worker, lease.generation, upstream) != 1) {
                throw new IllegalStateException("Lost dispatch lease");
            }
            jdbc.update("UPDATE ai_run SET upstream_run_id=?, updated_at=now() WHERE id=?", upstream, lease.run);
        });
    }

    void fence(Lease lease) {
        if (jdbc.queryForList("""
                SELECT 1 FROM ai_run_dispatch WHERE run_id=? AND lease_owner=? AND generation=?
                AND lease_until>clock_timestamp() FOR UPDATE
                """,lease.run,worker,lease.generation).isEmpty()) throw new IllegalStateException("Lost dispatch lease");
    }

    void settle(Lease lease,String interaction) {
        if (jdbc.update("""
                UPDATE ai_run_dispatch SET state='settled',interaction_state=?,lease_owner=NULL,lease_until=NULL,
                  snapshot=CASE
                    WHEN ?='clear' THEN '{}'::jsonb
                    WHEN ?='pending_approval' THEN snapshot-'prompt'-'gisEvent'-'humanInputResponse'-'resumeResponses'
                    ELSE snapshot-'prompt'-'page'-'files'-'scopes'-'gisEvent'-'humanInputResponse'-'resumeResponses'
                  END,
                  last_error=NULL,updated_at=now(),next_at=now()+interval '10 seconds'
                WHERE run_id=? AND lease_owner=? AND generation=? AND lease_until>clock_timestamp()
                """,interaction,interaction,interaction,lease.run,worker,lease.generation)!=1)
            throw new IllegalStateException("Lost dispatch lease");
        // A ready cancellation or local validation failure never reached the Gateway.
        // Keep the predecessor answerable in those cases. Fence any concurrent old check.
        if (!"unknown".equals(interaction)) {
            jdbc.update("""
                    UPDATE ai_run_dispatch parent SET interaction_state='clear',snapshot='{}',generation=parent.generation+1,
                        lease_owner=NULL,lease_until=NULL,last_error=NULL,updated_at=now()
                    FROM ai_conversation_inbox i JOIN ai_run_dispatch reply ON reply.run_id=i.dispatched_run_id
                    WHERE reply.run_id=? AND reply.upstream_run_id IS NOT NULL AND i.mode='direct'
                      AND i.target_run_id=parent.run_id AND i.conversation_id=parent.conversation_id
                      AND parent.state='settled' AND parent.interaction_state='pending'
                    """,lease.run);
        }
    }
}
