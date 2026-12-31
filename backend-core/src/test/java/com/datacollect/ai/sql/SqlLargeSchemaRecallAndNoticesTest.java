package com.datacollect.ai.sql;

import com.datacollect.ai.AiAuditLogger;
import com.datacollect.ai.AiProperties;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.governance.mcp.ResultProjector;
import com.datacollect.governance.mcp.ToolRegistry;
import com.datacollect.governance.mcp.tools.SqlAnalysisTools;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SqlLargeSchemaRecallAndNoticesTest {

    @Test
    void inlineNoticeCheckerWarnsOnUnsafeDivisionPostgisDegreeUnitAndMissingDefaultFilter() {
        List<String> notices = SqlInlineNoticeChecker.collectNotices(
                "SELECT category, SUM(ok_cnt) / SUM(total_cnt) AS rate, ST_Area(geom) AS area FROM dwd_place_standard GROUP BY category",
                "postgis",
                Map.of("dwd_place_standard", "status = 'PUBLISHED'")
        );

        assertEquals(3, notices.size());
        assertTrue(notices.stream().anyMatch(n -> n.contains("NULLIF")));
        assertTrue(notices.stream().anyMatch(n -> n.contains("SRID=4326")));
        assertTrue(notices.stream().anyMatch(n -> n.contains("status = 'PUBLISHED'")));

        // Properly guarded query emits zero warnings
        List<String> cleanNotices = SqlInlineNoticeChecker.collectNotices(
                "SELECT category, SUM(ok_cnt) / NULLIF(SUM(total_cnt), 0) AS rate, ST_Area(geom::geography) AS area " +
                        "FROM dwd_place_standard WHERE status = 'PUBLISHED' GROUP BY category",
                "postgis",
                Map.of("dwd_place_standard", "status = 'PUBLISHED'")
        );
        assertTrue(cleanNotices.isEmpty());
    }

    @Test
    @SuppressWarnings("unchecked")
    void briefCatalogModeSupportsUpTo500TablesKeywordAndMatchedMetricsWithoutTruncatingInProjector() throws Exception {
        ToolRegistry registry = new ToolRegistry(new ObjectMapper());
        registry.loadCatalog();

        AiProperties props = new AiProperties();
        props.setSqlAnalystEnabled(true);

        DataSourceService ds = mock(DataSourceService.class);
        when(ds.list()).thenReturn(List.of(
                Map.of("id", 1L, "name", "主库", "ds_type", "POSTGRESQL", "host", "postgres", "database_name", "dc", "status", 1)
        ));
        var connInfo = new DataSourceConfigDto.ConnInfo(
                1L, "主库", "POSTGRESQL", "postgres", 5432, "dc", "ro", "secret", Map.of()
        );
        when(ds.getConnInfo(1L)).thenReturn(connInfo);

        // Simulate 150 tables returned in brief mode (exceeding normal MAX_LIST_ITEMS=100)
        List<ReadOnlySqlExecutor.TableSchemaInfo> manyTables = new ArrayList<>();
        for (int i = 1; i <= 150; i++) {
            manyTables.add(new ReadOnlySqlExecutor.TableSchemaInfo(
                    "public", "dwd_table_" + i, "TABLE", "表说明" + i, i * 1000L, List.of(), List.of()
            ));
        }

        ReadOnlySqlExecutor exec = mock(ReadOnlySqlExecutor.class);
        when(exec.supports("POSTGRESQL")).thenReturn(true);
        when(exec.dialect()).thenReturn("postgis");
        when(exec.describeSchema(eq(connInfo), any(ReadOnlySqlExecutor.SchemaFilter.class)))
                .thenReturn(new ReadOnlySqlExecutor.SchemaDescription("postgis", "PG 16", "3.4", manyTables, false));

        SqlSemanticService semantic = mock(SqlSemanticService.class);
        when(semantic.findTableNamesByKeyword(1L, "地名")).thenReturn(List.of("dwd_table_1"));
        when(semantic.searchMetricsByKeyword(1L, "地名")).thenReturn(List.of(
                new SqlSemanticService.SemanticMetricInfo(
                        1L, "标准地名总量", List.of("地名数"), "地名治理",
                        "COUNT(*)", "status = 'PUBLISHED'", List.of("dwd_table_1"), "条", "仅统计已发布"
                )
        ));
        when(semantic.loadForTables(eq(1L), eq("public"), anyCollection())).thenReturn(SqlSemanticService.SemanticBundle.empty());

        ReadOnlySqlService svc = new ReadOnlySqlService(
                ds, List.of(exec), new ReadOnlySqlGuard(), props, new AiAuditLogger(),
                mock(SqlWorkspaceBridge.class), mock(SqlAnalysisArtifacts.class)
        );
        svc.setSemanticService(semantic);
        new SqlAnalysisTools(registry, props, svc);

        ToolRegistry.ToolCallContext ctx = new ToolRegistry.ToolCallContext(
                "req-schema-1", 10L, "owner:10", "conversation", "conv-1", Set.of("sql_describe_schema"), false
        );

        Map<String, Object> rawRes = (Map<String, Object>) registry.findHandler("sql_describe_schema").orElseThrow()
                .handle(ctx, Map.of("includeColumns", false, "keyword", "地名", "limit", 400));

        ArgumentCaptor<ReadOnlySqlExecutor.SchemaFilter> filterCap = ArgumentCaptor.forClass(ReadOnlySqlExecutor.SchemaFilter.class);
        verify(exec).describeSchema(eq(connInfo), filterCap.capture());
        assertFalse(filterCap.getValue().includeColumns());
        assertEquals(400, filterCap.getValue().limit());
        assertEquals("地名", filterCap.getValue().keyword());
        assertEquals(List.of("dwd_table_1"), filterCap.getValue().tableNames());

        assertEquals(false, rawRes.get("includeColumns"));
        assertEquals(150, rawRes.get("tableCount"));
        List<Map<String, Object>> tables = (List<Map<String, Object>>) rawRes.get("tables");
        assertEquals(150, tables.size());
        assertFalse(tables.get(0).containsKey("columns"));
        assertNotNull(rawRes.get("matchedMetrics"));

        // Verify ResultProjector keeps all 150 brief catalog tables without truncating at 100
        ResultProjector projector = new ResultProjector();
        Map<String, Object> envelope = projector.ok("req-schema-1", rawRes, null);
        Map<String, Object> projectedData = (Map<String, Object>) envelope.get("data");
        assertTrue(projectedData.get("tables") instanceof List<?>);
        assertEquals(150, ((List<?>) projectedData.get("tables")).size());
    }

    @Test
    @SuppressWarnings("unchecked")
    void fullSchemaModeIncludesLargeTableIndexes() {
        AiProperties props = new AiProperties();
        props.setSqlAnalystEnabled(true);

        DataSourceService ds = mock(DataSourceService.class);
        when(ds.list()).thenReturn(List.of(
                Map.of("id", 1L, "name", "主库", "ds_type", "POSTGRESQL", "host", "postgres", "database_name", "dc", "status", 1)
        ));
        var connInfo = new DataSourceConfigDto.ConnInfo(
                1L, "主库", "POSTGRESQL", "postgres", 5432, "dc", "ro", "secret", Map.of()
        );
        when(ds.getConnInfo(1L)).thenReturn(connInfo);

        var largeTable = new ReadOnlySqlExecutor.TableSchemaInfo(
                "public", "dwd_place_standard", "TABLE", "标准地名表", 12_500_000L,
                List.of(new ReadOnlySqlExecutor.ColumnInfo("category_code", "varchar", false, false, "分类", null, null)),
                List.of("CREATE INDEX idx_place_category ON public.dwd_place_standard USING btree (category_code)")
        );
        ReadOnlySqlExecutor exec = mock(ReadOnlySqlExecutor.class);
        when(exec.supports("POSTGRESQL")).thenReturn(true);
        when(exec.dialect()).thenReturn("postgis");
        when(exec.describeSchema(eq(connInfo), any(ReadOnlySqlExecutor.SchemaFilter.class)))
                .thenReturn(new ReadOnlySqlExecutor.SchemaDescription("postgis", "PG 16", "3.4", List.of(largeTable), false));

        SqlSemanticService semantic = mock(SqlSemanticService.class);
        when(semantic.loadForTables(eq(1L), eq("public"), anyCollection())).thenReturn(SqlSemanticService.SemanticBundle.empty());

        ReadOnlySqlService svc = new ReadOnlySqlService(
                ds, List.of(exec), new ReadOnlySqlGuard(), props, new AiAuditLogger(),
                mock(SqlWorkspaceBridge.class), mock(SqlAnalysisArtifacts.class)
        );
        svc.setSemanticService(semantic);

        ToolRegistry.ToolCallContext ctx = new ToolRegistry.ToolCallContext(
                "req-schema-2", 10L, "owner:10", "conversation", "conv-1", Set.of("sql_describe_schema"), false
        );
        Map<String, Object> res = svc.describeSchema(ctx, 1L, "public", null, List.of("dwd_place_standard"), 10, true, null);
        List<Map<String, Object>> tables = (List<Map<String, Object>>) res.get("tables");
        assertEquals(1, tables.size());
        assertEquals(
                List.of("CREATE INDEX idx_place_category ON public.dwd_place_standard USING btree (category_code)"),
                tables.get(0).get("indexes")
        );
    }
}
