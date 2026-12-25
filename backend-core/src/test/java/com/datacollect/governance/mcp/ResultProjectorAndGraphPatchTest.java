package com.datacollect.governance.mcp;

import com.datacollect.etl.DagModels;
import com.datacollect.etl.GraphPatchService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ResultProjectorAndGraphPatchTest {

    @Test
    void projectorPreservesNestedNullsInsteadOfEmptyObjects() {
        ResultProjector projector = new ResultProjector(new ObjectMapper());
        assertEquals(Map.of(), projector.sanitize(null));

        DagModels.DagEdge edge = new DagModels.DagEdge("e1", "src", "sink", null, null);
        @SuppressWarnings("unchecked")
        Map<String, Object> projected = (Map<String, Object>) projector.sanitize(edge);
        assertTrue(projected.containsKey("sourcePort"));
        assertNull(projected.get("sourcePort"), "Nested null sourcePort must stay null, not {}");
        assertNull(projected.get("targetPort"), "Nested null targetPort must stay null, not {}");
    }

    @Test
    void graphPatchServiceNormalizesEmptyObjectEdgePortsOnResolveDag() {
        GraphPatchService service = new GraphPatchService(null, new ObjectMapper());
        Map<String, Object> edgeWithEmptyObjPorts = new LinkedHashMap<>();
        edgeWithEmptyObjPorts.put("id", "e1");
        edgeWithEmptyObjPorts.put("source", "src");
        edgeWithEmptyObjPorts.put("target", "sink");
        edgeWithEmptyObjPorts.put("sourcePort", Map.of());
        edgeWithEmptyObjPorts.put("targetPort", Map.of());

        Map<String, Object> created = service.create(
                1L,
                List.of(
                        Map.of("id", "src", "operatorKey", "spatial_file_input", "label", "src", "params", Map.of("fileId", 77)),
                        Map.of("id", "sink", "operatorKey", "table_output", "label", "sink", "params", Map.of("tableName", "ods_osm_columbia"))
                ),
                List.of(edgeWithEmptyObjPorts)
        );
        String dagRef = String.valueOf(created.get("dagRef"));
        DagModels.DagDefinition dag = service.resolveDag(1L, dagRef);
        assertEquals(2, dag.safeNodes().size());
        assertEquals(1, dag.safeEdges().size());
        assertNull(dag.safeEdges().get(0).sourcePort());
        assertNull(dag.safeEdges().get(0).targetPort());
    }

    @Test
    void projectorUnwrapsPgObjectTrimsMicrosecondsAndDropsNoiseEmptyMaps() throws Exception {
        ResultProjector projector = new ResultProjector(new ObjectMapper());
        org.postgresql.util.PGobject pg = new org.postgresql.util.PGobject();
        pg.setType("jsonb");
        pg.setValue("{\"displayOnly\":true,\"emptyObj\":{}}");

        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("created_at", "2026-12-24 01:35:47.581706");
        raw.put("extra_props", pg);
        raw.put("schedule_expr", Map.of());
        raw.put("items", List.of());

        @SuppressWarnings("unchecked")
        Map<String, Object> out = (Map<String, Object>) projector.sanitize(Map.of("row", raw));
        @SuppressWarnings("unchecked")
        Map<String, Object> row = (Map<String, Object>) out.get("row");

        assertEquals("2026-12-24 01:35:47", row.get("created_at"));
        assertFalse(row.containsKey("schedule_expr"), "Empty nested map noise should be omitted");
        assertTrue(row.containsKey("items"), "Contract list key 'items' should be preserved");
        @SuppressWarnings("unchecked")
        Map<String, Object> extra = (Map<String, Object>) row.get("extra_props");
        assertEquals(Boolean.TRUE, extra.get("displayOnly"));
        assertFalse(extra.containsKey("emptyObj"));
    }
}
