package com.datacollect.governance.mcp;

import com.datacollect.ai.AiAuditLogger;
import com.datacollect.ai.execution.OperationLedger;
import com.datacollect.common.BusinessException;
import com.datacollect.ai.interaction.DraftService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * 嵌入式治理 MCP Server 端点（/mcp/governance，P03）。
 * 复用 Spring MVC Web 容器，遵循 MCP Streamable HTTP JSON-RPC 2.0 协议。
 * 所有请求经 ToolGuard 校验短期服务凭据，不依赖匿名共享工作区身份。
 */
@RestController
@RequestMapping("/mcp/governance")
public class GovernanceMcpController {

    private static final Logger log = LoggerFactory.getLogger(GovernanceMcpController.class);
    public static final String PROTOCOL_VERSION = "2025-03-26";
    private static final Set<String> SUPPORTED_PROTOCOL_VERSIONS = Set.of("2025-03-26", "2024-11-05");
    private static final Set<String> MUTATING_FILE_TOOLS = Set.of(
            "file_upload", "form_import_file", "service_upload_doc"
    );
    private static final Set<String> PAGE_ERROR_STATUSES = Set.of(
            "offline", "denied", "stale", "unsupported", "timeout"
    );
    private final DraftService drafts;
    private final ToolRegistry registry;
    private final ToolGuard guard;
    private final ResultProjector projector;
    private final AiAuditLogger auditLogger;
    private final OperationLedger operationLedger;
    private final ObjectMapper objectMapper;

    public GovernanceMcpController(
            ToolRegistry registry,
            ToolGuard guard,
            ResultProjector projector,
            AiAuditLogger auditLogger,
            OperationLedger operationLedger,
            ObjectMapper objectMapper,
            DraftService drafts
    ) {
        this.drafts = drafts;
        this.registry = registry;
        this.guard = guard;
        this.projector = projector;
        this.auditLogger = auditLogger;
        this.operationLedger = operationLedger;
        this.objectMapper = objectMapper;
    }

    @DeleteMapping
    public ResponseEntity<Void> closeSession(
            @RequestHeader(value = "X-AI-Service-Token", required = false) String serviceToken,
            @RequestHeader(value = "X-AI-Request-Id", required = false) String requestId,
            @RequestHeader(value = "X-AI-Discovery-Token", required = false) String discoveryToken,
            @RequestHeader(value = "Mcp-Session-Id", required = false) String sessionId
    ) {
        if (guard.verifyDiscovery(discoveryToken) || guard.verifySession(serviceToken, requestId).allowed()) {
            auditLogger.record(requestId == null ? "-" : requestId, sessionId == null ? "-" : sessionId,
                    "mcp.close", "-", "governance", "ALLOW", 0, "CLOSED");
            return ResponseEntity.noContent().build();
        }
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> handleRpc(
            @RequestHeader(value = "X-AI-Service-Token", required = false) String serviceToken,
            @RequestHeader(value = "X-AI-Request-Id", required = false) String requestId,
            @RequestHeader(value = "X-AI-Discovery-Token", required = false) String discoveryToken,
            @RequestBody Map<String, Object> body
    ) {
        Object id = body.get("id");
        String method = body.get("method") == null ? "" : String.valueOf(body.get("method"));
        String negotiatedVersion = negotiateProtocolVersion(body);

        // 只读协议握手与 Schema 发现允许使用静态发现凭据；tools/call 必须携带逐请求 omni_tool_token。
        boolean isDiscoveryMethod = "initialize".equals(method)
                || "notifications/initialized".equals(method)
                || method.startsWith("notifications/")
                || "ping".equals(method)
                || "tools/list".equals(method);
        if (isDiscoveryMethod && (serviceToken == null || serviceToken.isBlank())
                && guard.verifyDiscovery(discoveryToken)) {
            if (method.startsWith("notifications/")) {
                return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of());
            }
            return switch (method) {
                case "initialize" -> ResponseEntity.ok()
                        .header("Mcp-Session-Id", UUID.randomUUID().toString())
                        .body(rpcResult(id, Map.of(
                                "protocolVersion", negotiatedVersion,
                                "capabilities", Map.of("tools", Map.of("listChanged", false)),
                                "serverInfo", Map.of("name", "omnifusion-governance-mcp", "version", "1.0.0")
                        )));
                case "ping" -> ResponseEntity.ok(rpcResult(id, Map.of()));
                case "tools/list" -> {
                    List<Map<String, Object>> tools = registry.listAuthorizedTools(guard.discoveryScope(registry)).stream()
                            .map(ToolRegistry.ToolDefinition::toMcpDescriptor)
                            .toList();
                    yield ResponseEntity.ok(rpcResult(id, Map.of("tools", tools)));
                }
                default -> ResponseEntity.ok(rpcError(id, -32601, "Unsupported MCP method: " + method, null));
            };
        }

        ToolGuard.GuardDecision auth = guard.verifySession(serviceToken, requestId);
        if (!auth.allowed()) {
            return ResponseEntity.status(auth.httpStatus())
                    .body(rpcError(id, -32001, auth.safeMessage(), Map.of("code", auth.errorCode())));
        }
        ToolRegistry.ToolCallContext ctx = auth.context();

        if (method.startsWith("notifications/")) {
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of());
        }

        return switch (method) {
            case "initialize" -> ResponseEntity.ok()
                    .header("Mcp-Session-Id", ctx.requestId())
                    .body(rpcResult(id, Map.of(
                            "protocolVersion", negotiatedVersion,
                            "capabilities", Map.of("tools", Map.of("listChanged", false)),
                            "serverInfo", Map.of("name", "omnifusion-governance-mcp", "version", "1.0.0")
                    )));
            case "ping" -> ResponseEntity.ok(rpcResult(id, Map.of()));
            case "tools/list" -> {
                List<Map<String, Object>> tools = registry.listAuthorizedTools(ctx.allowedTools()).stream()
                        .filter(tool -> !"gis".equals(tool.kind()) || guard.visible(ctx, tool))
                        .map(ToolRegistry.ToolDefinition::toMcpDescriptor)
                        .toList();
                yield ResponseEntity.ok(rpcResult(id, Map.of("tools", tools)));
            }
            case "tools/call" -> handleToolCall(id, ctx, body);
            default -> ResponseEntity.ok(rpcError(id, -32601, "Unsupported MCP method: " + method, null));
        };
    }

    @SuppressWarnings("unchecked")
    private ResponseEntity<Map<String, Object>> handleToolCall(Object id, ToolRegistry.ToolCallContext ctx, Map<String, Object> body) {
        long startNs = System.nanoTime();
        Map<String, Object> params = body.get("params") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Map.of();
        String toolName = params.get("name") == null ? "" : String.valueOf(params.get("name")).trim();
        Map<String, Object> args = params.get("arguments") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Map.of();

        Optional<ToolRegistry.ToolDefinition> defOpt = registry.findDefinition(toolName);
        if (defOpt.isEmpty()) {
            auditLogger.record(ctx.requestId(), ctx.sessionDigest(), "mcp.call", toolName, ctx.scopeRef(), "DENY", elapsedMs(startNs), "TOOL_UNKNOWN");
            return ResponseEntity.ok(toolErrorContent(id, projector.error(ctx.requestId(), "invalid", "TOOL_UNKNOWN", "未知工具: " + toolName, false)));
        }
        ToolRegistry.ToolDefinition def = defOpt.get();

        ToolGuard.GuardDecision callAuth = guard.authorizeCall(ctx, def);
        if (!callAuth.allowed()) {
            return ResponseEntity.ok(toolErrorContent(id, projector.error(ctx.requestId(), "denied", callAuth.errorCode(), callAuth.safeMessage(), false)));
        }

        List<String> schemaErrors = registry.validateArguments(def, args);
        if (!schemaErrors.isEmpty()) {
            auditLogger.record(ctx.requestId(), ctx.sessionDigest(), "mcp.call", toolName, ctx.scopeRef(), "DENY", elapsedMs(startNs), "SCHEMA_INVALID");
            return ResponseEntity.ok(toolErrorContent(id, projector.error(ctx.requestId(), "invalid", "SCHEMA_INVALID", String.join("; ", schemaErrors), false)));
        }

        Optional<ToolRegistry.ToolHandler> handlerOpt = registry.findHandler(toolName);
        if (handlerOpt.isEmpty()) {
            return ResponseEntity.ok(toolErrorContent(id, projector.error(ctx.requestId(), "failed", "TOOL_NOT_BOUND", "工具尚未绑定业务处理器: " + toolName, false)));
        }

        UUID runUuid = parseUuidOrNull(ctx.requestId());
        UUID requestedStep = resolveMetaUuid(params, "stepId");
        if (params.get("_meta") instanceof Map<?,?> meta && meta.containsKey("stepId") && requestedStep==null)
            return ResponseEntity.ok(toolErrorContent(id,projector.error(ctx.requestId(),"invalid","STEP_INVALID","步骤标识无效",false)));
        UUID stepUuid = null;
        boolean trackOperation = shouldTrackOperation(def, ctx);
        OperationLedger.ClaimResult claim = null;
        String operationId = null;
        if (trackOperation) {
            try {
                stepUuid = operationLedger.resolveStep(runUuid,ctx.ownerId(),toolName,requestedStep);
                UUID basisMsgId = operationLedger.findBasisMessageId(runUuid);
                String targetRef = args.get("id") != null ? "id:" + args.get("id")
                        : String.valueOf(args.getOrDefault("targetRef",toolName));
                String actionKey = stepUuid != null ? "step:"+stepUuid
                        : resolveActionKey(basisMsgId,toolName,args);
                claim = operationLedger.claim(ctx.ownerId(), runUuid, stepUuid, actionKey, toolName, targetRef, args, basisMsgId);
                operationId = claim.operationId().toString();
                if (!claim.acquired()) {
                    if ("succeeded".equals(claim.state()) || "accepted".equals(claim.state())) {
                        Map<String, Object> cached = objectMapper.readValue(
                                claim.receiptJson() == null || claim.receiptJson().isBlank() ? "{}" : claim.receiptJson(),
                                Map.class
                        );
                        if (!cached.isEmpty()) {
                            auditLogger.record(ctx.requestId(), ctx.sessionDigest(), "mcp.call", toolName, ctx.scopeRef(), "ALLOW", elapsedMs(startNs), "REPLAY");
                            String text = objectMapper.writeValueAsString(cached);
                            return ResponseEntity.ok(rpcResult(id, Map.of(
                                    "isError", false,
                                    "content", List.of(Map.of("type", "text", "text", text)),
                                    "structuredContent", cached
                            )));
                        }
                    }
                    // 未获得占位且处于 pending / unknown / failed：严禁穿透重复执行业务写处理器！
                    String errStatus = "unknown".equals(claim.state()) ? "unknown"
                            : ("pending".equals(claim.state()) ? "stale" : "failed");
                    String errCode = "unknown".equals(claim.state()) ? "OPERATION_UNKNOWN"
                            : ("pending".equals(claim.state()) ? "OPERATION_IN_PROGRESS" : "OPERATION_ALREADY_FAILED");
                    String errMsg = "unknown".equals(claim.state())
                            ? "原操作结果待核对，请先查询真实实例或业务状态，禁止直接重试"
                            : ("pending".equals(claim.state())
                                    ? "相同操作正在执行中，请等待结果后查询，禁止重复触发"
                                    : "原操作已结束，重做需要新计划和业务确认");
                    Map<String, Object> dupErr = new LinkedHashMap<>(projector.error(ctx.requestId(), errStatus, errCode, errMsg, "pending".equals(claim.state())));
                    dupErr.put("operationId", operationId);
                    auditLogger.record(ctx.requestId(), ctx.sessionDigest(), "mcp.call", toolName, ctx.scopeRef(), "DENY", elapsedMs(startNs), errCode);
                    return ResponseEntity.ok(toolErrorContent(id, dupErr));
                }
            } catch (BusinessException be) {
                auditLogger.record(ctx.requestId(), ctx.sessionDigest(), "mcp.call", toolName, ctx.scopeRef(), "DENY", elapsedMs(startNs), "OP_" + be.getCode());
                return ResponseEntity.ok(toolErrorContent(id, projector.error(ctx.requestId(), be.getCode() == 409 ? "stale" : "failed", "BIZ_" + be.getCode(), be.getMessage(), false)));
            } catch (Exception ledgerErr) {
                auditLogger.record(ctx.requestId(), ctx.sessionDigest(), "mcp.call", toolName, ctx.scopeRef(), "DENY", elapsedMs(startNs), "LEDGER_ERR");
                return ResponseEntity.ok(toolErrorContent(id, projector.error(ctx.requestId(), "failed", "OPERATION_LEDGER_ERROR", "操作账本暂不可用", true)));
            }
        }

        try {
            if (args.get("payloadRef") instanceof String ref) {
                drafts.resolvePayload(ctx.ownerId(), ref, toolName);
            }
            if (claim != null) {
                var authorized=guard.authorizeCall(ctx,def);
                if (!authorized.allowed()) throw new BusinessException(403,authorized.safeMessage());
                operationLedger.beginDispatch(ctx.ownerId(),runUuid,stepUuid,toolName,claim.operationId());
            }
            Map<String,Object> dispatchArgs = args;
            if ("realtime_start".equals(toolName) || "realtime_stop".equals(toolName)) {
                if (claim == null) throw new BusinessException(409,"缺少已登记的实时作业操作");
                dispatchArgs = new LinkedHashMap<>(args);
                dispatchArgs.put("__operationId",claim.operationId());
            }
            Object rawResult = handlerOpt.get().handle(ctx, dispatchArgs);
            // 页面桥接返回的 offline/timeout/stale/denied/unsupported 必须保留真实错误状态，不可误包为 ok
            if (rawResult instanceof Map<?, ?> rm && toolName.startsWith("ui_") && !"applied".equals(rm.get("status"))) {
                String st = PAGE_ERROR_STATUSES.contains(String.valueOf(rm.get("status"))) ? String.valueOf(rm.get("status")) : "failed";
                String msg = rm.get("message") == null ? ("页面交互未完成: " + st) : String.valueOf(rm.get("message"));
                Map<String, Object> errEnv = new LinkedHashMap<>(projector.error(
                        ctx.requestId(),
                        st,
                        "PAGE_" + st.toUpperCase(Locale.ROOT),
                        msg,
                        "timeout".equals(st) || "offline".equals(st)
                ));
                errEnv.put("data", projector.sanitize(rm));
                auditLogger.record(ctx.requestId(), ctx.sessionDigest(), "mcp.call", toolName, ctx.scopeRef(), "DENY", elapsedMs(startNs), "PAGE_" + st.toUpperCase(Locale.ROOT));
                return ResponseEntity.ok(toolErrorContent(id, errEnv));
            }
            Map<String, Object> envelope;
            if (rawResult instanceof Map<?, ?> rm && rm.containsKey("status") && rm.containsKey("requestId")) {
                envelope = new LinkedHashMap<>((Map<String, Object>) rm);
                if (operationId != null && !envelope.containsKey("operationId")) {
                    envelope.put("operationId", operationId);
                }
            } else if (rawResult instanceof Map<?, ?> rm && "accepted".equals(String.valueOf(rm.get("status")))) {
                Object innerData = rm.containsKey("data") ? rm.get("data") : rm;
                envelope = projector.accepted(ctx.requestId(), innerData, operationId);
            } else {
                envelope = projector.ok(ctx.requestId(), rawResult, operationId);
            }
            String outState = switch (String.valueOf(envelope.get("status"))) {
                case "ok", "succeeded" -> "succeeded";
                case "accepted" -> "accepted";
                case "unknown" -> "unknown";
                default -> "failed";
            };
            if (claim != null) {
                operationLedger.complete(claim.operationId(), outState, envelope, extractInstanceRef(envelope),
                        envelope.get("error") instanceof Map<?,?> error ? (Map<String,Object>)error : null, false);
            }
            auditLogger.record(ctx.requestId(), ctx.sessionDigest(), "mcp.call", toolName, ctx.scopeRef(), "ALLOW", elapsedMs(startNs), "OK");
            String text = objectMapper.writeValueAsString(envelope);
            return ResponseEntity.ok(rpcResult(id, Map.of(
                    "isError", false,
                    "content", List.of(Map.of("type", "text", "text", text)),
                    "structuredContent", envelope
            )));
        } catch (BusinessException be) {
            String status = switch (be.getCode()) {
                case 400, 422 -> "invalid";
                case 401, 403 -> "denied";
                case 409 -> "stale";
                case 504 -> "unknown";
                default -> "failed";
            };
            boolean retryable = be.getCode() == 429 || be.getCode() == 503 || be.getCode() >= 500;
            Map<String, Object> errEnv = new LinkedHashMap<>(projector.error(ctx.requestId(), status, "BIZ_" + be.getCode(), be.getMessage(), retryable));
            if (claim != null) {
                errEnv.put("operationId", operationId);
                operationLedger.complete(claim.operationId(), be.getCode() == 504 ? "unknown" : "failed", errEnv, null,
                        Map.of("code", "BIZ_" + be.getCode(), "safeMessage", be.getMessage()), false);
            }
            auditLogger.record(ctx.requestId(), ctx.sessionDigest(), "mcp.call", toolName, ctx.scopeRef(), "DENY", elapsedMs(startNs), "BIZ_" + be.getCode());
            return ResponseEntity.ok(toolErrorContent(id, errEnv));
        } catch (Exception e) {
            boolean isTimeout = isTimeoutException(e);
            log.warn("MCP tool {} execution failed (requestId={}): {}: {}",
                    toolName, ctx.requestId(), e.getClass().getSimpleName(), "gis".equals(def.kind()) ? "GIS error" : e.getMessage());
            String errStatus = isTimeout ? "unknown" : "failed";
            String errCode = isTimeout ? "EXECUTION_TIMEOUT" : "EXECUTION_ERROR";
            String safeMsg = isTimeout ? "执行结果未知（请求超时），请先查询实例或业务状态，禁止直接重试" : "业务服务执行异常";
            Map<String, Object> errEnv = new LinkedHashMap<>(projector.error(ctx.requestId(), errStatus, errCode, safeMsg, false));
            if (claim != null) {
                errEnv.put("operationId", operationId);
                operationLedger.complete(claim.operationId(), isTimeout ? "unknown" : "failed", errEnv, null,
                        Map.of("code", errCode, "safeMessage", safeMsg), false);
            }
            auditLogger.record(ctx.requestId(), ctx.sessionDigest(), "mcp.call", toolName, ctx.scopeRef(), "ALLOW", elapsedMs(startNs), errCode);
            return ResponseEntity.ok(toolErrorContent(id, errEnv));
        }
    }

    private static boolean shouldTrackOperation(ToolRegistry.ToolDefinition def, ToolRegistry.ToolCallContext ctx) {
        // 取消使用独立的请求账本，不占用步骤动作，也不能从普通动作缓存绕过重新鉴权。
        if (ctx.ownerId() == null || "plan_cancel".equals(def.name())) return false;
        String kind = def.kind() == null ? "read" : def.kind().toLowerCase(Locale.ROOT);
        if ("write".equals(kind) || "execute".equals(kind)) return true;
        return "file".equals(kind) && MUTATING_FILE_TOOLS.contains(def.name());
    }

    private String resolveActionKey(UUID messageId, String toolName, Map<String,Object> args) {
        return messageId + ":" + toolName + ":" + operationLedger.computeShortDigest(args);
    }

    private static String negotiateProtocolVersion(Map<String, Object> body) {
        Object params = body.get("params");
        if (params instanceof Map<?, ?> m && m.get("protocolVersion") instanceof String pv
                && SUPPORTED_PROTOCOL_VERSIONS.contains(pv.trim())) {
            return pv.trim();
        }
        return PROTOCOL_VERSION;
    }

    private static UUID parseUuidOrNull(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try { return UUID.fromString(raw.trim()); } catch (IllegalArgumentException e) { return null; }
    }

    private static UUID resolveMetaUuid(Map<String, Object> params, String key) {
        Object meta = params.get("_meta");
        if (meta instanceof Map<?, ?> m && m.get(key) != null) {
            return parseUuidOrNull(String.valueOf(m.get(key)));
        }
        return null;
    }

    private static boolean isTimeoutException(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof java.net.SocketTimeoutException
                    || cur instanceof java.net.http.HttpTimeoutException
                    || cur instanceof java.util.concurrent.TimeoutException) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static String extractInstanceRef(Map<String, Object> envelope) {
        Object data = envelope.get("data");
        if (data instanceof Map<?, ?> m && m.get("instanceRef") instanceof String s && !s.isBlank()) {
            return s.trim();
        }
        return null;
    }

    private Map<String, Object> toolErrorContent(Object id, Map<String, Object> envelope) {
        String text;
        try {
            text = objectMapper.writeValueAsString(envelope);
        } catch (Exception e) {
            text = "{\"status\":\"failed\"}";
        }
        return rpcResult(id, Map.of(
                "isError", true,
                "content", List.of(Map.of("type", "text", "text", text)),
                "structuredContent", envelope
        ));
    }

    private static Map<String, Object> rpcResult(Object id, Object result) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jsonrpc", "2.0");
        out.put("id", id);
        out.put("result", result);
        return out;
    }

    private static Map<String, Object> rpcError(Object id, int code, String message, Object data) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("code", code);
        err.put("message", message);
        if (data != null) err.put("data", data);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jsonrpc", "2.0");
        out.put("id", id);
        out.put("error", err);
        return out;
    }

    private static long elapsedMs(long startNs) {
        return (System.nanoTime() - startNs) / 1_000_000L;
    }
}
