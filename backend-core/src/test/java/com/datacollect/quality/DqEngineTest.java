package com.datacollect.quality;

import com.datacollect.common.BusinessException;
import com.datacollect.common.CryptoService;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.datasource.FileResourceService;
import com.datacollect.etl.DagModels.*;
import com.datacollect.etl.DagValidator;
import com.datacollect.etl.DuckDbEtlEngine;
import com.datacollect.etl.OperatorRegistry;
import com.datacollect.quality.engine.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DqEngineTest {

    @Test
    void testFourRelationalDialectsAndSafetyChecker() {
        assertEquals("\"amount\"", DqSqlDialect.POSTGRESQL.quoteIdent("amount"));
        assertEquals("`amount`", DqSqlDialect.MYSQL.quoteIdent("amount"));
        assertEquals("REGEXP_LIKE(CAST(\"code\" AS VARCHAR2(4000)), '^A')", DqSqlDialect.DAMENG.regexMatch("\"code\"", "^A"));
        assertTrue(DqSqlDialect.ORACLE.applyLimit("SELECT * FROM t", 50).contains("FETCH FIRST 50 ROWS ONLY"));
        assertTrue(DqSqlDialect.MYSQL.buildQuantileQuery("`t`", "`v`", 0.5, "").contains("PERCENT_RANK()"));

        assertEquals("SELECT * FROM sample_records WHERE amount < 0",
                SqlSafetyChecker.validateReadOnlySelect("SELECT * FROM sample_records WHERE amount < 0;"));
        assertThrows(BusinessException.class, () -> SqlSafetyChecker.validateReadOnlySelect("DELETE FROM sample_records"));
        assertThrows(BusinessException.class, () -> SqlSafetyChecker.validateReadOnlySelect("SELECT 1; DROP TABLE sample_records"));
        assertThrows(BusinessException.class, () -> SqlSafetyChecker.validateWhereClause("1=1; UPDATE sample_records SET amount=0"));
    }

    @Test
    void testPreCheckAndLeadingZeroPreservation() {
        assertTrue(DqRuleCompiler.validateSingleValue("RANGE", "500", Map.of("min", 0, "max", 1000)).valid());
        assertFalse(DqRuleCompiler.validateSingleValue("RANGE", "-5", Map.of("min", 0, "max", 1000)).valid());
        assertFalse(DqRuleCompiler.validateSingleValue("EMAIL", "not-an-email", Map.of()).valid());
        assertTrue(DqRuleCompiler.validateSingleValue("ENUM_SET", "ACTIVE", Map.of("values", List.of("ACTIVE", "INACTIVE"))).valid());
        assertFalse(DqRuleCompiler.validateSingleValue("ENUM_SET", "UNKNOWN", Map.of("values", List.of("ACTIVE", "INACTIVE"))).valid());

        // 确保字符串列前导零不会被误转成整数
        Object kept = DqRuleCompiler.convertValueByType("00123", "VARCHAR");
        assertEquals("00123", kept);
        assertInstanceOf(String.class, kept);

        Object num = DqRuleCompiler.convertValueByType("42", "BIGINT");
        assertEquals(42L, num);
    }

    @Test
    void testPushdownEngineCoversAll20Stage1AssertionsInDuckDb() throws Exception {
        DataSourceService dsMock = mock(DataSourceService.class);
        SqlPushdownEngine engine = new SqlPushdownEngine(dsMock);

        try (Connection duck = DriverManager.getConnection("jdbc:duckdb:"); Statement st = duck.createStatement()) {
            st.execute("CREATE TABLE dim_cust (id INT)");
            st.execute("INSERT INTO dim_cust VALUES (10), (20)");
            st.execute("""
                    CREATE TABLE test_orders (
                        id INT,
                        cust_id INT,
                        record_no VARCHAR,
                        phone VARCHAR,
                        email VARCHAR,
                        status VARCHAR,
                        net_amt DOUBLE,
                        tax_amt DOUBLE,
                        total_amt DOUBLE,
                        start_day VARCHAR,
                        end_day VARCHAR,
                        created_at TIMESTAMP
                    )
                    """);
            st.execute("""
                    INSERT INTO test_orders VALUES
                    (1, 10, 'REC-2026-0001', '13800138001', 'a@test.com', 'ACTIVE',   100.0, 10.0, 110.0, '2026-01-01', '2026-01-02', CURRENT_TIMESTAMP),
                    (2, 20, 'REC-2026-0002', '',            'bad_email',  'BAD',    200.0, 20.0, 250.0, '2026-01-05', '2026-01-03', CURRENT_TIMESTAMP),
                    (3, 99, 'REC-2026-0001', '13912345678', 'c@test.com', 'INACTIVE', -50.0,  0.0, -50.0, '2026-01-01', '2026-01-04', CURRENT_TIMESTAMP)
                    """);

            List<SqlPushdownEngine.CheckItemSpec> specs = List.of(
                    spec(0, "phone", "NOT_NULL", Map.of("allowWhitespace", false)),
                    spec(1, "net_amt", "RANGE", Map.of("min", 0, "max", 1000)),
                    spec(2, "record_no", "REGEX", Map.of("pattern", "^REC-\\d{4}-\\d{4}$")),
                    spec(3, "email", "EMAIL", Map.of()),
                    spec(4, "record_no", "UNIQUE", Map.of()),
                    spec(5, "status", "ENUM_SET", Map.of("values", List.of("ACTIVE", "INACTIVE"))),
                    spec(6, "phone", "LENGTH_RANGE", Map.of("minLen", 11, "maxLen", 11)),
                    spec(7, "start_day", "DATE_FORMAT", Map.of("minDate", "2025-01-01", "maxDate", "2027-01-01")),
                    spec(8, "", "COMPOUND_UNIQUE", Map.of("columns", List.of("record_no", "status"))),
                    spec(9, "", "COLUMN_COMPARE", Map.of("leftCol", "end_day", "op", ">=", "rightCol", "start_day")),
                    spec(10, "", "MULTICOLUMN_SUM", Map.of("sumCols", List.of("net_amt", "tax_amt"), "targetCol", "total_amt", "tolerance", 0.01)),
                    spec(11, "cust_id", "REFERENTIAL", Map.of("refTable", "dim_cust", "refColumn", "id")),
                    spec(12, "", "CUSTOM_SQL", Map.of("mode", "ERROR_ROWS", "sql", "SELECT * FROM ${table} WHERE net_amt < 0")),
                    spec(13, "", "SCHEMA_COLUMNS", Map.of("mode", "CONTAINS", "columns", List.of("id", "record_no", "total_amt"))),
                    spec(14, "total_amt", "SCHEMA_COL_TYPE", Map.of("expectedType", "NUMERIC")),
                    spec(15, "", "ROW_COUNT", Map.of("minRows", 1, "maxRows", 100)),
                    spec(16, "net_amt", "STAT_MEAN_RANGE", Map.of("min", 50, "max", 200)),
                    spec(17, "net_amt", "STAT_STDDEV_RANGE", Map.of("min", 0, "max", 500)),
                    spec(18, "net_amt", "STAT_QUANTILE_RANGE", Map.of("quantile", 0.5, "min", 50, "max", 150)),
                    spec(19, "status", "STAT_DISTINCT_RATIO", Map.of("minRatio", 0.5, "maxRatio", 1.0)),
                    spec(20, "created_at", "FRESHNESS", Map.of("maxLagMinutes", 60))
            );

            List<SqlPushdownEngine.CheckItemOutcome> outcomes = engine.executeInDuckDb(duck, "test_orders", specs, 50);
            assertEquals(21, outcomes.size());

            assertEquals(1, outcomes.get(0).errorRows());  // phone empty
            assertEquals(1, outcomes.get(1).errorRows());  // net_amt = -50
            assertEquals(0, outcomes.get(2).errorRows());  // record_no regex ok
            assertEquals(1, outcomes.get(3).errorRows());  // bad_email
            assertEquals(2, outcomes.get(4).errorRows());  // REC-2026-0001 duplicated (2 rows)
            assertEquals(1, outcomes.get(5).errorRows());  // status = BAD
            assertEquals(1, outcomes.get(6).errorRows());  // phone length != 11
            assertEquals(0, outcomes.get(7).errorRows());  // date ok
            assertEquals(0, outcomes.get(8).errorRows());  // (record_no, status) unique
            assertEquals(1, outcomes.get(9).errorRows());  // end_day < start_day on row 2
            assertEquals(1, outcomes.get(10).errorRows()); // 200 + 20 != 250
            assertEquals(1, outcomes.get(11).errorRows()); // cust_id = 99 orphan
            assertEquals(1, outcomes.get(12).errorRows()); // custom sql net_amt < 0
            assertTrue(outcomes.get(13).passed());         // schema columns ok
            assertTrue(outcomes.get(14).passed());         // schema col type numeric ok
            assertTrue(outcomes.get(15).passed());         // row_count = 3
            assertTrue(outcomes.get(16).passed());         // mean = 83.33
            assertTrue(outcomes.get(17).passed());         // stddev
            assertTrue(outcomes.get(18).passed());         // median = 100
            assertTrue(outcomes.get(19).passed());         // distinct ratio = 1.0
            assertTrue(outcomes.get(20).passed());         // freshness ok
        }
    }

    @Test
    void testEtlQualityGateBlockAndQuarantine() {
        OperatorRegistry reg = new OperatorRegistry();
        DagValidator validator = new DagValidator(reg);
        DataSourceService dsMock = mock(DataSourceService.class);
        FileResourceService fileMock = mock(FileResourceService.class);
        CryptoService crypto = new CryptoService("0123456789abcdeffedcba9876543210");

        List<Map<String, Object>> sampleRows = List.of(
                new LinkedHashMap<>(Map.of("id", 1, "phone", "13800138001", "amount", 1000.0)),
                new LinkedHashMap<>(Map.of("id", 2, "phone", "", "amount", -50.0)),
                new LinkedHashMap<>(Map.of("id", 3, "phone", "13912345678", "amount", 500.0))
        );
        when(dsMock.executeSql(anyLong(), anyString())).thenReturn(Map.of("type", "QUERY", "rows", sampleRows));

        DuckDbEtlEngine engine = new DuckDbEtlEngine(
                validator, dsMock, fileMock, crypto, new ObjectMapper(), "http://localhost:18000", "tok");
        String inlineRules = "[{\"columnName\":\"phone\",\"ruleType\":\"NOT_NULL\",\"weight\":50},{\"columnName\":\"amount\",\"ruleType\":\"RANGE\",\"config\":{\"min\":0,\"max\":10000},\"weight\":50}]";

        // 1. BLOCK 模式应阻断任务
        DagDefinition blockDag = new DagDefinition("1.0", List.of(
                new DagNode("n1", "table_input", "表输入", new Position(0, 0), Map.of("datasourceId", 1, "tableName", "sample_records")),
                new DagNode("n2", "quality_gate", "质量门禁", new Position(200, 0),
                        Map.of("inlineRulesJson", inlineRules, "scoreThreshold", 95, "failAction", "BLOCK"))
        ), List.of(new DagEdge("e1", "n1", "n2", "out", "in")));

        RunResult blockRes = engine.execute(blockDag, true, 50, null);
        assertFalse(blockRes.success());
        assertTrue(blockRes.errorMessage().contains("质量门禁阻断"));

        // 2. QUARANTINE 模式应放行 2 条合规行，隔离 1 条违规行
        DagDefinition qDag = new DagDefinition("1.0", List.of(
                new DagNode("n1", "table_input", "表输入", new Position(0, 0), Map.of("datasourceId", 1, "tableName", "sample_records")),
                new DagNode("n2", "quality_gate", "质量门禁隔离", new Position(200, 0),
                        Map.of("inlineRulesJson", inlineRules, "scoreThreshold", 95, "failAction", "QUARANTINE"))
        ), List.of(new DagEdge("e1", "n1", "n2", "out", "in")));

        RunResult qRes = engine.execute(qDag, true, 50, null);
        assertTrue(qRes.success(), "Quarantine should succeed, err=" + qRes.errorMessage());
        assertEquals(2L, qRes.nodes().get(1).outRows());
    }

    private static SqlPushdownEngine.CheckItemSpec spec(int idx, String col, String ruleType, Map<String, Object> cfg) {
        return new SqlPushdownEngine.CheckItemSpec(
                idx, 1L, "test_orders", "id", col, (long) (idx + 1), ruleType, ruleType,
                DqRuleCatalog.inferRuleLevel(ruleType), "WARN", 1.0, 5.0, 10.0, cfg);
    }
}
