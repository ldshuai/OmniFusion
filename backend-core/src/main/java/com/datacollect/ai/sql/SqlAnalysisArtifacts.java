package com.datacollect.ai.sql;

import com.datacollect.common.BusinessException;
import com.datacollect.governance.mcp.ToolRegistry;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import org.springframework.core.env.Environment;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.*;

/**
 * SQL 分析成果持久化发布与鉴权下载服务：
 * - 将沙箱 outputs 中的图表 PNG、CSV/Excel、Markdown 报告上传至 MinIO（sql-analysis-results/）；
 * - 持久化元数据至 ai_sql_artifact，并复用统一会话附件展示与下载链路。
 */
@Service
public class SqlAnalysisArtifacts {

    private static final int MAX_FILES_PER_PUBLISH = 20;
    private static final long MAX_TOTAL_BYTES_PER_RUN = 200L * 1024 * 1024; // 200 MiB
    private static final String FIELDS = """
            'sql' AS kind,
            a.artifact_id AS "artifactId",
            a.file_name AS name,
            a.mime_type AS "mimeType",
            a.size_bytes AS "sizeBytes"
            """;

    private final JdbcTemplate jdbc;
    private final MinioClient minio;
    private final Environment env;
    private final SqlWorkspaceBridge bridge;

    public SqlAnalysisArtifacts(JdbcTemplate jdbc, MinioClient minio, Environment env, SqlWorkspaceBridge bridge) {
        this.jdbc = jdbc;
        this.minio = minio;
        this.env = env;
        this.bridge = bridge;
    }

    public Map<String, Object> publish(ToolRegistry.ToolCallContext ctx, List<String> paths) {
        if (paths == null || paths.isEmpty()) {
            throw new BusinessException(400, "paths 不能为空，请传入 /mnt/user-data/outputs/ 下的相对路径列表");
        }
        if (paths.size() > MAX_FILES_PER_PUBLISH) {
            throw new BusinessException(400, "单次最多发布 " + MAX_FILES_PER_PUBLISH + " 个成果文件");
        }

        SqlWorkspaceBridge.ThreadLocation loc = bridge.locate(ctx);
        UUID runId = parseRunId(ctx.requestId());
        verifyRunningRun(runId, loc);

        List<SqlWorkspaceBridge.ResolvedOutput> resolvedList = new ArrayList<>();
        Set<String> dedup = new LinkedHashSet<>();
        long batchBytes = 0L;
        for (String raw : paths) {
            SqlWorkspaceBridge.ResolvedOutput out = bridge.resolveOutputFile(loc, raw);
            if (dedup.add(out.normalizedRelativePath())) {
                batchBytes += out.sizeBytes();
                resolvedList.add(out);
            }
        }

        Long existingBytes = jdbc.queryForObject(
                "SELECT COALESCE(SUM(size_bytes), 0) FROM ai_sql_artifact WHERE run_id = ?",
                Long.class, runId);
        if ((existingBytes == null ? 0L : existingBytes) + batchBytes > MAX_TOTAL_BYTES_PER_RUN) {
            throw new BusinessException(400, "本次运行发布的成果总大小超过 200 MiB 上限");
        }

        String bucket = env.getProperty("dc.minio.default-bucket", "datacollect-files");
        List<Map<String, Object>> published = new ArrayList<>(resolvedList.size());

        for (SqlWorkspaceBridge.ResolvedOutput item : resolvedList) {
            String mimeType = detectMimeType(item.fileName());
            String sha256 = computeSha256(item.hostFile());
            String objectKey = "sql-analysis-results/" + loc.conversationId() + "/" + runId + "/" + sha256.substring(0, 12) + "_" + item.fileName();

            uploadToMinio(bucket, objectKey, item.hostFile(), item.sizeBytes(), mimeType, sha256);

            UUID artifactId = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO ai_sql_artifact(
                        artifact_id, owner_id, conversation_id, thread_id, run_id,
                        relative_path, file_name, mime_type, bucket, object_key, size_bytes, sha256
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (run_id, relative_path) DO UPDATE SET
                        file_name = EXCLUDED.file_name,
                        mime_type = EXCLUDED.mime_type,
                        bucket = EXCLUDED.bucket,
                        object_key = EXCLUDED.object_key,
                        size_bytes = EXCLUDED.size_bytes,
                        sha256 = EXCLUDED.sha256
                    """,
                    artifactId, loc.ownerId(), loc.conversationId(), loc.threadId(), runId,
                    item.normalizedRelativePath(), item.fileName(), mimeType, bucket, objectKey, item.sizeBytes(), sha256
            );

            Map<String, Object> row = jdbc.queryForMap(
                    "SELECT " + FIELDS + " FROM ai_sql_artifact a WHERE run_id = ? AND relative_path = ?",
                    runId, item.normalizedRelativePath());
            published.add(row);
        }

        return Map.of("artifacts", published, "count", published.size());
    }

    public static List<Map<String, Object>> forRun(JdbcTemplate jdbc, UUID runId) {
        if (runId == null) return List.of();
        try {
            return jdbc.queryForList(
                    "SELECT " + FIELDS + " FROM ai_sql_artifact a WHERE a.run_id = ? ORDER BY a.created_at ASC, a.file_name ASC",
                    runId);
        } catch (Exception e) {
            // 兼容尚未执行 V30 迁移或精简测试库
            return List.of();
        }
    }

    public Optional<ResponseEntity<StreamingResponseBody>> tryDownload(long ownerId, UUID conversationId, UUID artifactId) {
        List<Map<String, Object>> rows;
        try {
            rows = jdbc.queryForList("""
                    SELECT a.bucket, a.object_key, a.file_name, a.mime_type, a.size_bytes
                    FROM ai_sql_artifact a
                    JOIN ai_conversation c ON c.id = a.conversation_id
                    WHERE a.artifact_id = ? AND a.conversation_id = ? AND a.owner_id = ?
                      AND c.owner_id = ? AND c.deleted_at IS NULL
                    """, artifactId, conversationId, ownerId, ownerId);
        } catch (Exception e) {
            return Optional.empty();
        }
        if (rows.size() != 1) {
            return Optional.empty();
        }
        Map<String, Object> row = rows.get(0);
        String bucket = String.valueOf(row.get("bucket"));
        String key = String.valueOf(row.get("object_key"));
        String fileName = String.valueOf(row.get("file_name"));
        String mimeType = String.valueOf(row.get("mime_type"));
        long sizeBytes = ((Number) row.get("size_bytes")).longValue();

        StreamingResponseBody stream = out -> {
            try (InputStream in = minio.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build())) {
                in.transferTo(out);
            } catch (Exception e) {
                throw new IOException("SQL 分析成果读取中断", e);
            }
        };

        boolean inlinePreview = mimeType.startsWith("image/") || "application/pdf".equals(mimeType);
        ContentDisposition disposition = (inlinePreview ? ContentDisposition.inline() : ContentDisposition.attachment())
                .filename(fileName, StandardCharsets.UTF_8)
                .build();

        return Optional.of(ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .contentLength(sizeBytes)
                .contentType(MediaType.parseMediaType(mimeType))
                .body(stream));
    }

    private void verifyRunningRun(UUID runId, SqlWorkspaceBridge.ThreadLocation loc) {
        Boolean ok = jdbc.queryForObject("""
                SELECT EXISTS(
                    SELECT 1 FROM ai_run r
                    JOIN ai_conversation c ON c.id = r.conversation_id
                    WHERE r.id = ? AND r.state = 'running'
                      AND c.id = ? AND c.owner_id = ? AND c.deleted_at IS NULL
                )
                """, Boolean.class, runId, loc.conversationId(), loc.ownerId());
        if (!Boolean.TRUE.equals(ok)) {
            throw new BusinessException(409, "当前运行状态不允许发布成果");
        }
    }

    private void uploadToMinio(String bucket, String key, Path file, long size, String mimeType, String sha256) {
        try (InputStream in = Files.newInputStream(file)) {
            minio.putObject(PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(key)
                    .contentType(mimeType)
                    .userMetadata(Map.of("sha256", sha256))
                    .stream(in, size, -1)
                    .build());
        } catch (Exception e) {
            throw new BusinessException(503, "SQL 分析成果上传 MinIO 失败: " + e.getMessage());
        }
    }

    private static String computeSha256(Path file) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new DigestInputStream(Files.newInputStream(file), md)) {
                byte[] buf = new byte[8192];
                while (in.read(buf) != -1) {
                    // digesting
                }
            }
            StringBuilder sb = new StringBuilder(64);
            for (byte b : md.digest()) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new BusinessException(500, "计算成果文件摘要失败");
        }
    }

    static String detectMimeType(String fileName) {
        String lower = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".csv")) return "text/csv;charset=utf-8";
        if (lower.endsWith(".md")) return "text/markdown;charset=utf-8";
        if (lower.endsWith(".json") || lower.endsWith(".geojson")) return "application/json";
        if (lower.endsWith(".xlsx")) return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        if (lower.endsWith(".parquet")) return "application/vnd.apache.parquet";
        return "application/octet-stream";
    }

    private static UUID parseRunId(String requestId) {
        try {
            return UUID.fromString(requestId.trim());
        } catch (Exception e) {
            throw new BusinessException(400, "无效的运行标识 requestId");
        }
    }
}
