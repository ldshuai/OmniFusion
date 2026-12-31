package com.datacollect.ai.conversation;

import com.datacollect.ai.execution.PlanService;
import com.datacollect.ai.sandbox.GisArtifacts;
import com.datacollect.ai.sql.SqlAnalysisArtifacts;
import com.datacollect.ai.sql.SqlResultSnapshots;
import com.datacollect.ai.sandbox.GisJobFeed;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import com.datacollect.ai.gateway.DeerFlowSessionClient;
import com.datacollect.ai.interaction.PageBridge;
import com.datacollect.auth.AuthPrincipal;
import com.datacollect.etl.GraphPatchService;
import com.datacollect.etl.DagModels;
import com.datacollect.common.BusinessException;
import com.datacollect.common.Result;
import com.datacollect.datasource.FileResourceService;
import com.datacollect.governance.mcp.ToolRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.*;

/**
 * 统一 AI v2 API 控制器（P04 / P05 / P06）。
 * 严格遵循 docs/25-数据治理助手分阶段详细实施方案/附录/前后端接口契约.md。
 */
@RestController
@RequestMapping("/api/ai/v2")
public class AiV2Controller {

    @Autowired
    private FollowUpService followUps;
    @Autowired(required = false)
    private ApprovalService approvalService;
    private final ConversationService conversationService;
    private final DeerFlowSessionClient deerFlow;
    private final PageBridge pageBridge;
    private final PlanService planService;
    private final ToolRegistry toolRegistry;
    private final FileResourceService fileResourceService;

    private final GraphPatchService graphs;
    private final GisArtifacts gisArtifacts;
    private final SqlAnalysisArtifacts sqlArtifacts;
    private final GisJobFeed gisFeed;
    private SqlResultSnapshots sqlResultSnapshots;

    @Autowired(required = false)
    public void setSqlResultSnapshots(SqlResultSnapshots sqlResultSnapshots) {
        this.sqlResultSnapshots = sqlResultSnapshots;
    }

    @PostMapping("/canvas-snapshots")
    public Result<Map<String, String>> snapshot(@AuthenticationPrincipal AuthPrincipal user,
                                                @RequestBody DagModels.DagDefinition dag) {
        return Result.ok(Map.of("dagRef", graphs.snapshot(requireUser(user), dag)));
    }

    public AiV2Controller(
            GraphPatchService graphs,
            ConversationService conversationService,
            DeerFlowSessionClient deerFlow,
            PageBridge pageBridge,
            PlanService planService,
            ToolRegistry toolRegistry,
            FileResourceService fileResourceService, GisArtifacts gisArtifacts, GisJobFeed gisFeed
    ) {
        this(graphs, conversationService, deerFlow, pageBridge, planService, toolRegistry,
                fileResourceService, gisArtifacts, null, gisFeed);
    }

    @Autowired
    public AiV2Controller(
            GraphPatchService graphs,
            ConversationService conversationService,
            DeerFlowSessionClient deerFlow,
            PageBridge pageBridge,
            PlanService planService,
            ToolRegistry toolRegistry,
            FileResourceService fileResourceService, GisArtifacts gisArtifacts,
            SqlAnalysisArtifacts sqlArtifacts, GisJobFeed gisFeed
    ) {
        this.conversationService = conversationService;
        this.deerFlow = deerFlow;
        this.graphs = graphs;
        this.gisArtifacts = gisArtifacts;
        this.sqlArtifacts = sqlArtifacts;
        this.gisFeed = gisFeed;
        this.pageBridge = pageBridge;
        this.planService = planService;
        this.toolRegistry = toolRegistry;
        this.fileResourceService = fileResourceService;
    }

    @GetMapping("/models")
    public Result<Map<String, Object>> models(@AuthenticationPrincipal AuthPrincipal user) {
        requireUser(user);
        return Result.ok(Map.of("items", conversationService.listModels()));
    }

    @GetMapping("/tools")
    public Result<?> tools(@AuthenticationPrincipal AuthPrincipal user) {
        requireUser(user);
        return Result.ok(toolRegistry.allDefinitions().stream()
                .filter(t -> toolRegistry.hasHandler(t.name()) && isToolAllowedForUser(user, t))
                .map(t -> Map.of("name", t.name(), "description", t.description(), "kind", t.kind(),
                        "skill", t.meta().getOrDefault("skill", ""))).toList());
    }

    @PostMapping("/conversations/{id}/branches/{message}")
    public Result<?> branch(@AuthenticationPrincipal AuthPrincipal user, @PathVariable UUID id,
                            @PathVariable UUID message) {
        return Result.ok(conversationService.branch(requireUser(user), id, message));
    }

    @DeleteMapping("/memory/facts/{id}")
    public Result<?> deleteFact(@AuthenticationPrincipal AuthPrincipal user, @PathVariable String id) {
        return Result.ok(deerFlow.deleteMemoryFact(requireUser(user),id));
    }

    @PostMapping("/conversations")
    public ResponseEntity<Result<Map<String, Object>>> createConversation(
            @AuthenticationPrincipal AuthPrincipal user,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        Long ownerId = requireUser(user);
        String title = body == null ? null : strOrNull(body.get("title"));
        String modelId = body == null ? null : strOrNull(body.get("modelId"));
        String projectId = body == null ? null : strOrNull(body.get("projectId"));
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Result.ok(conversationService.createConversation(ownerId, title, modelId, projectId)));
    }

    @GetMapping("/conversations")
    public Result<Map<String, Object>> listConversations(
            @AuthenticationPrincipal AuthPrincipal user,
            @RequestParam(required = false) String query,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Boolean archived,
            @RequestParam(required = false) String projectId,
            @RequestParam(required = false) Boolean unassignedOnly,
            @RequestParam(defaultValue = "50") int limit
    ) {
        return Result.ok(conversationService.listConversations(
                requireUser(user), query, cursor, archived, projectId, unassignedOnly, limit
        ));
    }

    @PatchMapping("/conversations/{id}/project")
    public Result<Map<String, Object>> moveConversationToProject(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable UUID id,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        String projectId = body == null ? null : strOrNull(body.get("projectId"));
        return Result.ok(conversationService.moveConversationToProject(requireUser(user), id, projectId));
    }

    @GetMapping(value="/conversations/{id}/job-events", produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter jobEvents(@AuthenticationPrincipal AuthPrincipal user, @PathVariable UUID id,
                                @RequestHeader(value="Last-Event-ID",required=false) String cursor) {
        Long owner=requireUser(user);
        try {
            return gisFeed.subscribe(owner,id,cursor==null || cursor.isBlank() ? null : Long.valueOf(cursor.trim()));
        } catch (NumberFormatException invalid) {
            throw new BusinessException(410,"请重新加载会话快照");
        }
    }

    @GetMapping("/conversations/{id}/artifacts/{artifactId}/download")
    public ResponseEntity<StreamingResponseBody> downloadGisArtifact(@AuthenticationPrincipal AuthPrincipal user,
            @PathVariable UUID id,@PathVariable UUID artifactId) {
        long owner = requireUser(user);
        if (sqlArtifacts != null) {
            var sql = sqlArtifacts.tryDownload(owner, id, artifactId);
            if (sql.isPresent()) return sql.get();
        }
        return gisArtifacts.download(owner, id, artifactId);
    }

    @GetMapping("/sql-snapshots/{snapshotId}")
    public Result<Map<String, Object>> getSqlSnapshot(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable UUID snapshotId
    ) {
        long owner = requireUser(user);
        if (sqlResultSnapshots == null) {
            throw new BusinessException(404, "SQL 查询结果快照不存在");
        }
        return Result.ok(sqlResultSnapshots.findOwned(owner, snapshotId)
                .orElseThrow(() -> new BusinessException(404, "SQL 查询结果快照不存在或无权访问")));
    }

    @GetMapping("/conversations/{id}/messages")
    public Result<Map<String, Object>> getMessages(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable UUID id,
            @RequestParam(required = false) Long before,
            @RequestParam(defaultValue = "100") int limit
    ) {
        return Result.ok(conversationService.getMessages(requireUser(user), id, before, limit));
    }

    @PatchMapping("/conversations/{id}")
    public Result<Map<String, Object>> updateConversation(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable UUID id,
            @RequestBody Map<String, Object> patch
    ) {
        return Result.ok(conversationService.updateConversation(requireUser(user), id, patch));
    }

    @DeleteMapping("/conversations/{id}")
    public Result<Void> deleteConversation(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable UUID id
    ) {
        conversationService.deleteConversation(requireUser(user), id);
        return Result.ok();
    }

    @GetMapping("/conversations/{id}/export")
    public Result<Map<String, Object>> exportConversation(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable UUID id,
            @RequestParam(defaultValue = "md") String format
    ) {
        return Result.ok(conversationService.exportConversation(requireUser(user), id, format));
    }

    @GetMapping("/conversations/{id}/context-usage")
    public Result<Map<String, Object>> getContextUsage(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable UUID id
    ) {
        return Result.ok(conversationService.getContextUsage(requireUser(user), id));
    }

    private static final long MAX_ATTACHMENT_BYTES = 20L * 1024 * 1024;
    private static final Set<String> ALLOWED_UPLOAD_MIME_PREFIXES = Set.of(
            "text/", "application/json", "application/pdf", "application/xml",
            "application/vnd.ms-excel", "application/vnd.openxmlformats-officedocument",
            "application/zip", "application/x-zip-compressed", "application/gzip",
            "application/octet-stream", "image/", "application/geo+json"
    );
    private static final Set<String> FORBIDDEN_EXTENSIONS = Set.of(
            ".exe", ".bat", ".cmd", ".sh", ".ps1", ".dll", ".so", ".msi", ".jar", ".jsp", ".php"
    );

    @PostMapping(value = "/files", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Result<Map<String, Object>>> registerFile(
            @AuthenticationPrincipal AuthPrincipal user,
            @RequestBody Map<String, Object> body
    ) {
        Long ownerId = requireUser(user);
        UUID convId = body.get("conversationId") == null || String.valueOf(body.get("conversationId")).isBlank()
                ? null : UUID.fromString(String.valueOf(body.get("conversationId")));
        String resourceRef = strOrNull(body.get("resourceRef"));
        if (resourceRef == null || resourceRef.isBlank()) {
            throw new BusinessException(400, "缺少必填参数: resourceRef");
        }
        String normalizedRef = resourceRef.trim();
        long fileResId = parseFileResourceId(normalizedRef);
        Map<String, Object> existing = fileResourceService.getById(fileResId);
        Object createdBy = existing.get("created_by");
        if (createdBy instanceof Number n && !user.isAdmin() && n.longValue() != ownerId) {
            throw new BusinessException(403, "无权引用他人的文件资源: " + normalizedRef);
        }
        String mime = existing.get("mime_type") != null
                ? String.valueOf(existing.get("mime_type"))
                : (strOrNull(body.get("mime")) == null ? "application/octet-stream" : strOrNull(body.get("mime")));
        long sizeBytes = existing.get("size_bytes") instanceof Number n ? n.longValue() : 0L;
        validateMimeAndName(mime, String.valueOf(existing.getOrDefault("name", "")));
        if (sizeBytes > MAX_ATTACHMENT_BYTES) {
            throw new BusinessException(400, "单附件不能超过 20MB");
        }
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Result.ok(conversationService.registerAttachment(ownerId, convId, "file:" + fileResId, mime, sizeBytes)));
    }

    @PostMapping(value = "/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Result<Map<String, Object>>> uploadFile(
            @AuthenticationPrincipal AuthPrincipal user,
            @RequestPart("file") MultipartFile file,
            @RequestParam(required = false) UUID conversationId
    ) {
        Long ownerId = requireUser(user);
        if (file == null || file.isEmpty()) {
            throw new BusinessException(400, "上传文件不能为空");
        }
        if (file.getSize() > MAX_ATTACHMENT_BYTES) {
            throw new BusinessException(400, "单附件不能超过 20MB");
        }
        String mime = file.getContentType() == null || file.getContentType().isBlank()
                ? "application/octet-stream" : file.getContentType().trim();
        validateMimeAndName(mime, file.getOriginalFilename());
        Map<String, Object> uploaded = fileResourceService.upload(file, "/ai-attachments", ownerId);
        Object fileId = uploaded.get("id");
        String resourceRef = "file:" + fileId;
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Result.ok(conversationService.registerAttachment(ownerId, conversationId, resourceRef, mime, file.getSize())));
    }

    @ExceptionHandler(FollowUpService.Problem.class)
    public ResponseEntity<Result<?>> followUpError(FollowUpService.Problem problem) {
        return ResponseEntity.status(problem.getCode()).body(new Result<>(problem.getCode(),problem.getMessage(),
                Map.of("reasonCode",problem.reason),System.currentTimeMillis()));
    }

    @GetMapping("/conversations/{id}/inbox")
    public ResponseEntity<?> inbox(@AuthenticationPrincipal AuthPrincipal user,@PathVariable UUID id,
            @RequestParam(defaultValue="0") int cursor,@RequestParam(defaultValue="20") int limit,
            @RequestHeader(value="If-None-Match",required=false) String etag) {
        var result=followUps.inbox(requireUser(user),id);
        var items=(List<?>)result.get("items");
        int from=Math.min(items.size(),Math.max(0,cursor));
        int end=Math.min(items.size(),from+Math.min(20,Math.max(1,limit)));
        result.put("items",items.subList(from,end));
        if(end<items.size())result.put("nextCursor",end);
        String tag="\""+ConversationService.sha256(user.toString()+id+result+cursor+":"+limit)+"\"";
        if(tag.equals(etag))return ResponseEntity.status(304).eTag(tag).build();
        return ResponseEntity.ok().eTag(tag).header("Cache-Control","private, no-cache").body(Result.ok(result));
    }

    @GetMapping("/conversations/{id}/submissions")
    public Result<?> submission(@AuthenticationPrincipal AuthPrincipal user,@PathVariable UUID id,@RequestParam String clientMessageId) {
        return Result.ok(followUps.lookup(requireUser(user),id,clientMessageId));
    }

    @GetMapping("/conversations/{id}/inbox/commands/{requestId}")
    public Result<?> commandResult(@AuthenticationPrincipal AuthPrincipal user,@PathVariable UUID id,@PathVariable UUID requestId) {
        return Result.ok(followUps.commandResult(requireUser(user),id,requestId));
    }

    @PatchMapping("/conversations/{id}/inbox/{entryId}")
    public Result<?> editEntry(@AuthenticationPrincipal AuthPrincipal user,@PathVariable UUID id,@PathVariable UUID entryId,
                               @RequestBody Map<String,Object> body) {
        return Result.ok(followUps.command(requireUser(user),id,"edit",entryId,body));
    }

    @PostMapping("/conversations/{id}/inbox/{entryId}/withdraw")
    public Result<?> withdrawEntry(@AuthenticationPrincipal AuthPrincipal user,@PathVariable UUID id,@PathVariable UUID entryId,
                                   @RequestBody Map<String,Object> body) {
        return Result.ok(followUps.command(requireUser(user),id,"withdraw",entryId,body));
    }

    @PostMapping("/conversations/{id}/inbox/{action:clear|drain}")
    public ResponseEntity<?> controlQueue(@AuthenticationPrincipal AuthPrincipal user,@PathVariable UUID id,@PathVariable String action,
                                          @RequestBody Map<String,Object> body) {
        return ResponseEntity.status(action.equals("clear")?200:202)
                .body(Result.ok(followUps.command(requireUser(user),id,action,null,body)));
    }

    @PostMapping("/conversations/{id}/runs")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Result<Map<String, Object>>> startRun(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable UUID id,
            @RequestBody Map<String, Object> body
    ) {
        Long ownerId = requireUser(user);
        String clientMsgId = strOrNull(body.get("clientMessageId"));
        String text = strOrNull(body.get("text"));
        Map<String, Object> page = body.get("page") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        List<String> fileRefs = body.get("fileRefs") instanceof List<?> l
                ? l.stream().map(String::valueOf).toList() : List.of();
        List<Map<String, Object>> resourceRefs = body.get("resourceRefs") instanceof List<?> rl
                ? rl.stream()
                    .filter(item -> item instanceof Map<?, ?>)
                    .map(item -> (Map<String, Object>) item)
                    .toList()
                : List.of();
        String modelId = strOrNull(body.get("modelId"));
        String approvalMode = strOrNull(body.get("approvalMode"));
        if (approvalMode != null && !Set.of("auto", "ask").contains(approvalMode)) {
            throw new BusinessException(400, "不支持的审批模式: " + approvalMode);
        }
        Map<String, Object> effectivePage = new LinkedHashMap<>(page);
        if (approvalMode != null) {
            effectivePage.put("approvalMode", approvalMode);
        }
        Map<String, Object> humanInputResponse = HumanInputSupport.normalizeResponse(body.get("humanInputResponse"));
        List<String> scopes = resolveAuthorizedTools(user);
        if (Boolean.TRUE.equals(body.get("regenerate"))) {
            if (humanInputResponse != null) {
                throw new BusinessException(400, "重新生成不能携带澄清答复");
            }
            scopes = scopes.stream().filter(name -> toolRegistry.findDefinition(name)
                    .map(t -> "read".equals(t.kind())).orElse(false)).toList();
        }
        if (followUps!=null && (followUps.managed(id,ownerId,clientMsgId) || body.containsKey("replyToRunId") || body.containsKey("whenBusy") || body.containsKey("whenIdle")
                || body.containsKey("expectedRunId") || body.containsKey("appendToQueue")
                || body.containsKey("expectedInboxRevision") || body.containsKey("onAbort")
                || body.containsKey("expectedPlanId") || body.containsKey("expectedPlanRevision"))) {
            return ResponseEntity.accepted().body(Result.ok(followUps.submit(ownerId,id,body,scopes)));
        }
        if (scopes.isEmpty()) {
            throw new BusinessException(403, "当前账号未授予任何可用的治理工具权限");
        }
        ConversationService.RunHandle handle = conversationService.startRun(
                ownerId, id, clientMsgId, text, effectivePage, fileRefs, resourceRefs, modelId, scopes, humanInputResponse
        );
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(Result.ok(Map.of(
                "runId", handle.runId().toString(),
                "eventsUrl", handle.eventsUrl(),
                "reused", handle.reused()
        )));
    }

    @GetMapping("/conversations/{id}/approvals")
    public Result<Map<String, Object>> listApprovals(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable UUID id
    ) {
        Long ownerId = requireUser(user);
        if (approvalService == null) {
            return Result.ok(Map.of("pending", List.of(), "grants", List.of()));
        }
        return Result.ok(approvalService.listApprovals(ownerId, id));
    }

    @PostMapping("/runs/{runId}/approvals/{requestId}")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Result<Map<String, Object>>> resolveApproval(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable UUID runId,
            @PathVariable String requestId,
            @RequestBody Map<String, Object> body
    ) {
        requireUser(user);
        if (approvalService == null) {
            throw new BusinessException(503, "审批服务未启用");
        }
        List<Map<String, Object>> responses = body != null && body.get("responses") instanceof List<?> l
                ? l.stream().filter(item -> item instanceof Map<?, ?>)
                    .map(item -> (Map<String, Object>) item).toList()
                : List.of();
        List<String> currentScopes = resolveAuthorizedTools(user);
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(Result.ok(approvalService.resolveApproval(user, runId, requestId, responses, currentScopes)));
    }

    @DeleteMapping("/conversations/{id}/approvals/grants")
    public Result<Map<String, Object>> revokeApprovalGrants(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable UUID id
    ) {
        Long ownerId = requireUser(user);
        if (approvalService == null) {
            return Result.ok(Map.of("revoked", false));
        }
        return Result.ok(approvalService.revokeGrants(ownerId, id));
    }

    @GetMapping(value = "/runs/{runId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamRunEvents(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable UUID runId,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
            @RequestParam(required = false) Long after
    ) {
        long afterSeq = 0L;
        if (after != null) afterSeq = after;
        else if (lastEventId != null && !lastEventId.isBlank()) {
            try { afterSeq = Long.parseLong(lastEventId.trim()); } catch (NumberFormatException ignored) {}
        }
        return conversationService.subscribeRunEvents(requireUser(user), runId, afterSeq);
    }

    @Autowired
    private com.datacollect.ai.execution.ExecutionControlService controls;

    @GetMapping("/panel-capabilities")
    public Result<?> panelCapabilities(@AuthenticationPrincipal AuthPrincipal user) {
        var result = new LinkedHashMap<>(controls.capabilities(requireUser(user)));
        if(followUps!=null)result.putAll(followUps.capabilities(requireUser(user)));
        return Result.ok(result);
    }

    @GetMapping("/control-requests/{requestId}")
    public Result<?> controlRequest(@AuthenticationPrincipal AuthPrincipal user, @PathVariable UUID requestId) {
        return Result.ok(controls.lookup(requireUser(user),requestId));
    }

    @PostMapping("/runs/{runId}/stop")
    public ResponseEntity<?> stop(@AuthenticationPrincipal AuthPrincipal user, @PathVariable UUID runId,
                                  @RequestBody Map<String,Object> body) {
        return controlResult(controls.stop(requireUser(user),runId,body));
    }

    @PostMapping("/plans/{planId}/cancel")
    public ResponseEntity<?> cancel(@AuthenticationPrincipal AuthPrincipal user, @PathVariable UUID planId,
                                    @RequestBody Map<String,Object> body) {
        return controlResult(controls.cancelPlan(requireUser(user),planId,body));
    }

    @PostMapping("/instances/{instanceRef}/stop")
    public ResponseEntity<?> stopInstance(@AuthenticationPrincipal AuthPrincipal user, @PathVariable String instanceRef,
                                          @RequestBody Map<String,Object> body) {
        return controlResult(controls.stopInstance(requireUser(user),instanceRef,body));
    }

    private ResponseEntity<?> controlResult(Map<String,Object> result) {
        boolean pending = "pending".equals(result.get("upstreamState"))
                || "requested".equals(result.get("stopState")) || "unknown".equals(result.get("stopState"));
        return ResponseEntity.status(pending ? HttpStatus.ACCEPTED : HttpStatus.OK).body(Result.ok(result));
    }

    @PostMapping("/runs/{runId}/cancel")
    public ResponseEntity<Result<Map<String, Object>>> cancelRun(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable UUID runId,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        String reason = body == null ? null : strOrNull(body.get("reason"));
        String state = conversationService.cancelRun(requireUser(user), runId, reason);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(Result.ok(Map.of("runId", runId.toString(), "state", state)));
    }

    // ==================== P05 页面双向交互通道 ====================
    @PostMapping("/pages")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Result<Map<String, Object>>> registerPage(
            @AuthenticationPrincipal AuthPrincipal user,
            @RequestBody Map<String, Object> body
    ) {
        Long ownerId = requireUser(user);
        String tabId = strOrNull(body.get("tabId"));
        String routeKey = strOrNull(body.get("routeKey"));
        String targetRef = strOrNull(body.get("targetRef"));
        long revision = body.get("revision") instanceof Number n ? n.longValue() : 1L;
        Collection<String> caps = body.get("capabilities") instanceof List<?> l
                ? l.stream().map(String::valueOf).toList() : List.of();
        PageBridge.PageBinding binding = pageBridge.registerPage(ownerId, tabId, routeKey, targetRef, revision, caps);
        return ResponseEntity.status(HttpStatus.CREATED).body(Result.ok(Map.of(
                "pageRef", binding.pageRef(),
                "routeKey", binding.routeKey(),
                "revision", binding.revision()
        )));
    }

    @GetMapping(value = "/pages/{pageRef}/commands", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter pageCommands(@AuthenticationPrincipal AuthPrincipal user, @PathVariable String pageRef) {
        return pageBridge.openCommandStream(requireUser(user), pageRef);
    }

    @PostMapping("/pages/{pageRef}/acks")
    public Result<Void> pageAck(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String pageRef,
            @RequestBody Map<String, Object> ack
    ) {
        pageBridge.recordAck(requireUser(user), pageRef, ack);
        return Result.ok();
    }

    @PatchMapping("/pages/{pageRef}")
    public Result<Map<String, Object>> updatePageState(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String pageRef,
            @RequestBody Map<String, Object> body
    ) {
        Long rev = body.get("revision") instanceof Number n ? n.longValue() : null;
        String targetRef = strOrNull(body.get("targetRef"));
        PageBridge.PageBinding updated = pageBridge.updatePageState(requireUser(user), pageRef, rev, targetRef);
        return Result.ok(Map.of(
                "pageRef", updated.pageRef(),
                "targetRef", updated.targetRef(),
                "revision", updated.revision()
        ));
    }

    @DeleteMapping("/pages/{pageRef}")
    public Result<Void> unregisterPage(@AuthenticationPrincipal AuthPrincipal user, @PathVariable String pageRef) {
        pageBridge.unregisterPage(requireUser(user), pageRef);
        return Result.ok();
    }

    // ==================== P06 计划查询与跨会话继续 ====================
    @GetMapping("/plans/{id}")
    public Result<Map<String, Object>> getPlan(@AuthenticationPrincipal AuthPrincipal user, @PathVariable UUID id) {
        return Result.ok(planService.getPlan(requireUser(user), id));
    }

    @PostMapping("/plans/{id}/continue")
    @org.springframework.transaction.annotation.Transactional
    @SuppressWarnings("unchecked")
    public Result<Map<String, Object>> continuePlan(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable UUID id,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        Long ownerId = requireUser(user);
        if (body == null || body.get("conversationId") == null || !(body.get("revision") instanceof Number revNum)) {
            throw new BusinessException(400, "缺少必填参数: conversationId 或 revision");
        }
        UUID targetConvId;
        try {
            targetConvId = UUID.fromString(String.valueOf(body.get("conversationId")).trim());
        } catch (IllegalArgumentException e) {
            throw new BusinessException(400, "无效的 conversationId");
        }
        String text = strOrNull(body.get("text"));
        Map<String, Object> planRes = planService.continueInConversation(ownerId, id, targetConvId, revNum.longValue(), text);
        String prompt = String.valueOf(planRes.getOrDefault("continuationPrompt", "继续执行任务计划 " + id));
        List<String> scopes = resolveAuthorizedTools(user);
        String clientMsgId = "plan-cont-" + id + "-r" + planRes.get("revision");
        Map<String,Object> page = body.get("page") instanceof Map<?,?> supplied
                ? (Map<String,Object>)supplied : Map.of();
        ConversationService.RunHandle run = conversationService.startBoundRun(id,
                ownerId, targetConvId, clientMsgId, prompt, page, List.of(), null, scopes
        );
        Map<String, Object> out = new LinkedHashMap<>(planRes);
        out.put("runId", run.runId().toString());
        out.put("eventsUrl", run.eventsUrl());
        return Result.ok(out);
    }

    // ==================== P04 原生记忆代理 ====================
    @GetMapping("/memory")
    public Result<DeerFlowSessionClient.MemorySnapshot> getMemory(@AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(deerFlow.getMemory(requireUser(user)));
    }

    @PatchMapping("/memory/facts/{id}")
    public Result<DeerFlowSessionClient.MemorySnapshot> patchMemoryFact(
            @AuthenticationPrincipal AuthPrincipal user,
            @PathVariable String id,
            @RequestBody Map<String, Object> body
    ) {
        Long ownerId = requireUser(user);
        String text = strOrNull(body.get("text"));
        if (text == null || text.isBlank()) throw new BusinessException(400, "记忆内容不能为空");
        return Result.ok(deerFlow.updateMemoryFact(ownerId, id, text));
    }

    @DeleteMapping("/memory")
    public Result<DeerFlowSessionClient.MemorySnapshot> clearMemory(@AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(deerFlow.clearMemory(requireUser(user)));
    }

    private static Long requireUser(AuthPrincipal user) {
        if (user == null || user.userId() == null) {
            throw new BusinessException(401, "未登录或令牌已过期");
        }
        return user.userId();
    }

    private static String strOrNull(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private List<String> resolveAuthorizedTools(AuthPrincipal user) {
        return toolRegistry.allDefinitions().stream()
                .filter(def -> toolRegistry.hasHandler(def.name()))
                .filter(def -> isToolAllowedForUser(user, def))
                .map(ToolRegistry.ToolDefinition::name)
                .toList();
    }

    public static boolean isToolAllowedForUser(AuthPrincipal user, ToolRegistry.ToolDefinition def) {
        if (user == null) return false;
        if (user.isAdmin()) return true;
        if ("gis".equals(def.kind())) return user.hasPermission("governance.gis.execute");
        if (user.hasPermission(def.permission())) return true;
        String name = def.name();
        String kind = def.kind() == null ? "read" : def.kind().toLowerCase(Locale.ROOT);
        if ("read".equals(kind) || "draft".equals(kind) || "page".equals(kind) || name.startsWith("plan_")) {
            return true;
        }
        if ("file".equals(kind)) {
            return true;
        }
        if (user.hasRole("AUDITOR")) {
            if ("form_audit".equals(name) || "portal_review_subscription".equals(name)) return true;
        }
        if (user.hasRole("OPERATOR")) {
            if (!"portal_review_subscription".equals(name) && !"form_audit".equals(name)) {
                return true;
            }
        }
        // 普通用户允许个人自助操作（表单填报/指定审核、门户收藏订阅导出、个人应用管理、站内消息已读）
        return Set.of(
                "file_upload",
                "form_submit", "form_submit_batch", "form_import_file", "form_audit",
                "portal_toggle_favorite", "portal_apply_subscription", "portal_submit_async_export",
                "service_create_app", "service_update_app", "service_delete_app",
                "message_mark_read", "message_mark_all_read"
        ).contains(name);
    }

    private static long parseFileResourceId(String resourceRef) {
        String raw = resourceRef.startsWith("file:") ? resourceRef.substring(5).trim() : resourceRef;
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw new BusinessException(400, "无效的 resourceRef 格式（应为 file:<id>）: " + resourceRef);
        }
    }

    private static void validateMimeAndName(String mime, String fileName) {
        String lowerName = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT).trim();
        for (String ext : FORBIDDEN_EXTENSIONS) {
            if (lowerName.endsWith(ext)) {
                throw new BusinessException(400, "不支持上传可执行或脚本类型文件: " + ext);
            }
        }
        String lowerMime = mime == null ? "" : mime.toLowerCase(Locale.ROOT).trim();
        int semi = lowerMime.indexOf(';');
        if (semi > 0) lowerMime = lowerMime.substring(0, semi).trim();
        String finalMime = lowerMime;
        boolean mimeOk = ALLOWED_UPLOAD_MIME_PREFIXES.stream().anyMatch(p ->
                p.endsWith("/") ? finalMime.startsWith(p) : finalMime.equals(p));
        if (!mimeOk) {
            throw new BusinessException(400, "不支持的文件内容类型: " + mime);
        }
    }
}
