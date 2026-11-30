package com.datacollect.quality.engine;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * 阶段二：历史指标基线与 3 类时序漂移断言引擎（DRIFT_ROW_COUNT / DRIFT_STAT_3SIGMA / DRIFT_CATEGORY_PSI）
 */
@Component
public class DriftBaselineEngine implements SqlPushdownEngine.DriftEvaluator {
    private static final double PSI_EPS = 1e-4;

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public DriftBaselineEngine(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    @Override
    public SqlPushdownEngine.CheckItemOutcome evaluate(
            SqlPushdownEngine.CheckItemSpec s,
            long totalRows,
            DqSqlDialect dialect,
            String tableExpr,
            String scopeWhere,
            SqlPushdownEngine.SqlRunner runner) {

        String rt = s.ruleType().toUpperCase(Locale.ROOT);
        return switch (rt) {
            case "DRIFT_ROW_COUNT" -> evaluateRowCountDrift(s, totalRows);
            case "DRIFT_STAT_3SIGMA" -> evaluateStat3Sigma(s, totalRows, dialect, tableExpr, scopeWhere, runner);
            case "DRIFT_CATEGORY_PSI" -> evaluateCategoryPsi(s, totalRows, dialect, tableExpr, scopeWhere, runner);
            default -> new SqlPushdownEngine.CheckItemOutcome(s, totalRows, 0, 0, 0.0, 100.0, true, null, "未识别漂移规则", List.of(), List.of());
        };
    }

    private SqlPushdownEngine.CheckItemOutcome evaluateRowCountDrift(SqlPushdownEngine.CheckItemSpec s, long totalRows) {
        Map<String, Object> cfg = s.config();
        String mode = String.valueOf(cfg.getOrDefault("baselineMode", "AVG_7")).toUpperCase(Locale.ROOT);
        double maxDrop = DqRuleCompiler.asDouble(cfg.get("maxDropPct")) != null ? DqRuleCompiler.asDouble(cfg.get("maxDropPct")) : 0.30;
        double maxSurge = DqRuleCompiler.asDouble(cfg.get("maxSurgePct")) != null ? DqRuleCompiler.asDouble(cfg.get("maxSurgePct")) : 1.0;

        int limit = "PREV".equals(mode) ? 1 : 7;
        List<Double> history = fetchMetricHistory(s.datasourceId(), s.tableName(), null, "ROW_COUNT", limit);
        SqlPushdownEngine.MetricSnapshot snap = new SqlPushdownEngine.MetricSnapshot(
                s.datasourceId(), s.tableName(), null, s.ruleId(), "ROW_COUNT", (double) totalRows, null);

        if (history.isEmpty()) {
            return new SqlPushdownEngine.CheckItemOutcome(
                    s, totalRows, 0, 0, 0.0, 100.0, true, totalRows,
                    String.format("[学习期] 已记录首次行数基线：%d 行", totalRows), List.of(), List.of(snap));
        }

        double base = history.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
        if (base <= 0) {
            return new SqlPushdownEngine.CheckItemOutcome(
                    s, totalRows, 0, 0, 0.0, 100.0, true, totalRows,
                    String.format("历史基线为 0，当前 %d 行", totalRows), List.of(), List.of(snap));
        }

        double delta = (totalRows - base) / base;
        boolean ok = delta >= -maxDrop && delta <= maxSurge;
        String msg = String.format("当前 %d 行 vs 基线 %.1f 行（波动 %+.1f%%，允许 [-%.0f%%, +%.0f%%]）",
                totalRows, base, delta * 100.0, maxDrop * 100.0, maxSurge * 100.0);
        return new SqlPushdownEngine.CheckItemOutcome(
                s, totalRows, ok ? 0 : 1, 0, ok ? 0.0 : 100.0, ok ? 100.0 : 0.0, ok, round4(delta), msg, List.of(), List.of(snap));
    }

    private SqlPushdownEngine.CheckItemOutcome evaluateStat3Sigma(
            SqlPushdownEngine.CheckItemSpec s,
            long totalRows,
            DqSqlDialect dialect,
            String tableExpr,
            String scopeWhere,
            SqlPushdownEngine.SqlRunner runner) {

        Map<String, Object> cfg = s.config();
        String metric = String.valueOf(cfg.getOrDefault("targetMetric", "MEAN")).toUpperCase(Locale.ROOT);
        int windowSize = DqRuleCompiler.asInt(cfg.get("windowSize")) != null ? DqRuleCompiler.asInt(cfg.get("windowSize")) : 14;
        double sigmaK = DqRuleCompiler.asDouble(cfg.get("sigmaK")) != null ? DqRuleCompiler.asDouble(cfg.get("sigmaK")) : 3.0;
        int minHistory = DqRuleCompiler.asInt(cfg.get("minHistory")) != null ? DqRuleCompiler.asInt(cfg.get("minHistory")) : 5;

        String col = dialect.quoteIdent(s.columnName());
        String where = (scopeWhere != null && !scopeWhere.isBlank()) ? " WHERE " + scopeWhere : "";
        String metricExpr = switch (metric) {
            case "NULL_RATIO" -> "SUM(CASE WHEN " + col + " IS NULL THEN 1 ELSE 0 END) * 1.0 / NULLIF(COUNT(*), 0)";
            case "STDDEV" -> dialect.stddevPop(col);
            case "DISTINCT_RATIO" -> "COUNT(DISTINCT " + col + ") * 1.0 / NULLIF(COUNT(*), 0)";
            default -> "AVG(" + dialect.castToDouble(col) + ")";
        };

        List<Map<String, Object>> rows = runner.query("SELECT " + metricExpr + " AS m_val FROM " + tableExpr + where);
        Double currentVal = rows.isEmpty() ? null : DqRuleCompiler.asDouble(rows.get(0).values().iterator().next());
        if (currentVal == null) {
            return new SqlPushdownEngine.CheckItemOutcome(
                    s, totalRows, 0, 0, 0.0, 100.0, true, null, "当前指标值为空，跳过 3σ 检测", List.of(), List.of());
        }

        double curRounded = round4(currentVal);
        SqlPushdownEngine.MetricSnapshot snap = new SqlPushdownEngine.MetricSnapshot(
                s.datasourceId(), s.tableName(), s.columnName(), s.ruleId(), metric, curRounded, null);

        List<Double> history = fetchMetricHistory(s.datasourceId(), s.tableName(), s.columnName(), metric, Math.max(2, windowSize));
        if (history.size() < minHistory) {
            return new SqlPushdownEngine.CheckItemOutcome(
                    s, totalRows, 0, 0, 0.0, 100.0, true, curRounded,
                    String.format("[学习期 %d/%d] 当前 %s = %.4f", history.size() + 1, minHistory, metric, curRounded),
                    List.of(), List.of(snap));
        }

        double mu = history.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
        double variance = history.stream().mapToDouble(v -> (v - mu) * (v - mu)).average().orElse(0.0);
        double sigma = Math.sqrt(variance);

        boolean ok;
        String msg;
        if (sigma < 1e-9) {
            ok = Math.abs(curRounded - mu) <= Math.max(1e-4, Math.abs(mu) * 0.05);
            msg = String.format("%s 实测 %.4f（历史恒定均值 %.4f）", metric, curRounded, mu);
        } else {
            double lower = mu - sigmaK * sigma;
            double upper = mu + sigmaK * sigma;
            ok = curRounded >= lower && curRounded <= upper;
            msg = String.format("%s 实测 %.4f（%.1fσ 正常区间 [%.4f, %.4f]，基线均值 %.4f）",
                    metric, curRounded, sigmaK, lower, upper, mu);
        }

        return new SqlPushdownEngine.CheckItemOutcome(
                s, totalRows, ok ? 0 : 1, 0, ok ? 0.0 : 100.0, ok ? 100.0 : 0.0, ok, curRounded, msg, List.of(), List.of(snap));
    }

    private SqlPushdownEngine.CheckItemOutcome evaluateCategoryPsi(
            SqlPushdownEngine.CheckItemSpec s,
            long totalRows,
            DqSqlDialect dialect,
            String tableExpr,
            String scopeWhere,
            SqlPushdownEngine.SqlRunner runner) {

        Map<String, Object> cfg = s.config();
        int baselineRuns = DqRuleCompiler.asInt(cfg.get("baselineRuns")) != null ? DqRuleCompiler.asInt(cfg.get("baselineRuns")) : 7;
        double warnPsi = DqRuleCompiler.asDouble(cfg.get("warnPsi")) != null ? DqRuleCompiler.asDouble(cfg.get("warnPsi")) : 0.10;
        double criticalPsi = DqRuleCompiler.asDouble(cfg.get("criticalPsi")) != null ? DqRuleCompiler.asDouble(cfg.get("criticalPsi")) : 0.25;
        int topK = DqRuleCompiler.asInt(cfg.get("topK")) != null ? DqRuleCompiler.asInt(cfg.get("topK")) : 20;

        String col = dialect.quoteIdent(s.columnName());
        String where = (scopeWhere != null && !scopeWhere.isBlank()) ? " WHERE " + scopeWhere : "";
        String distSql = dialect.applyLimit(
                "SELECT COALESCE(" + dialect.castToVarchar(col) + ", '__NULL__') AS cat_val, COUNT(*) AS cnt " +
                "FROM " + tableExpr + where + " GROUP BY " + col + " ORDER BY cnt DESC",
                Math.max(5, Math.min(topK, 50)));

        List<Map<String, Object>> rows = runner.query(distSql);
        Map<String, Double> currentDist = new LinkedHashMap<>();
        double denom = Math.max(1.0, (double) totalRows);
        for (Map<String, Object> r : rows) {
            Iterator<Object> it = r.values().iterator();
            if (!it.hasNext()) continue;
            String k = String.valueOf(it.next());
            double cnt = it.hasNext() && it.next() instanceof Number n ? n.doubleValue() : 0.0;
            currentDist.put(k, round4(cnt / denom));
        }

        SqlPushdownEngine.MetricSnapshot snap = new SqlPushdownEngine.MetricSnapshot(
                s.datasourceId(), s.tableName(), s.columnName(), s.ruleId(), "CATEGORY_DIST", (double) currentDist.size(), currentDist);

        List<Map<String, Double>> histDists = fetchDistHistory(s.datasourceId(), s.tableName(), s.columnName(), Math.max(1, baselineRuns));
        if (histDists.isEmpty()) {
            return new SqlPushdownEngine.CheckItemOutcome(
                    s, totalRows, 0, 0, 0.0, 100.0, true, 0.0,
                    String.format("[学习期] 已记录分类分布基线（共 %d 个分类）", currentDist.size()), List.of(), List.of(snap));
        }

        // 计算历史平均期望占比 E_i
        Set<String> allKeys = new LinkedHashSet<>(currentDist.keySet());
        for (Map<String, Double> h : histDists) allKeys.addAll(h.keySet());

        double psi = 0.0;
        for (String key : allKeys) {
            double actual = Math.max(PSI_EPS, currentDist.getOrDefault(key, 0.0));
            double sumHist = 0.0;
            for (Map<String, Double> h : histDists) sumHist += h.getOrDefault(key, 0.0);
            double expected = Math.max(PSI_EPS, sumHist / histDists.size());
            psi += (actual - expected) * Math.log(actual / expected);
        }
        psi = round4(Math.max(0.0, psi));

        boolean ok = psi < warnPsi;
        String levelText = psi >= criticalPsi ? "严重漂移" : (psi >= warnPsi ? "轻度偏移" : "分布稳定");
        double score = psi >= criticalPsi ? 0.0 : (psi >= warnPsi ? 60.0 : 100.0);
        String msg = String.format("分类分布 PSI = %.4f（%s，警戒阈值 %.2f / 严重阈值 %.2f）", psi, levelText, warnPsi, criticalPsi);

        return new SqlPushdownEngine.CheckItemOutcome(
                s, totalRows, ok ? 0 : 1, 0, ok ? 0.0 : round2(100.0 - score), score, ok, psi, msg, List.of(), List.of(snap));
    }

    private List<Double> fetchMetricHistory(Long dsId, String tableName, String colName, String metricName, int limit) {
        if (colName == null || colName.isBlank()) {
            return jdbc.queryForList(
                    "SELECT metric_value FROM dq_metric_history " +
                    "WHERE datasource_id = ? AND table_name = ? AND column_name IS NULL AND metric_name = ? AND metric_value IS NOT NULL " +
                    "ORDER BY recorded_at DESC LIMIT ?",
                    Double.class, dsId, tableName, metricName, limit);
        }
        return jdbc.queryForList(
                "SELECT metric_value FROM dq_metric_history " +
                "WHERE datasource_id = ? AND table_name = ? AND column_name = ? AND metric_name = ? AND metric_value IS NOT NULL " +
                "ORDER BY recorded_at DESC LIMIT ?",
                Double.class, dsId, tableName, colName, metricName, limit);
    }

    private List<Map<String, Double>> fetchDistHistory(Long dsId, String tableName, String colName, int limit) {
        List<String> jsons = jdbc.queryForList(
                "SELECT dist_snapshot_json::text FROM dq_metric_history " +
                "WHERE datasource_id = ? AND table_name = ? AND column_name = ? AND metric_name = 'CATEGORY_DIST' AND dist_snapshot_json IS NOT NULL " +
                "ORDER BY recorded_at DESC LIMIT ?",
                String.class, dsId, tableName, colName, limit);
        List<Map<String, Double>> res = new ArrayList<>();
        for (String j : jsons) {
            try {
                res.add(objectMapper.readValue(j, new TypeReference<>() {}));
            } catch (Exception ignored) {
            }
        }
        return res;
    }

    private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
    private static double round4(double v) { return Math.round(v * 10000.0) / 10000.0; }
}
