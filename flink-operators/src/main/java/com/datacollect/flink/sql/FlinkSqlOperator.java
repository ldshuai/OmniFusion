package com.datacollect.flink.sql;

import com.datacollect.flink.GenericRow;
import org.apache.flink.api.common.accumulators.LongCounter;
import org.apache.flink.api.common.functions.RichMapFunction;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.api.java.typeutils.RowTypeInfo;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.table.api.DataTypes;
import org.apache.flink.table.api.Schema;
import org.apache.flink.table.api.StatementSet;
import org.apache.flink.table.api.Table;
import org.apache.flink.table.api.bridge.java.StreamTableEnvironment;
import org.apache.flink.types.Row;

import java.util.*;

/**
 * 通用 Flink SQL 脚本算子（双模式）：
 * 1. TRANSFORM 模式：将上游 DataStream<GenericRow> 注册为临时视图 input / input_0 / input_1，
 *    执行 Flink SQL SELECT 变换，按推导的 ResolvedSchema 转回 DataStream<GenericRow> 交付下游；
 * 2. STANDALONE 模式：执行原生多语句 Flink SQL（CREATE TABLE / CREATE VIEW / INSERT INTO），
 *    可选将 resultViewName 转为 DataStream<GenericRow> 输出。
 */
public final class FlinkSqlOperator {
    private FlinkSqlOperator() {}

    public static DataStream<GenericRow> executeTransform(
            StreamTableEnvironment tEnv,
            String nodeId,
            List<DataStream<GenericRow>> upstreams,
            String sql,
            String inputSchemaSpec) {
        if (upstreams == null || upstreams.isEmpty()) {
            throw new IllegalArgumentException("flink_sql TRANSFORM mode requires at least 1 upstream stream (node=" + nodeId + ")");
        }
        if (sql == null || sql.isBlank()) {
            throw new IllegalArgumentException("flink_sql sql must not be blank (node=" + nodeId + ")");
        }

        String[] schemaParts = (inputSchemaSpec != null && !inputSchemaSpec.isBlank())
                ? inputSchemaSpec.split(";")
                : new String[0];

        for (int i = 0; i < upstreams.size(); i++) {
            String spec = i < schemaParts.length ? schemaParts[i].trim() : (schemaParts.length == 1 ? schemaParts[0].trim() : "");
            List<ColSpec> cols = parseSchema(spec);
            if (cols.isEmpty()) {
                throw new IllegalArgumentException(
                        "flink_sql TRANSFORM mode requires inputSchema declaration (e.g. 'id:STRING,name:STRING') for upstream #" + i + " (node=" + nodeId + ")");
            }
            Table tbl = genericStreamToTable(tEnv, upstreams.get(i), cols, nodeId + "_in_" + i);
            String indexedView = "input_" + i;
            tEnv.dropTemporaryView(indexedView);
            tEnv.createTemporaryView(indexedView, tbl);
            if (i == 0) {
                tEnv.dropTemporaryView("input");
                tEnv.createTemporaryView("input", tbl);
            }
        }

        String effectiveSql = sql.replace("${input}", "input").trim();
        if (effectiveSql.endsWith(";")) {
            effectiveSql = effectiveSql.substring(0, effectiveSql.length() - 1).trim();
        }
        Table result = tEnv.sqlQuery(effectiveSql);
        return tableToGenericStream(tEnv, result, nodeId);
    }

    public static DataStream<GenericRow> executeStandalone(
            StreamTableEnvironment tEnv,
            String nodeId,
            String sql,
            String resultViewName) throws Exception {
        if (sql == null || sql.isBlank()) {
            throw new IllegalArgumentException("flink_sql STANDALONE sql must not be blank (node=" + nodeId + ")");
        }
        List<String> statements = splitStatements(sql);
        List<String> dmlStatements = new ArrayList<>();
        for (String stmt : statements) {
            String upper = stmt.trim().toUpperCase(Locale.ROOT);
            if (upper.startsWith("INSERT ")) {
                dmlStatements.add(stmt);
            } else {
                tEnv.executeSql(stmt);
            }
        }
        if (!dmlStatements.isEmpty()) {
            StatementSet set = tEnv.createStatementSet();
            for (String dml : dmlStatements) {
                set.addInsertSql(dml);
            }
            set.execute().await();
        }
        if (resultViewName != null && !resultViewName.isBlank()) {
            Table tbl = tEnv.from(resultViewName.trim());
            return tableToGenericStream(tEnv, tbl, nodeId);
        }
        return null;
    }

    private static Table genericStreamToTable(
            StreamTableEnvironment tEnv,
            DataStream<GenericRow> stream,
            List<ColSpec> cols,
            String opName) {
        int n = cols.size();
        String[] fieldNames = new String[n];
        TypeInformation<?>[] fieldTypes = new TypeInformation<?>[n];
        Schema.Builder schemaBuilder = Schema.newBuilder();
        String[] typeNames = new String[n];
        for (int i = 0; i < n; i++) {
            ColSpec c = cols.get(i);
            fieldNames[i] = c.name;
            fieldTypes[i] = toTypeInfo(c.type);
            typeNames[i] = c.type;
            schemaBuilder.column(c.name, toDataType(c.type));
        }
        RowTypeInfo rowTypeInfo = new RowTypeInfo(fieldTypes, fieldNames);

        DataStream<Row> rowStream = stream.map(new RichMapFunction<GenericRow, Row>() {
            @Override
            public Row map(GenericRow gr) {
                Row row = new Row(fieldNames.length);
                for (int i = 0; i < fieldNames.length; i++) {
                    row.setField(i, coerceValue(gr.get(fieldNames[i]), typeNames[i]));
                }
                return row;
            }
        }).returns(rowTypeInfo).name(opName + ":to_row");

        return tEnv.fromDataStream(rowStream, schemaBuilder.build());
    }

    private static DataStream<GenericRow> tableToGenericStream(
            StreamTableEnvironment tEnv,
            Table table,
            String nodeId) {
        List<String> colNames = new ArrayList<>(table.getResolvedSchema().getColumnNames());
        String[] colArr = colNames.toArray(new String[0]);
        return tEnv.toDataStream(table).map(new RichMapFunction<Row, GenericRow>() {
            private transient LongCounter outCounter;
            @Override
            public void open(Configuration parameters) {
                this.outCounter = getRuntimeContext().getLongCounter("node." + nodeId + ".out");
            }
            @Override
            public GenericRow map(Row r) {
                GenericRow gr = new GenericRow();
                for (int i = 0; i < colArr.length; i++) {
                    gr.put(colArr[i], r.getField(i));
                }
                outCounter.add(1L);
                return gr;
            }
        }).name(nodeId + ":flink_sql_out");
    }

    private record ColSpec(String name, String type) {}

    private static List<ColSpec> parseSchema(String spec) {
        List<ColSpec> list = new ArrayList<>();
        if (spec == null || spec.isBlank()) return list;
        for (String item : spec.split(",")) {
            String trimmed = item.trim();
            if (trimmed.isEmpty()) continue;
            String[] kv = trimmed.split(":", 2);
            String name = kv[0].trim();
            String type = kv.length > 1 ? kv[1].trim().toUpperCase(Locale.ROOT) : "STRING";
            if (!name.isEmpty()) list.add(new ColSpec(name, type));
        }
        return list;
    }

    private static TypeInformation<?> toTypeInfo(String type) {
        return switch (type) {
            case "INT", "INTEGER" -> Types.INT;
            case "BIGINT", "LONG" -> Types.LONG;
            case "DOUBLE", "FLOAT" -> Types.DOUBLE;
            case "BOOLEAN", "BOOL" -> Types.BOOLEAN;
            case "BYTES", "BINARY" -> Types.PRIMITIVE_ARRAY(Types.BYTE);
            default -> Types.STRING;
        };
    }

    private static org.apache.flink.table.types.DataType toDataType(String type) {
        return switch (type) {
            case "INT", "INTEGER" -> DataTypes.INT();
            case "BIGINT", "LONG" -> DataTypes.BIGINT();
            case "DOUBLE", "FLOAT" -> DataTypes.DOUBLE();
            case "BOOLEAN", "BOOL" -> DataTypes.BOOLEAN();
            case "BYTES", "BINARY" -> DataTypes.BYTES();
            default -> DataTypes.STRING();
        };
    }

    private static Object coerceValue(Object val, String type) {
        if (val == null) return null;
        return switch (type) {
            case "INT", "INTEGER" -> val instanceof Number n ? n.intValue() : Integer.parseInt(val.toString().trim());
            case "BIGINT", "LONG" -> val instanceof Number n ? n.longValue() : Long.parseLong(val.toString().trim());
            case "DOUBLE", "FLOAT" -> val instanceof Number n ? n.doubleValue() : Double.parseDouble(val.toString().trim());
            case "BOOLEAN", "BOOL" -> val instanceof Boolean b ? b : Boolean.parseBoolean(val.toString().trim());
            case "BYTES", "BINARY" -> val instanceof byte[] b ? b : val.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            default -> val.toString();
        };
    }

    private static List<String> splitStatements(String sql) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
                cur.append(c);
            } else if (c == '"' && !inSingle) {
                inDouble = !inDouble;
                cur.append(c);
            } else if (c == ';' && !inSingle && !inDouble) {
                String s = cur.toString().trim();
                if (!s.isEmpty()) out.add(s);
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        String tail = cur.toString().trim();
        if (!tail.isEmpty()) out.add(tail);
        return out;
    }
}
