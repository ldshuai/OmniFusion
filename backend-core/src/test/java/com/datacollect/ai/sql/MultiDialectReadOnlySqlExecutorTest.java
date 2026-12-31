package com.datacollect.ai.sql;

import com.datacollect.ai.AiAuditLogger;
import com.datacollect.ai.AiProperties;
import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.governance.mcp.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.io.StringReader;
import java.sql.*;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class MultiDialectReadOnlySqlExecutorTest {

    private final ReadOnlySqlGuard guard = new ReadOnlySqlGuard();

    @Test
    void dialectGuardBlocksMysqlOracleDamengDangerousFunctionsAndClauses() {
        // MySQL dangerous functions & clauses
        assertEquals(403, assertThrows(BusinessException.class,
                () -> guard.validateReadOnlySql("SELECT SLEEP(5)", "mysql")).getCode());
        assertEquals(403, assertThrows(BusinessException.class,
                () -> guard.validateReadOnlySql("SELECT LOAD_FILE('/etc/passwd')", "mysql")).getCode());
        assertEquals(403, assertThrows(BusinessException.class,
                () -> guard.validateReadOnlySql("SELECT BENCHMARK(1000000, MD5('x'))", "mysql")).getCode());
        assertEquals(403, assertThrows(BusinessException.class,
                () -> guard.validateReadOnlySql("SELECT GET_LOCK('k', 10)", "mysql")).getCode());
        assertEquals(403, assertThrows(BusinessException.class,
                () -> guard.validateReadOnlySql("SELECT * FROM users INTO OUTFILE '/tmp/a.csv'", "mysql")).getCode());
        assertEquals(403, assertThrows(BusinessException.class,
                () -> guard.validateReadOnlySql("SELECT * FROM users LOCK IN SHARE MODE", "mysql")).getCode());

        // Quoted literal containing 'INTO OUTFILE' must still pass
        assertDoesNotThrow(() -> guard.validateReadOnlySql("SELECT 'INTO OUTFILE' AS note FROM users", "mysql"));

        // Oracle / Dameng system packages & admin functions
        assertEquals(403, assertThrows(BusinessException.class,
                () -> guard.validateReadOnlySql("SELECT DBMS_LOCK.SLEEP(5) FROM DUAL", "oracle")).getCode());
        assertEquals(403, assertThrows(BusinessException.class,
                () -> guard.validateReadOnlySql("SELECT UTL_FILE.FOPEN('DIR', 'a.txt', 'r') FROM DUAL", "oracle")).getCode());
        assertEquals(403, assertThrows(BusinessException.class,
                () -> guard.validateReadOnlySql("SELECT UTL_HTTP.REQUEST('http://127.0.0.1') FROM DUAL", "dameng")).getCode());
        assertEquals(403, assertThrows(BusinessException.class,
                () -> guard.validateReadOnlySql("SELECT SF_SET_SYSTEM_PARA_VALUE('MAX_SESSIONS', 200) FROM DUAL", "dameng")).getCode());

        // Legitimate analytical queries pass across dialects
        assertDoesNotThrow(() -> guard.validateReadOnlySql(
                "WITH agg AS (SELECT dept, COUNT(*) AS cnt FROM emp GROUP BY dept) SELECT * FROM agg ORDER BY cnt DESC",
                "oracle"));
    }

    @Test
    void mysqlExecutorEnforcesReadOnlySessionMaxExecutionTimeAndRollback() throws Exception {
        DataSourceService ds = mock(DataSourceService.class);
        Connection conn = mock(Connection.class);
        Statement initStmt = mock(Statement.class);
        Statement queryStmt = mock(Statement.class);
        ResultSet rs = mock(ResultSet.class);
        ResultSetMetaData md = mock(ResultSetMetaData.class);

        var mysqlInfo = new DataSourceConfigDto.ConnInfo(
                2L, "业务MySQL", "MYSQL", "10.0.0.2", 3306, "biz_db", "ro_user", "secret", Map.of()
        );
        when(ds.openJdbcConnection(mysqlInfo)).thenReturn(conn);
        when(conn.isClosed()).thenReturn(false);
        when(conn.createStatement()).thenReturn(initStmt, queryStmt);
        when(queryStmt.execute("SELECT region, COUNT(*) AS cnt FROM orders GROUP BY region")).thenReturn(true);
        when(queryStmt.getResultSet()).thenReturn(rs);

        when(rs.getMetaData()).thenReturn(md);
        when(md.getColumnCount()).thenReturn(2);
        when(md.getColumnLabel(1)).thenReturn("region");
        when(md.getColumnName(1)).thenReturn("region");
        when(md.getTableName(1)).thenReturn("orders");
        when(md.getColumnTypeName(1)).thenReturn("VARCHAR");
        when(md.getColumnLabel(2)).thenReturn("cnt");
        when(md.getColumnName(2)).thenReturn("cnt");
        when(md.getTableName(2)).thenReturn("orders");
        when(md.getColumnTypeName(2)).thenReturn("BIGINT");

        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn("华东");
        when(rs.getObject(2)).thenReturn(99L);

        MysqlReadOnlySqlExecutor executor = new MysqlReadOnlySqlExecutor(ds, guard);
        assertTrue(executor.supports("MYSQL"));
        assertTrue(executor.supports("mariadb"));
        assertFalse(executor.supports("HIVE"));

        ReadOnlySqlExecutor.SqlQueryResult res = executor.executeJson(
                mysqlInfo, "SELECT region, COUNT(*) AS cnt FROM orders GROUP BY region", 20, 15);

        assertEquals("mysql", res.dialect());
        assertEquals(1, res.rowCount());
        assertEquals("华东", res.rows().get(0).get("region"));

        InOrder order = inOrder(conn, initStmt);
        order.verify(conn).setAutoCommit(false);
        order.verify(conn).setReadOnly(true);
        order.verify(initStmt).execute("SET SESSION TRANSACTION READ ONLY");
        order.verify(initStmt).execute("SET SESSION MAX_EXECUTION_TIME = 15000");
        verify(conn).rollback();
        verify(conn).close();
    }

    @Test
    void trinoExecutorSkipsTransactionsAndSetsQueryMaxRunTime() throws Exception {
        DataSourceService ds = mock(DataSourceService.class);
        Connection conn = mock(Connection.class);
        Statement initStmt = mock(Statement.class);
        Statement queryStmt = mock(Statement.class);
        ResultSet rs = mock(ResultSet.class);
        ResultSetMetaData md = mock(ResultSetMetaData.class);

        var trinoInfo = new DataSourceConfigDto.ConnInfo(
                3L, "湖仓Trino", "ICEBERG", "10.0.0.3", 8080, "iceberg", "analyst", "", Map.of("schema", "dwd")
        );
        when(ds.openJdbcConnection(trinoInfo)).thenReturn(conn);
        when(conn.createStatement()).thenReturn(initStmt, queryStmt);
        when(queryStmt.execute("SELECT 1 AS ok")).thenReturn(true);
        when(queryStmt.getResultSet()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(md);
        when(md.getColumnCount()).thenReturn(1);
        when(md.getColumnLabel(1)).thenReturn("ok");
        when(md.getColumnName(1)).thenReturn("ok");
        when(md.getTableName(1)).thenReturn("");
        when(md.getColumnTypeName(1)).thenReturn("integer");
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn(1);

        TrinoReadOnlySqlExecutor executor = new TrinoReadOnlySqlExecutor(ds, guard);
        assertTrue(executor.supports("TRINO"));
        assertTrue(executor.supports("ICEBERG"));
        assertFalse(executor.supports("HIVE"));

        ReadOnlySqlExecutor.SqlQueryResult res = executor.executeJson(trinoInfo, "SELECT 1 AS ok", 10, 20);

        assertEquals("trino", res.dialect());
        assertEquals(1, res.rowCount());
        verify(initStmt).execute("SET SESSION query_max_run_time = '20s'");
        verify(conn, never()).setAutoCommit(false);
        verify(conn, never()).rollback();
        verify(conn).close();
    }

    @Test
    void oracleAndDamengSetReadOnlyAsFirstStatementAndNormalizeClobBlobAndSystemSchemas() throws Exception {
        DataSourceService ds = mock(DataSourceService.class);
        Connection conn = mock(Connection.class);
        Statement initStmt = mock(Statement.class);
        Statement queryStmt = mock(Statement.class);
        ResultSet rs = mock(ResultSet.class);
        ResultSetMetaData md = mock(ResultSetMetaData.class);
        Clob clob = mock(Clob.class);
        Blob blob = mock(Blob.class);

        var oracleInfo = new DataSourceConfigDto.ConnInfo(
                4L, "Oracle库", "ORACLE", "10.0.0.4", 1521, "orcl", "app_ro", "secret", Map.of()
        );
        when(ds.openJdbcConnection(oracleInfo)).thenReturn(conn);
        when(conn.isClosed()).thenReturn(false);
        when(conn.createStatement()).thenReturn(initStmt, queryStmt);
        when(queryStmt.execute("SELECT doc_text, raw_bin FROM docs")).thenReturn(true);
        when(queryStmt.getResultSet()).thenReturn(rs);

        when(rs.getMetaData()).thenReturn(md);
        when(md.getColumnCount()).thenReturn(2);
        when(md.getColumnLabel(1)).thenReturn("DOC_TEXT");
        when(md.getColumnName(1)).thenReturn("DOC_TEXT");
        when(md.getTableName(1)).thenReturn("DOCS");
        when(md.getColumnTypeName(1)).thenReturn("CLOB");
        when(md.getColumnLabel(2)).thenReturn("RAW_BIN");
        when(md.getColumnName(2)).thenReturn("RAW_BIN");
        when(md.getTableName(2)).thenReturn("DOCS");
        when(md.getColumnTypeName(2)).thenReturn("BLOB");

        when(clob.getCharacterStream()).thenReturn(new StringReader("Oracle大文本内容"));
        when(blob.length()).thenReturn(256L);
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn(clob);
        when(rs.getObject(2)).thenReturn(blob);

        OracleReadOnlySqlExecutor oracleExecutor = new OracleReadOnlySqlExecutor(ds, guard);
        ReadOnlySqlExecutor.SqlQueryResult res = oracleExecutor.executeJson(
                oracleInfo, "SELECT doc_text, raw_bin FROM docs", 10, 15);

        assertEquals("oracle", res.dialect());
        assertEquals("Oracle大文本内容", res.rows().get(0).get("DOC_TEXT"));
        assertEquals("<blob:256 bytes>", res.rows().get(0).get("RAW_BIN"));

        InOrder order = inOrder(conn, initStmt);
        order.verify(conn).setAutoCommit(false);
        order.verify(initStmt).execute("SET TRANSACTION READ ONLY");
        verify(conn).rollback();

        // System schema SYS should return empty tables list without querying ALL_TABLES
        Connection metaConn = mock(Connection.class);
        Statement metaInit = mock(Statement.class);
        when(ds.openJdbcConnection(oracleInfo)).thenReturn(metaConn);
        when(metaConn.isClosed()).thenReturn(false);
        when(metaConn.createStatement()).thenReturn(metaInit);
        ReadOnlySqlExecutor.SchemaDescription sysDesc = oracleExecutor.describeSchema(
                oracleInfo, new ReadOnlySqlExecutor.SchemaFilter("SYS", null, null, 30));
        assertTrue(sysDesc.tables().isEmpty());
        verify(metaConn, never()).prepareStatement(anyString());

        // Dameng supports check & first-statement read-only transaction
        var dmInfo = new DataSourceConfigDto.ConnInfo(
                5L, "达梦库", "DAMENG", "10.0.0.5", 5236, "dm", "biz_ro", "secret", Map.of()
        );
        Connection dmConn = mock(Connection.class);
        Statement dmInit = mock(Statement.class);
        when(ds.openJdbcConnection(dmInfo)).thenReturn(dmConn);
        when(dmConn.isClosed()).thenReturn(false);
        when(dmConn.createStatement()).thenReturn(dmInit);
        DamengReadOnlySqlExecutor dmExecutor = new DamengReadOnlySqlExecutor(ds, guard);
        assertTrue(dmExecutor.supports("DAMENG"));
        assertTrue(dmExecutor.supports("DM8"));
        assertFalse(dmExecutor.supports("HIVE"));
        ReadOnlySqlExecutor.SchemaDescription dmSys = dmExecutor.describeSchema(
                dmInfo, new ReadOnlySqlExecutor.SchemaFilter("CTISYS", null, null, 30));
        assertTrue(dmSys.tables().isEmpty());
        InOrder dmOrder = inOrder(dmConn, dmInit);
        dmOrder.verify(dmConn).setAutoCommit(false);
        dmOrder.verify(dmInit).execute("SET TRANSACTION READ ONLY");
    }

    @Test
    @SuppressWarnings("unchecked")
    void serviceRoutesAllFiveDialectsAndMarksHiveUnsupported() {
        DataSourceService ds = mock(DataSourceService.class);
        when(ds.list()).thenReturn(List.of(
                Map.of("id", 1L, "name", "主库", "ds_type", "POSTGRESQL", "host", "postgres", "database_name", "dc", "status", 1),
                Map.of("id", 2L, "name", "MySQL", "ds_type", "MYSQL", "host", "m", "database_name", "biz", "status", 1),
                Map.of("id", 3L, "name", "Trino", "ds_type", "TRINO", "host", "t", "database_name", "ice", "status", 1),
                Map.of("id", 4L, "name", "达梦", "ds_type", "DAMENG", "host", "d", "database_name", "dm", "status", 1),
                Map.of("id", 5L, "name", "Oracle", "ds_type", "ORACLE", "host", "o", "database_name", "orcl", "status", 1),
                Map.of("id", 6L, "name", "Hive", "ds_type", "HIVE", "host", "h", "database_name", "dw", "status", 1)
        ));

        AiProperties props = new AiProperties();
        props.setSqlAnalystEnabled(true);
        List<ReadOnlySqlExecutor> executors = List.of(
                new PostgisReadOnlySqlExecutor(ds, guard),
                new MysqlReadOnlySqlExecutor(ds, guard),
                new TrinoReadOnlySqlExecutor(ds, guard),
                new DamengReadOnlySqlExecutor(ds, guard),
                new OracleReadOnlySqlExecutor(ds, guard)
        );
        ReadOnlySqlService svc = new ReadOnlySqlService(
                ds, executors, guard, props, new AiAuditLogger(),
                mock(SqlWorkspaceBridge.class), mock(SqlAnalysisArtifacts.class)
        );

        ToolRegistry.ToolCallContext ctx = new ToolRegistry.ToolCallContext(
                "req-1", 1L, "owner:1", "conversation", "conv-1", Set.of("sql_list_datasources"), false);
        Map<String, Object> list = svc.listDatasources(ctx);
        List<Map<String, Object>> items = (List<Map<String, Object>>) list.get("items");

        assertEquals(6, items.size());
        assertEquals(true, items.get(0).get("supported"));
        assertEquals("postgis", items.get(0).get("dialect"));
        assertEquals(true, items.get(1).get("supported"));
        assertEquals("mysql", items.get(1).get("dialect"));
        assertEquals(true, items.get(2).get("supported"));
        assertEquals("trino", items.get(2).get("dialect"));
        assertEquals(true, items.get(3).get("supported"));
        assertEquals("dameng", items.get(3).get("dialect"));
        assertEquals(true, items.get(4).get("supported"));
        assertEquals("oracle", items.get(4).get("dialect"));
        assertEquals(false, items.get(5).get("supported"));
        assertEquals("unsupported", items.get(5).get("dialect"));
    }
}
