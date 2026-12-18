package com.datacollect.ai;

import com.datacollect.etl.OperatorRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AiBaselineSecurityTest {

    private AiProperties properties;
    private ObjectMapper objectMapper;
    private AiInputScreener screener;
    private AiEgressGuard egressGuard;
    private AiAuditLogger auditLogger;
    private AiServiceTokenManager tokenManager;
    private AiToolAuthorizationService authzService;
    private AiToolService toolService;
    private AiInternalToolController toolController;
    private AiCapabilitiesController capabilitiesController;

    @BeforeEach
    void setUp() {
        properties = new AiProperties();
        properties.setEnabled(true);
        properties.setServiceSecret("test-local-signing-key-for-unit-test-only-32bytes");
        properties.setGatewayUrl("http://127.0.0.1:19999");

        objectMapper = new ObjectMapper();
        screener = new AiInputScreener();
        egressGuard = new AiEgressGuard(properties, screener);
        auditLogger = new AiAuditLogger();
        tokenManager = new AiServiceTokenManager(properties, objectMapper);
        authzService = new AiToolAuthorizationService(properties);
        toolService = new AiToolService(new OperatorRegistry(), properties, screener, new OpsDiagnosisService(null), null, null, null, new com.fasterxml.jackson.databind.ObjectMapper());
        toolController = new AiInternalToolController(tokenManager, authzService, toolService, egressGuard, auditLogger);
        capabilitiesController = new AiCapabilitiesController(properties);
    }

    @Test
    void capabilitiesDefaultsOffAndNeverExposesSecrets() throws Exception {
        AiProperties defaultProps = new AiProperties();
        assertFalse(defaultProps.isEnabled());

        AiCapabilitiesController ctrl = new AiCapabilitiesController(defaultProps);
        var result = ctrl.capabilities();
        assertEquals(0, result.code());
        assertEquals(false, result.data().get("enabled"));

        String json = objectMapper.writeValueAsString(result);
        assertFalse(json.contains("serviceSecret"));
        assertFalse(json.contains("gatewayUrl"));
        assertFalse(json.contains("apiKey"));
    }

    @Test
    void etlCatalogReturnsWhitelistedOperatorsOnly() {
        String reqId = "req-cat-1";
        String token = tokenManager.issueToken(reqId, "sess-1", "global", "", List.of("etl.catalog"));

        ResponseEntity<?> resp = toolController.invoke(
                token,
                reqId,
                new AiInternalToolController.ToolInvokeRequest("etl.catalog", Map.of(), null)
        );
        assertEquals(200, resp.getStatusCode().value());

        Map<String, Object> data = toolService.executeTool("etl.catalog", Map.of());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> ops = (List<Map<String, Object>>) data.get("operators");
        assertNotNull(ops);
        assertFalse(ops.isEmpty());

        List<String> keys = ops.stream().map(m -> String.valueOf(m.get("operatorKey"))).toList();
        assertTrue(keys.contains("filter"));
        assertTrue(keys.contains("table_input"));
        assertFalse(keys.contains("pg_sql_script"));
        assertFalse(keys.contains("flink_sql"));
        assertFalse(keys.contains("sql_input"));
        assertFalse(keys.contains("api_input"));
    }

    @Test
    void unauthorizedExpiredAndForbiddenToolCallsAreRejected() {
        // 1. Missing token -> 401
        var missingResp = toolController.invoke(
                null, "req-1",
                new AiInternalToolController.ToolInvokeRequest("etl.catalog", Map.of(), null)
        );
        assertEquals(401, missingResp.getStatusCode().value());

        // 2. Expired token -> 401
        Clock pastClock = Clock.fixed(Instant.now().minusSeconds(300), ZoneOffset.UTC);
        AiServiceTokenManager pastIssuer = new AiServiceTokenManager(properties, objectMapper, pastClock);
        String expiredToken = pastIssuer.issueTokenWithTtl("req-exp", "sess-1", "global", "", List.of("etl.catalog"), 10);
        var expiredResp = toolController.invoke(
                expiredToken, "req-exp",
                new AiInternalToolController.ToolInvokeRequest("etl.catalog", Map.of(), null)
        );
        assertEquals(401, expiredResp.getStatusCode().value());

        // 3. Unauthorized object ref -> 403
        String scopedToken = tokenManager.issueToken("req-scope", "sess-1", "etl", "pipeline-1", List.of("etl.catalog"));
        var wrongObjResp = toolController.invoke(
                scopedToken, "req-scope",
                new AiInternalToolController.ToolInvokeRequest(
                        "etl.catalog",
                        Map.of(),
                        new AiInternalToolController.ToolContext("etl", "pipeline-999")
                )
        );
        assertEquals(403, wrongObjResp.getStatusCode().value());

        // 4. Rerun / write tool -> 403 even if requested
        String rerunToken = tokenManager.issueToken("req-rerun", "sess-1", "global", "", List.of("etl.catalog", "task.rerun"));
        var rerunResp = toolController.invoke(
                rerunToken, "req-rerun",
                new AiInternalToolController.ToolInvokeRequest("task.rerun", Map.of(), null)
        );
        assertEquals(403, rerunResp.getStatusCode().value());
    }

    @Test
    void syntheticSecretMarkersInInputHistoryAndToolErrorAreBlockedAndNeverLogged() {
        String inputMarker = "OMNI_TEST_SECRET_INPUT_001";
        String historyMarker = "CANARY_SECRET_HIST_002";
        String toolErrMarker = "SECRET_MARKER_TOOLERR_003";

        AiGatewayClient client = new AiGatewayClient(properties, screener, egressGuard, tokenManager, auditLogger, objectMapper);

        // Input marker blocked
        var r1 = client.runWait(new AiGatewayClient.GatewayRunRequest(
                "req-m1", "sess-m", "请分析 " + inputMarker, List.of(), List.of(), "global", "", List.of("etl.catalog")
        ));
        assertFalse(r1.ok());
        assertEquals(400, r1.httpStatus());
        assertFalse(r1.message().contains(inputMarker));

        // History marker blocked
        var r2 = client.runWait(new AiGatewayClient.GatewayRunRequest(
                "req-m2", "sess-m", "列出可用算子", List.of("上轮提到 " + historyMarker), List.of(), "global", "", List.of("etl.catalog")
        ));
        assertFalse(r2.ok());
        assertEquals(400, r2.httpStatus());

        // Tool error marker blocked by egress guard
        var d3 = egressGuard.inspectOutbound(new AiEgressGuard.OutboundPayload(
                "req-m3", "omnifusion", "列出算子", List.of(), List.of("etl.catalog"),
                Map.of("error", "java.sql.SQLException: " + toolErrMarker), true
        ));
        assertFalse(d3.allowed());
        assertEquals(0L, egressGuard.getPassedCount());

        // Audit entries never contain any secret marker text
        for (AiAuditLogger.AuditEntry entry : auditLogger.recent()) {
            String serialized = entry.toString();
            assertFalse(serialized.contains(inputMarker));
            assertFalse(serialized.contains(historyMarker));
            assertFalse(serialized.contains(toolErrMarker));
        }
    }

    @Test
    void upstreamUnavailableReturnsSafe502AndDisabledReturns403() {
        AiGatewayClient client = new AiGatewayClient(properties, screener, egressGuard, tokenManager, auditLogger, objectMapper);
        var unavailable = client.runWait(new AiGatewayClient.GatewayRunRequest(
                "req-down", "sess-d", "查询可用ETL算子", List.of(), List.of(), "global", "", List.of("etl.catalog")
        ));
        assertFalse(unavailable.ok());
        assertEquals(502, unavailable.httpStatus());
        assertEquals("UPSTREAM_UNAVAILABLE", unavailable.errorCode());
        assertFalse(unavailable.message().contains("19999"));

        properties.setEnabled(false);
        var disabled = client.runWait(new AiGatewayClient.GatewayRunRequest(
                "req-off", "sess-d", "查询可用ETL算子", List.of(), List.of(), "global", "", List.of("etl.catalog")
        ));
        assertFalse(disabled.ok());
        assertEquals(403, disabled.httpStatus());
        assertEquals("AI_DISABLED", disabled.errorCode());
    }
}
