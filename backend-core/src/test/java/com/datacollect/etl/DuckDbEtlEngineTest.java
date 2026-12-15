package com.datacollect.etl;

import com.datacollect.common.CryptoService;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.datasource.FileResourceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.*;

import static com.datacollect.etl.DagModels.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DuckDbEtlEngineTest {

    @Test
    void testRegistryHasAllEightCategories() {
        OperatorRegistry reg = new OperatorRegistry();
        var grouped = reg.listGrouped();
        assertEquals(9, grouped.size());
        assertTrue(reg.listAll().size() >= 65, "Expected >= 65 operators, got " + reg.listAll().size());
    }

    @Test
    void testDagValidatorDetectsMissingParamsAndCycle() {
        OperatorRegistry reg = new OperatorRegistry();
        DagValidator validator = new DagValidator(reg);

        DagDefinition badDag = new DagDefinition("1.0", List.of(
                new DagNode("n1", "table_input", "表输入", new Position(0, 0), Map.of()),
                new DagNode("n2", "filter", "过滤", new Position(200, 0), Map.of())
        ), List.of(
                new DagEdge("e1", "n1", "n2", "out", "in"),
                new DagEdge("e2", "n2", "n1", "out", "in")
        ));

        ValidationResult res = validator.validate(badDag);
        assertFalse(res.valid());
        assertFalse(res.nodeErrors().isEmpty());
        assertTrue(res.graphErrors().stream().anyMatch(g -> g.contains("环路")));
    }

    @Test
    void testEndToEndDuckDbExecutionWithCleanMaskAndAggregate() {
        OperatorRegistry reg = new OperatorRegistry();
        DagValidator validator = new DagValidator(reg);
        DataSourceService dsMock = mock(DataSourceService.class);
        FileResourceService fileMock = mock(FileResourceService.class);
        CryptoService crypto = new CryptoService("0123456789abcdeffedcba9876543210");

        List<Map<String, Object>> sampleRows = List.of(
                new LinkedHashMap<>(Map.of("id", 1, "region", "华东", "phone", "13800138001", "amount", 1000.0)),
                new LinkedHashMap<>(Map.of("id", 2, "region", "华东", "amount", 2000.0)),
                new LinkedHashMap<>(Map.of("id", 3, "region", "华北", "phone", "13912345678", "amount", 500.0))
        );
        when(dsMock.executeSql(anyLong(), anyString())).thenReturn(Map.of("type", "QUERY", "rows", sampleRows));

        DuckDbEtlEngine engine = new DuckDbEtlEngine(
                validator, dsMock, fileMock, crypto, new ObjectMapper(), "http://localhost:18000", "tok");

        DagDefinition dag = new DagDefinition("1.0", List.of(
                new DagNode("n1", "table_input", "表输入", new Position(0, 0), Map.of("datasourceId", 1, "tableName", "sample_records")),
                new DagNode("n2", "clean_fill", "填充手机号", new Position(200, 0), Map.of("field", "phone", "fillValue", "13000000000")),
                new DagNode("n3", "sec_mask", "脱敏手机号", new Position(400, 0), Map.of("field", "phone", "strategy", "PHONE")),
                new DagNode("n4", "agg_group", "地区汇总", new Position(600, 0), Map.of("groupBy", "region", "aggExprs", "COUNT(*) AS cnt, SUM(amount) AS total"))
        ), List.of(
                new DagEdge("e1", "n1", "n2", "out", "in"),
                new DagEdge("e2", "n2", "n3", "out", "in"),
                new DagEdge("e3", "n3", "n4", "out", "in")
        ));

        RunResult res = engine.execute(dag, true, 50, null);
        assertTrue(res.success(), "Expected success, error: " + res.errorMessage());
        assertEquals(4, res.nodes().size());

        // Check masked phone on n3
        var n3Rows = res.nodes().get(2).previewRows();
        assertTrue(n3Rows.stream().anyMatch(r -> "138****8001".equals(r.get("phone"))));
        assertTrue(n3Rows.stream().anyMatch(r -> "130****0000".equals(r.get("phone"))));

        // Check aggregated result on n4
        var n4Rows = res.nodes().get(3).previewRows();
        assertEquals(2, n4Rows.size());
    }
}
