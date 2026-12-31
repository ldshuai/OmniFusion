package com.datacollect.ai.sql;

import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import org.springframework.stereotype.Component;

import java.sql.*;
import java.util.*;

/**
 * Oracle 只读 SQL 分析执行器。
 * 强制将 SET TRANSACTION READ ONLY 作为事务首条语句执行，自动过滤 Oracle 系统 Schema 并判空 NUM_ROWS。
 */
@Component
public class OracleReadOnlySqlExecutor extends AbstractJdbcReadOnlySqlExecutor {

    private static final long LARGE_TABLE_INDEX_THRESHOLD = 500_000L;
    private static final Set<String> SYSTEM_OWNERS = Set.of(
            "SYS", "SYSTEM", "SYSAUX", "CTXSYS", "MDSYS", "XDB", "WMSYS",
            "OUTLN", "DBSNMP", "ORDSYS", "ORDDATA", "LBACSYS", "DVSYS",
            "AUDSYS", "GSMADMIN_INTERNAL", "OJVMSYS", "OLAPSYS", "APPQOSSYS"
    );

    public OracleReadOnlySqlExecutor(DataSourceService dataSourceService, ReadOnlySqlGuard guard) {
        super(dataSourceService, guard);
    }

    @Override
    public boolean supports(String dsType) {
        if (dsType == null) return false;
        return "ORACLE".equals(dsType.trim().toUpperCase(Locale.ROOT));
    }

    @Override
    public String dialect() {
        return "oracle";
    }

    @Override
    protected Connection openReadOnlyConnection(DataSourceConfigDto.ConnInfo info, int timeoutSeconds) throws SQLException {
        Connection raw = dataSourceService.openJdbcConnection(info);
        try {
            raw.setAutoCommit(false);
            // Oracle 要求 SET TRANSACTION READ ONLY 必须作为事务第一条语句执行
            try (Statement st = raw.createStatement()) {
                st.execute("SET TRANSACTION READ ONLY");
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
            String fallbackSchema = info != null && info.username() != null ? info.username().trim().toUpperCase(Locale.ROOT) : "";
            String targetSchema = resolveDefaultSchema(info, filter, conn, fallbackSchema).toUpperCase(Locale.ROOT);
            String dbVersion = resolveVersion(conn);

            if (targetSchema.isBlank() || SYSTEM_OWNERS.contains(targetSchema)) {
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
            Map<String, Set<String>> pkMap = fetchPrimaryKeys(conn, targetSchema, selectedNames);
            Map<String, List<ColumnInfo>> colMap = fetchColumns(conn, targetSchema, selectedNames, pkMap);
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
            throw translateSqlException("读取 Oracle 元数据失败", e);
        }
    }

    private String resolveVersion(Connection conn) {
        try {
            DatabaseMetaData md = conn.getMetaData();
            if (md != null && md.getDatabaseProductVersion() != null) {
                return md.getDatabaseProductVersion();
            }
        } catch (SQLException ignored) {
        }
        return queryScalarString(conn, "SELECT BANNER FROM V$VERSION WHERE ROWNUM = 1");
    }

    private List<TableMetaRow> fetchTables(
            Connection conn,
            String schema,
            String tablePattern,
            List<String> tableNames,
            String keyword,
            int limit
    ) throws SQLException {
        StringBuilder inner = new StringBuilder("""
                SELECT t.OWNER AS schema_name,
                       t.TABLE_NAME AS table_name,
                       'TABLE' AS table_type,
                       COALESCE(c.COMMENTS, '') AS table_comment,
                       t.NUM_ROWS AS est_rows
                FROM ALL_TABLES t
                LEFT JOIN ALL_TAB_COMMENTS c
                       ON c.OWNER = t.OWNER AND c.TABLE_NAME = t.TABLE_NAME
                WHERE t.OWNER = ?
                  AND t.OWNER NOT IN (
                      'SYS', 'SYSTEM', 'SYSAUX', 'CTXSYS', 'MDSYS', 'XDB', 'WMSYS',
                      'OUTLN', 'DBSNMP', 'ORDSYS', 'ORDDATA', 'LBACSYS', 'DVSYS',
                      'AUDSYS', 'GSMADMIN_INTERNAL', 'OJVMSYS', 'OLAPSYS', 'APPQOSSYS'
                  )
                """);
        List<Object> params = new ArrayList<>();
        params.add(schema);

        boolean hasNames = tableNames != null && !tableNames.isEmpty();
        boolean hasKeyword = keyword != null && !keyword.isBlank();
        if (hasNames && hasKeyword) {
            inner.append(" AND (t.TABLE_NAME IN (");
            for (int i = 0; i < tableNames.size(); i++) {
                if (i > 0) inner.append(',');
                inner.append('?');
                params.add(tableNames.get(i).trim().toUpperCase(Locale.ROOT));
            }
            String kw = normalizeLikePattern(keyword);
            inner.append(") OR UPPER(t.TABLE_NAME) LIKE UPPER(?) OR UPPER(COALESCE(c.COMMENTS, '')) LIKE UPPER(?))");
            params.add(kw);
            params.add(kw);
        } else if (hasNames) {
            inner.append(" AND t.TABLE_NAME IN (");
            for (int i = 0; i < tableNames.size(); i++) {
                if (i > 0) inner.append(',');
                inner.append('?');
                params.add(tableNames.get(i).trim().toUpperCase(Locale.ROOT));
            }
            inner.append(')');
        } else if (hasKeyword) {
            String kw = normalizeLikePattern(keyword);
            inner.append(" AND (UPPER(t.TABLE_NAME) LIKE UPPER(?) OR UPPER(COALESCE(c.COMMENTS, '')) LIKE UPPER(?))");
            params.add(kw);
            params.add(kw);
        } else if (tablePattern != null && !tablePattern.isBlank()) {
            inner.append(" AND UPPER(t.TABLE_NAME) LIKE UPPER(?)");
            params.add(normalizeLikePattern(tablePattern));
        }

        inner.append(" ORDER BY t.TABLE_NAME ASC");
        String sql = "SELECT * FROM (" + inner + ") WHERE ROWNUM <= ?";
        params.add(limit);

        List<TableMetaRow> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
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
                FROM ALL_IND_COLUMNS
                WHERE TABLE_OWNER = ? AND TABLE_NAME IN (""" + placeholders + """
                )
                ORDER BY TABLE_NAME ASC, INDEX_NAME ASC, COLUMN_POSITION ASC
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
            log.debug("Optional Oracle index metadata query skipped: {}", e.getMessage());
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

    private Map<String, Set<String>> fetchPrimaryKeys(Connection conn, String schema, List<String> tables) {
        String placeholders = String.join(",", Collections.nCopies(tables.size(), "?"));
        String sql = """
                SELECT cc.TABLE_NAME AS table_name, cc.COLUMN_NAME AS col_name
                FROM ALL_CONSTRAINTS con
                JOIN ALL_CONS_COLUMNS cc
                  ON con.OWNER = cc.OWNER AND con.CONSTRAINT_NAME = cc.CONSTRAINT_NAME
                WHERE con.CONSTRAINT_TYPE = 'P'
                  AND con.OWNER = ?
                  AND cc.TABLE_NAME IN (""" + placeholders + ")";
        Map<String, Set<String>> map = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            for (int i = 0; i < tables.size(); i++) {
                ps.setString(i + 2, tables.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    map.computeIfAbsent(safeStr(rs.getString("table_name")), k -> new LinkedHashSet<>())
                            .add(safeStr(rs.getString("col_name")));
                }
            }
        } catch (SQLException e) {
            log.debug("Oracle primary key metadata query skipped: {}", e.getMessage());
        }
        return map;
    }

    private Map<String, List<ColumnInfo>> fetchColumns(
            Connection conn,
            String schema,
            List<String> tables,
            Map<String, Set<String>> pkMap
    ) throws SQLException {
        String placeholders = String.join(",", Collections.nCopies(tables.size(), "?"));
        String sql = """
                SELECT c.TABLE_NAME AS table_name,
                       c.COLUMN_NAME AS col_name,
                       c.DATA_TYPE AS data_type,
                       c.NULLABLE AS is_nullable,
                       COALESCE(m.COMMENTS, '') AS col_comment
                FROM ALL_TAB_COLUMNS c
                LEFT JOIN ALL_COL_COMMENTS m
                       ON m.OWNER = c.OWNER AND m.TABLE_NAME = c.TABLE_NAME AND m.COLUMN_NAME = c.COLUMN_NAME
                WHERE c.OWNER = ?
                  AND c.TABLE_NAME IN (""" + placeholders + """
                  )
                ORDER BY c.TABLE_NAME ASC, c.COLUMN_ID ASC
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
                    boolean nullable = !"N".equalsIgnoreCase(safeStr(rs.getString("is_nullable")));
                    boolean isPk = pkMap.getOrDefault(tbl, Set.of()).contains(col);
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
