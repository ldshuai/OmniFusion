package com.datacollect.ai.sql;

import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import org.springframework.stereotype.Component;

import java.sql.*;
import java.util.*;

/**
 * Trino / Iceberg（经 Trino）只读 SQL 分析执行器。
 * Trino 不支持传统事务提交/回滚语义，跳过 setAutoCommit(false)/rollback()，
 * 通过 query_max_run_time 与 JDBC Statement 超时控时，并由 ReadOnlySqlGuard 拦截非只读语句。
 */
@Component
public class TrinoReadOnlySqlExecutor extends AbstractJdbcReadOnlySqlExecutor {

    public TrinoReadOnlySqlExecutor(DataSourceService dataSourceService, ReadOnlySqlGuard guard) {
        super(dataSourceService, guard);
    }

    @Override
    public boolean supports(String dsType) {
        if (dsType == null) return false;
        String upper = dsType.trim().toUpperCase(Locale.ROOT);
        return "TRINO".equals(upper) || "ICEBERG".equals(upper);
    }

    @Override
    public String dialect() {
        return "trino";
    }

    @Override
    protected Connection openReadOnlyConnection(DataSourceConfigDto.ConnInfo info, int timeoutSeconds) throws SQLException {
        Connection raw = dataSourceService.openJdbcConnection(info);
        try {
            try (Statement st = raw.createStatement()) {
                st.execute("SET SESSION query_max_run_time = '" + Math.max(1, timeoutSeconds) + "s'");
            } catch (SQLException ignored) {
                // 部分 Trino 集群可能禁止会话修改 query_max_run_time，保留 JDBC Statement 超时
            }
            return raw;
        } catch (RuntimeException e) {
            try {
                raw.close();
            } catch (SQLException ignored) {
            }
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
            String targetSchema = resolveDefaultSchema(info, filter, conn, "default");
            String dbVersion = resolveVersion(conn);

            if (targetSchema.isBlank() || "information_schema".equalsIgnoreCase(targetSchema)) {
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
                            t.schema(), t.tableName(), t.tableType(), "", -1L, List.of(), List.of()
                    ));
                }
                return new SchemaDescription(dialect(), dbVersion, "", brief, truncated);
            }

            List<String> selectedNames = tableRows.stream().map(TableMetaRow::tableName).toList();
            Map<String, List<ColumnInfo>> colMap = fetchColumns(conn, targetSchema, selectedNames);

            List<TableSchemaInfo> tables = new ArrayList<>(tableRows.size());
            for (TableMetaRow t : tableRows) {
                tables.add(new TableSchemaInfo(
                        t.schema(),
                        t.tableName(),
                        t.tableType(),
                        "",
                        -1L,
                        colMap.getOrDefault(t.tableName(), List.of()),
                        List.of()
                ));
            }
            return new SchemaDescription(dialect(), dbVersion, "", tables, truncated);
        } catch (BusinessException e) {
            throw e;
        } catch (SQLException e) {
            throw translateSqlException("读取 Trino 元数据失败", e);
        }
    }

    private String resolveVersion(Connection conn) {
        String v = queryScalarString(conn, "SELECT version()");
        if (!v.isBlank()) return v;
        try {
            DatabaseMetaData md = conn.getMetaData();
            return md == null ? "" : safeStr(md.getDatabaseProductVersion());
        } catch (SQLException e) {
            return "";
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
                SELECT table_schema AS schema_name,
                       table_name,
                       CASE table_type
                           WHEN 'BASE TABLE' THEN 'TABLE'
                           ELSE table_type
                       END AS table_type
                FROM information_schema.tables
                WHERE table_schema = ?
                  AND table_schema <> 'information_schema'
                """);
        List<Object> params = new ArrayList<>();
        params.add(schema);

        boolean hasNames = tableNames != null && !tableNames.isEmpty();
        boolean hasKeyword = keyword != null && !keyword.isBlank();
        if (hasNames && hasKeyword) {
            sql.append(" AND (table_name IN (");
            for (int i = 0; i < tableNames.size(); i++) {
                if (i > 0) sql.append(',');
                sql.append('?');
                params.add(tableNames.get(i).trim());
            }
            sql.append(") OR LOWER(table_name) LIKE LOWER(?))");
            params.add(normalizeLikePattern(keyword));
        } else if (hasNames) {
            sql.append(" AND table_name IN (");
            for (int i = 0; i < tableNames.size(); i++) {
                if (i > 0) sql.append(',');
                sql.append('?');
                params.add(tableNames.get(i).trim());
            }
            sql.append(')');
        } else if (hasKeyword) {
            sql.append(" AND LOWER(table_name) LIKE LOWER(?)");
            params.add(normalizeLikePattern(keyword));
        } else if (tablePattern != null && !tablePattern.isBlank()) {
            sql.append(" AND LOWER(table_name) LIKE LOWER(?)");
            params.add(normalizeLikePattern(tablePattern));
        }

        sql.append(" ORDER BY table_name ASC LIMIT ?");
        params.add(limit);

        List<TableMetaRow> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                ps.setObject(i + 1, params.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new TableMetaRow(
                            safeStr(rs.getString("schema_name")),
                            safeStr(rs.getString("table_name")),
                            safeStr(rs.getString("table_type"))
                    ));
                }
            }
        }
        return out;
    }

    private Map<String, List<ColumnInfo>> fetchColumns(Connection conn, String schema, List<String> tables) throws SQLException {
        String placeholders = String.join(",", Collections.nCopies(tables.size(), "?"));
        String sql = """
                SELECT table_name,
                       column_name AS col_name,
                       data_type,
                       is_nullable,
                       COALESCE(comment, '') AS col_comment
                FROM information_schema.columns
                WHERE table_schema = ?
                  AND table_name IN (""" + placeholders + """
                  )
                ORDER BY table_name ASC, ordinal_position ASC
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
                    map.computeIfAbsent(tbl, k -> new ArrayList<>()).add(new ColumnInfo(
                            col,
                            safeStr(rs.getString("data_type")),
                            nullable,
                            false,
                            safeStr(rs.getString("col_comment")),
                            null,
                            null
                    ));
                }
            }
        }
        return map;
    }

    private record TableMetaRow(String schema, String tableName, String tableType) {}
}
