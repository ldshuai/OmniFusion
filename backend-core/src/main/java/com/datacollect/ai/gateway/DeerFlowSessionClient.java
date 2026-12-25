package com.datacollect.ai.gateway;

import com.datacollect.ai.AiAuditLogger;
import com.datacollect.ai.AiProperties;
import com.datacollect.ai.AiServiceTokenManager;
import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;

/**
 * DeerFlow 原生 Gateway 会话客户端（P02）。
 * 负责：建线程、流式运行、断流重连、取消、模型过滤、原生记忆读写。
 * 所有凭据仅由后端注入受信请求头与 context，禁止写入 prompt、工具参数或日志。
 */
@Service
public class DeerFlowSessionClient {
    private static final Logger log = LoggerFactory.getLogger(DeerFlowSessionClient.class);

    public record GatewayEvent(String eventType, String rawData) {}

    public record MemorySnapshot(
            boolean supported,
            boolean enabled,
            String agentName,
            List<Map<String, Object>> facts,
            String message
    ) {}

    public record ModelOption(String modelId, String displayName, boolean isDefault) {}

    private final AiProperties properties;
    private final AiServiceTokenManager tokenManager;
    private final AiAuditLogger auditLogger;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public DeerFlowSessionClient(
            AiProperties properties,
            AiServiceTokenManager tokenManager,
            AiAuditLogger auditLogger,
            ObjectMapper objectMapper
    ) {
        this.properties = properties;
        this.tokenManager = tokenManager;
        this.auditLogger = auditLogger;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public List<ModelOption> listAllowedModels() {
        if (!properties.isEnabled()) return List.of();
        String defaultModel = properties.getAllowedModel();
        Map<String, String> displayNames = fetchGatewayModelDisplayNames();
        List<ModelOption> out = new ArrayList<>();
        for (String id : properties.getAllowedModels()) {
            if (id != null && !id.isBlank()) {
                String trimmed = id.trim();
                String display = displayNames.getOrDefault(trimmed, trimmed);
                out.add(new ModelOption(trimmed, display, trimmed.equals(defaultModel)));
            }
        }
        return out;
    }

    private Map<String, String> fetchGatewayModelDisplayNames() {
        Map<String, String> names = new LinkedHashMap<>();
        if (!properties.isEnabled()) return names;
        try {
            HttpRequest req = requestBuilder(baseUrl() + "/api/models")
                    .timeout(Duration.ofSeconds(3))
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 200) {
                JsonNode root = objectMapper.readTree(resp.body());
                JsonNode arr = root.isArray() ? root : root.path("models");
                if (arr.isArray()) {
                    for (JsonNode n : arr) {
                        String id = n.path("name").asText(n.path("id").asText(""));
                        String dn = n.path("display_name").asText(id);
                        if (!id.isBlank()) names.put(id.trim(), dn.isBlank() ? id.trim() : dn.trim());
                    }
                }
            }
        } catch (Exception ignored) {
            // 网关离线或暂不可达时优雅回退至服务端白名单
        }
        return names;
    }

    public String resolveAndValidateModel(String requestedModel) {
        String chosen = (requestedModel == null || requestedModel.isBlank())
                ? properties.getAllowedModel()
                : requestedModel.trim();
        if (!properties.isModelAllowed(chosen)) {
            throw new BusinessException(403, "模型不在服务端允许列表中: " + chosen);
        }
        return chosen;
    }

    public String createThread(String threadId, Map<String, Object> metadata) {
        return createThread(threadId, metadata, null);
    }

    public String createThread(String threadId, Map<String, Object> metadata, String projectId) {
        return createThread(threadId, metadata, projectId, extractOwnerId(metadata));
    }

    public String createThread(String threadId, Map<String, Object> metadata, String projectId, Long omniOwnerId) {
        ensureEnabled();
        String base = baseUrl();
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            if (threadId != null && !threadId.isBlank()) {
                body.put("thread_id", threadId.trim());
            }
            if (projectId != null && !projectId.isBlank()) {
                body.put("project_id", projectId.trim());
            }
            body.put("if_exists", "do_nothing");
            Map<String, Object> safeMeta = new LinkedHashMap<>();
            safeMeta.put("source", "omnifusion");
            safeMeta.put("agent_name", properties.getAssistantId());
            if (metadata != null) {
                metadata.forEach((k, v) -> {
                    if (v != null && !isSensitiveKey(k)) {
                        safeMeta.put(k, v);
                    }
                });
            }
            body.put("metadata", safeMeta);

            HttpRequest req = internalRequestBuilder(base + "/api/threads", omniOwnerId)
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 404) {
                throw new BusinessException(404, "目标项目不存在或已归档");
            }
            if (resp.statusCode() >= 400) {
                throw new BusinessException(502, "DeerFlow 创建线程失败，状态码: " + resp.statusCode());
            }
            JsonNode root = objectMapper.readTree(resp.body());
            String created = root.path("thread_id").asText("");
            if (created.isBlank()) {
                created = threadId == null ? "" : threadId.trim();
            }
            if (created.isBlank()) {
                throw new BusinessException(502, "DeerFlow 未返回有效 thread_id");
            }
            return created;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.warn("DeerFlow createThread failed: {}", e.getClass().getSimpleName());
            throw new BusinessException(503, "DeerFlow 网关暂不可用，无法创建会话线程");
        }
    }

    public void setThreadProject(String threadId, String projectId) {
        setThreadProject(threadId, projectId, null);
    }

    public void setThreadProject(String threadId, String projectId, Long omniOwnerId) {
        ensureEnabled();
        if (threadId == null || threadId.isBlank()) {
            throw new BusinessException(400, "无效的线程标识");
        }
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("project_id", (projectId == null || projectId.isBlank()) ? null : projectId.trim());
            HttpRequest req = internalRequestBuilder(baseUrl() + "/api/threads/" + enc(threadId.trim()) + "/move", omniOwnerId)
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 404) {
                throw new BusinessException(404, "目标项目或会话不存在");
            }
            if (resp.statusCode() >= 400) {
                throw new BusinessException(502, "更新会话所属项目失败，状态码: " + resp.statusCode());
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.warn("DeerFlow setThreadProject failed: {}", e.getClass().getSimpleName());
            throw new BusinessException(503, "DeerFlow 网关暂不可用，无法更新会话所属项目");
        }
    }

    public void deleteThread(String threadId) {
        deleteThread(threadId, null);
    }

    public void deleteThread(String threadId, Long omniOwnerId) {
        if (threadId == null || threadId.isBlank() || !properties.isEnabled()) return;
        try {
            HttpRequest req = internalRequestBuilder(baseUrl() + "/api/threads/" + enc(threadId), omniOwnerId)
                    .timeout(Duration.ofSeconds(10))
                    .DELETE()
                    .build();
            httpClient.send(req, HttpResponse.BodyHandlers.discarding());
        } catch (Exception e) {
            log.warn("DeerFlow deleteThread best-effort failed for threadId={}: {}", threadId, e.getClass().getSimpleName());
        }
    }

    public Map<String, Object> getThreadTokenUsage(String threadId, Long omniOwnerId) {
        if (threadId == null || threadId.isBlank() || !properties.isEnabled()) {
            return Map.of();
        }
        try {
            HttpRequest req = internalRequestBuilder(baseUrl() + "/api/threads/" + enc(threadId.trim()) + "/token-usage", omniOwnerId)
                    .timeout(Duration.ofSeconds(8))
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 200 && resp.body() != null && !resp.body().isBlank()) {
                return objectMapper.readValue(resp.body(), new TypeReference<>() {});
            }
            if (resp.statusCode() != 404) {
                log.warn("DeerFlow getThreadTokenUsage returned status={} for threadId={}", resp.statusCode(), threadId);
            }
        } catch (Exception e) {
            log.warn("DeerFlow getThreadTokenUsage failed for threadId={}: {}", threadId, e.getClass().getSimpleName());
        }
        return Map.of();
    }

    /**
     * 发起流式运行，通过 context 传递受控 omni_tool_token（统一替换旧 omni_service_token）。
     * 不将任何凭据写入 prompt 或模型参数。
     */
    public void streamRun(
            String threadId,
            String requestId,
            String ownerDigest,
            String modelId,
            String userText,
            Map<String, Object> pageContext,
            List<String> fileRefs,
            List<String> toolScopes,
            Consumer<String> onUpstreamRunId,
            Consumer<GatewayEvent> onEvent
    ) {
        ensureEnabled();
        String validatedModel = resolveAndValidateModel(modelId);
        String scopeRef = "";
        if (pageContext != null) {
            Object convRef = pageContext.get("conversationId");
            scopeRef = convRef != null && !String.valueOf(convRef).isBlank()
                    ? String.valueOf(convRef)
                    : String.valueOf(pageContext.getOrDefault("targetRef", ""));
        }
        String toolToken = tokenManager.issueToken(
                requestId,
                ownerDigest,
                pageContext != null ? String.valueOf(pageContext.getOrDefault("routeKey", "global")) : "global",
                scopeRef,
                toolScopes
        );
        Map<String, Object> payload = buildStreamPayload(requestId, validatedModel, userText, pageContext, fileRefs, toolToken, toolScopes);
        long startNs = System.nanoTime();
        try {
            HttpRequest req = internalRequestBuilder(baseUrl() + "/api/threads/" + enc(threadId) + "/runs/stream", parseOwnerIdFromDigest(ownerDigest))
                    .timeout(Duration.ofSeconds(Math.max(30, properties.getGatewayTimeoutSeconds())))
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .header("X-AI-Request-Id", requestId)
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload), StandardCharsets.UTF_8))
                    .build();

            HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
            if (resp.statusCode() >= 400) {
                auditLogger.record(requestId, ownerDigest, "gateway.stream", "", threadId, "DENY", elapsedMs(startNs), "HTTP_" + resp.statusCode());
                throw new BusinessException(resp.statusCode() == 401 || resp.statusCode() == 403 ? 502 : 503,
                        "DeerFlow 流式请求被拒绝或不可用，状态码: " + resp.statusCode());
            }

            try (BufferedReader reader = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
                parseSseStream(reader, onUpstreamRunId, onEvent);
            }
            auditLogger.record(requestId, ownerDigest, "gateway.stream", "", threadId, "ALLOW", elapsedMs(startNs), "OK");
        } catch (BusinessException e) {
            throw e;
        } catch (HttpTimeoutException e) {
            auditLogger.record(requestId, ownerDigest, "gateway.stream", "", threadId, "ALLOW", elapsedMs(startNs), "TIMEOUT");
            throw new BusinessException(504, "DeerFlow 流式响应超时，请核对运行状态后恢复");
        } catch (Exception e) {
            auditLogger.record(requestId, ownerDigest, "gateway.stream", "", threadId, "ALLOW", elapsedMs(startNs), "IO_ERR");
            throw new BusinessException(503, "DeerFlow 流式连接中断，可通过事件序号恢复");
        }
    }

    /**
     * 按持久化 upstreamRunId 重订阅上游 SSE 事件流，不重发创建请求（附录/前后端接口契约.md）。
     */
    public void reconnectStream(
            String threadId,
            String upstreamRunId,
            String requestId,
            String ownerDigest,
            Consumer<GatewayEvent> onEvent
    ) {
        ensureEnabled();
        if (isBlank(threadId) || isBlank(upstreamRunId)) {
            throw new BusinessException(400, "缺少重订阅所需的 threadId 或 upstreamRunId");
        }
        long startNs = System.nanoTime();
        try {
            HttpRequest req = internalRequestBuilder(baseUrl() + "/api/threads/" + enc(threadId) + "/runs/" + enc(upstreamRunId) + "/stream", parseOwnerIdFromDigest(ownerDigest))
                    .timeout(Duration.ofSeconds(Math.max(30, properties.getGatewayTimeoutSeconds())))
                    .header("Accept", "text/event-stream")
                    .header("X-AI-Request-Id", requestId == null ? "" : requestId)
                    .GET()
                    .build();
            HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
            if (resp.statusCode() == 404 || resp.statusCode() == 410) {
                throw new BusinessException(410, "上游运行流已超出保留窗口，请读取消息与任务快照恢复");
            }
            if (resp.statusCode() >= 400) {
                throw new BusinessException(502, "DeerFlow 重订阅流失败，状态码: " + resp.statusCode());
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
                parseSseStream(reader, ignored -> {}, onEvent);
            }
            auditLogger.record(requestId, ownerDigest, "gateway.reconnect", "", threadId, "ALLOW", elapsedMs(startNs), "OK");
        } catch (BusinessException e) {
            throw e;
        } catch (HttpTimeoutException e) {
            auditLogger.record(requestId, ownerDigest, "gateway.reconnect", "", threadId, "ALLOW", elapsedMs(startNs), "TIMEOUT");
            throw new BusinessException(504, "DeerFlow 重订阅超时，请核对既有运行状态");
        } catch (Exception e) {
            auditLogger.record(requestId, ownerDigest, "gateway.reconnect", "", threadId, "ALLOW", elapsedMs(startNs), "IO_ERR");
            throw new BusinessException(503, "DeerFlow 重订阅连接中断");
        }
    }

    public void cancelRun(String threadId, String upstreamRunId) {
        cancelRun(threadId, upstreamRunId, null);
    }

    public void cancelRun(String threadId, String upstreamRunId, Long omniOwnerId) {
        if (!properties.isEnabled() || isBlank(threadId) || isBlank(upstreamRunId)) return;
        try {
            HttpRequest req = internalRequestBuilder(baseUrl() + "/api/threads/" + enc(threadId) + "/runs/" + enc(upstreamRunId) + "/cancel", omniOwnerId)
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{}", StandardCharsets.UTF_8))
                    .build();
            httpClient.send(req, HttpResponse.BodyHandlers.discarding());
        } catch (Exception e) {
            log.warn("DeerFlow cancelRun failed: {}", e.getClass().getSimpleName());
        }
    }

    public String branchThread(String thread, String run, String title) {
        return branchThread(thread, run, title, null);
    }

    public String branchThread(String thread, String run, String title, Long omniOwnerId) {
        ensureEnabled();
        String path = baseUrl() + "/api/threads/" + enc(thread);
        try {
            List<String> ids = new ArrayList<>();
            long cursor = 1;
            while (true) {
                var request = internalRequestBuilder(path + "/runs/" + enc(run) + "/messages?limit=200&after_seq=" + cursor, omniOwnerId)
                        .timeout(Duration.ofSeconds(12)).GET().build();
                var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) throw new BusinessException(409, "无法读取该轮检查点");
                JsonNode page = objectMapper.readTree(response.body());
                long previous = cursor;
                for (JsonNode event : page.path("data")) {
                    cursor = Math.max(cursor, event.path("seq").asLong());
                    var msg = event.path("content");
                    if (!"llm.ai.response".equals(event.path("event_type").asText())
                            || !thread.equals(event.path("thread_id").asText())
                            || msg.path("additional_kwargs").path("hide_from_ui").asBoolean()) continue;
                    String id = msg.path("id").asText("");
                    if (!id.isBlank()) ids.add(id);
                }
                if (!page.path("has_more").asBoolean()) break;
                if (previous == cursor) throw new BusinessException(409, "无法定位分支节点");
            }
            if (ids.isEmpty()) throw new BusinessException(409, "此回复没有可用的分支检查点");
            var body = Map.of("message_id", ids.get(ids.size()-1), "message_ids", ids, "title", title);
            var req = internalRequestBuilder(path + "/branches", omniOwnerId).timeout(Duration.ofSeconds(25))
                    .header("Content-Type","application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body))).build();
            var res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() >= 400) {
                throw new BusinessException(res.statusCode() == 404 ? 404 : 409, formatBranchError(res.body()));
            }
            String child = objectMapper.readTree(res.body()).path("thread_id").asText("");
            if (child.isBlank() || child.equals(thread)) throw new BusinessException(502, "未获得独立分支");
            return child;
        } catch (BusinessException e) { throw e; }
        catch (Exception e) { throw new BusinessException(503, "分支服务暂不可用"); }
    }

    private String formatBranchError(String body) {
        String fallback = "当前节点无法创建分支，请选择已完成的回复";
        if (body == null || body.isBlank()) return fallback;
        try {
            JsonNode root = objectMapper.readTree(body);
            String detail = root.path("detail").asText("").trim();
            if (detail.isBlank()) detail = root.path("message").asText("").trim();
            if (detail.isBlank()) return fallback;
            String lower = detail.toLowerCase(Locale.ROOT);
            if (lower.contains("work in flight")) {
                return "当前会话仍有运行中的任务，请等待完成后再创建分支";
            }
            if (lower.contains("only available in the main conversation")) {
                return "仅支持在主会话中创建分支";
            }
            if (lower.contains("can no longer be branched from")) {
                return "该轮对话的检查点已失效（可能因历史摘要压缩或检查点清理），无法从此节点创建分支";
            }
            if (lower.contains("not found")) {
                return "原会话或目标检查点不存在，无法创建分支";
            }
            String safe = detail.length() > 160 ? detail.substring(0, 160) + "…" : detail;
            return "当前节点无法创建分支：" + safe;
        } catch (Exception ignored) {
            return fallback;
        }
    }

    public MemorySnapshot deleteMemoryFact(Long ownerId, String factId) {
        ensureEnabled();
        try {
            if (!factId.matches("[a-zA-Z0-9_-]{1,160}")) throw new BusinessException(400, "无效记忆编号");
            var req = internalRequestBuilder(baseUrl()+"/api/memory/facts/"+enc(factId)
                    +"?agent_name="+enc(properties.getAssistantId()), ownerId)
                    .timeout(Duration.ofSeconds(10)).DELETE().build();
            var res = httpClient.send(req,HttpResponse.BodyHandlers.discarding());
            if (res.statusCode() >= 400) throw new BusinessException(502,"无法删除此条记忆");
            return getMemory(ownerId);
        } catch (BusinessException e) { throw e; }
        catch (Exception e) { throw new BusinessException(503, "记忆服务暂不可用"); }
    }

    public MemorySnapshot getMemory() {
        return getMemory(null);
    }

    public MemorySnapshot getMemory(Long ownerId) {
        ensureEnabled();
        String agent = properties.getAssistantId();
        try {
            HttpRequest req = internalRequestBuilder(baseUrl() + "/api/memory?agent_name=" + enc(agent), ownerId)
                    .timeout(Duration.ofSeconds(10))
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 501) {
                return new MemorySnapshot(false, false, agent, List.of(), "当前 DeerFlow 部署未启用原生记忆接口");
            }
            if (resp.statusCode() >= 400) {
                throw new BusinessException(502, "读取记忆失败，状态码: " + resp.statusCode());
            }
            JsonNode root = objectMapper.readTree(resp.body());
            List<Map<String, Object>> facts = new ArrayList<>();
            JsonNode factsNode = root.path("facts");
            if (factsNode.isArray()) {
                for (JsonNode n : factsNode) {
                    Map<String, Object> item = objectMapper.convertValue(n, new TypeReference<>() {});
                    item.keySet().removeIf(DeerFlowSessionClient::isSensitiveKey);
                    facts.add(item);
                }
            }
            return new MemorySnapshot(true, true, agent, facts, null);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(503, "DeerFlow 记忆服务暂不可用");
        }
    }

    public MemorySnapshot updateMemoryFact(String factId, String content) {
        return updateMemoryFact(null, factId, content);
    }

    public MemorySnapshot updateMemoryFact(Long ownerId, String factId, String content) {
        ensureEnabled();
        String agent = properties.getAssistantId();
        try {
            String body = objectMapper.writeValueAsString(Map.of("content", content));
            HttpRequest req = internalRequestBuilder(baseUrl() + "/api/memory/facts/" + enc(factId) + "?agent_name=" + enc(agent), ownerId)
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .method("PATCH", HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 501) {
                return new MemorySnapshot(false, false, agent, List.of(), "当前 DeerFlow 部署不支持编辑记忆事实");
            }
            if (resp.statusCode() >= 400) {
                throw new BusinessException(502, "更新记忆事实失败，状态码: " + resp.statusCode());
            }
            return getMemory(ownerId);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(503, "DeerFlow 记忆服务暂不可用");
        }
    }

    public MemorySnapshot clearMemory() {
        return clearMemory(null);
    }

    public MemorySnapshot clearMemory(Long ownerId) {
        ensureEnabled();
        String agent = properties.getAssistantId();
        try {
            HttpRequest req = internalRequestBuilder(baseUrl() + "/api/memory?agent_name=" + enc(agent), ownerId)
                    .timeout(Duration.ofSeconds(10))
                    .DELETE()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 501) {
                return new MemorySnapshot(false, false, agent, List.of(), "当前 DeerFlow 部署不支持清空记忆");
            }
            if (resp.statusCode() >= 400) {
                throw new BusinessException(502, "清空记忆失败，状态码: " + resp.statusCode());
            }
            return getMemory(ownerId);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(503, "DeerFlow 记忆服务暂不可用");
        }
    }

    /**
     * 构造流式请求体（包级可见以便单元测试校验无凭据泄漏到 prompt）。
     */
    Map<String, Object> buildStreamPayload(
            String requestId,
            String modelId,
            String userText,
            Map<String, Object> pageContext,
            List<String> fileRefs,
            String omniToolToken
    ) {
        return buildStreamPayload(requestId, modelId, userText, pageContext, fileRefs, omniToolToken, List.of());
    }

    Map<String, Object> buildStreamPayload(String requestId, String modelId, String userText,
            Map<String,Object> pageContext, List<String> fileRefs, String omniToolToken, List<String> scopes) {
        Map<String, Object> configurable = new LinkedHashMap<>();
        if (pageContext != null) {
            for (String key : List.of("pageRef","tabId","revision","dirty","selection")) {
                if (pageContext.get(key)!=null) configurable.put("omni_"+key,pageContext.get(key));
            }
            Object routeKey = pageContext.get("routeKey");
            Object targetRef = pageContext.get("targetRef");
            if (routeKey != null) configurable.put("omni_context_kind", String.valueOf(routeKey));
            if (targetRef != null) configurable.put("omni_context_ref", String.valueOf(targetRef));
        }

        // DeerFlow context_headers.py 严格从 config.context.secrets 读取逐请求凭据并剥离出 prompt/checkpoint/trace
        Map<String, Object> secrets = new LinkedHashMap<>();
        secrets.put("omni_request_id", requestId);
        secrets.put("omni_tool_token", omniToolToken);
        // This is only the per-run discovery ceiling. Core still checks the signed token and current ACL.
        boolean internal = pageContext != null && pageContext.get("gisEvent") instanceof UUID;
        if (scopes != null && "data-governance".equals(properties.getAssistantId())) {
            String gis = scopes.stream().filter(name -> name.startsWith("sandbox_"))
                    .collect(java.util.stream.Collectors.joining(","));
            if (!gis.isEmpty()) secrets.put("omni_gis_scope", gis);
            if (internal) secrets.put("omni_gis_resume", "true");
        }

        Map<String, Object> config = new LinkedHashMap<>();
        config.put("configurable", configurable);
        config.put("context", Map.of("secrets", secrets));

        Map<String, Object> context = new LinkedHashMap<>();
        context.put("model_name", modelId);
        String agent = properties.getAssistantId();
        if (pageContext != null && Boolean.TRUE.equals(pageContext.get("withoutMemory"))) agent += "-private";
        context.put("agent_name", agent);
        if (properties.isSqlAnalystEnabled()) {
            context.put("subagent_enabled", true);
        }
        context.putAll(configurable);
        if (fileRefs != null && !fileRefs.isEmpty()) {
            context.put("file_refs", fileRefs);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("assistant_id", agent);
        // Only a server-created UUID (never a JSON string supplied by a client) denotes an internal turn.
        body.put("input", Map.of("messages", List.of(Map.of("role", internal ? "system" : "user", "content", userText))));
        body.put("config", config);
        body.put("context", context);
        body.put("stream_mode", List.of("messages-tuple", "values"));
        return body;
    }

    private void parseSseStream(BufferedReader reader,
                                Consumer<String> onUpstreamRunId,
                                Consumer<GatewayEvent> onEvent) throws Exception {
        String eventType = "message";
        StringBuilder data = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.isEmpty()) {
                if (data.length() > 0) {
                    String raw = data.toString();
                    if ("metadata".equals(eventType) && onUpstreamRunId != null) {
                        try {
                            JsonNode n = objectMapper.readTree(raw);
                            String rid = n.path("run_id").asText("");
                            if (!rid.isBlank()) onUpstreamRunId.accept(rid);
                        } catch (Exception ignored) {}
                    }
                    onEvent.accept(new GatewayEvent(eventType, raw));
                    data.setLength(0);
                }
                eventType = "message";
            } else if (line.startsWith("event:")) {
                eventType = line.substring(6).trim();
            } else if (line.startsWith("data:")) {
                if (data.length() > 0) data.append('\n');
                data.append(line.substring(5).trim());
            }
        }
        if (data.length() > 0) {
            onEvent.accept(new GatewayEvent(eventType, data.toString()));
        }
    }

    private HttpRequest.Builder internalRequestBuilder(String uri, Long omniOwnerId) {
        String intTok = properties.getGatewayInternalToken();
        if (intTok != null && !intTok.isBlank()) {
            String csrfToken = UUID.randomUUID().toString().replace("-", "");
            HttpRequest.Builder b = HttpRequest.newBuilder().uri(URI.create(uri))
                    .header("X-DeerFlow-Internal-Token", intTok.trim())
                    .header("X-CSRF-Token", csrfToken)
                    .header("Cookie", "csrf_token=" + csrfToken);
            String ownerUid = properties.getGatewayOwnerUserId();
            if (ownerUid == null || ownerUid.isBlank()) throw new com.datacollect.common.BusinessException(501, "尚未绑定 DeerFlow 主体用户");
            b.header("X-DeerFlow-Owner-User-Id", ownerUid.trim());
            if (omniOwnerId != null) {
                b.header("X-Omni-Owner-Id", String.valueOf(omniOwnerId));
            }
            return b;
        }
        return requestBuilder(uri);
    }

    private HttpRequest.Builder requestBuilder(String uri) {
        HttpRequest.Builder b = HttpRequest.newBuilder().uri(URI.create(uri));
        String token = properties.getGatewayAuthToken();
        if (token != null && !token.isBlank()) {
            String header = properties.getGatewayAuthHeader();
            String value = "Authorization".equalsIgnoreCase(header) && !token.startsWith("Bearer ")
                    ? "Bearer " + token : token;
            b.header(header, value);
        }
        return b;
    }

    private void ensureEnabled() {
        if (!properties.isEnabled()) {
            throw new BusinessException(503, "AI 助手功能当前未开启（OMNI_AI_ENABLED=false）");
        }
    }

    private String baseUrl() {
        return properties.getGatewayUrl().replaceAll("/+$", "");
    }

    private static Long extractOwnerId(Map<String, Object> metadata) {
        if (metadata == null) return null;
        Object raw = metadata.get("owner_id");
        if (raw instanceof Number n) return n.longValue();
        if (raw instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Long parseOwnerIdFromDigest(String ownerDigest) {
        if (ownerDigest == null || ownerDigest.isBlank()) return null;
        String trimmed = ownerDigest.trim();
        if (trimmed.startsWith("user:")) {
            trimmed = trimmed.substring(5).trim();
        }
        try {
            return Long.parseLong(trimmed);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static boolean isSensitiveKey(String key) {
        if (key == null) return false;
        String lower = key.toLowerCase(Locale.ROOT);
        return lower.contains("token") || lower.contains("secret") || lower.contains("password") || lower.contains("credential");
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static long elapsedMs(long startNs) {
        return (System.nanoTime() - startNs) / 1_000_000L;
    }
}
