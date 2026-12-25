package com.datacollect.governance.mcp;

import com.datacollect.ai.AiAuditLogger;
import com.datacollect.ai.AiProperties;
import com.datacollect.ai.AiServiceTokenManager;
import com.datacollect.ai.execution.OperationLedger;
import com.datacollect.etl.OperatorRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class GovernanceMcpControllerTest {

    private ObjectMapper mapper;
    private AiProperties props;
    private AiServiceTokenManager tokenManager;
    private ToolRegistry registry;
    private OperationLedger operationLedger;
    private GovernanceMcpController controller;
    private OperatorRegistry operatorRegistry;

    @BeforeEach
    void setUp() {
        mapper = new ObjectMapper();
        props = new AiProperties();
        props.setEnabled(true);
        props.setServiceSecret("test-secret-key-for-mcp-guard-2026");
        props.setDiscoveryToken("test-discovery-token-separate-2026");
        tokenManager = new AiServiceTokenManager(props, mapper);
        AiAuditLogger auditLogger = new AiAuditLogger();
        registry = new ToolRegistry(mapper);
        registry.loadCatalog();
        operatorRegistry = new OperatorRegistry();
        registry.registerHandler("etl_list_operators", (ctx, args) -> Map.of(
                "count", operatorRegistry.listAll().size(),
                "operators", operatorRegistry.listAll().stream().map(o -> Map.of(
                        "operatorKey", o.operatorKey(),
                        "category", o.category(),
                        "name", o.name()
                )).toList()
        ));
        operationLedger = mock(OperationLedger.class);
        when(operationLedger.computeShortDigest(any())).thenReturn("abc123");
        when(operationLedger.claim(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> new OperationLedger.ClaimResult(UUID.randomUUID(), true, "pending", "{}"));
        RunAccess access = mock(RunAccess.class);
        when(access.permits(any(), any())).thenReturn(true);
        controller = new GovernanceMcpController(
                registry,
                new ToolGuard(access, props, tokenManager, auditLogger),
                new ResultProjector(),
                auditLogger,
                operationLedger,
                mapper, new com.datacollect.ai.interaction.DraftService()
        );
    }

    @Test
    void loadsFullCatalogOf207Tools() {
        assertEquals(207, registry.allDefinitions().size());
        assertTrue(registry.allDefinitions().stream().noneMatch(tool ->
                tool.name().startsWith("bi_") || tool.name().startsWith("automation_")));
    }

    @Test
    void negotiatesAndListsOnlyAuthorizedBoundTools() {
        String token = tokenManager.issueToken("req-1", "user:1", "global", "", List.of("etl_list_operators", "datasource_list"));

        ResponseEntity<Map<String, Object>> initResp = controller.handleRpc(token, "req-1", null,
                Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize"));
        assertEquals(200, initResp.getStatusCode().value());

        @SuppressWarnings("unchecked")
        Map<String, Object> initRes = (Map<String, Object>) initResp.getBody().get("result");
        assertEquals(GovernanceMcpController.PROTOCOL_VERSION, initRes.get("protocolVersion"));

        ResponseEntity<Map<String, Object>> listResp = controller.handleRpc(token, "req-1", null,
                Map.of("jsonrpc", "2.0", "id", 2, "method", "tools/list"));
        @SuppressWarnings("unchecked")
        Map<String, Object> listRes = (Map<String, Object>) listResp.getBody().get("result");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tools = (List<Map<String, Object>>) listRes.get("tools");
        assertEquals(1, tools.size());
        assertEquals("etl_list_operators", tools.get(0).get("name"));
    }

    @Test
    void invokesAuthorizedProbeToolAndMatchesOperatorRegistry() {
        String token = tokenManager.issueToken("req-op", "user:1", "global", "", List.of("etl_list_operators"));
        ResponseEntity<Map<String, Object>> resp = controller.handleRpc(token, "req-op", null,
                Map.of("jsonrpc", "2.0", "id", 3, "method", "tools/call",
                        "params", Map.of("name", "etl_list_operators", "arguments", Map.of())));
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) resp.getBody().get("result");
        assertEquals(false, result.get("isError"));
        @SuppressWarnings("unchecked")
        Map<String, Object> envelope = (Map<String, Object>) result.get("structuredContent");
        assertEquals("ok", envelope.get("status"));
        assertEquals("req-op", envelope.get("requestId"));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) envelope.get("data");
        assertEquals(operatorRegistry.listAll().size(), data.get("count"));
    }

    @Test
    void rejectsUnauthorizedMissingExpiredMismatchedAndEmptyScopes() {
        // Missing token
        assertEquals(401, controller.handleRpc(null, "req-x", null, Map.of("id", 1, "method", "tools/list")).getStatusCode().value());

        // Expired token
        String expired = tokenManager.issueTokenWithTtl("req-exp", "user:1", "global", "", List.of("etl_list_operators"), -10);
        assertEquals(401, controller.handleRpc(expired, "req-exp", null, Map.of("id", 1, "method", "tools/list")).getStatusCode().value());

        // Mismatched requestId
        String valid = tokenManager.issueToken("req-a", "user:1", "global", "", List.of("etl_list_operators"));
        assertEquals(401, controller.handleRpc(valid, "req-b", null, Map.of("id", 1, "method", "tools/list")).getStatusCode().value());

        // Empty tool scope must be denied (never fallback to global list)
        String emptyScope = tokenManager.issueToken("req-empty", "user:1", "global", "", List.of());
        assertEquals(403, controller.handleRpc(emptyScope, "req-empty", null, Map.of("id", 1, "method", "tools/list")).getStatusCode().value());

        // Discovery token (separate from serviceSecret) allows tools/list, DENIED on tools/call
        assertEquals(200, controller.handleRpc(null, null, props.getDiscoveryToken(), Map.of("id", 10, "method", "tools/list")).getStatusCode().value());
        assertEquals(401, controller.handleRpc(null, null, props.getDiscoveryToken(),
                Map.of("id", 11, "method", "tools/call", "params", Map.of("name", "etl_list_operators", "arguments", Map.of()))).getStatusCode().value());
        // Master serviceSecret must NEVER be accepted as X-AI-Discovery-Token
        assertEquals(401, controller.handleRpc(null, null, props.getServiceSecret(), Map.of("id", 12, "method", "tools/list")).getStatusCode().value());

        // Wrong audience must be rejected (401)
        String wrongAud = tokenManager.issueTokenWithTtl("req-aud", "user:1", "global", "", List.of("etl_list_operators"), 60, "wrong-audience");
        assertEquals(401, controller.handleRpc(wrongAud, "req-aud", null, Map.of("id", 13, "method", "tools/list")).getStatusCode().value());

        // Missing ownerId in sessionDigest must be rejected (401)
        String noOwner = tokenManager.issueToken("req-no-owner", "anonymous", "global", "", List.of("etl_list_operators"));
        assertEquals(401, controller.handleRpc(noOwner, "req-no-owner", null, Map.of("id", 14, "method", "tools/list")).getStatusCode().value());

        // DELETE /mcp/governance closes session for authenticated caller and rejects unauthenticated
        assertEquals(204, controller.closeSession(valid, "req-a", null, "sess-1").getStatusCode().value());
        assertEquals(401, controller.closeSession(null, null, null, null).getStatusCode().value());

        // Hidden / unauthorized tool direct call
        ResponseEntity<Map<String, Object>> hidden = controller.handleRpc(valid, "req-a", null,
                Map.of("id", 4, "method", "tools/call", "params", Map.of("name", "datasource_delete", "arguments", Map.of("id", 1))));
        @SuppressWarnings("unchecked")
        Map<String, Object> hiddenRes = (Map<String, Object>) hidden.getBody().get("result");
        assertEquals(true, hiddenRes.get("isError"));
    }

    @Test
    void replaysCompletedWriteOperationWithoutReexecutingHandler() {
        int[] calls = {0};
        registry.registerHandler("portal_delete_tag", (ctx, args) -> {
            calls[0]++;
            return Map.of("id", args.get("id"), "deleted", true);
        });
        UUID opId = UUID.randomUUID();
        String cachedJson = "{\"requestId\":\"req-w1\",\"status\":\"ok\",\"data\":{\"id\":9,\"deleted\":true},\"operationId\":\"" + opId + "\"}";
        when(operationLedger.claim(eq(1L), isNull(), isNull(), eq("null:portal_delete_tag:abc123"), eq("portal_delete_tag"), eq("id:9"), any(), isNull()))
                .thenReturn(new OperationLedger.ClaimResult(opId, false, "succeeded", cachedJson));

        String token = tokenManager.issueToken("req-w1", "user:1", "global", "", List.of("portal_delete_tag"));
        ResponseEntity<Map<String, Object>> resp = controller.handleRpc(token, "req-w1", null,
                Map.of("jsonrpc", "2.0", "id", 20, "method", "tools/call",
                        "params", Map.of("name", "portal_delete_tag", "arguments", Map.of("id", 9))));
        @SuppressWarnings("unchecked")
        Map<String, Object> res = (Map<String, Object>) resp.getBody().get("result");
        @SuppressWarnings("unchecked")
        Map<String, Object> sc = (Map<String, Object>) res.get("structuredContent");
        assertEquals(0, calls[0], "cached succeeded operation must not re-execute handler");
        assertEquals(opId.toString(), sc.get("operationId"));
        assertEquals("ok", sc.get("status"));
    }

    @Test
    void blocksPendingOrUnknownDuplicateWriteWithoutReexecutingHandler() {
        int[] calls = {0};
        registry.registerHandler("portal_delete_tag", (ctx, args) -> {
            calls[0]++;
            return Map.of("id", args.get("id"), "deleted", true);
        });
        UUID opId = UUID.randomUUID();
        when(operationLedger.claim(eq(1L), isNull(), isNull(), eq("null:portal_delete_tag:abc123"), eq("portal_delete_tag"), eq("id:5"), any(), isNull()))
                .thenReturn(new OperationLedger.ClaimResult(opId, false, "unknown", "{}"));

        String token = tokenManager.issueToken("req-u1", "user:1", "global", "", List.of("portal_delete_tag"));
        ResponseEntity<Map<String, Object>> resp = controller.handleRpc(token, "req-u1", null,
                Map.of("jsonrpc", "2.0", "id", 21, "method", "tools/call",
                        "params", Map.of("name", "portal_delete_tag", "arguments", Map.of("id", 5), "_meta", Map.of("actionKey", "dup-unknown"))));
        @SuppressWarnings("unchecked")
        Map<String, Object> res = (Map<String, Object>) resp.getBody().get("result");
        @SuppressWarnings("unchecked")
        Map<String, Object> sc = (Map<String, Object>) res.get("structuredContent");
        assertEquals(0, calls[0], "unknown duplicate operation must NEVER re-execute handler");
        assertEquals(true, res.get("isError"));
        assertEquals("unknown", sc.get("status"));
    }

    @Test
    void preservesPageErrorStatusAndAcceptedEnvelope() {
        registry.registerHandler("ui_navigate", (ctx, args) ->
                Map.of("status", "offline", "pageRef", "", "message", "目标页面未连接"));
        registry.registerHandler("realtime_start", (ctx, args) ->
                Map.of("status", "accepted", "data", Map.of("jobId", 18, "instanceRef", "stream:18")));

        String token = tokenManager.issueToken("req-p1", "user:1", "global", "", List.of("ui_navigate", "realtime_start"));
        ResponseEntity<Map<String, Object>> navResp = controller.handleRpc(token, "req-p1", null,
                Map.of("jsonrpc", "2.0", "id", 22, "method", "tools/call",
                        "params", Map.of("name", "ui_navigate", "arguments", Map.of("routeKey", "etl.canvas"))));
        @SuppressWarnings("unchecked")
        Map<String, Object> navRes = (Map<String, Object>) navResp.getBody().get("result");
        @SuppressWarnings("unchecked")
        Map<String, Object> navSc = (Map<String, Object>) navRes.get("structuredContent");
        assertEquals(true, navRes.get("isError"));
        assertEquals("offline", navSc.get("status"));

        ResponseEntity<Map<String, Object>> rtResp = controller.handleRpc(token, "req-p1", null,
                Map.of("jsonrpc", "2.0", "id", 23, "method", "tools/call",
                        "params", Map.of("name", "realtime_start", "arguments", Map.of("id", 18))));
        @SuppressWarnings("unchecked")
        Map<String, Object> rtRes = (Map<String, Object>) rtResp.getBody().get("result");
        @SuppressWarnings("unchecked")
        Map<String, Object> rtSc = (Map<String, Object>) rtRes.get("structuredContent");
        assertEquals(false, rtRes.get("isError"));
        assertEquals("accepted", rtSc.get("status"));
        assertEquals("stream:18", ((Map<?, ?>) rtSc.get("data")).get("instanceRef"));
    }

    @Test void validateArrayItemsAndLengths() {
        var def=registry.findDefinition("plan_create").orElseThrow();
        assertFalse(registry.validateArguments(def,Map.of("goal","","steps",List.of())).isEmpty());
        assertFalse(registry.validateArguments(def,Map.of("goal","x","steps",List.of("wrong"))).isEmpty());
        assertFalse(registry.validateArguments(def,Map.of("goal","x","steps",java.util.Collections.nCopies(201,Map.of()))).isEmpty());
        assertTrue(registry.validateArguments(def,Map.of("goal","x","steps",List.of(Map.of()))).isEmpty());
    }

    @Test void failedPageAckIsNeverReportedAsSuccess() {
        registry.registerHandler("ui_focus_node",(ctx,args)->Map.of("status","failed","message","missing node"));
        String token=tokenManager.issueToken("req-focus","user:1","global","",List.of("ui_focus_node"));
        var response=controller.handleRpc(token,"req-focus",null,Map.of("id",22,"method","tools/call",
                "params",Map.of("name","ui_focus_node","arguments",Map.of("pageRef","p","nodeId","missing"))));
        var result=(Map<?,?>)response.getBody().get("result");
        assertEquals(true,result.get("isError"));
        assertEquals("failed",((Map<?,?>)result.get("structuredContent")).get("status"));
    }

    @Test void gatewayErrorIsNotSilentlyDropped() {
        var events=com.datacollect.ai.conversation.ConversationService.parseGatewayEvent("error","{}",new com.fasterxml.jackson.databind.ObjectMapper());
        assertEquals("error",events.get(0).kind());
    }

    @Test
    void datasourceStatsSupportsOptionalDistributionAndGroupByArguments() throws Exception {
        var def = registry.findDefinition("datasource_stats").orElseThrow();
        assertTrue(registry.validateArguments(def, Map.of("id", 1, "tableName", "dim_place_category_v2")).isEmpty());
        assertTrue(registry.validateArguments(def, Map.of(
                "id", 1,
                "tableName", "dim_place_category_v2",
                "columns", List.of("display_tier", "default_status"),
                "groupBy", List.of("display_tier", "default_status"),
                "topN", 20
        )).isEmpty());
        assertFalse(registry.validateArguments(def, Map.of(
                "id", 1,
                "tableName", "dim_place_category_v2",
                "groupBy", List.of("a", "b", "c", "d")
        )).isEmpty());
        assertFalse(registry.validateArguments(def, Map.of(
                "id", 1,
                "tableName", "dim_place_category_v2",
                "topN", 101
        )).isEmpty());

        var dsService = mock(com.datacollect.datasource.DataSourceService.class);
        when(dsService.statsTable(1L, "dim_place_category_v2")).thenReturn(Map.of("rowCount", 684));
        when(dsService.statsColumnDistribution(1L, "dim_place_category_v2", List.of("display_tier"), List.of("display_tier", "default_status"), 20))
                .thenReturn(Map.of("tableName", "dim_place_category_v2", "rowCount", 684, "topN", 20));
        var tools = new com.datacollect.governance.mcp.tools.SourceAndFileTools(
                registry, dsService, mock(com.datacollect.datasource.FileResourceService.class), mock(com.datacollect.ai.interaction.DraftService.class));
        tools.register();

        var handler = registry.findHandler("datasource_stats").orElseThrow();
        var ctx = new ToolRegistry.ToolCallContext("req-ds1", 1L, "user:1", "global", "", java.util.Set.of("datasource_stats"), false);
        assertEquals(Map.of("rowCount", 684), handler.handle(ctx, Map.of("id", 1, "tableName", "dim_place_category_v2")));
        assertEquals(20, ((Map<?, ?>) handler.handle(ctx, Map.of(
                "id", 1,
                "tableName", "dim_place_category_v2",
                "columns", List.of("display_tier"),
                "groupBy", List.of("display_tier", "default_status")
        ))).get("topN"));
        verify(dsService).statsColumnDistribution(1L, "dim_place_category_v2", List.of("display_tier"), List.of("display_tier", "default_status"), 20);
    }

    @Test
    void parseGatewayEventExtractsTokenUsageMetadata() {
        String raw = "[{\"type\":\"ai\",\"id\":\"msg-1\",\"content\":\"完成\",\"usage_metadata\":{\"input_tokens\":37300,\"output_tokens\":3948,\"total_tokens\":41248}},{}]";
        var events = com.datacollect.ai.conversation.ConversationService.parseGatewayEvent(
                "messages", raw, new com.fasterxml.jackson.databind.ObjectMapper());
        var usage = events.stream().filter(e -> "token.usage".equals(e.kind())).findFirst().orElseThrow();
        assertEquals("msg-1", usage.payload().get("messageId"));
        assertEquals(37300L, usage.payload().get("inputTokens"));
        assertEquals(3948L, usage.payload().get("outputTokens"));
        assertEquals(41248L, usage.payload().get("totalTokens"));
    }
}
