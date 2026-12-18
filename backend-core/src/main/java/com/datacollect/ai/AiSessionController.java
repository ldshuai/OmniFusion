package com.datacollect.ai;

import com.datacollect.common.BusinessException;
import com.datacollect.common.Result;
import com.datacollect.etl.DagModels.DagDefinition;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * G3 统一契约 AI 会话、流式运行与取消接口（S1-B1）。
 * - POST /api/ai/sessions
 * - GET /api/ai/session
 * - DELETE /api/ai/session
 * - POST /api/ai/runs/stream (SSE: start -> progress -> delta* -> result -> done / error)
 * - POST /api/ai/runs/{requestId}/cancel
 */
@RestController
@RequestMapping("/api/ai")
public class AiSessionController {

    public record RunContext(String kind, String ref, String revision) {}

    public record StreamRunRequest(
            String requestId,
            String intent,
            String question,
            RunContext context,
            Map<String, Object> params,
            List<Object> attachments
    ) {}

    private final AiProperties properties;
    private final AiSessionService sessionService;
    private final AiInputScreener screener;
    private final AiGatewayClient gatewayClient;
    private final OpsDiagnosisService opsDiagnosisService;
    private final AiQualityService qualityService;
    private final AiCatalogService catalogService;
    private final AiEtlDraftService etlDraftService;
    private final AiAuditLogger auditLogger;
    private final ObjectMapper objectMapper;

    public AiSessionController(
            AiProperties properties,
            AiSessionService sessionService,
            AiInputScreener screener,
            AiGatewayClient gatewayClient,
            OpsDiagnosisService opsDiagnosisService,
            AiQualityService qualityService,
            AiCatalogService catalogService,
            AiEtlDraftService etlDraftService,
            AiAuditLogger auditLogger,
            ObjectMapper objectMapper
    ) {
        this.properties = properties;
        this.sessionService = sessionService;
        this.screener = screener;
        this.gatewayClient = gatewayClient;
        this.opsDiagnosisService = opsDiagnosisService;
        this.qualityService = qualityService;
        this.catalogService = catalogService;
        this.etlDraftService = etlDraftService;
        this.auditLogger = auditLogger;
        this.objectMapper = objectMapper;
    }

    @PostMapping("/sessions")
    public ResponseEntity<Result<Map<String, Object>>> createSession() {
        if (!properties.isEnabled()) {
            return ResponseEntity.status(403).body(Result.fail(403, "AI 助手功能已关闭"));
        }
        AiSessionService.SessionRecord rec = sessionService.createSession();
        return ResponseEntity.ok(Result.ok(sessionService.toSessionInfo(rec)));
    }

    @GetMapping("/session")
    public ResponseEntity<Result<Map<String, Object>>> getSession(
            @RequestHeader(value = "X-AI-Session", required = false) String sessionToken,
            HttpServletRequest request
    ) {
        if (hasForbiddenUrlSession(request)) {
            return ResponseEntity.status(400).body(Result.fail(400, "禁止通过 URL 参数传递会话凭据，请使用 X-AI-Session 请求头"));
        }
        if (!properties.isEnabled()) {
            return ResponseEntity.status(403).body(Result.fail(403, "AI 助手功能已关闭"));
        }
        AiSessionService.SessionRecord rec = sessionService.getValidSession(sessionToken);
        if (rec == null) {
            return ResponseEntity.status(401).body(Result.fail(401, "会话不存在或已过期"));
        }
        Map<String, Object> payload = sessionService.toRestorePayload(rec);
        // S3-B4: 恢复会话时实时过滤已撤权或已下架的数据产品结果，防止残留泄露
        if (catalogService != null && payload.get("messages") instanceof List<?> rawMsgs) {
            List<AiSessionService.SanitizedMessage> filtered = new ArrayList<>();
            for (Object item : rawMsgs) {
                if (item instanceof AiSessionService.SanitizedMessage msg) {
                    Long boundProductId = extractCatalogProductId(msg.structuredResult());
                    if (boundProductId != null && !catalogService.isProductCurrentlyAccessible(boundProductId)) {
                        continue;
                    }
                    filtered.add(msg);
                }
            }
            payload.put("messages", filtered);
        }
        return ResponseEntity.ok(Result.ok(payload));
    }

    @DeleteMapping("/session")
    public ResponseEntity<Result<Map<String, Object>>> clearSession(
            @RequestHeader(value = "X-AI-Session", required = false) String sessionToken,
            HttpServletRequest request
    ) {
        if (hasForbiddenUrlSession(request)) {
            return ResponseEntity.status(400).body(Result.fail(400, "禁止通过 URL 参数传递会话凭据"));
        }
        if (!properties.isEnabled()) {
            return ResponseEntity.status(403).body(Result.fail(403, "AI 助手功能已关闭"));
        }
        boolean cleared = sessionService.clearSession(sessionToken);
        if (!cleared) {
            return ResponseEntity.status(401).body(Result.fail(401, "会话不存在或已过期"));
        }
        return ResponseEntity.ok(Result.ok(Map.of("cleared", true)));
    }

    @PostMapping("/runs/{requestId}/cancel")
    public ResponseEntity<Result<Map<String, Object>>> cancelRun(
            @PathVariable String requestId,
            @RequestHeader(value = "X-AI-Session", required = false) String sessionToken,
            HttpServletRequest request
    ) {
        if (hasForbiddenUrlSession(request)) {
            return ResponseEntity.status(400).body(Result.fail(400, "禁止通过 URL 参数传递会话凭据"));
        }
        if (!properties.isEnabled()) {
            return ResponseEntity.status(403).body(Result.fail(403, "AI 助手功能已关闭"));
        }
        AiSessionService.CancelResult res = sessionService.cancelRun(sessionToken, requestId);
        if (!res.ok()) {
            return ResponseEntity.status(res.httpStatus()).body(Result.fail(res.httpStatus(), res.message()));
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("requestId", requestId);
        data.put("cancelled", true);
        data.put("idempotent", res.idempotent());
        return ResponseEntity.ok(Result.ok(data));
    }

    @PostMapping(value = "/runs/stream")
    public void streamRun(
            @RequestHeader(value = "X-AI-Session", required = false) String sessionToken,
            @RequestBody(required = false) StreamRunRequest body,
            HttpServletRequest request,
            HttpServletResponse response
    ) throws Exception {
        if (hasForbiddenUrlSession(request)) {
            writeJsonError(response, 400, "禁止通过 URL 参数传递会话凭据");
            return;
        }
        if (!properties.isEnabled()) {
            writeJsonError(response, 403, "AI 助手功能已关闭");
            return;
        }
        AiSessionService.SessionRecord session = sessionService.getValidSession(sessionToken);
        if (session == null) {
            writeJsonError(response, 401, "会话不存在或已过期");
            return;
        }
        if (body == null || body.question() == null || body.question().isBlank()) {
            writeJsonError(response, 400, "提问内容不能为空");
            return;
        }
        String requestId = (body.requestId() != null && !body.requestId().isBlank())
                ? body.requestId().trim()
                : "req-" + UUID.randomUUID();
        String intent = (body.intent() != null && !body.intent().isBlank())
                ? body.intent().trim()
                : "chat";
        String ctxKind = body.context() != null && body.context().kind() != null ? body.context().kind().trim() : "global";
        String ctxRef = body.context() != null && body.context().ref() != null ? body.context().ref().trim() : "";

        // 1. 本地输入筛查（问题 + 历史 + 附件）
        List<String> history = session.recentUserQuestions(6);
        AiInputScreener.ScreeningResult screen = screener.screenRequest(body.question(), history, body.attachments());
        if (!screen.allowed()) {
            auditLogger.record(requestId, session.sessionDigest(), "run.stream", intent, ctxKind + ":" + ctxRef, "DENY", 0, screen.reasonCode());
            writeJsonError(response, 400, screen.safeMessage());
            return;
        }

        // 2. 单标签页/单会话最多一个在途请求
        AiSessionService.RunHandle handle = sessionService.registerRun(session, requestId);
        if (handle == null) {
            auditLogger.record(requestId, session.sessionDigest(), "run.stream", intent, ctxKind + ":" + ctxRef, "DENY", 0, "SESSION_BUSY");
            writeJsonError(response, 429, "当前会话已有在途请求，请等待完成或先停止");
            return;
        }

        response.setStatus(200);
        response.setContentType("text/event-stream;charset=UTF-8");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");

        OutputStream outputStream = response.getOutputStream();
        long startNs = System.nanoTime();
        AtomicInteger seq = new AtomicInteger(0);
        handle.bindWorkerThread(Thread.currentThread());
        try {
            // Event 1: start
            if (handle.isCancelled()) {
                emitError(outputStream, requestId, seq, 499, "CANCELLED", "请求已取消");
                return;
            }
            Map<String, Object> startPayload = new LinkedHashMap<>();
            startPayload.put("requestId", requestId);
            startPayload.put("intent", intent);
            startPayload.put("context", Map.of(
                    "kind", ctxKind,
                    "ref", ctxRef,
                    "revision", body.context() != null && body.context().revision() != null ? body.context().revision() : ""
            ));
            emitSse(outputStream, requestId, seq, "start", startPayload);

            // Event 2: progress (screening & local facts)
            if (handle.isCancelled()) {
                emitError(outputStream, requestId, seq, 499, "CANCELLED", "请求已取消");
                return;
            }
            emitSse(outputStream, requestId, seq, "progress", Map.of(
                    "stage", "fetching_facts",
                    "message", "正在校验授权并采集脱敏业务证据..."
            ));

            // 3. 本地权威业务证据采集（S1 运维诊断与失败汇总）
            Map<String, Object> localFactsPayload = null;
            List<String> facts = new ArrayList<>();
            List<Map<String, Object>> sources = new ArrayList<>();
            List<String> warnings = new ArrayList<>();
            String modelPrompt = body.question().trim();

            if ("ops.instance".equals(intent)) {
                if (!properties.isOpsEnabled()) {
                    emitError(outputStream, requestId, seq, 403, "OPS_DISABLED", "运维诊断能力已关闭");
                    return;
                }
                Long instId = resolveInstanceId(body.params(), ctxRef);
                if (instId == null) {
                    emitError(outputStream, requestId, seq, 400, "INVALID_INSTANCE_ID", "请提供有效的任务实例 ID");
                    return;
                }
                localFactsPayload = opsDiagnosisService.diagnoseInstance(instId);
                copyTypedList(localFactsPayload.get("facts"), facts);
                copyTypedMapList(localFactsPayload.get("sources"), sources);
                copyTypedList(localFactsPayload.get("warnings"), warnings);
                modelPrompt = buildSafeInstancePrompt(body.question(), localFactsPayload);
            } else if ("ops.failureSummary".equals(intent)) {
                if (!properties.isOpsEnabled()) {
                    emitError(outputStream, requestId, seq, 403, "OPS_DISABLED", "运维诊断能力已关闭");
                    return;
                }
                Map<String, Object> p = body.params() == null ? Map.of() : body.params();
                String from = p.get("from") != null ? String.valueOf(p.get("from")) : null;
                String to = p.get("to") != null ? String.valueOf(p.get("to")) : null;
                String taskType = p.get("taskType") != null ? String.valueOf(p.get("taskType")) : null;
                Long taskId = parseLong(p.get("taskId"));
                int page = parseInt(p.get("page"), 1);
                int size = parseInt(p.get("size"), 20);
                localFactsPayload = opsDiagnosisService.failureSummary(from, to, taskType, taskId, page, size);
                facts.add(String.format("时间窗口 [%s, %s)（Asia/Shanghai，半开区间）内共统计到 %s 个失败实例、%s 个失败节点。",
                        localFactsPayload.get("from"), localFactsPayload.get("to"),
                        localFactsPayload.get("totalFailedInstances"), localFactsPayload.get("totalFailedNodes")));
                copyTypedMapList(localFactsPayload.get("sources"), sources);
                copyTypedList(localFactsPayload.get("warnings"), warnings);
                modelPrompt = buildSafeSummaryPrompt(body.question(), localFactsPayload);
            } else if ("quality.compare".equals(intent)) {
                if (!properties.isQualityEnabled()) {
                    emitError(outputStream, requestId, seq, 403, "QUALITY_DISABLED", "质量治理 AI 能力已关闭");
                    return;
                }
                Map<String, Object> p = body.params() == null ? Map.of() : body.params();
                Long reportId = resolveReportId(p, ctxRef);
                Long baselineReportId = parseLong(p.get("baselineReportId"));
                if (reportId == null) {
                    emitError(outputStream, requestId, seq, 400, "INVALID_REPORT_ID", "请提供有效的质量报告 ID");
                    return;
                }
                localFactsPayload = qualityService.compareReport(reportId, baselineReportId);
                copyTypedList(localFactsPayload.get("facts"), facts);
                copyTypedMapList(localFactsPayload.get("sources"), sources);
                copyTypedList(localFactsPayload.get("warnings"), warnings);
                modelPrompt = buildSafeQualityComparePrompt(body.question(), localFactsPayload);
            } else if ("quality.suggest".equals(intent)) {
                if (!properties.isQualityEnabled()) {
                    emitError(outputStream, requestId, seq, 403, "QUALITY_DISABLED", "质量治理 AI 能力已关闭");
                    return;
                }
                Map<String, Object> p = body.params() == null ? Map.of() : body.params();
                String profileRef = p.get("profileRef") != null ? String.valueOf(p.get("profileRef")) : ctxRef.replace("profile:", "").trim();
                String fieldRef = p.get("fieldRef") != null ? String.valueOf(p.get("fieldRef")) : "";
                localFactsPayload = qualityService.suggestRules(session.sessionToken(), profileRef, fieldRef);
                copyTypedList(localFactsPayload.get("facts"), facts);
                copyTypedMapList(localFactsPayload.get("sources"), sources);
                copyTypedList(localFactsPayload.get("warnings"), warnings);
                modelPrompt = buildSafeQualitySuggestPrompt(body.question(), localFactsPayload);
            } else if ("catalog.search".equals(intent)) {
                if (!properties.isCatalogEnabled()) {
                    emitError(outputStream, requestId, seq, 403, "CATALOG_DISABLED", "找数与问数 AI 能力已关闭");
                    return;
                }
                Map<String, Object> p = body.params() == null ? Map.of() : body.params();
                String keyword = p.get("keyword") != null ? String.valueOf(p.get("keyword")) : "";
                List<String> tags = p.get("tags") instanceof List<?> tl
                        ? tl.stream().map(String::valueOf).toList() : List.of();
                int page = parseInt(p.get("page"), 1);
                int size = parseInt(p.get("size"), 20);
                localFactsPayload = catalogService.searchProducts(keyword, tags, page, size);
                copyTypedList(localFactsPayload.get("facts"), facts);
                copyTypedMapList(localFactsPayload.get("sources"), sources);
                copyTypedList(localFactsPayload.get("warnings"), warnings);
                modelPrompt = buildSafeCatalogSearchPrompt(body.question(), localFactsPayload);
            } else if ("catalog.aggregate".equals(intent)) {
                if (!properties.isCatalogEnabled()) {
                    emitError(outputStream, requestId, seq, 403, "CATALOG_DISABLED", "找数与问数 AI 能力已关闭");
                    return;
                }
                Map<String, Object> p = body.params() == null ? Map.of() : body.params();
                Long productId = resolveProductId(p, ctxRef);
                List<Long> extraProductIds = new ArrayList<>();
                if (p.get("extraProductIds") instanceof List<?> ex) {
                    for (Object o : ex) {
                        Long id = parseLong(o);
                        if (id != null) extraProductIds.add(id);
                    }
                }
                String metric = p.get("metric") != null ? String.valueOf(p.get("metric")) : "";
                String groupBy = p.get("groupBy") != null ? String.valueOf(p.get("groupBy")) : "";
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> filters = p.get("filters") instanceof List<?> fl
                        ? (List<Map<String, Object>>) fl : List.of();
                localFactsPayload = catalogService.aggregateProduct(productId, extraProductIds, metric, groupBy, filters);
                copyTypedList(localFactsPayload.get("facts"), facts);
                copyTypedMapList(localFactsPayload.get("sources"), sources);
                copyTypedList(localFactsPayload.get("warnings"), warnings);
                modelPrompt = buildSafeCatalogAggregatePrompt(body.question(), localFactsPayload);
            } else if ("etl.propose".equals(intent)) {
                if (!properties.isEtlDraftEnabled()) {
                    emitError(outputStream, requestId, seq, 403, "ETL_DRAFT_DISABLED", "离线 ETL 草稿 AI 能力已关闭");
                    return;
                }
                Map<String, Object> p = body.params() == null ? Map.of() : body.params();
                String mode = p.get("mode") != null ? String.valueOf(p.get("mode")).trim() : "etl";
                if (!"etl".equalsIgnoreCase(mode)) {
                    emitError(outputStream, requestId, seq, 400, "UNSUPPORTED_CANVAS_MODE", "仅离线 ETL 画布支持 AI 草稿生成");
                    return;
                }
                long baseRev = parseLong(p.get("baseRevision")) != null ? parseLong(p.get("baseRevision")) : 0L;
                DagDefinition currentDag = p.get("dag") != null
                        ? objectMapper.convertValue(p.get("dag"), DagDefinition.class)
                        : new DagDefinition("1.0", List.of(), List.of(), "AUTO", null, null);
                @SuppressWarnings("unchecked")
                Map<String, Object> bindings = p.get("bindings") instanceof Map<?, ?> bm
                        ? (Map<String, Object>) bm : Map.of();
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> explicitOps = p.get("operations") instanceof List<?> ol
                        ? (List<Map<String, Object>>) ol : null;
                localFactsPayload = etlDraftService.propose(baseRev, ctxRef, currentDag, body.question(), bindings, explicitOps);
                localFactsPayload.put("tool", "etl.propose");
                Map<String, Object> sanitizedGraph = etlDraftService.sanitizeForModel(currentDag);
                if (Boolean.TRUE.equals(localFactsPayload.get("applyAllowed"))) {
                    facts.add("已在后端内存副本完成校验，允许确认应用到画布（不会自动保存、预跑或执行）。");
                }
                if (Boolean.TRUE.equals(localFactsPayload.get("formalOnly"))) {
                    warnings.add(String.valueOf(localFactsPayload.get("formalOnlyHint")));
                }
                copyTypedList(localFactsPayload.get("proposalErrors"), warnings);
                modelPrompt = buildSafeEtlProposePrompt(body.question(), sanitizedGraph, localFactsPayload);
            }

            if (handle.isCancelled()) {
                emitError(outputStream, requestId, seq, 499, "CANCELLED", "请求已取消");
                return;
            }

            emitSse(outputStream, requestId, seq, "progress", Map.of(
                    "stage", "synthesizing",
                    "message", "正在调用受限模型生成结构化诊断结论..."
            ));

            // 4. 调用内网 DeerFlow Gateway（经出口校验、意图最小权限工具集与并发限流）
            List<String> toolsForRun = resolveAllowedToolsForIntent(intent, properties.allowedToolSet());
            AiGatewayClient.GatewayRunResult gwRes = gatewayClient.runWait(new AiGatewayClient.GatewayRunRequest(
                    requestId,
                    session.sessionDigest(),
                    modelPrompt,
                    List.of(),
                    List.of(),
                    ctxKind,
                    ctxRef,
                    toolsForRun,
                    session.threadId()
            ));

            if (handle.isCancelled()) {
                emitError(outputStream, requestId, seq, 499, "CANCELLED", "请求已取消");
                return;
            }

            if (!gwRes.ok()) {
                emitError(outputStream, requestId, seq, gwRes.httpStatus(), gwRes.errorCode(), gwRes.message());
                return;
            }

            String summary = gwRes.answerText() == null ? "" : gwRes.answerText().trim();
            // 5. 分块流式推送 delta（按字符边界切分中文，避免截断 UTF-8）
            int chunkSize = 24;
            for (int i = 0; i < summary.length(); i += chunkSize) {
                if (handle.isCancelled()) {
                    emitError(outputStream, requestId, seq, 499, "CANCELLED", "请求已取消");
                    return;
                }
                int end = Math.min(summary.length(), i + chunkSize);
                emitSse(outputStream, requestId, seq, "delta", Map.of("text", summary.substring(i, end)));
            }

            if (handle.isCancelled()) {
                emitError(outputStream, requestId, seq, 499, "CANCELLED", "请求已取消");
                return;
            }

            // 6. 组装通过校验的结构化 result
            Map<String, Object> resultPayload = new LinkedHashMap<>();
            resultPayload.put("summary", summary);
            resultPayload.put("facts", facts);
            resultPayload.put("sources", sources);
            resultPayload.put("warnings", warnings);
            if (localFactsPayload != null) {
                Object toolTag = localFactsPayload.get("tool");
                if ("quality.compare".equals(toolTag)) {
                    resultPayload.put("qualityCompare", localFactsPayload);
                } else if ("quality.suggest".equals(toolTag)) {
                    resultPayload.put("draft", localFactsPayload);
                } else if ("catalog.search".equals(toolTag)) {
                    resultPayload.put("catalogSearch", localFactsPayload);
                } else if ("catalog.aggregate".equals(toolTag)) {
                    resultPayload.put("catalogAggregate", localFactsPayload);
                    if (localFactsPayload.get("catalogProductId") != null) {
                        resultPayload.put("catalogProductId", localFactsPayload.get("catalogProductId"));
                    }
                    if (localFactsPayload.get("chart") != null) {
                        resultPayload.put("chart", localFactsPayload.get("chart"));
                    }
                } else if ("etl.propose".equals(toolTag)) {
                    resultPayload.put("etlDraft", localFactsPayload);
                } else {
                    resultPayload.put("opsDetail", localFactsPayload);
                }
            }

            emitSse(outputStream, requestId, seq, "result", resultPayload);

            // 仅持久化已筛查的脱敏问答，供同标签页刷新恢复（ETL 草稿持久化时移除 proposedDag，防止刷新后重应用失效草稿）
            Map<String, Object> persistedPayload = sanitizeForSessionPersistence(resultPayload);
            String nowIso = Instant.now().toString();
            session.appendMessage(new AiSessionService.SanitizedMessage(
                    "u-" + requestId, "user", requestId, body.question().trim(), null, nowIso));
            session.appendMessage(new AiSessionService.SanitizedMessage(
                    "a-" + requestId, "assistant", requestId, summary, persistedPayload, nowIso));

            long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
            emitSse(outputStream, requestId, seq, "done", Map.of(
                    "requestId", requestId,
                    "durationMs", durationMs
            ));
        } catch (AiCatalogService.UnauthorizedProductException unauth) {
            safeEmitError(outputStream, requestId, seq, 403, "PRODUCT_UNAUTHORIZED", unauth.getMessage());
        } catch (BusinessException biz) {
            safeEmitError(outputStream, requestId, seq, biz.getCode() >= 400 ? biz.getCode() : 400, "CATALOG_ERROR", biz.getMessage());
        } catch (OpsDiagnosisService.InstanceNotFoundException | AiQualityService.ResourceNotFoundException notFound) {
            safeEmitError(outputStream, requestId, seq, 404, "RESOURCE_NOT_FOUND", notFound.getMessage());
        } catch (IllegalArgumentException badArg) {
            safeEmitError(outputStream, requestId, seq, 400, "INVALID_PARAM", badArg.getMessage());
        } catch (Exception ex) {
            if (handle.isCancelled()) {
                safeEmitError(outputStream, requestId, seq, 499, "CANCELLED", "请求已取消");
            } else {
                auditLogger.record(requestId, session.sessionDigest(), "run.stream", intent, ctxKind + ":" + ctxRef, "ALLOW",
                        (System.nanoTime() - startNs) / 1_000_000L, "STREAM_ERROR");
                safeEmitError(outputStream, requestId, seq, 502, "STREAM_ERROR", "诊断过程发生异常，请稍后重试");
            }
        } finally {
            sessionService.finishRun(session, handle);
        }
    }

    private void writeJsonError(HttpServletResponse response, int status, String message) throws Exception {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getOutputStream().write(objectMapper.writeValueAsBytes(Result.fail(status, message)));
        response.getOutputStream().flush();
    }

    private void emitSse(OutputStream os, String requestId, AtomicInteger seq, String type, Object payload) throws Exception {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("requestId", requestId);
        envelope.put("seq", seq.incrementAndGet());
        envelope.put("type", type);
        envelope.put("payload", payload);
        String line = "event: " + type + "\ndata: " + objectMapper.writeValueAsString(envelope) + "\n\n";
        os.write(line.getBytes(StandardCharsets.UTF_8));
        os.flush();
    }

    private void emitError(OutputStream os, String requestId, AtomicInteger seq, int httpStatus, String code, String message) throws Exception {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("httpStatus", httpStatus);
        err.put("code", code == null ? "AI_ERROR" : code);
        err.put("message", message == null ? "请求失败" : message);
        emitSse(os, requestId, seq, "error", err);
    }

    private void safeEmitError(OutputStream os, String requestId, AtomicInteger seq, int httpStatus, String code, String message) {
        try {
            emitError(os, requestId, seq, httpStatus, code, message);
        } catch (Exception ignored) {
            // client disconnected
        }
    }

    private String buildSafeInstancePrompt(String userQuestion, Map<String, Object> diag) {
        StringBuilder sb = new StringBuilder();
        sb.append("请基于以下平台本地实时核对完毕的脱敏任务实例诊断事实，直接用简洁中文给出运维诊断结论、可能原因与只读排查步骤（无需重复调用工具，严禁编造日志或建议自动重跑）：\n");
        sb.append("用户问题：").append(userQuestion).append("\n");
        sb.append("实例编号：#").append(diag.get("instanceId"))
                .append("，任务类型：").append(diag.get("taskType"))
                .append("，任务编号：#").append(diag.get("taskId"))
                .append("，状态：").append(diag.get("status"))
                .append("，错误类别：").append(diag.get("errorCategoryLabel"))
                .append("（").append(diag.get("errorCategory")).append("）\n");
        sb.append("节点统计：共 ").append(diag.get("totalNodeCount"))
                .append(" 个节点，成功 ").append(diag.get("succeededNodeCount"))
                .append("，失败 ").append(diag.get("failedNodeCount"))
                .append("，下游未执行 ").append(diag.get("downstreamUnexecutedCount")).append("\n");
        Object rootNode = diag.get("rootFailedNode");
        if (rootNode instanceof Map<?, ?> rn) {
            sb.append("首个失败节点：").append(rn.get("nodeName"))
                    .append("（nodeId=").append(rn.get("nodeId"))
                    .append("，算子=").append(rn.get("operatorKey"))
                    .append("，输入=").append(rn.get("inRows"))
                    .append("，输出=").append(rn.get("outRows")).append("）\n");
        } else {
            sb.append("首个失败节点：未定位到（结论请明确保留未知，提醒用户查看原节点日志）。\n");
        }
        return sb.toString();
    }

    private String buildSafeSummaryPrompt(String userQuestion, Map<String, Object> summary) {
        StringBuilder sb = new StringBuilder();
        sb.append("请基于以下平台本地按数据库实时核对完毕的脱敏失败汇总数据，直接用简洁中文总结趋势与优先排查方向（无需重复调用工具，严禁编造未出现的失败记录或重跑任务）：\n");
        sb.append("用户问题：").append(userQuestion).append("\n");
        sb.append("统计窗口（Asia/Shanghai 半开区间）：[").append(summary.get("from")).append(", ").append(summary.get("to")).append(")\n");
        sb.append("失败实例总数：").append(summary.get("totalFailedInstances"))
                .append("，失败节点总数：").append(summary.get("totalFailedNodes")).append("\n");
        if (Boolean.TRUE.equals(summary.get("empty"))) {
            sb.append("该时间窗口内无失败实例，请直接说明暂无异常记录，不要虚构任何故障。\n");
        } else {
            sb.append("按错误类别分布：").append(summary.get("byErrorCategory")).append("\n");
            sb.append("按任务分组前项：").append(summary.get("byTask")).append("\n");
        }
        return sb.toString();
    }

    private String buildSafeQualityComparePrompt(String userQuestion, Map<String, Object> cmp) {
        StringBuilder sb = new StringBuilder();
        sb.append("请基于以下平台本地按数据库实时核对完毕的脱敏质量报告对比结果，直接用简洁中文解释异常数量、分子分母与百分点变化（无需重复调用工具；严禁将单条规则异常率百分点变化误报为综合质量分下降，严禁编造异常行明细）：\n");
        sb.append("用户问题：").append(userQuestion).append("\n");
        sb.append("当期报告 #").append(cmp.get("reportId"))
                .append("，方案：").append(cmp.get("planName"))
                .append("，是否同口径可比：").append(cmp.get("comparable"))
                .append("，是否首份报告：").append(cmp.get("firstReport")).append("\n");
        if (cmp.get("incomparableReasons") instanceof List<?> reasons && !reasons.isEmpty()) {
            sb.append("不可比原因：").append(reasons).append("\n");
        }
        sb.append("综合得分：基线=").append(cmp.get("baselineTotalScore"))
                .append("，当期=").append(cmp.get("currentTotalScore"))
                .append("，分差=").append(cmp.get("scoreDelta")).append("\n");
        sb.append("逐规则变化事实：").append(cmp.get("facts")).append("\n");
        return sb.toString();
    }

    private String buildSafeQualitySuggestPrompt(String userQuestion, Map<String, Object> sug) {
        StringBuilder sb = new StringBuilder();
        sb.append("请基于以下平台本地经规则目录校验后的字段画像规则草稿，直接用简洁中文说明建议规则、阈值依据、不确定项与风险（无需重复调用工具；明确区分画像统计建议与强制业务标准，提示用户在新建规则抽屉中手动试跑与保存）：\n");
        sb.append("用户问题：").append(userQuestion).append("\n");
        sb.append("状态：").append(sug.get("status")).append("\n");
        sb.append("画像事实：").append(sug.get("facts")).append("\n");
        sb.append("已校验草稿列表：").append(sug.get("drafts")).append("\n");
        sb.append("提示：").append(sug.get("warnings")).append("\n");
        return sb.toString();
    }

    private static Long resolveReportId(Map<String, Object> params, String ctxRef) {
        Long fromParam = params != null ? parseLong(params.get("reportId")) : null;
        if (fromParam != null && fromParam > 0) return fromParam;
        if (ctxRef != null && !ctxRef.isBlank()) {
            String cleaned = ctxRef.replace("report:", "").replace("quality_report:", "").trim();
            return parseLong(cleaned);
        }
        return null;
    }

    private String buildSafeCatalogSearchPrompt(String userQuestion, Map<String, Object> searchRes) {
        StringBuilder sb = new StringBuilder();
        sb.append("请基于以下平台本地按授权交集检索得到的已发布数据产品列表，直接用简洁中文向用户介绍匹配产品及可用维度/指标（无需重复调用工具，严禁提及任何未在列表中的产品）：\n");
        sb.append("用户问题：").append(userQuestion).append("\n");
        sb.append("匹配总数：").append(searchRes.get("total")).append("\n");
        sb.append("产品列表：").append(searchRes.get("items")).append("\n");
        sb.append("提示：").append(searchRes.get("warnings")).append("\n");
        return sb.toString();
    }

    private String buildSafeCatalogAggregatePrompt(String userQuestion, Map<String, Object> aggRes) {
        StringBuilder sb = new StringBuilder();
        sb.append("请基于以下平台本地按服务端受控全量聚合计算得到的统计结果，直接用简洁中文总结核心结论、统计口径、空值处理与抑制/截断提示（无需重复调用工具；严禁估算或反推被抑制隐藏的分组数值，严禁输出原始明细行）：\n");
        sb.append("用户问题：").append(userQuestion).append("\n");
        sb.append("状态：").append(aggRes.get("status")).append("\n");
        sb.append("统计事实：").append(aggRes.get("facts")).append("\n");
        if (aggRes.get("groups") != null) {
            sb.append("可见分组结果：").append(aggRes.get("groups")).append("\n");
        }
        if (aggRes.get("warnings") != null) {
            sb.append("告警与口径提示：").append(aggRes.get("warnings")).append("\n");
        }
        return sb.toString();
    }

    private static Long resolveProductId(Map<String, Object> params, String ctxRef) {
        Long fromParam = params != null ? parseLong(params.get("productId")) : null;
        if (fromParam != null && fromParam > 0) return fromParam;
        if (ctxRef != null && !ctxRef.isBlank()) {
            String cleaned = ctxRef.replace("product:", "").replace("data_product:", "").trim();
            return parseLong(cleaned);
        }
        return null;
    }

    private String buildSafeEtlProposePrompt(String question, Map<String, Object> sanitizedGraph, Map<String, Object> proposal) {
        try {
            Map<String, Object> safeProposal = new LinkedHashMap<>();
            safeProposal.put("catalogVersion", proposal.get("catalogVersion"));
            safeProposal.put("applyAllowed", proposal.get("applyAllowed"));
            safeProposal.put("needsBindings", proposal.get("needsBindings"));
            safeProposal.put("missingBindings", proposal.get("missingBindings"));
            safeProposal.put("effectiveEngine", proposal.get("effectiveEngine"));
            safeProposal.put("routeReason", proposal.get("routeReason"));
            safeProposal.put("formalOnly", proposal.get("formalOnly"));
            safeProposal.put("diff", proposal.get("diff"));
            safeProposal.put("proposalErrors", proposal.get("proposalErrors"));
            safeProposal.put("graphErrors", proposal.get("graphErrors"));
            safeProposal.put("nodeErrors", proposal.get("nodeErrors"));
            return "请基于下方已由后端脱敏校验的离线 ETL 草稿结果，用简洁中文向用户说明本次变更内容、校验结论和下一步操作（不要调用任何工具，不要编造未列出的节点或表名）：\n"
                    + "用户需求：" + question + "\n"
                    + "当前画布脱敏摘要：" + objectMapper.writeValueAsString(sanitizedGraph) + "\n"
                    + "草稿校验与差异：" + objectMapper.writeValueAsString(safeProposal);
        } catch (Exception e) {
            return "请简洁说明离线 ETL 草稿的校验结果与差异，不要调用工具。";
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> sanitizeForSessionPersistence(Map<String, Object> resultPayload) {
        if (resultPayload == null || !resultPayload.containsKey("etlDraft")) {
            return resultPayload;
        }
        Map<String, Object> copy = new LinkedHashMap<>(resultPayload);
        Object rawDraft = copy.get("etlDraft");
        if (rawDraft instanceof Map<?, ?> m) {
            Map<String, Object> draftCopy = new LinkedHashMap<>((Map<String, Object>) m);
            draftCopy.put("proposedDag", null);
            draftCopy.put("applyAllowed", false);
            draftCopy.put("staleAfterReload", true);
            copy.put("etlDraft", draftCopy);
        }
        return copy;
    }

    /**
     * S5-B1: 按当前意图收敛本次运行短效凭据允许的工具集合，防止跨意图借用其他领域工具扩大授权。
     */
    static List<String> resolveAllowedToolsForIntent(String intent, java.util.Set<String> configuredTools) {
        if (configuredTools == null || configuredTools.isEmpty()) {
            return List.of();
        }
        String norm = intent == null ? "chat" : intent.trim();
        List<String> requested = switch (norm) {
            case "ops.instance" -> List.of("ops.instance");
            case "ops.failureSummary" -> List.of("ops.failureSummary");
            case "quality.compare" -> List.of("quality.compare");
            case "quality.suggest" -> List.of("quality.suggest");
            case "catalog.search" -> List.of("catalog.search");
            case "catalog.aggregate" -> List.of("catalog.aggregate");
            case "etl.propose" -> List.of("etl.propose");
            default -> List.of("etl.catalog");
        };
        List<String> out = new ArrayList<>();
        for (String tool : requested) {
            if (configuredTools.contains(tool)) {
                out.add(tool);
            }
        }
        return out;
    }

    private static Long extractCatalogProductId(Map<String, Object> structuredResult) {
        if (structuredResult == null) return null;
        Object raw = structuredResult.get("catalogProductId");
        return parseLong(raw);
    }

    private static boolean hasForbiddenUrlSession(HttpServletRequest req) {
        if (req == null) return false;
        String qs = req.getQueryString();
        if (qs == null || qs.isBlank()) return false;
        String lower = qs.toLowerCase();
        return lower.contains("session=") || lower.contains("sessiontoken=") || lower.contains("x-ai-session=");
    }

    private static Long resolveInstanceId(Map<String, Object> params, String ctxRef) {
        Long fromParam = params != null ? parseLong(params.get("instanceId")) : null;
        if (fromParam != null && fromParam > 0) {
            return fromParam;
        }
        if (ctxRef != null && !ctxRef.isBlank()) {
            String cleaned = ctxRef.replace("instance:", "").replace("task_instance:", "").trim();
            return parseLong(cleaned);
        }
        return null;
    }

    private static Long parseLong(Object val) {
        if (val == null) return null;
        if (val instanceof Number n) return n.longValue();
        try {
            String s = String.valueOf(val).trim();
            return s.isEmpty() ? null : Long.parseLong(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static int parseInt(Object val, int def) {
        if (val == null) return def;
        if (val instanceof Number n) return n.intValue();
        try {
            String s = String.valueOf(val).trim();
            return s.isEmpty() ? def : Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    @SuppressWarnings("unchecked")
    private static void copyTypedList(Object raw, List<String> target) {
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (o != null) target.add(String.valueOf(o));
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void copyTypedMapList(Object raw, List<Map<String, Object>> target) {
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    target.add((Map<String, Object>) m);
                }
            }
        }
    }
}
