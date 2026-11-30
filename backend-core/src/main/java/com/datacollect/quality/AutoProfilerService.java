package com.datacollect.quality;

import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.quality.engine.DqRuleCatalog;
import com.datacollect.quality.engine.DqRuleCompiler;
import com.datacollect.quality.engine.DqSqlDialect;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Pattern;

/**
 * 阶段二：关系型数据表一键智能画像与规则推荐引擎
 */
@Service
public class AutoProfilerService {
    private static final Pattern EMAIL_PAT = Pattern.compile(DqRuleCompiler.EMAIL_REGEX);
    private static final Pattern CN_PHONE_PAT = Pattern.compile("^1[3-9]\\d{9}$");
    private static final Pattern ORDER_CODE_PAT = Pattern.compile("^[A-Z]{2,6}-\\d{4}-\\d{3,8}$");
    private static final Pattern UUID_PAT = Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    private final DataSourceService dataSourceService;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public AutoProfilerService(DataSourceService dataSourceService, JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.dataSourceService = dataSourceService;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> analyzeTable(Long datasourceId, String tableName) {
        DataSourceConfigDto.ConnInfo conn = dataSourceService.getConnInfo(datasourceId);
        DqSqlDialect dialect = DqSqlDialect.fromDsType(conn.dsType());

        List<Map<String, Object>> schema = dataSourceService.getTableSchema(datasourceId, tableName);
        if (schema.isEmpty()) throw new BusinessException("未找到表结构或表不存在: " + tableName);

        List<String> pkCols = dataSourceService.getPrimaryKeyColumns(datasourceId, tableName);
        String pkColumn = pkCols.isEmpty() ? String.valueOf(schema.get(0).get("name")) : pkCols.get(0);

        Map<String, Object> stats = dataSourceService.statsTable(datasourceId, tableName);
        long rowCount = stats.get("rowCount") instanceof Number n ? n.longValue() : 0L;
        List<Map<String, Object>> statCols = (List<Map<String, Object>>) stats.getOrDefault("columns", List.of());
        Map<String, Map<String, Object>> statByCol = new HashMap<>();
        for (Map<String, Object> c : statCols) {
            statByCol.put(String.valueOf(c.get("column")).toLowerCase(Locale.ROOT), c);
        }

        // 采样最多 500 行用于正则模式与枚举值识别
        String sampleSql = dialect.applyLimit("SELECT * FROM " + dialect.quoteTable(tableName), 500);
        Map<String, Object> sampleRes = dataSourceService.executeQueryWithTimeout(datasourceId, sampleSql, 30);
        List<Map<String, Object>> sampleRows = (List<Map<String, Object>>) sampleRes.getOrDefault("rows", List.of());

        List<Map<String, Object>> columnProfiles = new ArrayList<>();
        List<Map<String, Object>> recommendations = new ArrayList<>();
        int recSeq = 1;

        // 1. 表级基础保护规则推荐
        List<String> allColNames = schema.stream().map(c -> String.valueOf(c.get("name"))).toList();
        recommendations.add(rec(recSeq++, tableName + " 字段防漂移", "", "SCHEMA_COLUMNS", "SCHEMA", "CRITICAL", 1.0, 10,
                Map.of("mode", "CONTAINS", "columns", allColNames),
                "锁定当前 " + allColNames.size() + " 个字段结构，防止上游删列导致下游任务异常"));

        long minRows = rowCount > 0 ? Math.max(1L, rowCount / 2) : 1L;
        recommendations.add(rec(recSeq++, tableName + " 表行数基线", "", "ROW_COUNT", "STAT", "WARN", 1.0, 10,
                Map.of("minRows", minRows, "maxRows", Math.max(10000L, rowCount * 10)),
                "当前表共 " + rowCount + " 行，防范空表或异常截断"));

        recommendations.add(rec(recSeq++, tableName + " 行数波动漂移监控", "", "DRIFT_ROW_COUNT", "DRIFT", "WARN", 1.0, 10,
                Map.of("baselineMode", "AVG_7", "maxDropPct", 0.30, "maxSurgePct", 1.0),
                "对比近 7 次基线行数，捕获采集断流骤降或重复入库暴涨"));

        // 2. 逐列画像与规则推荐
        for (Map<String, Object> colMeta : schema) {
            String colName = String.valueOf(colMeta.get("name"));
            String colType = String.valueOf(colMeta.getOrDefault("type", "")).toUpperCase(Locale.ROOT);
            Map<String, Object> st = statByCol.getOrDefault(colName.toLowerCase(Locale.ROOT), Map.of());

            long nullCnt = st.get("nullCount") instanceof Number n ? n.longValue() : 0L;
            long distinctCnt = st.get("distinctCount") instanceof Number n ? n.longValue() : 0L;
            double nullRate = rowCount == 0 ? 0.0 : round4((double) nullCnt / rowCount);
            double distinctRatio = rowCount == 0 ? 0.0 : round4((double) distinctCnt / rowCount);

            boolean isPk = pkCols.stream().anyMatch(p -> p.equalsIgnoreCase(colName));
            boolean isNumeric = DqRuleCompiler.matchesPhysicalType(colType, "NUMERIC");
            boolean isTime = DqRuleCompiler.matchesPhysicalType(colType, "TIMESTAMP");
            boolean isText = DqRuleCompiler.matchesPhysicalType(colType, "VARCHAR");

            // 收集样本非空值
            List<String> nonNullSamples = new ArrayList<>();
            Set<String> sampleDistinct = new LinkedHashSet<>();
            for (Map<String, Object> r : sampleRows) {
                Object v = findIgnoreCase(r, colName);
                if (v != null && !v.toString().isBlank()) {
                    String sv = v.toString().trim();
                    nonNullSamples.add(sv);
                    sampleDistinct.add(sv);
                }
            }

            String inferredPattern = detectPattern(nonNullSamples);

            Map<String, Object> colProf = new LinkedHashMap<>();
            colProf.put("column", colName);
            colProf.put("type", colType);
            colProf.put("isPrimaryKey", isPk);
            colProf.put("nullCount", nullCnt);
            colProf.put("nullRate", nullRate);
            colProf.put("distinctCount", distinctCnt);
            colProf.put("distinctRatio", distinctRatio);
            colProf.put("min", st.get("min"));
            colProf.put("max", st.get("max"));
            colProf.put("avg", st.get("avg"));
            colProf.put("inferredPattern", inferredPattern);
            columnProfiles.add(colProf);

            // 主键或高度唯一列
            if (isPk || (rowCount >= 5 && distinctRatio >= 0.999 && nullRate == 0.0 && !isNumeric)) {
                recommendations.add(rec(recSeq++, colName + " 全局唯一校验", colName, "UNIQUE", "COLUMN", "CRITICAL", 1.0, 15,
                        Map.of("ignoreNull", false),
                        isPk ? "主键列必须保持全局唯一" : "唯一率 100%，疑似业务唯一编码"));
            }

            // 非空推荐
            if (isPk || nullRate == 0.0) {
                recommendations.add(rec(recSeq++, colName + " 非空校验", colName, "NOT_NULL", "COLUMN", isPk ? "CRITICAL" : "WARN", 1.0, 10,
                        Map.of("allowWhitespace", false), "当前全表无空值，建议锁定非空约束"));
            } else if (nullRate < 0.05) {
                recommendations.add(rec(recSeq++, colName + " 非空校验(含容错)", colName, "NOT_NULL", "COLUMN", "WARN", 0.95, 8,
                        Map.of("allowWhitespace", false), String.format("当前空值率 %.2f%%，建议设 95%% 通过率基线", nullRate * 100)));
            }

            // 数值列区间 & 均值漂移推荐
            if (isNumeric && !isPk && st.get("min") != null && st.get("max") != null) {
                Double minV = DqRuleCompiler.asDouble(st.get("min"));
                Double maxV = DqRuleCompiler.asDouble(st.get("max"));
                if (minV != null && maxV != null) {
                    double span = Math.max(1.0, maxV - minV);
                    double recMin = minV >= 0 ? Math.max(0.0, round2(minV - span * 0.1)) : round2(minV - span * 0.1);
                    double recMax = round2(maxV + span * 0.1);
                    recommendations.add(rec(recSeq++, colName + " 值域区间校验", colName, "RANGE", "COLUMN", "WARN", 1.0, 12,
                            Map.of("min", recMin, "max", recMax, "inclusive", true),
                            String.format("历史极值 [%.2f, %.2f]，放宽 10%% 作为值域边界", minV, maxV)));
                    recommendations.add(rec(recSeq++, colName + " 均值 3σ 漂移监控", colName, "DRIFT_STAT_3SIGMA", "DRIFT", "INFO", 1.0, 8,
                            Map.of("targetMetric", "MEAN", "windowSize", 14, "sigmaK", 3.0, "minHistory", 5),
                            "追踪数值字段历史均值波动，防范业务分布静默偏移"));
                }
            }

            // 文本模式识别推荐
            if (isText && inferredPattern != null) {
                switch (inferredPattern) {
                    case "EMAIL" -> recommendations.add(rec(recSeq++, colName + " 邮箱格式校验", colName, "EMAIL", "COLUMN", "WARN", 1.0, 10,
                            Map.of("ignoreNull", nullRate > 0), "样本 ≥95% 符合标准电子邮箱格式"));
                    case "CN_PHONE" -> recommendations.add(rec(recSeq++, colName + " 手机号正则校验", colName, "REGEX", "COLUMN", "WARN", 1.0, 10,
                            Map.of("pattern", "^1[3-9]\\d{9}$", "ignoreNull", nullRate > 0), "样本 ≥95% 符合中国大陆手机号格式"));
                    case "ORDER_CODE" -> recommendations.add(rec(recSeq++, colName + " 单据编号正则校验", colName, "REGEX", "COLUMN", "WARN", 1.0, 10,
                            Map.of("pattern", "^[A-Z]{2,6}-\\d{4}-\\d{3,8}$", "ignoreNull", nullRate > 0), "样本 ≥95% 符合标准单据编号前缀格式"));
                    case "UUID" -> recommendations.add(rec(recSeq++, colName + " UUID 格式校验", colName, "REGEX", "COLUMN", "WARN", 1.0, 8,
                            Map.of("pattern", UUID_PAT.pattern(), "ignoreNull", nullRate > 0), "样本 ≥95% 符合 UUID 格式"));
                }
            }

            // 低基数枚举 & PSI 分布漂移推荐
            if (isText && distinctCnt >= 2 && distinctCnt <= 15 && sampleDistinct.size() <= 15 && (rowCount >= 4 && distinctRatio <= 0.6)) {
                recommendations.add(rec(recSeq++, colName + " 枚举值域校验", colName, "ENUM_SET", "COLUMN", "WARN", 1.0, 10,
                        Map.of("values", new ArrayList<>(sampleDistinct), "ignoreNull", nullRate > 0),
                        "低基数字段（" + distinctCnt + " 个离散枚举值），建议锁定合法值域"));
                recommendations.add(rec(recSeq++, colName + " 分类分布 PSI 漂移", colName, "DRIFT_CATEGORY_PSI", "DRIFT", "INFO", 1.0, 8,
                        Map.of("baselineRuns", 7, "warnPsi", 0.10, "criticalPsi", 0.25, "topK", 20),
                        "监控枚举占比结构突变（PSI 稳定性指标）"));
            }

            // 时间新鲜度推荐
            String lowerName = colName.toLowerCase(Locale.ROOT);
            if (isTime && (lowerName.contains("create") || lowerName.contains("update") || lowerName.contains("time") || lowerName.contains("date"))) {
                recommendations.add(rec(recSeq++, colName + " 数据新鲜度校验", colName, "FRESHNESS", "STAT", "WARN", 1.0, 10,
                        Map.of("maxLagMinutes", 1440), "时间字段建议监控最新写入延迟（24小时内）"));
            }
        }

        return Map.of(
                "datasourceId", datasourceId,
                "datasourceName", conn.name(),
                "dsType", conn.dsType(),
                "tableName", tableName,
                "pkColumn", pkColumn,
                "rowCount", rowCount,
                "columnCount", schema.size(),
                "columns", columnProfiles,
                "recommendations", recommendations
        );
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> applyRecommendations(Map<String, Object> body, Long userId) {
        Long dsId = Long.parseLong(body.get("datasourceId").toString());
        String tableName = String.valueOf(body.get("tableName")).trim();
        String pkColumn = String.valueOf(body.getOrDefault("pkColumn", "id")).trim();
        String planName = String.valueOf(body.getOrDefault("planName", tableName + " 智能画像质检方案")).trim();
        Long modelId = body.get("modelId") != null && !body.get("modelId").toString().isBlank()
                ? Long.parseLong(body.get("modelId").toString()) : null;
        double scoreThreshold = body.get("scoreThreshold") != null ? Double.parseDouble(body.get("scoreThreshold").toString()) : 95.0;

        List<Map<String, Object>> selected = (List<Map<String, Object>>) body.getOrDefault("recommendations", List.of());
        if (selected.isEmpty()) throw new BusinessException("请至少勾选一条推荐规则");

        List<Long> createdRuleIds = new ArrayList<>();
        List<Map<String, Object>> planItems = new ArrayList<>();

        for (Map<String, Object> rec : selected) {
            String rName = String.valueOf(rec.get("name"));
            String rType = String.valueOf(rec.get("ruleType")).toUpperCase(Locale.ROOT);
            String rLevel = rec.get("ruleLevel") != null ? rec.get("ruleLevel").toString() : DqRuleCatalog.inferRuleLevel(rType);
            String severity = rec.get("severity") != null ? rec.get("severity").toString() : "WARN";
            double mostly = rec.get("mostly") != null ? Double.parseDouble(rec.get("mostly").toString()) : 1.0;
            double alertTh = rec.get("alertThreshold") != null ? Double.parseDouble(rec.get("alertThreshold").toString()) : 5.0;
            Object cfg = rec.getOrDefault("config", Map.of());
            String desc = String.valueOf(rec.getOrDefault("reason", ""));

            Long ruleId = jdbc.queryForObject(
                    "INSERT INTO dq_rule (name, rule_type, rule_level, severity, mostly, config_json, alert_threshold, description, created_by) " +
                    "VALUES (?, ?, ?, ?, ?, CAST(? AS JSONB), ?, ?, ?) RETURNING id",
                    Long.class, rName, rType, rLevel, severity, mostly, toJson(cfg), alertTh, desc, userId);
            createdRuleIds.add(ruleId);

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("datasourceId", dsId);
            item.put("tableName", tableName);
            item.put("pkColumn", pkColumn);
            item.put("columnName", rec.getOrDefault("columnName", ""));
            item.put("ruleId", ruleId);
            item.put("weight", rec.get("weight") != null ? Double.parseDouble(rec.get("weight").toString()) : 10.0);
            planItems.add(item);
        }

        if (modelId == null) {
            List<Long> mIds = jdbc.queryForList("SELECT id FROM dq_model ORDER BY id ASC LIMIT 1", Long.class);
            if (!mIds.isEmpty()) modelId = mIds.get(0);
        }

        Long planId = jdbc.queryForObject(
                "INSERT INTO dq_plan (name, model_id, items_json, score_threshold, schedule_type, enabled, description, created_by) " +
                "VALUES (?, ?, CAST(? AS JSONB), ?, 'MANUAL', FALSE, ?, ?) RETURNING id",
                Long.class, planName, modelId, toJson(planItems), scoreThreshold, "由智能数据画像自动生成", userId);

        return Map.of(
                "planId", planId,
                "planName", planName,
                "createdRuleCount", createdRuleIds.size(),
                "ruleIds", createdRuleIds
        );
    }

    private Map<String, Object> rec(int seq, String name, String col, String ruleType, String level,
                                    String severity, double mostly, int weight, Map<String, Object> cfg, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", "rec_" + seq);
        m.put("name", name);
        m.put("columnName", col);
        m.put("ruleType", ruleType);
        m.put("ruleLevel", level);
        m.put("severity", severity);
        m.put("mostly", mostly);
        m.put("weight", weight);
        m.put("alertThreshold", 5.0);
        m.put("config", cfg);
        m.put("reason", reason);
        return m;
    }

    private String detectPattern(List<String> samples) {
        if (samples.size() < 2) return null;
        int n = samples.size();
        long emailCnt = samples.stream().filter(s -> EMAIL_PAT.matcher(s).matches()).count();
        if (emailCnt * 1.0 / n >= 0.90) return "EMAIL";
        long phoneCnt = samples.stream().filter(s -> CN_PHONE_PAT.matcher(s).matches()).count();
        if (phoneCnt * 1.0 / n >= 0.90) return "CN_PHONE";
        long orderCnt = samples.stream().filter(s -> ORDER_CODE_PAT.matcher(s).matches()).count();
        if (orderCnt * 1.0 / n >= 0.90) return "ORDER_CODE";
        long uuidCnt = samples.stream().filter(s -> UUID_PAT.matcher(s).matches()).count();
        if (uuidCnt * 1.0 / n >= 0.90) return "UUID";
        return null;
    }

    private static Object findIgnoreCase(Map<String, Object> row, String key) {
        if (row.containsKey(key)) return row.get(key);
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) return e.getValue();
        }
        return null;
    }

    private String toJson(Object o) {
        try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "{}"; }
    }

    private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
    private static double round4(double v) { return Math.round(v * 10000.0) / 10000.0; }
}
