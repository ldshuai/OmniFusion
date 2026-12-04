package com.datacollect.flink.io;

import com.datacollect.flink.GenericRow;
import org.apache.flink.api.common.accumulators.LongCounter;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.streaming.api.functions.sink.RichSinkFunction;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 通用 PostgreSQL/PostGIS 批量/UPSERT 流式输出 Sink，支持多 WKB 几何列与 JSONB 列。
 */
public class PostgresCopyUpsertSink extends RichSinkFunction<GenericRow> {
    private static final long serialVersionUID = 1L;

    private final String nodeId;
    private final String jdbcUrl;
    private final String username;
    private final String password;
    private final String tableName;
    private final String writeMode;
    private final List<String> upsertKeys;
    private final Set<String> geomColumns;
    private final Set<String> jsonbColumns;
    private final int batchSize;

    private transient Connection conn;
    private transient List<GenericRow> buffer;
    private transient List<String> columns;
    private transient PreparedStatement ps;
    private transient boolean tablePrepared;
    private transient LongCounter writtenCounter;

    public PostgresCopyUpsertSink(
            String nodeId,
            String jdbcUrl,
            String username,
            String password,
            String tableName,
            String writeMode,
            String upsertKeysCsv,
            String geomColumnsCsv,
            String jsonbColumnsCsv,
            int batchSize) {
        this.nodeId = nodeId;
        this.jdbcUrl = jdbcUrl;
        this.username = username;
        this.password = password;
        this.tableName = tableName;
        this.writeMode = writeMode != null ? writeMode.toUpperCase(Locale.ROOT) : "APPEND";
        this.upsertKeys = parseList(upsertKeysCsv);
        this.geomColumns = new LinkedHashSet<>(parseList(geomColumnsCsv));
        this.jsonbColumns = new LinkedHashSet<>(parseList(jsonbColumnsCsv));
        this.batchSize = Math.max(batchSize, 100);
    }

    @Override
    public void open(Configuration parameters) throws Exception {
        Class.forName("org.postgresql.Driver");
        String url = jdbcUrl.contains("?") ? (jdbcUrl + "&reWriteBatchedInserts=true") : (jdbcUrl + "?reWriteBatchedInserts=true");
        this.conn = DriverManager.getConnection(url, username, password);
        this.conn.setAutoCommit(false);
        this.buffer = new ArrayList<>(batchSize);
        this.writtenCounter = getRuntimeContext().getLongCounter("node." + nodeId + ".out");
    }

    @Override
    public void invoke(GenericRow value, Context context) throws Exception {
        if (value == null || value.getFields().isEmpty()) return;
        if (!tablePrepared) {
            prepareStatementForSchema(new ArrayList<>(value.getFields().keySet()));
            tablePrepared = true;
        }
        buffer.add(value);
        if (buffer.size() >= batchSize) {
            flush();
        }
    }

    private void prepareStatementForSchema(List<String> cols) throws Exception {
        this.columns = cols;
        if ("OVERWRITE".equals(writeMode)) {
            try (Statement st = conn.createStatement()) {
                st.execute("TRUNCATE TABLE " + tableName);
            }
            conn.commit();
        }
        Set<String> uuidColumns = new HashSet<>();
        String bareTable = tableName.contains(".") ? tableName.substring(tableName.indexOf('.') + 1) : tableName;
        bareTable = bareTable.replace("\"", "").trim().toLowerCase(Locale.ROOT);
        try (PreparedStatement metaPs = conn.prepareStatement(
                "SELECT column_name FROM information_schema.columns WHERE table_name = ? AND udt_name = 'uuid'")) {
            metaPs.setString(1, bareTable);
            try (java.sql.ResultSet rs = metaPs.executeQuery()) {
                while (rs.next()) uuidColumns.add(rs.getString(1));
            }
        } catch (Exception ignored) {}

        String colList = cols.stream().map(PostgresCopyUpsertSink::quoteIdent).collect(Collectors.joining(", "));
        String placeholders = cols.stream().map(c -> {
            if (geomColumns.contains(c)) return "ST_SetSRID(ST_GeomFromWKB(?), 4326)";
            if (jsonbColumns.contains(c)) return "CAST(? AS JSONB)";
            if (uuidColumns.contains(c)) return "CAST(? AS UUID)";
            return "?";
        }).collect(Collectors.joining(", "));

        StringBuilder sql = new StringBuilder("INSERT INTO ")
                .append(tableName)
                .append(" (").append(colList).append(") VALUES (").append(placeholders).append(")");

        if ("UPSERT".equals(writeMode) && !upsertKeys.isEmpty()) {
            String conflictCols = upsertKeys.stream().map(PostgresCopyUpsertSink::quoteIdent).collect(Collectors.joining(", "));
            Set<String> keySet = new HashSet<>(upsertKeys);
            String updates = cols.stream()
                    .filter(c -> !keySet.contains(c))
                    .map(c -> quoteIdent(c) + " = EXCLUDED." + quoteIdent(c))
                    .collect(Collectors.joining(", "));
            sql.append(" ON CONFLICT (").append(conflictCols).append(") ");
            if (updates.isEmpty()) {
                sql.append("DO NOTHING");
            } else {
                sql.append("DO UPDATE SET ").append(updates);
            }
        }
        this.ps = conn.prepareStatement(sql.toString());
    }

    private void flush() throws Exception {
        if (buffer.isEmpty() || ps == null) return;
        for (GenericRow row : buffer) {
            for (int i = 0; i < columns.size(); i++) {
                String col = columns.get(i);
                Object v = row.get(col);
                if (geomColumns.contains(col)) {
                    if (v instanceof byte[] bytes) {
                        ps.setBytes(i + 1, bytes);
                    } else if (v instanceof String hex && !hex.isBlank()) {
                        ps.setBytes(i + 1, hexToBytes(hex));
                    } else {
                        ps.setNull(i + 1, java.sql.Types.BINARY);
                    }
                } else {
                    ps.setObject(i + 1, v);
                }
            }
            ps.addBatch();
        }
        ps.executeBatch();
        conn.commit();
        writtenCounter.add(buffer.size());
        buffer.clear();
    }

    @Override
    public void close() throws Exception {
        try {
            if (buffer != null && !buffer.isEmpty()) {
                flush();
            }
        } finally {
            if (ps != null) ps.close();
            if (conn != null) conn.close();
        }
    }

    private static List<String> parseList(String csv) {
        List<String> list = new ArrayList<>();
        if (csv == null || csv.isBlank()) return list;
        for (String s : csv.split(",")) {
            if (!s.isBlank()) list.add(s.trim());
        }
        return list;
    }

    private static String quoteIdent(String ident) {
        return "\"" + ident.replace("\"", "\"\"") + "\"";
    }

    private static byte[] hexToBytes(String hex) {
        int len = hex.length();
        byte[] out = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            out[i / 2] = (byte) ((Character.digit(hex.charAt(i), 16) << 4)
                    + Character.digit(hex.charAt(i + 1), 16));
        }
        return out;
    }
}
