package com.datacollect.ai.sql;

import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import org.springframework.stereotype.Component;

import java.sql.*;
import java.util.*;

/**
 * MySQL / MariaDB 只读 SQL 分析执行器。
 * 强制开启只读事务、MAX_EXECUTION_TIME 会话级超时保护，关闭连接前一律回滚。
 */
@Component
public class MysqlReadOnlySqlExecutor extends AbstractJdbcReadOnlySqlExecutor {

    private static final long LARGE_TABLE_INDEX_THRESHOLD = 500_000L;
    private static final Set<String> SYSTEM_SCHEMAS = Set.of(
            "mysql", "sys", "information_schema", "performance_schema"
    );

    public MysqlReadOnlySqlExecutor(DataSourceService dataSourceService, ReadOnlySqlGuard guard) {
        super(dataSourceService, guard);
    }

    @Override
    public boolean supports(String dsType) {
        if (dsType == null) return false;
        String upper = dsType.trim().toUpperCase(Locale.ROOT);
        return "MYSQL".equals(upper) || "MARIADB".equals(upper);
    }

    @Override
    public String dialect() {
        return "mysql";
    }

    @Override
    protected Connection openReadOnlyConnection(DataSourceConfigDto.ConnInfo info, int timeoutSeconds) throws SQLException {
        Connection raw = dataSourceService.openJdbcConnection(info);
        try {
            raw.setAutoCommit(false);
            raw.setReadOnly(true);
            try (Statement st = raw.createStatement()) {
                st.execute("SET SESSION TRANSACTION READ ONLY");
                try {
                    st.execute("SET SESSION MAX_EXECUTION_TIME = " + (Math.max(1, timeoutSeconds) * 1000L));
                } catch (SQLException ignored) {
                    // MariaDB 或旧版 MySQL 不支持 MAX_EXECUTION_TIME，继续依赖 Statement.setQueryTimeout
                }
            }
            return new RollbackOnCloseConnection(raw);
        } catch (SQLException e) {
            rollbackAndCloseQuietly(raw);
            throw e;
        }
    }

    @Override
    public SchemaDescription describeSchema(DataSourceConfigDto.ConnInfo info, SchemaFilter filter) {
        boolean includeColumns = filter == null || filter.includeColumns();
        int maxAllowed = includeColumns ? 100 : 500;
        int defaultLimit = includeColumns ? 30 : 300;
        int safeLimit = Math.max(1, Math.min(maxAllowed, filter != null && filter.limit() > 0 ? filter.limit() : defaultLimit));

        try (Connection conn = openReadOnlyConnection(info, 15)) {
            String targetSchema = resolveDefaultSchema(info, filter, conn, info == null ? "" : info.databaseName());
            String dbVersion = queryScalarString(conn, "SELECT VERSION()");

            if (targetSchema.isBlank() || SYSTEM_SCHEMAS.contains(targetSchema.toLowerCase(Locale.ROOT))) {
                return new SchemaDescription(dialect(), dbVersion, "", List.of(), false);
            }

            List<TableMetaRow> tableRows = fetchTables(
                    conn,
                    targetSchema,
                    filter == null ? null : filter.tablePattern(),
                    filter == null ? null : filter.tableNames(),
                    filter == null ? null : filter.keyword(),
                    safeLimit + 1
            );
            boolean truncated = tableRows.size() > safeLimit;
            if (truncated) {
                tableRows = tableRows.subList(0, safeLimit);
            }
            if (tableRows.isEmpty()) {
                return new SchemaDescription(dialect(), dbVersion, "", List.of(), false);
            }

            if (!includeColumns) {
                List<TableSchemaInfo> brief = new ArrayList<>(tableRows.size());
                for (TableMetaRow t : tableRows) {
                    brief.add(new TableSchemaInfo(
                            t.schema(), t.tableName(), t.tableType(), t.comment(), t.estimatedRows(), List.of(), List.of()
                    ));
                }
                return new SchemaDescription(dialect(), dbVersion, "", brief, truncated);
            }

            List<String> selectedNames = tableRows.stream().map(TableMetaRow::tableName).toList();
            Map<String, List<ColumnInfo>> colMap = fetchColumns(conn, targetSchema, selectedNames);
            List<String> largeTables = tableRows.stream()
                    .filter(t -> t.estimatedRows() > LARGE_TABLE_INDEX_THRESHOLD)
                    .map(TableMetaRow::tableName)
                    .toList();
            Map<String, List<String>> indexMap = largeTables.isEmpty()
                    ? Map.of()
                    : fetchIndexes(conn, targetSchema, largeTables);

            List<TableSchemaInfo> tables = new ArrayList<>(tableRows.size());
            for (TableMetaRow t : tableRows) {
                tables.add(new TableSchemaInfo(
                        t.schema(),
                        t.tableName(),
                        t.tableType(),
                        t.comment(),
                        t.estimatedRows(),
                        colMap.getOrDefault(t.tableName(), List.of()),
                        indexMap.getOrDefault(t.tableName(), List.of())
                ));
            }
            return new SchemaDescription(dialect(), dbVersion, "", tables, truncated);
        } catch (BusinessException e) {
            throw e;
        } catch (SQLException e) {
            throw translateSqlException("读取 MySQL 元数据失败", e);
        }
    }

    private List<TableMetaRow> fetchTables(
            Connection conn,
            String schema,
            String tablePattern,
            List<String> tableNames,
            String keyword,
            int limit
    ) throws SQLException {
        StringBuilder sql = new StringBuilder("""
                SELECT TABLE_SCHEMA AS schema_name,
                       TABLE_NAME AS table_name,
                       CASE TABLE_TYPE
                           WHEN 'BASE TABLE' THEN 'TABLE'
                           ELSE TABLE_TYPE
                       END AS table_type,
                       COALESCE(TABLE_COMMENT, '') AS table_comment,
                       TABLE_ROWS AS est_rows
                FROM information_schema.TABLES
                WHERE TABLE_SCHEMA = ?
                  AND TABLE_SCHEMA NOT IN ('mysql', 'sys', 'information_schema', 'performance_schema')
                """);
        List<Object> params = new ArrayList<>();
        params.add(schema);

        boolean hasNames = tableNames != null && !tableNames.isEmpty();
        boolean hasKeyword = keyword != null && !keyword.isBlank();
        if (hasNames && hasKeyword) {
            sql.append(" AND (TABLE_NAME IN (");
            for (int i = 0; i < tableNames.size(); i++) {
                if (i > 0) sql.append(',');
                sql.append('?');
                params.add(tableNames.get(i).trim());
            }
            String kw = normalizeLikePattern(keyword);
            sql.append(") OR LOWER(TABLE_NAME) LIKE LOWER(?) OR LOWER(COALESCE(TABLE_COMMENT, '')) LIKE LOWER(?))");
            params.add(kw);
            params.add(kw);
        } else if (hasNames) {
            sql.append(" AND TABLE_NAME IN (");
            for (int i = 0; i < tableNames.size(); i++) {
                if (i > 0) sql.append(',');
                sql.append('?');
                params.add(tableNames.get(i).trim());
            }
            sql.append(')');
        } else if (hasKeyword) {
            String kw = normalizeLikePattern(keyword);
            sql.append(" AND (LOWER(TABLE_NAME) LIKE LOWER(?) OR LOWER(COALESCE(TABLE_COMMENT, '')) LIKE LOWER(?))");
            params.add(kw);
            params.add(kw);
        } else if (tablePattern != null && !tablePattern.isBlank()) {
            sql.append(" AND LOWER(TABLE_NAME) LIKE LOWER(?)");
            params.add(normalizeLikePattern(tablePattern));
        }

        sql.append(" ORDER BY TABLE_NAME ASC LIMIT ?");
        params.add(limit);

        List<TableMetaRow> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                ps.setObject(i + 1, params.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long est = rs.getLong("est_rows");
                    if (rs.wasNull() || est < 0) est = -1L;
                    out.add(new TableMetaRow(
                            safeStr(rs.getString("schema_name")),
                            safeStr(rs.getString("table_name")),
                            safeStr(rs.getString("table_type")),
                            safeStr(rs.getString("table_comment")),
                            est
                    ));
                }
            }
        }
        return out;
    }

    private Map<String, List<String>> fetchIndexes(Connection conn, String schema, List<String> tables) {
        String placeholders = String.join(",", Collections.nCopies(tables.size(), "?"));
        String sql = """
                SELECT TABLE_NAME AS table_name, INDEX_NAME AS index_name, COLUMN_NAME AS col_name
                FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = ? AND TABLE_NAME IN (""" + placeholders + """
                )
                ORDER BY TABLE_NAME ASC, INDEX_NAME ASC, SEQ_IN_INDEX ASC
                """;
        Map<String, Map<String, List<String>>> grouped = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            for (int i = 0; i < tables.size(); i++) {
                ps.setString(i + 2, tables.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs != null && rs.next()) {
                    String tbl = safeStr(rs.getString("table_name"));
                    String idx = safeStr(rs.getString("index_name"));
                    String col = safeStr(rs.getString("col_name"));
                    if (!tbl.isEmpty() && !idx.isEmpty() && !col.isEmpty()) {
                        grouped.computeIfAbsent(tbl, k -> new LinkedHashMap<>())
                                .computeIfAbsent(idx, k -> new ArrayList<>())
                                .add(col);
                    }
                }
            }
        } catch (SQLException e) {
            log.debug("Optional MySQL index metadata query skipped: {}", e.getMessage());
        }
        Map<String, List<String>> out = new HashMap<>();
        for (var e : grouped.entrySet()) {
            List<String> defs = new ArrayList<>();
            for (var idxEntry : e.getValue().entrySet()) {
                defs.add(idxEntry.getKey() + "(" + String.join(", ", idxEntry.getValue()) + ")");
            }
            out.put(e.getKey(), defs);
        }
        return out;
    }

    private Map<String, List<ColumnInfo>> fetchColumns(Connection conn, String schema, List<String> tables) throws SQLException {
        String placeholders = String.join(",", Collections.nCopies(tables.size(), "?"));
        String sql = """
                SELECT TABLE_NAME AS table_name,
                       COLUMN_NAME AS col_name,
                       COLUMN_TYPE AS data_type,
                       IS_NULLABLE AS is_nullable,
                       COLUMN_KEY AS col_key,
                       COALESCE(COLUMN_COMMENT, '') AS col_comment
                FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = ?
                  AND TABLE_NAME IN (""" + placeholders + """
                  )
                ORDER BY TABLE_NAME ASC, ORDINAL_POSITION ASC
                """;
        Map<String, List<ColumnInfo>> map = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            for (int i = 0; i < tables.size(); i++) {
                ps.setString(i + 2, tables.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String tbl = safeStr(rs.getString("table_name"));
                    String col = safeStr(rs.getString("col_name"));
                    boolean nullable = "YES".equalsIgnoreCase(safeStr(rs.getString("is_nullable")));
                    boolean isPk = "PRI".equalsIgnoreCase(safeStr(rs.getString("col_key")));
                    map.computeIfAbsent(tbl, k -> new ArrayList<>()).add(new ColumnInfo(
                            col,
                            safeStr(rs.getString("data_type")),
                            nullable,
                            isPk,
                            safeStr(rs.getString("col_comment")),
                            null,
                            null
                    ));
                }
            }
        }
        return map;
    }

    private record TableMetaRow(String schema, String tableName, String tableType, String comment, long estimatedRows) {}
}
