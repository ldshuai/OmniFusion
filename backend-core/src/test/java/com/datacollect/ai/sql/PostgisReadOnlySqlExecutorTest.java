package com.datacollect.ai.sql;

import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.sql.*;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PostgisReadOnlySqlExecutorTest {

    private final ReadOnlySqlGuard guard = new ReadOnlySqlGuard();
    private final DataSourceConfigDto.ConnInfo pgInfo = new DataSourceConfigDto.ConnInfo(
            1L, "平台主库", "POSTGRESQL", "postgres", 5432, "datacollect", "datacollect", "secret", Map.of()
    );

    @Test
    void supportsOnlyPostgresAndPostgis() {
        DataSourceService ds = mock(DataSourceService.class);
        PostgisReadOnlySqlExecutor executor = new PostgisReadOnlySqlExecutor(ds, guard);

        assertTrue(executor.supports("POSTGRESQL"));
        assertTrue(executor.supports("postgis"));
        assertTrue(executor.supports("PG"));
        assertFalse(executor.supports("MYSQL"));
        assertFalse(executor.supports("TRINO"));
        assertFalse(executor.supports(null));
    }

    @Test
    void enforcesReadOnlyTransactionTimeoutTruncationRedactionAndRollbackOnClose() throws Exception {
        DataSourceService ds = mock(DataSourceService.class);
        Connection conn = mock(Connection.class);
        Statement initStmt = mock(Statement.class);
        Statement queryStmt = mock(Statement.class);
        ResultSet rs = mock(ResultSet.class);
        ResultSetMetaData md = mock(ResultSetMetaData.class);

        when(ds.openJdbcConnection(pgInfo)).thenReturn(conn);
        when(conn.isClosed()).thenReturn(false);
        when(conn.createStatement()).thenReturn(initStmt, queryStmt);
        when(queryStmt.execute("SELECT id, password_enc, geom FROM ds_datasource")).thenReturn(true);
        when(queryStmt.getResultSet()).thenReturn(rs);

        when(rs.getMetaData()).thenReturn(md);
        when(md.getColumnCount()).thenReturn(3);
        when(md.getColumnLabel(1)).thenReturn("id");
        when(md.getColumnName(1)).thenReturn("id");
        when(md.getTableName(1)).thenReturn("ds_datasource");
        when(md.getColumnTypeName(1)).thenReturn("int8");

        when(md.getColumnLabel(2)).thenReturn("password_enc");
        when(md.getColumnName(2)).thenReturn("password_enc");
        when(md.getTableName(2)).thenReturn("ds_datasource");
        when(md.getColumnTypeName(2)).thenReturn("varchar");

        when(md.getColumnLabel(3)).thenReturn("geom");
        when(md.getColumnName(3)).thenReturn("geom");
        when(md.getTableName(3)).thenReturn("ds_datasource");
        when(md.getColumnTypeName(3)).thenReturn("geometry");

        String longWkb = "0101000020E6100000" + "A".repeat(220);
        when(rs.next()).thenReturn(true, true, true);
        when(rs.getObject(1)).thenReturn(1L, 2L, 3L);
        when(rs.getObject(2)).thenReturn("cipher-1", "cipher-2", "cipher-3");
        when(rs.getObject(3)).thenReturn(longWkb, "POINT(116 39)", "POINT(117 40)");

        PostgisReadOnlySqlExecutor executor = new PostgisReadOnlySqlExecutor(ds, guard);
        ReadOnlySqlExecutor.SqlQueryResult result = executor.executeJson(
                pgInfo, "SELECT id, password_enc, geom FROM ds_datasource", 2, 15);

        assertEquals("postgis", result.dialect());
        assertEquals(2, result.rowCount());
        assertTrue(result.truncated());
        assertEquals(List.of("password_enc"), result.redactedColumns());
        assertEquals(ReadOnlySqlGuard.REDACTED_VALUE, result.rows().get(0).get("password_enc"));
        assertTrue(String.valueOf(result.rows().get(0).get("geom")).endsWith("...(geometry truncated)"));
        assertTrue(result.notices().stream().anyMatch(n -> n.contains("单次返回上限")));
        assertTrue(result.notices().stream().anyMatch(n -> n.contains("空间几何列")));

        InOrder order = inOrder(conn, initStmt);
        order.verify(conn).setAutoCommit(false);
        order.verify(conn).setReadOnly(true);
        order.verify(initStmt).execute("SET TRANSACTION READ ONLY");
        order.verify(initStmt).execute("SET LOCAL statement_timeout = '15000ms'");
        order.verify(initStmt).execute("SET LOCAL lock_timeout = '3000ms'");

        verify(queryStmt).setQueryTimeout(15);
        verify(queryStmt).setMaxRows(3);
        verify(conn).rollback();
        verify(conn).close();
    }

    @Test
    void translatesTimeoutAndReadOnlyViolationSqlStates() throws Exception {
        DataSourceService ds = mock(DataSourceService.class);
        Connection conn = mock(Connection.class);
        Statement initStmt = mock(Statement.class);
        Statement queryStmt = mock(Statement.class);

        when(ds.openJdbcConnection(pgInfo)).thenReturn(conn);
        when(conn.isClosed()).thenReturn(false);
        when(conn.createStatement()).thenReturn(initStmt, queryStmt);
        when(queryStmt.execute(anyString())).thenThrow(new SQLException("canceling statement due to statement timeout", "57014"));

        PostgisReadOnlySqlExecutor executor = new PostgisReadOnlySqlExecutor(ds, guard);
        BusinessException timeoutEx = assertThrows(BusinessException.class,
                () -> executor.executeJson(pgInfo, "SELECT 1", 10, 5));
        assertEquals(408, timeoutEx.getCode());
        verify(conn).rollback();
    }
}
