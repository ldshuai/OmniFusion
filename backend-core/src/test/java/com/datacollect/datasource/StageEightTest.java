package com.datacollect.datasource;

import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.BusinessException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class StageEightTest {
    @Test
    void paginationUsesDatabaseSyntax() {
        assertEquals(" OFFSET 20 ROWS FETCH NEXT 10 ROWS ONLY", JdbcDataSourceAdapter.pageClause("ORACLE", 20, 10));
        assertEquals(" LIMIT 10 OFFSET 20", JdbcDataSourceAdapter.pageClause("DAMENG", 20, 10));
        assertEquals(" LIMIT 20, 10", JdbcDataSourceAdapter.pageClause("HIVE", 20, 10));
        for (String type : List.of("TRINO", "ICEBERG")) {
            assertEquals(" OFFSET 20 LIMIT 10", JdbcDataSourceAdapter.pageClause(type, 20, 10));
            var info = new DataSourceConfigDto.ConnInfo(1L, "test", type, "localhost", null, "iceberg/default", "u", "", Map.of());
            assertEquals("jdbc:trino://localhost:8080/iceberg/default", new JdbcDataSourceAdapter().buildJdbcUrl(info));
        }
    }

    @Test
    void driversLoadFromRuntimeClasspath() throws ClassNotFoundException {
        for (String driver : List.of("oracle.jdbc.OracleDriver", "dm.jdbc.driver.DmDriver",
                "org.apache.hive.jdbc.HiveDriver", "io.trino.jdbc.TrinoDriver")) {
            Class.forName(driver);
        }
    }

    @Test
    void taskAssignmentDoesNotGrantSubscriptionApproval() {
        var operator = new AuthPrincipal(5L, "operator", List.of("OPERATOR"), List.of());
        assertEquals(5L, AuthPrincipal.requireReviewer(operator, 5L));
        assertEquals(403, assertThrows(BusinessException.class, () -> AuthPrincipal.requireReviewer(operator, 7L)).getCode());
        assertEquals(403, assertThrows(BusinessException.class, () -> AuthPrincipal.requireReviewer(operator, null)).getCode());
        assertThrows(BusinessException.class, () -> AuthPrincipal.requireReviewer(null, null));
        for (String role : List.of("ADMIN", "AUDITOR")) {
            var reviewer = new AuthPrincipal(6L, "reviewer", List.of(role), List.of());
            assertEquals(6L, AuthPrincipal.requireReviewer(reviewer, null));
            assertEquals(6L, AuthPrincipal.requireReviewer(reviewer, 5L));
        }
    }
}
