package com.datacollect.governance.mcp;

import com.datacollect.datasource.DataSourceService;
import com.datacollect.governance.mcp.tools.SourceAndFileTools;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TableListingTest {
    private final ToolRegistry registry = new ToolRegistry(new ObjectMapper());
    private static final String NAME = "datasource_list_tables";

    TableListingTest() {
        registry.loadCatalog();
        DataSourceService service = mock(DataSourceService.class);
        when(service.listTables(1L)).thenReturn(IntStream.rangeClosed(0, 100)
                .mapToObj(i -> "t" + (200 - i)).toList());
        new SourceAndFileTools(registry, service, null, null).register();
    }

    private Map<?, ?> call(Map<String, Object> args) throws Exception {
        var errors = registry.validateArguments(registry.findDefinition(NAME).orElseThrow(), args);
        assertTrue(errors.isEmpty(), errors::toString);
        var result = registry.findHandler(NAME).orElseThrow().handle(null, args);
        return (Map<?, ?>) new ResultProjector().sanitize(result);
    }

    @Test
    void pagesThroughProjectedTablesInStableOrder() throws Exception {
        var first = call(Map.of("id", 1));
        assertEquals(50, assertInstanceOf(List.class, first.get("tables")).size());
        assertEquals(true, first.get("hasMore"));
        assertEquals(List.of("t100", "t101"), call(Map.of("id", 1, "limit", 2)).get("tables"));
        assertEquals(List.of("t101"), call(Map.of("id", 1, "page", 2, "size", 1, "limit", 2)).get("tables"));
        assertEquals(100, assertInstanceOf(List.class, call(Map.of("id", 1, "size", 100)).get("tables")).size());
        assertEquals(Map.of("tables", List.of("t200"), "page", 2, "size", 100,
                "total", 101, "hasMore", false), call(Map.of("id", 1, "page", 2, "size", 100)));
        assertEquals(List.of(), call(Map.of("id", 1, "page", Integer.MAX_VALUE)).get("tables"));
    }

    @Test
    void rejectsInvalidBounds() {
        for (String key : List.of("page", "size", "limit")) {
            var def = registry.findDefinition(NAME).orElseThrow();
            if (!key.equals("page")) {
                assertFalse(registry.validateArguments(def, Map.of("id", 1, key, 101)).isEmpty());
            }
            assertFalse(registry.validateArguments(def, Map.of("id", 1, key, 0)).isEmpty());
            assertFalse(registry.validateArguments(def, Map.of("id", 1, key, Long.MAX_VALUE)).isEmpty());
        }
    }
}
