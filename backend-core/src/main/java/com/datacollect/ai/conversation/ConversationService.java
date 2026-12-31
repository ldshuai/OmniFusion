package com.datacollect.ai.conversation;

import com.datacollect.ai.execution.PlanService;
import com.datacollect.ai.execution.PlanStateTransitions;
import com.datacollect.ai.execution.ExecutionControlService;
import com.datacollect.ai.execution.UpstreamCancellation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.datacollect.ai.sandbox.GisArtifacts;
import com.datacollect.ai.sql.SqlAnalysisArtifacts;
import com.datacollect.ai.sql.SqlResultSnapshots;
import com.datacollect.ai.sandbox.GisJobFeed;
import com.datacollect.ai.gateway.DeerFlowSessionClient;
import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/**
 * 统一会话、消息投影、运行及 SSE 事件流服务（P04）。
 * 浏览器不直接接触 DeerFlow thread_id / upstream_run_id 或任何凭据。
 */
@Service
public class ConversationService {
    private static final Logger log = LoggerFactory.getLogger(ConversationService.class);
    private static final int MAX_REPLAY_WINDOW = 500;

    public record RunHandle(UUID runId, String eventsUrl, boolean reused) {}

    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private FollowUpService followUps;
    private final JdbcTemplate jdbc;
    private final DeerFlowSessionClient deerFlow;
    private final PlanService planService;
    private final ObjectMapper objectMapper;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.transaction.support.TransactionTemplate transactions;

    @org.springframework.beans.factory.annotation.Autowired
    private GisJobFeed gisFeed;

    @org.springframework.beans.factory.annotation.Autowired
    private ExecutionControlService controls;
    @org.springframework.beans.factory.annotation.Autowired
    private UpstreamCancellation notifications;

    @org.springframework.beans.factory.annotation.Autowired
    private RunDispatchService runDispatch;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private ApprovalService approvals;

    private final Set<UUID> liveRuns = ConcurrentHashMap.newKeySet();
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final Map<UUID, CopyOnWriteArrayList<SseEmitter>> emitters = new ConcurrentHashMap<>();

    public ConversationService(JdbcTemplate jdbc, DeerFlowSessionClient deerFlow, PlanService planService, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.deerFlow = deerFlow;
        this.planService = planService;
        this.objectMapper = objectMapper;
    }

    @Scheduled(fixedDelay = 25000L)
    public void sendRunHeartbeats() {
        for (UUID run : liveRuns) {
            jdbc.update("""
                    UPDATE ai_run SET updated_at=now() WHERE id=? AND state='running'
                    AND EXISTS (SELECT 1 FROM ai_gis_job WHERE (origin_run_id=? OR resume_run_id=?)
                                AND delivery_state IN ('waiting','pending_resume','inline','resuming'))
                    """,run,run,run);
        }
        for (Map.Entry<UUID, CopyOnWriteArrayList<SseEmitter>> entry : emitters.entrySet()) {
            for (SseEmitter em : entry.getValue()) {
                try {
                    em.send(SseEmitter.event().comment("heartbeat"));
                } catch (Exception ex) {
                    removeEmitter(entry.getKey(), em);
                }
            }
        }
    }

    private final Map<SseEmitter,Long> delivered = new ConcurrentHashMap<>();

    // A dispatch lease can belong to another node, including after a restart.
    // Use the same durable seq for local push, remote catch-up and browser replay.
    @Scheduled(fixedDelay=1500)
    public void deliverRemoteCancellations() {
        for(UUID run:emitters.keySet()){
            synchronized(streamLock(run)){
                var subscribers=emitters.get(run);
                if(subscribers==null || subscribers.isEmpty())continue;
                long after=subscribers.stream().mapToLong(em->delivered.getOrDefault(em,0L)).min().orElse(0);
                for(var ev:jdbc.queryForList("""
                        SELECT seq,kind,payload FROM ai_event WHERE run_id=? AND seq>? ORDER BY seq LIMIT 512
                        """,run,after)){
                    notifySubscribers(run,((Number)ev.get("seq")).longValue(),(String)ev.get("kind"),ev.get("payload"));
                }
            }
        }
    }

    public List<DeerFlowSessionClient.ModelOption> listModels() {
        return deerFlow.listAllowedModels();
    }

    public Map<String, Object> createConversation(Long ownerId, String title, String modelId) {
        return createConversation(ownerId, title, modelId, null);
    }

    public Map<String, Object> createConversation(Long ownerId, String title, String modelId, String projectId) {
        String validModel = deerFlow.resolveAndValidateModel(modelId);
        String cleanProjectId = (projectId == null || projectId.isBlank()) ? null : projectId.trim();
        String threadId = "omni-" + UUID.randomUUID();
        // 后端先建线程，失败时不展示可用会话（P04 契约）
        String confirmedThreadId = deerFlow.createThread(threadId, Map.of("owner_id", ownerId), cleanProjectId, ownerId);
        UUID id = UUID.randomUUID();
        String safeTitle = (title == null || title.isBlank()) ? "新会话" : truncate(title.trim(), 80);

        jdbc.update(
                "INSERT INTO ai_conversation (id, owner_id, thread_id, agent, model, title, revision, pinned, archived, project_id) " +
                "VALUES (?, ?, ?, 'data-governance', ?, ?, 1, false, false, ?)",
                id, ownerId, confirmedThreadId, validModel, safeTitle, cleanProjectId
        );
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id.toString());
        out.put("title", safeTitle);
        out.put("modelId", validModel);
        out.put("revision", 1L);
        out.put("projectId", cleanProjectId);
        return out;
    }

    public Map<String, Object> listConversations(Long ownerId, String query, Boolean archived, int limit) {
        return listConversations(ownerId, query, null, archived, null, null, limit);
    }

    public Map<String, Object> listConversations(Long ownerId, String query, String cursor, Boolean archived, int limit) {
        return listConversations(ownerId, query, cursor, archived, null, null, limit);
    }

    public Map<String, Object> listConversations(
            Long ownerId,
            String query,
            String cursor,
            Boolean archived,
            String projectId,
            Boolean unassignedOnly,
            int limit
    ) {
        int offset = 0;
        if (cursor != null && !cursor.isBlank()) {
            try { offset = Math.max(0, Integer.parseInt(cursor.trim())); } catch (NumberFormatException ignored) {}
        }
        StringBuilder sql = new StringBuilder(
                "SELECT id, title, model, revision, pinned, archived, project_id, created_at, updated_at " +
                "FROM ai_conversation WHERE owner_id = ? AND deleted_at IS NULL ");
        List<Object> params = new ArrayList<>();
        params.add(ownerId);
        if (archived != null) {
            sql.append("AND archived = ? ");
            params.add(archived);
        }
        if (projectId != null && !projectId.isBlank()) {
            sql.append("AND project_id = ? ");
            params.add(projectId.trim());
        } else if (Boolean.TRUE.equals(unassignedOnly)) {
            sql.append("AND project_id IS NULL ");
        }
        if (query != null && !query.isBlank()) {
            sql.append("AND (title ILIKE ? OR EXISTS (SELECT 1 FROM ai_message m WHERE m.conversation_id = ai_conversation.id AND m.body ILIKE ?)) ");
            String kw = "%" + query.trim() + "%";
            params.add(kw);
            params.add(kw);
        }
        int safeLimit = Math.min(100, Math.max(1, limit));
        sql.append("ORDER BY pinned DESC, updated_at DESC LIMIT ? OFFSET ?");
        params.add(safeLimit + 1);
        params.add(offset);

        List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), params.toArray());
        boolean hasMore = rows.size() > safeLimit;
        List<Map<String, Object>> pageRows = hasMore ? rows.subList(0, safeLimit) : rows;
        List<Map<String, Object>> items = pageRows.stream().map(this::toPublicConversation).toList();
        String nextCursor = hasMore ? String.valueOf(offset + safeLimit) : "";
        return Map.of("items", items, "nextCursor", nextCursor);
    }

    public Map<String, Object> moveConversationToProject(Long ownerId, UUID conversationId, String projectId) {
        Map<String, Object> conv = requireOwnedConversation(ownerId, conversationId);
        String cleanProjectId = (projectId == null || projectId.isBlank()) ? null : projectId.trim();
        String threadId = String.valueOf(conv.get("thread_id"));
        if(followUps!=null)followUps.reserveMove(ownerId,conversationId);
        try {
        deerFlow.setThreadProject(threadId, cleanProjectId, ownerId);
        long newRev = ((Number) conv.get("revision")).longValue() + 1;
        jdbc.update(
                "UPDATE ai_conversation SET project_id = ?, revision = ?, updated_at = NOW() WHERE id = ? AND owner_id = ?",
                cleanProjectId, newRev, conversationId, ownerId
        );
        return toPublicConversation(requireOwnedConversation(ownerId, conversationId));
        } finally {
            if(followUps!=null)followUps.releaseMove(conversationId);
        }
    }

    public void detachConversationsByProject(String projectId) {
        if (projectId == null || projectId.isBlank()) return;
        jdbc.update(
                "UPDATE ai_conversation SET project_id = NULL, revision = revision + 1, updated_at = NOW() WHERE project_id = ?",
                projectId.trim()
        );
    }

    public String findOwnedThreadId(Long ownerId, UUID conversationId) {
        Map<String, Object> conv = requireOwnedConversation(ownerId, conversationId);
        return String.valueOf(conv.get("thread_id"));
    }

    public Map<String, Map<String, Object>> mapThreadIdsToConversations(Long ownerId, Collection<String> threadIds) {
        if (threadIds == null || threadIds.isEmpty()) return Map.of();
        List<String> ids = threadIds.stream().filter(s -> s != null && !s.isBlank()).distinct().toList();
        if (ids.isEmpty()) return Map.of();
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        List<Object> params = new ArrayList<>();
        params.add(ownerId);
        params.addAll(ids);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, thread_id, title, project_id FROM ai_conversation WHERE owner_id = ? AND deleted_at IS NULL AND thread_id IN (" + placeholders + ")",
                params.toArray()
        );
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            out.put(String.valueOf(r.get("thread_id")), Map.of(
                    "conversationId", String.valueOf(r.get("id")),
                    "title", r.get("title") == null ? "新会话" : String.valueOf(r.get("title"))
            ));
        }
        return out;
    }

    @org.springframework.transaction.annotation.Transactional(readOnly=true, isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Map<String, Object> getMessages(Long ownerId, UUID conversationId, Long beforeOrdinal, int limit) {
        requireOwnedConversation(ownerId, conversationId);
        int safeLimit = Math.min(200, Math.max(1, limit));
        List<Map<String, Object>> rows;
        if (beforeOrdinal != null && beforeOrdinal > 0) {
            rows = jdbc.queryForList(
                    "SELECT id, ordinal, role, body, artifacts, created_at FROM ai_message " +
                    "WHERE conversation_id = ? AND ordinal < ? ORDER BY ordinal DESC LIMIT ?",
                    conversationId, beforeOrdinal, safeLimit
            );
        } else {
            rows = jdbc.queryForList(
                    "SELECT id, ordinal, role, body, artifacts, created_at FROM ai_message " +
                    "WHERE conversation_id = ? ORDER BY ordinal DESC LIMIT ?",
                    conversationId, safeLimit
            );
        }
        List<Map<String, Object>> ordered = new ArrayList<>(rows);
        Collections.reverse(ordered);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : ordered) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", String.valueOf(r.get("id")));
            item.put("ordinal", r.get("ordinal"));
            item.put("role", r.get("role"));
            item.put("body", r.get("body"));
            item.put("artifacts", parseJsonList(r.get("artifacts")));
            item.put("createdAt", r.get("created_at") == null ? "" : r.get("created_at").toString());
            items.add(item);
        }

        // Attach activity to the originating user message, including failed runs without an answer.
        if (!ordered.isEmpty()) {
            var turns = jdbc.queryForList("""
                    SELECT r.id, r.basis_message_id, r.state,
                      extract(epoch FROM (r.updated_at-r.created_at))*1000 AS duration,
                      (SELECT jsonb_agg(jsonb_build_object('kind',e.kind,'data',e.payload) ORDER BY e.seq)
                       FROM ai_event e WHERE e.run_id=r.id AND e.kind IN
                       ('tool.started','tool.result','artifact','run.failed','plan.step','clarification.required','approval.required','approval.resolved')) AS events,
                      (SELECT e.payload->'tokenUsage'
                       FROM ai_event e WHERE e.run_id=r.id AND e.kind IN ('run.done','run.failed')
                       AND e.payload->'tokenUsage' IS NOT NULL
                       ORDER BY e.seq DESC LIMIT 1) AS token_usage,
                      (SELECT jsonb_agg(jsonb_build_object('tool',o.tool,'state',o.state,'id',o.id,
                           'target',o.target_ref,'instanceRef',o.receipt->>'instanceRef') ORDER BY o.created_at)
                       FROM ai_operation o WHERE o.run_id=r.id AND o.owner_id=?) AS operations
                    FROM ai_run r JOIN ai_message m ON m.id=r.basis_message_id
                    WHERE r.conversation_id=? AND m.conversation_id=? AND m.ordinal BETWEEN ? AND ?
                    """,ownerId,conversationId,conversationId,ordered.get(0).get("ordinal"),
                    ordered.get(ordered.size()-1).get("ordinal"));
            Map<String,Map<String,Object>> byMessage = new HashMap<>();
            for (var item:items) byMessage.put(item.get("id").toString(),item);
            for (var row:turns) {
                var item=byMessage.get(row.get("basis_message_id").toString());
                if(item!=null) {
                    Map<String, Object> turnMap = new LinkedHashMap<>();
                    turnMap.put("state", row.get("state"));
                    turnMap.put("duration", row.get("duration"));
                    turnMap.put("events", parseJsonList(row.get("events")));
                    turnMap.put("operations", parseJsonList(row.get("operations")));
                    Map<String, Object> usage = parseJsonMap(row.get("token_usage"));
                    if (usage != null && !usage.isEmpty()) {
                        turnMap.put("tokenUsage", usage);
                    }
                    item.put("turn", turnMap);
                }
            }
        }

        if (items.stream().anyMatch(m -> !((List<?>)m.get("artifacts")).isEmpty())) {
            var files = jdbc.queryForList("""
                    SELECT a.id,a.resource_ref,f.name FROM ai_attachment a
                    JOIN ds_file_resource f ON a.resource_ref='file:'||f.id::text
                    WHERE a.owner_id=? AND a.conversation_id=?
                    """,ownerId,conversationId);
            Map<String,Map<String,Object>> byId = new HashMap<>();
            for (var file:files) byId.put(file.get("id").toString(),file);
            for (var item:items) {
                var attachments = parseJsonList(toJson(item.get("artifacts")));
                for (var a:attachments) {
                    var file = byId.get(a.get("fileRef"));
                    if(file!=null) {
                        a.put("resourceRef",file.get("resource_ref"));
                        a.put("name",file.get("name"));
                    }
                }
                item.put("artifacts",attachments);
            }
        }

        List<UUID> assistantMsgIds = items.stream()
                .filter(m -> "assistant".equals(m.get("role")))
                .map(m -> {
                    try {
                        return UUID.fromString(String.valueOf(m.get("id")));
                    } catch (Exception ignored) {
                        return null;
                    }
                })
                .filter(Objects::nonNull)
                .toList();
        if (!assistantMsgIds.isEmpty()) {
            Map<String, List<Map<String, Object>>> sqlSnapsByMsg =
                    SqlResultSnapshots.forMessages(jdbc, objectMapper, ownerId, assistantMsgIds);
            for (var item : items) {
                List<Map<String, Object>> snaps = sqlSnapsByMsg.get(String.valueOf(item.get("id")));
                if (snaps != null && !snaps.isEmpty()) {
                    item.put("sqlResults", snaps);
                }
            }
        }

        List<Map<String, Object>> latestRuns = jdbc.queryForList(
                "SELECT id, state, last_seq, plan_id FROM ai_run WHERE conversation_id = ? " +
                "ORDER BY (state IN ('running','waiting_approval')) DESC, created_at DESC, id DESC LIMIT 1",
                conversationId
        );
        Map<String, Object> activeRun = null;
        Map<String, Object> pendingApproval = null;
        long lastSeq = 0L;
        if (!latestRuns.isEmpty()) {
            lastSeq = ((Number) latestRuns.get(0).get("last_seq")).longValue();
            String latestState = String.valueOf(latestRuns.get(0).get("state"));
            if ("running".equals(latestState) || "waiting_approval".equals(latestState)) {
                var snapshot=jdbc.queryForMap("""
                    SELECT COALESCE(max(seq),0) AS seq,
                       COALESCE(string_agg(payload->>'delta','' ORDER BY seq) FILTER (WHERE kind='text.delta'),'') AS body
                    FROM ai_event WHERE run_id=?
                    """,latestRuns.get(0).get("id"));
                lastSeq=((Number)snapshot.get("seq")).longValue();
                var current = latestRuns.get(0);
                activeRun = new LinkedHashMap<>();
                activeRun.put("partialBody", snapshot.get("body"));
                activeRun.put("runId", current.get("id").toString());
                activeRun.put("state", latestState);
                activeRun.put("lastSeq", lastSeq);
                // 跨会话继续时，绑定的计划可能与本会话最近更新的计划不同。
                activeRun.put("planId", Objects.toString(current.get("plan_id"), null));
                if ("waiting_approval".equals(latestState) && approvals != null) {
                    pendingApproval = approvals.findPendingForConversation(ownerId, conversationId);
                }
            }
        }

        // 读取最近计划引用与工具回执摘要（前后端接口契约.md）
        Map<String, Object> latestPlan = null;
        List<UUID> planIds = jdbc.queryForList(
                "SELECT id FROM ai_plan WHERE conversation_id = ? AND owner_id = ? ORDER BY updated_at DESC LIMIT 1",
                UUID.class, conversationId, ownerId
        );
        if (!planIds.isEmpty()) {
            latestPlan = planService.getPlan(ownerId, planIds.get(0));
        }

        List<Map<String, Object>> toolOps = jdbc.queryForList(
                "SELECT o.id, o.tool, o.state, o.target_ref, o.updated_at " +
                "FROM ai_operation o JOIN ai_run r ON r.id = o.run_id " +
                "WHERE r.conversation_id = ? AND o.owner_id = ? ORDER BY o.created_at DESC LIMIT 20",
                conversationId, ownerId
        );
        List<Map<String, Object>> toolSummaries = new ArrayList<>();
        for (Map<String, Object> op : toolOps) {
            Map<String, Object> act = new LinkedHashMap<>();
            act.put("id", String.valueOf(op.get("id")));
            act.put("tool", String.valueOf(op.get("tool")));
            String st = String.valueOf(op.get("state"));
            act.put("status", "succeeded".equals(st) ? "ok" : st);
            act.put("operationId", String.valueOf(op.get("id")));
            toolSummaries.add(act);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("lastSeq", lastSeq);
        out.put("activeRun", activeRun);
        if (followUps!=null && followUps.durable() && beforeOrdinal==null) {
            var summary=followUps.summary(conversationId);
            out.put("inboxRevision",summary.get("inbox_revision"));
            out.put("inbox",summary);
        }
        out.put("plan", latestPlan);
        out.put("toolActivities", toolSummaries);
        if (pendingApproval != null) {
            out.put("pendingApproval", pendingApproval);
        }
        if (beforeOrdinal == null && activeRun == null) {
            Map<String, Object> pendingClarification = findPendingClarification(conversationId);
            if (pendingClarification != null) {
                out.put("pendingClarification", pendingClarification);
            }
        }
        if (beforeOrdinal==null && gisFeed!=null) gisFeed.addSnapshot(ownerId,conversationId,out);
        return out;
    }

    private Map<String, Object> findPendingClarification(UUID conversationId) {
        List<Map<String, Object>> latest = jdbc.queryForList("""
                SELECT r.id, r.state, d.interaction_state
                FROM ai_run r
                LEFT JOIN ai_run_dispatch d ON d.run_id = r.id
                WHERE r.conversation_id = ?
                ORDER BY r.created_at DESC, r.id DESC
                LIMIT 1
                """, conversationId);
        if (latest.isEmpty()) return null;
        var row = latest.get(0);
        if (!"done".equals(row.get("state"))) return null;
        Object interactionState = row.get("interaction_state");
        if (interactionState != null && !"pending".equals(interactionState)) return null;
        UUID latestRunId = (UUID) row.get("id");
        List<Object> payloads = jdbc.queryForList("""
                SELECT payload FROM ai_event
                WHERE run_id = ? AND kind = 'clarification.required'
                ORDER BY seq DESC LIMIT 1
                """, Object.class, latestRunId);
        if (payloads.isEmpty() || payloads.get(0) == null) return null;
        Map<String, Object> card = parseJsonMap(payloads.get(0));
        if (card.isEmpty()) return null;
        card.putIfAbsent("runId", latestRunId.toString());
        return card;
    }

    @org.springframework.transaction.annotation.Transactional
    public Map<String,Object> branch(Long ownerId, UUID conversationId, UUID message) {
        var parent = requireOwnedConversation(ownerId, conversationId);
        var rows = jdbc.queryForList("""
                SELECT a.ordinal,r.upstream_run_id FROM ai_message a
                JOIN ai_message u ON u.conversation_id=a.conversation_id AND u.ordinal=a.ordinal-1
                JOIN ai_run r ON r.basis_message_id=u.id AND r.conversation_id=a.conversation_id
                WHERE a.conversation_id=? AND a.id=? AND a.role='assistant' AND r.state='done'
                  AND r.upstream_run_id IS NOT NULL AND NOT EXISTS (
                    SELECT 1 FROM ai_run WHERE conversation_id=a.conversation_id AND state IN ('running','waiting_approval'))
                """, conversationId, message);
        if (rows.size()!=1) throw new BusinessException(409, "请从原会话内已完成的回答创建分支");
        String title = truncate("分支 · " + parent.get("title"),80);
        String thread = deerFlow.branchThread(parent.get("thread_id").toString(),
                rows.get(0).get("upstream_run_id").toString(), title, ownerId);
        UUID child = UUID.randomUUID();
        Object parentProjectId = parent.get("project_id");
        jdbc.update("INSERT INTO ai_conversation (id,owner_id,thread_id,model,title,project_id) VALUES (?,?,?,?,?,?)",
                child,ownerId,thread,parent.get("model"),title,parentProjectId);
        jdbc.update("""
                INSERT INTO ai_message(id,conversation_id,ordinal,role,body,created_at)
                SELECT gen_random_uuid(),?,ordinal,role,body,created_at FROM ai_message
                WHERE conversation_id=? AND ordinal<=? ORDER BY ordinal
                """, child,conversationId,rows.get(0).get("ordinal"));
        return toPublicConversation(requireOwnedConversation(ownerId,child));
    }

    @Transactional
    public Map<String, Object> updateConversation(Long ownerId, UUID conversationId, Map<String, Object> patch) {
        Map<String, Object> conv = requireOwnedConversation(ownerId, conversationId);
        if(followUps!=null && Boolean.parseBoolean(String.valueOf(patch.get("archived")))){
            conv=lockConversation(ownerId,conversationId);
            followUps.guardChange(conversationId);
        }
        long currentRev = ((Number) conv.get("revision")).longValue();
        if (patch.containsKey("revision") && patch.get("revision") != null) {
            long reqRev = Long.parseLong(String.valueOf(patch.get("revision")));
            if (reqRev != currentRev) {
                throw new BusinessException(409, "会话已更新，请刷新后重试");
            }
        }
        String title = patch.containsKey("title") && patch.get("title") != null
                ? truncate(String.valueOf(patch.get("title")).trim(), 80)
                : String.valueOf(conv.get("title"));
        boolean pinned = patch.containsKey("pinned") && patch.get("pinned") != null
                ? Boolean.parseBoolean(String.valueOf(patch.get("pinned")))
                : Boolean.TRUE.equals(conv.get("pinned"));
        boolean archived = patch.containsKey("archived") && patch.get("archived") != null
                ? Boolean.parseBoolean(String.valueOf(patch.get("archived")))
                : Boolean.TRUE.equals(conv.get("archived"));
        String model = patch.containsKey("modelId") && patch.get("modelId") != null
                ? deerFlow.resolveAndValidateModel(String.valueOf(patch.get("modelId")))
                : String.valueOf(conv.get("model"));

        long newRev = currentRev + 1;
        int updated = jdbc.update(
                "UPDATE ai_conversation SET title=?, pinned=?, archived=?, model=?, revision=?, updated_at=NOW() " +
                "WHERE id=? AND owner_id=? AND revision=?",
                title, pinned, archived, model, newRev, conversationId, ownerId, currentRev
        );
        if (updated == 0) {
            throw new BusinessException(409, "会话已被并发更新，请刷新后重试");
        }
        return Map.of("id", conversationId.toString(), "title", title, "pinned", pinned,
                "archived", archived, "modelId", model, "revision", newRev);
    }

    Map<String,Object> lockConversation(Long owner, UUID id) {
        var rows = jdbc.queryForList("""
                SELECT * FROM ai_conversation WHERE id=? AND owner_id=? AND deleted_at IS NULL FOR UPDATE
                """,id,owner);
        if (rows.isEmpty()) throw new BusinessException(404,"会话不存在或无权访问");
        return rows.get(0);
    }

    @Transactional
    public void deleteConversation(Long ownerId, UUID conversationId) {
        jdbc.queryForList("""
                SELECT id FROM ai_plan WHERE owner_id=? AND (conversation_id=? OR id IN
                  (SELECT plan_id FROM ai_run WHERE conversation_id=?)) ORDER BY id FOR UPDATE
                """,ownerId,conversationId,conversationId);
        var conv = lockConversation(ownerId,conversationId);
        if(followUps!=null)followUps.guardChange(conversationId);
        var blockers = jdbc.queryForList("""
                WITH plans AS (SELECT id,state FROM ai_plan WHERE conversation_id=?),
                     runs AS (SELECT id,state FROM ai_run WHERE conversation_id=? OR plan_id IN (SELECT id FROM plans))
                SELECT '仍有回答正在生成或等待审批，请先处理或停止' WHERE EXISTS (SELECT FROM runs WHERE state IN ('running','waiting_approval'))
                UNION ALL SELECT '计划仍在执行，请先核对进度' WHERE EXISTS (SELECT FROM plans WHERE state='running')
                UNION ALL SELECT '业务任务仍在执行或等待对账' WHERE
                  EXISTS (SELECT FROM ai_step WHERE plan_id IN (SELECT id FROM plans) AND state IN ('running','accepted','unknown'))
                  OR EXISTS (SELECT FROM ai_operation o LEFT JOIN ai_step s ON o.step_id=s.id
                    WHERE (o.run_id IN (SELECT id FROM runs) OR s.plan_id IN (SELECT id FROM plans))
                    AND o.state IN ('pending','unknown','accepted'))
                  OR EXISTS (SELECT FROM ai_gis_job WHERE conversation_id=? AND
                    (execution_state IN ('queued','running','unknown') OR delivery_state IN ('pending_resume','resuming')))
                  OR EXISTS (SELECT FROM ai_stream_execution x JOIN ai_operation o ON x.operation_id=o.id
                    WHERE x.ended_at IS NULL AND o.run_id IN (SELECT id FROM runs))
                UNION ALL SELECT '停止请求仍在核实，请稍后再试' WHERE EXISTS (
                  SELECT FROM ai_control_request WHERE (conversation_id=? OR run_id IN (SELECT id FROM runs)
                    OR plan_id IN (SELECT id FROM plans)) AND (result->>'stopState' IN ('requested','unknown')
                    OR result->>'upstreamState'='pending'))
                """,String.class,conversationId,conversationId,conversationId,conversationId);
        if (!blockers.isEmpty()) throw new BusinessException(409,blockers.get(0));
        jdbc.update("UPDATE ai_conversation SET deleted_at=now(),updated_at=now() WHERE id=?",conversationId);
        String threadId = String.valueOf(conv.get("thread_id"));
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                executor.submit(() -> {
                    if (approvals != null) approvals.awaitPendingRelease(threadId, 15_000L);
                    deerFlow.deleteThread(threadId, ownerId);
                });
            }
        });
    }

    public Map<String, Object> getContextUsage(Long ownerId, UUID conversationId) {
        Map<String, Object> conv = requireOwnedConversation(ownerId, conversationId);
        Object rawThread = conv.get("thread_id");
        String threadId = rawThread == null ? null : String.valueOf(rawThread);
        if (threadId == null || threadId.isBlank()) {
            return Map.of();
        }
        return deerFlow.getThreadTokenUsage(threadId, ownerId);
    }

    public Map<String, Object> exportConversation(Long ownerId, UUID conversationId, String format) {
        Map<String, Object> conv = requireOwnedConversation(ownerId, conversationId);
        Map<String, Object> msgs = getMessages(ownerId, conversationId, null, 1000);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rawItems = (List<Map<String, Object>>) msgs.get("items");
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> m : rawItems) {
            Map<String, Object> safe = new LinkedHashMap<>(m);
            safe.remove("turn");
            safe.put("body", sanitizeExportText(String.valueOf(m.getOrDefault("body", ""))));
            items.add(safe);
        }

        if ("md".equalsIgnoreCase(format)) {
            StringBuilder md = new StringBuilder();
            md.append("# ").append(conv.get("title")).append("\n\n");
            for (Map<String, Object> m : items) {
                md.append("## ").append("user".equals(m.get("role")) ? "用户" : "数据治理助手")
                        .append("\n\n").append(m.get("body")).append("\n\n");
            }
            return Map.of("format", "md", "filename", conv.get("title") + ".md", "content", md.toString());
        }
        return Map.of(
                "format", "json",
                "filename", conv.get("title") + ".json",
                "conversation", toPublicConversation(conv),
                "messages", items
        );
    }

    public Map<String, Object> registerAttachment(Long ownerId, UUID conversationId, String resourceRef, String mime, long sizeBytes) {
        if (conversationId != null) {
            requireOwnedConversation(ownerId, conversationId);
        }
        if (resourceRef == null || resourceRef.isBlank()) {
            throw new BusinessException(400, "附件引用不能为空");
        }
        if (sizeBytes > 20L * 1024 * 1024) {
            throw new BusinessException(400, "单附件不能超过 20MB");
        }
        UUID id = UUID.randomUUID();
        Instant expires = Instant.now().plusSeconds(86400);
        jdbc.update(
                "INSERT INTO ai_attachment (id, owner_id, conversation_id, resource_ref, mime, size_bytes, expires_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
                id, ownerId, conversationId, resourceRef.trim(),
                mime == null || mime.isBlank() ? "application/octet-stream" : mime.trim(),
                sizeBytes, Timestamp.from(expires)
        );
        return Map.of(
                "fileRef", id.toString(),
                "resourceRef", resourceRef.trim(),
                "mime", mime == null ? "application/octet-stream" : mime,
                "sizeBytes", sizeBytes,
                "status", "ready"
        );
    }

    /**
     * 发起运行（幂等：同 clientMessageId 同摘要返回同 run，同号异文返回 409）。
     */
    @org.springframework.transaction.annotation.Transactional
    public RunHandle startRun(
            Long ownerId,
            UUID conversationId,
            String clientMessageId,
            String text,
            Map<String, Object> page,
            List<String> fileRefs,
            String modelId,
            List<String> toolScopes
    ) {
        return startBoundRun(null, ownerId, conversationId, clientMessageId, text, page, fileRefs, List.of(), modelId, toolScopes);
    }

    @org.springframework.transaction.annotation.Transactional
    public RunHandle startRun(
            Long ownerId,
            UUID conversationId,
            String clientMessageId,
            String text,
            Map<String, Object> page,
            List<String> fileRefs,
            List<Map<String, Object>> resourceRefs,
            String modelId,
            List<String> toolScopes
    ) {
        return startBoundRun(null, ownerId, conversationId, clientMessageId, text, page, fileRefs, resourceRefs,
                modelId, toolScopes, null);
    }

    @org.springframework.transaction.annotation.Transactional
    public RunHandle startRun(
            Long ownerId,
            UUID conversationId,
            String clientMessageId,
            String text,
            Map<String, Object> page,
            List<String> fileRefs,
            List<Map<String, Object>> resourceRefs,
            String modelId,
            List<String> toolScopes,
            Map<String, Object> humanInputResponse
    ) {
        return startBoundRun(null, ownerId, conversationId, clientMessageId, text, page, fileRefs, resourceRefs,
                modelId, toolScopes, humanInputResponse);
    }

    @org.springframework.transaction.annotation.Transactional
    public RunHandle startBoundRun(UUID planId,
            Long ownerId,
            UUID conversationId,
            String clientMessageId,
            String text,
            Map<String, Object> page,
            List<String> fileRefs,
            String modelId,
            List<String> toolScopes
    ) {
        return startBoundRun(planId, ownerId, conversationId, clientMessageId, text, page, fileRefs, List.of(),
                modelId, toolScopes, null);
    }

    @org.springframework.transaction.annotation.Transactional
    public RunHandle startBoundRun(UUID planId,
            Long ownerId,
            UUID conversationId,
            String clientMessageId,
            String text,
            Map<String, Object> page,
            List<String> fileRefs,
            List<Map<String, Object>> resourceRefs,
            String modelId,
            List<String> toolScopes
    ) {
        return startBoundRun(planId, ownerId, conversationId, clientMessageId, text, page, fileRefs, resourceRefs,
                modelId, toolScopes, null);
    }

    @org.springframework.transaction.annotation.Transactional
    public RunHandle startBoundRun(UUID planId,
            Long ownerId,
            UUID conversationId,
            String clientMessageId,
            String text,
            Map<String, Object> page,
            List<String> fileRefs,
            List<Map<String, Object>> resourceRefs,
            String modelId,
            List<String> toolScopes,
            Map<String, Object> humanInputResponse
    ) {
        if (followUps!=null) {
            if(planId!=null)jdbc.queryForList("SELECT id FROM ai_plan WHERE id=? AND owner_id=? FOR UPDATE",planId,ownerId);
            lockConversation(ownerId,conversationId);
            followUps.guard(conversationId,false);
        }
        return placeAcceptedRun(planId,ownerId,conversationId,clientMessageId,text,page,fileRefs,resourceRefs,
                modelId,toolScopes,humanInputResponse);
    }

    String legacyDigest(String text,String model,List<String> files,List<Map<String,Object>> refs,Map<String,Object> page) {
        return legacyDigest(text, model, files, refs, page, null);
    }

    String legacyDigest(String text,String model,List<String> files,List<Map<String,Object>> refs,Map<String,Object> page,
                        Map<String,Object> humanInputResponse) {
        String base = text.trim()+"|"+model+"|"+files+"|"+toJson(normalizeAndCheckResourceRefs(refs))+"|"+toJson(page);
        if (humanInputResponse != null && !humanInputResponse.isEmpty()) {
            base += "|hi:" + toJson(humanInputResponse);
        }
        return sha256(base);
    }

    RunHandle placeAcceptedRun(UUID planId,Long ownerId,UUID conversationId,String clientMessageId,
                               String text,Map<String,Object> page,List<String> fileRefs,
                               List<Map<String,Object>> resourceRefs,String modelId,List<String> toolScopes) {
        return placeAcceptedRun(planId, ownerId, conversationId, clientMessageId, text, page, fileRefs, resourceRefs,
                modelId, toolScopes, null);
    }

    RunHandle placeAcceptedRun(UUID planId,Long ownerId,UUID conversationId,String clientMessageId,
                               String text,Map<String,Object> page,List<String> fileRefs,
                               List<Map<String,Object>> resourceRefs,String modelId,List<String> toolScopes,
                               Map<String,Object> humanInputResponse) {
        if (planId!=null && jdbc.queryForList("""
                SELECT id FROM ai_plan WHERE id=? AND owner_id=? AND state='running' FOR UPDATE
                """,planId,ownerId).isEmpty()) throw new BusinessException(409,"计划已变更，无法创建绑定运行");
        Map<String, Object> conv = lockConversation(ownerId, conversationId);
        if (clientMessageId == null || clientMessageId.isBlank() || clientMessageId.trim().startsWith("gis-completed:")) {
            throw new BusinessException(400, "缺少 clientMessageId");
        }
        if (text == null || text.isBlank()) {
            throw new BusinessException(400, "消息内容不能为空");
        }
        List<String> safeFileRefs = fileRefs == null ? List.of() : fileRefs;
        validateOwnedAttachments(ownerId, conversationId, safeFileRefs);
        List<Map<String, Object>> normalizedRefs = normalizeAndCheckResourceRefs(resourceRefs);

        String chosenModel = deerFlow.resolveAndValidateModel(
                modelId == null || modelId.isBlank() ? String.valueOf(conv.get("model")) : modelId
        );
        String digestBase = text.trim() + "|" + chosenModel + "|" + safeFileRefs + "|" + toJson(normalizedRefs) + "|" + toJson(page == null ? Map.of() : page);
        if (humanInputResponse != null && !humanInputResponse.isEmpty()) {
            digestBase += "|hi:" + toJson(humanInputResponse);
        }
        String digest = sha256(digestBase);
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT id, request_digest, state FROM ai_run WHERE conversation_id = ? AND client_message_id = ?",
                conversationId, clientMessageId.trim()
        );
        if (!existing.isEmpty()) {
            String prevDigest = String.valueOf(existing.get(0).get("request_digest"));
            if (!digest.equals(prevDigest)) {
                throw new BusinessException(409, "clientMessageId 已被不同内容的消息占用");
            }
            UUID existingId = (UUID) existing.get(0).get("id");
            return new RunHandle(existingId, "/api/ai/v2/runs/" + existingId + "/events", true);
        }

        List<Map<String, Object>> activeRuns = jdbc.queryForList(
                "SELECT id, state FROM ai_run WHERE conversation_id = ? AND state IN ('running','waiting_approval') LIMIT 1",
                conversationId
        );
        if (!activeRuns.isEmpty()) {
            String activeState = String.valueOf(activeRuns.get(0).get("state"));
            if ("waiting_approval".equals(activeState)) {
                throw new BusinessException(409, "当前会话存在待审批操作（runId=" + activeRuns.get(0).get("id") + "），请先批准、拒绝或停止");
            }
            throw new BusinessException(409, "当前会话已有运行中的任务（runId=" + activeRuns.get(0).get("id") + "），请等待完成或先停止");
        }

        UUID runId = UUID.randomUUID();
        int inserted = jdbc.update(
                    "INSERT INTO ai_run (id, conversation_id, client_message_id, request_digest, state, last_seq, upstream_dispatched) " +
                    "VALUES (?, ?, ?, ?, 'running', 0, false) ON CONFLICT DO NOTHING",
                    runId, conversationId, clientMessageId.trim(), digest
            );
        if (inserted == 0) {
            List<Map<String, Object>> retry = jdbc.queryForList(
                    "SELECT id, request_digest FROM ai_run WHERE conversation_id = ? AND client_message_id = ?",
                    conversationId, clientMessageId.trim()
            );
            if (!retry.isEmpty()) {
                if (!digest.equals(String.valueOf(retry.get(0).get("request_digest")))) {
                    throw new BusinessException(409, "clientMessageId 已被不同内容的消息占用");
                }
                UUID existingId = (UUID) retry.get(0).get("id");
                return new RunHandle(existingId, "/api/ai/v2/runs/" + existingId + "/events", true);
            }
            throw new BusinessException(409, "当前会话已有并发运行中的任务，请等待完成或先停止");
        }

        UUID messageId = UUID.randomUUID();
        long nextOrd = nextMessageOrdinal(conversationId);
        List<Map<String, Object>> msgArtifacts = new ArrayList<>();
        for (String ref : safeFileRefs) {
            msgArtifacts.add(Map.of("kind", "attachment", "fileRef", ref));
        }
        for (Map<String, Object> ref : normalizedRefs) {
            msgArtifacts.add(ref);
        }
        jdbc.update(
                "INSERT INTO ai_message (id, conversation_id, ordinal, role, body, artifacts) VALUES (?, ?, ?, 'user', ?, CAST(? AS JSONB))",
                messageId, conversationId, nextOrd, text.trim(), toJson(msgArtifacts)
        );
        try {
            jdbc.update("UPDATE ai_run SET basis_message_id=?, plan_id=?, page_ref=?, tab_id=?, without_memory=? WHERE id=?",
                    messageId, planId, page == null ? null : page.get("pageRef"), page == null ? null : page.get("tabId"),
                    page != null && Boolean.TRUE.equals(page.get("withoutMemory")), runId);
        } catch (DuplicateKeyException e) {
            // idx_ai_plan_active_run 也覆盖从其他会话继续的计划。
            if (planId == null) throw e;
            throw new BusinessException(409, "该计划已有运行中的任务，请等待完成后刷新");
        }
        if ("新会话".equals(conv.get("title"))) {
            jdbc.update("UPDATE ai_conversation SET title = ?, updated_at = NOW() WHERE id = ?",
                    truncate(text.trim(), 28), conversationId);
        } else {
            jdbc.update("UPDATE ai_conversation SET updated_at = NOW() WHERE id = ?", conversationId);
        }

        appendLocked(runId, "run.started", Map.of("runId", runId.toString(), "modelId", chosenModel));
        String threadId = String.valueOf(conv.get("thread_id"));

        Map<String, Object> enrichedPage = new LinkedHashMap<>(page == null ? Map.of() : page);
        enrichedPage.put("conversationId", conversationId.toString());
        // On the next turn only supply server-generated receipt fields, never raw export paths or row data.
        var receipts = jdbc.queryForList("""
                SELECT o.id,o.tool,o.state,o.receipt->>'instanceRef' AS instance_ref
                FROM ai_operation o JOIN ai_run r ON r.id=o.run_id
                WHERE r.conversation_id=? AND o.owner_id=? AND o.receipt->>'reconciled'='true'
                ORDER BY o.updated_at DESC LIMIT 10
                """,conversationId,ownerId);
        StringBuilder promptBuf = new StringBuilder();
        if (!receipts.isEmpty()) {
            promptBuf.append("已对账的异步回执（仅作状态参考，不代表新的操作授权）：").append(toJson(receipts)).append("\n");
        }
        if (!normalizedRefs.isEmpty()) {
            promptBuf.append(formatResourceRefsForPrompt(normalizedRefs)).append("\n");
        }
        promptBuf.append(text.trim());
        String prompt = promptBuf.toString();
        if (runDispatch!=null && runDispatch.enabled()) {
            runDispatch.create(runId,ownerId,conversationId,conv,chosenModel,prompt,enrichedPage,safeFileRefs,toolScopes,
                    planId==null ? "user" : "plan_continue", humanInputResponse);
        } else org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override public void afterCommit() {
                        executor.submit(() -> executeUpstreamRun(runId, ownerId, conversationId, threadId,
                                chosenModel, prompt, enrichedPage, safeFileRefs, toolScopes, humanInputResponse));
                    }
                });
        return new RunHandle(runId, "/api/ai/v2/runs/" + runId + "/events", false);
    }

    public void wakeAfterGisDelivery(UUID conversationId) {
        if (followUps!=null) jdbc.update("UPDATE ai_inbox_schedule SET wake_at=now() WHERE conversation_id=?",conversationId);
    }

    /** Called in the same transaction that claims the durable GIS delivery event. */
    public UUID startGisResume(long ownerId, UUID conversationId, UUID job, String state, boolean withoutMemory) {
        var conv = lockConversation(ownerId, conversationId);
        if(followUps!=null)followUps.guard(conversationId,true);
        String key = "gis-completed:" + job;
        UUID runId = UUID.randomUUID();
        String model = (String) conv.get("model");
        String prompt = "GIS 后台任务完成通知。任务 " + job + "，状态 " + state
                + ("succeeded".equals(state)
                ? "。查询本任务并用 sandbox_publish_outputs 发布已登记成果及报告。仅对发布成功的文件报告可下载。禁止重新计算。"
                : "。仅汇报失败或待核实状态，不得发布或重新执行。");
        int inserted = jdbc.update("""
                INSERT INTO ai_run(id,conversation_id,client_message_id,request_digest,state,without_memory,upstream_dispatched)
                VALUES(?,?,?,?,'running',?,false) ON CONFLICT DO NOTHING
                """,runId,conversationId,key,sha256(prompt),withoutMemory);
        if (inserted==0) return null;
        appendLocked(runId,"run.started",Map.of("runId",runId,"modelId",model,"gisJobId",job));
        Map<String,Object> page = Map.of("conversationId",conversationId.toString(),
                "withoutMemory",withoutMemory,"gisEvent",job);
        if (runDispatch!=null && runDispatch.enabled()) {
            runDispatch.create(runId,ownerId,conversationId,conv,model,prompt,page,List.of(),
                    "succeeded".equals(state) ? List.of("sandbox_job_status","sandbox_publish_outputs")
                            : List.of("sandbox_job_status"), "gis_resume");
        } else org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override public void afterCommit() {
                        executor.submit(() -> executeUpstreamRun(runId,ownerId,conversationId,
                                (String)conv.get("thread_id"),model,prompt,page,List.of(),"succeeded".equals(state)
                                        ? List.of("sandbox_job_status","sandbox_publish_outputs") : List.of("sandbox_job_status")));
                    }
                });
        return runId;
    }

    /** Caller holds the job and conversation locks. Never replay an interrupted model turn. */
    public UUID saveGisNotice(UUID conversationId, UUID job, String state, String error) {
        String result = switch (state) {
            case "succeeded" -> "计算已完成，成果尚未发布。";
            case "failed" -> "计算失败，请检查输入和执行条件。";
            default -> "执行结果待核实，请勿重复提交。";
        };
        UUID id = UUID.randomUUID();
        var artifacts=GisArtifacts.forJob(jdbc,job);
        if (!artifacts.isEmpty()) result="计算已完成，已发布的成果见附件。";
        jdbc.update("INSERT INTO ai_message(id,conversation_id,ordinal,role,body,artifacts) VALUES(?,?,?,'assistant',?,?::jsonb)",
                id,conversationId,nextMessageOrdinal(conversationId),
                "GIS 任务 " + job + " " + result + (error == null ? "" : "（" + error + "）"),toJson(artifacts));
        return id;
    }

    private void executeUpstreamRun(
            UUID runId,
            Long ownerId,
            UUID conversationId,
            String threadId,
            String modelId,
            String userText,
            Map<String, Object> page,
            List<String> fileRefs,
            List<String> toolScopes
    ) {
        executeUpstreamRun(runId, ownerId, conversationId, threadId, modelId, userText, page, fileRefs, toolScopes, null);
    }

    private void executeUpstreamRun(
            UUID runId,
            Long ownerId,
            UUID conversationId,
            String threadId,
            String modelId,
            String userText,
            Map<String, Object> page,
            List<String> fileRefs,
            List<String> toolScopes,
            Map<String, Object> humanInputResponse
    ) {
        executeTurn(runId,ownerId,conversationId,threadId,modelId,userText,page,fileRefs,toolScopes,humanInputResponse,null,null);
    }

    void executeDispatched(RunDispatchService.Lease lease, RunDispatchService.Snapshot request,
                           DeerFlowSessionClient.RunEvidence evidence) {
        executeTurn(lease.run(),request.owner(),request.conversation(),request.thread(),request.model(),request.prompt(),
                request.page(),request.files(),request.scopes(),request.humanInputResponse(),request.resumeResponses(),lease,evidence);
    }

    void submitResumeRun(UUID runId, Long ownerId, UUID conversationId, String threadId, String modelId,
                         Map<String, Object> page, List<String> toolScopes, List<Map<String, Object>> resumeResponses) {
        executor.submit(() -> executeTurn(runId, ownerId, conversationId, threadId, modelId, "",
                page, List.of(), toolScopes, null, resumeResponses, null, null));
    }

    void runAsync(Runnable task) {
        executor.submit(task);
    }

    void appendApprovalResolved(UUID runId, String requestId, String status, List<Map<String, Object>> decisions) {
        appendLocked(runId, "approval.resolved", Map.of(
                "runId", runId.toString(),
                "requestId", requestId,
                "status", status,
                "decisions", decisions
        ));
    }

    void failDispatch(RunDispatchService.Lease lease, String reason) {
        UUID runId=lease.run();
        finish(runId,"failed",() -> appendLocked(runId,"run.failed",
                Map.of("runId",runId.toString(),"message",reason)),false,lease,"clear");
    }

    private void executeTurn(UUID runId, Long ownerId, UUID conversationId, String threadId,
                             String modelId, String userText, Map<String,Object> page, List<String> fileRefs,
                             List<String> toolScopes, Map<String,Object> humanInputResponse,
                             RunDispatchService.Lease lease,
                             DeerFlowSessionClient.RunEvidence recovered) {
        executeTurn(runId, ownerId, conversationId, threadId, modelId, userText, page, fileRefs, toolScopes,
                humanInputResponse, null, lease, recovered);
    }

    private void executeTurn(UUID runId, Long ownerId, UUID conversationId, String threadId,
                             String modelId, String userText, Map<String,Object> page, List<String> fileRefs,
                             List<String> toolScopes, Map<String,Object> humanInputResponse,
                             List<Map<String,Object>> resumeResponses,
                             RunDispatchService.Lease lease,
                             DeerFlowSessionClient.RunEvidence recovered) {
        liveRuns.add(runId);
        boolean isResume = resumeResponses != null && !resumeResponses.isEmpty();
        boolean[] streamEnd = {false};
        boolean[] hadToolSinceLastText = {isResume};
        StringBuilder assistantBuf = new StringBuilder();
        if (isResume) {
            String priorBody = jdbc.queryForObject("""
                    SELECT COALESCE(string_agg(payload->>'delta','' ORDER BY seq) FILTER (WHERE kind='text.delta'),'')
                    FROM ai_event WHERE run_id=?
                    """, String.class, runId);
            if (priorBody != null && !priorBody.isEmpty()) {
                assistantBuf.append(priorBody);
            }
        }
        int[] finalTextStart = {assistantBuf.length()};
        boolean[] sawClarification = {false};
        String[] clarificationFallback = new String[1];
        @SuppressWarnings("unchecked")
        Map<String, Object>[] pendingApproval = new Map[1];
        String[] upstreamError = new String[1];
        String[] persistedUpstreamRunId = new String[1];
        Map<String, long[]> usageByMessageId = new LinkedHashMap<>();
        int[] anonUsageSeq = new int[1];
        java.util.function.Consumer<DeerFlowSessionClient.GatewayEvent> eventConsumer = evt -> {
            if ("end".equals(evt.eventType())) streamEnd[0]=true;
            if (lease!=null && "gap".equals(evt.eventType())) throw new IllegalStateException("Stream gap");
            List<ParsedStreamItem> items = parseGatewayEvent(evt.eventType(), evt.rawData(), objectMapper);
            for (ParsedStreamItem item : items) {
                if ("error".equals(item.kind())) {
                    upstreamError[0] = String.valueOf(item.payload().getOrDefault("message", "上游模型调用失败"));
                } else if ("approval.required".equals(item.kind())) {
                    // Defer emitting approval.required until pauseForApproval decorates & persists it once.
                    pendingApproval[0] = item.payload();
                } else if ("token.usage".equals(item.kind())) {
                    String msgId = String.valueOf(item.payload().getOrDefault("messageId", ""));
                    String key = msgId.isBlank() ? ("anon-" + (++anonUsageSeq[0])) : msgId;
                    long inTok = ((Number) item.payload().getOrDefault("inputTokens", 0L)).longValue();
                    long outTok = ((Number) item.payload().getOrDefault("outputTokens", 0L)).longValue();
                    long totTok = ((Number) item.payload().getOrDefault("totalTokens", 0L)).longValue();
                    long[] prev = usageByMessageId.get(key);
                    if (prev == null) {
                        usageByMessageId.put(key, new long[]{inTok, outTok, totTok});
                    } else {
                        prev[0] = Math.max(prev[0], inTok);
                        prev[1] = Math.max(prev[1], outTok);
                        prev[2] = Math.max(prev[2], totTok);
                    }
                } else if ("text.delta".equals(item.kind())) {
                    String delta = String.valueOf(item.payload().getOrDefault("delta", ""));
                    if (!delta.isEmpty()) {
                        delta = separatePostToolDelta(assistantBuf, delta, hadToolSinceLastText[0]);
                        hadToolSinceLastText[0] = false;
                        assistantBuf.append(delta);
                        appendEvent(lease,runId, "text.delta", Map.of("runId", runId.toString(), "delta", delta));
                    }
                } else {
                    if ("tool.started".equals(item.kind()) || "tool.result".equals(item.kind())) {
                        hadToolSinceLastText[0] = true;
                        finalTextStart[0] = assistantBuf.length();
                    }
                    Map<String, Object> payload = new LinkedHashMap<>(item.payload());
                    if ("clarification.required".equals(item.kind())) {
                        sawClarification[0] = true;
                        Object fb = payload.remove("_fallbackText");
                        if (fb != null && !String.valueOf(fb).isBlank()) {
                            clarificationFallback[0] = String.valueOf(fb);
                        } else if (payload.get("question") != null && !String.valueOf(payload.get("question")).isBlank()) {
                            clarificationFallback[0] = String.valueOf(payload.get("question"));
                        }
                    }
                    payload.put("runId", runId.toString());
                    appendEvent(lease,runId, item.kind(), payload);
                }
            }
        };
        try {
            String interaction="clear";
            if (lease!=null) {
                var evidence=recovered;
                if (evidence==null) {
                    if (isResume) {
                        deerFlow.resumeRun(threadId, runId.toString(), "user:" + ownerId, modelId, page, fileRefs,
                                toolScopes, resumeResponses, upstream -> {
                                    runDispatch.attachResume(lease, upstream);
                                    persistedUpstreamRunId[0] = upstream;
                                }, eventConsumer, lease.identity());
                    } else {
                        if (approvals != null) approvals.awaitPendingRelease(threadId, 15_000L);
                        deerFlow.streamRun(threadId,runId.toString(),"user:"+ownerId,modelId,userText,page,fileRefs,toolScopes,
                                upstream -> {
                                    runDispatch.attach(lease,upstream);
                                    persistedUpstreamRunId[0]=upstream;
                                },eventConsumer,lease.identity(),humanInputResponse);
                    }
                    if (!streamEnd[0]) throw new IllegalStateException("Incomplete stream");
                    evidence=deerFlow.inspectRun(threadId,ownerId,lease.identity(),persistedUpstreamRunId[0]);
                }
                if (!evidence.terminal()) throw new IllegalStateException("Non-terminal run");
                interaction=evidence.interaction();
                if ("waiting_for_input".equals(evidence.status()) && "pending_approval".equals(interaction)) {
                    Map<String, Object> approvalPayload = pendingApproval[0] != null ? pendingApproval[0] : evidence.approval();
                    if (approvalPayload != null && approvals != null) {
                        pauseForApproval(runId, conversationId, ownerId, evidence.upstreamId(), approvalPayload, lease);
                        return;
                    }
                    upstreamError[0] = "上游等待审批，但审批载荷不可用，请刷新核查";
                } else if (!"success".equals(evidence.status())) {
                    upstreamError[0]="pending".equals(interaction) ? "需要先完成人工交互" : "上游运行未成功，请先核查业务回执";
                } else if ("pending".equals(interaction)) {
                    if (!sawClarification[0] && evidence.clarification() != null) {
                        Map<String, Object> recoveredCard = new LinkedHashMap<>(evidence.clarification());
                        recoveredCard.put("runId", runId.toString());
                        appendEvent(lease, runId, "clarification.required", recoveredCard);
                        sawClarification[0] = true;
                    }
                    if (evidence.question()!=null && !evidence.question().isBlank()) {
                        if (!assistantBuf.toString().contains(evidence.question())) {
                            if (!assistantBuf.isEmpty()) assistantBuf.append("\n");
                            assistantBuf.append(evidence.question());
                        }
                    }
                } else if (recovered!=null) {
                    assistantBuf.append(deerFlow.recoverAnswer(threadId,evidence.upstreamId(),ownerId));
                }
            } else {
                if (!isResume) {
                    if (jdbc.update("UPDATE ai_run SET upstream_dispatched=true WHERE id=? AND state='running'",runId)==0) return;
                }
                try {
                    if (isResume) {
                        deerFlow.resumeRun(threadId, runId.toString(), "user:" + ownerId, modelId, page, fileRefs,
                                toolScopes, resumeResponses, upstreamId -> {
                                    persistedUpstreamRunId[0] = upstreamId;
                                    jdbc.update("UPDATE ai_run SET upstream_run_id=?, updated_at=now() WHERE id=?", upstreamId, runId);
                                }, eventConsumer, null);
                    } else {
                        if (approvals != null) approvals.awaitPendingRelease(threadId, 15_000L);
                        deerFlow.streamRun(
                                threadId,
                                runId.toString(),
                                "user:" + ownerId,
                                modelId,
                                userText,
                                page,
                                fileRefs,
                                toolScopes,
                                upstreamId -> {
                                    persistedUpstreamRunId[0] = upstreamId;
                                    notifications.receivedId(runId,upstreamId);
                                },
                                eventConsumer,
                                null,
                                humanInputResponse
                        );
                    }
                } catch (BusinessException streamErr) {
                    // 上游断流且已取得 upstreamRunId 时，按重订阅契约恢复流，不重发创建请求
                    if ((streamErr.getCode() == 503 || streamErr.getCode() == 504)
                            && persistedUpstreamRunId[0] != null && !persistedUpstreamRunId[0].isBlank()
                            && !jdbc.queryForList("SELECT 1 FROM ai_run WHERE id=? AND state='running'",runId).isEmpty()) {
                        log.info("Reconnecting DeerFlow stream for runId={} upstreamRunId={}", runId, persistedUpstreamRunId[0]);
                        deerFlow.reconnectStream(threadId, persistedUpstreamRunId[0], runId.toString(), "user:" + ownerId, eventConsumer);
                    } else {
                        throw streamErr;
                    }
                }
                if (pendingApproval[0] != null && approvals != null && upstreamError[0] == null) {
                    pauseForApproval(runId, conversationId, ownerId, persistedUpstreamRunId[0], pendingApproval[0], null);
                    return;
                }
                if (sawClarification[0] && clarificationFallback[0] != null && !clarificationFallback[0].isBlank()) {
                    if (!assistantBuf.toString().contains(clarificationFallback[0])) {
                        if (!assistantBuf.isEmpty()) assistantBuf.append("\n\n");
                        assistantBuf.append(clarificationFallback[0]);
                    }
                }
            }
            // A pre-tool progress message is not proof that the model answered after the tool.
            int answerStart = lease!=null && !"pending".equals(interaction) && !sawClarification[0] ? finalTextStart[0] : 0;
            if (assistantBuf.substring(answerStart).isBlank() && upstreamError[0]==null) {
                upstreamError[0]="上游未返回最终答复，请先核对已执行的业务回执";
            }
            if (upstreamError[0] != null) {
                finish(runId,"failed",() -> {
                    Map<String, Object> failPayload = new LinkedHashMap<>();
                    failPayload.put("runId",runId.toString());
                    failPayload.put("message",upstreamError[0]);
                    var usageSummary = summarizeTokenUsage(usageByMessageId);
                    if (usageSummary != null) failPayload.put("tokenUsage",usageSummary);
                    appendLocked(runId,"run.failed",failPayload);
                },false,lease,interaction);
                return;
            }
            finish(runId,"done",() -> {
                long ord = nextMessageOrdinal(conversationId);
                String finalBody = assistantBuf.toString();
                UUID answerId = UUID.randomUUID();
                var artifacts = new ArrayList<>(GisArtifacts.forRun(jdbc, runId));
                artifacts.addAll(SqlAnalysisArtifacts.forRun(jdbc, runId));
                jdbc.update(
                        "INSERT INTO ai_message (id, conversation_id, ordinal, role, body, artifacts) VALUES (?, ?, ?, 'assistant', ?, ?::jsonb)",
                        answerId, conversationId, ord, finalBody, toJson(artifacts)
                );
                if (runDispatch!=null) jdbc.update("UPDATE ai_run SET answer_message_id=? WHERE id=?",answerId,runId);
                var sqlSnapshots = SqlResultSnapshots.bindToMessage(jdbc, objectMapper, runId, answerId);
                jdbc.update("""
                        UPDATE ai_gis_job SET delivery_state='delivered',message_id=?,delivered_at=now()
                        WHERE (origin_run_id=? AND delivery_state='inline')
                        OR (resume_run_id=? AND delivery_state='resuming')
                        """,answerId,runId,runId);
                Map<String, Object> donePayload = new LinkedHashMap<>();
                donePayload.put("runId", runId.toString());
                donePayload.put("state", "done");
                Map<String, Object> usageSummary = summarizeTokenUsage(usageByMessageId);
                if (usageSummary != null) donePayload.put("tokenUsage", usageSummary);
                for (var artifact:artifacts) appendLocked(runId,"artifact",artifact);
                for (var snap:sqlSnapshots) appendLocked(runId,"sql.result",snap);
                appendLocked(runId, "run.done", donePayload);
            },false,lease,interaction);
        } catch (Exception e) {
            if (lease!=null) throw new IllegalStateException("Dispatch verification required",e);
            String safeMsg = e instanceof BusinessException be ? be.getMessage() : "助手运行异常，请稍后重试";
            finish(runId,"failed",() -> appendLocked(runId,"run.failed",Map.of("runId",runId.toString(),"message",safeMsg)));
        } finally {
            liveRuns.remove(runId);
        }
    }

    public void expireGisRun(UUID runId) {
        finish(runId,"failed",() -> appendLocked(runId,"run.failed",Map.of(
                "runId",runId.toString(),"message","运行心跳已超时，正在核对 GIS 业务结果")),true);
    }

    private void pauseForApproval(UUID runId, UUID conversationId, Long ownerId, String upstreamRunId,
                                  Map<String, Object> rawPayload, RunDispatchService.Lease lease) {
        synchronized (streamLock(runId)) {
            transactions.executeWithoutResult(tx -> {
                var rows = jdbc.queryForList("SELECT state FROM ai_run WHERE id=? FOR UPDATE", runId);
                if (rows.isEmpty() || !"running".equals(rows.get(0).get("state"))) {
                    if (lease != null) throw new IllegalStateException("Run already closed");
                    return;
                }
                if (lease != null) runDispatch.fence(lease);
                Map<String, Object> decorated = approvals.recordPendingApproval(runId, conversationId, ownerId,
                        upstreamRunId, rawPayload);
                if (decorated == null) return;
                jdbc.update("UPDATE ai_run SET state='waiting_approval', updated_at=now() WHERE id=? AND state='running'", runId);
                appendLocked(runId, "approval.required", decorated);
                appendLocked(runId, "run.waiting_approval", Map.of(
                        "runId", runId.toString(),
                        "requestId", String.valueOf(decorated.get("requestId")),
                        "state", "waiting_approval"
                ));
                if (lease != null) {
                    runDispatch.settle(lease, "pending_approval");
                }
            });
        }
    }

    private void finish(UUID runId, String state, Runnable writeAnswer) {
        finish(runId,state,writeAnswer,false);
    }

    private void finish(UUID runId,String state,Runnable writeAnswer,boolean expiredGisOnly) {
        finish(runId,state,writeAnswer,expiredGisOnly,null,"clear");
    }

    private void finish(UUID runId,String state,Runnable writeAnswer,boolean expiredGisOnly,
                        RunDispatchService.Lease lease,String interaction) {
        // A plan may bind during discovery. Release all locks before retrying in plan-first order.
        synchronized (streamLock(runId)) {
            for (int attempt=0; attempt<2; attempt++) {
                boolean finished = Boolean.TRUE.equals(transactions.execute(tx -> {
                    var rows = jdbc.queryForList("SELECT conversation_id,plan_id FROM ai_run WHERE id=? AND state='running'",runId);
                    if (rows.isEmpty()) {
                        if (lease!=null) throw new IllegalStateException("Run already closed");
                        return true;
                    }
                    UUID plan = (UUID)rows.get(0).get("plan_id");
                    UUID conversation = (UUID)rows.get(0).get("conversation_id");
                    UUID home = plan==null ? conversation : jdbc.queryForObject(
                            "SELECT conversation_id FROM ai_plan WHERE id=? FOR UPDATE",UUID.class,plan);
                    jdbc.queryForList("SELECT id FROM ai_conversation WHERE id IN (?,?) ORDER BY id FOR UPDATE",home,conversation);
                    if (jdbc.update("""
                            UPDATE ai_run SET state=?,updated_at=now() WHERE id=? AND state='running'
                            AND plan_id IS NOT DISTINCT FROM ?
                            AND (NOT ? OR (updated_at < now()-interval '3 minutes' AND EXISTS (
                                SELECT FROM ai_gis_job j WHERE (j.origin_run_id=ai_run.id OR j.resume_run_id=ai_run.id)
                                AND j.delivery_state IN ('waiting','pending_resume','inline','resuming'))))
                            """,state,runId,plan,expiredGisOnly)==0) return false;
                    PlanStateTransitions.cancelReserved(jdbc,plan,runId);
                    PlanStateTransitions.refresh(jdbc,plan);
                    writeAnswer.run();
                    if (lease!=null) runDispatch.settle(lease,interaction);
                    return true;
                }));
                if (finished) return;
            }
        }
    }

    private final Object[] streamLocks = java.util.stream.IntStream.range(0,64).mapToObj(i -> new Object()).toArray();
    private Object streamLock(UUID id) { return streamLocks[id.hashCode() & 63]; }

    public SseEmitter subscribeRunEvents(Long ownerId, UUID runId, long afterSeq) {
        synchronized (streamLock(runId)) {
            return replayAndSubscribe(ownerId,runId,afterSeq);
        }
    }

    private SseEmitter replayAndSubscribe(Long ownerId, UUID runId, long afterSeq) {
        List<Map<String, Object>> runs = jdbc.queryForList(
                "SELECT r.id, r.state, r.last_seq FROM ai_run r JOIN ai_conversation c ON r.conversation_id = c.id " +
                "WHERE r.id = ? AND c.owner_id = ? AND c.deleted_at IS NULL",
                runId, ownerId
        );
        if (runs.isEmpty()) {
            throw new BusinessException(404, "运行记录不存在");
        }
        long lastSeq = ((Number) runs.get(0).get("last_seq")).longValue();
        if (lastSeq - afterSeq > MAX_REPLAY_WINDOW) {
            throw new BusinessException(410, "事件已超出重放窗口，请先拉取最新消息与任务快照");
        }

        SseEmitter emitter = new SseEmitter(300_000L);
        emitter.onCompletion(() -> removeEmitter(runId, emitter));
        emitter.onTimeout(() -> removeEmitter(runId, emitter));
        emitter.onError(ex -> removeEmitter(runId, emitter));

        // 先重放缺失序号，再挂载到实时列表，避免重放与实时推流乱序
        List<Map<String, Object>> missed = jdbc.queryForList(
                "SELECT seq, kind, payload FROM ai_event WHERE run_id = ? AND seq > ? AND seq<=? ORDER BY seq ASC",
                runId, afterSeq,lastSeq
        );
        for (Map<String, Object> ev : missed) {
            if (!sendSse(emitter, ((Number) ev.get("seq")).longValue(), String.valueOf(ev.get("kind")), ev.get("payload"))) return emitter;
        }
        String state = String.valueOf(runs.get(0).get("state"));
        if (!"running".equals(state)) {
            emitter.complete();
        } else {
            delivered.put(emitter,lastSeq);
            emitters.compute(runId,(key,list) -> {
                if (list==null) list=new CopyOnWriteArrayList<>();
                list.add(emitter);
                return list;
            });
        }
        return emitter;
    }

    public void cancelRun(Long ownerId, UUID runId) {
        cancelRun(ownerId, runId, null);
    }

    public String cancelRun(Long ownerId, UUID runId, String reason) {
        return controls.legacy(ownerId,runId,reason);
    }

    public void appendCancellation(UUID runId, String reason) {
        String message = reason!=null && !reason.isBlank() ? "已取消生成：" + reason.trim() : "已取消生成";
        appendLocked(runId,"run.failed",Map.of("runId",runId.toString(),"state","cancelled","message",message));
    }

    private void appendEvent(RunDispatchService.Lease lease,UUID runId, String kind, Map<String, Object> payload) {
        synchronized (streamLock(runId)) {
            transactions.executeWithoutResult(tx -> {
                if (!jdbc.queryForList("SELECT 1 FROM ai_run WHERE id=? AND state='running' FOR UPDATE",runId).isEmpty()) {
                    if (lease!=null) runDispatch.fence(lease);
                    appendLocked(runId,kind,payload);
                }
            });
        }
    }

    private void appendLocked(UUID runId,String kind,Map<String,Object> payload) {
        Long seq = jdbc.queryForObject(
                "UPDATE ai_run SET last_seq = last_seq + 1, updated_at = NOW() WHERE id = ? RETURNING last_seq",
                Long.class, runId
        );
        if (seq == null) return;
        Map<String, Object> enriched = new LinkedHashMap<>(payload == null ? Map.of() : payload);
        enriched.put("seq", seq);
        String json = toJson(enriched);
        jdbc.update(
                "INSERT INTO ai_event (run_id, seq, kind, payload) VALUES (?, ?, ?, CAST(? AS JSONB))",
                runId, seq, kind, json
        );
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                notifySubscribers(runId,seq,kind,json);
            }
        });
    }

    private void notifySubscribers(UUID runId, long seq, String kind, Object payload) {
        synchronized (streamLock(runId)) {
            var list = emitters.get(runId);
            if (list == null) return;
            for (var em : list) {
                if(seq<=delivered.getOrDefault(em,0L))continue;
                if (!sendSse(em,seq,kind,payload)) removeEmitter(runId,em);
                else delivered.replace(em,seq);
            }
            if ("run.failed".equals(kind) || "run.done".equals(kind) || "run.waiting_approval".equals(kind)) completeEmitters(runId);
        }
    }

    void validateOwnedAttachments(Long ownerId, UUID conversationId, List<String> fileRefs) {
        if (fileRefs == null || fileRefs.isEmpty()) return;
        for (String ref : fileRefs) {
            if (ref == null || ref.isBlank()) throw new BusinessException(400,"无效附件引用");
            UUID attId;
            try {
                attId = UUID.fromString(ref.trim());
            } catch (IllegalArgumentException e) {
                throw new BusinessException(400,"请先登记附件");
            }
            jdbc.update("UPDATE ai_attachment SET conversation_id=? WHERE id=? AND owner_id=? AND conversation_id IS NULL AND expires_at>now()",
                    conversationId,attId,ownerId);
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT expires_at FROM ai_attachment WHERE id = ? AND owner_id = ? AND conversation_id=?",
                    attId, ownerId, conversationId
            );
            if (rows.isEmpty()) {
                throw new BusinessException(403, "附件引用不存在或无权使用: " + ref);
            }
            Object exp = rows.get(0).get("expires_at");
            if (exp instanceof Timestamp ts && ts.toInstant().isBefore(Instant.now())) {
                throw new BusinessException(410, "附件引用已过期，请重新上传: " + ref);
            }
        }
    }

    private static String sanitizeExportText(String raw) {
        if (raw == null || raw.isBlank()) return "";
        return raw.replaceAll("(?i)(Bearer\\s+)[A-Za-z0-9._-]{12,}", "$1***")
                .replaceAll("(?i)(password|passwd|secret|token|apikey)\\s*[:=]\\s*\\S+", "$1=***");
    }

    static String separatePostToolDelta(StringBuilder assistantBuf, String delta, boolean hadToolSinceLastText) {
        if (!hadToolSinceLastText || assistantBuf.isEmpty() || delta == null || delta.isEmpty()) {
            return delta;
        }
        char last = assistantBuf.charAt(assistantBuf.length() - 1);
        char first = delta.charAt(0);
        if (last == '\n' || first == '\n') {
            return delta;
        }
        return "\n\n" + delta;
    }

    static boolean sendSse(SseEmitter emitter, long seq, String kind, Object payload) {
        try {
            emitter.send(SseEmitter.event().id(String.valueOf(seq)).name(kind).data(String.valueOf(payload)));
            return true;
        } catch (java.io.IOException | IllegalStateException disconnected) {
            // A failed write triggers async error dispatch. Calling complete() again can
            // throw from Tomcat and turn an already committed cancellation into a 500.
            return false;
        }
    }

    private void completeEmitters(UUID runId) {
        CopyOnWriteArrayList<SseEmitter> list = emitters.remove(runId);
        if (list != null) {
            list.forEach(em -> {
                delivered.remove(em);
                try { em.complete(); } catch (Exception ignored) {}
            });
        }
    }

    private void removeEmitter(UUID runId, SseEmitter emitter) {
        delivered.remove(emitter);
        emitters.computeIfPresent(runId,(id,list) -> {
            list.remove(emitter);
            return list.isEmpty() ? null : list;
        });
    }

    private Map<String, Object> requireOwnedConversation(Long ownerId, UUID conversationId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM ai_conversation WHERE id = ? AND owner_id = ? AND deleted_at IS NULL",
                conversationId, ownerId
        );
        if (rows.isEmpty()) {
            throw new BusinessException(404, "会话不存在或无权访问");
        }
        return rows.get(0);
    }

    private long nextMessageOrdinal(UUID conversationId) {
        Long max = jdbc.queryForObject(
                "SELECT COALESCE(MAX(ordinal), 0) FROM ai_message WHERE conversation_id = ?",
                Long.class, conversationId
        );
        return (max == null ? 0L : max) + 1;
    }

    private Map<String, Object> toPublicConversation(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", String.valueOf(row.get("id")));
        out.put("title", row.get("title"));
        out.put("modelId", row.get("model"));
        out.put("revision", row.get("revision"));
        out.put("pinned", row.get("pinned"));
        out.put("archived", row.get("archived"));
        out.put("projectId", row.get("project_id"));
        out.put("updatedAt", row.get("updated_at") == null ? "" : row.get("updated_at").toString());
        // 明确不返回 thread_id / upstream_run_id
        return out;
    }

    public record ParsedStreamItem(String kind, Map<String, Object> payload) {}

    /**
     * 解析 DeerFlow 实际 SSE 帧：
     * - event: messages (messages-tuple 数组 [msgObj, metaObj])
     * - event: messages/partial | text.delta
     * - event: tool.started | tool.result | plan.step | page.command
     * 过滤 human 回显与 hide_from_ui 内部提醒，并将 deerflow_error_fallback 识别为 run.failed。
     */
    @SuppressWarnings("unchecked")
    public static List<ParsedStreamItem> parseGatewayEvent(String eventType, String rawData, ObjectMapper mapper) {
        if ("gap".equals(eventType)) {
            return List.of(new ParsedStreamItem("error", Map.of("message", "回复流不完整，请核对已执行步骤后继续")));
        }
        if ("error".equals(eventType) || "run.error".equals(eventType) || "run.failed".equals(eventType)) {
            return List.of(new ParsedStreamItem("error",Map.of("message","DeerFlow 运行中断，请核对已完成步骤")));
        }
        if (rawData == null || rawData.isBlank() || "null".equals(rawData.trim())) {
            return List.of();
        }
        if ("tool.started".equals(eventType) || "tool.result".equals(eventType)
                || "plan.step".equals(eventType) || "page.command".equals(eventType)
                || "artifact".equals(eventType)) {
            try {
                Map<String, Object> m = mapper.readValue(rawData, new TypeReference<>() {});
                if ("tool.result".equals(eventType)) {
                    m = ToolResultDetails.directEvent(m, mapper);
                }
                return List.of(new ParsedStreamItem(eventType, m));
            } catch (Exception e) {
                return List.of();
            }
        }
        if ("values".equals(eventType)) {
            try {
                Map<String, Object> root = mapper.readValue(rawData, new TypeReference<>() {});
                Object rawInterrupts = root.get("__interrupt__");
                if (rawInterrupts == null) return List.of();
                List<?> list = rawInterrupts instanceof List<?> l ? l : List.of(rawInterrupts);
                List<Map<String, Object>> approvalPayloads = new ArrayList<>();
                for (Object intr : list) {
                    if (!(intr instanceof Map<?, ?> im)) continue;
                    Object val = im.get("value");
                    if (val instanceof Map<?, ?> vm && "hitl_approval".equals(vm.get("kind"))) {
                        approvalPayloads.add((Map<String, Object>) vm);
                    }
                }
                Map<String, Object> combined = DeerFlowSessionClient.combineApprovalPayloads(approvalPayloads);
                if (combined != null) {
                    return List.of(new ParsedStreamItem("approval.required", combined));
                }
                return List.of();
            } catch (Exception e) {
                return List.of();
            }
        }
        if ("messages/partial".equals(eventType) || "text.delta".equals(eventType)) {
            try {
                Map<String, Object> m = mapper.readValue(rawData, new TypeReference<>() {});
                String text = extractTextContent(m.get("content"));
                return text.isEmpty() ? List.of() : List.of(new ParsedStreamItem("text.delta", Map.of("delta", text)));
            } catch (Exception e) {
                return List.of();
            }
        }
        if ("messages".equals(eventType) || "messages-tuple".equals(eventType)) {
            try {
                Object parsed = mapper.readValue(rawData, Object.class);
                Map<String, Object> msg = null;
                if (parsed instanceof List<?> tuple && !tuple.isEmpty() && tuple.get(0) instanceof Map<?, ?> m0) {
                    msg = (Map<String, Object>) m0;
                } else if (parsed instanceof Map<?, ?> m) {
                    msg = (Map<String, Object>) m;
                }
                if (msg == null) return List.of();
                Map<String, Object> kw = msg.get("additional_kwargs") instanceof Map<?, ?> km
                        ? (Map<String, Object>) km : Map.of();
                if (Boolean.TRUE.equals(kw.get("hide_from_ui"))) return List.of();
                if (Boolean.TRUE.equals(kw.get("deerflow_error_fallback"))) {
                    String errText = extractTextContent(msg.get("content"));
                    return List.of(new ParsedStreamItem("error", Map.of("message", errText.isBlank() ? "模型服务调用失败" : errText)));
                }
                String type = String.valueOf(msg.getOrDefault("type", "")).toLowerCase(Locale.ROOT);
                if ("human".equals(type) || "humanmessage".equals(type) || "system".equals(type) || "systemmessage".equals(type)) return List.of();

                List<ParsedStreamItem> out = new ArrayList<>();
                if ("ai".equals(type) || "aimessagechunk".equals(type) || "aimessage".equals(type)) {
                    Map<String, Object> usage = extractUsageMetadata(msg, kw);
                    if (usage != null) {
                        out.add(new ParsedStreamItem("token.usage", usage));
                    }
                    Object toolCalls = msg.get("tool_calls");
                    if (toolCalls instanceof List<?> calls) {
                        for (Object c : calls) {
                            if (c instanceof Map<?, ?> cm && cm.get("name") != null) {
                                String name = String.valueOf(cm.get("name"));
                                if (!name.isBlank()) {
                                    out.add(new ParsedStreamItem("tool.started", Map.of("tool", name)));
                                }
                            }
                        }
                    }
                    String text = extractTextContent(msg.get("content"));
                    if (!text.isEmpty()) {
                        out.add(new ParsedStreamItem("text.delta", Map.of("delta", text)));
                    }
                } else if ("tool".equals(type) || "toolmessage".equals(type)) {
                    String name = String.valueOf(msg.getOrDefault("name", "tool"));
                    String status = "error".equalsIgnoreCase(String.valueOf(msg.getOrDefault("status", ""))) ? "failed" : "ok";
                    Map<String, Object> res = new LinkedHashMap<>();
                    res.put("tool", name);
                    res.put("status", status);
                    Object content = msg.get("content");
                    if (content instanceof List<?> parts && !parts.isEmpty() && parts.stream().allMatch(part ->
                            part instanceof String || part instanceof Map<?, ?> block && block.get("text") instanceof String)) {
                        content = extractTextContent(content);
                    }
                    if (content != null) ToolResultDetails.populate(res, content, mapper, true);
                    out.add(new ParsedStreamItem("tool.result", res));
                    Map<String, Object> clarification = HumanInputSupport.extractRequest(msg.get("artifact"), msg.get("tool_call_id"));
                    if (clarification != null) {
                        if (content instanceof String textContent && !textContent.isBlank()) {
                            clarification.put("_fallbackText", textContent);
                        }
                        out.add(new ParsedStreamItem("clarification.required", clarification));
                    }
                }
                return out;
            } catch (Exception e) {
                return List.of();
            }
        }
        return List.of();
    }

    private static String extractTextContent(Object content) {
        if (content == null) return "";
        if (content instanceof String s) return s;
        if (content instanceof List<?> parts) {
            StringBuilder sb = new StringBuilder();
            for (Object part : parts) {
                if (part instanceof String ps) sb.append(ps);
                else if (part instanceof Map<?, ?> pm && pm.get("text") != null) {
                    sb.append(String.valueOf(pm.get("text")));
                }
            }
            return sb.toString();
        }
        return "";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractUsageMetadata(Map<String, Object> msg, Map<String, Object> additionalKwargs) {
        Object raw = msg.get("usage_metadata");
        if (!(raw instanceof Map<?, ?>) && additionalKwargs != null) {
            raw = additionalKwargs.get("usage_metadata");
        }
        if (!(raw instanceof Map<?, ?>)) {
            Object meta = msg.get("response_metadata");
            if (meta instanceof Map<?, ?> rm) {
                raw = rm.get("token_usage");
                if (!(raw instanceof Map<?, ?>)) raw = rm.get("usage");
            }
        }
        if (!(raw instanceof Map<?, ?> usage)) return null;
        long input = toNonNegLong(usage.get("input_tokens"));
        if (input == 0) input = toNonNegLong(usage.get("prompt_tokens"));
        long output = toNonNegLong(usage.get("output_tokens"));
        if (output == 0) output = toNonNegLong(usage.get("completion_tokens"));
        long total = toNonNegLong(usage.get("total_tokens"));
        if (total == 0) total = input + output;
        if (input == 0 && output == 0 && total == 0) return null;
        Map<String, Object> out = new LinkedHashMap<>();
        Object id = msg.get("id");
        if (id != null && !String.valueOf(id).isBlank()) out.put("messageId", String.valueOf(id));
        out.put("inputTokens", input);
        out.put("outputTokens", output);
        out.put("totalTokens", total);
        return out;
    }

    private static long toNonNegLong(Object v) {
        if (v instanceof Number n) {
            long val = n.longValue();
            return Math.max(0L, val);
        }
        return 0L;
    }

    private static Map<String, Object> summarizeTokenUsage(Map<String, long[]> usageByMessageId) {
        if (usageByMessageId == null || usageByMessageId.isEmpty()) return null;
        long input = 0L;
        long output = 0L;
        long total = 0L;
        for (long[] u : usageByMessageId.values()) {
            input += u[0];
            output += u[1];
            total += u[2];
        }
        if (total == 0L) total = input + output;
        if (input == 0L && output == 0L && total == 0L) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("inputTokens", input);
        m.put("outputTokens", output);
        m.put("totalTokens", total);
        return m;
    }

    private String extractDelta(String rawJson) {
        try {
            Map<String, Object> m = objectMapper.readValue(rawJson, new TypeReference<>() {});
            Object content = m.get("content");
            return content == null ? "" : String.valueOf(content);
        } catch (Exception e) {
            return "";
        }
    }

    private String toJson(Object o) {
        try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "{}"; }
    }

    private Map<String, Object> parseJsonMap(Object o) {
        if (o == null) return new LinkedHashMap<>();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return new LinkedHashMap<>(); }
    }

    private List<Map<String, Object>> parseJsonList(Object o) {
        if (o == null) return List.of();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); }
    }

    List<Map<String, Object>> normalizeAndCheckResourceRefs(List<Map<String, Object>> rawRefs) {
        if (rawRefs == null || rawRefs.isEmpty()) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Map<String, Object> raw : rawRefs) {
            if (out.size() >= 20 || raw == null) break;
            String type = raw.get("kind") != null ? String.valueOf(raw.get("kind")).trim()
                    : (raw.get("resourceType") != null ? String.valueOf(raw.get("resourceType")).trim() : "");
            if (!Set.of("datasource", "table", "etl_pipeline", "quality_plan").contains(type)) continue;
            String id = raw.get("id") == null ? "" : String.valueOf(raw.get("id")).trim();
            if (id.isBlank()) continue;
            String parentId = raw.get("parentId") == null ? "" : String.valueOf(raw.get("parentId")).trim();
            String dedupKey = type + ":" + parentId + ":" + id;
            if (!seen.add(dedupKey)) continue;
            String label = raw.get("label") == null || String.valueOf(raw.get("label")).isBlank()
                    ? id : truncate(String.valueOf(raw.get("label")).trim(), 120);

            boolean exists = checkResourceExists(type, id, parentId);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("kind", "resource_ref");
            item.put("resourceType", type);
            item.put("id", id);
            item.put("label", label);
            if (!parentId.isBlank()) item.put("parentId", parentId);
            if (!exists) item.put("stale", true);
            out.add(item);
        }
        return out;
    }

    private boolean checkResourceExists(String type, String id, String parentId) {
        try {
            return switch (type) {
                case "datasource" -> Boolean.TRUE.equals(jdbc.queryForObject(
                        "SELECT EXISTS(SELECT 1 FROM ds_datasource WHERE id = ?)", Boolean.class, Long.parseLong(id)));
                case "table" -> !parentId.isBlank() && Boolean.TRUE.equals(jdbc.queryForObject(
                        "SELECT EXISTS(SELECT 1 FROM ds_datasource WHERE id = ?)", Boolean.class, Long.parseLong(parentId)));
                case "etl_pipeline" -> Boolean.TRUE.equals(jdbc.queryForObject(
                        "SELECT EXISTS(SELECT 1 FROM etl_pipeline WHERE id = ?)", Boolean.class, Long.parseLong(id)));
                case "quality_plan" -> Boolean.TRUE.equals(jdbc.queryForObject(
                        "SELECT EXISTS(SELECT 1 FROM dq_plan WHERE id = ?)", Boolean.class, Long.parseLong(id)));
                default -> false;
            };
        } catch (Exception e) {
            return false;
        }
    }

    private static String formatResourceRefsForPrompt(List<Map<String, Object>> refs) {
        List<String> parts = new ArrayList<>();
        for (Map<String, Object> r : refs) {
            String type = String.valueOf(r.getOrDefault("resourceType", ""));
            String id = String.valueOf(r.getOrDefault("id", ""));
            String label = String.valueOf(r.getOrDefault("label", id));
            String parentId = r.get("parentId") == null ? "" : String.valueOf(r.get("parentId"));
            boolean stale = Boolean.TRUE.equals(r.get("stale"));
            String desc = switch (type) {
                case "datasource" -> "数据源「" + label + "」(id=" + id + ")";
                case "table" -> "数据表「" + label + "」(datasource_id=" + parentId + ", tableName=" + id + ")";
                case "etl_pipeline" -> "离线ETL流程「" + label + "」(id=" + id + ")";
                case "quality_plan" -> "数据质量方案「" + label + "」(id=" + id + ")";
                default -> label;
            };
            if (stale) desc += "[当前资源可能已不存在，请先核实]";
            parts.add(desc);
        }
        return "用户本轮显式引用的平台资源（请优先直接使用下列标识调用工具，并在执行前核实最新状态）：" + String.join("；", parts);
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    static String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}
