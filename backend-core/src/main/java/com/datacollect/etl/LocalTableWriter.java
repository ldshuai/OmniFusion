package com.datacollect.etl;

import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceService;

import java.sql.*;
import java.util.*;
import java.util.stream.Collectors;

final class LocalTableWriter {
    private final String table;
    private final String mode;
    private final List<String> keys;
    private final List<String> geometry;
    private final List<String> json;
    private final int batchSize;

    LocalTableWriter(String target, Map<String,Object> params, int batchSize) {
        table = target;
        mode = params.getOrDefault("writeMode", "APPEND").toString().trim().toUpperCase(Locale.ROOT);
        keys = fields(params.get("upsertKeys"));
        geometry = fields(params.get("geomColumns"));
        json = fields(params.get("jsonbColumns"));
        this.batchSize = batchSize;
        if (!Set.of("APPEND", "OVERWRITE", "UPSERT").contains(mode)) throw new BusinessException("未知写入模式：" + mode);
        if (mode.equals("UPSERT") && keys.isEmpty()) throw new BusinessException("UPSERT 需要配置冲突键 upsertKeys");
        if (!Collections.disjoint(geometry, json)) throw new BusinessException("几何列和 JSONB 列不能重复");
    }

    private static List<String> fields(Object raw) {
        return Arrays.stream(Objects.toString(raw, "").split(",")).map(String::trim)
                .filter(s -> !s.isEmpty()).distinct().toList();
    }

    long write(DataSourceService sources, long id, Connection duck, String input) throws SQLException {
        var info = sources.getConnInfo(id);
        boolean pg = "POSTGRESQL".equalsIgnoreCase(info.dsType());
        if (!pg && !"MYSQL".equalsIgnoreCase(info.dsType()))
            throw new BusinessException("本地表输出暂不支持 " + info.dsType());
        if (!pg && (mode.equals("UPSERT") || !geometry.isEmpty() || !json.isEmpty()))
            throw new BusinessException("本地指定冲突键 UPSERT、几何列和 JSONB 列仅支持 PostgreSQL / PostGIS");

        try (Statement st = duck.createStatement(); ResultSet rows = st.executeQuery("SELECT * FROM " + input);
             Connection target = sources.openJdbcConnection(info)) {
            var types = DuckRows.schema(rows.getMetaData());
            List<String> cols = List.copyOf(types.keySet());
            for (var group : List.of(geometry, json, mode.equals("UPSERT") ? keys : List.<String>of())) {
                for (String col : group) if (!types.containsKey(col)) throw new BusinessException("输入缺少配置列：" + col);
            }
            String quote = target.getMetaData().getIdentifierQuoteString().trim();
            java.util.function.Function<String,String> ident = s -> quote + s.replace(quote, quote + quote) + quote;
            String name = Arrays.stream(table.split("\\.", -1)).map(String::trim).map(ident).collect(Collectors.joining("."));
            String names = cols.stream().map(ident).collect(Collectors.joining(", "));
            String defs = cols.stream().map(c -> ident.apply(c) + " " + columnType(c, types.get(c), pg))
                    .collect(Collectors.joining(", "));
            String values = cols.stream().map(c -> geometry.contains(c) ? "ST_GeomFromWKB(decode(?, 'hex'), 4326)"
                    : json.contains(c) ? "CAST(? AS JSONB)" : "?").collect(Collectors.joining(", "));
            String insert = "INSERT INTO " + name + " (" + names + ") VALUES (" + values + ")";
            if (mode.equals("UPSERT")) {
                String conflict = keys.stream().map(ident).collect(Collectors.joining(", "));
                defs += ", PRIMARY KEY (" + conflict + ")";
                String updates = cols.stream().filter(c -> !keys.contains(c)).map(ident)
                        .map(c -> c + " = EXCLUDED." + c).collect(Collectors.joining(", "));
                insert += " ON CONFLICT (" + conflict + ") DO " + (updates.isEmpty() ? "NOTHING" : "UPDATE SET " + updates);
            }

            target.setAutoCommit(false);
            try (Statement ddl = target.createStatement()) {
                ddl.execute("CREATE TABLE IF NOT EXISTS " + name + " (" + defs + ")" + (pg ? "" : " ENGINE=InnoDB"));
                if (!pg) checkTransactionalTable(target);
                if (mode.equals("OVERWRITE")) ddl.executeUpdate("DELETE FROM " + name);
                long written = 0;
                try (PreparedStatement ps = target.prepareStatement(insert)) {
                    int pending = 0;
                    while (rows.next()) {
                        for (int i = 1; i <= cols.size(); i++) {
                            Object value = rows.getObject(i);
                            // 由 PostgreSQL 按已有列类型解析 CSV 字符串、日期和数值。
                            if (pg) ps.setObject(i, Objects.toString(value, null), Types.OTHER);
                            else ps.setObject(i, value);
                        }
                        ps.addBatch();
                        if (++pending == batchSize) {
                            written += affected(ps.executeBatch());
                            pending = 0;
                        }
                    }
                    if (pending > 0) written += affected(ps.executeBatch());
                }
                target.commit();
                return written;
            } catch (Exception error) {
                target.rollback();
                throw error;
            }
        }
    }

    private String columnType(String col, String type, boolean pg) {
        if (geometry.contains(col)) return "geometry(Geometry,4326)";
        if (json.contains(col)) return "JSONB";
        if (type.equals("VARCHAR")) return "TEXT";
        if (pg && type.equals("DOUBLE")) return "DOUBLE PRECISION";
        return type;
    }

    private void checkTransactionalTable(Connection target) throws SQLException {
        String[] parts = table.split("\\.");
        try (PreparedStatement ps = target.prepareStatement(
                "SELECT ENGINE FROM information_schema.tables WHERE table_schema=? AND table_name=?")) {
            ps.setString(1, parts.length == 2 ? parts[0] : target.getCatalog());
            ps.setString(2, parts[parts.length - 1]);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next() || !"InnoDB".equalsIgnoreCase(rs.getString(1)))
                    throw new BusinessException("MySQL 本地写入需要支持事务的 InnoDB 表");
            }
        }
    }

    private long affected(int[] counts) throws SQLException {
        long total = 0;
        for (int count : counts) {
            if (count == Statement.EXECUTE_FAILED) throw new SQLException("JDBC 批次写入失败");
            total += count == Statement.SUCCESS_NO_INFO ? 1 : count;
        }
        return total;
    }
}
