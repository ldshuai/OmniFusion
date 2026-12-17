package com.datacollect.flink.sql;

import com.datacollect.flink.io.GenericCsvArchiveSource;
import com.datacollect.flink.sql.FlinkSqlOperator.ColSpec;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.*;

/** Resolve source metadata only when a downstream relational operator needs it. */
public final class BatchSchemas {
    private final FlinkSqlOperator sql;
    private final Map<String, JsonNode> nodes = new HashMap<>();
    private final Map<String, GenericCsvArchiveSource> csv = new HashMap<>();

    public BatchSchemas(JsonNode definitions, FlinkSqlOperator sql) {
        this.sql = sql;
        for (JsonNode n : definitions) nodes.put(n.path("id").asText(), n);
    }

    public void register(String id, GenericCsvArchiveSource source) {
        csv.put(id, source);
    }

    public static String query(String op, JsonNode p) {
        if (p.hasNonNull("querySql")) return p.get("querySql").asText();
        if ("sql_input".equals(op)) return p.path("sql").asText();
        String where = p.path("whereClause").asText("").trim();
        return "SELECT * FROM " + p.path("tableName").asText() + (where.isEmpty() ? "" : " WHERE " + where);
    }

    public List<ColSpec> resolve(String id) throws Exception {
        if (sql.schema(id) != null) return sql.schema(id);
        JsonNode n = nodes.get(id);
        String op = n.path("operatorKey").asText();
        JsonNode p = n.path("params");
        List<ColSpec> fields = new ArrayList<>();
        switch (op) {
            case "table_input", "sql_input" -> {
                for (JsonNode field : p.path("sourceColumns")) {
                    fields.add(new ColSpec(field.path("name").asText(), field.path("type").asText()));
                }
                if (fields.isEmpty()) throw new IllegalArgumentException("缺少输入字段定义 " + id);
            }
            case "quality_gate" -> fields.addAll(resolve(n.path("upstreams").get(0).asText()));
            case "sec_mask", "sec_md5", "sec_base64", "sec_hex", "sec_sm2", "sec_sm4" -> {
                String target = p.path("field").asText();
                for (var col : resolve(n.path("upstreams").get(0).asText()))
                    fields.add(col.name().equals(target) ? new ColSpec(target, "STRING") : col);
            }
            case "csv_input" -> {
                for (String name : csv.get(id).columns()) fields.add(new ColSpec(name, "STRING"));
                fields.add(new ColSpec("_record_locator", "STRING"));
            }
            case "spatial_file_input" -> fields.addAll(List.of(new ColSpec("fid","STRING"), new ColSpec("layer","STRING"),
                    new ColSpec("geom_wkb","BYTES"), new ColSpec("properties_json","STRING")));
            case "spatial_join" -> {
                for (int i = 0; i < 2; i++) {
                    String side = i == 0 ? "left" : "right";
                    String geom = p.path(side + "GeomField").asText("geom_simplified");
                    var input = resolve(n.path("upstreams").get(i).asText());
                    if (input.stream().noneMatch(c -> c.name().equals(geom)))
                        throw new IllegalArgumentException((i == 0 ? "左侧" : "右侧") + "缺少几何字段 " + geom);
                    for (var col : input) {
                        if (!col.name().equals(geom) && !col.name().equals("aliases") && !col.type().equals("BYTES"))
                            fields.add(new ColSpec(side + "_" + col.name(), col.type()));
                    }
                }
                fields.add(new ColSpec("distance_meters","DOUBLE"));
                fields.add(new ColSpec("match_score","DOUBLE"));
                fields.add(new ColSpec("matched_name","STRING"));
            }
            case "spatial_make_point", "spatial_simplify", "spatial_validate_fix" -> {
                fields.addAll(resolve(n.path("upstreams").get(0).asText()));
                boolean fix = "spatial_validate_fix".equals(op);
                String target = p.path(fix ? "validFlagField" : "targetGeomField").asText();
                fields.removeIf(c -> c.name().equals(target));
                fields.add(new ColSpec(target, fix ? "BOOLEAN" : "BYTES"));
            }
            default -> throw new IllegalArgumentException("无法解析字段 " + op + " (" + id + ")");
        }
        sql.schema(id, fields);
        return fields;
    }
}
