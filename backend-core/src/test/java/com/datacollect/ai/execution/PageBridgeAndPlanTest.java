package com.datacollect.ai.execution;

import com.datacollect.ai.interaction.DraftService;
import com.datacollect.ai.interaction.PageBridge;
import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PageBridgeAndPlanTest {

    @Test
    void pageBridgeRejectsUnregisteredRoutesAndWrongOwner() {
        PageBridge bridge = new PageBridge(new ObjectMapper());
        assertThrows(BusinessException.class, () ->
                bridge.registerPage(1L, "tab-1", "evil.arbitrary.url", "", 1, List.of("focus_node")));

        PageBridge.PageBinding binding = bridge.registerPage(1L, "tab-1", "etl.canvas", "etl:87", 3, List.of("focus_node"));
        assertTrue(binding.pageRef().startsWith("p-"));

        Map<String, Object> denied = bridge.dispatchCommand(2L, binding.pageRef(), "r-1", "focus_node", "etl:87", 3L, Map.of());
        assertEquals("denied", denied.get("status"));

        Map<String, Object> stale = bridge.dispatchCommand(1L, binding.pageRef(), "r-1", "focus_node", "etl:87", 2L, Map.of());
        assertEquals("stale", stale.get("status"));
        assertEquals(3L, stale.get("revision"));

        Map<String, Object> unsupported = bridge.dispatchCommand(1L, binding.pageRef(), "r-1", "delete_all", "etl:87", 3L, Map.of());
        assertEquals("unsupported", unsupported.get("status"));

        Map<String, Object> offline = bridge.dispatchCommand(1L, binding.pageRef(), "r-1", "focus_node", "etl:87", 3L, Map.of());
        assertEquals("offline", offline.get("status"));
    }

    @Test
    void draftServiceValidatesRequiredFieldsWithoutPersisting() {
        DraftService draft = new DraftService();
        assertThrows(BusinessException.class, () -> draft.prepare(1L, "etl.pipeline", Map.of("name", "demo")));
        Map<String, Object> ok = draft.prepare(1L, "etl.pipeline", Map.of("name", "demo", "nodes", List.of(), "edges", List.of()));
        assertEquals(false, ok.get("persisted"));
        assertTrue(String.valueOf(ok.get("draftRef")).startsWith("draft:"));
    }

    @Test
    void draftServiceNormalizesOmniPlatformPrefixOnPrepareAndResolve() {
        DraftService draft = new DraftService();
        assertThrows(BusinessException.class, () -> draft.preparePayload(1L, "omni_platform_spider_debug",
                Map.of("flow", Map.of("nodes", List.of())), null));
        var crawl = Map.of("id", "source", "type", "CRAWL", "params", Map.of("url", "https://example.test/"));
        Map<String, Object> prepared = draft.preparePayload(1L, "omni_platform_spider_debug",
                Map.of("flow", Map.of("nodes", List.of(crawl), "edges", List.of())), null);
        assertEquals("spider_debug", prepared.get("tool"));
        String ref = String.valueOf(prepared.get("payloadRef"));
        Map<String, Object> resolved = draft.resolvePayload(1L, ref, "spider_debug");
        assertTrue(resolved.containsKey("flow"));
        assertThrows(BusinessException.class, () -> draft.resolvePayload(1L, ref, "etl_save_pipeline"));
    }

    @Test
    void planServiceDetectsDependencyCyclesAndUnknownDeps() {
        assertDoesNotThrow(() -> PlanService.validateAcyclic(List.of(
                Map.of("stepKey", "create", "dependsOn", List.of()),
                Map.of("stepKey", "execute", "dependsOn", List.of("create"))
        )));

        assertThrows(BusinessException.class, () -> PlanService.validateAcyclic(List.of(
                Map.of("stepKey", "a", "dependsOn", List.of("b")),
                Map.of("stepKey", "b", "dependsOn", List.of("a"))
        )));

        assertThrows(BusinessException.class, () -> PlanService.validateAcyclic(List.of(
                Map.of("stepKey", "a", "dependsOn", List.of("missing"))
        )));
    }
}
