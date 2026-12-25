package com.datacollect.ai.sql;

import com.datacollect.common.BusinessException;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class ReadOnlySqlGuardTest {

    private final ReadOnlySqlGuard guard = new ReadOnlySqlGuard();

    @Test
    void allowsStandardSelectWithCteAndPlainExplain() {
        assertEquals("SELECT id, name FROM dwd_place_standard WHERE status = 1",
                guard.validateReadOnlySql("  SELECT id, name FROM dwd_place_standard WHERE status = 1; "));

        String cte = """
                WITH cat AS (
                    SELECT category, COUNT(*) AS cnt, ST_Area(ST_Union(geom)) AS total_area
                    FROM dwd_place_standard
                    GROUP BY category
                )
                SELECT * FROM cat ORDER BY cnt DESC LIMIT 20
                """;
        assertDoesNotThrow(() -> guard.validateReadOnlySql(cte));

        assertDoesNotThrow(() -> guard.validateReadOnlySql("EXPLAIN SELECT count(*) FROM dwd_place_standard"));
        assertDoesNotThrow(() -> guard.validateReadOnlySql("SELECT 1 UNION ALL SELECT 2"));
    }

    @Test
    void rejectsDmlDdlAndMultiStatement() {
        List<String> forbidden = List.of(
                "INSERT INTO dwd_place_standard(name) VALUES ('x')",
                "UPDATE dwd_place_standard SET name = 'x' WHERE id = 1",
                "DELETE FROM dwd_place_standard WHERE id = 1",
                "DROP TABLE dwd_place_standard",
                "ALTER TABLE dwd_place_standard ADD COLUMN x INT",
                "TRUNCATE TABLE dwd_place_standard",
                "CREATE TABLE tmp_x (id INT)",
                "SELECT 1; DELETE FROM sys_user",
                "SELECT * INTO tmp_copy FROM dwd_place_standard"
        );
        for (String sql : forbidden) {
            BusinessException ex = assertThrows(BusinessException.class, () -> guard.validateReadOnlySql(sql),
                    "Should reject: " + sql);
            assertTrue(ex.getCode() == 400 || ex.getCode() == 403, "Unexpected code for " + sql + ": " + ex.getCode());
        }
    }

    @Test
    void rejectsExplainAnalyzeRowLocksAndDangerousFunctions() {
        List<String> forbidden = List.of(
                "EXPLAIN ANALYZE SELECT count(*) FROM dwd_place_standard",
                "SELECT * FROM dwd_place_standard FOR UPDATE",
                "SELECT * FROM dwd_place_standard FOR SHARE",
                "SELECT pg_sleep(10)",
                "SELECT pg_catalog.pg_read_file('/etc/passwd')",
                "SELECT lo_import('/etc/passwd')",
                "SELECT dblink('host=127.0.0.1', 'SELECT 1')",
                "SELECT pg_terminate_backend(123)",
                "SELECT set_config('statement_timeout', '0', false)",
                "SELECT * FROM (SELECT pg_advisory_lock(1)) t"
        );
        for (String sql : forbidden) {
            BusinessException ex = assertThrows(BusinessException.class, () -> guard.validateReadOnlySql(sql),
                    "Should reject: " + sql);
            assertEquals(403, ex.getCode(), "Expected 403 for: " + sql);
        }
    }

    @Test
    void redactsExplicitTableColumnsAndSensitiveKeywords() {
        List<ReadOnlySqlGuard.ColumnIdentity> cols = List.of(
                new ReadOnlySqlGuard.ColumnIdentity("ds_datasource", "id", "id"),
                new ReadOnlySqlGuard.ColumnIdentity("ds_datasource", "name", "name"),
                new ReadOnlySqlGuard.ColumnIdentity("ds_datasource", "password_enc", "password_enc"),
                new ReadOnlySqlGuard.ColumnIdentity("ds_datasource", "extra_props", "props_alias"),
                new ReadOnlySqlGuard.ColumnIdentity("custom_table", "api_token", "api_token")
        );
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", 1L);
        row.put("name", "platform-main");
        row.put("password_enc", "SM4_CIPHER");
        row.put("props_alias", "{\"secret\":\"abc\"}");
        row.put("api_token", "tok_123");

        Set<String> redacted = new LinkedHashSet<>();
        Map<String, Object> out = guard.redactRow(cols, row, redacted);

        assertEquals(1L, out.get("id"));
        assertEquals("platform-main", out.get("name"));
        assertEquals(ReadOnlySqlGuard.REDACTED_VALUE, out.get("password_enc"));
        assertEquals(ReadOnlySqlGuard.REDACTED_VALUE, out.get("props_alias"));
        assertEquals(ReadOnlySqlGuard.REDACTED_VALUE, out.get("api_token"));
        assertEquals(Set.of("password_enc", "props_alias", "api_token"), redacted);
    }
}
