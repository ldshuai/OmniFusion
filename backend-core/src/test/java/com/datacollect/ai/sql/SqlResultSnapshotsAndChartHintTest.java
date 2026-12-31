package com.datacollect.ai.sql;

import com.datacollect.governance.mcp.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SqlResultSnapshotsAndChartHintTest {

    @Test
    void infersKpiForSingleRowMetricSummary() {
        var cols = List.of(
                new ReadOnlySqlExecutor.ResultColumn("total_count", "total_count", "int8", "dwd_place_standard"),
                new ReadOnlySqlExecutor.ResultColumn("avg_area", "avg_area", "float8", "dwd_place_standard")
        );
        List<Map<String, Object>> rows = List.of(Map.of("total_count", 12500L, "avg_area", 42.6));

        Map<String, Object> hint = SqlChartHintInferrer.infer(cols, rows, "SELECT count(*) AS total_count, avg(area) AS avg_area FROM dwd_place_standard");

        assertEquals("kpi", hint.get("recommendedType"));
        assertEquals(List.of("kpi", "table"), hint.get("supportedTypes"));
        assertEquals(List.of("total_count", "avg_area"), hint.get("yFields"));
        assertEquals(false, hint.get("exploratory"));
    }

    @Test
    void infersLineChartForTimeSeriesData() {
        var cols = List.of(
                new ReadOnlySqlExecutor.ResultColumn("stat_month", "stat_month", "varchar", ""),
                new ReadOnlySqlExecutor.ResultColumn("cnt", "cnt", "int8", "")
        );
        List<Map<String, Object>> rows = List.of(
                Map.of("stat_month", "2026-01", "cnt", 120),
                Map.of("stat_month", "2026-02", "cnt", 185),
                Map.of("stat_month", "2026-03", "cnt", 210)
        );

        Map<String, Object> hint = SqlChartHintInferrer.infer(cols, rows, "SELECT to_char(created_at,'YYYY-MM') AS stat_month, count(*) AS cnt FROM t GROUP BY 1");

        assertEquals("line", hint.get("recommendedType"));
        assertEquals("stat_month", hint.get("xField"));
        assertEquals(List.of("cnt"), hint.get("yFields"));
        assertTrue(((List<?>) hint.get("supportedTypes")).contains("bar"));
    }

    @Test
    void infersBarAndPieSupportForCategoryAggregation() {
        var cols = List.of(
                new ReadOnlySqlExecutor.ResultColumn("category", "category", "varchar", ""),
                new ReadOnlySqlExecutor.ResultColumn("cnt", "cnt", "int8", "")
        );
        List<Map<String, Object>> rows = List.of(
                Map.of("category", "水系", "cnt", 320),
                Map.of("category", "居民点", "cnt", 510),
                Map.of("category", "交通", "cnt", 170)
        );

        Map<String, Object> hint = SqlChartHintInferrer.infer(cols, rows, "SELECT category, count(*) AS cnt FROM dwd_place_standard GROUP BY category");

        assertEquals("bar", hint.get("recommendedType"));
        assertEquals("category", hint.get("xField"));
        assertEquals(List.of("cnt"), hint.get("yFields"));
        assertTrue(((List<?>) hint.get("supportedTypes")).contains("pie"));
    }

    @Test
    void marksSmallSelectStarPreviewAsExploratoryTable() {
        var cols = List.of(
                new ReadOnlySqlExecutor.ResultColumn("id", "id", "int8", ""),
                new ReadOnlySqlExecutor.ResultColumn("name", "name", "varchar", ""),
                new ReadOnlySqlExecutor.ResultColumn("code", "code", "varchar", ""),
                new ReadOnlySqlExecutor.ResultColumn("geom", "geom", "geometry", ""),
                new ReadOnlySqlExecutor.ResultColumn("remark", "remark", "text", "")
        );
        List<Map<String, Object>> rows = List.of(
                Map.of("id", 1L, "name", "甲", "code", "A1", "geom", "[geometry]", "remark", "无"),
                Map.of("id", 2L, "name", "乙", "code", "A2", "geom", "[geometry]", "remark", "无")
        );

        Map<String, Object> hint = SqlChartHintInferrer.infer(cols, rows, "SELECT * FROM dwd_place_standard LIMIT 3");

        assertEquals("table", hint.get("recommendedType"));
        assertEquals(true, hint.get("exploratory"));
    }

    @Test
    void recordsSnapshotForValidRunAndSkipsExplainQueries() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ObjectMapper mapper = new ObjectMapper();
        SqlResultSnapshots snapshots = new SqlResultSnapshots(jdbc, mapper);

        UUID runId = UUID.randomUUID();
        UUID convId = UUID.randomUUID();
        ToolRegistry.ToolCallContext ctx = new ToolRegistry.ToolCallContext(
                runId.toString(), 7L, "owner:7", "conversation", convId.toString(), Set.of("sql_query_readonly"), false
        );

        // 1. EXPLAIN query should be ignored without touching DB
        var explainQr = new ReadOnlySqlExecutor.SqlQueryResult(
                "postgis", "EXPLAIN SELECT 1",
                List.of(new ReadOnlySqlExecutor.ResultColumn("QUERY PLAN", "QUERY PLAN", "text", "")),
                List.of(Map.of("QUERY PLAN", "Result")), 1, false, 2L, List.of(), List.of()
        );
        assertTrue(snapshots.recordIfApplicable(ctx, 1L, "平台主库", explainQr, Map.of("recommendedType", "table")).isEmpty());
        verifyNoInteractions(jdbc);

        // 2. Normal query persists snapshot and enforces per-run retention limit
        when(jdbc.queryForObject(contains("SELECT EXISTS"), eq(Boolean.class), eq(runId), eq(convId), eq(7L)))
                .thenReturn(true);

        var qr = new ReadOnlySqlExecutor.SqlQueryResult(
                "postgis", "SELECT category, count(*) AS cnt FROM dwd_place_standard GROUP BY category",
                List.of(
                        new ReadOnlySqlExecutor.ResultColumn("category", "category", "varchar", ""),
                        new ReadOnlySqlExecutor.ResultColumn("cnt", "cnt", "int8", "")
                ),
                List.of(Map.of("category", "水系", "cnt", 12), Map.of("category", "山峰", "cnt", 9)),
                2, false, 14L, List.of(), List.of()
        );
        Map<String, Object> hint = SqlChartHintInferrer.infer(qr.columns(), qr.rows(), qr.executedSql());
        Optional<Map<String, Object>> recorded = snapshots.recordIfApplicable(ctx, 1L, "平台主库", qr, hint);

        assertTrue(recorded.isPresent());
        assertEquals("bar", ((Map<?, ?>) recorded.get().get("chartHint")).get("recommendedType"));
        assertEquals(2, recorded.get().get("rowCount"));
        verify(jdbc, times(1)).update(contains("INSERT INTO ai_sql_result_snapshot"), any(Object[].class));
        verify(jdbc, times(1)).update(contains("DELETE FROM ai_sql_result_snapshot"), eq(runId), eq(runId), eq(5));
    }
}
