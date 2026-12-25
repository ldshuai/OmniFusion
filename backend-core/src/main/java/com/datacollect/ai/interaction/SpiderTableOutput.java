package com.datacollect.ai.interaction;

import com.datacollect.common.BusinessException;

import java.util.*;

/** Compile a single-page extraction into a create-only PostgreSQL sink. */
final class SpiderTableOutput {
    private SpiderTableOutput() {}

    static Map<String, Object> append(Object input, Object output) {
        if (!(input instanceof Map<?, ?> flow) || !(flow.get("nodes") instanceof List<?> nodes)
                || nodes.size() != 1 || !(nodes.get(0) instanceof Map<?, ?> fetch)
                || !"CRAWL".equalsIgnoreCase(String.valueOf(fetch.get("type")))
                || !(flow.get("edges") instanceof List<?> edges) || !edges.isEmpty()
                || !(fetch.get("params") instanceof Map<?, ?> params)
                || !(params.get("extractors") instanceof List<?> rules) || rules.isEmpty()) {
            throw new BusinessException(400, "postgresOutput 需要单个带 extractors 的 CRAWL 节点和空 edges");
        }
        if (!(output instanceof Map<?, ?> sink) || !(sink.get("datasourceId") instanceof Number id)
                || id.longValue() <= 0 || !id.toString().matches("[1-9][0-9]*")) {
            throw new BusinessException(400, "postgresOutput 需要有效的 PostgreSQL datasourceId");
        }
        String table = identifier(sink.get("tableName"));
        Set<String> cols = new LinkedHashSet<>();
        for (Object rule : rules) {
            if (!(rule instanceof Map<?, ?> field) || !cols.add(identifier(field.get("name")) + " text")) {
                throw new BusinessException(400, "提取规则需要唯一的字段名");
            }
        }
        String sql = "CREATE TABLE " + table + " AS SELECT * FROM jsonb_to_recordset("
                + "convert_from(decode('{{rowsJsonHex}}','hex'),'UTF8')::jsonb) AS src("
                + String.join(", ", cols) + ")";
        String target = "write".equals(fetch.get("id")) ? "write_pg" : "write";
        Map<String, Object> write = Map.of("id", target, "type", "SQL", "label", "写入 PostgreSQL 新表",
                "position", Map.of("x", 480, "y", 140), "params", Map.of("datasourceId", id, "sql", sql));
        return Map.of("nodes", List.of(fetch, write), "edges",
                List.of(Map.of("id", "to_pg", "source", fetch.get("id"), "target", target)));
    }

    private static String identifier(Object raw) {
        if (!(raw instanceof String name) || !name.matches("[a-z_][a-z0-9_]{0,62}")) {
            throw new BusinessException(400, "新表和提取字段名须为小写英文、数字或下划线，不能以数字开头，最长 63 字符");
        }
        return "\"" + name + "\"";
    }
}
