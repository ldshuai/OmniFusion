package com.datacollect.ai.conversation;

import com.datacollect.ai.AiAuditLogger;
import com.datacollect.ai.gateway.DeerFlowSessionClient;
import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.BusinessException;
import com.datacollect.governance.mcp.ToolRegistry;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * HITL 工具执行前审批服务（阶段二）。
 * 负责审批载荷装饰与敏感参数脱敏、ai_approval_request 持久化、实时 RBAC 复核、
 * 决策校验与恢复触发、以及取消挂起审批的 all-reject 清理。
 */
@Service
public class ApprovalService {
    private static final Logger log = LoggerFactory.getLogger(ApprovalService.class);
    private static final int DEFAULT_MAX_PAYLOAD_BYTES = 512 * 1024;
    private static final int MAX_REASON_CHARS = 2000;
    private static final String MCP_PREFIX = "omni_platform_";
    private static final Set<String> VALID_DECISIONS = Set.of("approve", "reject", "edit", "approve_thread");

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final ToolRegistry toolRegistry;
    private final DeerFlowSessionClient deerFlow;
    private final TransactionTemplate tx;
    private final ConversationService conversations;
    private final RunDispatchService runDispatch;
    private final AiAuditLogger auditLogger;
    private final ConcurrentHashMap<String, CompletableFuture<Void>> pendingReleases = new ConcurrentHashMap<>();

    public ApprovalService(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            ToolRegistry toolRegistry,
            DeerFlowSessionClient deerFlow,
            TransactionTemplate tx,
            @Lazy ConversationService conversations,
            @Lazy RunDispatchService runDispatch,
            AiAuditLogger auditLogger
    ) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.toolRegistry = toolRegistry;
        this.deerFlow = deerFlow;
        this.tx = tx;
        this.conversations = conversations;
        this.runDispatch = runDispatch;
        this.auditLogger = auditLogger;
    }

    /**
     * 规范化 DeerFlow hitl_approval 载荷，补充中文工具语义与风险等级，并对敏感参数做展示脱敏。
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> normalizeAndDecoratePayload(Map<String, Object> raw) {
        if (raw == null || !"hitl_approval".equals(str(raw.get("kind")))) return null;
        String requestId = firstNonBlank(raw.get("request_id"), raw.get("requestId"));
        List<?> rawActions = raw.get("actions") instanceof List<?> l ? l : List.of();
        if (rawActions.isEmpty()) return null;

        List<Map<String, Object>> actions = new ArrayList<>();
        List<String> pendingToolCallIds = new ArrayList<>();
        for (Object item : rawActions) {
            if (!(item instanceof Map<?, ?> am)) continue;
            Map<String, Object> a = (Map<String, Object>) am;
            String actionReqId = firstNonBlank(a.get("request_id"), a.get("requestId"), requestId);
            String toolCallId = firstNonBlank(a.get("tool_call_id"), a.get("toolCallId"));
            String toolName = firstNonBlank(a.get("tool_name"), a.get("toolName"));
            if (actionReqId == null || toolCallId == null || toolName == null) continue;
            if (requestId == null) requestId = actionReqId;

            String shortName = stripPrefix(toolName);
            Optional<ToolRegistry.ToolDefinition> defOpt = toolRegistry.findDefinition(shortName);
            String description = defOpt.map(ToolRegistry.ToolDefinition::description).orElse("");
            String displayName = deriveDisplayName(shortName, description);
            String toolKind = defOpt.map(ToolRegistry.ToolDefinition::kind).orElse("tool");
            String approvalPolicy = defOpt.map(d -> str(d.meta().get("approvalPolicy"))).orElse("auto");
            String riskLevel = "always_ask".equals(approvalPolicy) ? "high"
                    : ("allow".equals(approvalPolicy) ? "low" : "medium");

            List<String> sensitiveFields = new ArrayList<>();
            Object sanitizedArgs = maskSensitive(a.get("args"), sensitiveFields, "");
            Object sanitizedSummary = a.get("args_summary") != null
                    ? maskSensitive(a.get("args_summary"), new ArrayList<>(), "")
                    : sanitizedArgs;

            Map<String, Object> decorated = new LinkedHashMap<>();
            decorated.put("requestId", actionReqId);
            decorated.put("toolCallId", toolCallId);
            decorated.put("toolName", toolName);
            decorated.put("shortToolName", shortName);
            decorated.put("displayName", displayName);
            if (!description.isBlank()) decorated.put("toolDescription", description);
            decorated.put("toolKind", toolKind);
            decorated.put("approvalPolicy", approvalPolicy);
            decorated.put("riskLevel", riskLevel);
            decorated.put("reason", firstNonBlank(a.get("reason"), "该操作需要人工确认后执行"));
            decorated.put("args", sanitizedArgs instanceof Map<?, ?> ? sanitizedArgs : Map.of());
            decorated.put("argsSummary", sanitizedSummary instanceof Map<?, ?> ? sanitizedSummary : Map.of());
            if (!sensitiveFields.isEmpty()) decorated.put("sensitiveFields", sensitiveFields);
            Object schema = a.get("args_schema") != null ? a.get("args_schema") : a.get("argsSchema");
            if (schema instanceof Map<?, ?>) decorated.put("argsSchema", schema);
            Object fp = a.get("fingerprint");
            if (fp != null) decorated.put("fingerprint", String.valueOf(fp));
            boolean grantAllowed = Boolean.TRUE.equals(a.get("grant_allowed"))
                    || Boolean.TRUE.equals(a.get("grantAllowed"));
            decorated.put("grantAllowed", grantAllowed);

            actions.add(decorated);
            pendingToolCallIds.add(toolCallId);
        }
        if (actions.isEmpty() || requestId == null) return null;

        List<String> allowedDecisions = new ArrayList<>();
        Object rawDecisions = raw.get("allowed_decisions") != null ? raw.get("allowed_decisions") : raw.get("allowedDecisions");
        if (rawDecisions instanceof List<?> dl) {
            for (Object d : dl) {
                String ds = str(d);
                if (ds != null && VALID_DECISIONS.contains(ds) && !allowedDecisions.contains(ds)) {
                    allowedDecisions.add(ds);
                }
            }
        }
        if (allowedDecisions.isEmpty()) {
            allowedDecisions = new ArrayList<>(List.of("approve", "reject"));
        }
        int maxPayloadBytes = raw.get("max_payload_bytes") instanceof Number n ? n.intValue()
                : (raw.get("maxPayloadBytes") instanceof Number n2 ? n2.intValue() : DEFAULT_MAX_PAYLOAD_BYTES);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("version", raw.get("version") instanceof Number vn ? vn.intValue() : 2);
        out.put("kind", "hitl_approval");
        out.put("requestId", requestId);
        out.put("maxPayloadBytes", maxPayloadBytes);
        out.put("actions", actions);
        out.put("allowedDecisions", allowedDecisions);
        out.put("pendingToolCallIds", pendingToolCallIds);
        return out;
    }

    /**
     * 幂等落库一条待审批请求（调用者可处于已有事务中）。
     */
    public Map<String, Object> recordPendingApproval(
            UUID runId,
            UUID conversationId,
            Long ownerId,
            String upstreamRunId,
            Map<String, Object> rawPayload
    ) {
        Map<String, Object> decorated = normalizeAndDecoratePayload(rawPayload);
        if (decorated == null) return null;
        decorated.put("runId", runId.toString());
        String requestId = String.valueOf(decorated.get("requestId"));
        String json = toJson(decorated);
        jdbc.update("""
                INSERT INTO ai_approval_request (request_id, run_id, conversation_id, owner_id, upstream_run_id, kind, status, payload)
                VALUES (?, ?, ?, ?, ?, 'hitl_approval', 'pending', CAST(? AS JSONB))
                ON CONFLICT (request_id) DO UPDATE SET
                    upstream_run_id = COALESCE(ai_approval_request.upstream_run_id, EXCLUDED.upstream_run_id),
                    updated_at = now()
                """, requestId, runId, conversationId, ownerId, upstreamRunId, json);
        return decorated;
    }

    public Map<String, Object> findPendingForConversation(Long ownerId, UUID conversationId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT a.request_id, a.run_id, a.payload, a.created_at
                FROM ai_approval_request a
                JOIN ai_run r ON r.id = a.run_id
                WHERE a.conversation_id = ? AND a.owner_id = ? AND a.status = 'pending' AND r.state = 'waiting_approval'
                ORDER BY a.created_at DESC LIMIT 1
                """, conversationId, ownerId);
        if (rows.isEmpty()) return null;
        Map<String, Object> card = parseJsonMap(rows.get(0).get("payload"));
        if (card.isEmpty()) return null;
        card.putIfAbsent("requestId", String.valueOf(rows.get(0).get("request_id")));
        card.putIfAbsent("runId", String.valueOf(rows.get(0).get("run_id")));
        return card;
    }

    public Map<String, Object> listApprovals(Long ownerId, UUID conversationId) {
        String threadId = conversations.findOwnedThreadId(ownerId, conversationId);
        List<Map<String, Object>> pendingRows = jdbc.queryForList("""
                SELECT a.request_id, a.run_id, a.payload, a.created_at
                FROM ai_approval_request a
                JOIN ai_run r ON r.id = a.run_id
                WHERE a.conversation_id = ? AND a.owner_id = ? AND a.status = 'pending' AND r.state = 'waiting_approval'
                ORDER BY a.created_at DESC
                """, conversationId, ownerId);
        List<Map<String, Object>> pending = new ArrayList<>();
        for (var row : pendingRows) {
            Map<String, Object> card = parseJsonMap(row.get("payload"));
            card.putIfAbsent("requestId", String.valueOf(row.get("request_id")));
            card.putIfAbsent("runId", String.valueOf(row.get("run_id")));
            pending.add(card);
        }
        Map<String, Object> upstream = deerFlow.listToolApprovals(threadId, ownerId);
        Object grants = upstream.get("grants") instanceof List<?> ? upstream.get("grants") : List.of();
        return Map.of("pending", pending, "grants", grants);
    }

    public Map<String, Object> revokeGrants(Long ownerId, UUID conversationId) {
        String threadId = conversations.findOwnedThreadId(ownerId, conversationId);
        boolean revoked = deerFlow.revokeApprovalGrants(threadId, ownerId);
        return Map.of("revoked", revoked);
    }

    /**
     * 校验用户提交的审批决策、实时复核工具权限、持久化决策并恢复上游执行流。
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> resolveApproval(
            AuthPrincipal user,
            UUID runId,
            String requestId,
            List<Map<String, Object>> rawResponses,
            List<String> currentAuthorizedTools
    ) {
        Long ownerId = user.userId();
        if (rawResponses == null || rawResponses.isEmpty()) {
            throw new BusinessException(400, "审批响应列表不能为空");
        }
        long startNs = System.nanoTime();

        Map<String, Object> result = tx.execute(status -> {
            List<Map<String, Object>> runRows = jdbc.queryForList("""
                    SELECT r.id, r.conversation_id, r.state, r.page_ref, r.tab_id, r.without_memory,
                           c.thread_id, c.model, c.project_id, c.agent, c.owner_id
                    FROM ai_run r
                    JOIN ai_conversation c ON c.id = r.conversation_id
                    WHERE r.id = ? AND c.owner_id = ? AND c.deleted_at IS NULL
                    FOR UPDATE OF c, r
                    """, runId, ownerId);
            if (runRows.isEmpty()) {
                throw new BusinessException(404, "运行记录不存在或无权访问");
            }
            Map<String, Object> runRow = runRows.get(0);
            UUID conversationId = (UUID) runRow.get("conversation_id");
            String runState = String.valueOf(runRow.get("state"));

            List<Map<String, Object>> reqRows = jdbc.queryForList("""
                    SELECT * FROM ai_approval_request
                    WHERE request_id = ? AND run_id = ? AND owner_id = ?
                    FOR UPDATE
                    """, requestId, runId, ownerId);
            if (reqRows.isEmpty()) {
                throw new BusinessException(404, "审批请求不存在或无权访问");
            }
            Map<String, Object> reqRow = reqRows.get(0);
            String reqStatus = String.valueOf(reqRow.get("status"));
            Map<String, Object> payload = parseJsonMap(reqRow.get("payload"));

            List<Map<String, Object>> validatedResponses = validateDecisionResponses(payload, rawResponses);
            String decisionJson = toJson(Map.of("responses", validatedResponses));

            if (!"pending".equals(reqStatus)) {
                String existingDecision = reqRow.get("decision_payload") == null ? "" : reqRow.get("decision_payload").toString();
                if (toJson(parseJsonMap(existingDecision)).equals(decisionJson)) {
                    return Map.of(
                            "runId", runId.toString(),
                            "eventsUrl", "/api/ai/v2/runs/" + runId + "/events",
                            "accepted", true,
                            "reused", true
                    );
                }
                throw new BusinessException(409, "该审批请求已处理（当前状态: " + reqStatus + "）");
            }
            if (!"waiting_approval".equals(runState)) {
                throw new BusinessException(409, "当前运行未处于等待审批状态（当前状态: " + runState + "）");
            }

            // 实时权限复核：批准/改参/授权前必须确认用户当前仍持有目标治理工具权限
            List<Map<String, Object>> actions = payload.get("actions") instanceof List<?> l
                    ? (List<Map<String, Object>>) l : List.of();
            Map<String, Map<String, Object>> actionByReqId = new LinkedHashMap<>();
            for (var a : actions) actionByReqId.put(String.valueOf(a.get("requestId")), a);
            Set<String> scopeSet = currentAuthorizedTools == null ? Set.of() : new HashSet<>(currentAuthorizedTools);

            boolean anyApproveOrEdit = false;
            boolean anyEdit = false;
            for (var resp : validatedResponses) {
                String opt = String.valueOf(resp.get("option_id"));
                if ("reject".equals(opt)) continue;
                anyApproveOrEdit = true;
                if ("edit".equals(opt)) anyEdit = true;
                Map<String, Object> action = actionByReqId.get(String.valueOf(resp.get("request_id")));
                String shortName = action == null ? "" : String.valueOf(action.getOrDefault("shortToolName", ""));
                if (!shortName.isBlank() && toolRegistry.findDefinition(shortName).isPresent() && !scopeSet.contains(shortName)) {
                    auditLogger.record(runId.toString(), "user:" + ownerId, "approval.resolve", shortName,
                            conversationId.toString(), "DENY", elapsedMs(startNs), "TOOL_REVOKED");
                    throw new BusinessException(403, "当前账号已无权执行工具「" + shortName + "」，请拒绝该操作或联系管理员");
                }
            }

            String nextReqStatus = !anyApproveOrEdit ? "rejected" : (anyEdit ? "edited" : "approved");
            jdbc.update("""
                    UPDATE ai_approval_request
                    SET status = ?, decision_payload = CAST(? AS JSONB), resolved_by = ?, resolved_at = now(), updated_at = now()
                    WHERE request_id = ? AND status = 'pending'
                    """, nextReqStatus, decisionJson, ownerId, requestId);

            int updatedRun = jdbc.update(
                    "UPDATE ai_run SET state = 'running', updated_at = now() WHERE id = ? AND state = 'waiting_approval'",
                    runId
            );
            if (updatedRun != 1) {
                throw new BusinessException(409, "运行状态已变更，无法恢复审批");
            }

            conversations.appendApprovalResolved(runId, requestId, nextReqStatus, validatedResponses);

            String threadId = String.valueOf(runRow.get("thread_id"));
            String modelId = String.valueOf(runRow.get("model"));
            Map<String, Object> page = new LinkedHashMap<>();
            page.put("conversationId", conversationId.toString());
            if (runRow.get("page_ref") != null) page.put("pageRef", runRow.get("page_ref"));
            if (runRow.get("tab_id") != null) page.put("tabId", runRow.get("tab_id"));
            if (Boolean.TRUE.equals(runRow.get("without_memory"))) page.put("withoutMemory", true);
            List<String> scopes = currentAuthorizedTools == null ? List.of() : List.copyOf(currentAuthorizedTools);

            if (runDispatch != null && runDispatch.enabled()) {
                runDispatch.prepareResume(runId, ownerId, conversationId, threadId,
                        (String) runRow.get("project_id"), (String) runRow.get("agent"),
                        modelId, page, scopes, validatedResponses);
            } else {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCommit() {
                        conversations.submitResumeRun(runId, ownerId, conversationId, threadId,
                                modelId, page, scopes, validatedResponses);
                    }
                });
            }

            auditLogger.record(runId.toString(), "user:" + ownerId, "approval.resolve", requestId,
                    conversationId.toString(), "ALLOW", elapsedMs(startNs), nextReqStatus.toUpperCase(Locale.ROOT));

            return Map.of(
                    "runId", runId.toString(),
                    "eventsUrl", "/api/ai/v2/runs/" + runId + "/events",
                    "accepted", true,
                    "reused", false
            );
        });
        return result == null ? Map.of() : result;
    }

    /**
     * 取消等待审批的运行：构建 all-reject 决策，通过 DeerFlow 逃生通道释放挂起检查点。
     * 返回待释放的 threadId（调用方可在事务提交后调用 {@link #awaitPendingRelease} 等待上游释放完成）。
     */
    @SuppressWarnings("unchecked")
    public String cancelPendingApprovalsForRun(Long ownerId, UUID runId, String reason) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT a.request_id, a.payload, c.thread_id, c.model
                FROM ai_approval_request a
                JOIN ai_conversation c ON c.id = a.conversation_id
                WHERE a.run_id = ? AND a.owner_id = ? AND a.status = 'pending'
                """, runId, ownerId);
        if (rows.isEmpty()) return null;

        List<Map<String, Object>> rejectResponses = new ArrayList<>();
        String threadId = String.valueOf(rows.get(0).get("thread_id"));
        String modelId = String.valueOf(rows.get(0).get("model"));
        String safeReason = (reason == null || reason.isBlank()) ? "用户取消了当前运行" : reason.trim();
        if (safeReason.length() > MAX_REASON_CHARS) safeReason = safeReason.substring(0, MAX_REASON_CHARS);

        for (var row : rows) {
            Map<String, Object> payload = parseJsonMap(row.get("payload"));
            List<Map<String, Object>> actions = payload.get("actions") instanceof List<?> l
                    ? (List<Map<String, Object>>) l : List.of();
            for (var a : actions) {
                Map<String, Object> rej = new LinkedHashMap<>();
                rej.put("request_id", a.get("requestId"));
                rej.put("tool_call_id", a.get("toolCallId"));
                rej.put("option_id", "reject");
                rej.put("value", safeReason);
                rejectResponses.add(rej);
            }
        }

        jdbc.update("""
                UPDATE ai_approval_request
                SET status = 'cancelled', resolved_by = ?, resolved_at = now(), updated_at = now()
                WHERE run_id = ? AND owner_id = ? AND status = 'pending'
                """, ownerId, runId, ownerId);
        jdbc.update("""
                UPDATE ai_run_dispatch
                SET state = 'cancelled', interaction_state = 'clear', lease_owner = NULL, lease_until = NULL, updated_at = now()
                WHERE run_id = ? AND interaction_state = 'pending_approval'
                """, runId);

        if (!rejectResponses.isEmpty()) {
            CompletableFuture<Void> future = new CompletableFuture<>();
            pendingReleases.put(threadId, future);
            Runnable release = () -> {
                try {
                    deerFlow.rejectPendingApprovalBestEffort(
                            threadId, runId.toString(), "user:" + ownerId, modelId, rejectResponses);
                } finally {
                    future.complete(null);
                    pendingReleases.remove(threadId, future);
                }
            };
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCommit() {
                        conversations.runAsync(release);
                    }
                    @Override public void afterCompletion(int status) {
                        if (status != STATUS_COMMITTED) {
                            future.complete(null);
                            pendingReleases.remove(threadId, future);
                        }
                    }
                });
            } else {
                conversations.runAsync(release);
            }
            return threadId;
        }
        return null;
    }

    /**
     * 等待同一线程上正在执行的 all-reject 取消清理结束，避免紧随其后的新消息或删会话触发上游 409。
     */
    public void awaitPendingRelease(String threadId, long timeoutMs) {
        if (threadId == null || threadId.isBlank()) return;
        CompletableFuture<Void> future = pendingReleases.get(threadId);
        if (future == null || future.isDone()) return;
        try {
            future.get(Math.max(100L, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("Waiting for pending approval release timed out or failed for threadId={}: {}",
                    threadId, e.getClass().getSimpleName());
        }
    }

    /**
     * 严格校验决策响应列表并输出规范化 snake_case 列表（供 DeerFlow command.resume 使用）。
     */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> validateDecisionResponses(
            Map<String, Object> payload,
            List<Map<String, Object>> rawResponses
    ) {
        List<Map<String, Object>> actions = payload.get("actions") instanceof List<?> l
                ? (List<Map<String, Object>>) l : List.of();
        if (actions.isEmpty()) {
            throw new BusinessException(422, "待审批载荷缺少有效操作列表");
        }
        if (rawResponses.size() != actions.size()) {
            throw new BusinessException(422, "请为全部 " + actions.size() + " 项待审批操作提交决策");
        }
        Set<String> allowedDecisions = new HashSet<>();
        if (payload.get("allowedDecisions") instanceof List<?> dl) {
            for (Object d : dl) if (d != null) allowedDecisions.add(String.valueOf(d));
        }
        int maxPayloadBytes = payload.get("maxPayloadBytes") instanceof Number n
                ? n.intValue() : DEFAULT_MAX_PAYLOAD_BYTES;

        Map<String, Map<String, Object>> byReqId = new LinkedHashMap<>();
        for (var a : actions) byReqId.put(String.valueOf(a.get("requestId")), a);

        Set<String> seenReqIds = new HashSet<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rawResponses) {
            if (r == null) throw new BusinessException(422, "审批响应项不能为空");
            String reqId = firstNonBlank(r.get("requestId"), r.get("request_id"));
            String callId = firstNonBlank(r.get("toolCallId"), r.get("tool_call_id"));
            String optId = firstNonBlank(r.get("optionId"), r.get("option_id"));
            if (reqId == null || callId == null || optId == null) {
                throw new BusinessException(422, "审批响应缺少 requestId / toolCallId / optionId");
            }
            Map<String, Object> action = byReqId.get(reqId);
            if (action == null || !callId.equals(String.valueOf(action.get("toolCallId"))) || !seenReqIds.add(reqId)) {
                throw new BusinessException(422, "审批响应与待审批操作标识不匹配或存在重复");
            }
            if (!VALID_DECISIONS.contains(optId) || (!allowedDecisions.isEmpty() && !allowedDecisions.contains(optId))) {
                throw new BusinessException(422, "不支持的审批决策类型: " + optId);
            }
            if ("approve_thread".equals(optId) && !Boolean.TRUE.equals(action.get("grantAllowed"))) {
                throw new BusinessException(422, "该高风险工具禁止使用会话级持久授权");
            }

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("request_id", reqId);
            item.put("tool_call_id", callId);
            item.put("option_id", optId);

            if ("edit".equals(optId)) {
                Object rawArgs = r.get("args");
                if (!(rawArgs instanceof Map<?, ?> argsMap)) {
                    throw new BusinessException(422, "edit 决策必须提供 JSON 对象格式的 args");
                }
                String argsJson = toJson(argsMap);
                if (argsJson.getBytes(StandardCharsets.UTF_8).length > maxPayloadBytes) {
                    throw new BusinessException(422, "修改后的工具参数超出大小限制");
                }
                validateEditedArgs(action, argsMap);
                item.put("args", argsMap);
            }
            if (r.get("value") != null) {
                String val = String.valueOf(r.get("value"));
                if (val.length() > MAX_REASON_CHARS) {
                    throw new BusinessException(422, "审批说明不能超过 2000 字符");
                }
                item.put("value", val);
            }
            out.add(item);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private void validateEditedArgs(Map<String, Object> action, Map<?, ?> argsMap) {
        // Guard against submitting masked placeholder "***" for sensitive fields
        if (action.get("sensitiveFields") instanceof List<?> sensitiveList && !sensitiveList.isEmpty()) {
            rejectMaskedSensitivePlaceholder(argsMap, "");
        }
        Object rawSchema = action.get("argsSchema");
        if (!(rawSchema instanceof Map<?, ?> schemaMap)) return;

        Map<String, Object> props = schemaMap.get("properties") instanceof Map<?, ?> p
                ? (Map<String, Object>) p : Map.of();
        if (!props.isEmpty()) {
            for (Object k : argsMap.keySet()) {
                if (!props.containsKey(String.valueOf(k))) {
                    throw new BusinessException(422, "修改后的参数包含未声明字段: " + k);
                }
            }
        }
        if (schemaMap.get("required") instanceof List<?> reqList) {
            for (Object req : reqList) {
                String key = String.valueOf(req);
                if (!argsMap.containsKey(key) || argsMap.get(key) == null) {
                    throw new BusinessException(422, "修改后的参数缺少必填字段: " + key);
                }
            }
        }
        for (Map.Entry<?, ?> entry : argsMap.entrySet()) {
            String key = String.valueOf(entry.getKey());
            Object val = entry.getValue();
            if (!(props.get(key) instanceof Map<?, ?> spec)) continue;
            if (val == null) {
                if (!(spec.get("type") instanceof List<?> types && types.contains("null"))) {
                    throw new BusinessException(422, "参数 " + key + " 不能为 null");
                }
                continue;
            }
            Object expectedType = spec.get("type");
            if (expectedType instanceof String t && !matchesJsonType(val, t)) {
                throw new BusinessException(422, "参数 " + key + " 类型应为 " + t);
            } else if (expectedType instanceof List<?> types
                    && types.stream().noneMatch(t -> t instanceof String s && matchesJsonType(val, s))) {
                throw new BusinessException(422, "参数 " + key + " 类型不符合约束");
            }
            if (spec.get("enum") instanceof List<?> allowed && !allowed.isEmpty()) {
                boolean matched = allowed.stream().anyMatch(a -> Objects.equals(String.valueOf(a), String.valueOf(val)));
                if (!matched) {
                    throw new BusinessException(422, "参数 " + key + " 取值不在允许枚举范围内");
                }
            }
        }
    }

    private static void rejectMaskedSensitivePlaceholder(Object value, String prefix) {
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String key = String.valueOf(e.getKey());
                String path = prefix.isEmpty() ? key : prefix + "." + key;
                if (isSensitiveKey(key) && "***".equals(e.getValue())) {
                    throw new BusinessException(422, "敏感字段「" + path + "」当前为脱敏占位值，编辑参数时请重新输入有效值或取消编辑直接批准");
                }
                rejectMaskedSensitivePlaceholder(e.getValue(), path);
            }
        } else if (value instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                rejectMaskedSensitivePlaceholder(list.get(i), prefix + "[" + i + "]");
            }
        }
    }

    private static boolean matchesJsonType(Object val, String type) {
        return switch (type) {
            case "null" -> val == null;
            case "string" -> val instanceof String;
            case "boolean" -> val instanceof Boolean;
            case "integer" -> val instanceof Integer || val instanceof Long || val instanceof Short || val instanceof Byte;
            case "number" -> val instanceof Number;
            case "object" -> val instanceof Map<?, ?>;
            case "array" -> val instanceof List<?>;
            default -> true;
        };
    }

    static Object maskSensitive(Object value, List<String> sensitiveFields, String prefix) {
        if (value == null) return null;
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String key = String.valueOf(e.getKey());
                String path = prefix.isEmpty() ? key : prefix + "." + key;
                if (isSensitiveKey(key)) {
                    sensitiveFields.add(path);
                    out.put(key, e.getValue() == null ? null : "***");
                } else {
                    out.put(key, maskSensitive(e.getValue(), sensitiveFields, path));
                }
            }
            return out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (int i = 0; i < list.size(); i++) {
                out.add(maskSensitive(list.get(i), sensitiveFields, prefix + "[" + i + "]"));
            }
            return out;
        }
        return value;
    }

    private static boolean isSensitiveKey(String key) {
        if (key == null) return false;
        String lower = key.toLowerCase(Locale.ROOT);
        return lower.contains("password") || lower.contains("passwd") || lower.equals("pwd")
                || lower.contains("secret") || lower.contains("token") || lower.contains("apikey")
                || lower.contains("api_key") || lower.contains("private_key") || lower.contains("privatekey")
                || lower.contains("access_key") || lower.contains("authorization")
                || lower.contains("cookie") || lower.contains("credential");
    }

    private static String stripPrefix(String name) {
        if (name != null && name.startsWith(MCP_PREFIX)) {
            return name.substring(MCP_PREFIX.length());
        }
        return name == null ? "" : name;
    }

    private static String deriveDisplayName(String shortName, String description) {
        if (description != null && !description.isBlank()) {
            int sep = description.indexOf('。');
            String head = sep > 0 && sep <= 28 ? description.substring(0, sep) : description.trim();
            if (head.length() <= 28 && !head.isBlank()) return head;
        }
        return shortName;
    }

    private String toJson(Object o) {
        try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "{}"; }
    }

    private Map<String, Object> parseJsonMap(Object o) {
        if (o == null) return new LinkedHashMap<>();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); }
        catch (Exception e) { return new LinkedHashMap<>(); }
    }

    private static String firstNonBlank(Object... values) {
        for (Object v : values) {
            String s = str(v);
            if (s != null) return s;
        }
        return null;
    }

    private static String str(Object v) {
        if (v == null) return null;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : s;
    }

    private static long elapsedMs(long startNs) {
        return (System.nanoTime() - startNs) / 1_000_000L;
    }
}
