package com.datacollect.governance.mcp;

import com.datacollect.ai.interaction.DraftService;
import com.datacollect.common.BusinessException;
import com.datacollect.governance.mcp.tools.InteractionAndPlanTools;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SpiderDraftTest {
    @Test
    void describesAndValidatesTheActualSpiderPayload() throws Exception {
        var registry = new ToolRegistry(new ObjectMapper());
        registry.loadCatalog();
        var drafts = new DraftService();
        new InteractionAndPlanTools(registry, null, drafts, null, null).register();
        var ctx = new ToolRegistry.ToolCallContext("req", -1L, "shared", "", "",
                Set.of("spider_create", "spider_debug"), true);
        var describe = registry.findHandler("draft_describe").orElseThrow();
        for (String name : List.of("spider_create", "omni_platform_spider_create", "spider_debug")) {
            var result = (Map<?, ?>) describe.handle(ctx, Map.of("tool", name));
            assertTrue(result.toString().contains("extractors"));
        }
        assertThrows(BusinessException.class, () -> describe.handle(ctx, Map.of("tool", "omni_platform_spider_update")));
        assertThrows(BusinessException.class, () -> drafts.preparePayload(-1L, "spider_create", Map.of("name", "x"), null));
        assertThrows(BusinessException.class, () -> drafts.preparePayload(-1L, "spider_debug", Map.of("flow", Map.of()), null));
        Map<String,Object> flow = Map.of("nodes", List.of(Map.of("id", "1", "type", "CRAWL", "params", Map.of("url", "https://example.org/"))), "edges", List.of());
        var draft = drafts.preparePayload(-1L, "spider_debug", flow, null);
        assertEquals(flow, drafts.resolvePayload(-1L, (String) draft.get("payloadRef")).get("flow"));
    }

    @Test
    void createsANewTaskFromOwnedDebugFlowWithoutMutatingIt() {
        var drafts = new DraftService();
        var params = Map.of("url", "https://example.org/", "extractors", List.of(Map.of("name", "title")));
        var fetch = Map.of("id", "fetch", "type", "CRAWL", "params", params);
        var flow = Map.of("nodes", List.of(fetch), "edges", List.of());
        String ref = (String) drafts.preparePayload(1L, "spider_debug", Map.of("flow", flow), null).get("payloadRef");
        Map<String,Object> values = Map.of("name", "test", "debugRef", ref,
                "postgresOutput", Map.of("datasourceId", 1, "tableName", "ods_test"));
        var created = drafts.preparePayload(1L, "spider_create", values, null);
        var task = drafts.resolvePayload(1L, (String) created.get("payloadRef"), "spider_create");
        var result = (Map<?,?>) task.get("flow");
        assertEquals(2, ((List<?>)result.get("nodes")).size());
        assertTrue(result.toString().contains("CREATE TABLE"));
        assertTrue(result.toString().contains("{{rowsJsonHex}}"));
        assertEquals(flow, drafts.resolvePayload(1L, ref, "spider_debug").get("flow"));
        assertThrows(BusinessException.class, () -> drafts.preparePayload(2L, "spider_create", values, null));
        assertThrows(BusinessException.class, () -> drafts.preparePayload(1L, "spider_create",
                Map.of("name", "x", "debugRef", ref, "flow", flow), null));
        assertThrows(BusinessException.class, () -> drafts.preparePayload(1L, "spider_create",
                Map.of("name", "x", "debugRef", ref, "postgresOutput", Map.of("datasourceId", 1, "tableName", "bad;name")), null));
    }
}
