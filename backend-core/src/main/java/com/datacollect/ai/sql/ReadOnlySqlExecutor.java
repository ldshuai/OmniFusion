package com.datacollect.ai.sql;

import com.datacollect.datasource.DataSourceConfigDto;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 多数据源只读 SQL 分析执行器抽象接口。
 * 首期由 {@link PostgisReadOnlySqlExecutor} 实现 PostgreSQL / PostGIS；
 * 后续扩展 MySQL、Trino、Oracle、达梦等只需新增实现类并注册为 Spring Bean。
 */
public interface ReadOnlySqlExecutor {

    /**
     * 当前执行器是否支持指定的数据源类型（ds_datasource.ds_type）。
     */
    boolean supports(String dsType);

    /**
     * 方言标识（如 postgresql/postgis、mysql、trino）。
     */
    String dialect();

    /**
     * 批量查询数据源的表、字段、注释、主键、近似行数及空间列元数据。
     */
    SchemaDescription describeSchema(DataSourceConfigDto.ConnInfo info, SchemaFilter filter);

    /**
     * 在严格只读事务与超时保护下执行只读 SQL 并返回有界 JSON 结果。
     */
    SqlQueryResult executeJson(DataSourceConfigDto.ConnInfo info, String validatedSql, int maxRows, int timeoutSeconds);

    /**
     * 在严格只读事务与超时保护下流式导出查询结果到目标文件（支持 csv / parquet）。
     */
    default SqlExportResult exportToFile(
            DataSourceConfigDto.ConnInfo info,
            String validatedSql,
            Path targetFile,
            String format,
            int maxRows,
            long maxBytes,
            int timeoutSeconds
    ) {
        throw new UnsupportedOperationException("Export not implemented for dialect: " + dialect());
    }

    record SchemaFilter(
            String schema,
            String tablePattern,
            List<String> tableNames,
            int limit,
            boolean includeColumns,
            String keyword
    ) {
        public SchemaFilter(String schema, String tablePattern, List<String> tableNames, int limit) {
            this(schema, tablePattern, tableNames, limit, true, null);
        }
    }

    record ColumnInfo(
            String name,
            String dataType,
            boolean nullable,
            boolean primaryKey,
            String comment,
            String geometryType,
            Integer srid
    ) {}

    record TableSchemaInfo(
            String schema,
            String tableName,
            String tableType,
            String comment,
            long estimatedRows,
            List<ColumnInfo> columns,
            List<String> indexes
    ) {
        public TableSchemaInfo(
                String schema,
                String tableName,
                String tableType,
                String comment,
                long estimatedRows,
                List<ColumnInfo> columns
        ) {
            this(schema, tableName, tableType, comment, estimatedRows, columns, List.of());
        }
    }

    record SchemaDescription(
            String dialect,
            String databaseVersion,
            String postgisVersion,
            List<TableSchemaInfo> tables,
            boolean truncated
    ) {}

    record ResultColumn(
            String name,
            String label,
            String typeName,
            String sourceTable
    ) {}

    record SqlQueryResult(
            String dialect,
            String executedSql,
            List<ResultColumn> columns,
            List<Map<String, Object>> rows,
            int rowCount,
            boolean truncated,
            long elapsedMs,
            List<String> redactedColumns,
            List<String> notices
    ) {}

    record SqlExportResult(
            String dialect,
            String executedSql,
            String format,
            List<ResultColumn> columns,
            List<Map<String, Object>> previewRows,
            int rowCount,
            long sizeBytes,
            boolean truncated,
            long elapsedMs,
            List<String> redactedColumns,
            List<String> notices
    ) {}
}
