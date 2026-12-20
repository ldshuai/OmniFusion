package com.datacollect.governance.mcp;

import com.datacollect.ai.execution.InstanceReconciler;
import com.datacollect.ai.execution.OperationLedger;
import com.datacollect.ai.interaction.DraftService;
import com.datacollect.ai.interaction.PageBridge;
import com.datacollect.auth.AuthController;
import com.datacollect.auth.AuthPrincipal;
import com.datacollect.auth.AuthService;
import com.datacollect.automate.AutomateService;
import com.datacollect.common.BusinessException;
import com.datacollect.etl.DagValidator;
import com.datacollect.etl.GraphPatchService;
import com.datacollect.scheduler.TaskSchedulerService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 针对数据治理助手分阶段实施方案偏差修复的专项回归测试（P01/P03/P05/P06/P07/P08/P11/P13）。
 */
class GovernanceFixesRegressionTest {

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @Test
    void adminEndpointsRejectNonAdminUsers() {
        AuthService authService = mock(AuthService.class);
        AuthController controller = new AuthController(authService);
        AuthPrincipal normalUser = new AuthPrincipal(2L, "bob", List.of("OPERATOR"), List.of());
        AuthPrincipal adminUser = new AuthPrincipal(1L, "admin", List.of("ADMIN"), List.of());

        BusinessException ex = assertThrows(BusinessException.class, () -> controller.listUsers(normalUser));
        assertEquals(403, ex.getCode());
        assertThrows(BusinessException.class, () -> controller.listRoles(normalUser));

        when(authService.listUsers()).thenReturn(List.of());
        assertEquals(0, controller.listUsers(adminUser).code());
    }

    @Test
    void draftServiceValidatesFieldsAndRejectsWrongToolType() {
        DraftService draftService = new DraftService();

        // Empty payload rejected
        assertThrows(BusinessException.class, () -> draftService.preparePayload(1L, "datasource_create", Map.of(), null));

        // Missing required datasource fields rejected
        BusinessException missing = assertThrows(BusinessException.class,
                () -> draftService.preparePayload(1L, "datasource_create", Map.of("name", "ds1"), null));
        assertEquals(400, missing.getCode());

        // Valid payload succeeds and rejects wrong-tool resolution
        Map<String, Object> prep = draftService.preparePayload(1L, "datasource_create",
                Map.of("name", "ds1", "dsType", "POSTGRESQL", "host", "127.0.0.1"), null);
        String ref = String.valueOf(prep.get("payloadRef"));
        assertEquals("ds1", draftService.resolvePayload(1L, ref, "datasource_create").get("name"));

        BusinessException wrongType = assertThrows(BusinessException.class,
                () -> draftService.resolvePayload(1L, ref, "portal_create_tag"));
        assertEquals(400, wrongType.getCode());
    }

    @Test
    void automateSimulateIsPureDryRunAndReturnsCommittedFalse() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        TaskSchedulerService scheduler = mock(TaskSchedulerService.class);
        when(jdbc.queryForList(contains("FROM automate_rule WHERE id = ?"), eq(61L)))
                .thenReturn(List.of(Map.of(
                        "id", 61L,
                        "trigger_type", "THRESHOLD_BREACH",
                        "trigger_cfg", "{\"field\":\"value\",\"op\":\">=\",\"threshold\":100}",
                        "filter_json", "{}",
                        "listen_fields", "[]",
                        "action_params", "{\"msg\":\"val={{after.value}}\"}"
                )));

        AutomateService service = new AutomateService(jdbc, scheduler, mapper);
        Map<String, Object> res = service.simulateRule(61L, Map.of(
                "changeType", "UPDATED",
                "pkValue", "SIM-9",
                "after", Map.of("value", 250)
        ));
        assertEquals(true, res.get("matched"));
        assertEquals(false, res.get("committed"));
        // 严禁写入 automate_run_log 或查询级联规则
        verify(jdbc, never()).update(contains("automate_run_log"), any(Object[].class));
        verify(jdbc, never()).queryForList(contains("depends_on_id"), any(Object[].class));
    }

    @Test
    void resultProjectorPreservesInlineBase64WhileMaskingSecrets() {
        ResultProjector projector = new ResultProjector(mapper);
        String largeB64 = "A".repeat(12000);
        Map<String, Object> env = projector.ok("r-1", Map.of(
                "inlineBase64", largeB64,
                "appSecret", "top-secret-value",
                "password", "p@ss"
        ), null);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) env.get("data");
        assertEquals(12000, String.valueOf(data.get("inlineBase64")).length());
        assertEquals("***", data.get("appSecret"));
        assertEquals("***", data.get("password"));
    }

    @Test
    void pageBridgeRejectsUnregisteredRouteAndDetectsStaleRevision() {
        PageBridge bridge = new PageBridge(mapper);
        Map<String, Object> badNav = bridge.navigate(1L, "", "r-1", "http://evil.example", null);
        assertEquals("unsupported", badNav.get("status"));

        PageBridge.PageBinding binding = bridge.registerPage(1L, "tab-1", "etl.canvas", "etl:87", 1L, List.of("focus_node"));
        PageBridge.PageBinding bumped = bridge.updatePageState(1L, binding.pageRef(), 2L, "etl:87");
        assertEquals(2L, bumped.revision());

        Map<String, Object> stale = bridge.dispatchCommand(1L, binding.pageRef(), "r-1", "focus_node", "etl:87", 1L, Map.of());
        assertEquals("stale", stale.get("status"));
        assertEquals(2L, stale.get("revision"));
    }

    @Test
    void graphPatchServiceDetectsStaleRevision() {
        GraphPatchService service = new GraphPatchService(mock(DagValidator.class), mapper);
        Map<String, Object> created = service.create(1L, List.of(), List.of());
        String dagRef = String.valueOf(created.get("dagRef"));
        assertEquals(1L, created.get("revision"));

        BusinessException stale = assertThrows(BusinessException.class,
                () -> service.apply(1L, dagRef, List.of(), 99L));
        assertEquals(409, stale.getCode());
    }

    @Test
    void instanceReconcilerReconcilesTaskAndExportInstances() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        OperationLedger ledger = mock(OperationLedger.class);
        java.util.UUID stepId = java.util.UUID.randomUUID();
        java.util.UUID planId = java.util.UUID.randomUUID();
        when(jdbc.queryForList(contains("FROM ai_step"))).thenReturn(List.of(Map.of(
                "id", stepId, "plan_id", planId, "step_key", "run_etl", "state", "accepted", "instance_ref", "task:92"
        )));
        when(jdbc.queryForList(contains("FROM task_instance"), eq(92L))).thenReturn(List.of(Map.of(
                "status", "SUCCESS", "input_rows", 4, "output_rows", 3
        )));
        when(jdbc.queryForList(contains("FROM ai_operation WHERE step_id"), eq(java.util.UUID.class), eq(stepId)))
                .thenReturn(List.of());
        when(jdbc.queryForList(contains("SELECT state FROM ai_step"), eq(String.class), eq(planId)))
                .thenReturn(List.of("succeeded"));

        InstanceReconciler reconciler = new InstanceReconciler(jdbc, ledger, mapper);
        int count = reconciler.reconcileRunningSteps();
        assertEquals(1, count);
        verify(ledger).bindStepOutcome(eq(stepId), eq("succeeded"), eq("task:92"), isNull());
        verify(jdbc).update(contains("UPDATE ai_plan SET state = ?"), eq("succeeded"), eq(planId));
    }
}
