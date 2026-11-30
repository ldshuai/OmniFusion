package com.datacollect.quality.engine;

import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.sql.*;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 关系型数据库两阶段 SQL 下推执行引擎（阶段 A 单趟全量聚合 + 阶段 B 限量异常采样）
 * 同时支持在 ETL DuckDB 会话中直接复用同一套规则编译器
 */
@Component
public class SqlPushdownEngine {
    private static final Logger log = LoggerFactory.getLogger(SqlPushdownEngine.class);
    private static final int DEFAULT_QUERY_TIMEOUT_SEC = 120;

    private final DataSourceService dataSourceService;

    public SqlPushdownEngine(DataSourceService dataSourceService) {
        this.dataSourceService = dataSourceService;
    }

    public record CheckItemSpec(
            int index,
            Long datasourceId,
            String tableName,
            String pkColumn,
            String columnName,
            Long ruleId,
            String ruleName,
            String ruleType,
            String ruleLevel,
            String severity,
            double mostly,
            double alertThreshold,
            double weight,
            Map<String, Object> config
    ) {}

    public record MetricSnapshot(
            Long datasourceId,
            String tableName,
            String columnName,
            Long ruleId,
            String metricName,
            Double metricValue,
            Map<String, Double> distSnapshot
    ) {}

    public record CheckItemOutcome(
            CheckItemSpec spec,
            long totalRows,
            long errorRows,
            int sampledErrorRows,
            double errorRate,
            double passRate,
            boolean passed,
            Object observedValue,
            String message,
            List<Map<String, Object>> sampledErrors,
            List<MetricSnapshot> metrics
    ) {}

    @FunctionalInterface
    public interface SqlRunner {
        List<Map<String, Object>> query(String sql);
    }

    @FunctionalInterface
    public interface DriftEvaluator {
        CheckItemOutcome evaluate(CheckItemSpec spec, long totalRows, DqSqlDialect dialect, String tableExpr, String scopeWhere, SqlRunner runner);
    }

    /**
     * 在关系型数据源上执行整套检查项
     */
    public List<CheckItemOutcome> executePlanItems(
            List<CheckItemSpec> specs,
            Map<String, Object> scopeJson,
            int sampleLimit,
            DriftEvaluator driftEvaluator) {

        int safeSample = Math.max(1, Math.min(sampleLimit <= 0 ? 200 : sampleLimit, 1000));
        // 按 (datasourceId, tableName) 分组，同表多规则单趟下推
        Map<String, List<CheckItemSpec>> groups = new LinkedHashMap<>();
        for (CheckItemSpec s : specs) {
            String key = s.datasourceId() + "::" + s.tableName();
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(s);
        }

        Map<Integer, CheckItemOutcome> outcomeByIndex = new HashMap<>();
        for (List<CheckItemSpec> group : groups.values()) {
            Long dsId = group.get(0).datasourceId();
            String tableName = group.get(0).tableName();
            DataSourceConfigDto.ConnInfo connInfo = dataSourceService.getConnInfo(dsId);
            DqSqlDialect dialect = DqSqlDialect.fromDsType(connInfo.dsType());
            String scopeWhere = DqRuleCompiler.buildScopeWhere(dialect, scopeJson);
            SqlRunner runner = sql -> executeJdbcQuery(dsId, sql);

            List<Map<String, Object>> schemaCols = null;
            boolean needSchema = group.stream().anyMatch(s -> DqRuleCompiler.isSchemaRule(s.ruleType()));
            if (needSchema) {
                schemaCols = dataSourceService.getTableSchema(dsId, tableName);
            }

            List<CheckItemOutcome> groupResults = executeTableGroup(
                    dialect, dsId, tableName, scopeWhere, safeSample, group, schemaCols, runner, driftEvaluator);
            for (CheckItemOutcome r : groupResults) {
                outcomeByIndex.put(r.spec().index(), r);
            }
        }

        List<CheckItemOutcome> ordered = new ArrayList<>();
        for (CheckItemSpec s : specs) {
            CheckItemOutcome r = outcomeByIndex.get(s.index());
            if (r != null) ordered.add(r);
        }
        return ordered;
    }

    /**
     * 在 ETL DuckDB 会话中复用下推引擎（供 quality_gate 算子调用）
     */
    public List<CheckItemOutcome> executeInDuckDb(
            Connection duckConn,
            String tableName,
            List<CheckItemSpec> specs,
            int sampleLimit) {

        int safeSample = Math.max(1, Math.min(sampleLimit <= 0 ? 200 : sampleLimit, 1000));
        SqlRunner runner = sql -> executeDuckQuery(duckConn, sql);
        List<Map<String, Object>> schemaCols = readDuckSchema(duckConn, tableName);
        return executeTableGroup(DqSqlDialect.DUCKDB, 0L, tableName, "", safeSample, specs, schemaCols, runner, null);
    }

    private List<CheckItemOutcome> executeTableGroup(
            DqSqlDialect dialect,
            Long dsId,
            String tableName,
            String scopeWhere,
            int sampleLimit,
            List<CheckItemSpec> group,
            List<Map<String, Object>> schemaCols,
            SqlRunner runner,
            DriftEvaluator driftEvaluator) {

        String tableExpr = dialect.quoteTable(tableName);
        String whereClause = (scopeWhere != null && !scopeWhere.isBlank()) ? " WHERE " + scopeWhere : "";

        // 1. 构造阶段 A 单趟聚合 SQL（总行数 + 所有行级违规数 + 所有单趟统计值）
        List<String> selectExprs = new ArrayList<>();
        selectExprs.add("COUNT(*) AS total_rows");

        Map<Integer, String> rowPredicates = new HashMap<>();
        for (CheckItemSpec s : group) {
            String rt = s.ruleType().toUpperCase(Locale.ROOT);
            if (DqRuleCompiler.isSinglePassRowRule(rt)) {
                String pred = DqRuleCompiler.buildViolationPredicate(dialect, rt, s.columnName(), s.config());
                rowPredicates.put(s.index(), pred);
                selectExprs.add("SUM(CASE WHEN " + pred + " THEN 1 ELSE 0 END) AS err_" + s.index());
            } else if ("STAT_MEAN_RANGE".equals(rt)) {
                String col = dialect.quoteIdent(s.columnName());
                selectExprs.add("AVG(" + dialect.castToDouble(col) + ") AS stat_" + s.index());
            } else if ("STAT_STDDEV_RANGE".equals(rt)) {
                String col = dialect.quoteIdent(s.columnName());
                selectExprs.add(dialect.stddevPop(col) + " AS stat_" + s.index());
            } else if ("STAT_DISTINCT_RATIO".equals(rt)) {
                String col = dialect.quoteIdent(s.columnName());
                selectExprs.add("COUNT(DISTINCT " + col + ") AS stat_" + s.index());
            } else if ("FRESHNESS".equals(rt)) {
                String col = dialect.quoteIdent(s.columnName());
                selectExprs.add("MAX(" + col + ") AS stat_" + s.index());
            }
        }

        String singlePassSql = "SELECT " + String.join(", ", selectExprs) + " FROM " + tableExpr + whereClause;
        List<Map<String, Object>> aggRows = runner.query(singlePassSql);
        Map<String, Object> agg = aggRows.isEmpty() ? Map.of() : normalizeKeysLower(aggRows.get(0));
        long totalRows = asLong(agg.get("total_rows"), 0L);

        List<CheckItemOutcome> outcomes = new ArrayList<>();
        for (CheckItemSpec s : group) {
            String rt = s.ruleType().toUpperCase(Locale.ROOT);
            try {
                if (DqRuleCompiler.isSinglePassRowRule(rt)) {
                    outcomes.add(buildSinglePassRowOutcome(s, dialect, dsId, tableName, tableExpr, scopeWhere, sampleLimit, totalRows, agg, rowPredicates.get(s.index()), runner));
                } else if (DqRuleCompiler.isSinglePassStatRule(rt)) {
                    outcomes.add(buildSinglePassStatOutcome(s, totalRows, agg));
                } else if ("STAT_QUANTILE_RANGE".equals(rt)) {
                    outcomes.add(executeQuantileRule(s, dialect, tableExpr, scopeWhere, totalRows, runner));
                } else if ("UNIQUE".equals(rt) || "COMPOUND_UNIQUE".equals(rt)) {
                    outcomes.add(executeUniqueRule(s, dialect, dsId, tableName, tableExpr, scopeWhere, sampleLimit, totalRows, runner));
                } else if ("REFERENTIAL".equals(rt)) {
                    outcomes.add(executeReferentialRule(s, dialect, dsId, tableName, tableExpr, scopeWhere, sampleLimit, totalRows, runner));
                } else if ("CUSTOM_SQL".equals(rt)) {
                    outcomes.add(executeCustomSqlRule(s, dialect, dsId, tableName, sampleLimit, totalRows, runner));
                } else if (DqRuleCompiler.isSchemaRule(rt)) {
                    outcomes.add(executeSchemaRule(s, totalRows, schemaCols == null ? List.of() : schemaCols));
                } else if (DqRuleCompiler.isDriftRule(rt) && driftEvaluator != null) {
                    outcomes.add(driftEvaluator.evaluate(s, totalRows, dialect, tableExpr, scopeWhere, runner));
                } else {
                    outcomes.add(new CheckItemOutcome(s, totalRows, 0, 0, 0.0, 100.0, true, null, "未识别或已跳过规则: " + rt, List.of(), List.of()));
                }
            } catch (Exception e) {
                log.warn("执行质量规则失败 [planItem={}, rule={}, type={}]: {}", s.index(), s.ruleName(), rt, e.getMessage());
                outcomes.add(new CheckItemOutcome(s, totalRows, totalRows, 0, 100.0, 0.0, false, null, "执行异常: " + e.getMessage(), List.of(), List.of()));
            }
        }
        return outcomes;
    }

    private CheckItemOutcome buildSinglePassRowOutcome(
            CheckItemSpec s, DqSqlDialect dialect, Long dsId, String tableName, String tableExpr,
            String scopeWhere, int sampleLimit, long totalRows, Map<String, Object> agg, String pred, SqlRunner runner) {

        long errCnt = asLong(agg.get("err_" + s.index()), 0L);
        double errRate = calcRate(errCnt, totalRows);
        double passRate = Math.max(0.0, round2(100.0 - errRate));
        boolean passed = (passRate / 100.0) >= s.mostly();

        List<Map<String, Object>> samples = List.of();
        if (errCnt > 0 && sampleLimit > 0) {
            String cond = (scopeWhere != null && !scopeWhere.isBlank()) ? "(" + scopeWhere + ") AND (" + pred + ")" : pred;
            String sampleSql = dialect.applyLimit("SELECT * FROM " + tableExpr + " WHERE " + cond, sampleLimit);
            samples = toErrorRecords(runner.query(sampleSql), dsId, tableName, s);
        }

        List<MetricSnapshot> metrics = new ArrayList<>();
        metrics.add(new MetricSnapshot(dsId, tableName, s.columnName(), s.ruleId(), "ERROR_RATE", errRate / 100.0, null));
        if ("NOT_NULL".equalsIgnoreCase(s.ruleType())) {
            metrics.add(new MetricSnapshot(dsId, tableName, s.columnName(), s.ruleId(), "NULL_RATIO", errRate / 100.0, null));
        }

        String msg = errCnt == 0 ? "全部通过" : String.format("检出 %d 条异常（错误率 %.2f%%），已采样 %d 条", errCnt, errRate, samples.size());
        return new CheckItemOutcome(s, totalRows, errCnt, samples.size(), errRate, passRate, passed, errCnt, msg, samples, metrics);
    }

    private CheckItemOutcome buildSinglePassStatOutcome(CheckItemSpec s, long totalRows, Map<String, Object> agg) {
        String rt = s.ruleType().toUpperCase(Locale.ROOT);
        Map<String, Object> cfg = s.config();
        List<MetricSnapshot> metrics = new ArrayList<>();

        return switch (rt) {
            case "ROW_COUNT" -> {
                Double minRows = DqRuleCompiler.asDouble(cfg.get("minRows"));
                Double maxRows = DqRuleCompiler.asDouble(cfg.get("maxRows"));
                boolean ok = (minRows == null || totalRows >= minRows) && (maxRows == null || totalRows <= maxRows);
                metrics.add(new MetricSnapshot(s.datasourceId(), s.tableName(), null, s.ruleId(), "ROW_COUNT", (double) totalRows, null));
                String msg = String.format("实测行数 %d（期望范围 [%s, %s]）", totalRows, fmtBound(minRows), fmtBound(maxRows));
                yield new CheckItemOutcome(s, totalRows, ok ? 0 : 1, 0, ok ? 0.0 : 100.0, ok ? 100.0 : 0.0, ok, totalRows, msg, List.of(), metrics);
            }
            case "STAT_MEAN_RANGE" -> {
                Double mean = DqRuleCompiler.asDouble(agg.get("stat_" + s.index()));
                Double min = DqRuleCompiler.asDouble(cfg.get("min"));
                Double max = DqRuleCompiler.asDouble(cfg.get("max"));
                boolean ok = mean != null && (min == null || mean >= min) && (max == null || mean <= max);
                if (mean != null) {
                    metrics.add(new MetricSnapshot(s.datasourceId(), s.tableName(), s.columnName(), s.ruleId(), "MEAN", round4(mean), null));
                }
                String msg = mean == null ? "字段均值为空（无有效数值）" : String.format("实测均值 %.4f（期望 [%s, %s]）", mean, fmtBound(min), fmtBound(max));
                yield new CheckItemOutcome(s, totalRows, ok ? 0 : 1, 0, ok ? 0.0 : 100.0, ok ? 100.0 : 0.0, ok, mean == null ? null : round4(mean), msg, List.of(), metrics);
            }
            case "STAT_STDDEV_RANGE" -> {
                Double std = DqRuleCompiler.asDouble(agg.get("stat_" + s.index()));
                Double min = DqRuleCompiler.asDouble(cfg.get("min"));
                Double max = DqRuleCompiler.asDouble(cfg.get("max"));
                boolean ok = std != null && (min == null || std >= min) && (max == null || std <= max);
                if (std != null) {
                    metrics.add(new MetricSnapshot(s.datasourceId(), s.tableName(), s.columnName(), s.ruleId(), "STDDEV", round4(std), null));
                }
                String msg = std == null ? "字段标准差为空" : String.format("实测标准差 %.4f（期望 [%s, %s]）", std, fmtBound(min), fmtBound(max));
                yield new CheckItemOutcome(s, totalRows, ok ? 0 : 1, 0, ok ? 0.0 : 100.0, ok ? 100.0 : 0.0, ok, std == null ? null : round4(std), msg, List.of(), metrics);
            }
            case "STAT_DISTINCT_RATIO" -> {
                long distinctCnt = asLong(agg.get("stat_" + s.index()), 0L);
                double ratio = totalRows == 0 ? 1.0 : round4((double) distinctCnt / totalRows);
                Double minR = DqRuleCompiler.asDouble(cfg.get("minRatio"));
                Double maxR = DqRuleCompiler.asDouble(cfg.get("maxRatio"));
                boolean ok = (minR == null || ratio >= minR) && (maxR == null || ratio <= maxR);
                metrics.add(new MetricSnapshot(s.datasourceId(), s.tableName(), s.columnName(), s.ruleId(), "DISTINCT_RATIO", ratio, null));
                String msg = String.format("唯一值占比 %.2f%%（%d / %d，期望 [%s, %s]）", ratio * 100, distinctCnt, totalRows, fmtBound(minR), fmtBound(maxR));
                yield new CheckItemOutcome(s, totalRows, ok ? 0 : 1, 0, ok ? 0.0 : 100.0, ok ? 100.0 : 0.0, ok, ratio, msg, List.of(), metrics);
            }
            case "FRESHNESS" -> {
                Object maxTimeObj = agg.get("stat_" + s.index());
                Double maxLagMin = DqRuleCompiler.asDouble(cfg.get("maxLagMinutes"));
                double limitMin = maxLagMin != null ? maxLagMin : 1440.0;
                Instant latest = parseInstant(maxTimeObj);
                if (latest == null) {
                    yield new CheckItemOutcome(s, totalRows, 1, 0, 100.0, 0.0, false, null, "无法获取最新时间戳（列为空或非时间类型）", List.of(), metrics);
                }
                long lagMinutes = Math.max(0, Duration.between(latest, Instant.now()).toMinutes());
                boolean ok = lagMinutes <= limitMin;
                metrics.add(new MetricSnapshot(s.datasourceId(), s.tableName(), s.columnName(), s.ruleId(), "FRESHNESS_LAG_MIN", (double) lagMinutes, null));
                String msg = String.format("最新记录时间 %s，距今延迟 %d 分钟（阈值 ≤ %.0f 分钟）", latest, lagMinutes, limitMin);
                yield new CheckItemOutcome(s, totalRows, ok ? 0 : 1, 0, ok ? 0.0 : 100.0, ok ? 100.0 : 0.0, ok, lagMinutes, msg, List.of(), metrics);
            }
            default -> new CheckItemOutcome(s, totalRows, 0, 0, 0.0, 100.0, true, null, "", List.of(), metrics);
        };
    }

    private CheckItemOutcome executeQuantileRule(
            CheckItemSpec s, DqSqlDialect dialect, String tableExpr, String scopeWhere, long totalRows, SqlRunner runner) {
        Map<String, Object> cfg = s.config();
        double q = DqRuleCompiler.asDouble(cfg.get("quantile")) != null ? DqRuleCompiler.asDouble(cfg.get("quantile")) : 0.5;
        q = Math.max(0.0, Math.min(1.0, q));
        String sql = dialect.buildQuantileQuery(tableExpr, dialect.quoteIdent(s.columnName()), q, scopeWhere);
        List<Map<String, Object>> rows = runner.query(sql);
        Double qVal = rows.isEmpty() ? null : DqRuleCompiler.asDouble(normalizeKeysLower(rows.get(0)).get("q_val"));
        Double min = DqRuleCompiler.asDouble(cfg.get("min"));
        Double max = DqRuleCompiler.asDouble(cfg.get("max"));
        boolean ok = qVal != null && (min == null || qVal >= min) && (max == null || qVal <= max);
        List<MetricSnapshot> metrics = qVal == null ? List.of()
                : List.of(new MetricSnapshot(s.datasourceId(), s.tableName(), s.columnName(), s.ruleId(), "QUANTILE_" + Math.round(q * 100), round4(qVal), null));
        String msg = qVal == null ? "分位数计算为空" : String.format("P%.0f 实测值 %.4f（期望 [%s, %s]）", q * 100, qVal, fmtBound(min), fmtBound(max));
        return new CheckItemOutcome(s, totalRows, ok ? 0 : 1, 0, ok ? 0.0 : 100.0, ok ? 100.0 : 0.0, ok, qVal == null ? null : round4(qVal), msg, List.of(), metrics);
    }

    private CheckItemOutcome executeUniqueRule(
            CheckItemSpec s, DqSqlDialect dialect, Long dsId, String tableName, String tableExpr,
            String scopeWhere, int sampleLimit, long totalRows, SqlRunner runner) {

        boolean compound = "COMPOUND_UNIQUE".equalsIgnoreCase(s.ruleType());
        boolean ignoreNull = DqRuleCompiler.asBool(s.config().get("ignoreNull"), false);
        List<String> cols = compound ? DqRuleCompiler.asStringList(s.config().get("columns")) : List.of(s.columnName());
        if (cols.isEmpty()) throw new BusinessException("唯一性规则未指定校验字段");

        String quotedCols = cols.stream().map(dialect::quoteIdent).collect(Collectors.joining(", "));
        String nullCheck = cols.stream().map(c -> dialect.quoteIdent(c) + " IS NULL").collect(Collectors.joining(" OR "));
        String where = (scopeWhere != null && !scopeWhere.isBlank()) ? " WHERE " + scopeWhere : "";
        String having = ignoreNull ? "HAVING COUNT(*) > 1" : "HAVING COUNT(*) > 1 OR " + nullCheck;

        String countSql = "SELECT COALESCE(SUM(dup_cnt), 0) AS err_rows FROM (" +
                "SELECT " + quotedCols + ", COUNT(*) AS dup_cnt FROM " + tableExpr + where +
                " GROUP BY " + quotedCols + " " + having + ") dq_dup";
        List<Map<String, Object>> cntRows = runner.query(countSql);
        long errCnt = cntRows.isEmpty() ? 0L : asLong(normalizeKeysLower(cntRows.get(0)).get("err_rows"), 0L);

        double errRate = calcRate(errCnt, totalRows);
        double passRate = Math.max(0.0, round2(100.0 - errRate));
        boolean passed = (passRate / 100.0) >= s.mostly();

        List<Map<String, Object>> samples = List.of();
        if (errCnt > 0 && sampleLimit > 0) {
            String joinCond = cols.stream()
                    .map(c -> "((t." + dialect.quoteIdent(c) + " = d." + dialect.quoteIdent(c) + ") OR (t." + dialect.quoteIdent(c) + " IS NULL AND d." + dialect.quoteIdent(c) + " IS NULL))")
                    .collect(Collectors.joining(" AND "));
            String tWhere = (scopeWhere != null && !scopeWhere.isBlank()) ? " WHERE " + scopeWhere : "";
            String sampleSql = dialect.applyLimit(
                    "SELECT t.* FROM " + tableExpr + " t JOIN (" +
                            "SELECT " + quotedCols + " FROM " + tableExpr + where +
                            " GROUP BY " + quotedCols + " " + having +
                            ") d ON " + joinCond + tWhere,
                    sampleLimit);
            samples = toErrorRecords(runner.query(sampleSql), dsId, tableName, s);
        }

        String msg = errCnt == 0 ? "全局唯一校验通过" : String.format("检出 %d 行重复/空值记录（错误率 %.2f%%），已采样 %d 条", errCnt, errRate, samples.size());
        return new CheckItemOutcome(s, totalRows, errCnt, samples.size(), errRate, passRate, passed, errCnt, msg, samples,
                List.of(new MetricSnapshot(dsId, tableName, compound ? String.join(",", cols) : s.columnName(), s.ruleId(), "ERROR_RATE", errRate / 100.0, null)));
    }

    private CheckItemOutcome executeReferentialRule(
            CheckItemSpec s, DqSqlDialect dialect, Long dsId, String tableName, String tableExpr,
            String scopeWhere, int sampleLimit, long totalRows, SqlRunner runner) {

        String refTable = dialect.quoteTable(String.valueOf(s.config().get("refTable")));
        String refCol = dialect.quoteIdent(String.valueOf(s.config().getOrDefault("refColumn", "id")));
        String srcCol = dialect.quoteIdent(s.columnName());
        boolean ignoreNull = DqRuleCompiler.asBool(s.config().get("ignoreNull"), false);

        String orphanPred = ignoreNull
                ? "(src." + srcCol + " IS NOT NULL AND NOT EXISTS (SELECT 1 FROM " + refTable + " ref WHERE ref." + refCol + " = src." + srcCol + "))"
                : "(src." + srcCol + " IS NULL OR NOT EXISTS (SELECT 1 FROM " + refTable + " ref WHERE ref." + refCol + " = src." + srcCol + "))";
        String cond = (scopeWhere != null && !scopeWhere.isBlank()) ? "(" + scopeWhere + ") AND " + orphanPred : orphanPred;

        String countSql = "SELECT COUNT(*) AS err_rows FROM " + tableExpr + " src WHERE " + cond;
        List<Map<String, Object>> cntRows = runner.query(countSql);
        long errCnt = cntRows.isEmpty() ? 0L : asLong(normalizeKeysLower(cntRows.get(0)).get("err_rows"), 0L);
        double errRate = calcRate(errCnt, totalRows);
        double passRate = Math.max(0.0, round2(100.0 - errRate));
        boolean passed = (passRate / 100.0) >= s.mostly();

        List<Map<String, Object>> samples = List.of();
        if (errCnt > 0 && sampleLimit > 0) {
            String sampleSql = dialect.applyLimit("SELECT src.* FROM " + tableExpr + " src WHERE " + cond, sampleLimit);
            samples = toErrorRecords(runner.query(sampleSql), dsId, tableName, s);
        }

        String msg = errCnt == 0 ? "外键参照完整" : String.format("检出 %d 条孤立外键记录（错误率 %.2f%%）", errCnt, errRate);
        return new CheckItemOutcome(s, totalRows, errCnt, samples.size(), errRate, passRate, passed, errCnt, msg, samples, List.of());
    }

    private CheckItemOutcome executeCustomSqlRule(
            CheckItemSpec s, DqSqlDialect dialect, Long dsId, String tableName, int sampleLimit, long totalRows, SqlRunner runner) {

        String rawSql = String.valueOf(s.config().getOrDefault("sql", ""));
        String resolvedSql = rawSql.replace("${table}", dialect.quoteTable(tableName));
        String safeSql = SqlSafetyChecker.validateReadOnlySelect(resolvedSql);
        String mode = String.valueOf(s.config().getOrDefault("mode", "ERROR_ROWS")).toUpperCase(Locale.ROOT);

        if ("METRIC_RANGE".equals(mode)) {
            List<Map<String, Object>> rows = runner.query(dialect.applyLimit(safeSql, 1));
            Double metricVal = null;
            if (!rows.isEmpty() && !rows.get(0).isEmpty()) {
                metricVal = DqRuleCompiler.asDouble(rows.get(0).values().iterator().next());
            }
            Double min = DqRuleCompiler.asDouble(s.config().get("min"));
            Double max = DqRuleCompiler.asDouble(s.config().get("max"));
            boolean ok = metricVal != null && (min == null || metricVal >= min) && (max == null || metricVal <= max);
            String msg = metricVal == null ? "自定义 SQL 未返回有效数值" : String.format("自定义指标实测值 %.4f（期望 [%s, %s]）", metricVal, fmtBound(min), fmtBound(max));
            return new CheckItemOutcome(s, totalRows, ok ? 0 : 1, 0, ok ? 0.0 : 100.0, ok ? 100.0 : 0.0, ok, metricVal, msg, List.of(), List.of());
        } else {
            String countSql = "SELECT COUNT(*) AS err_rows FROM (" + safeSql + ") dq_custom";
            List<Map<String, Object>> cntRows = runner.query(countSql);
            long errCnt = cntRows.isEmpty() ? 0L : asLong(normalizeKeysLower(cntRows.get(0)).get("err_rows"), 0L);
            double errRate = calcRate(errCnt, totalRows);
            double passRate = Math.max(0.0, round2(100.0 - errRate));
            boolean passed = (passRate / 100.0) >= s.mostly();

            List<Map<String, Object>> samples = List.of();
            if (errCnt > 0 && sampleLimit > 0) {
                samples = toErrorRecords(runner.query(dialect.applyLimit(safeSql, sampleLimit)), dsId, tableName, s);
            }
            String msg = errCnt == 0 ? "自定义 SQL 校验通过" : String.format("自定义 SQL 返回 %d 条异常行（错误率 %.2f%%）", errCnt, errRate);
            return new CheckItemOutcome(s, totalRows, errCnt, samples.size(), errRate, passRate, passed, errCnt, msg, samples, List.of());
        }
    }

    private CheckItemOutcome executeSchemaRule(CheckItemSpec s, long totalRows, List<Map<String, Object>> schemaCols) {
        String rt = s.ruleType().toUpperCase(Locale.ROOT);
        Map<String, String> actualMap = new LinkedHashMap<>();
        for (Map<String, Object> c : schemaCols) {
            if (c.get("name") != null) {
                actualMap.put(c.get("name").toString().toLowerCase(Locale.ROOT), String.valueOf(c.getOrDefault("type", "")));
            }
        }

        if ("SCHEMA_COLUMNS".equals(rt)) {
            String mode = String.valueOf(s.config().getOrDefault("mode", "CONTAINS")).toUpperCase(Locale.ROOT);
            List<String> expected = DqRuleCompiler.asStringList(s.config().get("columns"));
            List<String> missing = expected.stream().filter(c -> !actualMap.containsKey(c.toLowerCase(Locale.ROOT))).toList();
            List<String> extra = "EXACT".equals(mode)
                    ? actualMap.keySet().stream().filter(a -> expected.stream().noneMatch(e -> e.equalsIgnoreCase(a))).toList()
                    : List.of();
            boolean ok = missing.isEmpty() && extra.isEmpty();
            String msg = ok
                    ? String.format("Schema 校验通过（共 %d 列）", actualMap.size())
                    : String.format("Schema 漂移：缺失列 %s，多余列 %s", missing, extra);
            return new CheckItemOutcome(s, totalRows, ok ? 0 : 1, 0, ok ? 0.0 : 100.0, ok ? 100.0 : 0.0, ok, actualMap.size(), msg, List.of(), List.of());
        } else {
            String expectedType = String.valueOf(s.config().getOrDefault("expectedType", "VARCHAR"));
            String actualType = actualMap.get(s.columnName() == null ? "" : s.columnName().toLowerCase(Locale.ROOT));
            boolean ok = actualType != null && DqRuleCompiler.matchesPhysicalType(actualType, expectedType);
            String msg = actualType == null
                    ? "字段不存在: " + s.columnName()
                    : String.format("字段物理类型 %s（期望 %s）", actualType, expectedType);
            return new CheckItemOutcome(s, totalRows, ok ? 0 : 1, 0, ok ? 0.0 : 100.0, ok ? 100.0 : 0.0, ok, actualType, msg, List.of(), List.of());
        }
    }

    private List<Map<String, Object>> toErrorRecords(List<Map<String, Object>> rows, Long dsId, String tableName, CheckItemSpec s) {
        List<Map<String, Object>> list = new ArrayList<>();
        String pkCol = (s.pkColumn() == null || s.pkColumn().isBlank()) ? "id" : s.pkColumn();
        String colName = s.columnName();
        for (Map<String, Object> row : rows) {
            Object pkVal = findIgnoreCase(row, pkCol);
            Object badVal = (colName != null && !colName.isBlank()) ? findIgnoreCase(row, colName) : null;
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("datasourceId", dsId);
            rec.put("tableName", tableName);
            rec.put("pkColumn", pkCol);
            rec.put("pkValue", pkVal != null ? pkVal.toString() : "");
            rec.put("ruleId", s.ruleId());
            rec.put("columnName", colName != null ? colName : "");
            rec.put("badValue", badVal != null ? badVal.toString() : "NULL");
            rec.put("rowSnapshot", row);
            list.add(rec);
        }
        return list;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> executeJdbcQuery(Long dsId, String sql) {
        Map<String, Object> res = dataSourceService.executeQueryWithTimeout(dsId, sql, DEFAULT_QUERY_TIMEOUT_SEC);
        return (List<Map<String, Object>>) res.getOrDefault("rows", List.of());
    }

    private List<Map<String, Object>> executeDuckQuery(Connection duck, String sql) {
        try (Statement st = duck.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData();
            int c = md.getColumnCount();
            List<Map<String, Object>> rows = new ArrayList<>();
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                for (int i = 1; i <= c; i++) row.put(md.getColumnLabel(i), rs.getObject(i));
                rows.add(row);
            }
            return rows;
        } catch (SQLException e) {
            throw new BusinessException("DuckDB 质量门禁 SQL 执行失败: " + e.getMessage());
        }
    }

    private List<Map<String, Object>> readDuckSchema(Connection duck, String tableName) {
        List<Map<String, Object>> cols = new ArrayList<>();
        try (Statement st = duck.createStatement(); ResultSet rs = st.executeQuery("DESCRIBE " + DqSqlDialect.DUCKDB.quoteTable(tableName))) {
            while (rs.next()) {
                cols.add(Map.of("name", rs.getString(1), "type", rs.getString(2)));
            }
        } catch (Exception ignored) {
        }
        return cols;
    }

    private static Map<String, Object> normalizeKeysLower(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey() != null) out.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
        }
        return out;
    }

    private static Object findIgnoreCase(Map<String, Object> row, String key) {
        if (row.containsKey(key)) return row.get(key);
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) return e.getValue();
        }
        return null;
    }

    private static long asLong(Object o, long def) {
        if (o == null) return def;
        if (o instanceof Number n) return n.longValue();
        try { return Long.parseLong(o.toString().trim()); } catch (Exception e) { return def; }
    }

    private static double calcRate(long err, long total) {
        if (total <= 0) return 0.0;
        return Math.min(100.0, Math.round(err * 10000.0 / total) / 100.0);
    }

    private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
    private static double round4(double v) { return Math.round(v * 10000.0) / 10000.0; }
    private static String fmtBound(Double d) { return d == null ? "∞" : String.valueOf(d); }

    private static Instant parseInstant(Object o) {
        if (o == null) return null;
        if (o instanceof Instant inst) return inst;
        if (o instanceof Timestamp ts) return ts.toInstant();
        if (o instanceof java.util.Date d) return d.toInstant();
        if (o instanceof LocalDateTime ldt) return ldt.atZone(ZoneId.systemDefault()).toInstant();
        try {
            return Instant.parse(o.toString().trim());
        } catch (Exception e) {
            try {
                String s = o.toString().trim().replace(" ", "T");
                if (s.length() == 10) s += "T00:00:00";
                return LocalDateTime.parse(s.substring(0, Math.min(19, s.length()))).atZone(ZoneId.systemDefault()).toInstant();
            } catch (Exception ignored) {
                return null;
            }
        }
    }
}
