package com.datacollect.ai.sql;

import com.datacollect.ai.AiAuditLogger;
import com.datacollect.ai.AiProperties;
import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.governance.mcp.ToolRegistry;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/**
 * 只读 SQL 数据分析业务服务：
 * - 统一对接 ds_datasource，默认解析平台主库（PostGIS）；
 * - 按 ds_type 路由至对应的 {@link ReadOnlySqlExecutor}；
 * - 强制执行 SQL 护栏、每用户并发限流与审计记录。
 */
@Service
public class ReadOnlySqlService {

    private final DataSourceService dataSourceService;
    private final List<ReadOnlySqlExecutor> executors;
    private final ReadOnlySqlGuard guard;
    private final AiProperties properties;
    private final AiAuditLogger auditLogger;
    private final SqlWorkspaceBridge workspaceBridge;
    private final SqlAnalysisArtifacts artifacts;
    private final ConcurrentHashMap<Long, Semaphore> userSemaphores = new ConcurrentHashMap<>();

    public ReadOnlySqlService(
            DataSourceService dataSourceService,
            List<ReadOnlySqlExecutor> executors,
            ReadOnlySqlGuard guard,
            AiProperties properties,
            AiAuditLogger auditLogger,
            SqlWorkspaceBridge workspaceBridge,
            SqlAnalysisArtifacts artifacts
    ) {
        this.dataSourceService = dataSourceService;
        this.executors = executors;
        this.guard = guard;
        this.properties = properties;
        this.auditLogger = auditLogger;
        this.workspaceBridge = workspaceBridge;
        this.artifacts = artifacts;
    }

    /**
     * 列出已登记的数据源及其只读 SQL 分析支持状态（绝不返回密码或连接凭据）。
     */
    public Map<String, Object> listDatasources(ToolRegistry.ToolCallContext ctx) {
        ensureEnabled();
        long startNs = System.nanoTime();
        List<Map<String, Object>> all = dataSourceService.list();
        Long mainId = findPlatformMainId(all);

        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : all) {
            Long id = toLong(row.get("id"));
            String dsType = str(row.get("ds_type"));
            Optional<ReadOnlySqlExecutor> exec = findExecutor(dsType);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", id);
            item.put("name", str(row.get("name")));
            item.put("dsType", dsType);
            item.put("databaseName", str(row.get("database_name")));
            item.put("status", row.get("status"));
            item.put("supported", exec.isPresent());
            item.put("dialect", exec.map(ReadOnlySqlExecutor::dialect).orElse("unsupported"));
            item.put("isPlatformMain", Objects.equals(id, mainId));
            items.add(item);
        }

        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        audit(ctx, "sql_list_datasources", "datasources", "ALLOW", elapsedMs, "");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("defaultDatasourceId", mainId);
        result.put("items", items);
        result.put("totalCount", items.size());
        return result;
    }

    /**
     * 批量查询指定数据源（默认平台主库）的表与字段元数据。
     */
    public Map<String, Object> describeSchema(
            ToolRegistry.ToolCallContext ctx,
            Long datasourceId,
            String schema,
            String tablePattern,
            List<String> tableNames,
            Integer limit
    ) {
        ensureEnabled();
        long startNs = System.nanoTime();
        ResolvedSource resolved = resolveSource(datasourceId);
        Semaphore sem = acquireUserSlot(ctx);
        try {
            int safeLimit = limit == null ? 30 : Math.max(1, Math.min(100, limit));
            ReadOnlySqlExecutor.SchemaDescription desc = resolved.executor().describeSchema(
                    resolved.connInfo(),
                    new ReadOnlySqlExecutor.SchemaFilter(schema, tablePattern, tableNames, safeLimit)
            );
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            audit(ctx, "sql_describe_schema", "ds:" + resolved.datasourceId(), "ALLOW", elapsedMs, "");

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("datasourceId", resolved.datasourceId());
            result.put("datasourceName", resolved.name());
            result.put("dialect", desc.dialect());
            result.put("databaseVersion", desc.databaseVersion());
            result.put("postgisVersion", desc.postgisVersion());
            result.put("tableCount", desc.tables().size());
            result.put("truncated", desc.truncated());
            result.put("tables", desc.tables());
            return result;
        } catch (RuntimeException e) {
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            audit(ctx, "sql_describe_schema", "ds:" + resolved.datasourceId(), "ERROR", elapsedMs, errorCodeOf(e));
            throw e;
        } finally {
            sem.release();
        }
    }

    /**
     * 执行单条只读 SQL 查询（JSON 有界结果模式）。
     */
    public Map<String, Object> queryReadOnly(
            ToolRegistry.ToolCallContext ctx,
            Long datasourceId,
            String rawSql,
            Integer requestedMaxRows
    ) {
        ensureEnabled();
        long startNs = System.nanoTime();
        String validatedSql;
        try {
            validatedSql = guard.validateReadOnlySql(rawSql);
        } catch (BusinessException e) {
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            audit(ctx, "sql_query_readonly", "ds:" + (datasourceId == null ? "main" : datasourceId), "DENY", elapsedMs, "SQL_GUARD_" + e.getCode());
            throw e;
        }

        ResolvedSource resolved = resolveSource(datasourceId);
        int maxRows = requestedMaxRows == null
                ? properties.getSqlDefaultJsonRows()
                : Math.max(1, Math.min(properties.getSqlMaxJsonRows(), requestedMaxRows));

        Semaphore sem = acquireUserSlot(ctx);
        try {
            ReadOnlySqlExecutor.SqlQueryResult qr = resolved.executor().executeJson(
                    resolved.connInfo(),
                    validatedSql,
                    maxRows,
                    properties.getSqlQueryTimeoutSeconds()
            );
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            audit(ctx, "sql_query_readonly", "ds:" + resolved.datasourceId(), "ALLOW", elapsedMs, "");

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("datasourceId", resolved.datasourceId());
            result.put("datasourceName", resolved.name());
            result.put("dialect", qr.dialect());
            result.put("executedSql", qr.executedSql());
            result.put("columns", qr.columns());
            result.put("rows", qr.rows());
            result.put("rowCount", qr.rowCount());
            result.put("maxRowsApplied", maxRows);
            result.put("truncated", qr.truncated());
            result.put("elapsedMs", qr.elapsedMs());
            result.put("redactedColumns", qr.redactedColumns());
            result.put("notices", qr.notices());
            return result;
        } catch (RuntimeException e) {
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            audit(ctx, "sql_query_readonly", "ds:" + resolved.datasourceId(), "ERROR", elapsedMs, errorCodeOf(e));
            throw e;
        } finally {
            sem.release();
        }
    }

    /**
     * 将大结果集流式导出为 CSV / Parquet 写入当前线程沙箱工作区（workspace/sql_exports/）。
     */
    public Map<String, Object> exportToWorkspace(
            ToolRegistry.ToolCallContext ctx,
            Long datasourceId,
            String rawSql,
            String format,
            String fileName,
            Integer requestedMaxRows
    ) {
        ensureEnabled();
        long startNs = System.nanoTime();
        String validatedSql;
        try {
            validatedSql = guard.validateReadOnlySql(rawSql);
        } catch (BusinessException e) {
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            audit(ctx, "sql_export_to_workspace", "ds:" + (datasourceId == null ? "main" : datasourceId), "DENY", elapsedMs, "SQL_GUARD_" + e.getCode());
            throw e;
        }

        ResolvedSource resolved = resolveSource(datasourceId);
        SqlWorkspaceBridge.ThreadLocation loc = workspaceBridge.locate(ctx);
        String normFormat = (format == null || format.isBlank()) ? "csv" : format.trim().toLowerCase(Locale.ROOT);
        SqlWorkspaceBridge.PreparedExport prepared = workspaceBridge.prepareExportFile(loc, fileName, normFormat);

        int maxRows = requestedMaxRows == null
                ? properties.getSqlMaxExportRows()
                : Math.max(1, Math.min(properties.getSqlMaxExportRows(), requestedMaxRows));

        Semaphore sem = acquireUserSlot(ctx);
        try {
            ReadOnlySqlExecutor.SqlExportResult er = resolved.executor().exportToFile(
                    resolved.connInfo(),
                    validatedSql,
                    prepared.hostFile(),
                    normFormat,
                    maxRows,
                    properties.getSqlMaxExportBytes(),
                    properties.getSqlExportTimeoutSeconds()
            );
            workspaceBridge.finalizeExportPermissions(prepared.hostFile());
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            audit(ctx, "sql_export_to_workspace", "ds:" + resolved.datasourceId(), "ALLOW", elapsedMs, "");

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("datasourceId", resolved.datasourceId());
            result.put("datasourceName", resolved.name());
            result.put("dialect", er.dialect());
            result.put("executedSql", er.executedSql());
            result.put("format", er.format());
            result.put("fileName", prepared.fileName());
            result.put("workspacePath", prepared.sandboxRelativePath());
            result.put("sandboxPath", "/mnt/user-data/workspace/" + prepared.sandboxRelativePath());
            result.put("columns", er.columns());
            result.put("previewRows", er.previewRows());
            result.put("rowCount", er.rowCount());
            result.put("sizeBytes", er.sizeBytes());
            result.put("truncated", er.truncated());
            result.put("elapsedMs", er.elapsedMs());
            result.put("redactedColumns", er.redactedColumns());
            result.put("notices", er.notices());
            return result;
        } catch (RuntimeException e) {
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            audit(ctx, "sql_export_to_workspace", "ds:" + resolved.datasourceId(), "ERROR", elapsedMs, errorCodeOf(e));
            throw e;
        } finally {
            sem.release();
        }
    }

    /**
     * 将沙箱 outputs/ 目录下的图表/报告/数据文件发布到 MinIO 并绑定到当前会话消息附件。
     */
    public Map<String, Object> publishOutputs(ToolRegistry.ToolCallContext ctx, List<String> paths) {
        ensureEnabled();
        long startNs = System.nanoTime();
        try {
            Map<String, Object> res = artifacts.publish(ctx, paths);
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            audit(ctx, "sql_publish_outputs", "outputs", "ALLOW", elapsedMs, "");
            return res;
        } catch (RuntimeException e) {
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            audit(ctx, "sql_publish_outputs", "outputs", "ERROR", elapsedMs, errorCodeOf(e));
            throw e;
        }
    }

    private void ensureEnabled() {
        if (!properties.isSqlAnalystEnabled()) {
            throw new BusinessException(403, "只读 SQL 分析能力未启用（SQL_ANALYST_ENABLED=false）");
        }
    }

    private ResolvedSource resolveSource(Long datasourceId) {
        Long targetId = datasourceId;
        if (targetId == null) {
            targetId = findPlatformMainId(dataSourceService.list());
            if (targetId == null) {
                throw new BusinessException(404, "未在数据源管理中找到可用的平台主库（PostGIS/PostgreSQL）");
            }
        }
        DataSourceConfigDto.ConnInfo info = dataSourceService.getConnInfo(targetId);
        ReadOnlySqlExecutor executor = findExecutor(info.dsType())
                .orElseThrow(() -> new BusinessException(400,
                        "数据源「" + info.name() + "」（类型: " + info.dsType() + "）暂未接入只读 SQL 分析，现阶段仅支持 PostGIS/PostgreSQL"));
        return new ResolvedSource(targetId, info.name(), info, executor);
    }

    private Optional<ReadOnlySqlExecutor> findExecutor(String dsType) {
        return executors.stream().filter(e -> e.supports(dsType)).findFirst();
    }

    private Long findPlatformMainId(List<Map<String, Object>> rows) {
        Long fallbackPgId = null;
        for (Map<String, Object> row : rows) {
            String type = str(row.get("ds_type")).toUpperCase(Locale.ROOT);
            if (!"POSTGRESQL".equals(type) && !"POSTGIS".equals(type)) continue;
            Long id = toLong(row.get("id"));
            if (id == null) continue;
            String host = str(row.get("host")).toLowerCase(Locale.ROOT);
            if (id == 1L || "postgres".equals(host)) {
                return id;
            }
            if (fallbackPgId == null) {
                fallbackPgId = id;
            }
        }
        return fallbackPgId;
    }

    private Semaphore acquireUserSlot(ToolRegistry.ToolCallContext ctx) {
        Long ownerId = (ctx != null && ctx.ownerId() != null) ? ctx.ownerId() : 0L;
        int permits = properties.getSqlMaxConcurrentPerUser();
        Semaphore sem = userSemaphores.computeIfAbsent(ownerId, k -> new Semaphore(permits, true));
        if (!sem.tryAcquire()) {
            audit(ctx, "sql_concurrency_limit", "owner:" + ownerId, "DENY", 0, "TOO_MANY_CONCURRENT_QUERIES");
            throw new BusinessException(429, "当前用户并发 SQL 查询已达上限（" + permits + "），请等待前序查询完成后重试");
        }
        return sem;
    }

    private void audit(
            ToolRegistry.ToolCallContext ctx,
            String tool,
            String resourceRef,
            String decision,
            long durationMs,
            String errorCode
    ) {
        String reqId = ctx == null ? "-" : ctx.requestId();
        String session = ctx == null ? "-" : ctx.sessionDigest();
        auditLogger.record(reqId, session, "sql.readonly", tool, resourceRef, decision, durationMs, errorCode);
    }

    private static String errorCodeOf(RuntimeException e) {
        if (e instanceof BusinessException be) {
            return "BIZ_" + be.getCode();
        }
        return e.getClass().getSimpleName();
    }

    private static Long toLong(Object v) {
        if (v instanceof Number n) return n.longValue();
        if (v instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    private record ResolvedSource(
            Long datasourceId,
            String name,
            DataSourceConfigDto.ConnInfo connInfo,
            ReadOnlySqlExecutor executor
    ) {}
}
