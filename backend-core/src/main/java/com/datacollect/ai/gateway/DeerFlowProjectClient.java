package com.datacollect.ai.gateway;

import com.datacollect.ai.AiProperties;
import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/**
 * DeerFlow 原生项目、项目记忆/规则审核、文档架与回收站代理客户端。
 * 参考现有记忆隔离设计，OmniFusion 所有用户通过 internalRequestBuilder 映射至同一固定 DeerFlow 用户。
 */
@Service
public class DeerFlowProjectClient {
    private static final Logger log = LoggerFactory.getLogger(DeerFlowProjectClient.class);
    private static final String SAFE_ID_PATTERN = "[a-zA-Z0-9._-]{1,160}";

    public record BinaryPayload(byte[] bytes, String contentType, String contentDisposition) {}

    private final AiProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public DeerFlowProjectClient(AiProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    // ==================== 项目 CRUD & 配置 ====================

    public Map<String, Object> getConfig(Long ownerId) {
        ensureEnabled();
        return sendJson("GET", baseUrl() + "/api/projects/config", ownerId, null, Duration.ofSeconds(10));
    }

    public Map<String, Object> listProjects(Long ownerId, String status) {
        ensureEnabled();
        String uri = baseUrl() + "/api/projects";
        if (status != null && !status.isBlank()) {
            uri += "?status=" + enc(status.trim());
        }
        return sendJson("GET", uri, ownerId, null, Duration.ofSeconds(10));
    }

    public Map<String, Object> createProject(Long ownerId, Map<String, Object> body) {
        ensureEnabled();
        return sendJson("POST", baseUrl() + "/api/projects", ownerId, body, Duration.ofSeconds(15));
    }

    public Map<String, Object> getProject(Long ownerId, String projectId) {
        ensureEnabled();
        String pid = requireSafeId(projectId, "项目编号");
        return sendJson("GET", baseUrl() + "/api/projects/" + enc(pid), ownerId, null, Duration.ofSeconds(10));
    }

    public Map<String, Object> patchProject(Long ownerId, String projectId, Map<String, Object> body) {
        ensureEnabled();
        String pid = requireSafeId(projectId, "项目编号");
        return sendJson("PATCH", baseUrl() + "/api/projects/" + enc(pid), ownerId, body, Duration.ofSeconds(15));
    }

    public Map<String, Object> archiveProject(Long ownerId, String projectId) {
        ensureEnabled();
        String pid = requireSafeId(projectId, "项目编号");
        return sendJson("POST", baseUrl() + "/api/projects/" + enc(pid) + "/archive", ownerId, Map.of(), Duration.ofSeconds(15));
    }

    public Map<String, Object> restoreProject(Long ownerId, String projectId) {
        ensureEnabled();
        String pid = requireSafeId(projectId, "项目编号");
        return sendJson("POST", baseUrl() + "/api/projects/" + enc(pid) + "/restore", ownerId, Map.of(), Duration.ofSeconds(15));
    }

    public void deleteProject(Long ownerId, String projectId) {
        ensureEnabled();
        String pid = requireSafeId(projectId, "项目编号");
        sendNoContent("DELETE", baseUrl() + "/api/projects/" + enc(pid), ownerId, null, Duration.ofSeconds(20));
    }

    // ==================== 项目记忆与规则变更审核 ====================

    public Map<String, Object> getProjectMemory(Long ownerId, String projectId, Integer rulesLimit, Integer rulesOffset) {
        ensureEnabled();
        String pid = requireSafeId(projectId, "项目编号");
        StringBuilder uri = new StringBuilder(baseUrl()).append("/api/projects/").append(enc(pid)).append("/memory");
        List<String> qp = new ArrayList<>();
        if (rulesLimit != null) qp.add("rules_limit=" + Math.max(1, Math.min(100, rulesLimit)));
        if (rulesOffset != null) qp.add("rules_offset=" + Math.max(0, rulesOffset));
        if (!qp.isEmpty()) uri.append('?').append(String.join("&", qp));
        return sendJson("GET", uri.toString(), ownerId, null, Duration.ofSeconds(15));
    }

    public Map<String, Object> patchProjectMemory(Long ownerId, String projectId, boolean enabled) {
        ensureEnabled();
        String pid = requireSafeId(projectId, "项目编号");
        return sendJson("PATCH", baseUrl() + "/api/projects/" + enc(pid) + "/memory",
                ownerId, Map.of("enabled", enabled), Duration.ofSeconds(15));
    }

    public Map<String, Object> deleteProjectMemoryFact(Long ownerId, String projectId, String factId) {
        ensureEnabled();
        String pid = requireSafeId(projectId, "项目编号");
        String fid = requireSafeId(factId, "记忆编号");
        return sendJson("DELETE", baseUrl() + "/api/projects/" + enc(pid) + "/memory/" + enc(fid),
                ownerId, null, Duration.ofSeconds(15));
    }

    public Map<String, Object> promoteProjectMemoryFact(Long ownerId, String projectId, String factId, String expectedInstructions) {
        ensureEnabled();
        String pid = requireSafeId(projectId, "项目编号");
        String fid = requireSafeId(factId, "记忆编号");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("expected_instructions", expectedInstructions == null ? "" : expectedInstructions);
        return sendJson("POST", baseUrl() + "/api/projects/" + enc(pid) + "/memory/" + enc(fid) + "/promote",
                ownerId, payload, Duration.ofSeconds(15));
    }

    public Map<String, Object> updateProjectRuleLifecycle(Long ownerId, String projectId, String factId, Map<String, Object> body) {
        ensureEnabled();
        String pid = requireSafeId(projectId, "项目编号");
        String fid = requireSafeId(factId, "规则编号");
        return sendJson("PUT", baseUrl() + "/api/projects/" + enc(pid) + "/memory/" + enc(fid) + "/lifecycle",
                ownerId, body, Duration.ofSeconds(15));
    }

    public void ignoreProjectRuleProposal(Long ownerId, String projectId, String proposalId) {
        ensureEnabled();
        String pid = requireSafeId(projectId, "项目编号");
        String propId = requireSafeId(proposalId, "建议编号");
        sendNoContent("DELETE", baseUrl() + "/api/projects/" + enc(pid) + "/memory/rule-proposals/" + enc(propId),
                ownerId, null, Duration.ofSeconds(15));
    }

    // ==================== 项目文档架与会话文件 ====================

    public Map<String, Object> listDocuments(Long ownerId, String projectId, int limit, int offset) {
        ensureEnabled();
        String pid = requireSafeId(projectId, "项目编号");
        String uri = baseUrl() + "/api/projects/" + enc(pid) + "/documents?limit="
                + Math.max(1, Math.min(200, limit)) + "&offset=" + Math.max(0, offset);
        return sendJson("GET", uri, ownerId, null, Duration.ofSeconds(15));
    }

    public Map<String, Object> uploadDocument(
            Long ownerId,
            String projectId,
            String filename,
            String contentType,
            byte[] bytes,
            String explicitName
    ) {
        ensureEnabled();
        String pid = requireSafeId(projectId, "项目编号");
        String safeFileName = (filename == null || filename.isBlank()) ? "document.bin" : filename.replace("\"", "_");
        String safeMime = (contentType == null || contentType.isBlank()) ? "application/octet-stream" : contentType;
        String boundary = "----OmniProjectBoundary" + UUID.randomUUID().toString().replace("-", "");

        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            if (explicitName != null && !explicitName.isBlank()) {
                baos.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
                baos.write("Content-Disposition: form-data; name=\"name\"\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                baos.write(explicitName.trim().getBytes(StandardCharsets.UTF_8));
                baos.write("\r\n".getBytes(StandardCharsets.UTF_8));
            }
            baos.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            baos.write(("Content-Disposition: form-data; name=\"file\"; filename=\"" + safeFileName + "\"\r\n").getBytes(StandardCharsets.UTF_8));
            baos.write(("Content-Type: " + safeMime + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            baos.write(bytes);
            baos.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

            HttpRequest req = internalRequestBuilder(baseUrl() + "/api/projects/" + enc(pid) + "/documents", ownerId)
                    .timeout(Duration.ofSeconds(90))
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(baos.toByteArray()))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 400) {
                throw mapUpstreamError(resp.statusCode(), resp.body(), "上传项目文档失败");
            }
            return parseObjectBody(resp.body());
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.warn("DeerFlow uploadDocument failed: {}", e.getClass().getSimpleName());
            throw new BusinessException(503, "DeerFlow 文档服务暂不可用");
        }
    }

    public Map<String, Object> saveDocumentFromThread(Long ownerId, String projectId, Map<String, Object> body) {
        ensureEnabled();
        String pid = requireSafeId(projectId, "项目编号");
        return sendJson("POST", baseUrl() + "/api/projects/" + enc(pid) + "/documents/from-thread",
                ownerId, body, Duration.ofSeconds(30));
    }

    public Map<String, Object> attachDocumentToThread(Long ownerId, String projectId, String documentId, String threadId) {
        ensureEnabled();
        String pid = requireSafeId(projectId, "项目编号");
        String did = requireSafeId(documentId, "文档编号");
        String tid = requireSafeId(threadId, "会话线程编号");
        return sendJson("POST", baseUrl() + "/api/projects/" + enc(pid) + "/documents/" + enc(did) + "/attach-to-thread/" + enc(tid),
                ownerId, Map.of(), Duration.ofSeconds(30));
    }

    public BinaryPayload downloadDocumentContent(Long ownerId, String projectId, String documentId, boolean download) {
        ensureEnabled();
        String pid = requireSafeId(projectId, "项目编号");
        String did = requireSafeId(documentId, "文档编号");
        String uri = baseUrl() + "/api/projects/" + enc(pid) + "/documents/" + enc(did) + "/content?download=" + download;
        try {
            HttpRequest req = internalRequestBuilder(uri, ownerId)
                    .timeout(Duration.ofSeconds(60))
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() >= 400) {
                String body = new String(resp.body(), StandardCharsets.UTF_8);
                throw mapUpstreamError(resp.statusCode(), body, "读取项目文档内容失败");
            }
            String contentType = resp.headers().firstValue("content-type").orElse("application/octet-stream");
            String disposition = resp.headers().firstValue("content-disposition").orElse("inline");
            return new BinaryPayload(resp.body(), contentType, disposition);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.warn("DeerFlow downloadDocumentContent failed: {}", e.getClass().getSimpleName());
            throw new BusinessException(503, "DeerFlow 文档服务暂不可用");
        }
    }

    public void deleteDocument(Long ownerId, String projectId, String documentId) {
        ensureEnabled();
        String pid = requireSafeId(projectId, "项目编号");
        String did = requireSafeId(documentId, "文档编号");
        sendNoContent("DELETE", baseUrl() + "/api/projects/" + enc(pid) + "/documents/" + enc(did),
                ownerId, null, Duration.ofSeconds(15));
    }

    public Map<String, Object> listThreadFiles(Long ownerId, String projectId, int offset, int threadLimit, int fileLimit) {
        ensureEnabled();
        String pid = requireSafeId(projectId, "项目编号");
        String uri = baseUrl() + "/api/projects/" + enc(pid) + "/thread-files?offset=" + Math.max(0, offset)
                + "&thread_limit=" + Math.max(1, Math.min(50, threadLimit))
                + "&file_limit=" + Math.max(1, Math.min(200, fileLimit));
        return sendJson("GET", uri, ownerId, null, Duration.ofSeconds(15));
    }

    // ==================== 回收站 ====================

    public Map<String, Object> listTrashDocuments(Long ownerId, int limit, int offset) {
        ensureEnabled();
        String uri = baseUrl() + "/api/trash/documents?limit="
                + Math.max(1, Math.min(1000, limit)) + "&offset=" + Math.max(0, offset);
        return sendJson("GET", uri, ownerId, null, Duration.ofSeconds(15));
    }

    public Map<String, Object> restoreTrashDocument(Long ownerId, String documentId, String targetProjectId) {
        ensureEnabled();
        String did = requireSafeId(documentId, "文档编号");
        Map<String, Object> body = new LinkedHashMap<>();
        if (targetProjectId != null && !targetProjectId.isBlank()) {
            body.put("project_id", requireSafeId(targetProjectId, "目标项目编号"));
        }
        return sendJson("POST", baseUrl() + "/api/trash/documents/" + enc(did) + "/restore",
                ownerId, body, Duration.ofSeconds(20));
    }

    public void purgeTrashDocument(Long ownerId, String documentId) {
        ensureEnabled();
        String did = requireSafeId(documentId, "文档编号");
        sendNoContent("POST", baseUrl() + "/api/trash/documents/" + enc(did) + "/purge",
                ownerId, Map.of(), Duration.ofSeconds(20));
    }

    public Map<String, Object> purgeAllTrash(Long ownerId) {
        ensureEnabled();
        return sendJson("POST", baseUrl() + "/api/trash/purge", ownerId, Map.of(), Duration.ofSeconds(30));
    }

    // ==================== 内部 HTTP 工具 ====================

    private Map<String, Object> sendJson(String method, String uri, Long ownerId, Object body, Duration timeout) {
        try {
            HttpRequest.Builder b = internalRequestBuilder(uri, ownerId).timeout(timeout);
            if (body != null) {
                String json = objectMapper.writeValueAsString(body);
                b.header("Content-Type", "application/json");
                b.method(method, HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
            } else if ("POST".equals(method) || "PATCH".equals(method) || "PUT".equals(method)) {
                b.method(method, HttpRequest.BodyPublishers.noBody());
            } else {
                b.method(method, HttpRequest.BodyPublishers.noBody());
            }
            HttpResponse<String> resp = httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 400) {
                throw mapUpstreamError(resp.statusCode(), resp.body(), "DeerFlow 项目接口调用失败");
            }
            return parseObjectBody(resp.body());
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.warn("DeerFlow project request {} {} failed: {}", method, uri, e.getClass().getSimpleName());
            throw new BusinessException(503, "DeerFlow 项目服务暂不可用");
        }
    }

    private void sendNoContent(String method, String uri, Long ownerId, Object body, Duration timeout) {
        try {
            HttpRequest.Builder b = internalRequestBuilder(uri, ownerId).timeout(timeout);
            if (body != null) {
                String json = objectMapper.writeValueAsString(body);
                b.header("Content-Type", "application/json");
                b.method(method, HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
            } else {
                b.method(method, HttpRequest.BodyPublishers.noBody());
            }
            HttpResponse<String> resp = httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 400) {
                throw mapUpstreamError(resp.statusCode(), resp.body(), "DeerFlow 项目操作失败");
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.warn("DeerFlow project request {} {} failed: {}", method, uri, e.getClass().getSimpleName());
            throw new BusinessException(503, "DeerFlow 项目服务暂不可用");
        }
    }

    private Map<String, Object> parseObjectBody(String raw) throws Exception {
        if (raw == null || raw.isBlank()) {
            return new LinkedHashMap<>();
        }
        return objectMapper.readValue(raw, new TypeReference<>() {});
    }

    private BusinessException mapUpstreamError(int status, String body, String fallback) {
        String detail = extractDetail(body);
        int code = (status >= 400 && status < 500) ? status : 502;
        if (status == 501) code = 501;
        String msg = (detail != null && !detail.isBlank()) ? detail : (fallback + "，状态码: " + status);
        return new BusinessException(code, msg);
    }

    private String extractDetail(String body) {
        if (body == null || body.isBlank()) return null;
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode detail = root.path("detail");
            if (detail.isTextual()) return detail.asText();
            if (detail.isObject() || detail.isArray()) return detail.toString();
            JsonNode msg = root.path("message");
            if (msg.isTextual()) return msg.asText();
        } catch (Exception ignored) {
        }
        return null;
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
            if (ownerUid == null || ownerUid.isBlank()) {
                throw new BusinessException(501, "尚未绑定 DeerFlow 主体用户");
            }
            b.header("X-DeerFlow-Owner-User-Id", ownerUid.trim());
            if (omniOwnerId != null) {
                b.header("X-Omni-Owner-Id", String.valueOf(omniOwnerId));
            }
            return b;
        }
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

    static String requireSafeId(String raw, String label) {
        if (raw == null || !raw.trim().matches(SAFE_ID_PATTERN)) {
            throw new BusinessException(400, "无效的" + label);
        }
        return raw.trim();
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
