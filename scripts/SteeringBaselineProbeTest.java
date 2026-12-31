package com.datacollect.ai.conversation;

import com.datacollect.ai.AiProperties;
import com.datacollect.governance.mcp.tools.SqlAnalysisTools;
import com.datacollect.auth.AuthPrincipal;
import com.datacollect.governance.mcp.ToolRegistry;
import com.datacollect.governance.mcp.tools.InteractionAndPlanTools;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** Document 33 B02 offline diagnostic. Wires interaction, plan and SQL handlers, never invokes them. */
class SteeringBaselineProbeTest {
    @Test
    void reportOrdinaryTurnAccess() {
        for (boolean sqlEnabled : List.of(false, true)) report(sqlEnabled);
    }

    private void report(boolean sqlEnabled) {
        var registry = new ToolRegistry(new ObjectMapper());
        registry.loadCatalog();
        new InteractionAndPlanTools(registry, null, null, null, null).register();
        var properties = new AiProperties();
        properties.setSqlAnalystEnabled(sqlEnabled);
        new SqlAnalysisTools(registry, properties, null);
        var controller = new AiV2Controller(null, null, null, null, null, registry, null, null, null);
        for (String name : List.of("plan_create", "plan_update")) {
            assertTrue(registry.hasHandler(name), "Cannot evaluate missing handler " + name);
        }
        for (var actor : List.of(new AuthPrincipal(1L, "minimal", List.of(), List.of()),
                new AuthPrincipal(2L, "admin", List.of("ADMIN"), List.of()))) {
            List<String> scopes = ReflectionTestUtils.invokeMethod(controller, "resolveAuthorizedTools", actor);
            var plans = scopes.stream().filter(name -> name.startsWith("plan_")).sorted().toList();
            var outputs = List.of("sql_export_to_workspace", "sql_publish_outputs").stream()
                    .filter(scopes::contains)
                    .filter(name -> "read".equals(registry.findDefinition(name).orElseThrow().kind()))
                    .toList();
            System.out.printf("B02 %s plans=%s sql=%s readOutputs=%s readOnly=%s%n",
                    actor.username(), plans, sqlEnabled, outputs,
                    !outputs.isEmpty() || plans.stream().anyMatch(List.of("plan_create", "plan_update", "plan_cancel")::contains) ? "REJECT" : "UNPROVEN");
        }
    }
}
