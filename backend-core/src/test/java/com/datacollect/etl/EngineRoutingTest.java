package com.datacollect.etl;

import com.datacollect.datasource.FileResourceService;
import com.datacollect.service.DataServiceHubService;
import org.junit.jupiter.api.Test;

import java.util.*;

import static com.datacollect.etl.DagModels.*;
import static com.datacollect.etl.LocalExecutionTest.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EngineRoutingTest {
    final OperatorRegistry registry = new OperatorRegistry();
    final DagValidator validator = new DagValidator(registry);
    final DagNode sql = node("sql_input", Map.of("datasourceId", 1, "sql", "SELECT 120 lon, 30 lat"));
    final DagNode filter = node("filter", Map.of("condition", "lon > 100"));
    final DagNode localOnly = node("script_sql", Map.of("sql", "SELECT * FROM ${input}"));
    final DagNode point = node("spatial_make_point", Map.of("lonField", "lon", "latField", "lat", "targetGeomField", "geom"));
    final DagNode sink = node("table_output", Map.of("datasourceId", 1, "tableName", "points"));

    @Test
    void olderPlaceJobsKeepTheirFixedChecksWithoutRelaxingGenericOperators() {
        var old = chain(node("spatial_file_input", Map.of("fileId", 74)),
                node("spatial_validate_fix", Map.of("geomField", "geom_wkb", "autoFix", true)),
                node("quality_gate", Map.of("failAction", "QUARANTINE")), sink);
        var generic = validator.validate(old);
        assertFalse(generic.valid());
        assertEquals(Set.of("validFlagField", "scoreThreshold"),
                new HashSet<>(generic.nodeErrors().stream().map(NodeError::field).toList()));
        var place = old.withSettings("FLINK", "PLACE_DWD_STANDARDIZE", null);
        assertTrue(validator.validate(place).valid(), () -> validator.validate(place).toString());
    }

    @Test
    void storedModeOverridesDagAndAutoRequiresEveryNode() {
        var dag = chain(sql, filter, point, sink);
        assertEquals("LOCAL", validator.validate(dag).effectiveEngine());
        assertEquals("FLINK", validator.plan(dag, "AUTO").validation().effectiveEngine());
        assertTrue(validator.plan(dag, "FLINK").validation().valid());
        var forced = validator.plan(chain(sql, localOnly, point, sink), "FLINK");
        assertFalse(forced.validation().valid());
        assertEquals("script_sql", forced.validation().nodeErrors().get(0).nodeId());
        assertFalse(forced.rejected(null).success());
        assertEquals("FLINK", validator.plan(chain(sql, point, sink), "AUTO").validation().effectiveEngine());
        assertEquals(List.of("LOCAL", "FLINK"), registry.find("filter").orElseThrow().supportedEngines());
    }

    @Test
    void fileRouteUsesResolvedResourceAndStrictThreshold() {
        var files = mock(FileResourceService.class);
        var hub = mock(DataServiceHubService.class);
        validator.setResources(hub);
        validator.setCatalog(files, null);
        when(hub.getResource(2L)).thenReturn(Map.of("resource_type", "DATA_FILE", "file_id", 1, "file_name", "data.csv"));
        var input = node("resource_input", Map.of("resourceId", 2));
        when(files.getById(1L)).thenReturn(Map.of("size_bytes", 52428800L));
        assertEquals("LOCAL", validator.plan(chain(input), "AUTO").validation().effectiveEngine());
        when(files.getById(1L)).thenReturn(Map.of("size_bytes", 52428801L));
        var large = validator.plan(chain(input), "AUTO");
        assertEquals("FLINK", large.validation().effectiveEngine());
        assertEquals("csv_input", large.resolvedDag().nodes().get(0).operatorKey());
        assertEquals("LOCAL", validator.plan(chain(input, localOnly), "AUTO").validation().effectiveEngine());
        when(hub.getResource(2L)).thenReturn(Map.of("resource_type", "DATA_FILE", "file_id", 1, "file_name", "data.xlsx"));
        assertFalse(validator.plan(chain(input), "FLINK").validation().valid());
    }

    @Test
    void scriptsAreRunnableWithoutExecutingThemInPreview() {
        var pg = node("pg_sql_script", Map.of("datasourceId", 1, "sql", "SELECT 1"));
        var flink = node("flink_sql", Map.of("mode", "STANDALONE", "sql", "SHOW TABLES"));
        for (var script : List.of(pg, flink)) {
            var plan = validator.plan(chain(script), "AUTO");
            assertTrue(plan.validation().valid());
            assertFalse(registry.find(script.operatorKey()).orElseThrow().supportsPreview());
            assertEquals(script.id(), plan.validation().previewErrors().get(0).nodeId());
            assertFalse(validator.plan(chain(script), "LOCAL").validation().valid());
        }
        assertEquals("STAGED_ZERO_CODE", validator.plan(chain(pg), "AUTO").jobMode());
        assertEquals("resultViewName", validator.plan(chain(flink, sink), "FLINK").validation().nodeErrors().get(0).field());
        var tx = node("flink_sql", Map.of("mode", "TRANSFORM", "inputSchema", "lon:INT", "sql", "SELECT * FROM input"));
        assertTrue(validator.plan(chain(sql, tx, sink), "AUTO").validation().valid());
        assertFalse(validator.plan(chain(pg, tx, sink), "AUTO").validation().valid());
        var mixed = validator.plan(chain(sql, localOnly, tx, sink), "AUTO").validation();
        assertFalse(mixed.valid());
        assertEquals(Set.of("script_sql", "flink_sql"), new HashSet<>(mixed.nodeErrors().stream().map(NodeError::nodeId).toList()));
    }

    @Test
    void csvPreviewUsesTheSelectedEnginesColumns() throws Exception {
        var fixture = new LocalExecutionTest();
        fixture.file("stations.csv", "id,name\n1,A\n\n2,B\n");
        var csv = node("csv_input", Map.of("fileId", 1));
        var engine = fixture.engine("", "");
        var flink = new DagDefinition("1.0", List.of(csv), List.of(), "FLINK");
        var preview = engine.execute(flink, true, 10, null).nodes().get(0);
        assertEquals("stations.csv:3", preview.previewRows().get(1).get("_record_locator"));
        assertFalse(engine.execute(chain(csv), true, 10, null).nodes().get(0).columns().contains("_record_locator"));
    }

    @Test
    void joinNeverReturnsLeftInputAsPreview() {
        var join = node("spatial_join", Map.of("leftIdField", "id", "rightIdField", "id",
                "leftGeomField", "geom", "rightGeomField", "geom"));
        var right = node("table_input", Map.of("tableName", "points", "datasourceId", 2));
        var dag = new DagDefinition("1.0", List.of(sql, right, join), List.of(
                new DagEdge("a", sql.id(), join.id(), "out", "in"),
                new DagEdge("b", right.id(), join.id(), "out", "in")));
        var result = validator.validate(dag);
        assertTrue(result.valid());
        assertTrue(result.previewErrors().isEmpty());
        assertEquals("FLINK",result.effectiveEngine());
        assertFalse(validator.plan(dag,"LOCAL").validation().valid());
    }

    @Test
    void unsupportedParametersAffectOnlyTheRelevantPath() {
        var table = node("table_input", Map.of("datasourceId", 1, "tableName", "points", "whereClause", "lon>100"));
        assertEquals("FLINK", validator.plan(chain(table, point), "AUTO").validation().effectiveEngine());
        assertTrue(validator.plan(chain(table), "FLINK").validation().valid());
        var files = mock(FileResourceService.class);
        validator.setCatalog(files, null);
        when(files.getById(1L)).thenReturn(Map.of("name", "polygons.gpkg"));
        var gpkg = validator.plan(chain(node("spatial_file_input", Map.of("fileId", 1))), "AUTO").validation();
        assertEquals("FLINK", gpkg.effectiveEngine());
        assertEquals("format", gpkg.previewErrors().get(0).field());
    }

    @Test
    void batchCoverageMatchesOfflineCatalogue() {
        var groups = Set.of("TRANSFORM", "AGGREGATE", "CLEAN", "DATETIME", "NUMBER", "SECURITY");
        var ops = registry.listAll().stream().filter(o -> groups.contains(o.category()))
                .filter(o -> !"quality_gate".equals(o.operatorKey())).toList();
        assertEquals(64, ops.size());
        for (var def : ops) {
            assertEquals(List.of("LOCAL", "FLINK"), def.supportedEngines(), def.operatorKey());
            assertTrue(def.supportsPreview(), def.operatorKey());
        }
    }

    @Test
    void pivotRequiresAnExplicitDomainOnlyOnFlink() {
        var params = new HashMap<String, Object>(Map.of("pivotColumn", "status", "valueExpr", "SUM(amount)", "groupBy", "region"));
        var pivot = node("pivot", params);
        var dag = chain(sql, pivot, sink);
        assertEquals("LOCAL", validator.plan(dag, "AUTO").validation().effectiveEngine());
        var error = validator.plan(dag, "FLINK").validation().nodeErrors().get(0);
        assertEquals("pivotValues", error.field());
        assertEquals(pivot.id(), error.nodeId());
        params.put("pivotValues", "paid,refund,paid");
        assertFalse(validator.plan(dag, "LOCAL").validation().valid());
        params.put("pivotValues", "paid,refund");
        assertTrue(validator.plan(dag, "FLINK").validation().valid());
    }

    @Test
    void binaryOperatorsNeverIgnoreExtraInputs() {
        var right = node("table_input", Map.of("datasourceId", 1, "tableName", "right_side"));
        var union = node("union", Map.of("all", false));
        List<DagEdge> edges = new ArrayList<>();
        for (var n : List.of(sql, right)) edges.add(new DagEdge(n.id(), n.id(), union.id(), "out", "in"));
        var dag = new DagDefinition("1.0", List.of(sql, right, union), edges, "FLINK");
        assertTrue(validator.validate(dag).valid());
        edges.add(new DagEdge("extra", sql.id(), union.id(), "out", "in"));
        assertEquals("_input", validator.validate(dag).nodeErrors().get(0).field());
    }
}
