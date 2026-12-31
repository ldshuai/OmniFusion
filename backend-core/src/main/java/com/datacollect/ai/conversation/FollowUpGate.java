package com.datacollect.ai.conversation;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Business dependencies of one FIFO batch. Caller owns the conversation lock. */
@Service
public class FollowUpGate {
    public record Decision(String state, String reasonCode, List<String> blockerIds,
                           boolean canDrain, boolean cancelled) {}

    private final JdbcTemplate jdbc;

    public FollowUpGate(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Oldest source first. The last source alone determines the onAbort policy. */
    public Decision evaluate(UUID conversationId, List<UUID> sources) {
        if (sources.isEmpty()) {
            return new Decision("held", "OUTCOME_UNKNOWN", List.of("MISSING_SOURCE"), false, false);
        }
        var result = new Assessment();
        jdbc.query(FACTS, statement -> {
            statement.setObject(1, conversationId);
            statement.setArray(2, statement.getConnection().createArrayOf("uuid", sources.toArray()));
        }, rs -> {
            result.add(rs.getString("kind"), rs.getString("object_key"), rs.getString("state"),
                    rs.getBoolean("latest"), rs.getBoolean("related"));
        });
        return result.decision();
    }

    // One snapshot for all dependencies. Never acquire plan/step locks from inside a conversation lock.
    // Include every run of a bound plan, even if continued in another conversation. For unrelated
    // turns of this conversation only in-flight work matters: historical failures belong to their batch.
    private static final String FACTS = """
        WITH input AS (SELECT ?::uuid cid, ?::uuid[] ids),
        source AS (
            SELECT u.id,u.id=i.ids[cardinality(i.ids)] AS latest,r.plan_id
            FROM input i CROSS JOIN unnest(i.ids) u(id)
            LEFT JOIN ai_run r ON r.id=u.id AND r.conversation_id=i.cid
        ), plans AS (
            SELECT p.*,EXISTS(SELECT 1 FROM source s WHERE s.plan_id=p.id AND s.latest) latest
            FROM ai_plan p WHERE p.id IN (SELECT plan_id FROM source)
        ), runs AS (
            SELECT r.*, s.id IS NOT NULL direct, coalesce(s.latest,p.latest,false) latest,
                   s.id IS NOT NULL OR p.id IS NOT NULL AS related
            FROM ai_run r CROSS JOIN input i
            LEFT JOIN source s ON r.id=s.id
            LEFT JOIN plans p ON p.id=r.plan_id
            WHERE r.conversation_id=i.cid OR p.id IS NOT NULL
        ), steps AS (
            SELECT s.*,p.latest FROM ai_step s JOIN plans p ON p.id=s.plan_id
        ), receipts AS (
            SELECT o.*,coalesce(r.latest,s.latest,false) latest,coalesce(r.related,false) OR s.id IS NOT NULL related,
                   s.instance_ref step_ref,
                   -- Spider and quality reruns return the parent in data.instanceId.
                   -- Only the nested result identifies the actual new execution.
                   CASE WHEN o.tool='ops_rerun' AND o.receipt#>>'{data,taskType}' IN ('SPIDER','QUALITY')
                          THEN (CASE WHEN o.receipt#>>'{data,taskType}'='SPIDER' THEN 'crawl:' ELSE 'task:' END)
                               || (o.receipt#>>'{data,result,instanceId}')
                        WHEN o.tool='quality_run_plan' THEN 'task:' || (o.receipt#>>'{data,instanceId}')
                   END result_ref
            FROM ai_operation o LEFT JOIN runs r ON r.id=o.run_id LEFT JOIN steps s ON s.id=o.step_id
            WHERE r.id IS NOT NULL OR s.id IS NOT NULL
        ), ops AS (
            SELECT o.*,coalesce(receipt->>'instanceRef',receipt#>>'{data,instanceRef}',result_ref,step_ref) ref,
                   coalesce(receipt->>'executionId',receipt#>>'{data,executionId}') execution
            FROM receipts o
        ), refs AS (
            SELECT id,ref,latest,related FROM ops WHERE ref IS NOT NULL
            UNION ALL
            SELECT id,instance_ref,latest,true FROM steps WHERE instance_ref IS NOT NULL
        ), instances AS (
            SELECT *,CASE WHEN split_part(ref,':',2) ~ '^[0-9]{1,18}$'
                     THEN split_part(ref,':',2)::bigint END instance_id
            FROM refs WHERE ref LIKE 'task:%' OR ref LIKE 'crawl:%' OR ref LIKE 'export:%'
        )
        SELECT 'source' kind,s.id::text object_key,'unknown' state,false latest,true related
        FROM source s WHERE NOT EXISTS(SELECT 1 FROM runs r,input i WHERE r.id=s.id AND r.conversation_id=i.cid)
        UNION ALL
        SELECT 'run',r.id::text,
               CASE WHEN r.state='waiting_approval' THEN 'running'
                 WHEN r.state='cancelled' AND EXISTS(
                   SELECT FROM ai_control_request q WHERE q.run_id=r.id AND q.result->>'upstreamState'='failed'
                     AND q.result->>'upstreamTerminal' IN ('success','error','timeout'))
                 THEN 'failed'
                 WHEN r.direct AND r.state='done' AND NOT EXISTS(
                   SELECT 1 FROM ai_message m WHERE m.id=r.answer_message_id AND m.conversation_id=r.conversation_id
                     AND m.role='assistant' AND (m.body ~ '[^[:space:]]' OR m.artifacts<>'[]'::jsonb))
                 THEN 'no_answer' ELSE r.state END,r.latest AND r.direct,r.direct
        FROM runs r WHERE r.direct OR r.state IN ('running','waiting_approval')
        UNION ALL
        -- A plan continued in a different conversation may finish locally before
        -- its upstream dispatch or approval has been reconciled in that thread.
        SELECT 'dispatch',r.id::text,'unknown',false,true
        FROM runs r JOIN ai_run_dispatch d ON d.run_id=r.id CROSS JOIN input i
        WHERE r.related AND r.conversation_id<>i.cid AND r.state NOT IN ('running','waiting_approval')
          AND (d.state NOT IN ('settled','cancelled') OR d.interaction_state<>'clear')
        UNION ALL
        SELECT 'plan',p.id::text||':'||p.revision,
               CASE WHEN p.state IN ('planned','running') AND (
                       EXISTS(SELECT 1 FROM runs r WHERE r.plan_id=p.id AND r.state IN ('running','waiting_approval'))
                       OR EXISTS(SELECT 1 FROM steps s WHERE s.plan_id=p.id AND s.state IN ('accepted','running'))
                       OR EXISTS(SELECT 1 FROM ops o JOIN runs r ON o.run_id=r.id
                                 WHERE r.plan_id=p.id AND o.state IN ('pending','accepted')))
                    THEN 'active'
                    WHEN p.state IN ('planned','running') THEN 'unfinished' ELSE p.state END,p.latest,true
        FROM plans p
        UNION ALL
        SELECT 'step',s.id::text,s.state,s.latest,true FROM steps s WHERE s.state<>'pending'
        UNION ALL
        SELECT 'step',s.id::text,'unfinished',s.latest,true FROM steps s JOIN plans p ON p.id=s.plan_id
        WHERE s.state='pending' AND p.state NOT IN ('planned','running')
        UNION ALL
        SELECT 'operation',id::text,
               CASE WHEN ref<>step_ref OR ref<>result_ref OR ref<>receipt#>>'{data,instanceRef}'
                          OR execution<>receipt#>>'{data,executionId}' THEN 'unknown'
                    WHEN state IN ('succeeded','accepted') AND NOT coalesce(CASE tool
                         WHEN 'etl_run_pipeline' THEN ref LIKE 'task:%'
                         WHEN 'quality_run_plan' THEN ref LIKE 'task:%'
                         WHEN 'spider_run' THEN ref LIKE 'crawl:%'
                         WHEN 'ops_rerun' THEN ref LIKE 'task:%' OR ref LIKE 'crawl:%'
                         WHEN 'portal_submit_async_export' THEN ref LIKE 'export:%'
                         ELSE true END,false) THEN 'unknown'
                    WHEN state='accepted' AND ref IS NULL AND tool NOT IN ('realtime_start','realtime_stop')
                    THEN 'unknown' ELSE state END,latest,related
        FROM ops
        UNION ALL
        SELECT 'ref',id::text,'unknown',false,related
        FROM refs WHERE ref !~ '^(task|crawl|export|stream):[0-9]+$'
        UNION ALL
        SELECT 'instance',i.id::text||':'||i.ref,lower(coalesce(t.status,e.status,'unknown')),i.latest,i.related
        FROM instances i
        LEFT JOIN task_instance t ON t.id=i.instance_id AND i.ref IN ('task:'||t.id,'crawl:'||t.id)
        LEFT JOIN data_export_job e ON e.id=i.instance_id AND i.ref='export:'||e.id
        UNION ALL
        SELECT 'stream',o.id::text,
               CASE WHEN o.tool='realtime_stop' AND e.state='cancelled' AND o.state='succeeded'
                    THEN 'succeeded' ELSE coalesce(e.state,'unknown') END,o.latest,o.related
        FROM ops o LEFT JOIN ai_stream_execution e ON e.owner_id=o.owner_id
            AND ((o.tool='realtime_start' AND e.operation_id=o.id AND e.step_id IS NOT DISTINCT FROM o.step_id)
                  OR (o.tool='realtime_stop' AND o.execution=e.execution_id::text))
            AND (o.execution IS NULL OR o.execution=e.execution_id::text)
            AND (o.ref IS NULL OR o.ref='stream:'||e.job_id)
        WHERE (o.tool IN ('realtime_start','realtime_stop') OR o.ref LIKE 'stream:%')
          AND (o.state IN ('accepted','succeeded','unknown') OR e.execution_id IS NOT NULL)
        UNION ALL
        SELECT 'stream',s.id::text,'unknown',s.latest,true FROM steps s
        WHERE s.instance_ref LIKE 'stream:%' AND NOT EXISTS(SELECT 1 FROM ops o WHERE o.step_id=s.id)
        UNION ALL
        SELECT 'control',q.request_id::text,
               CASE WHEN q.result->>'upstreamState'='failed' OR q.result->>'stopState'='unknown'
                    THEN 'unknown' ELSE 'pending' END,
               EXISTS(SELECT FROM source s WHERE s.latest AND (s.id=q.run_id OR s.plan_id=q.plan_id))
                 OR EXISTS(SELECT FROM ops o WHERE o.latest AND o.id=q.operation_id),true
        FROM ai_control_request q,input i
        WHERE (q.conversation_id=i.cid OR q.run_id IN (SELECT id FROM runs) OR q.plan_id IN (SELECT id FROM plans)
               OR q.operation_id IN (SELECT id FROM ops))
          AND (q.result->>'upstreamState'='pending' OR q.result->>'stopState' IN ('requested','unknown')
               OR (q.result->>'upstreamState'='failed' AND coalesce(q.result->>'upstreamTerminal','')
                   NOT IN ('success','error','timeout')))
        UNION ALL
        SELECT 'gis',j.job_id::text,j.execution_state,false,true
        FROM ai_gis_job j WHERE j.execution_state<>'staged' AND EXISTS(
            SELECT 1 FROM runs r WHERE r.related AND r.id IN (j.origin_run_id,j.resume_run_id,j.stage_run_id))
        UNION ALL
        SELECT 'resume',j.resume_run_id::text,r.state,false,true
        FROM ai_gis_job j JOIN ai_run r ON r.id=j.resume_run_id
        WHERE j.origin_run_id IN (SELECT id FROM runs WHERE related)
        UNION ALL
        SELECT 'delivery',j.job_id::text,'pending',false,true
        FROM ai_gis_job j,input i WHERE (j.conversation_id=i.cid OR j.origin_run_id IN (SELECT id FROM runs WHERE related))
          AND (j.delivery_state IN ('waiting','inline','pending_resume','resuming')
               OR EXISTS(SELECT 1 FROM ai_gis_resume x WHERE x.job_id=j.job_id))
        """;

    private static final Set<String> SUCCESS = Set.of("done","succeeded","success","completed");
    private static final Set<String> WAIT = Set.of("running","queued","pending","submitted","accepted","active");
    private static final Set<String> FAILURE = Set.of("cancelled","stopped","failed","error","unfinished","no_answer");

    private static final class Assessment {
        private final Set<String> blockers = new TreeSet<>();
        private boolean unknown, waiting, failed, cancelled, cancellationUnconfirmed;
        private String failureReason, waitReason;

        void add(String kind, String key, String state, boolean latest, boolean related) {
            if (SUCCESS.contains(state)) return;
            // A local stop is recorded before the asynchronous cancellation acknowledgement.
            if (latest && "control".equals(kind)) cancellationUnconfirmed = true;
            boolean inFlight = WAIT.contains(state);
            if (!related && !inFlight) return;
            // Opaque, deterministic confirmation keys. A change of object or outcome invalidates the grant.
            blockers.add(UUID.nameUUIDFromBytes((kind + ":" + key + ":" + state)
                    .getBytes(StandardCharsets.UTF_8)).toString());
            if (inFlight) {
                waiting = true;
                String reason = switch (kind) {
                    case "delivery" -> "GIS_PENDING";
                    case "run" -> "RUN_ACTIVE";
                    case "control" -> "CONTROL_PENDING";
                    default -> "BUSINESS_PENDING";
                };
                if (waitReason == null || "GIS_PENDING".equals(reason)) waitReason = reason;
            } else if (FAILURE.contains(state)) {
                failed = true;
                boolean aborted = "cancelled".equals(state) || "stopped".equals(state);
                if (latest && aborted) cancelled = true;
                if (failureReason == null || cancelled) {
                    failureReason = cancelled ? "PREDECESSOR_CANCELLED" : switch (state) {
                        case "no_answer" -> "NO_ANSWER";
                        case "unfinished" -> "PLAN_UNFINISHED";
                        default -> "run".equals(kind) ? "RUN_FAILED" : "BUSINESS_FAILED";
                    };
                }
            } else {
                unknown = true;
            }
        }

        Decision decision() {
            String state = unknown || failed ? "held" : waiting ? "waiting" : "ready";
            String reason = unknown ? "OUTCOME_UNKNOWN" : failed ? failureReason : waitReason;
            if (cancelled && cancellationUnconfirmed) {
                return new Decision(unknown ? "held" : "waiting", unknown ? "OUTCOME_UNKNOWN" : "CONTROL_PENDING",
                        List.copyOf(blockers), false, false);
            }
            return new Decision(state, reason, List.copyOf(blockers), failed && !unknown && !waiting, cancelled);
        }
    }
}
