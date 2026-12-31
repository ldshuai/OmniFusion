package com.datacollect.ai.sql;

import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import org.springframework.stereotype.Component;

import java.sql.*;
import java.util.*;

/**
 * PostgreSQL / PostGIS 只读 SQL 分析执行器。
 * 强制使用只读事务（SET TRANSACTION READ ONLY）、statement_timeout、lock_timeout，执行完毕一律回滚。
 */
@Component
public class PostgisReadOnlySqlExecutor extends AbstractJdbcReadOnlySqlExecutor {

    private static final int DEFAULT_LOCK_TIMEOUT_MS = 3000;
    private static final long LARGE_TABLE_INDEX_THRESHOLD = 500_000L;
    private static final Set<String> GEOMETRY_TYPE_NAMES = Set.of("geometry", "geography", "box2d", "box3d");

    public PostgisReadOnlySqlExecutor(DataSourceService dataSourceService, ReadOnlySqlGuard guard) {
        super(dataSourceService, guard);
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
            rollbackAndCloseQuietly(raw);
            throw e;
        }
    }

    @Override
    protected Object formatDialectValue(Object raw, String typeName, Set<String> notices) {
        if (GEOMETRY_TYPE_NAMES.contains(typeName)) {
            String s = String.valueOf(raw);
            if (s.length() > 160) {
                notices.add("检测到空间几何列（" + typeName + "），原始编码已截断，建议在 SQL 中使用 ST_AsGeoJSON / ST_Area / ST_Centroid / ST_GeometryType 等 PostGIS 函数进行空间汇总。");
                return s.substring(0, 160) + "...(geometry truncated)";
            }
            return s;
        }
        return null;
    }

    @Override
    public SchemaDescription describeSchema(DataSourceConfigDto.ConnInfo info, SchemaFilter filter) {
        boolean includeColumns = filter == null || filter.includeColumns();
        int maxAllowed = includeColumns ? 100 : 500;
        int defaultLimit = includeColumns ? 30 : 300;
        int safeLimit = Math.max(1, Math.min(maxAllowed, filter != null && filter.limit() > 0 ? filter.limit() : defaultLimit));

        try (Connection conn = openReadOnlyConnection(info, 15)) {
            String targetSchema = resolveDefaultSchema(info, filter, conn, "public");
            String dbVersion = queryScalarString(conn, "SELECT version()");
            String postgisVersion = queryScalarString(conn, "SELECT PostGIS_Version()");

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
                return new SchemaDescription(dialect(), dbVersion, postgisVersion, List.of(), false);
            }

            if (!includeColumns) {
                List<TableSchemaInfo> brief = new ArrayList<>(tableRows.size());
                for (TableMetaRow t : tableRows) {
                    brief.add(new TableSchemaInfo(
                            t.schema(), t.tableName(), t.tableType(), t.comment(), t.estimatedRows(), List.of(), List.of()
                    ));
                }
                return new SchemaDescription(dialect(), dbVersion, postgisVersion, brief, truncated);
            }

            List<String> selectedNames = tableRows.stream().map(TableMetaRow::tableName).toList();
            Map<String, Set<String>> pkMap = fetchPrimaryKeys(conn, targetSchema, selectedNames);
            Map<String, Map<String, SpatialColumnMeta>> spatialMap = fetchSpatialColumns(conn, targetSchema, selectedNames);
            Map<String, List<ColumnInfo>> colMap = fetchColumns(conn, targetSchema, selectedNames, pkMap, spatialMap);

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
            return new SchemaDescription(dialect(), dbVersion, postgisVersion, tables, truncated);
        } catch (BusinessException e) {
            throw e;
        } catch (SQLException e) {
            throw translateSqlException("读取 PostGIS 元数据失败", e);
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

        boolean hasNames = tableNames != null && !tableNames.isEmpty();
        boolean hasKeyword = keyword != null && !keyword.isBlank();
        if (hasNames && hasKeyword) {
            sql.append(" AND (c.relname IN (");
            for (int i = 0; i < tableNames.size(); i++) {
                if (i > 0) sql.append(',');
                sql.append('?');
                params.add(tableNames.get(i).trim());
            }
            String kw = normalizeLikePattern(keyword);
            sql.append(") OR c.relname ILIKE ? OR COALESCE(obj_description(c.oid, 'pg_class'), '') ILIKE ?)");
            params.add(kw);
            params.add(kw);
        } else if (hasNames) {
            sql.append(" AND c.relname IN (");
            for (int i = 0; i < tableNames.size(); i++) {
                if (i > 0) sql.append(',');
                sql.append('?');
                params.add(tableNames.get(i).trim());
            }
            sql.append(')');
        } else if (hasKeyword) {
            String kw = normalizeLikePattern(keyword);
            sql.append(" AND (c.relname ILIKE ? OR COALESCE(obj_description(c.oid, 'pg_class'), '') ILIKE ?)");
            params.add(kw);
            params.add(kw);
        } else if (tablePattern != null && !tablePattern.isBlank()) {
            sql.append(" AND c.relname ILIKE ?");
            params.add(normalizeLikePattern(tablePattern));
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

    private Map<String, List<String>> fetchIndexes(Connection conn, String schema, List<String> tables) {
        String placeholders = String.join(",", Collections.nCopies(tables.size(), "?"));
        String sql = "SELECT tablename, indexname, indexdef FROM pg_indexes WHERE schemaname = ? AND tablename IN ("
                + placeholders + ") ORDER BY tablename ASC, indexname ASC";
        Map<String, List<String>> map = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            for (int i = 0; i < tables.size(); i++) {
                ps.setString(i + 2, tables.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs != null && rs.next()) {
                    String tbl = safeStr(rs.getString("tablename"));
                    String def = safeStr(rs.getString("indexdef"));
                    if (!tbl.isEmpty() && !def.isEmpty()) {
                        map.computeIfAbsent(tbl, k -> new ArrayList<>()).add(def);
                    }
                }
            }
        } catch (SQLException e) {
            log.debug("Optional PostgreSQL index metadata query skipped: {}", e.getMessage());
        }
        return map;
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

    private record TableMetaRow(String schema, String tableName, String tableType, String comment, long estimatedRows) {}
    private record SpatialColumnMeta(String geomType, Integer srid) {}
}
