package com.datacollect.ai.sql;

import com.datacollect.ai.AiProperties;
import com.datacollect.common.BusinessException;
import com.datacollect.governance.mcp.ToolRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * 线程级沙箱目录桥接器：
 * - 仅信任服务端会话上下文（ctx.scopeRef() + ctx.ownerId()）解析 DeerFlow thread_id；
 * - 管理工作区导出目录（workspace/sql_exports/）与 GID 1000 共享组权限（0770/0640）；
 * - 校验 outputs/ 待发布文件的规范路径边界与单文件大小上限，防止路径穿越。
 */
@Component
public class SqlWorkspaceBridge {

    private static final Logger log = LoggerFactory.getLogger(SqlWorkspaceBridge.class);
    public static final long MAX_SINGLE_ARTIFACT_BYTES = 50L * 1024 * 1024; // 50 MiB
    public static final String EXPORT_SUBDIR = "sql_exports";

    private final JdbcTemplate jdbc;
    private final Environment env;
    private final AiProperties properties;

    public SqlWorkspaceBridge(JdbcTemplate jdbc, Environment env, AiProperties properties) {
        this.jdbc = jdbc;
        this.env = env;
        this.properties = properties;
    }

    public record ThreadLocation(String threadId, UUID conversationId, long ownerId, String deerflowUserUuid) {}

    public record PreparedExport(Path hostFile, String sandboxRelativePath, String fileName) {}

    public record ResolvedOutput(Path hostFile, String normalizedRelativePath, String fileName, long sizeBytes) {}

    public ThreadLocation locate(ToolRegistry.ToolCallContext ctx) {
        if (ctx == null || ctx.scopeRef() == null || ctx.ownerId() == null) {
            throw new BusinessException(403, "缺少有效的会话上下文，无法访问沙箱工作区");
        }
        UUID conversationId;
        try {
            conversationId = UUID.fromString(ctx.scopeRef().trim());
        } catch (IllegalArgumentException e) {
            throw new BusinessException(400, "无效的会话标识");
        }
        List<String> rows = jdbc.queryForList("""
                SELECT thread_id FROM ai_conversation
                WHERE id = ? AND owner_id = ? AND deleted_at IS NULL
                  AND agent IN ('data-governance', 'data-governance-private')
                """, String.class, conversationId, ctx.ownerId());
        if (rows.size() != 1 || rows.get(0) == null || !rows.get(0).matches("[a-zA-Z0-9_-]{1,128}")) {
            throw new BusinessException(403, "会话不存在或无权访问该沙箱工作区");
        }
        return new ThreadLocation(rows.get(0), conversationId, ctx.ownerId(), resolveDeerFlowUserUuid());
    }

    public PreparedExport prepareExportFile(ThreadLocation loc, String requestedFileName, String format) {
        String ext = "parquet".equalsIgnoreCase(format) ? "parquet" : "csv";
        String safeFileName = sanitizeExportFileName(requestedFileName, ext);
        Path userDataRoot = resolveThreadUserDataRoot(loc);
        Path exportDir = userDataRoot.resolve("workspace").resolve(EXPORT_SUBDIR);
        try {
            Files.createDirectories(exportDir);
            applySharedGroupPermissions(exportDir, true);
        } catch (IOException e) {
            throw new BusinessException(500, "创建沙箱导出目录失败: " + e.getMessage());
        }

        Path target = exportDir.resolve(safeFileName).normalize();
        if (!target.startsWith(exportDir.normalize())) {
            throw new BusinessException(400, "非法的导出文件名");
        }
        return new PreparedExport(target, EXPORT_SUBDIR + "/" + safeFileName, safeFileName);
    }

    public void finalizeExportPermissions(Path exportedFile) {
        applySharedGroupPermissions(exportedFile, false);
    }

    public ResolvedOutput resolveOutputFile(ThreadLocation loc, String rawRelativePath) {
        String cleanRel = normalizeRelativeOutputPath(rawRelativePath);
        Path outputsRoot = resolveThreadUserDataRoot(loc).resolve("outputs");
        if (!Files.isDirectory(outputsRoot)) {
            throw new BusinessException(404, "当前会话的沙箱 outputs 目录尚无产物");
        }
        try {
            Path realRoot = outputsRoot.toRealPath();
            Path candidate = outputsRoot.resolve(cleanRel).normalize();
            if (!Files.exists(candidate)) {
                throw new BusinessException(404, "待发布产物不存在: " + cleanRel);
            }
            Path realFile = candidate.toRealPath();
            if (!realFile.startsWith(realRoot) || realFile.equals(realRoot)) {
                throw new BusinessException(403, "禁止发布沙箱 outputs 目录之外的路径: " + rawRelativePath);
            }
            if (!Files.isRegularFile(realFile)) {
                throw new BusinessException(400, "仅支持发布普通文件: " + cleanRel);
            }
            long size = Files.size(realFile);
            if (size <= 0) {
                throw new BusinessException(400, "不允许发布空文件: " + cleanRel);
            }
            if (size > MAX_SINGLE_ARTIFACT_BYTES) {
                throw new BusinessException(400, "单个成果文件超过 50 MiB 上限: " + cleanRel);
            }
            String fileName = realFile.getFileName().toString();
            return new ResolvedOutput(realFile, cleanRel, fileName, size);
        } catch (BusinessException e) {
            throw e;
        } catch (IOException e) {
            throw new BusinessException(400, "无法读取待发布成果文件: " + cleanRel);
        }
    }

    Path resolveThreadUserDataRoot(ThreadLocation loc) {
        String home = env.getProperty("OMNI_DEERFLOW_HOME");
        if (home == null || home.isBlank()) {
            throw new BusinessException(503, "未配置 OMNI_DEERFLOW_HOME，无法访问线程沙箱工作区");
        }
        return Path.of(home.trim())
                .resolve("users")
                .resolve(loc.deerflowUserUuid())
                .resolve("threads")
                .resolve(loc.threadId())
                .resolve("user-data");
    }

    private String resolveDeerFlowUserUuid() {
        String raw = env.getProperty("DF_OWNER_USER_ID");
        if (raw == null || raw.isBlank()) {
            raw = properties.getGatewayOwnerUserId();
        }
        if (raw == null || raw.isBlank()) {
            throw new BusinessException(503, "未配置 DF_OWNER_USER_ID，无法定位 DeerFlow 用户目录");
        }
        try {
            return UUID.fromString(raw.trim()).toString();
        } catch (IllegalArgumentException e) {
            throw new BusinessException(500, "DF_OWNER_USER_ID 格式非法（应为 UUID）");
        }
    }

    static String sanitizeExportFileName(String requested, String ext) {
        String base;
        if (requested == null || requested.isBlank()) {
            base = "query_" + UUID.randomUUID().toString().substring(0, 8);
        } else {
            String stripped = requested.trim().replace('\\', '/');
            int slash = stripped.lastIndexOf('/');
            if (slash >= 0) stripped = stripped.substring(slash + 1);
            stripped = stripped.replaceAll("(?i)\\.(csv|parquet)$", "");
            stripped = stripped.replaceAll("[^a-zA-Z0-9\\u4e00-\\u9fa5_-]", "_");
            stripped = stripped.replaceAll("_+", "_").replaceAll("^_+|_+$", "");
            base = stripped.isEmpty() ? "query_" + UUID.randomUUID().toString().substring(0, 8) : stripped;
            if (base.length() > 80) {
                base = base.substring(0, 80);
            }
        }
        return base + "." + ext.toLowerCase(Locale.ROOT);
    }

    static String normalizeRelativeOutputPath(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BusinessException(400, "成果路径不能为空");
        }
        String p = raw.trim().replace('\\', '/');
        if (p.startsWith("/mnt/user-data/outputs/")) {
            p = p.substring("/mnt/user-data/outputs/".length());
        } else if (p.startsWith("../outputs/")) {
            p = p.substring("../outputs/".length());
        } else if (p.startsWith("./")) {
            p = p.substring(2);
        }
        if (p.isEmpty() || p.startsWith("/") || p.contains("..") || p.contains("\0")) {
            throw new BusinessException(403, "非法成果路径（禁止绝对路径或目录穿越）: " + raw);
        }
        return p;
    }

    private void applySharedGroupPermissions(Path path, boolean isDir) {
        try {
            PosixFileAttributeView view = Files.getFileAttributeView(path, PosixFileAttributeView.class);
            if (view == null) return;
            view.setPermissions(PosixFilePermissions.fromString(isDir ? "rwxrwx---" : "rw-r-----"));
            String gid = env.getProperty("GIS_SANDBOX_GID", "1000");
            GroupPrincipal group = path.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByGroupName(gid);
            view.setGroup(group);
        } catch (Exception e) {
            // 非 root 或宿主无对应组时降级忽略，不影响本地测试
            log.debug("Skipped POSIX group/mode adjustment for {}: {}", path, e.getMessage());
        }
    }
}
