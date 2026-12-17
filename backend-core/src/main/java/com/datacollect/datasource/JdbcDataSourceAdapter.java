package com.datacollect.datasource;

import com.datacollect.common.BusinessException;
import com.datacollect.common.PageResult;
import org.springframework.stereotype.Component;

import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;

@Component
public class JdbcDataSourceAdapter implements DataSourceAdapter {
    private static final Set<String> SUPPORTED = Set.of("POSTGRESQL", "MYSQL", "ORACLE", "DAMENG", "HIVE", "ICEBERG", "TRINO");
    private static final Pattern SAFE_IDENT = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_$.]*$");

    @Override
    public boolean supports(String dsType) {
        return dsType != null && SUPPORTED.contains(dsType.toUpperCase());
    }

    @Override
    public String buildJdbcUrl(DataSourceConfigDto.ConnInfo info) {
        String type = info.dsType().toUpperCase();
        int port = info.port() != null ? info.port() : defaultPort(type);
        String db = info.databaseName() != null ? info.databaseName() : "";
        return switch (type) {
            case "POSTGRESQL" -> String.format("jdbc:postgresql://%s:%d/%s", info.host(), port, db);
            case "MYSQL" -> String.format("jdbc:mysql://%s:%d/%s?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai", info.host(), port, db);
            case "ORACLE" -> String.format("jdbc:oracle:thin:@//%s:%d/%s", info.host(), port, db);
            case "DAMENG" -> String.format("jdbc:dm://%s:%d/%s", info.host(), port, db);
            case "HIVE" -> String.format("jdbc:hive2://%s:%d/%s", info.host(), port, db);
            case "ICEBERG", "TRINO" -> String.format("jdbc:trino://%s:%d/%s", info.host(), port, db);
            default -> throw new BusinessException("不支持的 JDBC 数据源类型: " + type);
        };
    }

    private int defaultPort(String type) {
        return switch (type) {
            case "POSTGRESQL" -> 5432;
            case "MYSQL" -> 3306;
            case "ORACLE" -> 1521;
            case "DAMENG" -> 5236;
            case "HIVE" -> 10000;
            case "ICEBERG", "TRINO" -> 8080;
            default -> 5432;
        };
    }

    private String driverClassName(String type) {
        return switch (type) {
            case "POSTGRESQL" -> "org.postgresql.Driver";
            case "MYSQL" -> "com.mysql.cj.jdbc.Driver";
            case "ORACLE" -> "oracle.jdbc.OracleDriver";
            case "DAMENG" -> "dm.jdbc.driver.DmDriver";
            case "HIVE" -> "org.apache.hive.jdbc.HiveDriver";
            case "ICEBERG", "TRINO" -> "io.trino.jdbc.TrinoDriver";
            default -> throw new BusinessException("未知驱动类型: " + type);
        };
    }

    private static class MissingDriver extends BusinessException {
        MissingDriver(String message) { super(message); }
    }

    Connection openConnection(DataSourceConfigDto.ConnInfo info) throws SQLException {
        String type = info.dsType().toUpperCase();
        String driver = driverClassName(type);
        try {
            Class.forName(driver);
        } catch (ClassNotFoundException | LinkageError e) {
            throw new MissingDriver("未加载 " + type + " 驱动或其依赖，请核对后端打包内容 (" + driver + ")");
        }
        DriverManager.setLoginTimeout(8);
        try {
            return DriverManager.getConnection(buildJdbcUrl(info), info.username(), info.plainPassword());
        } catch (LinkageError e) {
            throw new MissingDriver(type + " 驱动依赖加载失败 " + e.getMessage());
        }
    }

    private void validateIdent(String ident, String label) {
        if (ident == null || !SAFE_IDENT.matcher(ident).matches()) {
            throw new BusinessException("非法的" + label + "名称: " + ident);
        }
    }

    @Override
    public Map<String, Object> testConnection(DataSourceConfigDto.ConnInfo info) {
        long start = System.currentTimeMillis();
        try (Connection conn = openConnection(info)) {
            DatabaseMetaData meta = conn.getMetaData();
            if (Set.of("TRINO","ICEBERG","HIVE").contains(info.dsType().toUpperCase())) {
                try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT 1")) {
                    if (!rs.next()) throw new SQLException("连接探测未返回结果");
                }
            }
            long elapsed = System.currentTimeMillis() - start;
            return Map.of(
                    "success", true,
                    "latencyMs", elapsed,
                    "productName", meta.getDatabaseProductName(),
                    "productVersion", meta.getDatabaseProductVersion(),
                    "jdbcUrl", buildJdbcUrl(info)
            );
        } catch (Exception e) {
            return Map.of(
                    "success", false,
                    "failureType", e instanceof MissingDriver ? "DRIVER_MISSING" : "CONNECTION_FAILED",
                    "latencyMs", System.currentTimeMillis() - start,
                    "message", e.getMessage() != null ? e.getMessage() : "连接失败",
                    "jdbcUrl", buildJdbcUrl(info)
            );
        }
    }

    private String metadataSchema(Connection conn, DataSourceConfigDto.ConnInfo info) throws SQLException {
        return switch (info.dsType().toUpperCase()) {
            case "POSTGRESQL" -> "public";
            case "MYSQL" -> null;
            case "HIVE" -> info.databaseName();
            default -> conn.getSchema();
        };
    }

    @Override
    public List<String> listTables(DataSourceConfigDto.ConnInfo info) {
        List<String> tables = new ArrayList<>();
        try (Connection conn = openConnection(info)) {
            DatabaseMetaData meta = conn.getMetaData();
            String schema = metadataSchema(conn, info);
            try (ResultSet rs = meta.getTables(conn.getCatalog(), schema, "%", new String[]{"TABLE", "VIEW"})) {
                while (rs.next()) {
                    tables.add(rs.getString("TABLE_NAME"));
                }
            }
            Collections.sort(tables);
            return tables;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("获取表列表失败: " + e.getMessage());
        }
    }

    @Override
    public List<Map<String, Object>> getTableSchema(DataSourceConfigDto.ConnInfo info, String tableName) {
        validateIdent(tableName, "表");
        List<Map<String, Object>> cols = new ArrayList<>();
        try (Connection conn = openConnection(info)) {
            DatabaseMetaData meta = conn.getMetaData();
            String schema = metadataSchema(conn, info);
            try (ResultSet rs = meta.getColumns(conn.getCatalog(), schema, tableName, "%")) {
                while (rs.next()) {
                    Map<String, Object> col = new LinkedHashMap<>();
                    col.put("name", rs.getString("COLUMN_NAME"));
                    col.put("type", rs.getString("TYPE_NAME"));
                    col.put("size", rs.getInt("COLUMN_SIZE"));
                    col.put("nullable", rs.getInt("NULLABLE") == DatabaseMetaData.columnNullable);
                    col.put("remarks", rs.getString("REMARKS"));
                    cols.add(col);
                }
            }
            return cols;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("获取表结构失败: " + e.getMessage());
        }
    }

    static String pageClause(String type, long offset, int size) {
        return switch (type.toUpperCase()) {
            case "ORACLE" -> " OFFSET " + offset + " ROWS FETCH NEXT " + size + " ROWS ONLY";
            case "HIVE" -> " LIMIT " + offset + ", " + size;
            case "TRINO", "ICEBERG" -> " OFFSET " + offset + " LIMIT " + size;
            default -> " LIMIT " + size + " OFFSET " + offset;
        };
    }

    @Override
    public PageResult<Map<String, Object>> queryTable(DataSourceConfigDto.ConnInfo info, DataSourceConfigDto.QueryRequest req) {
        validateIdent(req.tableName(), "表");
        StringBuilder where = new StringBuilder();
        List<Object> args = new ArrayList<>();
        if (req.filterColumn() != null && !req.filterColumn().isBlank() && req.filterValue() != null && !req.filterValue().isBlank()) {
            validateIdent(req.filterColumn(), "过滤字段");
            String op = req.filterOp() == null ? "LIKE" : req.filterOp().toUpperCase();
            String textType = switch (info.dsType().toUpperCase()) {
                case "MYSQL" -> "CHAR";
                case "HIVE" -> "STRING";
                case "ORACLE", "DAMENG" -> "VARCHAR2(4000)";
                case "TRINO", "ICEBERG" -> "VARCHAR";
                default -> "TEXT";
            };
            String text = "CAST(" + req.filterColumn() + " AS " + textType + ")";
            switch (op) {
                case "EQ", "=" -> { where.append(" WHERE ").append(text).append(" = ?"); args.add(req.filterValue()); }
                case "NE", "!=" -> { where.append(" WHERE ").append(text).append(" <> ?"); args.add(req.filterValue()); }
                case "GT", ">" -> { where.append(" WHERE ").append(req.filterColumn()).append(" > ?"); args.add(parseNumberOrString(req.filterValue())); }
                case "LT", "<" -> { where.append(" WHERE ").append(req.filterColumn()).append(" < ?"); args.add(parseNumberOrString(req.filterValue())); }
                default -> { where.append(" WHERE ").append(text).append(" LIKE ?"); args.add("%" + req.filterValue() + "%"); }
            }
        }

        String countSql = "SELECT COUNT(*) FROM " + req.tableName() + where;
        long offset = (req.safePage() - 1L) * req.safeSize();
        String dataSql = "SELECT * FROM " + req.tableName() + where + pageClause(info.dsType(), offset, req.safeSize());

        try (Connection conn = openConnection(info)) {
            long total = 0;
            try (PreparedStatement ps = conn.prepareStatement(countSql)) {
                bindArgs(ps, args);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) total = rs.getLong(1);
                }
            }
            List<Map<String, Object>> rows = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(dataSql)) {
                bindArgs(ps, args);
                try (ResultSet rs = ps.executeQuery()) {
                    ResultSetMetaData md = rs.getMetaData();
                    int colCount = md.getColumnCount();
                    while (rs.next()) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int i = 1; i <= colCount; i++) {
                            row.put(md.getColumnLabel(i), rs.getObject(i));
                        }
                        rows.add(row);
                    }
                }
            }
            return new PageResult<>(rows, total, req.safePage(), req.safeSize());
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("数据查询失败: " + e.getMessage());
        }
    }

    @Override
    public Map<String, Object> statsTable(DataSourceConfigDto.ConnInfo info, String tableName) {
        validateIdent(tableName, "表");
        List<Map<String, Object>> schema = getTableSchema(info, tableName);
        try (Connection conn = openConnection(info)) {
            long rowCount = 0;
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + tableName)) {
                if (rs.next()) rowCount = rs.getLong(1);
            }
            List<Map<String, Object>> columnStats = new ArrayList<>();
            for (Map<String, Object> col : schema) {
                String colName = (String) col.get("name");
                String colType = String.valueOf(col.get("type")).toUpperCase();
                boolean numeric = colType.contains("INT") || colType.contains("NUM") || colType.contains("DEC")
                        || colType.contains("FLOAT") || colType.contains("DOUBLE") || colType.contains("REAL");
                Map<String, Object> stat = new LinkedHashMap<>();
                stat.put("column", colName);
                stat.put("type", colType);

                String sql = numeric
                        ? String.format("SELECT COUNT(*) - COUNT(%1$s) AS null_cnt, COUNT(DISTINCT %1$s) AS distinct_cnt, MIN(%1$s) AS min_val, MAX(%1$s) AS max_val, AVG(%1$s) AS avg_val FROM %2$s", colName, tableName)
                        : String.format("SELECT COUNT(*) - COUNT(%1$s) AS null_cnt, COUNT(DISTINCT %1$s) AS distinct_cnt FROM %2$s", colName, tableName);
                try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
                    if (rs.next()) {
                        stat.put("nullCount", rs.getLong("null_cnt"));
                        stat.put("distinctCount", rs.getLong("distinct_cnt"));
                        if (numeric) {
                            stat.put("min", rs.getObject("min_val"));
                            stat.put("max", rs.getObject("max_val"));
                            stat.put("avg", rs.getObject("avg_val"));
                        }
                    }
                }
                columnStats.add(stat);
            }
            return Map.of("tableName", tableName, "rowCount", rowCount, "columnCount", schema.size(), "columns", columnStats);
        } catch (Exception e) {
            throw new BusinessException("表统计失败: " + e.getMessage());
        }
    }

    @Override
    public Map<String, Object> executeSql(DataSourceConfigDto.ConnInfo info, String sql) {
        return executeQueryWithTimeout(info, sql, 120);
    }

    @Override
    public Map<String, Object> executeQueryWithTimeout(DataSourceConfigDto.ConnInfo info, String sql, int timeoutSec) {
        try (Connection conn = openConnection(info); Statement st = conn.createStatement()) {
            if (timeoutSec > 0) {
                try { st.setQueryTimeout(timeoutSec); } catch (Exception ignored) {}
            }
            boolean hasResultSet = st.execute(sql);
            if (hasResultSet) {
                List<Map<String, Object>> rows = new ArrayList<>();
                try (ResultSet rs = st.getResultSet()) {
                    ResultSetMetaData md = rs.getMetaData();
                    int c = md.getColumnCount();
                    while (rs.next()) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int i = 1; i <= c; i++) row.put(md.getColumnLabel(i), rs.getObject(i));
                        rows.add(row);
                    }
                }
                return Map.of("type", "QUERY", "rows", rows, "count", rows.size());
            } else {
                return Map.of("type", "UPDATE", "affectedRows", st.getUpdateCount());
            }
        } catch (Exception e) {
            throw new BusinessException("SQL 执行失败: " + e.getMessage());
        }
    }

    @Override
    public Map<String, Object> executeParameterizedQuery(DataSourceConfigDto.ConnInfo info, String sql, List<Object> params, int timeoutSec) {
        try (Connection conn = openConnection(info); PreparedStatement ps = conn.prepareStatement(sql)) {
            if (timeoutSec > 0) {
                try { ps.setQueryTimeout(timeoutSec); } catch (Exception ignored) {}
            }
            if (params != null && !params.isEmpty()) {
                bindArgs(ps, params);
            }
            List<Map<String, Object>> rows = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                ResultSetMetaData md = rs.getMetaData();
                int c = md.getColumnCount();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= c; i++) {
                        row.put(md.getColumnLabel(i), rs.getObject(i));
                    }
                    rows.add(row);
                }
            }
            return Map.of("type", "QUERY", "rows", rows, "count", rows.size());
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("参数化查询执行失败: " + e.getMessage());
        }
    }

    @Override
    public int executeParameterizedUpdate(DataSourceConfigDto.ConnInfo info, String sql, List<Object> params) {
        try (Connection conn = openConnection(info); PreparedStatement ps = conn.prepareStatement(sql)) {
            try { ps.setQueryTimeout(60); } catch (Exception ignored) {}
            bindArgs(ps, params);
            return ps.executeUpdate();
        } catch (Exception e) {
            throw new BusinessException("参数化更新失败: " + e.getMessage());
        }
    }

    @Override
    public List<String> getPrimaryKeyColumns(DataSourceConfigDto.ConnInfo info, String tableName) {
        validateIdent(tableName, "表");
        List<String> pks = new ArrayList<>();
        try (Connection conn = openConnection(info)) {
            DatabaseMetaData meta = conn.getMetaData();
            String schema = metadataSchema(conn, info);
            String[] parts = tableName.split("\\.");
            if (parts.length == 2) schema = parts[0];
            try (ResultSet rs = meta.getPrimaryKeys(conn.getCatalog(), schema, parts[parts.length - 1])) {
                while (rs.next()) {
                    pks.add(rs.getString("COLUMN_NAME"));
                }
            }
        } catch (Exception ignored) {
        }
        return pks;
    }

    private Object parseNumberOrString(String v) {
        try {
            return Double.parseDouble(v);
        } catch (NumberFormatException e) {
            return v;
        }
    }

    private void bindArgs(PreparedStatement ps, List<Object> args) throws SQLException {
        for (int i = 0; i < args.size(); i++) {
            ps.setObject(i + 1, args.get(i));
        }
    }
}
