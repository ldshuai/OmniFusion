package com.datacollect.ai.sql;

import java.util.*;
import java.util.regex.Pattern;

/**
 * 基于 SQL 查询结果的列类型与样例数据，以零额外 LLM 成本推断默认图表展示建议（chartHint）。
 */
public final class SqlChartHintInferrer {

    private static final int SAMPLE_SCAN_ROWS = 20;
    private static final Pattern DATE_VALUE_PATTERN = Pattern.compile(
            "^\\d{4}[-/.年]\\d{1,2}(?:[-/.月]\\d{1,2}[日]?(?:[ T]\\d{2}:\\d{2}(?::\\d{2})?)?)?$|^\\d{4}Q[1-4]$"
    );
    private static final Pattern TIME_COL_PATTERN = Pattern.compile(
            "(?:^|_)(?:date|dt|day|month|ym|year|yr|week|quarter|time|ts|timestamp|created_at|updated_at)$|日期|月份|年份|时间|季度|周次",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern ID_LIKE_PATTERN = Pattern.compile(
            "^(?:id|.*_id|srid|code|.*_code|zip|postal)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SHARE_HINT_PATTERN = Pattern.compile(
            "ratio|rate|share|pct|percent|proportion|占比|比例|份额|构成",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SELECT_STAR_SMALL_LIMIT = Pattern.compile(
            "^\\s*SELECT\\s+(?:DISTINCT\\s+)?\\*\\s+FROM\\b.*\\bLIMIT\\s+(\\d+)\\s*$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );

    private SqlChartHintInferrer() {}

    public static Map<String, Object> infer(
            List<ReadOnlySqlExecutor.ResultColumn> columns,
            List<Map<String, Object>> rows,
            String executedSql
    ) {
        Map<String, Object> hint = new LinkedHashMap<>();
        if (columns == null || columns.isEmpty() || rows == null || rows.isEmpty()) {
            hint.put("recommendedType", "table");
            hint.put("supportedTypes", List.of("table"));
            hint.put("exploratory", false);
            return hint;
        }

        int rowCount = rows.size();
        int scanLimit = Math.min(SAMPLE_SCAN_ROWS, rowCount);

        List<String> timeCols = new ArrayList<>();
        List<String> numericCols = new ArrayList<>();
        List<String> idNumericCols = new ArrayList<>();
        List<String> categoryCols = new ArrayList<>();

        for (ReadOnlySqlExecutor.ResultColumn col : columns) {
            String label = col.label();
            String typeName = col.typeName() == null ? "" : col.typeName().toLowerCase(Locale.ROOT);
            if (isSpatialOrBlobType(typeName)) {
                continue;
            }

            ColumnStats stats = inspectColumn(label, typeName, rows, scanLimit);
            if (stats.nonNullCount == 0) {
                continue;
            }
            if (stats.isTime) {
                timeCols.add(label);
            } else if (stats.isNumeric) {
                if (ID_LIKE_PATTERN.matcher(label).matches() || ID_LIKE_PATTERN.matcher(col.name()).matches()) {
                    idNumericCols.add(label);
                } else {
                    numericCols.add(label);
                }
            } else if (stats.avgTextLength <= 64.0) {
                categoryCols.add(label);
            }
        }

        if (numericCols.isEmpty() && !idNumericCols.isEmpty()) {
            // 若全表只有数值型编码列（且非时间），仅在 1 行 KPI 场景才当指标，否则视为维度
            if (rowCount == 1) {
                numericCols.addAll(idNumericCols);
            } else {
                categoryCols.addAll(idNumericCols);
            }
        }

        boolean singleRowKpi = rowCount == 1 && !numericCols.isEmpty() && numericCols.size() <= 4 && columns.size() <= 6;
        if (singleRowKpi) {
            hint.put("recommendedType", "kpi");
            hint.put("supportedTypes", List.of("kpi", "table"));
            hint.put("yFields", List.copyOf(numericCols));
            hint.put("exploratory", false);
            return hint;
        }

        boolean hasDim = !timeCols.isEmpty() || !categoryCols.isEmpty();
        boolean hasMetric = !numericCols.isEmpty();

        if (rowCount >= 2 && rowCount <= 80 && !timeCols.isEmpty() && hasMetric) {
            List<String> yFields = numericCols.subList(0, Math.min(3, numericCols.size()));
            List<String> supported = new ArrayList<>(List.of("line", "bar", "table"));
            if (numericCols.size() >= 2) {
                supported.add("scatter");
            }
            hint.put("recommendedType", "line");
            hint.put("supportedTypes", supported);
            hint.put("xField", timeCols.get(0));
            hint.put("yFields", List.copyOf(yFields));
            hint.put("exploratory", false);
            return hint;
        }

        if (rowCount >= 2 && rowCount <= 50 && !categoryCols.isEmpty() && hasMetric) {
            String xField = categoryCols.get(0);
            List<String> yFields = numericCols.subList(0, Math.min(3, numericCols.size()));
            boolean singleNonNeg = yFields.size() == 1 && allNonNegative(rows, yFields.get(0));
            boolean allowPie = singleNonNeg && rowCount <= 10;
            boolean preferPie = singleNonNeg && rowCount <= 7 && SHARE_HINT_PATTERN.matcher(yFields.get(0)).find();

            List<String> supported = new ArrayList<>();
            if (preferPie) {
                supported.add("pie");
                supported.add("bar");
            } else {
                supported.add("bar");
                if (allowPie) supported.add("pie");
            }
            supported.add("line");
            if (numericCols.size() >= 2) supported.add("scatter");
            supported.add("table");

            hint.put("recommendedType", preferPie ? "pie" : "bar");
            hint.put("supportedTypes", supported);
            hint.put("xField", xField);
            hint.put("yFields", List.copyOf(yFields));
            hint.put("exploratory", false);
            return hint;
        }

        if (rowCount >= 3 && rowCount <= 200 && !hasDim && numericCols.size() >= 2) {
            hint.put("recommendedType", "scatter");
            hint.put("supportedTypes", List.of("scatter", "table"));
            hint.put("xField", numericCols.get(0));
            hint.put("yFields", List.of(numericCols.get(1)));
            hint.put("exploratory", false);
            return hint;
        }

        List<String> fallbackSupported = new ArrayList<>(List.of("table"));
        if (rowCount >= 2 && hasDim && hasMetric) {
            String xField = !timeCols.isEmpty() ? timeCols.get(0) : categoryCols.get(0);
            List<String> yFields = numericCols.subList(0, Math.min(3, numericCols.size()));
            fallbackSupported.add("bar");
            fallbackSupported.add("line");
            hint.put("xField", xField);
            hint.put("yFields", List.copyOf(yFields));
        }
        hint.put("recommendedType", "table");
        hint.put("supportedTypes", fallbackSupported);
        hint.put("exploratory", isExploratoryTable(rowCount, columns.size(), executedSql));
        return hint;
    }

    private static boolean isExploratoryTable(int rowCount, int colCount, String sql) {
        if (sql == null) return rowCount <= 3 && colCount >= 4;
        String upper = sql.toUpperCase(Locale.ROOT);
        if (upper.contains("GROUP BY")) return false;
        var m = SELECT_STAR_SMALL_LIMIT.matcher(sql.trim());
        if (m.matches()) {
            try {
                if (Integer.parseInt(m.group(1)) <= 10) return true;
            } catch (NumberFormatException ignored) {
            }
        }
        return rowCount <= 3 && colCount >= 5;
    }

    private static boolean isSpatialOrBlobType(String typeName) {
        return typeName.contains("geom")
                || typeName.contains("geog")
                || typeName.contains("box")
                || typeName.contains("bytea")
                || typeName.contains("blob")
                || typeName.contains("json")
                || typeName.equals("bool")
                || typeName.equals("boolean");
    }

    private static ColumnStats inspectColumn(
            String label,
            String typeName,
            List<Map<String, Object>> rows,
            int scanLimit
    ) {
        boolean declaredDate = typeName.contains("date") || typeName.contains("time");
        boolean declaredNumeric = typeName.contains("int")
                || typeName.contains("float")
                || typeName.contains("double")
                || typeName.contains("numeric")
                || typeName.contains("decimal")
                || typeName.equals("real")
                || typeName.equals("number")
                || typeName.equals("money");

        int nonNull = 0;
        int numericHits = 0;
        int dateHits = 0;
        long textLenSum = 0L;

        for (int i = 0; i < scanLimit; i++) {
            Object v = rows.get(i).get(label);
            if (v == null) continue;
            nonNull++;
            if (v instanceof Number n) {
                double d = n.doubleValue();
                if (Double.isFinite(d)) numericHits++;
                textLenSum += String.valueOf(v).length();
            } else if (v instanceof Boolean) {
                textLenSum += 5;
            } else {
                String s = String.valueOf(v).trim();
                textLenSum += s.length();
                if (DATE_VALUE_PATTERN.matcher(s).matches()) {
                    dateHits++;
                } else if (tryParseFiniteDouble(s) != null) {
                    numericHits++;
                }
            }
        }

        if (nonNull == 0) {
            return new ColumnStats(0, false, false, 0.0);
        }
        boolean isTime = declaredDate
                || (dateHits == nonNull && (dateHits > 0))
                || (TIME_COL_PATTERN.matcher(label).find() && dateHits * 2 >= nonNull && numericHits < nonNull);
        boolean isNumeric = !isTime && (declaredNumeric || numericHits == nonNull) && numericHits * 10 >= nonNull * 8;
        double avgLen = (double) textLenSum / nonNull;
        return new ColumnStats(nonNull, isTime, isNumeric, avgLen);
    }

    private static boolean allNonNegative(List<Map<String, Object>> rows, String field) {
        int seen = 0;
        for (Map<String, Object> row : rows) {
            Object v = row.get(field);
            if (v == null) continue;
            Double d = (v instanceof Number n) ? n.doubleValue() : tryParseFiniteDouble(String.valueOf(v).trim());
            if (d == null || !Double.isFinite(d) || d < 0) return false;
            seen++;
        }
        return seen > 0;
    }

    private static Double tryParseFiniteDouble(String s) {
        if (s == null || s.isEmpty() || s.length() > 32) return null;
        try {
            double d = Double.parseDouble(s);
            return Double.isFinite(d) ? d : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private record ColumnStats(int nonNullCount, boolean isTime, boolean isNumeric, double avgTextLength) {}
}
