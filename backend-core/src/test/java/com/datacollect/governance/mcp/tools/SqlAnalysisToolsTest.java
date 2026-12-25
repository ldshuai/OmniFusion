package com.datacollect.governance.mcp.tools;

import com.datacollect.ai.AiAuditLogger;
import com.datacollect.ai.AiProperties;
import com.datacollect.ai.sql.ReadOnlySqlExecutor;
import com.datacollect.ai.sql.ReadOnlySqlGuard;
import com.datacollect.ai.sql.ReadOnlySqlService;
import com.datacollect.ai.sql.SqlAnalysisArtifacts;
import com.datacollect.ai.sql.SqlWorkspaceBridge;
import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.governance.mcp.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SqlAnalysisToolsTest {

    private ToolRegistry loadedRegistry() {
        ToolRegistry registry = new ToolRegistry(new ObjectMapper());
        registry.loadCatalog();
        return registry;
    }

    private ToolRegistry.ToolCallContext testCtx() {
        return new ToolRegistry.ToolCallContext(
                "req-sql-1", 10L, "owner:10", "conversation", "conv-1",
                Set.of("sql_list_datasources", "sql_describe_schema", "sql_query_readonly"), false
        );
    }

    @Test
    void doesNotRegisterHandlersWhenFeatureDisabled() {
        ToolRegistry registry = loadedRegistry();
        AiProperties props = new AiProperties();
        props.setSqlAnalystEnabled(false);
        ReadOnlySqlService svc = mock(ReadOnlySqlService.class);

        new SqlAnalysisTools(registry, props, svc);

        assertFalse(registry.hasHandler("sql_list_datasources"));
        assertFalse(registry.hasHandler("sql_describe_schema"));
        assertFalse(registry.hasHandler("sql_query_readonly"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void registersHandlersAndExecutesReadOnlyQueryWithAuditWhenEnabled() throws Exception {
        ToolRegistry registry = loadedRegistry();
        AiProperties props = new AiProperties();
        props.setSqlAnalystEnabled(true);
        props.setSqlDefaultJsonRows(200);
        props.setSqlMaxJsonRows(1000);

        DataSourceService ds = mock(DataSourceService.class);
        when(ds.list()).thenReturn(List.of(
                Map.of("id", 1L, "name", "平台主库", "ds_type", "POSTGRESQL", "host", "postgres", "database_name", "datacollect", "status", 1),
                Map.of("id", 2L, "name", "外部MySQL", "ds_type", "MYSQL", "host", "mysql", "database_name", "biz", "status", 1)
        ));
        DataSourceConfigDto.ConnInfo mainConn = new DataSourceConfigDto.ConnInfo(
                1L, "平台主库", "POSTGRESQL", "postgres", 5432, "datacollect", "datacollect", "secret", Map.of()
        );
        when(ds.getConnInfo(1L)).thenReturn(mainConn);

        ReadOnlySqlExecutor fakeExecutor = mock(ReadOnlySqlExecutor.class);
        when(fakeExecutor.supports("POSTGRESQL")).thenReturn(true);
        when(fakeExecutor.supports("MYSQL")).thenReturn(false);
        when(fakeExecutor.dialect()).thenReturn("postgis");
        when(fakeExecutor.executeJson(eq(mainConn), eq("SELECT count(*) AS cnt FROM dwd_place_standard"), eq(50), eq(15)))
                .thenReturn(new ReadOnlySqlExecutor.SqlQueryResult(
                        "postgis",
                        "SELECT count(*) AS cnt FROM dwd_place_standard",
                        List.of(new ReadOnlySqlExecutor.ResultColumn("cnt", "cnt", "int8", "")),
                        List.of(Map.of("cnt", 42L)),
                        1,
                        false,
                        8L,
                        List.of(),
                        List.of()
                ));

        AiAuditLogger audit = new AiAuditLogger();
        ReadOnlySqlService svc = new ReadOnlySqlService(
                ds, List.of(fakeExecutor), new ReadOnlySqlGuard(), props, audit,
                mock(SqlWorkspaceBridge.class), mock(SqlAnalysisArtifacts.class));
        new SqlAnalysisTools(registry, props, svc);

        assertTrue(registry.hasHandler("sql_list_datasources"));
        assertTrue(registry.hasHandler("sql_describe_schema"));
        assertTrue(registry.hasHandler("sql_query_readonly"));
        assertTrue(registry.hasHandler("sql_export_to_workspace"));
        assertTrue(registry.hasHandler("sql_publish_outputs"));

        // 1. listDatasources marks platform main and supported flags
        Map<String, Object> listRes = (Map<String, Object>) registry.findHandler("sql_list_datasources").orElseThrow()
                .handle(testCtx(), Map.of());
        assertEquals(1L, listRes.get("defaultDatasourceId"));
        List<Map<String, Object>> items = (List<Map<String, Object>>) listRes.get("items");
        assertEquals(2, items.size());
        assertEquals(true, items.get(0).get("supported"));
        assertEquals(true, items.get(0).get("isPlatformMain"));
        assertEquals(false, items.get(1).get("supported"));

        // 2. queryReadOnly defaults to platform main and logs audit
        Map<String, Object> queryRes = (Map<String, Object>) registry.findHandler("sql_query_readonly").orElseThrow()
                .handle(testCtx(), Map.of("sql", "SELECT count(*) AS cnt FROM dwd_place_standard;", "maxRows", 50));
        assertEquals(1L, queryRes.get("datasourceId"));
        assertEquals(1, queryRes.get("rowCount"));
        assertEquals("SELECT count(*) AS cnt FROM dwd_place_standard", queryRes.get("executedSql"));

        // 3. guard blocks write SQL and records DENY audit
        assertThrows(BusinessException.class, () -> registry.findHandler("sql_query_readonly").orElseThrow()
                .handle(testCtx(), Map.of("sql", "DELETE FROM dwd_place_standard")));

        assertTrue(audit.recent().stream().anyMatch(e -> "sql_query_readonly".equals(e.tool()) && "ALLOW".equals(e.authzDecision())));
        assertTrue(audit.recent().stream().anyMatch(e -> "sql_query_readonly".equals(e.tool()) && "DENY".equals(e.authzDecision())));
    }
}
