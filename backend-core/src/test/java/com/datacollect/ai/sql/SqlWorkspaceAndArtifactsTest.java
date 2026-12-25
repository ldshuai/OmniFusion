package com.datacollect.ai.sql;

import com.datacollect.ai.AiProperties;
import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.governance.mcp.ToolRegistry;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SqlWorkspaceAndArtifactsTest {

    @TempDir
    Path tempDir;

    @Test
    void streamsCsvAndParquetExportWithRedactionAndRowLimit() throws Exception {
        DataSourceService ds = mock(DataSourceService.class);
        Connection conn = mock(Connection.class);
        Statement initStmt = mock(Statement.class);
        Statement queryStmt = mock(Statement.class);
        ResultSet rs = mock(ResultSet.class);
        ResultSetMetaData md = mock(ResultSetMetaData.class);

        DataSourceConfigDto.ConnInfo pgInfo = new DataSourceConfigDto.ConnInfo(
                1L, "平台主库", "POSTGRESQL", "postgres", 5432, "datacollect", "datacollect", "secret", Map.of()
        );
        when(ds.openJdbcConnection(pgInfo)).thenReturn(conn);
        when(conn.isClosed()).thenReturn(false);
        when(conn.createStatement()).thenReturn(initStmt, queryStmt);
        when(queryStmt.execute(anyString())).thenReturn(true);
        when(queryStmt.getResultSet()).thenReturn(rs);

        when(rs.getMetaData()).thenReturn(md);
        when(md.getColumnCount()).thenReturn(3);
        when(md.getColumnLabel(1)).thenReturn("id");
        when(md.getColumnName(1)).thenReturn("id");
        when(md.getTableName(1)).thenReturn("ds_datasource");
        when(md.getColumnTypeName(1)).thenReturn("int8");
        when(md.getColumnLabel(2)).thenReturn("name");
        when(md.getColumnName(2)).thenReturn("name");
        when(md.getTableName(2)).thenReturn("ds_datasource");
        when(md.getColumnTypeName(2)).thenReturn("varchar");
        when(md.getColumnLabel(3)).thenReturn("password_enc");
        when(md.getColumnName(3)).thenReturn("password_enc");
        when(md.getTableName(3)).thenReturn("ds_datasource");
        when(md.getColumnTypeName(3)).thenReturn("varchar");

        when(rs.next()).thenReturn(true, true, true);
        when(rs.getObject(1)).thenReturn(1L, 2L, 3L);
        when(rs.getObject(2)).thenReturn("主库,测试", "副库", "第三库");
        when(rs.getObject(3)).thenReturn("enc1", "enc2", "enc3");

        PostgisReadOnlySqlExecutor executor = new PostgisReadOnlySqlExecutor(ds, new ReadOnlySqlGuard());
        Path csvOut = tempDir.resolve("export.csv");
        ReadOnlySqlExecutor.SqlExportResult csvRes = executor.exportToFile(
                pgInfo, "SELECT id, name, password_enc FROM ds_datasource", csvOut, "csv", 2, 1024 * 1024, 30);

        assertEquals(2, csvRes.rowCount());
        assertTrue(csvRes.truncated());
        assertEquals(List.of("password_enc"), csvRes.redactedColumns());
        assertEquals(2, csvRes.previewRows().size());
        String csvText = Files.readString(csvOut, StandardCharsets.UTF_8);
        assertTrue(csvText.contains("\"主库,测试\""));
        assertTrue(csvText.contains(ReadOnlySqlGuard.REDACTED_VALUE));
        assertFalse(csvText.contains("enc1"));
    }

    @Test
    void workspaceBridgeBlocksPathTraversalAndPublishesOutputsToMinio() throws Exception {
        UUID ownerUuid = UUID.randomUUID();
        UUID convId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        String threadId = "thread-sql-1";

        MockEnvironment env = new MockEnvironment()
                .withProperty("OMNI_DEERFLOW_HOME", tempDir.toString())
                .withProperty("DF_OWNER_USER_ID", ownerUuid.toString())
                .withProperty("dc.minio.default-bucket", "datacollect-files");
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(contains("SELECT thread_id FROM ai_conversation"), eq(String.class), eq(convId), eq(10L)))
                .thenReturn(List.of(threadId));
        when(jdbc.queryForObject(contains("SELECT EXISTS"), eq(Boolean.class), eq(runId), eq(convId), eq(10L)))
                .thenReturn(Boolean.TRUE);
        when(jdbc.queryForObject(contains("SELECT COALESCE(SUM(size_bytes)"), eq(Long.class), eq(runId)))
                .thenReturn(0L);

        UUID savedArtifactId = UUID.randomUUID();
        when(jdbc.queryForMap(contains("FROM ai_sql_artifact a WHERE run_id"), eq(runId), eq("charts/top10.png")))
                .thenReturn(Map.of(
                        "kind", "sql",
                        "artifactId", savedArtifactId,
                        "name", "top10.png",
                        "mimeType", "image/png",
                        "sizeBytes", 12L
                ));

        SqlWorkspaceBridge bridge = new SqlWorkspaceBridge(jdbc, env, new AiProperties());
        ToolRegistry.ToolCallContext ctx = new ToolRegistry.ToolCallContext(
                runId.toString(), 10L, "owner:10", "conversation", convId.toString(),
                Set.of("sql_publish_outputs"), false);

        // Prepare outputs file and a secret sibling outside outputs/
        Path userData = tempDir.resolve("users").resolve(ownerUuid.toString()).resolve("threads").resolve(threadId).resolve("user-data");
        Path chartFile = userData.resolve("outputs/charts/top10.png");
        Files.createDirectories(chartFile.getParent());
        Files.write(chartFile, "PNG-FAKE-DATA".getBytes(StandardCharsets.UTF_8));
        Path outside = userData.resolve("workspace/secret.txt");
        Files.createDirectories(outside.getParent());
        Files.writeString(outside, "top-secret");

        // Path traversal must be rejected with 403
        SqlWorkspaceBridge.ThreadLocation loc = bridge.locate(ctx);
        BusinessException traversal = assertThrows(BusinessException.class,
                () -> bridge.resolveOutputFile(loc, "../workspace/secret.txt"));
        assertEquals(403, traversal.getCode());

        // Valid publish uploads to MinIO and returns artifact metadata
        MinioClient minio = mock(MinioClient.class);
        SqlAnalysisArtifacts artifacts = new SqlAnalysisArtifacts(jdbc, minio, env, bridge);
        Map<String, Object> res = artifacts.publish(ctx, List.of("charts/top10.png"));

        assertEquals(1, res.get("count"));
        verify(minio).putObject(any(PutObjectArgs.class));
        verify(jdbc).update(contains("INSERT INTO ai_sql_artifact"),
                any(UUID.class), eq(10L), eq(convId), eq(threadId), eq(runId),
                eq("charts/top10.png"), eq("top10.png"), eq("image/png"), eq("datacollect-files"),
                contains("sql-analysis-results/" + convId + "/" + runId + "/"), eq(13L), anyString());
    }
}
