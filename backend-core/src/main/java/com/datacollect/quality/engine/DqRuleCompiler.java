package com.datacollect.quality.engine;

import com.datacollect.common.BusinessException;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 规则 SQL 编译器与单值预校验器（支持关系型 4 方言 + DuckDB）
 */
public final class DqRuleCompiler {
    public static final String EMAIL_REGEX = "^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$";
    private static final Pattern EMAIL_PATTERN = Pattern.compile(EMAIL_REGEX);
    private static final Set<String> VALID_COMPARE_OPS = Set.of(">", ">=", "<", "<=", "=", "!=");

    private DqRuleCompiler() {}

    public record PreCheckResult(boolean valid, String reason) {}

    public static boolean isSinglePassRowRule(String ruleType) {
        if (ruleType == null) return false;
        return switch (ruleType.toUpperCase(Locale.ROOT)) {
            case "NOT_NULL", "RANGE", "REGEX", "EMAIL", "ENUM_SET",
                 "LENGTH_RANGE", "DATE_FORMAT", "COLUMN_COMPARE", "MULTICOLUMN_SUM" -> true;
            default -> false;
        };
    }

    public static boolean isSinglePassStatRule(String ruleType) {
        if (ruleType == null) return false;
        return switch (ruleType.toUpperCase(Locale.ROOT)) {
            case "ROW_COUNT", "STAT_MEAN_RANGE", "STAT_STDDEV_RANGE", "STAT_DISTINCT_RATIO", "FRESHNESS" -> true;
            default -> false;
        };
    }

    public static boolean isSchemaRule(String ruleType) {
        if (ruleType == null) return false;
        return "SCHEMA_COLUMNS".equalsIgnoreCase(ruleType) || "SCHEMA_COL_TYPE".equalsIgnoreCase(ruleType);
    }

    public static boolean isDriftRule(String ruleType) {
        return ruleType != null && ruleType.toUpperCase(Locale.ROOT).startsWith("DRIFT_");
    }

    /**
     * 构造行级规则的违规谓词（返回 TRUE 表示该行违规）
     */
    @SuppressWarnings("unchecked")
    public static String buildViolationPredicate(DqSqlDialect dialect, String ruleType, String columnName, Map<String, Object> cfg) {
        String rt = ruleType.toUpperCase(Locale.ROOT);
        Map<String, Object> c = cfg == null ? Map.of() : cfg;
        boolean ignoreNull = asBool(c.get("ignoreNull"), false);

        return switch (rt) {
            case "NOT_NULL" -> {
                String col = dialect.quoteIdent(columnName);
                boolean allowWs = asBool(c.get("allowWhitespace"), false);
                if (allowWs) {
                    yield "(" + col + " IS NULL)";
                }
                yield "(" + col + " IS NULL OR TRIM(" + dialect.castToVarchar(col) + ") = '')";
            }
            case "RANGE" -> {
                String col = dialect.quoteIdent(columnName);
                String numCol = dialect.castToDouble(col);
                boolean inclusive = asBool(c.get("inclusive"), true);
                Double min = asDouble(c.get("min"));
                Double max = asDouble(c.get("max"));
                List<String> badConds = new ArrayList<>();
                if (!ignoreNull) badConds.add(col + " IS NULL");
                if (min != null) badConds.add(numCol + (inclusive ? " < " : " <= ") + min);
                if (max != null) badConds.add(numCol + (inclusive ? " > " : " >= ") + max);
                if (badConds.isEmpty()) yield "1=0";
                String joined = String.join(" OR ", badConds);
                yield ignoreNull ? "(" + col + " IS NOT NULL AND (" + joined + "))" : "(" + joined + ")";
            }
            case "REGEX" -> {
                String col = dialect.quoteIdent(columnName);
                String pattern = String.valueOf(c.getOrDefault("pattern", ".*"));
                String matchExpr = dialect.regexMatch(col, pattern);
                if (ignoreNull) {
                    yield "(" + col + " IS NOT NULL AND TRIM(" + dialect.castToVarchar(col) + ") <> '' AND NOT " + matchExpr + ")";
                }
                yield "(" + col + " IS NULL OR TRIM(" + dialect.castToVarchar(col) + ") = '' OR NOT " + matchExpr + ")";
            }
            case "EMAIL" -> {
                String col = dialect.quoteIdent(columnName);
                String matchExpr = dialect.regexMatch(col, EMAIL_REGEX);
                if (ignoreNull) {
                    yield "(" + col + " IS NOT NULL AND TRIM(" + dialect.castToVarchar(col) + ") <> '' AND NOT " + matchExpr + ")";
                }
                yield "(" + col + " IS NULL OR TRIM(" + dialect.castToVarchar(col) + ") = '' OR NOT " + matchExpr + ")";
            }
            case "ENUM_SET" -> {
                String col = dialect.quoteIdent(columnName);
                List<String> values = asStringList(c.get("values"));
                if (values.isEmpty()) throw new BusinessException("ENUM_SET 规则必须配置 values 枚举列表");
                String inList = values.stream().map(DqSqlDialect::sqlString).collect(Collectors.joining(", "));
                String strCol = "TRIM(" + dialect.castToVarchar(col) + ")";
                if (ignoreNull) {
                    yield "(" + col + " IS NOT NULL AND " + strCol + " NOT IN (" + inList + "))";
                }
                yield "(" + col + " IS NULL OR " + strCol + " NOT IN (" + inList + "))";
            }
            case "LENGTH_RANGE" -> {
                String col = dialect.quoteIdent(columnName);
                Integer minLen = asInt(c.get("minLen"));
                Integer maxLen = asInt(c.get("maxLen"));
                String lenExpr = dialect.charLength(col);
                List<String> badConds = new ArrayList<>();
                if (!ignoreNull) badConds.add(col + " IS NULL");
                if (minLen != null) badConds.add(lenExpr + " < " + minLen);
                if (maxLen != null) badConds.add(lenExpr + " > " + maxLen);
                if (badConds.isEmpty()) yield "1=0";
                String joined = String.join(" OR ", badConds);
                yield ignoreNull ? "(" + col + " IS NOT NULL AND (" + joined + "))" : "(" + joined + ")";
            }
            case "DATE_FORMAT" -> {
                String col = dialect.quoteIdent(columnName);
                String minDate = c.get("minDate") != null ? c.get("minDate").toString().trim() : "";
                String maxDate = c.get("maxDate") != null ? c.get("maxDate").toString().trim() : "";
                List<String> badConds = new ArrayList<>();
                if (!ignoreNull) badConds.add(col + " IS NULL");
                if (!minDate.isEmpty()) {
                    badConds.add(col + " < " + dateLiteral(dialect, minDate));
                }
                if (!maxDate.isEmpty()) {
                    if ("NOW".equalsIgnoreCase(maxDate)) {
                        badConds.add(col + " > " + dialect.currentTimestampExpr());
                    } else {
                        badConds.add(col + " > " + dateLiteral(dialect, maxDate));
                    }
                }
                if (badConds.isEmpty()) yield "1=0";
                String joined = String.join(" OR ", badConds);
                yield ignoreNull ? "(" + col + " IS NOT NULL AND (" + joined + "))" : "(" + joined + ")";
            }
            case "COLUMN_COMPARE" -> {
                String left = dialect.quoteIdent(String.valueOf(c.get("leftCol")));
                String right = dialect.quoteIdent(String.valueOf(c.get("rightCol")));
                String op = String.valueOf(c.getOrDefault("op", ">=")).trim();
                if (!VALID_COMPARE_OPS.contains(op)) throw new BusinessException("非法的跨列比较运算符: " + op);
                String sqlOp = "!=".equals(op) ? "<>" : op;
                yield "(" + left + " IS NULL OR " + right + " IS NULL OR NOT (" + left + " " + sqlOp + " " + right + "))";
            }
            case "MULTICOLUMN_SUM" -> {
                List<String> sumCols = asStringList(c.get("sumCols"));
                if (sumCols.isEmpty()) throw new BusinessException("MULTICOLUMN_SUM 规则必须配置 sumCols");
                String target = dialect.quoteIdent(String.valueOf(c.get("targetCol")));
                double tol = asDouble(c.get("tolerance")) != null ? asDouble(c.get("tolerance")) : 0.01;
                String sumExpr = sumCols.stream()
                        .map(col -> "COALESCE(" + dialect.castToDouble(dialect.quoteIdent(col)) + ", 0)")
                        .collect(Collectors.joining(" + "));
                yield "(" + target + " IS NULL OR ABS((" + sumExpr + ") - " + dialect.castToDouble(target) + ") > " + tol + ")";
            }
            default -> throw new BusinessException("不支持生成行级违规谓词的规则类型: " + ruleType);
        };
    }

    /**
     * 编译方案增量过滤条件
     */
    public static String buildScopeWhere(DqSqlDialect dialect, Map<String, Object> scope) {
        if (scope == null || scope.isEmpty()) return "";
        String mode = String.valueOf(scope.getOrDefault("mode", "ALL")).toUpperCase(Locale.ROOT);
        return switch (mode) {
            case "TIME_WINDOW" -> {
                String timeCol = scope.get("timeColumn") != null ? scope.get("timeColumn").toString().trim() : "";
                Integer hours = asInt(scope.get("windowHours"));
                if (timeCol.isEmpty() || hours == null || hours <= 0) yield "";
                yield dialect.timeWindowCondition(timeCol, hours);
            }
            case "CUSTOM_WHERE" -> {
                String expr = scope.get("whereClause") != null ? scope.get("whereClause").toString().trim() : "";
                yield SqlSafetyChecker.validateWhereClause(expr);
            }
            default -> "";
        };
    }

    /**
     * 在线整改回写前单值规则预校验
     */
    public static PreCheckResult validateSingleValue(String ruleType, String newValue, Map<String, Object> cfg) {
        if (ruleType == null) return new PreCheckResult(true, "");
        String rt = ruleType.toUpperCase(Locale.ROOT);
        Map<String, Object> c = cfg == null ? Map.of() : cfg;
        String val = newValue == null ? "" : newValue.trim();
        boolean ignoreNull = asBool(c.get("ignoreNull"), false);

        return switch (rt) {
            case "NOT_NULL" -> {
                boolean allowWs = asBool(c.get("allowWhitespace"), false);
                boolean ok = newValue != null && (allowWs || !val.isEmpty());
                yield ok ? new PreCheckResult(true, "") : new PreCheckResult(false, "违反非空规则：修正值不能为空");
            }
            case "RANGE" -> {
                if (val.isEmpty()) yield ignoreNull ? new PreCheckResult(true, "") : new PreCheckResult(false, "违反区间规则：值不能为空");
                try {
                    double n = Double.parseDouble(val);
                    boolean inclusive = asBool(c.get("inclusive"), true);
                    Double min = asDouble(c.get("min"));
                    Double max = asDouble(c.get("max"));
                    if (min != null && (inclusive ? n < min : n <= min)) {
                        yield new PreCheckResult(false, "违反数值区间规则：" + n + " 小于下限 " + min);
                    }
                    if (max != null && (inclusive ? n > max : n >= max)) {
                        yield new PreCheckResult(false, "违反数值区间规则：" + n + " 大于上限 " + max);
                    }
                    yield new PreCheckResult(true, "");
                } catch (NumberFormatException e) {
                    yield new PreCheckResult(false, "违反数值区间规则：输入不是合法数字");
                }
            }
            case "REGEX" -> {
                if (val.isEmpty()) yield ignoreNull ? new PreCheckResult(true, "") : new PreCheckResult(false, "违反正则规则：值不能为空");
                String pat = String.valueOf(c.getOrDefault("pattern", ".*"));
                boolean ok = Pattern.matches(pat, val);
                yield ok ? new PreCheckResult(true, "") : new PreCheckResult(false, "修正值不匹配正则：" + pat);
            }
            case "EMAIL" -> {
                if (val.isEmpty()) yield ignoreNull ? new PreCheckResult(true, "") : new PreCheckResult(false, "违反邮箱规则：值不能为空");
                boolean ok = EMAIL_PATTERN.matcher(val).matches();
                yield ok ? new PreCheckResult(true, "") : new PreCheckResult(false, "修正值不是有效的电子邮箱格式");
            }
            case "ENUM_SET" -> {
                if (val.isEmpty()) yield ignoreNull ? new PreCheckResult(true, "") : new PreCheckResult(false, "违反枚举规则：值不能为空");
                List<String> values = asStringList(c.get("values"));
                boolean ok = values.contains(val);
                yield ok ? new PreCheckResult(true, "") : new PreCheckResult(false, "修正值不在合法枚举集 " + values + " 中");
            }
            case "LENGTH_RANGE" -> {
                if (val.isEmpty()) yield ignoreNull ? new PreCheckResult(true, "") : new PreCheckResult(false, "违反长度规则：值不能为空");
                Integer minLen = asInt(c.get("minLen"));
                Integer maxLen = asInt(c.get("maxLen"));
                int len = val.length();
                if (minLen != null && len < minLen) yield new PreCheckResult(false, "长度 " + len + " 小于最小长度 " + minLen);
                if (maxLen != null && len > maxLen) yield new PreCheckResult(false, "长度 " + len + " 大于最大长度 " + maxLen);
                yield new PreCheckResult(true, "");
            }
            case "DATE_FORMAT" -> {
                if (val.isEmpty()) yield ignoreNull ? new PreCheckResult(true, "") : new PreCheckResult(false, "违反日期规则：值不能为空");
                try {
                    LocalDate d = val.length() >= 10 ? LocalDate.parse(val.substring(0, 10)) : LocalDate.parse(val);
                    String minDate = c.get("minDate") != null ? c.get("minDate").toString().trim() : "";
                    String maxDate = c.get("maxDate") != null ? c.get("maxDate").toString().trim() : "";
                    if (!minDate.isEmpty() && d.isBefore(LocalDate.parse(minDate.substring(0, 10)))) {
                        yield new PreCheckResult(false, "日期早于下限 " + minDate);
                    }
                    if (!maxDate.isEmpty()) {
                        LocalDate upper = "NOW".equalsIgnoreCase(maxDate) ? LocalDate.now() : LocalDate.parse(maxDate.substring(0, 10));
                        if (d.isAfter(upper)) yield new PreCheckResult(false, "日期晚于上限 " + maxDate);
                    }
                    yield new PreCheckResult(true, "");
                } catch (Exception e) {
                    yield new PreCheckResult(false, "修正值不是有效的日期格式 (期望 yyyy-MM-dd)");
                }
            }
            default -> new PreCheckResult(true, "");
        };
    }

    /**
     * 校验 JDBC 物理类型名称是否匹配期望类型族
     */
    public static boolean matchesPhysicalType(String actualType, String expectedFamily) {
        if (actualType == null || expectedFamily == null) return false;
        String u = actualType.toUpperCase(Locale.ROOT);
        return switch (expectedFamily.toUpperCase(Locale.ROOT)) {
            case "INT" -> u.contains("INT") || u.contains("SERIAL");
            case "NUMERIC" -> u.contains("INT") || u.contains("NUM") || u.contains("DEC") || u.contains("FLOAT") || u.contains("DOUBLE") || u.contains("REAL") || u.contains("SERIAL");
            case "VARCHAR" -> u.contains("CHAR") || u.contains("TEXT") || u.contains("CLOB") || u.contains("STR");
            case "TIMESTAMP" -> u.contains("TIME") || u.contains("DATE");
            case "BOOLEAN" -> u.contains("BOOL") || u.equals("BIT");
            default -> u.contains(expectedFamily.toUpperCase(Locale.ROOT));
        };
    }

    private static String dateLiteral(DqSqlDialect dialect, String dateStr) {
        String clean = dateStr.replace("'", "");
        return switch (dialect) {
            case ORACLE, DAMENG -> clean.length() <= 10
                    ? "DATE '" + clean + "'"
                    : "TIMESTAMP '" + clean + "'";
            case POSTGRESQL, MYSQL, DUCKDB -> DqSqlDialect.sqlString(clean);
        };
    }

    public static Double asDouble(Object o) {
        if (o == null) return null;
        String s = o.toString().trim();
        if (s.isEmpty()) return null;
        try { return Double.parseDouble(s); } catch (Exception e) { return null; }
    }

    public static Integer asInt(Object o) {
        if (o == null) return null;
        String s = o.toString().trim();
        if (s.isEmpty()) return null;
        try { return (int) Double.parseDouble(s); } catch (Exception e) { return null; }
    }

    public static boolean asBool(Object o, boolean def) {
        if (o == null) return def;
        if (o instanceof Boolean b) return b;
        return Boolean.parseBoolean(o.toString().trim());
    }

    public static List<String> asStringList(Object o) {
        if (o == null) return List.of();
        if (o instanceof Collection<?> col) {
            List<String> res = new ArrayList<>();
            for (Object item : col) {
                if (item != null && !item.toString().isBlank()) res.add(item.toString().trim());
            }
            return res;
        }
        String s = o.toString().trim();
        if (s.isEmpty()) return List.of();
        return Arrays.stream(s.split(",")).map(String::trim).filter(v -> !v.isEmpty()).toList();
    }

    /**
     * 按物理列类型将字符串转换为 JDBC PreparedStatement 安全参数对象
     */
    public static Object convertValueByType(String raw, String columnTypeName) {
        if (raw == null) return null;
        if (columnTypeName == null) return raw;
        String u = columnTypeName.toUpperCase(Locale.ROOT);
        if (u.contains("CHAR") || u.contains("TEXT") || u.contains("CLOB") || u.contains("STR")) {
            return raw; // 字符串字段原样保留（保护前导零如 "00123"）
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return null;
        try {
            if (u.contains("BIGINT") || u.contains("INT8") || u.contains("BIGSERIAL")) return Long.parseLong(trimmed);
            if (u.contains("INT") || u.contains("SERIAL")) return Integer.parseInt(trimmed);
            if (u.contains("NUM") || u.contains("DEC")) return new java.math.BigDecimal(trimmed);
            if (u.contains("FLOAT") || u.contains("DOUBLE") || u.contains("REAL")) return Double.parseDouble(trimmed);
            if (u.contains("BOOL")) return Boolean.parseBoolean(trimmed);
            if (u.contains("TIMESTAMP")) {
                if (trimmed.length() == 10) return java.sql.Timestamp.valueOf(trimmed + " 00:00:00");
                return java.sql.Timestamp.valueOf(trimmed.replace("T", " "));
            }
            if (u.equals("DATE")) return java.sql.Date.valueOf(trimmed.substring(0, 10));
        } catch (Exception ignored) {
            return raw;
        }
        return raw;
    }
}
