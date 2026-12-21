package com.datacollect.ai;

import com.datacollect.ai.gateway.DeerFlowSessionClient;
import com.datacollect.governance.mcp.GovernanceMcpController;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实同机联调验收测试（已适配新版 /mcp/governance、etl_list_operators 与 DeerFlowSessionClient）。
 * 仅在显式设置 RUN_AI_LIVE_IT=true 时执行，普通离线单元测试自动跳过。
 */
@EnabledIfEnvironmentVariable(named = "RUN_AI_LIVE_IT", matches = "true")
class AiGatewayLiveIntegrationTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private String env(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? fallback : v.trim();
    }

    @Test
    void mcpEndpointDiscovers197ToolsAndRejectsUnboundRun() throws Exception {
        String coreUrl = env("IT_CORE_URL", "http://192.168.0.16:18081");
        String secret = env("OMNI_AI_SERVICE_SECRET", "");
        String discovery = env("OMNI_AI_DISCOVERY_TOKEN", "");
        assertFalse(secret.isBlank(), "OMNI_AI_SERVICE_SECRET must be set for live IT");
        assertFalse(discovery.isBlank(), "OMNI_AI_DISCOVERY_TOKEN must be set for live IT");

        AiProperties props = new AiProperties();
        props.setEnabled(true);
        props.setServiceSecret(secret);
        props.setDiscoveryToken(discovery);
        AiServiceTokenManager tokenManager = new AiServiceTokenManager(props, objectMapper);

        // 1. Discovery lists all 197 bound tools
        HttpResponse<String> listResp = postMcp(coreUrl, null, null, discovery,
                Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/list", "params", Map.of()));
        assertEquals(200, listResp.statusCode());
        JsonNode tools = objectMapper.readTree(listResp.body()).path("result").path("tools");
        assertEquals(197, tools.size(), "Expected 197 bound governance MCP tools");

        // 2. Call etl_list_operators via X-AI-Service-Token
        String reqId = "live-it-" + System.currentTimeMillis();
        String tok = tokenManager.issueToken(reqId, "user:1", "GLOBAL", "assistant", List.of("etl_list_operators"));
        HttpResponse<String> callResp = postMcp(coreUrl, tok, reqId, null,
                Map.of("jsonrpc", "2.0", "id", 2, "method", "tools/call",
                        "params", Map.of("name", "etl_list_operators", "arguments", Map.of())));
        assertEquals(200, callResp.statusCode());
        JsonNode result = objectMapper.readTree(callResp.body()).path("result");
        assertTrue(result.path("isError").asBoolean(false), "unbound request must be denied");
        assertEquals("denied",result.path("structuredContent").path("status").asText());
    }

    @Test
    void mcpRejectsMissingExpiredDiscoveryOnCallAndUnauthorizedTools() throws Exception {
        String coreUrl = env("IT_CORE_URL", "http://192.168.0.16:18081");
        String secret = env("OMNI_AI_SERVICE_SECRET", "");
        assertFalse(secret.isBlank(), "OMNI_AI_SERVICE_SECRET must be set for live IT");

        AiProperties props = new AiProperties();
        props.setEnabled(true);
        props.setServiceSecret(secret);
        AiServiceTokenManager tokenManager = new AiServiceTokenManager(props, objectMapper);

        // No credentials -> 401
        assertEquals(401, postMcp(coreUrl, null, "it-notok", null,
                Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/list")).statusCode());

        // Expired token -> 401
        AiServiceTokenManager past = new AiServiceTokenManager(
                props, objectMapper, Clock.fixed(Instant.now().minusSeconds(300), ZoneOffset.UTC));
        String expTok = past.issueTokenWithTtl("it-exp", "user:1", "GLOBAL", "assistant", List.of("etl_list_operators"), 5);
        assertEquals(401, postMcp(coreUrl, expTok, "it-exp", null,
                Map.of("jsonrpc", "2.0", "id", 2, "method", "tools/list")).statusCode());

        // Discovery token cannot execute tools/call -> 401
        String discovery = env("OMNI_AI_DISCOVERY_TOKEN", secret);
        assertEquals(401, postMcp(coreUrl, null, null, discovery,
                Map.of("jsonrpc", "2.0", "id", 3, "method", "tools/call",
                        "params", Map.of("name", "etl_list_operators", "arguments", Map.of()))).statusCode());

        // Unauthorized tool -> isError=true
        String limited = tokenManager.issueToken("it-lim", "user:1", "GLOBAL", "assistant", List.of("etl_list_operators"));
        HttpResponse<String> deniedResp = postMcp(coreUrl, limited, "it-lim", null,
                Map.of("jsonrpc", "2.0", "id", 4, "method", "tools/call",
                        "params", Map.of("name", "datasource_delete", "arguments", Map.of("id", 1))));
        assertEquals(200, deniedResp.statusCode());
        assertTrue(objectMapper.readTree(deniedResp.body()).path("result").path("isError").asBoolean(false));
    }

    @Test
    void deerFlowSessionClientReadsNativeMemoryAndStreamsSingleTurn() {
        String gwUrl = env("IT_GATEWAY_URL", "http://192.168.0.16:8001");
        String secret = env("OMNI_AI_SERVICE_SECRET", "");
        String internalTok = env("DF_INTERNAL_TOKEN", "");
        String ownerUser = env("DF_OWNER_USER_ID", "");
        assertFalse(secret.isBlank());
        assertFalse(internalTok.isBlank());

        AiProperties props = new AiProperties();
        props.setEnabled(true);
        props.setGatewayUrl(gwUrl);
        props.setServiceSecret(secret);
        props.setGatewayInternalToken(internalTok);
        props.setGatewayOwnerUserId(ownerUser);
        props.setAssistantId("data-governance");
        props.setAllowedModel("omnifusion");
        props.setAllowedModels(List.of("omnifusion"));

        DeerFlowSessionClient client = new DeerFlowSessionClient(
                props, new AiServiceTokenManager(props, objectMapper), new AiAuditLogger(), objectMapper);
        DeerFlowSessionClient.MemorySnapshot snap = client.getMemory();
        assertTrue(snap.supported(), "DeerFlow native memory API should be reachable");
        assertEquals("data-governance", snap.agentName());

        // Real single-turn streaming call via DeerFlow Gateway
        String gwToken = env("OMNI_AI_GATEWAY_AUTH_TOKEN", "");
        if (!gwToken.isBlank()) {
            props.setGatewayAuthToken(gwToken);
            String threadId = client.createThread("it-live-" + UUID.randomUUID(), Map.of("owner_id", 1L));
            try {
                List<String> events = new ArrayList<>();
                client.streamRun(
                        threadId,
                        "it-run-" + System.currentTimeMillis(),
                        "user:1",
                        "omnifusion",
                        "请简短回复：收到",
                        Map.of(),
                        List.of(),
                        List.of("etl_list_operators"),
                        id -> {},
                        evt -> events.add(evt.eventType())
                );
                assertFalse(events.isEmpty(), "Expected live streaming events from DeerFlow Gateway");
            } finally {
                client.deleteThread(threadId);
            }
        }
    }

    private HttpResponse<String> postMcp(String coreUrl, String serviceToken, String reqId, String discoveryToken, Map<String, Object> body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(coreUrl + "/mcp/governance"))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream");
        if (serviceToken != null) b.header("X-AI-Service-Token", serviceToken);
        if (reqId != null) b.header("X-AI-Request-Id", reqId);
        if (discoveryToken != null) b.header("X-AI-Discovery-Token", discoveryToken);
        return httpClient.send(
                b.POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body), StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
        );
    }
}
