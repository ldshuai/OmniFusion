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
            case "MYSQL" -> String.format("jdbc:mysql://%s:%d/%s?useSSL=false&allowPublicKeyRetrieval=true&allowMultiQueries=false&serverTimezone=Asia/Shanghai", info.host(), port, db);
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
        String selectClause = buildSelectProjection(info, req.tableName());
        String dataSql = "SELECT " + selectClause + " FROM " + req.tableName() + where + pageClause(info.dsType(), offset, req.safeSize());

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
                            row.put(md.getColumnLabel(i), normalizeCellValue(rs.getObject(i)));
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

    private String buildSelectProjection(DataSourceConfigDto.ConnInfo info, String tableName) {
        if (!"POSTGRESQL".equalsIgnoreCase(info.dsType())) {
            return "*";
        }
        try {
            List<Map<String, Object>> schema = getTableSchema(info, tableName);
            if (schema == null || schema.isEmpty()) return "*";
            boolean hasSpatial = false;
            for (Map<String, Object> col : schema) {
                String t = String.valueOf(col.getOrDefault("type", "")).toLowerCase(Locale.ROOT);
                if (t.contains("geometry") || t.contains("geography")) {
                    hasSpatial = true;
                    break;
                }
            }
            if (!hasSpatial) return "*";
            List<String> exprs = new ArrayList<>(schema.size());
            for (Map<String, Object> col : schema) {
                String name = String.valueOf(col.get("name"));
                validateIdent(name, "字段");
                String quoted = "\"" + name + "\"";
                String t = String.valueOf(col.getOrDefault("type", "")).toLowerCase(Locale.ROOT);
                if (t.contains("geometry") || t.contains("geography")) {
                    exprs.add("ST_AsText(" + quoted + ") AS " + quoted);
                } else {
                    exprs.add(quoted);
                }
            }
            return String.join(", ", exprs);
        } catch (Exception ignored) {
            return "*";
        }
    }

    static Object normalizeCellValue(Object val) {
        if (val == null) return null;
        if ("org.postgresql.util.PGobject".equals(val.getClass().getName())) {
            try {
                return val.getClass().getMethod("getValue").invoke(val);
            } catch (Exception ignored) {
                return String.valueOf(val);
            }
        }
        if (val instanceof byte[] bytes) {
            return "<binary: " + bytes.length + " bytes>";
        }
        return val;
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
                            stat.put("min", normalizeCellValue(rs.getObject("min_val")));
                            stat.put("max", normalizeCellValue(rs.getObject("max_val")));
                            stat.put("avg", normalizeCellValue(rs.getObject("avg_val")));
                        }
                    }
                } catch (SQLException colEx) {
                    // 部分复杂类型（如 PostgreSQL json / xml）不支持直接 COUNT(DISTINCT col)，降级为转文本统计
                    String fallbackSql = String.format(
                            "SELECT COUNT(*) - COUNT(%1$s) AS null_cnt, COUNT(DISTINCT CAST(%1$s AS TEXT)) AS distinct_cnt FROM %2$s",
                            colName, tableName);
                    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(fallbackSql)) {
                        if (rs.next()) {
                            stat.put("nullCount", rs.getLong("null_cnt"));
                            stat.put("distinctCount", rs.getLong("distinct_cnt"));
                        }
                    } catch (SQLException ignored) {
                        stat.put("nullCount", null);
                        stat.put("distinctCount", null);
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
    public Map<String, Object> statsColumnDistribution(
            DataSourceConfigDto.ConnInfo info,
            String tableName,
            List<String> columns,
            List<String> groupBy,
            int topN
    ) {
        validateIdent(tableName, "表");
        int safeTopN = Math.max(1, Math.min(100, topN));
        List<String> reqCols = columns == null ? List.of() : columns.stream()
                .filter(c -> c != null && !c.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
        List<String> reqGroup = groupBy == null ? List.of() : groupBy.stream()
                .filter(c -> c != null && !c.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
        if (reqCols.isEmpty() && reqGroup.isEmpty()) {
            return statsTable(info, tableName);
        }

        List<Map<String, Object>> schema = getTableSchema(info, tableName);
        Map<String, String> schemaCols = new LinkedHashMap<>();
        for (Map<String, Object> col : schema) {
            String name = String.valueOf(col.get("name"));
            schemaCols.put(name.toLowerCase(java.util.Locale.ROOT), name);
        }
        List<String> resolvedCols = new ArrayList<>();
        for (String col : reqCols) {
            validateIdent(col, "统计字段");
            String actual = schemaCols.get(col.toLowerCase(java.util.Locale.ROOT));
            if (actual == null) {
                throw new BusinessException("表 " + tableName + " 中不存在字段: " + col);
            }
            resolvedCols.add(actual);
        }
        List<String> resolvedGroup = new ArrayList<>();
        for (String col : reqGroup) {
            validateIdent(col, "分组字段");
            String actual = schemaCols.get(col.toLowerCase(java.util.Locale.ROOT));
            if (actual == null) {
                throw new BusinessException("表 " + tableName + " 中不存在字段: " + col);
            }
            resolvedGroup.add(actual);
        }

        try (Connection conn = openConnection(info)) {
            long rowCount = 0;
            try (Statement st = conn.createStatement()) {
                try { st.setQueryTimeout(30); } catch (Exception ignored) {}
                try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + tableName)) {
                    if (rs.next()) rowCount = rs.getLong(1);
                }
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tableName", tableName);
            result.put("rowCount", rowCount);
            result.put("topN", safeTopN);

            if (!resolvedCols.isEmpty()) {
                Map<String, Object> distributions = new LinkedHashMap<>();
                for (String col : resolvedCols) {
                    long nullCnt = 0;
                    long distinctCnt = 0;
                    String summarySql = String.format(
                            "SELECT COUNT(*) - COUNT(%1$s) AS null_cnt, COUNT(DISTINCT %1$s) AS distinct_cnt FROM %2$s",
                            col, tableName
                    );
                    try (Statement st = conn.createStatement()) {
                        try { st.setQueryTimeout(30); } catch (Exception ignored) {}
                        try (ResultSet rs = st.executeQuery(summarySql)) {
                            if (rs.next()) {
                                nullCnt = rs.getLong("null_cnt");
                                distinctCnt = rs.getLong("distinct_cnt");
                            }
                        }
                    }

                    String distSql = String.format(
                            "SELECT %1$s AS val, COUNT(*) AS cnt FROM %2$s GROUP BY %1$s ORDER BY cnt DESC, %1$s ASC",
                            col, tableName
                    ) + pageClause(info.dsType(), 0, safeTopN);
                    List<Map<String, Object>> buckets = new ArrayList<>();
                    try (Statement st = conn.createStatement()) {
                        try { st.setQueryTimeout(30); } catch (Exception ignored) {}
                        try (ResultSet rs = st.executeQuery(distSql)) {
                            while (rs.next()) {
                                Object rawVal = rs.getObject("val");
                                long cnt = rs.getLong("cnt");
                                Map<String, Object> bucket = new LinkedHashMap<>();
                                bucket.put("value", rawVal == null ? "<NULL>" : rawVal);
                                bucket.put("isNull", rawVal == null);
                                bucket.put("count", cnt);
                                bucket.put("ratio", rowCount > 0 ? Math.round((double) cnt * 10000.0 / rowCount) / 10000.0 : 0.0);
                                buckets.add(bucket);
                            }
                        }
                    }

                    long totalBuckets = distinctCnt + (nullCnt > 0 ? 1 : 0);
                    Map<String, Object> colDist = new LinkedHashMap<>();
                    colDist.put("column", col);
                    colDist.put("nullCount", nullCnt);
                    colDist.put("distinctCount", distinctCnt);
                    colDist.put("truncated", totalBuckets > buckets.size());
                    colDist.put("buckets", buckets);
                    distributions.put(col, colDist);
                }
                result.put("distributions", distributions);
            }

            if (!resolvedGroup.isEmpty()) {
                String colsCsv = String.join(", ", resolvedGroup);
                String groupSql = String.format(
                        "SELECT %1$s, COUNT(*) AS cnt FROM %2$s GROUP BY %1$s ORDER BY cnt DESC",
                        colsCsv, tableName
                ) + pageClause(info.dsType(), 0, safeTopN + 1);
                List<Map<String, Object>> groups = new ArrayList<>();
                boolean truncated = false;
                try (Statement st = conn.createStatement()) {
                    try { st.setQueryTimeout(30); } catch (Exception ignored) {}
                    try (ResultSet rs = st.executeQuery(groupSql)) {
                        while (rs.next()) {
                            if (groups.size() >= safeTopN) {
                                truncated = true;
                                break;
                            }
                            Map<String, Object> values = new LinkedHashMap<>();
                            for (int i = 0; i < resolvedGroup.size(); i++) {
                                Object v = rs.getObject(i + 1);
                                values.put(resolvedGroup.get(i), v == null ? "<NULL>" : v);
                            }
                            long cnt = rs.getLong(resolvedGroup.size() + 1);
                            Map<String, Object> entry = new LinkedHashMap<>();
                            entry.put("values", values);
                            entry.put("count", cnt);
                            entry.put("ratio", rowCount > 0 ? Math.round((double) cnt * 10000.0 / rowCount) / 10000.0 : 0.0);
                            groups.add(entry);
                        }
                    }
                }
                Map<String, Object> groupedDist = new LinkedHashMap<>();
                groupedDist.put("groupBy", resolvedGroup);
                groupedDist.put("truncated", truncated);
                groupedDist.put("groups", groups);
                result.put("groupedDistribution", groupedDist);
            }

            return result;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("按列分布统计失败: " + e.getMessage());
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
