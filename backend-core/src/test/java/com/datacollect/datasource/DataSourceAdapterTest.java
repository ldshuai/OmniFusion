package com.datacollect.datasource;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DataSourceAdapterTest {
    private final JdbcDataSourceAdapter jdbcAdapter = new JdbcDataSourceAdapter();

    @Test
    void testSupportsAllRequiredDialects() {
        for (String type : new String[]{"POSTGRESQL", "MYSQL", "ORACLE", "DAMENG", "HIVE", "ICEBERG", "TRINO"}) {
            assertTrue(jdbcAdapter.supports(type), "Should support " + type);
        }
    }

    @Test
    void testBuildJdbcUrls() {
        assertEquals("jdbc:postgresql://127.0.0.1:5432/testdb",
                jdbcAdapter.buildJdbcUrl(new DataSourceConfigDto.ConnInfo(1L, "pg", "POSTGRESQL", "127.0.0.1", 5432, "testdb", "u", "p", Map.of())));
        assertEquals("jdbc:dm://10.0.0.5:5236/SYSDBA",
                jdbcAdapter.buildJdbcUrl(new DataSourceConfigDto.ConnInfo(2L, "dm", "DAMENG", "10.0.0.5", null, "SYSDBA", "u", "p", Map.of())));
        assertEquals("jdbc:oracle:thin:@//10.0.0.6:1521/ORCL",
                jdbcAdapter.buildJdbcUrl(new DataSourceConfigDto.ConnInfo(3L, "ora", "ORACLE", "10.0.0.6", null, "ORCL", "u", "p", Map.of())));
        assertEquals("jdbc:hive2://10.0.0.7:10000/default",
                jdbcAdapter.buildJdbcUrl(new DataSourceConfigDto.ConnInfo(4L, "hive", "HIVE", "10.0.0.7", null, "default", "u", "p", Map.of())));
    }
}
