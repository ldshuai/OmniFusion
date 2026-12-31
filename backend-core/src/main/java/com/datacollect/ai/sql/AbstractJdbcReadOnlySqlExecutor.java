package com.datacollect.ai.sql;

import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.temporal.Temporal;
import java.util.*;

/**
 * 多数据源只读 SQL 执行器公共模板基类：
 * - 统一承担 JSON 有界查询、流式 CSV / Parquet 导出、列标签去重、非标准 JDBC 类型归一化与双层敏感列脱敏；
 * - 子类仅实现方言连接初始化、元数据查询与少量方言值格式化钩子。
 */
public abstract class AbstractJdbcReadOnlySqlExecutor implements ReadOnlySqlExecutor {

    protected static final int MAX_CELL_TEXT_LEN = 1200;

    protected final Logger log = LoggerFactory.getLogger(getClass());
    protected final DataSourceService dataSourceService;
    protected final ReadOnlySqlGuard guard;

    protected AbstractJdbcReadOnlySqlExecutor(DataSourceService dataSourceService, ReadOnlySqlGuard guard) {
        this.dataSourceService = dataSourceService;
        this.guard = guard;
    }

    /**
     * 打开严格只读会话（传统关系库使用 RollbackOnCloseConnection，无事务引擎如 Trino 返回原始连接）。
     */
    protected abstract Connection openReadOnlyConnection(DataSourceConfigDto.ConnInfo info, int timeoutSeconds) throws SQLException;

    /**
     * 方言特有值格式化钩子；返回非 null 时直接采用，返回 null 时走基类通用归一化逻辑。
     */
    protected Object formatDialectValue(Object raw, String typeName, Set<String> notices) {
        return null;
    }

    /**
     * 执行器是否允许设置 JDBC fetchSize（部分驱动如 MySQL 默认需特殊值，常规正数安全）。
     */
    protected void configureStatement(Statement st, int timeoutSeconds, int fetchSize, int maxRows) throws SQLException {
        try {
            st.setQueryTimeout(Math.max(1, timeoutSeconds));
        } catch (SQLFeatureNotSupportedException ignored) {
        }
        try {
            if (fetchSize > 0) st.setFetchSize(fetchSize);
        } catch (SQLFeatureNotSupportedException ignored) {
        }
        try {
            if (maxRows > 0) st.setMaxRows(maxRows);
        } catch (SQLFeatureNotSupportedException ignored) {
        }
    }

    @Override
    public SqlQueryResult executeJson(DataSourceConfigDto.ConnInfo info, String validatedSql, int maxRows, int timeoutSeconds) {
        int safeMaxRows = Math.max(1, Math.min(2000, maxRows));
        long startNs = System.nanoTime();

        try (Connection conn = openReadOnlyConnection(info, timeoutSeconds);
             Statement st = conn.createStatement()) {
            configureStatement(st, timeoutSeconds, Math.min(500, safeMaxRows + 1), safeMaxRows + 1);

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
                    String tableName = safeTableName(md, i);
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
            configureStatement(st, timeoutSeconds, 1000, safeMaxRows + 1);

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
                    String tableName = safeTableName(md, i);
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

    protected Object formatCellValue(Object raw, String typeName, Set<String> notices) {
        if (raw == null) return null;
        Object dialectFormatted = formatDialectValue(raw, typeName, notices);
        if (dialectFormatted != null) {
            return dialectFormatted;
        }
        if (raw instanceof Number || raw instanceof Boolean) {
            return raw;
        }
        if (raw instanceof byte[] bytes) {
            notices.add("检测到二进制列，已省略原始字节内容。");
            return "<binary:" + bytes.length + " bytes>";
        }
        if (raw instanceof Blob blob) {
            notices.add("检测到二进制大对象列（BLOB），已省略原始字节内容。");
            try {
                return "<blob:" + blob.length() + " bytes>";
            } catch (SQLException e) {
                return "<blob>";
            }
        }
        if (raw instanceof Clob clob) {
            return readClobBounded(clob);
        }
        if (raw instanceof Timestamp || raw instanceof java.sql.Date || raw instanceof Time || raw instanceof Temporal) {
            return String.valueOf(raw);
        }
        // 兼容 Oracle oracle.sql.TIMESTAMP / TIMESTAMPTZ / ROWID 等专有驱动类，避免 Jackson 序列化异常
        String clsName = raw.getClass().getName();
        if (clsName.startsWith("oracle.sql.")) {
            try {
                Object sv = raw.getClass().getMethod("stringValue").invoke(raw);
                return truncateText(sv == null ? "" : String.valueOf(sv));
            } catch (Exception ignored) {
            }
        }
        return truncateText(String.valueOf(raw));
    }

    protected String readClobBounded(Clob clob) {
        try (Reader reader = clob.getCharacterStream()) {
            if (reader == null) return "";
            char[] buf = new char[MAX_CELL_TEXT_LEN + 1];
            int total = 0;
            while (total < buf.length) {
                int n = reader.read(buf, total, buf.length - total);
                if (n < 0) break;
                total += n;
            }
            if (total > MAX_CELL_TEXT_LEN) {
                return new String(buf, 0, MAX_CELL_TEXT_LEN) + "...(truncated)";
            }
            return new String(buf, 0, total);
        } catch (Exception e) {
            return "<clob>";
        }
    }

    protected String truncateText(String text) {
        if (text == null) return "";
        return text.length() > MAX_CELL_TEXT_LEN ? text.substring(0, MAX_CELL_TEXT_LEN) + "...(truncated)" : text;
    }

    /**
     * 统一默认 Schema 解析链：
     * filter.schema() -> info.extraProps().get("schema") -> conn.getSchema() -> dialectFallback
     */
    protected String resolveDefaultSchema(
            DataSourceConfigDto.ConnInfo info,
            SchemaFilter filter,
            Connection conn,
            String dialectFallback
    ) {
        if (filter != null && filter.schema() != null && !filter.schema().isBlank()) {
            return filter.schema().trim();
        }
        if (info != null && info.extraProps() != null) {
            Object extraSchema = info.extraProps().get("schema");
            if (extraSchema != null && !String.valueOf(extraSchema).isBlank()) {
                return String.valueOf(extraSchema).trim();
            }
        }
        if (conn != null) {
            try {
                String connSchema = conn.getSchema();
                if (connSchema != null && !connSchema.isBlank()) {
                    return connSchema.trim();
                }
            } catch (SQLException | AbstractMethodError ignored) {
            }
        }
        return dialectFallback == null ? "" : dialectFallback.trim();
    }

    protected String queryScalarString(Connection conn, String sql) {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return (rs != null && rs.next()) ? safeStr(rs.getString(1)) : "";
        } catch (SQLException e) {
            return "";
        }
    }

    protected BusinessException translateSqlException(String prefix, SQLException e) {
        String state = safeStr(e.getSQLState());
        int code = e.getErrorCode();
        String rawMsg = e.getMessage() == null ? "" : e.getMessage();
        String lowerMsg = rawMsg.toLowerCase(Locale.ROOT);

        if (e instanceof SQLTimeoutException
                || "57014".equals(state)
                || code == 3024 || code == 1317 || code == 1013
                || lowerMsg.contains("statement timeout")
                || lowerMsg.contains("max_execution_time")
                || lowerMsg.contains("exceeded maximum time")) {
            return new BusinessException(408, prefix + "：查询超时，请增加过滤条件、缩小时间/空间范围或使用聚合下推");
        }
        if ("25006".equals(state)
                || code == 1792 || code == 1456
                || lowerMsg.contains("read-only")
                || lowerMsg.contains("read only")) {
            return new BusinessException(403, prefix + "：只读事务拒绝任何写入或状态修改操作");
        }
        if ("55P03".equals(state) || code == 1205 || code == 54) {
            return new BusinessException(409, prefix + "：等待表锁超时，请稍后重试");
        }
        String msg = rawMsg.isBlank() ? e.getClass().getSimpleName() : rawMsg.replace('\n', ' ').trim();
        if (msg.length() > 300) msg = msg.substring(0, 300) + "...";
        return new BusinessException(400, prefix + ": " + msg);
    }

    protected static void rollbackAndCloseQuietly(Connection raw) {
        if (raw == null) return;
        try {
            raw.rollback();
        } catch (SQLException ignored) {
        }
        try {
            raw.close();
        } catch (SQLException ignored) {
        }
    }

    protected static String normalizeLikePattern(String raw) {
        String p = raw.trim();
        return p.contains("%") || p.contains("_") ? p : "%" + p + "%";
    }

    protected static String safeStr(String s) {
        return s == null ? "" : s;
    }

    private static String safeTableName(ResultSetMetaData md, int index) {
        try {
            return safeStr(md.getTableName(index));
        } catch (SQLException e) {
            return "";
        }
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
     * 轻量只读连接包装：关闭前强制回滚，避免连接池或会话残留事务状态。
     */
    protected static final class RollbackOnCloseConnection implements Connection {
        private final Connection delegate;

        protected RollbackOnCloseConnection(Connection delegate) {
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
