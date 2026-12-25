package com.datacollect.ai.sql;

import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;

/**
 * PostgreSQL / PostGIS 只读 SQL 分析执行器。
 * 强制使用只读事务（BEGIN READ ONLY）、statement_timeout、lock_timeout，执行完毕一律回滚。
 */
@Component
public class PostgisReadOnlySqlExecutor implements ReadOnlySqlExecutor {

    private static final Logger log = LoggerFactory.getLogger(PostgisReadOnlySqlExecutor.class);
    private static final int MAX_CELL_TEXT_LEN = 1200;
    private static final int DEFAULT_LOCK_TIMEOUT_MS = 3000;
    private static final Set<String> GEOMETRY_TYPE_NAMES = Set.of("geometry", "geography", "box2d", "box3d");

    private final DataSourceService dataSourceService;
    private final ReadOnlySqlGuard guard;

    public PostgisReadOnlySqlExecutor(DataSourceService dataSourceService, ReadOnlySqlGuard guard) {
        this.dataSourceService = dataSourceService;
        this.guard = guard;
    }

    @Override
    public boolean supports(String dsType) {
        if (dsType == null) return false;
        String upper = dsType.trim().toUpperCase(Locale.ROOT);
        return "POSTGRESQL".equals(upper) || "POSTGIS".equals(upper) || "PG".equals(upper);
    }

    @Override
    public String dialect() {
        return "postgis";
    }

    @Override
    public SchemaDescription describeSchema(DataSourceConfigDto.ConnInfo info, SchemaFilter filter) {
        String targetSchema = (filter.schema() == null || filter.schema().isBlank()) ? "public" : filter.schema().trim();
        int safeLimit = Math.max(1, Math.min(100, filter.limit() > 0 ? filter.limit() : 30));

        try (Connection conn = openReadOnlyConnection(info, 15)) {
            String dbVersion = queryScalarString(conn, "SELECT version()");
            String postgisVersion = queryOptionalPostgisVersion(conn);

            List<TableMetaRow> tableRows = fetchTables(conn, targetSchema, filter.tablePattern(), filter.tableNames(), safeLimit + 1);
            boolean truncated = tableRows.size() > safeLimit;
            if (truncated) {
                tableRows = tableRows.subList(0, safeLimit);
            }

            if (tableRows.isEmpty()) {
                return new SchemaDescription(dialect(), dbVersion, postgisVersion, List.of(), false);
            }

            List<String> selectedNames = tableRows.stream().map(TableMetaRow::tableName).toList();
            Map<String, Set<String>> pkMap = fetchPrimaryKeys(conn, targetSchema, selectedNames);
            Map<String, Map<String, SpatialColumnMeta>> spatialMap = fetchSpatialColumns(conn, targetSchema, selectedNames);
            Map<String, List<ColumnInfo>> colMap = fetchColumns(conn, targetSchema, selectedNames, pkMap, spatialMap);

            List<TableSchemaInfo> tables = new ArrayList<>(tableRows.size());
            for (TableMetaRow t : tableRows) {
                tables.add(new TableSchemaInfo(
                        t.schema(),
                        t.tableName(),
                        t.tableType(),
                        t.comment(),
                        t.estimatedRows(),
                        colMap.getOrDefault(t.tableName(), List.of())
                ));
            }
            return new SchemaDescription(dialect(), dbVersion, postgisVersion, tables, truncated);
        } catch (BusinessException e) {
            throw e;
        } catch (SQLException e) {
            throw translateSqlException("读取 PostGIS 元数据失败", e);
        }
    }

    @Override
    public SqlQueryResult executeJson(DataSourceConfigDto.ConnInfo info, String validatedSql, int maxRows, int timeoutSeconds) {
        int safeMaxRows = Math.max(1, Math.min(2000, maxRows));
        long startNs = System.nanoTime();

        try (Connection conn = openReadOnlyConnection(info, timeoutSeconds);
             Statement st = conn.createStatement()) {
            st.setQueryTimeout(timeoutSeconds);
            st.setFetchSize(Math.min(500, safeMaxRows + 1));
            st.setMaxRows(safeMaxRows + 1);

            boolean hasResultSet = st.execute(validatedSql);
            if (!hasResultSet) {
                throw new BusinessException(400, "SQL 未返回查询结果集");
            }

            try (ResultSet rs = st.getResultSet()) {
                ResultSetMetaData md = rs.getMetaData();
                int colCount = md.getColumnCount();

                List<ResultColumn> columns = new ArrayList<>(colCount);
                List<ReadOnlySqlGuard.ColumnIdentity> identities = new ArrayList<>(colCount);
                List<String> uniqueLabels = new ArrayList<>(colCount);
                Set<String> seenLabels = new HashSet<>();

                for (int i = 1; i <= colCount; i++) {
                    String rawLabel = md.getColumnLabel(i);
                    String baseLabel = (rawLabel == null || rawLabel.isBlank()) ? "col_" + i : rawLabel;
                    String uniqueLabel = ensureUniqueLabel(baseLabel, seenLabels, i);
                    String colName = safeStr(md.getColumnName(i));
                    String tableName = safeStr(md.getTableName(i));
                    String typeName = safeStr(md.getColumnTypeName(i));

                    columns.add(new ResultColumn(colName, uniqueLabel, typeName, tableName));
                    identities.add(new ReadOnlySqlGuard.ColumnIdentity(tableName, colName, uniqueLabel));
                    uniqueLabels.add(uniqueLabel);
                }

                List<Map<String, Object>> rows = new ArrayList<>();
                Set<String> redactedColumns = new LinkedHashSet<>();
                Set<String> notices = new LinkedHashSet<>();
                boolean truncated = false;

                while (rs.next()) {
                    if (rows.size() >= safeMaxRows) {
                        truncated = true;
                        break;
                    }
                    Map<String, Object> rawRow = new LinkedHashMap<>(colCount);
                    for (int i = 1; i <= colCount; i++) {
                        String typeName = columns.get(i - 1).typeName().toLowerCase(Locale.ROOT);
                        Object val = formatCellValue(rs.getObject(i), typeName, notices);
                        rawRow.put(uniqueLabels.get(i - 1), val);
                    }
                    rows.add(guard.redactRow(identities, rawRow, redactedColumns));
                }

                if (truncated) {
                    notices.add("结果已达到单次返回上限（" + safeMaxRows + " 行），建议在 SQL 中增加聚合（GROUP BY）或筛选条件，或使用导出模式。");
                }
                if (!redactedColumns.isEmpty()) {
                    notices.add("已自动脱敏敏感列: " + String.join(", ", redactedColumns));
                }

                long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
                return new SqlQueryResult(
                        dialect(),
                        validatedSql,
                        columns,
                        rows,
                        rows.size(),
                        truncated,
                        elapsedMs,
                        List.copyOf(redactedColumns),
                        List.copyOf(notices)
                );
            }
        } catch (BusinessException e) {
            throw e;
        } catch (SQLException e) {
            throw translateSqlException("只读 SQL 执行失败", e);
        }
    }

    @Override
    public SqlExportResult exportToFile(
            DataSourceConfigDto.ConnInfo info,
            String validatedSql,
            Path targetFile,
            String format,
            int maxRows,
            long maxBytes,
            int timeoutSeconds
    ) {
        String normFormat = (format == null || format.isBlank()) ? "csv" : format.trim().toLowerCase(Locale.ROOT);
        if (!"csv".equals(normFormat) && !"parquet".equals(normFormat)) {
            throw new BusinessException(400, "不支持的导出格式（仅支持 csv / parquet）: " + normFormat);
        }
        int safeMaxRows = Math.max(1, Math.min(200_000, maxRows));
        long safeMaxBytes = Math.max(1024L, maxBytes);
        long startNs = System.nanoTime();
        Path csvPath = "csv".equals(normFormat) ? targetFile : targetFile.resolveSibling(targetFile.getFileName() + ".staging.csv");

        try (Connection conn = openReadOnlyConnection(info, timeoutSeconds);
             Statement st = conn.createStatement()) {
            st.setQueryTimeout(timeoutSeconds);
            st.setFetchSize(1000);
            st.setMaxRows(safeMaxRows + 1);

            boolean hasResultSet = st.execute(validatedSql);
            if (!hasResultSet) {
                throw new BusinessException(400, "SQL 未返回查询结果集");
            }

            try (ResultSet rs = st.getResultSet()) {
                ResultSetMetaData md = rs.getMetaData();
                int colCount = md.getColumnCount();

                List<ResultColumn> columns = new ArrayList<>(colCount);
                List<ReadOnlySqlGuard.ColumnIdentity> identities = new ArrayList<>(colCount);
                List<String> uniqueLabels = new ArrayList<>(colCount);
                Set<String> seenLabels = new HashSet<>();

                for (int i = 1; i <= colCount; i++) {
                    String rawLabel = md.getColumnLabel(i);
                    String baseLabel = (rawLabel == null || rawLabel.isBlank()) ? "col_" + i : rawLabel;
                    String uniqueLabel = ensureUniqueLabel(baseLabel, seenLabels, i);
                    String colName = safeStr(md.getColumnName(i));
                    String tableName = safeStr(md.getTableName(i));
                    String typeName = safeStr(md.getColumnTypeName(i));

                    columns.add(new ResultColumn(colName, uniqueLabel, typeName, tableName));
                    identities.add(new ReadOnlySqlGuard.ColumnIdentity(tableName, colName, uniqueLabel));
                    uniqueLabels.add(uniqueLabel);
                }

                List<Map<String, Object>> previewRows = new ArrayList<>(5);
                Set<String> redactedColumns = new LinkedHashSet<>();
                Set<String> notices = new LinkedHashSet<>();
                int writtenRows = 0;
                long approxBytes = 0L;
                boolean truncated = false;

                try (BufferedWriter writer = Files.newBufferedWriter(csvPath, StandardCharsets.UTF_8)) {
                    String headerLine = joinCsvRow(uniqueLabels);
                    writer.write(headerLine);
                    writer.newLine();
                    approxBytes += headerLine.getBytes(StandardCharsets.UTF_8).length + 1L;

                    while (rs.next()) {
                        if (writtenRows >= safeMaxRows) {
                            truncated = true;
                            break;
                        }
                        Map<String, Object> rawRow = new LinkedHashMap<>(colCount);
                        for (int i = 1; i <= colCount; i++) {
                            String typeName = columns.get(i - 1).typeName().toLowerCase(Locale.ROOT);
                            Object val = formatCellValue(rs.getObject(i), typeName, notices);
                            rawRow.put(uniqueLabels.get(i - 1), val);
                        }
                        Map<String, Object> safeRow = guard.redactRow(identities, rawRow, redactedColumns);
                        List<String> cells = new ArrayList<>(colCount);
                        for (String label : uniqueLabels) {
                            Object cell = safeRow.get(label);
                            cells.add(cell == null ? "" : String.valueOf(cell));
                        }
                        String line = joinCsvRow(cells);
                        long lineBytes = line.getBytes(StandardCharsets.UTF_8).length + 1L;
                        if (approxBytes + lineBytes > safeMaxBytes) {
                            truncated = true;
                            notices.add("导出体积已达到上限（" + safeMaxBytes + " 字节），已安全截断。");
                            break;
                        }
                        writer.write(line);
                        writer.newLine();
                        approxBytes += lineBytes;
                        writtenRows++;
                        if (previewRows.size() < 5) {
                            previewRows.add(safeRow);
                        }
                    }
                }

                if ("parquet".equals(normFormat)) {
                    convertCsvToParquetWithDuckDb(csvPath, targetFile);
                    Files.deleteIfExists(csvPath);
                }

                long finalSize = Files.size(targetFile);
                if (truncated && notices.stream().noneMatch(n -> n.contains("体积"))) {
                    notices.add("导出已达到最大行数上限（" + safeMaxRows + " 行），建议进一步下推聚合或缩小筛选范围。");
                }
                if (!redactedColumns.isEmpty()) {
                    notices.add("已自动脱敏敏感列: " + String.join(", ", redactedColumns));
                }

                long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
                return new SqlExportResult(
                        dialect(),
                        validatedSql,
                        normFormat,
                        columns,
                        previewRows,
                        writtenRows,
                        finalSize,
                        truncated,
                        elapsedMs,
                        List.copyOf(redactedColumns),
                        List.copyOf(notices)
                );
            }
        } catch (BusinessException e) {
            safeDelete(csvPath);
            safeDelete(targetFile);
            throw e;
        } catch (SQLException e) {
            safeDelete(csvPath);
            safeDelete(targetFile);
            throw translateSqlException("只读 SQL 导出失败", e);
        } catch (IOException e) {
            safeDelete(csvPath);
            safeDelete(targetFile);
            throw new BusinessException(500, "导出文件写入失败: " + e.getMessage());
        }
    }

    private static void convertCsvToParquetWithDuckDb(Path csvPath, Path parquetPath) throws SQLException {
        String src = csvPath.toAbsolutePath().toString().replace("'", "''");
        String dst = parquetPath.toAbsolutePath().toString().replace("'", "''");
        try (Connection duck = DriverManager.getConnection("jdbc:duckdb:");
             Statement st = duck.createStatement()) {
            st.execute("COPY (SELECT * FROM read_csv_auto('" + src + "', header=true, all_varchar=false)) TO '" + dst + "' (FORMAT PARQUET)");
        }
    }

    private static String joinCsvRow(List<String> values) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) sb.append(',');
            String v = values.get(i);
            if (v == null) continue;
            boolean needsQuote = v.indexOf(',') >= 0 || v.indexOf('"') >= 0 || v.indexOf('\n') >= 0 || v.indexOf('\r') >= 0;
            if (needsQuote) {
                sb.append('"').append(v.replace("\"", "\"\"")).append('"');
            } else {
                sb.append(v);
            }
        }
        return sb.toString();
    }

    private static void safeDelete(Path p) {
        if (p == null) return;
        try {
            Files.deleteIfExists(p);
        } catch (IOException ignored) {
        }
    }

    /**
     * 打开严格只读会话：关闭自动提交、设置 JDBC readOnly、执行 SET TRANSACTION READ ONLY 与超时参数。
     * 返回包装后的连接，close() 时强制回滚再释放物理连接。
     */
    protected Connection openReadOnlyConnection(DataSourceConfigDto.ConnInfo info, int timeoutSeconds) throws SQLException {
        Connection raw = dataSourceService.openJdbcConnection(info);
        try {
            raw.setAutoCommit(false);
            raw.setReadOnly(true);
            try (Statement st = raw.createStatement()) {
                st.execute("SET TRANSACTION READ ONLY");
                st.execute("SET LOCAL statement_timeout = '" + Math.max(1, timeoutSeconds) * 1000L + "ms'");
                st.execute("SET LOCAL lock_timeout = '" + DEFAULT_LOCK_TIMEOUT_MS + "ms'");
            }
            return new RollbackOnCloseConnection(raw);
        } catch (SQLException e) {
            try {
                raw.rollback();
            } catch (SQLException ignored) {
            }
            try {
                raw.close();
            } catch (SQLException ignored) {
            }
            throw e;
        }
    }

    private Object formatCellValue(Object raw, String typeName, Set<String> notices) {
        if (raw == null) return null;
        if (raw instanceof Number || raw instanceof Boolean) {
            return raw;
        }
        if (GEOMETRY_TYPE_NAMES.contains(typeName)) {
            String s = String.valueOf(raw);
            if (s.length() > 160) {
                notices.add("检测到空间几何列（" + typeName + "），原始编码已截断，建议在 SQL 中使用 ST_AsGeoJSON / ST_Area / ST_Centroid / ST_GeometryType 等 PostGIS 函数进行空间汇总。");
                return s.substring(0, 160) + "...(geometry truncated)";
            }
            return s;
        }
        if (raw instanceof byte[] bytes) {
            notices.add("检测到二进制列，已省略原始字节内容。");
            return "<binary:" + bytes.length + " bytes>";
        }
        String text = String.valueOf(raw);
        if (text.length() > MAX_CELL_TEXT_LEN) {
            return text.substring(0, MAX_CELL_TEXT_LEN) + "...(truncated)";
        }
        return text;
    }

    private List<TableMetaRow> fetchTables(
            Connection conn,
            String schema,
            String tablePattern,
            List<String> tableNames,
            int limit
    ) throws SQLException {
        StringBuilder sql = new StringBuilder("""
                SELECT n.nspname AS schema_name,
                       c.relname AS table_name,
                       CASE c.relkind
                           WHEN 'r' THEN 'TABLE'
                           WHEN 'p' THEN 'PARTITIONED_TABLE'
                           WHEN 'v' THEN 'VIEW'
                           WHEN 'm' THEN 'MATERIALIZED_VIEW'
                           WHEN 'f' THEN 'FOREIGN_TABLE'
                           ELSE c.relkind::text
                       END AS table_type,
                       COALESCE(obj_description(c.oid, 'pg_class'), '') AS table_comment,
                       GREATEST(COALESCE(c.reltuples, 0)::bigint, 0) AS est_rows
                FROM pg_class c
                JOIN pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname = ?
                  AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
                """);
        List<Object> params = new ArrayList<>();
        params.add(schema);

        if (tableNames != null && !tableNames.isEmpty()) {
            sql.append(" AND c.relname IN (");
            for (int i = 0; i < tableNames.size(); i++) {
                if (i > 0) sql.append(',');
                sql.append('?');
                params.add(tableNames.get(i).trim());
            }
            sql.append(')');
        } else if (tablePattern != null && !tablePattern.isBlank()) {
            sql.append(" AND c.relname ILIKE ?");
            String p = tablePattern.trim();
            params.add(p.contains("%") || p.contains("_") ? p : "%" + p + "%");
        }

        sql.append(" ORDER BY c.relname ASC LIMIT ?");
        params.add(limit);

        List<TableMetaRow> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                ps.setObject(i + 1, params.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new TableMetaRow(
                            rs.getString("schema_name"),
                            rs.getString("table_name"),
                            rs.getString("table_type"),
                            rs.getString("table_comment"),
                            rs.getLong("est_rows")
                    ));
                }
            }
        }
        return out;
    }

    private Map<String, Set<String>> fetchPrimaryKeys(Connection conn, String schema, List<String> tables) throws SQLException {
        String placeholders = String.join(",", Collections.nCopies(tables.size(), "?"));
        String sql = """
                SELECT c.relname AS table_name, a.attname AS col_name
                FROM pg_index i
                JOIN pg_class c ON c.oid = i.indrelid
                JOIN pg_namespace n ON n.oid = c.relnamespace
                JOIN pg_attribute a ON a.attrelid = c.oid AND a.attnum = ANY(i.indkey)
                WHERE i.indisprimary AND n.nspname = ? AND c.relname IN (""" + placeholders + ")";
        Map<String, Set<String>> map = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            for (int i = 0; i < tables.size(); i++) {
                ps.setString(i + 2, tables.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    map.computeIfAbsent(rs.getString("table_name"), k -> new LinkedHashSet<>())
                            .add(rs.getString("col_name"));
                }
            }
        }
        return map;
    }

    private Map<String, Map<String, SpatialColumnMeta>> fetchSpatialColumns(
            Connection conn,
            String schema,
            List<String> tables
    ) {
        Map<String, Map<String, SpatialColumnMeta>> result = new HashMap<>();
        String placeholders = String.join(",", Collections.nCopies(tables.size(), "?"));
        String geomSql = """
                SELECT f_table_name AS table_name, f_geometry_column AS col_name, type AS geom_type, srid
                FROM geometry_columns
                WHERE f_table_schema = ? AND f_table_name IN (""" + placeholders + ")";
        collectSpatialRows(conn, geomSql, schema, tables, result);

        String geogSql = """
                SELECT f_table_name AS table_name, f_geography_column AS col_name, type AS geom_type, srid
                FROM geography_columns
                WHERE f_table_schema = ? AND f_table_name IN (""" + placeholders + ")";
        collectSpatialRows(conn, geogSql, schema, tables, result);
        return result;
    }

    private void collectSpatialRows(
            Connection conn,
            String sql,
            String schema,
            List<String> tables,
            Map<String, Map<String, SpatialColumnMeta>> out
    ) {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            for (int i = 0; i < tables.size(); i++) {
                ps.setString(i + 2, tables.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String tbl = rs.getString("table_name");
                    String col = rs.getString("col_name");
                    String type = rs.getString("geom_type");
                    int srid = rs.getInt("srid");
                    out.computeIfAbsent(tbl, k -> new HashMap<>())
                            .put(col, new SpatialColumnMeta(type, rs.wasNull() ? null : srid));
                }
            }
        } catch (SQLException e) {
            // 非 PostGIS 实例可能没有 geometry_columns / geography_columns 视图，降级忽略
            log.debug("Optional PostGIS spatial metadata query skipped: {}", e.getMessage());
        }
    }

    private Map<String, List<ColumnInfo>> fetchColumns(
            Connection conn,
            String schema,
            List<String> tables,
            Map<String, Set<String>> pkMap,
            Map<String, Map<String, SpatialColumnMeta>> spatialMap
    ) throws SQLException {
        String placeholders = String.join(",", Collections.nCopies(tables.size(), "?"));
        String sql = """
                SELECT c.relname AS table_name,
                       a.attname AS col_name,
                       pg_catalog.format_type(a.atttypid, a.atttypmod) AS data_type,
                       NOT a.attnotnull AS is_nullable,
                       COALESCE(col_description(c.oid, a.attnum), '') AS col_comment
                FROM pg_attribute a
                JOIN pg_class c ON c.oid = a.attrelid
                JOIN pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname = ?
                  AND c.relname IN (""" + placeholders + """
                  )
                  AND a.attnum > 0
                  AND NOT a.attisdropped
                ORDER BY c.relname ASC, a.attnum ASC
                """;
        Map<String, List<ColumnInfo>> map = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            for (int i = 0; i < tables.size(); i++) {
                ps.setString(i + 2, tables.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String tbl = rs.getString("table_name");
                    String col = rs.getString("col_name");
                    boolean isPk = pkMap.getOrDefault(tbl, Set.of()).contains(col);
                    SpatialColumnMeta spatial = spatialMap.getOrDefault(tbl, Map.of()).get(col);
                    map.computeIfAbsent(tbl, k -> new ArrayList<>()).add(new ColumnInfo(
                            col,
                            rs.getString("data_type"),
                            rs.getBoolean("is_nullable"),
                            isPk,
                            rs.getString("col_comment"),
                            spatial == null ? null : spatial.geomType(),
                            spatial == null ? null : spatial.srid()
                    ));
                }
            }
        }
        return map;
    }

    private String queryScalarString(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? safeStr(rs.getString(1)) : "";
        }
    }

    private String queryOptionalPostgisVersion(Connection conn) {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT PostGIS_Version()")) {
            return rs.next() ? safeStr(rs.getString(1)) : "";
        } catch (SQLException e) {
            return "";
        }
    }

    private BusinessException translateSqlException(String prefix, SQLException e) {
        String state = e.getSQLState();
        if ("57014".equals(state)) {
            return new BusinessException(408, prefix + "：查询超时，请增加过滤条件、缩小时间/空间范围或使用聚合下推");
        }
        if ("25006".equals(state)) {
            return new BusinessException(403, prefix + "：只读事务拒绝任何写入或状态修改操作");
        }
        if ("55P03".equals(state)) {
            return new BusinessException(409, prefix + "：等待表锁超时，请稍后重试");
        }
        String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage().replace('\n', ' ').trim();
        if (msg.length() > 300) msg = msg.substring(0, 300) + "...";
        return new BusinessException(400, prefix + ": " + msg);
    }

    private static String ensureUniqueLabel(String base, Set<String> seen, int index) {
        if (seen.add(base)) return base;
        String candidate = base + "_" + index;
        int suffix = index;
        while (!seen.add(candidate)) {
            suffix++;
            candidate = base + "_" + suffix;
        }
        return candidate;
    }

    private static String safeStr(String s) {
        return s == null ? "" : s;
    }

    private record TableMetaRow(String schema, String tableName, String tableType, String comment, long estimatedRows) {}
    private record SpatialColumnMeta(String geomType, Integer srid) {}

    /**
     * 轻量只读连接包装：关闭前强制回滚，避免连接池或会话残留事务状态。
     */
    private static final class RollbackOnCloseConnection implements Connection {
        private final Connection delegate;

        private RollbackOnCloseConnection(Connection delegate) {
            this.delegate = delegate;
        }

        @Override
        public void close() throws SQLException {
            try {
                if (!delegate.isClosed()) {
                    delegate.rollback();
                }
            } catch (SQLException ignored) {
            } finally {
                delegate.close();
            }
        }

        @Override public Statement createStatement() throws SQLException { return delegate.createStatement(); }
        @Override public PreparedStatement prepareStatement(String sql) throws SQLException { return delegate.prepareStatement(sql); }
        @Override public CallableStatement prepareCall(String sql) throws SQLException { return delegate.prepareCall(sql); }
        @Override public String nativeSQL(String sql) throws SQLException { return delegate.nativeSQL(sql); }
        @Override public void setAutoCommit(boolean autoCommit) throws SQLException { delegate.setAutoCommit(autoCommit); }
        @Override public boolean getAutoCommit() throws SQLException { return delegate.getAutoCommit(); }
        @Override public void commit() throws SQLException { throw new SQLException("Read-only connection forbids commit"); }
        @Override public void rollback() throws SQLException { delegate.rollback(); }
        @Override public boolean isClosed() throws SQLException { return delegate.isClosed(); }
        @Override public DatabaseMetaData getMetaData() throws SQLException { return delegate.getMetaData(); }
        @Override public void setReadOnly(boolean readOnly) throws SQLException { delegate.setReadOnly(readOnly); }
        @Override public boolean isReadOnly() throws SQLException { return delegate.isReadOnly(); }
        @Override public void setCatalog(String catalog) throws SQLException { delegate.setCatalog(catalog); }
        @Override public String getCatalog() throws SQLException { return delegate.getCatalog(); }
        @Override public void setTransactionIsolation(int level) throws SQLException { delegate.setTransactionIsolation(level); }
        @Override public int getTransactionIsolation() throws SQLException { return delegate.getTransactionIsolation(); }
        @Override public SQLWarning getWarnings() throws SQLException { return delegate.getWarnings(); }
        @Override public void clearWarnings() throws SQLException { delegate.clearWarnings(); }
        @Override public Statement createStatement(int a, int b) throws SQLException { return delegate.createStatement(a, b); }
        @Override public PreparedStatement prepareStatement(String sql, int a, int b) throws SQLException { return delegate.prepareStatement(sql, a, b); }
        @Override public CallableStatement prepareCall(String sql, int a, int b) throws SQLException { return delegate.prepareCall(sql, a, b); }
        @Override public Map<String, Class<?>> getTypeMap() throws SQLException { return delegate.getTypeMap(); }
        @Override public void setTypeMap(Map<String, Class<?>> map) throws SQLException { delegate.setTypeMap(map); }
        @Override public void setHoldability(int holdability) throws SQLException { delegate.setHoldability(holdability); }
        @Override public int getHoldability() throws SQLException { return delegate.getHoldability(); }
        @Override public Savepoint setSavepoint() throws SQLException { return delegate.setSavepoint(); }
        @Override public Savepoint setSavepoint(String name) throws SQLException { return delegate.setSavepoint(name); }
        @Override public void rollback(Savepoint savepoint) throws SQLException { delegate.rollback(savepoint); }
        @Override public void releaseSavepoint(Savepoint savepoint) throws SQLException { delegate.releaseSavepoint(savepoint); }
        @Override public Statement createStatement(int a, int b, int c) throws SQLException { return delegate.createStatement(a, b, c); }
        @Override public PreparedStatement prepareStatement(String sql, int a, int b, int c) throws SQLException { return delegate.prepareStatement(sql, a, b, c); }
        @Override public CallableStatement prepareCall(String sql, int a, int b, int c) throws SQLException { return delegate.prepareCall(sql, a, b, c); }
        @Override public PreparedStatement prepareStatement(String sql, int autoGeneratedKeys) throws SQLException { return delegate.prepareStatement(sql, autoGeneratedKeys); }
        @Override public PreparedStatement prepareStatement(String sql, int[] columnIndexes) throws SQLException { return delegate.prepareStatement(sql, columnIndexes); }
        @Override public PreparedStatement prepareStatement(String sql, String[] columnNames) throws SQLException { return delegate.prepareStatement(sql, columnNames); }
        @Override public Clob createClob() throws SQLException { return delegate.createClob(); }
        @Override public Blob createBlob() throws SQLException { return delegate.createBlob(); }
        @Override public NClob createNClob() throws SQLException { return delegate.createNClob(); }
        @Override public SQLXML createSQLXML() throws SQLException { return delegate.createSQLXML(); }
        @Override public boolean isValid(int timeout) throws SQLException { return delegate.isValid(timeout); }
        @Override public void setClientInfo(String name, String value) throws SQLClientInfoException { delegate.setClientInfo(name, value); }
        @Override public void setClientInfo(Properties properties) throws SQLClientInfoException { delegate.setClientInfo(properties); }
        @Override public String getClientInfo(String name) throws SQLException { return delegate.getClientInfo(name); }
        @Override public Properties getClientInfo() throws SQLException { return delegate.getClientInfo(); }
        @Override public Array createArrayOf(String typeName, Object[] elements) throws SQLException { return delegate.createArrayOf(typeName, elements); }
        @Override public Struct createStruct(String typeName, Object[] attributes) throws SQLException { return delegate.createStruct(typeName, attributes); }
        @Override public void setSchema(String schema) throws SQLException { delegate.setSchema(schema); }
        @Override public String getSchema() throws SQLException { return delegate.getSchema(); }
        @Override public void abort(java.util.concurrent.Executor executor) throws SQLException { delegate.abort(executor); }
        @Override public void setNetworkTimeout(java.util.concurrent.Executor executor, int milliseconds) throws SQLException { delegate.setNetworkTimeout(executor, milliseconds); }
        @Override public int getNetworkTimeout() throws SQLException { return delegate.getNetworkTimeout(); }
        @Override public <T> T unwrap(Class<T> iface) throws SQLException { return delegate.unwrap(iface); }
        @Override public boolean isWrapperFor(Class<?> iface) throws SQLException { return delegate.isWrapperFor(iface); }
    }
}
