package com.datacollect.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;

/**
 * OmniFusion Java -> 内网 DeerFlow Gateway 受限调用客户端。
 * 统一执行：开关检查 -> 并发限流 -> 输入筛查 -> 出口校验 -> 签发短期工具凭据 -> 调用 Gateway -> 元数据审计。
 */
@Service
public class AiGatewayClient {

    public record GatewayRunRequest(
            String requestId,
            String sessionDigest,
            String question,
            List<String> history,
            List<?> attachments,
            String contextKind,
            String contextRef,
            List<String> requestedTools,
            String threadId
    ) {
        public GatewayRunRequest(
                String requestId,
                String sessionDigest,
                String question,
                List<String> history,
                List<?> attachments,
                String contextKind,
                String contextRef,
                List<String> requestedTools
        ) {
            this(requestId, sessionDigest, question, history, attachments, contextKind, contextRef, requestedTools, null);
        }
    }

    public record GatewayRunResult(
            boolean ok,
            int httpStatus,
            String requestId,
            String errorCode,
            String message,
            String answerText,
            List<String> toolCallsObserved
    ) {}

    private final AiProperties properties;
    private final AiInputScreener screener;
    private final AiEgressGuard egressGuard;
    private final AiServiceTokenManager tokenManager;
    private final AiAuditLogger auditLogger;
    private final ObjectMapper objectMapper;
    private final Semaphore concurrencyLimiter;
    private final HttpClient httpClient;

    public AiGatewayClient(
            AiProperties properties,
            AiInputScreener screener,
            AiEgressGuard egressGuard,
            AiServiceTokenManager tokenManager,
            AiAuditLogger auditLogger,
            ObjectMapper objectMapper
    ) {
        this.properties = properties;
        this.screener = screener;
        this.egressGuard = egressGuard;
        this.tokenManager = tokenManager;
        this.auditLogger = auditLogger;
        this.objectMapper = objectMapper;
        this.concurrencyLimiter = new Semaphore(properties.getMaxConcurrentRuns(), true);
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public GatewayRunResult runWait(GatewayRunRequest req) {
        long startNs = System.nanoTime();
        String requestId = (req != null && req.requestId() != null && !req.requestId().isBlank())
                ? req.requestId().trim()
                : "ai-" + UUID.randomUUID();
        String sessionDigest = req != null ? req.sessionDigest() : "-";
        String resourceRef = (req != null && req.contextRef() != null && !req.contextRef().isBlank())
                ? req.contextKind() + ":" + req.contextRef()
                : "global";

        if (!properties.isEnabled()) {
            auditLogger.record(requestId, sessionDigest, "gateway.run", "-", resourceRef, "DENY", elapsedMs(startNs), "AI_DISABLED");
            return new GatewayRunResult(false, 403, requestId, "AI_DISABLED", "AI 助手功能已关闭", null, List.of());
        }

        AiInputScreener.ScreeningResult screen = screener.screenRequest(
                req != null ? req.question() : null,
                req != null ? req.history() : null,
                req != null ? req.attachments() : null
        );
        if (!screen.allowed()) {
            auditLogger.record(requestId, sessionDigest, "gateway.run", "-", resourceRef, "DENY", elapsedMs(startNs), screen.reasonCode());
            return new GatewayRunResult(false, 400, requestId, screen.reasonCode(), screen.safeMessage(), null, List.of());
        }

        List<String> tools = (req.requestedTools() == null || req.requestedTools().isEmpty())
                ? new ArrayList<>(properties.allowedToolSet())
                : req.requestedTools();

        AiEgressGuard.EgressDecision egress = egressGuard.inspectOutbound(new AiEgressGuard.OutboundPayload(
                requestId,
                properties.getAllowedModel(),
                req.question(),
                req.history(),
                tools,
                null,
                false
        ));
        if (!egress.allowed()) {
            auditLogger.record(requestId, sessionDigest, "gateway.run", String.join(",", tools), resourceRef, "DENY", elapsedMs(startNs), egress.reasonCode());
            return new GatewayRunResult(false, 400, requestId, egress.reasonCode(), egress.safeMessage(), null, List.of());
        }

        if (!concurrencyLimiter.tryAcquire()) {
            auditLogger.record(requestId, sessionDigest, "gateway.run", String.join(",", tools), resourceRef, "DENY", elapsedMs(startNs), "AI_BUSY");
            return new GatewayRunResult(false, 429, requestId, "AI_BUSY", "当前助手正在处理其他请求，请稍后重试", null, List.of());
        }

        try {
            String serviceToken = tokenManager.issueToken(
                    requestId,
                    sessionDigest,
                    req.contextKind(),
                    req.contextRef(),
                    tools
            );

            List<Map<String, Object>> messages = new ArrayList<>();
            if (req.history() != null) {
                for (String turn : req.history()) {
                    if (turn != null && !turn.isBlank()) {
                        messages.add(Map.of("role", "user", "content", turn));
                    }
                }
            }
            messages.add(Map.of("role", "user", "content", req.question()));

            Map<String, Object> configurable = new LinkedHashMap<>();
            configurable.put("omni_request_id", requestId);
            configurable.put("omni_service_token", serviceToken);
            if (req.contextKind() != null && !req.contextKind().isBlank()) {
                configurable.put("omni_context_kind", req.contextKind().trim());
            }
            if (req.contextRef() != null && !req.contextRef().isBlank()) {
                configurable.put("omni_context_ref", req.contextRef().trim());
            }

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("input", Map.of("messages", messages));
            body.put("config", Map.of("configurable", configurable));
            body.put("context", Map.of("model_name", properties.getAllowedModel()));

            String baseUrl = properties.getGatewayUrl().replaceAll("/+$", "");
            String runEndpoint = baseUrl + "/api/runs/wait";
            if (req.threadId() != null && !req.threadId().isBlank()) {
                String tid = req.threadId().trim();
                ensureDeerFlowThread(baseUrl, tid, req.contextKind(), req.contextRef());
                body.put("assistant_id", "lead_agent");
                runEndpoint = baseUrl + "/api/threads/" + tid + "/runs/wait";
            }

            HttpRequest httpReq = HttpRequest.newBuilder()
                    .uri(URI.create(runEndpoint))
                    .timeout(Duration.ofSeconds(properties.getGatewayTimeoutSeconds()))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> resp = httpClient.send(httpReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 500) {
                auditLogger.record(requestId, sessionDigest, "gateway.run", String.join(",", tools), resourceRef, "ALLOW", elapsedMs(startNs), "UPSTREAM_5XX");
                return new GatewayRunResult(false, 502, requestId, "UPSTREAM_UNAVAILABLE", "AI 编排服务暂不可用，请稍后重试", null, List.of());
            }
            if (resp.statusCode() >= 400) {
                auditLogger.record(requestId, sessionDigest, "gateway.run", String.join(",", tools), resourceRef, "DENY", elapsedMs(startNs), "UPSTREAM_4XX");
                return new GatewayRunResult(false, 502, requestId, "UPSTREAM_REJECTED", "AI 编排服务拒绝了本次请求", null, List.of());
            }

            JsonNode root = objectMapper.readTree(resp.body());
            if (root.hasNonNull("error") && !root.get("error").asText().isBlank()) {
                String err = root.get("error").asText();
                String code = err.contains("EGRESS_BLOCKED") ? "EGRESS_BLOCKED" : "UPSTREAM_RUN_ERROR";
                auditLogger.record(requestId, sessionDigest, "gateway.run", String.join(",", tools), resourceRef, "DENY", elapsedMs(startNs), code);
                return new GatewayRunResult(false, 502, requestId, code, "AI 助手执行中止或被安全策略拦截", null, List.of());
            }

            String answerText = "";
            List<String> observedTools = new ArrayList<>();
            JsonNode respMessages = root.path("messages");
            if (respMessages.isArray()) {
                for (JsonNode msg : respMessages) {
                    String type = msg.path("type").asText("");
                    if ("ai".equals(type)) {
                        JsonNode tc = msg.path("tool_calls");
                        if (tc.isArray()) {
                            for (JsonNode call : tc) {
                                String name = call.path("name").asText("");
                                if (!name.isBlank()) {
                                    observedTools.add(name);
                                }
                            }
                        }
                        String content = extractTextContent(msg.path("content"));
                        if (!content.isBlank()) {
                            answerText = content;
                        }
                    } else if ("tool".equals(type)) {
                        String name = msg.path("name").asText("");
                        if (!name.isBlank() && !observedTools.contains(name)) {
                            observedTools.add(name);
                        }
                    }
                }
            }

            if (answerText.startsWith("EGRESS_BLOCKED:")) {
                auditLogger.record(requestId, sessionDigest, "gateway.run", String.join(",", observedTools), resourceRef, "DENY", elapsedMs(startNs), "EGRESS_BLOCKED");
                return new GatewayRunResult(false, 400, requestId, "EGRESS_BLOCKED", AiInputScreener.SAFE_GUIDANCE, null, observedTools);
            }

            auditLogger.record(requestId, sessionDigest, "gateway.run", String.join(",", observedTools), resourceRef, "ALLOW", elapsedMs(startNs), "OK");
            return new GatewayRunResult(true, 200, requestId, null, null, answerText, observedTools);
        } catch (HttpTimeoutException e) {
            auditLogger.record(requestId, sessionDigest, "gateway.run", String.join(",", tools), resourceRef, "ALLOW", elapsedMs(startNs), "UPSTREAM_TIMEOUT");
            return new GatewayRunResult(false, 504, requestId, "UPSTREAM_TIMEOUT", "AI 助手响应超时，请稍后重试", null, List.of());
        } catch (Exception e) {
            auditLogger.record(requestId, sessionDigest, "gateway.run", String.join(",", tools), resourceRef, "ALLOW", elapsedMs(startNs), "UPSTREAM_UNAVAILABLE");
            return new GatewayRunResult(false, 502, requestId, "UPSTREAM_UNAVAILABLE", "AI 编排服务暂不可用，请稍后重试", null, List.of());
        } finally {
            concurrencyLimiter.release();
        }
    }

    private void ensureDeerFlowThread(String baseUrl, String threadId, String contextKind, String contextRef) {
        try {
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("source", "omnifusion");
            if (contextKind != null && !contextKind.isBlank()) {
                metadata.put("context_kind", contextKind.trim());
            }
            if (contextRef != null && !contextRef.isBlank()) {
                metadata.put("context_ref", contextRef.trim());
            }
            Map<String, Object> createBody = new LinkedHashMap<>();
            createBody.put("thread_id", threadId);
            createBody.put("if_exists", "do_nothing");
            createBody.put("metadata", metadata);
            HttpRequest createReq = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/threads"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(createBody), StandardCharsets.UTF_8))
                    .build();
            httpClient.send(createReq, HttpResponse.BodyHandlers.discarding());
        } catch (Exception ignored) {
            // 若创建线程遇到瞬时异常，由后续 runs/wait 返回明确错误
        }
    }

    private static String extractTextContent(JsonNode contentNode) {
        if (contentNode == null || contentNode.isMissingNode() || contentNode.isNull()) {
            return "";
        }
        if (contentNode.isTextual()) {
            return contentNode.asText();
        }
        if (contentNode.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode item : contentNode) {
                if (item.isTextual()) {
                    sb.append(item.asText());
                } else if (item.has("text")) {
                    sb.append(item.path("text").asText(""));
                }
            }
            return sb.toString();
        }
        return "";
    }

    private static long elapsedMs(long startNs) {
        return (System.nanoTime() - startNs) / 1_000_000L;
    }
}
