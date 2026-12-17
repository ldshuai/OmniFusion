package com.datacollect.flink.sql;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import java.util.stream.Collectors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Input order follows the edge list in the saved DAG. */
final class BatchQuery {
    private final JsonNode params;
    private final List<String> columns;
    private final List<String> right;

    BatchQuery(JsonNode params, List<List<String>> inputs) {
        this.params = params;
        columns = inputs.get(0);
        right = inputs.size() > 1 ? inputs.get(1) : List.of();
    }

    private String param(String key) { return params.path(key).asText(""); }
    private static String id(String name) { return "`" + name.replace("`", "``") + "`"; }
    private static String literal(String text) { return "'" + text.replace("'", "''") + "'"; }

    String sql(String op) {
        if (op.startsWith("agg_")) return aggregate(op);
        if (op.startsWith("dt_")) return temporal(op);
        if (op.startsWith("num_") && !op.equals("num_expr")) return number(op);
        String source = "SELECT * FROM dc_input_0";
        String order = orderBy(param("orderBy"));
        String field = id(param("field"));
        String text = "CAST(" + field + " AS STRING)";
        String pattern = literal(param("pattern"));
        return switch (op) {
            case "filter", "clean_filter" -> source + " WHERE " + param("condition");
            case "join" -> join();
            case "union" -> source + (params.path("all").asBoolean(true) ? " UNION ALL " : " UNION ") + "SELECT * FROM dc_input_1";
            case "intersect", "except" -> source + " " + op.toUpperCase(Locale.ROOT) + " SELECT * FROM dc_input_1";
            case "sort" -> source + " ORDER BY " + order;
            case "row_number" -> append("ROW_NUMBER() OVER (ORDER BY " + (order.isBlank() ? id(columns.get(0)) : order) + ")");
            case "expression", "num_expr", "clean_add_col" -> append(param("expr"));
            case "type_cast" -> replace("TRY_CAST(" + field + " AS " +
                    ("VARCHAR".equals(param("targetType")) ? "STRING" : param("targetType")) + ")");
            case "case_convert" -> replace(("UPPER".equalsIgnoreCase(param("mode")) ? "UPPER" : "LOWER") + "(" + text + ")");
            case "regex_replace" -> replace("REGEXP_REPLACE(" + text + ", " + pattern + ", " + literal(param("replacement")) + ")");
            case "cond_expr" -> append("CASE WHEN " + param("whenExpr") + " THEN " + param("thenVal") + " ELSE " + param("elseVal") + " END");
            case "str_length" -> append("CAST(CHAR_LENGTH(" + text + ") AS BIGINT)");
            case "regex_count" -> append("dc_regex_count(" + text + ", " + pattern + ")");
            case "json_query" -> append("COALESCE(JSON_VALUE(" + text + ", " + literal(param("jsonPath"))
                    + "), JSON_QUERY(" + text + ", " + literal(param("jsonPath")) + "))");
            case "pivot" -> pivot();
            case "unpivot" -> unpivot();
            case "clean_fill" -> replace("COALESCE(" + text + ", " + literal(param("fillValue")) + ")");
            case "clean_dedup" -> deduplicate();
            case "clean_split" -> append("dc_split(" + text + ", " + literal(param("delimiter")) + ", " + params.path("index").asInt(1) + ")");
            case "clean_extract" -> append("CASE WHEN " + field + " IS NOT NULL THEN COALESCE(REGEXP_EXTRACT(" + text + ", " + pattern + ", 1), '') END");
            case "clean_merge" -> append("CONCAT_WS(" + literal(param("separator")) + ", " + names("fields").stream()
                    .map(c -> "CAST(" + id(c) + " AS STRING)").collect(Collectors.joining(", ")) + ")");
            case "clean_replace" -> replace("REPLACE(" + text + ", " + literal(param("search")) + ", " + literal(param("replacement")) + ")");
            case "clean_compare" -> append(id(param("fieldA")) + " = " + id(param("fieldB")));
            case "clean_drop_col" -> "SELECT " + retain(names("fields")) + " FROM dc_input_0";
            case "clean_transform" -> replace("TRIM(" + text + ")");
            case "clean_sample" -> source + " ORDER BY RAND() LIMIT " + params.path("sampleSize").asInt(10);
            default -> throw new IllegalArgumentException("未支持的批算子 " + op);
        };
    }

    // DuckDB defaults to NULLS LAST for both directions. Preserve explicit null ordering
    // and commas inside functions, quoted identifiers or string literals.
    static String orderBy(String order) {
        if (order.isBlank()) return "";
        StringJoiner terms = new StringJoiner(", ");
        int depth = 0, start = 0;
        char quote = 0;
        for (int i = 0; i <= order.length(); i++) {
            char c = i == order.length() ? ',' : order.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (c == '\'' || c == '"' || c == '`') {
                quote = c;
            } else if (c == '(') depth++;
            else if (c == ')') depth--;
            else if (c == ',' && depth == 0) {
                String term = order.substring(start, i).trim();
                if (term.isEmpty()) throw new IllegalArgumentException("排序字段为空");
                terms.add(term.matches("(?is).*\\s+NULLS\\s+(FIRST|LAST)$") ? term : term + " NULLS LAST");
                start = i + 1;
            }
        }
        if (depth != 0 || quote != 0) throw new IllegalArgumentException("排序表达式的括号或引号不匹配");
        return terms.toString();
    }

    private String append(String expression) {
        return "SELECT *, (" + expression + ") AS " + id(param("targetField")) + " FROM dc_input_0";
    }

    private List<String> names(String key) {
        return Arrays.stream(param(key).split(",")).map(String::trim).filter(v -> !v.isEmpty()).toList();
    }

    private String replace(String expression) {
        String target = param("field");
        if (!columns.contains(target)) throw new IllegalArgumentException("找不到字段 " + target);
        return "SELECT " + columns.stream().map(c -> c.equals(target) ? expression + " AS " + id(c) : id(c))
                .collect(Collectors.joining(", ")) + " FROM dc_input_0";
    }

    private String retain(List<String> excluded) {
        if (!columns.containsAll(excluded)) throw new IllegalArgumentException("找不到待移除的列 " + excluded);
        return columns.stream().filter(c -> !excluded.contains(c)).map(BatchQuery::id).collect(Collectors.joining(", "));
    }

    private String deduplicate() {
        if (param("keys").isBlank()) return "SELECT DISTINCT * FROM dc_input_0";
        return "SELECT " + retain(List.of()) + " FROM (SELECT *, ROW_NUMBER() OVER (PARTITION BY "
                + param("keys") + " ORDER BY " + id(columns.get(0)) + ") AS dc_rank FROM dc_input_0) d WHERE dc_rank = 1";
    }

    // Flink AVG over integral inputs truncates the fractional part. Leave SQL literals untouched.
    private static final Pattern AVG = Pattern.compile("(?i)'(?:''|[^'])*'|\\bAVG\\s*\\(\\s*(?:DISTINCT\\s+)?");

    private String aggregateExpression(String key) {
        return AVG.matcher(param(key)).replaceAll(m -> Matcher.quoteReplacement(
                m.group().startsWith("'") ? m.group() : m.group() + "1.0E0 * "));
    }

    private String pivot() {
        String groups = param("groupBy");
        String values = names("pivotValues").stream().map(v -> aggregateExpression("valueExpr") + " FILTER (WHERE CAST("
                + id(param("pivotColumn")) + " AS STRING) = " + literal(v) + ") AS " + id(v)).collect(Collectors.joining(", "));
        return "SELECT " + groups + ", " + values + " FROM dc_input_0 GROUP BY " + groups;
    }

    private String unpivot() {
        var metrics = names("columns");
        String fixed = retain(metrics);
        return metrics.stream().map(c -> "SELECT " + (fixed.isEmpty() ? "" : fixed + ", ")
                + literal(c) + " AS " + id(param("nameCol")) + ", " + id(c) + " AS " + id(param("valueCol"))
                + " FROM dc_input_0 WHERE " + id(c) + " IS NOT NULL").collect(Collectors.joining(" UNION ALL "));
    }

    private String aggregate(String op) {
        String groups = param("groupBy").trim();
        String prefix = groups.isEmpty() ? "" : groups + ", ";
        String group = groups.isEmpty() ? "" : " GROUP BY " + groups;
        String partition = groups.isEmpty() ? "" : "PARTITION BY " + groups + " ";
        String field = "*".equals(param("field")) ? "*" : id(param("field"));
        String from = " FROM dc_input_0";
        String expression;
        if ("agg_group".equals(op)) return "SELECT " + prefix + aggregateExpression("aggExprs") + from + group;
        if ("agg_median".equals(op)) {
            String window = partition + "ORDER BY " + field + " NULLS LAST";
            from = " FROM (SELECT *, ROW_NUMBER() OVER (" + window + ") AS dc_rn, COUNT(" + field
                    + ") OVER (" + window + " ROWS BETWEEN UNBOUNDED PRECEDING AND UNBOUNDED FOLLOWING) AS dc_n"
                    + from + ") ranked";
            expression = "AVG(CASE WHEN 2 * dc_rn BETWEEN dc_n AND dc_n + 2 THEN CAST(" + field + " AS DOUBLE) END)";
        } else if ("agg_arg_max".equals(op) || "agg_arg_min".equals(op)) {
            String value = id(param("valueField"));
            String order = id(param("orderField"));
            String valid = value + " IS NOT NULL AND " + order + " IS NOT NULL";
            String direction = "agg_arg_max".equals(op) ? " DESC" : " ASC";
            from = " FROM (SELECT *, ROW_NUMBER() OVER (" + partition + "ORDER BY CASE WHEN " + valid
                    + " THEN 0 ELSE 1 END, " + order + direction + ") AS dc_rn" + from + ") ranked";
            expression = "MAX(CASE WHEN dc_rn = 1 AND " + valid + " THEN " + value + " END)";
        } else {
            expression = switch (op) {
                case "agg_count_distinct" -> "COUNT(DISTINCT " + field + ")";
                case "agg_stddev" -> "STDDEV_SAMP(CAST(" + field + " AS DOUBLE))";
                case "agg_variance" -> "VAR_SAMP(CAST(" + field + " AS DOUBLE))";
                case "agg_avg" -> "AVG(CAST(" + field + " AS DOUBLE))";
                case "agg_sum", "agg_min", "agg_max", "agg_count" -> op.substring(4).toUpperCase(Locale.ROOT) + "(" + field + ")";
                default -> throw new IllegalArgumentException(op);
            };
        }
        return "SELECT " + prefix + expression + " AS " + id(param("targetField")) + from + group;
    }

    private String temporal(String op) {
        String time = "CAST(" + id(param("field")) + " AS TIMESTAMP(6))";
        String part = param("part").toUpperCase(Locale.ROOT);
        String hour = "EXTRACT(HOUR FROM " + time + ")";
        String expression = switch (op) {
            case "dt_calc" -> "TIMESTAMPADD(" + param("unit") + ", " + params.path("amount").asInt(1) + ", " + time + ")";
            case "dt_diff" -> "dc_date_diff(" + literal(param("unit")) + ", CAST(" + id(param("startField"))
                    + " AS TIMESTAMP(6)), CAST(" + param("endExpr") + " AS TIMESTAMP(6)))";
            case "dt_extract" -> "CAST(" + ("DOW".equals(part) ? "DAYOFWEEK(" + time + ") - 1"
                    : "EXTRACT(" + part + " FROM " + time + ")") + " AS BIGINT)";
            case "dt_stage" -> "CASE WHEN " + hour + " BETWEEN 6 AND 11 THEN '上午' WHEN " + hour
                    + " BETWEEN 12 AND 17 THEN '下午' WHEN " + hour + " BETWEEN 18 AND 22 THEN '晚间' ELSE '凌晨' END";
            case "dt_timestamp" -> "dc_epoch(" + time + ")";
            default -> throw new IllegalArgumentException(op);
        };
        return append(expression);
    }

    private String number(String op) {
        String x = "CAST(" + id(param("field")) + " AS DOUBLE)";
        String text = "CAST(" + id(param("field")) + " AS STRING)";
        int radix = params.path("radix").asInt(16);
        return switch (op) {
            case "num_normalize" -> {
                boolean z = "Z_SCORE".equalsIgnoreCase(param("method"));
                String offset = (z ? "AVG(" : "MIN(") + x + ")";
                String scale = z ? "STDDEV_POP(" + x + ")" : "MAX(" + x + ") - MIN(" + x + ")";
                yield "SELECT a.*, (" + x + " - b.dc_offset) / NULLIF(b.dc_scale, 0) AS " + id(param("targetField"))
                        + " FROM dc_input_0 a CROSS JOIN (SELECT " + offset + " AS dc_offset, " + scale + " AS dc_scale FROM dc_input_0) b";
            }
            case "num_log" -> append("LN(" + x + ")");
            case "num_pow" -> append("POWER(" + x + ", " + params.path("exponent").asDouble(2) + ")");
            case "num_sqrt" -> append("SQRT(" + x + ")");
            case "num_cbrt" -> append("SIGN(" + x + ") * POWER(ABS(" + x + "), 0.3333333333333333E0)");
            case "num_round" -> replace("ROUND(" + x + ", " + params.path("scale").asInt(0) + ")");
            case "num_ceil" -> replace("CEIL(" + x + ")");
            case "num_floor" -> replace("FLOOR(" + x + ")");
            case "num_radix_encode" -> append("dc_encode(" + text + ", " + radix + ")");
            case "num_radix_decode" -> append("dc_decode(" + text + ", " + radix + ")");
            case "num_random" -> append("RAND()");
            default -> throw new IllegalArgumentException(op);
        };
    }

    private String join() {
        String type = param("joinType").toUpperCase(Locale.ROOT);
        if (!Set.of("LEFT", "RIGHT", "FULL", "INNER").contains(type)) throw new IllegalArgumentException(type);
        Set<String> used = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        used.addAll(columns);
        StringBuilder projection = new StringBuilder("a.*");
        for (String field : right) {
            if (field.equalsIgnoreCase(param("rightKey"))) continue;
            String alias = field;
            for (int i = 1; !used.add(alias); i++) alias = field + "_" + i;
            projection.append(", b.").append(id(field)).append(" AS ").append(id(alias));
        }
        return "SELECT " + projection + " FROM dc_input_0 a " + type + " JOIN dc_input_1 b ON a."
                + id(param("leftKey")) + " = b." + id(param("rightKey"));
    }
}
