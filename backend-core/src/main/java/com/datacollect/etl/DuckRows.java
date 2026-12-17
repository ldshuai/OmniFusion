package com.datacollect.etl;

import com.datacollect.common.BusinessException;
import org.duckdb.DuckDBAppender;
import org.duckdb.DuckDBConnection;

import java.sql.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/** 将流式输入写入当前节点的临时表。DuckDB appender 在内部按向量分批。 */
public final class DuckRows implements AutoCloseable, Consumer<Map<String, Object>> {
    private final Connection duck;
    private final String table;
    private List<String> columns;
    private final Map<String,String> batchTypes = new LinkedHashMap<>();
    private DuckDBAppender appender;

    DuckRows(Connection duck, String table) {
        this.duck = duck;
        this.table = table;
    }

    static String quote(String name) {
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }

    void create(Map<String, String> types) throws SQLException {
        columns = List.copyOf(types.keySet());
        String defs = columns.stream().map(c -> quote(c) + " " + types.get(c)).collect(Collectors.joining(", "));
        try (Statement st = duck.createStatement()) {
            st.execute("CREATE TABLE " + table + " (" + defs + ")");
        }
        appender = ((DuckDBConnection) duck).createAppender("main", table);
    }

    static String type(Object value) {
        if (value instanceof Boolean) return "BOOLEAN";
        if (value instanceof Float || value instanceof Double || value instanceof java.math.BigDecimal) return "DOUBLE";
        if (value instanceof Number) return "BIGINT";
        return "VARCHAR";
    }

    // 空批次不决定输出结构。后续批次新增的字段在之前的记录中为 NULL。
    void appendBatch(List<Map<String,Object>> rows) throws SQLException {
        if (rows.isEmpty()) return;
        Map<String,String> previous = new LinkedHashMap<>(batchTypes);
        for (var row : rows) {
            row.forEach((key, value) -> {
                if (value == null) batchTypes.putIfAbsent(key, null);
                else batchTypes.merge(key, type(value), DuckRows::commonType);
            });
        }
        if (batchTypes.isEmpty()) throw new BusinessException("记录没有可用字段");
        if (appender == null) {
            Map<String,String> initial = new LinkedHashMap<>(batchTypes);
            initial.replaceAll((key, type) -> type == null ? "VARCHAR" : type);
            create(initial);
        } else if (!previous.equals(batchTypes)) {
            appender.close();
            try (Statement st = duck.createStatement()) {
                for (var entry : batchTypes.entrySet()) {
                    String key = entry.getKey();
                    String type = Objects.requireNonNullElse(entry.getValue(), "VARCHAR");
                    if (!previous.containsKey(key)) {
                        st.execute("ALTER TABLE " + table + " ADD COLUMN " + quote(key) + " " + type);
                    } else if (!type.equals(Objects.requireNonNullElse(previous.get(key), "VARCHAR"))) {
                        st.execute("ALTER TABLE " + table + " ALTER COLUMN " + quote(key) + " TYPE " + type);
                    }
                }
            }
            columns = List.copyOf(batchTypes.keySet());
            appender = ((DuckDBConnection) duck).createAppender("main", table);
        }
        rows.forEach(this);
    }

    private static String commonType(String left, String right) {
        if (left.equals(right)) return left;
        if (Set.of(left, right).equals(Set.of("BIGINT", "DOUBLE"))) return "DOUBLE";
        return "VARCHAR";
    }

    void useInputSchemaIfEmpty(String input) throws SQLException {
        if (appender != null) return;
        try (Statement st = duck.createStatement(); ResultSet rs = st.executeQuery("SELECT * FROM " + input + " LIMIT 0")) {
            create(schema(rs.getMetaData()));
        }
    }

    @Override
    public void accept(Map<String, Object> row) {
        try {
            if (appender == null) {
                Map<String,String> types = new LinkedHashMap<>();
                row.forEach((key, value) -> types.put(key, type(value)));
                create(types);
            }
            appender.beginRow();
            for (String col : columns) {
                Object value = row.get(col);
                if (value instanceof Boolean b) appender.append(b.booleanValue());
                else if (value instanceof Float || value instanceof Double) appender.append(((Number)value).doubleValue());
                else if (value instanceof java.math.BigDecimal d) appender.append(d.toPlainString());
                else if (value instanceof Number n) appender.append(n.longValue());
                else if (value instanceof byte[] bytes) appender.append(HexFormat.of().formatHex(bytes));
                else appender.append(Objects.toString(value, null));
            }
            appender.endRow();
        } catch (SQLException ex) {
            throw new BusinessException("写入 DuckDB 失败：" + ex.getMessage());
        }
    }

    @Override
    public void close() throws SQLException {
        if (appender == null) create(Map.of("empty_col", "VARCHAR"));
        appender.close();
    }

    public static Map<String, String> schema(ResultSetMetaData md) throws SQLException {
        Map<String, String> types = new LinkedHashMap<>();
        for (int i = 1; i <= md.getColumnCount(); i++) {
            String type = switch (md.getColumnType(i)) {
                case Types.BIGINT, Types.INTEGER, Types.SMALLINT, Types.TINYINT -> "BIGINT";
                case Types.FLOAT, Types.REAL, Types.DOUBLE -> "DOUBLE";
                case Types.NUMERIC, Types.DECIMAL -> md.getPrecision(i) > 0 && md.getPrecision(i) <= 38
                        && md.getScale(i) >= 0 && md.getScale(i) <= md.getPrecision(i)
                        ? "DECIMAL(" + md.getPrecision(i) + "," + md.getScale(i) + ")" : "VARCHAR";
                case Types.BOOLEAN, Types.BIT -> "BOOLEAN";
                case Types.DATE -> "DATE";
                case Types.TIMESTAMP -> "TIMESTAMP";
                default -> "VARCHAR";
            };
            String label = md.getColumnLabel(i);
            if (types.put(label, type) != null) throw new BusinessException("输入列名重复：" + label);
        }
        return types;
    }

    static Map<String, Object> row(ResultSet rs, ResultSetMetaData md) throws SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 1; i <= md.getColumnCount(); i++) row.put(md.getColumnLabel(i), rs.getObject(i));
        return row;
    }
}
