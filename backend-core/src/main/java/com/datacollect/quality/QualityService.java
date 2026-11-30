package com.datacollect.quality;

import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.message.MessageService;
import com.datacollect.quality.engine.*;
import com.datacollect.realtime.DynamicTableWriter;
import com.datacollect.scheduler.TaskSchedulerService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.*;

@Service
@Order(70)
public class QualityService implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final DataSourceService dataSourceService;
    private final DynamicTableWriter dynamicTableWriter;
    private final MessageService messageService;
    private final TaskSchedulerService schedulerService;
    private final SqlPushdownEngine pushdownEngine;
    private final DriftBaselineEngine driftEngine;
    private final DqAlertDispatcher alertDispatcher;

    public QualityService(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            DataSourceService dataSourceService,
            DynamicTableWriter dynamicTableWriter,
            MessageService messageService,
            TaskSchedulerService schedulerService,
            SqlPushdownEngine pushdownEngine,
            DriftBaselineEngine driftEngine,
            DqAlertDispatcher alertDispatcher) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.dataSourceService = dataSourceService;
        this.dynamicTableWriter = dynamicTableWriter;
        this.messageService = messageService;
        this.schedulerService = schedulerService;
        this.pushdownEngine = pushdownEngine;
        this.driftEngine = driftEngine;
        this.alertDispatcher = alertDispatcher;
    }

    @Override
    public void run(ApplicationArguments args) {
        Integer mCnt = jdbc.queryForObject("SELECT COUNT(*) FROM dq_model", Integer.class);
        if (mCnt == null || mCnt == 0) {
            List<Long> dsIds = jdbc.queryForList("SELECT id FROM ds_datasource ORDER BY id ASC LIMIT 1", Long.class);
            long dsId = dsIds.isEmpty() ? 1L : dsIds.get(0);
            Long modelId = jdbc.queryForObject(
                    "INSERT INTO dq_model (name, output_datasource_id, output_table, description, created_by) " +
                    "VALUES ('核心交易数据质量模型', ?, 'dq_quality_result_export', '输出质检结果汇总至指定数据源表', 1) RETURNING id",
                    Long.class, dsId);

            Long r1 = jdbc.queryForObject(
                    "INSERT INTO dq_rule (name, rule_type, rule_level, severity, mostly, config_json, alert_threshold, description, created_by) " +
                    "VALUES ('字段非空检查', 'NOT_NULL', 'COLUMN', 'CRITICAL', 1.0, '{\"allowWhitespace\":false}'::jsonb, 5.0, '核心联系字段不可为空', 1) RETURNING id",
                    Long.class);
            Long r2 = jdbc.queryForObject(
                    "INSERT INTO dq_rule (name, rule_type, rule_level, severity, mostly, config_json, alert_threshold, description, created_by) " +
                    "VALUES ('订单金额值域检查', 'RANGE', 'COLUMN', 'WARN', 1.0, '{\"min\":0,\"max\":100000,\"inclusive\":true}'::jsonb, 5.0, '单笔订单金额应在 [0, 100000] 范围内', 1) RETURNING id",
                    Long.class);
            Long r3 = jdbc.queryForObject(
                    "INSERT INTO dq_rule (name, rule_type, rule_level, severity, mostly, config_json, alert_threshold, description, created_by) " +
                    "VALUES ('订单编号正则检查', 'REGEX', 'COLUMN', 'WARN', 1.0, '{\"pattern\":\"^ORD-\\\\d{4}-\\\\d{4}$\"}'::jsonb, 5.0, '订单号遵循 ORD-YYYY-NNNN 编码规范', 1) RETURNING id",
                    Long.class);
            Long r4 = jdbc.queryForObject(
                    "INSERT INTO dq_rule (name, rule_type, rule_level, severity, mostly, config_json, alert_threshold, description, created_by) " +
                    "VALUES ('订单状态枚举检查', 'ENUM_SET', 'COLUMN', 'WARN', 1.0, '{\"values\":[\"PAID\",\"UNPAID\",\"CANCELLED\",\"REFUNDED\"]}'::jsonb, 2.0, '订单状态限定于标准业务枚举', 1) RETURNING id",
                    Long.class);
            jdbc.update(
                    "INSERT INTO dq_rule (name, rule_type, rule_level, severity, mostly, config_json, alert_threshold, description, created_by) " +
                    "VALUES ('邮箱格式校验', 'EMAIL', 'COLUMN', 'WARN', 1.0, '{}'::jsonb, 5.0, '标准电子邮箱格式校验', 1)");
            jdbc.update(
                    "INSERT INTO dq_rule (name, rule_type, rule_level, severity, mostly, config_json, alert_threshold, description, created_by) " +
                    "VALUES ('订单表行数波动监控', 'DRIFT_ROW_COUNT', 'DRIFT', 'WARN', 1.0, '{\"baselineMode\":\"AVG_7\",\"maxDropPct\":0.30,\"maxSurgePct\":1.0}'::jsonb, 5.0, '对比历史基线监控行数骤降与暴涨', 1)");

            if (modelId != null && r1 != null && r2 != null && r3 != null && r4 != null) {
                String itemsJson = """
                        [
                          {"datasourceId": %d, "tableName": "demo_orders", "pkColumn": "id", "columnName": "phone", "ruleId": %d, "weight": 30},
                          {"datasourceId": %d, "tableName": "demo_orders", "pkColumn": "id", "columnName": "amount", "ruleId": %d, "weight": 30},
                          {"datasourceId": %d, "tableName": "demo_orders", "pkColumn": "id", "columnName": "order_no", "ruleId": %d, "weight": 20},
                          {"datasourceId": %d, "tableName": "demo_orders", "pkColumn": "id", "columnName": "status", "ruleId": %d, "weight": 20}
                        ]
                        """.formatted(dsId, r1, dsId, r2, dsId, r3, dsId, r4);
                jdbc.update(
                        "INSERT INTO dq_plan (name, model_id, items_json, score_threshold, sample_limit, schedule_type, enabled, description, created_by) " +
                        "VALUES ('订单核心表综合质检方案（示例）', ?, CAST(? AS JSONB), 95.0, 200, 'MANUAL', FALSE, '演示多规则 SQL 下推质检与异常回写闭环', 1)",
                        modelId, itemsJson);
            }
        }
    }

    // ==================== 1. 规则目录 & 模型/规则/方案完整 CRUD ====================
    public List<DqRuleCatalog.RuleTypeMeta> ruleCatalog() {
        return DqRuleCatalog.listAll();
    }

    public List<Map<String, Object>> listModels() {
        return jdbc.queryForList(
                "SELECT m.*, d.name AS output_datasource_name, d.ds_type AS output_ds_type, " +
                "COALESCE(pc.plan_count, 0) AS plan_count, pc.latest_report_at " +
                "FROM dq_model m " +
                "LEFT JOIN ds_datasource d ON m.output_datasource_id = d.id " +
                "LEFT JOIN (" +
                "  SELECT p.model_id, COUNT(DISTINCT p.id) AS plan_count, MAX(r.executed_at) AS latest_report_at " +
                "  FROM dq_plan p LEFT JOIN dq_report r ON r.plan_id = p.id " +
                "  WHERE p.model_id IS NOT NULL GROUP BY p.model_id" +
                ") pc ON pc.model_id = m.id " +
                "ORDER BY m.id DESC");
    }

    public Long createModel(Map<String, Object> body, Long userId) {
        String name = String.valueOf(body.getOrDefault("name", "")).trim();
        if (name.isEmpty()) throw new BusinessException("质量模型名称不能为空");
        Long outDs = parseOptionalLong(body.get("outputDatasourceId"));
        return jdbc.queryForObject(
                "INSERT INTO dq_model (name, output_datasource_id, output_table, description, created_by) VALUES (?, ?, ?, ?, ?) RETURNING id",
                Long.class, name, outDs, body.get("outputTable"), body.getOrDefault("description", ""), userId);
    }

    public void updateModel(Long id, Map<String, Object> body) {
        Long outDs = parseOptionalLong(body.get("outputDatasourceId"));
        int rows = jdbc.update(
                "UPDATE dq_model SET name=?, output_datasource_id=?, output_table=?, description=? WHERE id=?",
                body.get("name"), outDs, body.get("outputTable"), body.getOrDefault("description", ""), id);
        if (rows == 0) throw new BusinessException(404, "质量模型不存在: " + id);
    }

    public void deleteModel(Long id) {
        jdbc.update("UPDATE dq_plan SET model_id = NULL WHERE model_id = ?", id);
        jdbc.update("DELETE FROM dq_model WHERE id = ?", id);
    }

    public List<Map<String, Object>> listRules() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM dq_rule ORDER BY id DESC");
        for (Map<String, Object> r : rows) {
            r.put("config", parseMap(r.get("config_json")));
        }
        return rows;
    }

    public Long createRule(Map<String, Object> body, Long userId) {
        String name = String.valueOf(body.getOrDefault("name", "")).trim();
        if (name.isEmpty()) throw new BusinessException("规则名称不能为空");
        String ruleType = String.valueOf(body.get("ruleType")).trim().toUpperCase(Locale.ROOT);
        String ruleLevel = body.get("ruleLevel") != null && !body.get("ruleLevel").toString().isBlank()
                ? body.get("ruleLevel").toString().toUpperCase(Locale.ROOT)
                : DqRuleCatalog.inferRuleLevel(ruleType);
        String severity = body.get("severity") != null && !body.get("severity").toString().isBlank()
                ? body.get("severity").toString().toUpperCase(Locale.ROOT) : "WARN";
        double mostly = body.get("mostly") != null ? clamp(Double.parseDouble(body.get("mostly").toString()), 0.0, 1.0) : 1.0;
        double th = body.get("alertThreshold") != null ? Double.parseDouble(body.get("alertThreshold").toString()) : 5.0;
        Map<String, Object> cfg = extractConfig(body.get("config"));
        validateRuleConfig(ruleType, cfg);

        return jdbc.queryForObject(
                "INSERT INTO dq_rule (name, rule_type, rule_level, severity, mostly, config_json, alert_threshold, description, created_by) " +
                "VALUES (?, ?, ?, ?, ?, CAST(? AS JSONB), ?, ?, ?) RETURNING id",
                Long.class, name, ruleType, ruleLevel, severity, mostly, toJson(cfg), th, body.getOrDefault("description", ""), userId);
    }

    public void updateRule(Long id, Map<String, Object> body) {
        String ruleType = String.valueOf(body.get("ruleType")).trim().toUpperCase(Locale.ROOT);
        String ruleLevel = body.get("ruleLevel") != null && !body.get("ruleLevel").toString().isBlank()
                ? body.get("ruleLevel").toString().toUpperCase(Locale.ROOT)
                : DqRuleCatalog.inferRuleLevel(ruleType);
        String severity = body.get("severity") != null ? body.get("severity").toString().toUpperCase(Locale.ROOT) : "WARN";
        double mostly = body.get("mostly") != null ? clamp(Double.parseDouble(body.get("mostly").toString()), 0.0, 1.0) : 1.0;
        double th = body.get("alertThreshold") != null ? Double.parseDouble(body.get("alertThreshold").toString()) : 5.0;
        Map<String, Object> cfg = extractConfig(body.get("config"));
        validateRuleConfig(ruleType, cfg);

        int rows = jdbc.update(
                "UPDATE dq_rule SET name=?, rule_type=?, rule_level=?, severity=?, mostly=?, config_json=CAST(? AS JSONB), " +
                "alert_threshold=?, description=?, updated_at=NOW() WHERE id=?",
                body.get("name"), ruleType, ruleLevel, severity, mostly, toJson(cfg), th, body.getOrDefault("description", ""), id);
        if (rows == 0) throw new BusinessException(404, "质量规则不存在: " + id);
    }

    public void deleteRule(Long id) {
        jdbc.update("DELETE FROM dq_rule WHERE id = ?", id);
    }

    /**
     * 单条规则试跑预览（不落库报告与异常记录）
     */
    public Map<String, Object> testRule(Map<String, Object> body) {
        Long dsId = Long.parseLong(body.get("datasourceId").toString());
        String tableName = String.valueOf(body.get("tableName")).trim();
        String pkCol = String.valueOf(body.getOrDefault("pkColumn", "id")).trim();
        String colName = body.get("columnName") != null ? body.get("columnName").toString().trim() : "";
        String ruleType = String.valueOf(body.get("ruleType")).trim().toUpperCase(Locale.ROOT);
        double mostly = body.get("mostly") != null ? clamp(Double.parseDouble(body.get("mostly").toString()), 0.0, 1.0) : 1.0;
        Map<String, Object> cfg = extractConfig(body.get("config"));
        validateRuleConfig(ruleType, cfg);

        long t0 = System.currentTimeMillis();
        SqlPushdownEngine.CheckItemSpec spec = new SqlPushdownEngine.CheckItemSpec(
                0, dsId, tableName, pkCol, colName, 0L,
                String.valueOf(body.getOrDefault("name", ruleType)),
                ruleType, DqRuleCatalog.inferRuleLevel(ruleType), "WARN", mostly, 5.0, 100.0, cfg);

        List<SqlPushdownEngine.CheckItemOutcome> outcomes = pushdownEngine.executePlanItems(List.of(spec), Map.of(), 20, driftEngine);
        SqlPushdownEngine.CheckItemOutcome o = outcomes.get(0);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("passed", o.passed());
        res.put("totalRows", o.totalRows());
        res.put("errorRows", o.errorRows());
        res.put("errorRate", o.errorRate());
        res.put("passRate", o.passRate());
        res.put("observedValue", o.observedValue());
        res.put("message", o.message());
        res.put("durationMs", System.currentTimeMillis() - t0);
        res.put("samples", o.sampledErrors());
        return res;
    }

    public List<Map<String, Object>> listPlans() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT p.*, m.name AS model_name, " +
                "(SELECT r.total_score FROM dq_report r WHERE r.plan_id = p.id ORDER BY r.executed_at DESC LIMIT 1) AS last_score, " +
                "(SELECT r.executed_at FROM dq_report r WHERE r.plan_id = p.id ORDER BY r.executed_at DESC LIMIT 1) AS last_run_at " +
                "FROM dq_plan p LEFT JOIN dq_model m ON p.model_id = m.id ORDER BY p.id DESC");
        for (Map<String, Object> r : rows) {
            r.put("items", parseList(r.get("items_json")));
            r.put("scope", parseMap(r.get("scope_json")));
            r.put("alertChannelIds", parseLongList(r.get("alert_channel_ids")));
        }
        return rows;
    }

    public Long createPlan(Map<String, Object> body, Long userId) {
        String name = String.valueOf(body.getOrDefault("name", "")).trim();
        if (name.isEmpty()) throw new BusinessException("质量方案名称不能为空");
        Long modelId = parseOptionalLong(body.get("modelId"));
        double scoreTh = body.get("scoreThreshold") != null ? Double.parseDouble(body.get("scoreThreshold").toString()) : 95.0;
        int sampleLimit = body.get("sampleLimit") != null ? Math.max(10, Math.min(1000, Integer.parseInt(body.get("sampleLimit").toString()))) : 200;
        return jdbc.queryForObject(
                "INSERT INTO dq_plan (name, model_id, items_json, scope_json, sample_limit, alert_channel_ids, score_threshold, schedule_type, enabled, description, created_by) " +
                "VALUES (?, ?, CAST(? AS JSONB), CAST(? AS JSONB), ?, CAST(? AS JSONB), ?, 'MANUAL', FALSE, ?, ?) RETURNING id",
                Long.class, name, modelId,
                toJson(body.getOrDefault("items", List.of())),
                toJson(body.getOrDefault("scope", Map.of())),
                sampleLimit,
                toJson(body.getOrDefault("alertChannelIds", List.of())),
                scoreTh,
                body.getOrDefault("description", ""),
                userId);
    }

    public void updatePlan(Long id, Map<String, Object> body) {
        Long modelId = parseOptionalLong(body.get("modelId"));
        double scoreTh = body.get("scoreThreshold") != null ? Double.parseDouble(body.get("scoreThreshold").toString()) : 95.0;
        int sampleLimit = body.get("sampleLimit") != null ? Math.max(10, Math.min(1000, Integer.parseInt(body.get("sampleLimit").toString()))) : 200;
        int rows = jdbc.update(
                "UPDATE dq_plan SET name=?, model_id=?, items_json=CAST(? AS JSONB), scope_json=CAST(? AS JSONB), " +
                "sample_limit=?, alert_channel_ids=CAST(? AS JSONB), score_threshold=?, description=?, updated_at=NOW() WHERE id=?",
                body.get("name"), modelId,
                toJson(body.getOrDefault("items", List.of())),
                toJson(body.getOrDefault("scope", Map.of())),
                sampleLimit,
                toJson(body.getOrDefault("alertChannelIds", List.of())),
                scoreTh, body.getOrDefault("description", ""), id);
        if (rows == 0) throw new BusinessException(404, "质量方案不存在: " + id);
    }

    public void deletePlan(Long id) {
        schedulerService.scheduleQualityJob(id, "MANUAL", null, false);
        jdbc.update("DELETE FROM dq_plan WHERE id = ?", id);
    }

    public void schedulePlan(Long planId, String scheduleType, String scheduleExpr, boolean enabled) {
        jdbc.update("UPDATE dq_plan SET schedule_type=?, schedule_expr=?, enabled=?, updated_at=NOW() WHERE id=?",
                scheduleType.toUpperCase(Locale.ROOT), scheduleExpr, enabled, planId);
        schedulerService.scheduleQualityJob(planId, scheduleType, scheduleExpr, enabled);
    }

    // ==================== 2. 执行质量方案（两阶段 SQL 下推 + 指标落库 + 多通道预警） ====================
    public Map<String, Object> runPlan(Long planId, String triggerType) {
        long startMs = System.currentTimeMillis();
        List<Map<String, Object>> pRows = jdbc.queryForList("SELECT * FROM dq_plan WHERE id = ?", planId);
        if (pRows.isEmpty()) throw new BusinessException(404, "质量方案不存在: " + planId);
        Map<String, Object> plan = pRows.get(0);
        String planName = String.valueOf(plan.get("name"));
        double scoreThreshold = plan.get("score_threshold") != null ? ((Number) plan.get("score_threshold")).doubleValue() : 80.0;
        int sampleLimit = plan.get("sample_limit") != null ? ((Number) plan.get("sample_limit")).intValue() : 200;
        Long modelId = plan.get("model_id") != null ? ((Number) plan.get("model_id")).longValue() : null;
        Long createdBy = plan.get("created_by") != null ? ((Number) plan.get("created_by")).longValue() : 1L;
        Map<String, Object> scopeJson = parseMap(plan.get("scope_json"));
        List<Long> alertChannelIds = parseLongList(plan.get("alert_channel_ids"));

        Long instId = jdbc.queryForObject(
                "INSERT INTO task_instance (task_type, task_id, trigger_type, status, started_at) VALUES ('QUALITY', ?, ?, 'RUNNING', NOW()) RETURNING id",
                Long.class, planId, triggerType);

        List<Map<String, Object>> items = parseList(plan.get("items_json"));
        List<SqlPushdownEngine.CheckItemSpec> specs = new ArrayList<>();
        int idx = 0;
        for (Map<String, Object> item : items) {
            Long dsId = Long.parseLong(item.get("datasourceId").toString());
            String tableName = String.valueOf(item.get("tableName")).trim();
            String pkCol = String.valueOf(item.getOrDefault("pkColumn", "id")).trim();
            String colName = item.get("columnName") != null ? item.get("columnName").toString().trim() : "";
            Long ruleId = Long.parseLong(item.get("ruleId").toString());
            double weight = item.get("weight") != null ? Double.parseDouble(item.get("weight").toString()) : 10.0;

            List<Map<String, Object>> rRows = jdbc.queryForList("SELECT * FROM dq_rule WHERE id = ?", ruleId);
            if (rRows.isEmpty()) continue;
            Map<String, Object> rule = rRows.get(0);
            String ruleType = String.valueOf(rule.get("rule_type")).toUpperCase(Locale.ROOT);
            String ruleName = String.valueOf(rule.get("name"));
            String ruleLevel = rule.get("rule_level") != null ? rule.get("rule_level").toString() : DqRuleCatalog.inferRuleLevel(ruleType);
            String severity = rule.get("severity") != null ? rule.get("severity").toString() : "WARN";
            double mostly = rule.get("mostly") != null ? ((Number) rule.get("mostly")).doubleValue() : 1.0;
            double ruleAlertTh = rule.get("alert_threshold") != null ? ((Number) rule.get("alert_threshold")).doubleValue() : 5.0;
            Map<String, Object> cfg = parseMap(rule.get("config_json"));

            specs.add(new SqlPushdownEngine.CheckItemSpec(
                    idx++, dsId, tableName, pkCol, colName, ruleId, ruleName, ruleType,
                    ruleLevel, severity, mostly, ruleAlertTh, weight, cfg));
        }

        List<SqlPushdownEngine.CheckItemOutcome> outcomes;
        try {
            outcomes = pushdownEngine.executePlanItems(specs, scopeJson, sampleLimit, driftEngine);
        } catch (Exception e) {
            jdbc.update("UPDATE task_instance SET status='FAILED', error_msg=?, finished_at=NOW() WHERE id=?", e.getMessage(), instId);
            throw e instanceof BusinessException be ? be : new BusinessException("质量方案执行失败: " + e.getMessage());
        }

        List<Map<String, Object>> itemDetails = new ArrayList<>();
        List<Map<String, Object>> collectedErrors = new ArrayList<>();
        List<SqlPushdownEngine.MetricSnapshot> allMetrics = new ArrayList<>();
        List<String> alerts = new ArrayList<>();
        Map<String, Long> tableRowCounts = new LinkedHashMap<>();

        long sumErrors = 0;
        double weightedPass = 0.0;
        double totalWeight = 0.0;
        boolean anyFailed = false;

        for (SqlPushdownEngine.CheckItemOutcome o : outcomes) {
            SqlPushdownEngine.CheckItemSpec s = o.spec();
            tableRowCounts.put(s.datasourceId() + "::" + s.tableName(), o.totalRows());
            sumErrors += o.errorRows();
            weightedPass += o.passRate() * s.weight();
            totalWeight += s.weight();
            if (!o.passed()) anyFailed = true;

            collectedErrors.addAll(o.sampledErrors());
            allMetrics.addAll(o.metrics());

            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("datasourceId", s.datasourceId());
            detail.put("tableName", s.tableName());
            detail.put("columnName", s.columnName());
            detail.put("ruleId", s.ruleId());
            detail.put("ruleName", s.ruleName());
            detail.put("ruleType", s.ruleType());
            detail.put("ruleLevel", s.ruleLevel());
            detail.put("severity", s.severity());
            detail.put("mostly", s.mostly());
            detail.put("totalRows", o.totalRows());
            detail.put("errorRows", o.errorRows());
            detail.put("sampledErrorRows", o.sampledErrorRows());
            detail.put("errorRate", o.errorRate());
            detail.put("passRate", o.passRate());
            detail.put("passed", o.passed());
            detail.put("observedValue", o.observedValue());
            detail.put("message", o.message());
            itemDetails.add(detail);

            if (!o.passed() || o.errorRate() > s.alertThreshold()) {
                alerts.add(String.format("[%s] 规则[%s] 表 %s%s：%s",
                        s.severity(), s.ruleName(), s.tableName(),
                        (s.columnName() == null || s.columnName().isBlank()) ? "" : "." + s.columnName(),
                        o.message()));
            }
        }

        // 记录表级 ROW_COUNT 历史指标，确保每张巡检表都具备基线序列
        Set<String> recordedRowCountTables = new HashSet<>();
        for (SqlPushdownEngine.MetricSnapshot m : allMetrics) {
            if ("ROW_COUNT".equals(m.metricName())) recordedRowCountTables.add(m.datasourceId() + "::" + m.tableName());
        }
        for (Map.Entry<String, Long> e : tableRowCounts.entrySet()) {
            if (!recordedRowCountTables.contains(e.getKey())) {
                String[] parts = e.getKey().split("::", 2);
                allMetrics.add(new SqlPushdownEngine.MetricSnapshot(Long.parseLong(parts[0]), parts[1], null, 0L, "ROW_COUNT", e.getValue().doubleValue(), null));
            }
        }

        long sumRows = tableRowCounts.values().stream().mapToLong(Long::longValue).sum();
        double totalScore = totalWeight == 0 ? 100.0 : Math.round((weightedPass / totalWeight) * 100.0) / 100.0;
        if (totalScore < scoreThreshold) {
            alerts.add(String.format("方案[%s] 综合评分 %.2f 低于告警阈值 %.2f", planName, totalScore, scoreThreshold));
        }

        long durationMs = System.currentTimeMillis() - startMs;
        String reportStatus = anyFailed ? "PARTIAL" : "SUCCESS";

        Long reportId = jdbc.queryForObject(
                "INSERT INTO dq_report (plan_id, instance_id, total_score, total_rows, error_rows, details_json, status, trigger_type, duration_ms) " +
                "VALUES (?, ?, ?, ?, ?, CAST(? AS JSONB), ?, ?, ?) RETURNING id",
                Long.class, planId, instId, totalScore, sumRows, sumErrors, toJson(itemDetails), reportStatus, triggerType, durationMs);

        for (Map<String, Object> er : collectedErrors) {
            jdbc.update(
                    "INSERT INTO dq_error_record (report_id, datasource_id, table_name, pk_column, pk_value, rule_id, column_name, bad_value, row_snapshot, fix_status) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS JSONB), 'OPEN')",
                    reportId, er.get("datasourceId"), er.get("tableName"), er.get("pkColumn"), er.get("pkValue"),
                    er.get("ruleId"), er.get("columnName"), er.get("badValue"), toJson(er.get("rowSnapshot")));
        }

        for (SqlPushdownEngine.MetricSnapshot m : allMetrics) {
            jdbc.update(
                    "INSERT INTO dq_metric_history (report_id, plan_id, datasource_id, table_name, column_name, rule_id, metric_name, metric_value, dist_snapshot_json) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS JSONB))",
                    reportId, planId, m.datasourceId(), m.tableName(),
                    (m.columnName() == null || m.columnName().isBlank()) ? null : m.columnName(),
                    m.ruleId(), m.metricName(), m.metricValue(),
                    m.distSnapshot() == null ? null : toJson(m.distSnapshot()));
        }

        jdbc.update("UPDATE task_instance SET status='SUCCESS', input_rows=?, output_rows=?, finished_at=NOW() WHERE id=?",
                sumRows, sumErrors, instId);

        // 若质量模型配置了外部输出数据源，写入质检汇总表
        if (modelId != null) {
            List<Map<String, Object>> mRows = jdbc.queryForList("SELECT * FROM dq_model WHERE id = ?", modelId);
            if (!mRows.isEmpty() && mRows.get(0).get("output_datasource_id") != null && mRows.get(0).get("output_table") != null) {
                Long outDsId = ((Number) mRows.get(0).get("output_datasource_id")).longValue();
                String outTbl = String.valueOf(mRows.get(0).get("output_table"));
                dynamicTableWriter.writeRecord(outDsId, outTbl, Map.of(
                        "report_id", reportId,
                        "plan_id", planId,
                        "plan_name", planName,
                        "total_score", totalScore,
                        "total_rows", sumRows,
                        "error_rows", sumErrors,
                        "duration_ms", durationMs,
                        "checked_at", Instant.now().toString()
                ), true);
            }
        }

        // 触发站内 + 外部多通道告警
        if (!alerts.isEmpty()) {
            String title = "数据质量预警: " + planName + " (评分 " + totalScore + ")";
            String content = String.join("；", alerts);
            messageService.send(createdBy, "QUALITY_ALERT", "WARN", title, content, "DQ_REPORT", reportId);
            alertDispatcher.dispatchAlerts(alertChannelIds, title, content, Map.of(
                    "reportId", reportId, "planId", planId, "planName", planName, "totalScore", totalScore, "errorRows", sumErrors));
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("reportId", reportId);
        result.put("instanceId", instId);
        result.put("planName", planName);
        result.put("totalScore", totalScore);
        result.put("totalRows", sumRows);
        result.put("errorRows", sumErrors);
        result.put("sampledErrorRows", collectedErrors.size());
        result.put("durationMs", durationMs);
        result.put("alerts", alerts);
        result.put("details", itemDetails);
        return result;
    }

    // ==================== 3. 安全在线整改闭环（参数化回写 + 预校验 + 批量 + 复检 + 导出） ====================
    public List<Map<String, Object>> listErrors(Long reportId, String fixStatus, String tableName) {
        StringBuilder sql = new StringBuilder(
                "SELECT e.*, r.name AS rule_name, r.rule_type, r.severity FROM dq_error_record e " +
                "LEFT JOIN dq_rule r ON e.rule_id = r.id WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (reportId != null) { sql.append(" AND e.report_id = ?"); args.add(reportId); }
        if (fixStatus != null && !fixStatus.isBlank() && !"ALL".equalsIgnoreCase(fixStatus)) {
            sql.append(" AND e.fix_status = ?"); args.add(fixStatus.toUpperCase(Locale.ROOT));
        }
        if (tableName != null && !tableName.isBlank()) {
            sql.append(" AND e.table_name = ?"); args.add(tableName.trim());
        }
        sql.append(" ORDER BY e.id DESC LIMIT 300");
        return jdbc.queryForList(sql.toString(), args.toArray());
    }

    /**
     * 查询单条异常记录的完整整行数据（包含质检快照 + 源表当前实时值 + 字段类型与备注），供整改决策依据
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> getErrorRowDetail(Long errorId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT e.*, r.name AS rule_name, r.rule_type, r.severity, r.description AS rule_description, " +
                "r.config_json AS rule_config_json, d.name AS datasource_name, d.ds_type " +
                "FROM dq_error_record e " +
                "LEFT JOIN dq_rule r ON e.rule_id = r.id " +
                "LEFT JOIN ds_datasource d ON e.datasource_id = d.id " +
                "WHERE e.id = ?", errorId);
        if (rows.isEmpty()) throw new BusinessException(404, "异常记录不存在: " + errorId);
        Map<String, Object> er = new LinkedHashMap<>(rows.get(0));
        er.put("rule_config", parseMap(er.get("rule_config_json")));

        Map<String, Object> snapshotRow = parseMap(er.get("row_snapshot"));
        Long dsId = ((Number) er.get("datasource_id")).longValue();
        String tbl = String.valueOf(er.get("table_name"));
        String pkCol = String.valueOf(er.get("pk_column"));
        String pkVal = String.valueOf(er.get("pk_value"));
        String errCol = er.get("column_name") != null ? er.get("column_name").toString() : "";

        Map<String, Map<String, Object>> schemaMeta = new LinkedHashMap<>();
        List<String> orderedCols = new ArrayList<>();
        try {
            for (Map<String, Object> c : dataSourceService.getTableSchema(dsId, tbl)) {
                String name = String.valueOf(c.get("name"));
                schemaMeta.put(name.toLowerCase(Locale.ROOT), c);
                orderedCols.add(name);
            }
        } catch (Exception ignored) {
        }

        Map<String, Object> liveRow = new LinkedHashMap<>();
        boolean liveLoaded = false;
        String liveError = null;
        try {
            DataSourceConfigDto.ConnInfo conn = dataSourceService.getConnInfo(dsId);
            DqSqlDialect dialect = DqSqlDialect.fromDsType(conn.dsType());
            Map<String, Object> pkMeta = schemaMeta.get(pkCol.toLowerCase(Locale.ROOT));
            String pkType = pkMeta != null ? String.valueOf(pkMeta.getOrDefault("type", "")) : null;
            String pkLiteral = (pkType != null && DqRuleCompiler.matchesPhysicalType(pkType, "NUMERIC") && pkVal.matches("^-?\\d+(\\.\\d+)?$"))
                    ? pkVal : DqSqlDialect.sqlString(pkVal);
            String querySql = dialect.applyLimit(
                    "SELECT * FROM " + dialect.quoteTable(tbl) + " WHERE " + dialect.quoteIdent(pkCol) + " = " + pkLiteral, 1);
            Map<String, Object> qRes = dataSourceService.executeQueryWithTimeout(dsId, querySql, 30);
            List<Map<String, Object>> liveRows = (List<Map<String, Object>>) qRes.getOrDefault("rows", List.of());
            if (!liveRows.isEmpty()) {
                liveRow.putAll(liveRows.get(0));
                liveLoaded = true;
            } else {
                liveError = "源表中未找到该主键值对应记录（可能已被删除或修改主键）";
            }
        } catch (Exception e) {
            liveError = "查询源表实时数据失败: " + e.getMessage();
        }

        // 合并列顺序：Schema 列顺序优先，补充快照或实时行中额外键
        LinkedHashSet<String> allColNames = new LinkedHashSet<>(orderedCols);
        for (String k : snapshotRow.keySet()) {
            if (allColNames.stream().noneMatch(c -> c.equalsIgnoreCase(k))) allColNames.add(k);
        }
        for (String k : liveRow.keySet()) {
            if (allColNames.stream().noneMatch(c -> c.equalsIgnoreCase(k))) allColNames.add(k);
        }

        List<Map<String, Object>> fields = new ArrayList<>();
        for (String colName : allColNames) {
            Object snapVal = findIgnoreCase(snapshotRow, colName);
            Object curVal = liveLoaded ? findIgnoreCase(liveRow, colName) : null;
            Map<String, Object> meta = schemaMeta.get(colName.toLowerCase(Locale.ROOT));
            String snapStr = snapVal == null ? null : snapVal.toString();
            String liveStr = curVal == null ? null : curVal.toString();
            boolean changed = liveLoaded && !Objects.equals(snapStr, liveStr);

            Map<String, Object> f = new LinkedHashMap<>();
            f.put("name", colName);
            f.put("type", meta != null ? String.valueOf(meta.getOrDefault("type", "")) : "");
            f.put("remarks", meta != null && meta.get("remarks") != null ? meta.get("remarks").toString() : "");
            f.put("snapshotValue", snapVal);
            f.put("liveValue", curVal);
            f.put("isErrorColumn", !errCol.isBlank() && colName.equalsIgnoreCase(errCol));
            f.put("isPkColumn", colName.equalsIgnoreCase(pkCol));
            f.put("changed", changed);
            fields.add(f);
        }

        // 将违规字段与主键置顶展示，其余按表结构顺序排列
        fields.sort((a, b) -> {
            int pa = Boolean.TRUE.equals(a.get("isErrorColumn")) ? 0 : (Boolean.TRUE.equals(a.get("isPkColumn")) ? 1 : 2);
            int pb = Boolean.TRUE.equals(b.get("isErrorColumn")) ? 0 : (Boolean.TRUE.equals(b.get("isPkColumn")) ? 1 : 2);
            return Integer.compare(pa, pb);
        });

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("error", er);
        out.put("fields", fields);
        out.put("snapshotRow", snapshotRow);
        out.put("liveRow", liveRow);
        out.put("liveLoaded", liveLoaded);
        out.put("liveError", liveError);
        return out;
    }

    private Object findIgnoreCase(Map<String, Object> map, String key) {
        if (map.containsKey(key)) return map.get(key);
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) return e.getValue();
        }
        return null;
    }

    public Map<String, Object> fixErrorOnline(Long errorId, String newValue, String fixComment, boolean forceOverride, Long userId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM dq_error_record WHERE id = ?", errorId);
        if (rows.isEmpty()) throw new BusinessException(404, "异常记录不存在: " + errorId);
        Map<String, Object> er = rows.get(0);

        Long ruleId = ((Number) er.get("rule_id")).longValue();
        if (!forceOverride) {
            List<Map<String, Object>> rRows = jdbc.queryForList("SELECT * FROM dq_rule WHERE id = ?", ruleId);
            if (!rRows.isEmpty()) {
                Map<String, Object> rule = rRows.get(0);
                DqRuleCompiler.PreCheckResult chk = DqRuleCompiler.validateSingleValue(
                        String.valueOf(rule.get("rule_type")), newValue, parseMap(rule.get("config_json")));
                if (!chk.valid()) {
                    throw new BusinessException(400, "回写前规则预校验未通过：" + chk.reason());
                }
            }
        }

        Long dsId = ((Number) er.get("datasource_id")).longValue();
        String rawTable = String.valueOf(er.get("table_name"));
        String rawCol = String.valueOf(er.get("column_name"));
        String rawPkCol = String.valueOf(er.get("pk_column"));
        String rawPkVal = String.valueOf(er.get("pk_value"));
        if (rawCol == null || rawCol.isBlank()) throw new BusinessException("表级异常无对应单一字段，不支持行内字段回写");

        DataSourceConfigDto.ConnInfo conn = dataSourceService.getConnInfo(dsId);
        DqSqlDialect dialect = DqSqlDialect.fromDsType(conn.dsType());
        Map<String, String> colTypeMap = loadColumnTypeMap(dsId, rawTable);

        Object typedNewVal = DqRuleCompiler.convertValueByType(newValue, colTypeMap.get(rawCol.toLowerCase(Locale.ROOT)));
        Object typedPkVal = DqRuleCompiler.convertValueByType(rawPkVal, colTypeMap.get(rawPkCol.toLowerCase(Locale.ROOT)));

        String updateSql = "UPDATE " + dialect.quoteTable(rawTable)
                + " SET " + dialect.quoteIdent(rawCol) + " = ? WHERE " + dialect.quoteIdent(rawPkCol) + " = ?";
        int affected = dataSourceService.executeParameterizedUpdate(dsId, updateSql, Arrays.asList(typedNewVal, typedPkVal));

        jdbc.update("UPDATE dq_error_record SET fix_status='FIXED', fixed_value=?, fix_comment=?, fixed_by=?, fixed_at=NOW(), recheck_passed=TRUE, recheck_at=NOW() WHERE id=?",
                newValue, fixComment, userId, errorId);
        return Map.of("fixed", true, "errorId", errorId, "affectedRows", affected, "parameterizedSql", updateSql);
    }

    public Map<String, Object> batchFixErrors(List<Long> errorIds, String newValue, String fixComment, boolean forceOverride, Long userId) {
        if (errorIds == null || errorIds.isEmpty()) throw new BusinessException("请至少选择一条异常记录");
        int successCount = 0;
        List<Map<String, Object>> failures = new ArrayList<>();
        for (Long id : errorIds) {
            try {
                fixErrorOnline(id, newValue, fixComment, forceOverride, userId);
                successCount++;
            } catch (Exception e) {
                failures.add(Map.of("errorId", id, "reason", e.getMessage()));
            }
        }
        return Map.of("total", errorIds.size(), "successCount", successCount, "failedCount", failures.size(), "failures", failures);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> recheckError(Long errorId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM dq_error_record WHERE id = ?", errorId);
        if (rows.isEmpty()) throw new BusinessException(404, "异常记录不存在: " + errorId);
        Map<String, Object> er = rows.get(0);
        Long dsId = ((Number) er.get("datasource_id")).longValue();
        String tbl = String.valueOf(er.get("table_name"));
        String col = String.valueOf(er.get("column_name"));
        String pkCol = String.valueOf(er.get("pk_column"));
        String pkVal = String.valueOf(er.get("pk_value"));
        Long ruleId = ((Number) er.get("rule_id")).longValue();

        DataSourceConfigDto.ConnInfo conn = dataSourceService.getConnInfo(dsId);
        DqSqlDialect dialect = DqSqlDialect.fromDsType(conn.dsType());
        Map<String, String> colTypeMap = loadColumnTypeMap(dsId, tbl);
        String pkType = colTypeMap.get(pkCol.toLowerCase(Locale.ROOT));
        String pkLiteral = (pkType != null && DqRuleCompiler.matchesPhysicalType(pkType, "NUMERIC") && pkVal.matches("^-?\\d+(\\.\\d+)?$"))
                ? pkVal : DqSqlDialect.sqlString(pkVal);

        String querySql = dialect.applyLimit(
                "SELECT " + dialect.quoteIdent(col) + " AS cur_val FROM " + dialect.quoteTable(tbl)
                        + " WHERE " + dialect.quoteIdent(pkCol) + " = " + pkLiteral, 1);
        Map<String, Object> qRes = dataSourceService.executeQueryWithTimeout(dsId, querySql, 30);
        List<Map<String, Object>> liveRows = (List<Map<String, Object>>) qRes.getOrDefault("rows", List.of());
        if (liveRows.isEmpty()) throw new BusinessException("源表中未找到对应主键记录: " + pkVal);

        Object curObj = liveRows.get(0).values().iterator().next();
        String curStr = curObj == null ? null : curObj.toString();

        List<Map<String, Object>> rRows = jdbc.queryForList("SELECT * FROM dq_rule WHERE id = ?", ruleId);
        DqRuleCompiler.PreCheckResult chk = rRows.isEmpty()
                ? new DqRuleCompiler.PreCheckResult(true, "")
                : DqRuleCompiler.validateSingleValue(String.valueOf(rRows.get(0).get("rule_type")), curStr, parseMap(rRows.get(0).get("config_json")));

        jdbc.update("UPDATE dq_error_record SET recheck_passed=?, recheck_at=NOW(), fix_status=CASE WHEN ? THEN 'FIXED' ELSE 'OPEN' END WHERE id=?",
                chk.valid(), chk.valid(), errorId);
        return Map.of("errorId", errorId, "currentValue", curStr == null ? "NULL" : curStr, "passed", chk.valid(), "reason", chk.reason());
    }

    public byte[] exportErrorsExcel(Long reportId) throws Exception {
        List<Map<String, Object>> errs = listErrors(reportId, null, null);
        try (Workbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("质量异常待整改数据");
            Row h = sheet.createRow(0);
            String[] cols = {"异常ID", "表名", "主键值", "字段名", "违规规则", "严重度", "当前异常值", "整改状态", "修正值", "整改备注"};
            for (int i = 0; i < cols.length; i++) h.createCell(i).setCellValue(cols[i]);
            for (int r = 0; r < errs.size(); r++) {
                Map<String, Object> e = errs.get(r);
                Row row = sheet.createRow(r + 1);
                row.createCell(0).setCellValue(String.valueOf(e.get("id")));
                row.createCell(1).setCellValue(String.valueOf(e.get("table_name")));
                row.createCell(2).setCellValue(String.valueOf(e.get("pk_value")));
                row.createCell(3).setCellValue(String.valueOf(e.get("column_name")));
                row.createCell(4).setCellValue(String.valueOf(e.get("rule_name")));
                row.createCell(5).setCellValue(String.valueOf(e.getOrDefault("severity", "WARN")));
                row.createCell(6).setCellValue(String.valueOf(e.get("bad_value")));
                row.createCell(7).setCellValue(String.valueOf(e.get("fix_status")));
                row.createCell(8).setCellValue(e.get("fixed_value") == null ? "" : String.valueOf(e.get("fixed_value")));
                row.createCell(9).setCellValue(e.get("fix_comment") == null ? "" : String.valueOf(e.get("fix_comment")));
            }
            wb.write(out);
            return out.toByteArray();
        }
    }

    // ==================== 4. 质量报告、监控大盘与数据门户资产健康分 ====================
    public List<Map<String, Object>> listReports(Long planId, String tableName) {
        StringBuilder sql = new StringBuilder(
                "SELECT r.id, r.plan_id, p.name AS plan_name, r.total_score, r.total_rows, r.error_rows, " +
                "r.status, r.trigger_type, r.duration_ms, r.executed_at " +
                "FROM dq_report r JOIN dq_plan p ON r.plan_id = p.id WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (planId != null) { sql.append(" AND r.plan_id = ?"); args.add(planId); }
        if (tableName != null && !tableName.isBlank()) {
            sql.append(" AND EXISTS (SELECT 1 FROM jsonb_array_elements(r.details_json) elem WHERE elem->>'tableName' = ?)");
            args.add(tableName.trim());
        }
        sql.append(" ORDER BY r.executed_at DESC LIMIT 60");
        return jdbc.queryForList(sql.toString(), args.toArray());
    }

    public Map<String, Object> getReportDetail(Long reportId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT r.*, p.name AS plan_name, p.score_threshold FROM dq_report r JOIN dq_plan p ON r.plan_id = p.id WHERE r.id = ?",
                reportId);
        if (rows.isEmpty()) throw new BusinessException(404, "质量报告不存在: " + reportId);
        Map<String, Object> rec = new LinkedHashMap<>(rows.get(0));
        rec.put("details", parseList(rec.get("details_json")));
        return rec;
    }

    public Map<String, Object> dashboard() {
        return dashboard(null);
    }

    public Map<String, Object> dashboard(Integer days) {
        int windowDays = (days != null && days > 0) ? Math.min(days, 365) : 0;
        String reportTimeFilter = windowDays > 0
                ? " WHERE executed_at >= NOW() - INTERVAL '" + windowDays + " day' "
                : "";
        String reportJoinTimeFilter = windowDays > 0
                ? " AND r.executed_at >= NOW() - INTERVAL '" + windowDays + " day' "
                : "";

        Double avgScore = jdbc.queryForObject(
                "SELECT COALESCE(ROUND(AVG(total_score)::numeric, 2), 100) FROM dq_report" + reportTimeFilter, Double.class);
        Long planCount = jdbc.queryForObject("SELECT COUNT(*) FROM dq_plan", Long.class);
        Long ruleCount = jdbc.queryForObject("SELECT COUNT(*) FROM dq_rule", Long.class);
        Long modelCount = jdbc.queryForObject("SELECT COUNT(*) FROM dq_model", Long.class);
        Long reportCount = jdbc.queryForObject("SELECT COUNT(*) FROM dq_report" + reportTimeFilter, Long.class);
        Long totalScannedRows = jdbc.queryForObject("SELECT COALESCE(SUM(total_rows), 0) FROM dq_report" + reportTimeFilter, Long.class);
        Long openErrors = jdbc.queryForObject("SELECT COUNT(*) FROM dq_error_record WHERE fix_status = 'OPEN'", Long.class);
        Long fixedErrors = jdbc.queryForObject("SELECT COUNT(*) FROM dq_error_record WHERE fix_status = 'FIXED'", Long.class);
        Long unreadAlerts = jdbc.queryForObject("SELECT COUNT(*) FROM sys_message WHERE category = 'QUALITY_ALERT' AND is_read = FALSE", Long.class);
        Long totalAlerts = jdbc.queryForObject("SELECT COUNT(*) FROM sys_message WHERE category = 'QUALITY_ALERT'", Long.class);

        long totalErrRec = (openErrors != null ? openErrors : 0) + (fixedErrors != null ? fixedErrors : 0);
        double fixRate = totalErrRec == 0 ? 100.0 : Math.round((fixedErrors * 10000.0) / totalErrRec) / 100.0;

        // 1. 按天聚合的「质量评分与任务数量趋势」
        List<Map<String, Object>> scoreTaskTrend = jdbc.queryForList(
                "SELECT TO_CHAR(DATE_TRUNC('day', r.executed_at), 'MM-DD') AS date, " +
                "TO_CHAR(DATE_TRUNC('day', r.executed_at), 'YYYY-MM-DD') AS full_date, " +
                "COUNT(r.id) AS run_count, " +
                "ROUND(AVG(r.total_score)::numeric, 2) AS avg_score, " +
                "COALESCE(SUM(r.total_rows), 0) AS total_rows, " +
                "COALESCE(SUM(r.error_rows), 0) AS error_rows " +
                "FROM dq_report r" + reportTimeFilter +
                " GROUP BY 1, 2 ORDER BY 2 ASC LIMIT 45");

        List<Map<String, Object>> scoreTrend = jdbc.queryForList(
                "SELECT id AS report_id, TO_CHAR(executed_at, 'MM-DD HH24:MI') AS time, total_score AS score, error_rows, duration_ms " +
                "FROM dq_report" + reportTimeFilter + " ORDER BY executed_at ASC LIMIT 30");

        // 2. 按规则 / 按表静态分布
        List<Map<String, Object>> byRule = jdbc.queryForList(
                "SELECT COALESCE(r.name, '未知规则') AS rule_name, r.rule_type, COUNT(e.id) AS error_count " +
                "FROM dq_error_record e LEFT JOIN dq_rule r ON e.rule_id = r.id GROUP BY 1, 2 ORDER BY error_count DESC LIMIT 12");
        List<Map<String, Object>> byTable = jdbc.queryForList(
                "SELECT table_name, COUNT(*) AS error_count, " +
                "SUM(CASE WHEN fix_status='FIXED' THEN 1 ELSE 0 END) AS fixed_count, " +
                "SUM(CASE WHEN fix_status='OPEN' THEN 1 ELSE 0 END) AS open_count " +
                "FROM dq_error_record GROUP BY table_name ORDER BY error_count DESC LIMIT 12");

        // 3. 方案执行频次与均分分布 + 触发方式分布
        List<Map<String, Object>> planDist = jdbc.queryForList(
                "SELECT p.id AS plan_id, p.name AS plan_name, p.schedule_type, p.enabled, " +
                "COUNT(r.id) AS run_count, " +
                "COALESCE(ROUND(AVG(r.total_score)::numeric, 2), 0) AS avg_score " +
                "FROM dq_plan p LEFT JOIN dq_report r ON p.id = r.plan_id" + reportJoinTimeFilter +
                " GROUP BY p.id, p.name, p.schedule_type, p.enabled ORDER BY run_count DESC, p.id ASC");

        List<Map<String, Object>> triggerDist = jdbc.queryForList(
                "SELECT COALESCE(NULLIF(trigger_type, ''), 'MANUAL') AS trigger_type, COUNT(*) AS count " +
                "FROM dq_report" + reportTimeFilter + " GROUP BY 1 ORDER BY count DESC");

        // 4. 解析报告明细，计算「按规则的质检数据趋势」「按数据表的质检数据趋势」与「六维质量健康雷达」
        List<Map<String, Object>> rawReports = jdbc.queryForList(
                "SELECT TO_CHAR(DATE_TRUNC('day', executed_at), 'YYYY-MM-DD') AS full_date, " +
                "TO_CHAR(DATE_TRUNC('day', executed_at), 'MM-DD') AS short_date, " +
                "details_json::text AS details_text " +
                "FROM dq_report" + reportTimeFilter + " ORDER BY executed_at ASC LIMIT 200");

        LinkedHashMap<String, String> dateAxisMap = new LinkedHashMap<>();
        Map<String, Map<String, Long>> ruleDateErrors = new LinkedHashMap<>();
        Map<String, Long> ruleTotalErrors = new HashMap<>();
        Map<String, Map<String, Long>> tableDateErrors = new LinkedHashMap<>();
        Map<String, Long> tableTotalErrors = new HashMap<>();

        String[] dimOrder = {"完整性", "有效性", "唯一性", "一致性", "及时性", "准确性"};
        Map<String, double[]> dimAccum = new LinkedHashMap<>();
        for (String d : dimOrder) dimAccum.put(d, new double[]{0.0, 0.0});

        for (Map<String, Object> rep : rawReports) {
            String fullDate = String.valueOf(rep.get("full_date"));
            String shortDate = String.valueOf(rep.get("short_date"));
            dateAxisMap.putIfAbsent(fullDate, shortDate);
            List<Map<String, Object>> details = parseList(rep.get("details_text"));
            for (Map<String, Object> item : details) {
                String ruleName = item.get("ruleName") != null && !item.get("ruleName").toString().isBlank()
                        ? item.get("ruleName").toString()
                        : ("规则#" + item.getOrDefault("ruleId", ""));
                String ruleType = item.get("ruleType") != null ? item.get("ruleType").toString() : "";
                String tableName = item.get("tableName") != null ? item.get("tableName").toString() : "unknown";
                long errRows = toLong(item.get("errorRows"));
                double passRate = toDouble(item.get("passRate"), 100.0);

                ruleDateErrors.computeIfAbsent(ruleName, k -> new HashMap<>()).merge(fullDate, errRows, Long::sum);
                ruleTotalErrors.merge(ruleName, errRows, Long::sum);

                tableDateErrors.computeIfAbsent(tableName, k -> new HashMap<>()).merge(fullDate, errRows, Long::sum);
                tableTotalErrors.merge(tableName, errRows, Long::sum);

                String dim = classifyDimension(ruleType);
                double[] acc = dimAccum.get(dim);
                if (acc != null) {
                    acc[0] += passRate;
                    acc[1] += 1.0;
                }
            }
        }

        List<String> fullDates = new ArrayList<>(dateAxisMap.keySet());
        List<String> shortDates = new ArrayList<>(dateAxisMap.values());

        List<Map<String, Object>> ruleSeries = ruleTotalErrors.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                .limit(5)
                .map(e -> {
                    String name = e.getKey();
                    Map<String, Long> byD = ruleDateErrors.getOrDefault(name, Map.of());
                    List<Long> vals = fullDates.stream().map(fd -> byD.getOrDefault(fd, 0L)).toList();
                    Map<String, Object> s = new LinkedHashMap<>();
                    s.put("name", name);
                    s.put("totalErrors", e.getValue());
                    s.put("data", vals);
                    return s;
                }).toList();

        List<Map<String, Object>> tableSeries = tableTotalErrors.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                .limit(5)
                .map(e -> {
                    String name = e.getKey();
                    Map<String, Long> byD = tableDateErrors.getOrDefault(name, Map.of());
                    List<Long> vals = fullDates.stream().map(fd -> byD.getOrDefault(fd, 0L)).toList();
                    Map<String, Object> s = new LinkedHashMap<>();
                    s.put("name", name);
                    s.put("totalErrors", e.getValue());
                    s.put("data", vals);
                    return s;
                }).toList();

        List<Map<String, Object>> dimensionScores = new ArrayList<>();
        for (String d : dimOrder) {
            double[] acc = dimAccum.get(d);
            double score = acc[1] > 0 ? Math.round((acc[0] / acc[1]) * 10.0) / 10.0 : 100.0;
            Map<String, Object> dm = new LinkedHashMap<>();
            dm.put("dimension", d);
            dm.put("score", score);
            dm.put("ruleRuns", (long) acc[1]);
            dimensionScores.add(dm);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("days", windowDays);
        out.put("avgScore", avgScore != null ? avgScore : 100.0);
        out.put("planCount", planCount != null ? planCount : 0);
        out.put("ruleCount", ruleCount != null ? ruleCount : 0);
        out.put("modelCount", modelCount != null ? modelCount : 0);
        out.put("reportCount", reportCount != null ? reportCount : 0);
        out.put("totalScannedRows", totalScannedRows != null ? totalScannedRows : 0L);
        out.put("openErrors", openErrors != null ? openErrors : 0);
        out.put("fixedErrors", fixedErrors != null ? fixedErrors : 0);
        out.put("fixRate", fixRate);
        out.put("unreadAlerts", unreadAlerts != null ? unreadAlerts : 0);
        out.put("totalAlerts", totalAlerts != null ? totalAlerts : 0);
        out.put("scoreTaskTrend", scoreTaskTrend);
        out.put("scoreTrend", scoreTrend);
        out.put("byRule", byRule);
        out.put("byTable", byTable);
        out.put("planDistribution", planDist);
        out.put("triggerDistribution", triggerDist);
        out.put("ruleTrend", Map.of("dates", shortDates, "fullDates", fullDates, "series", ruleSeries));
        out.put("tableTrend", Map.of("dates", shortDates, "fullDates", fullDates, "series", tableSeries));
        out.put("dimensionScores", dimensionScores);
        return out;
    }

    // ==================== 质量预警消息中心 ====================
    public List<Map<String, Object>> listQualityAlerts(String status) {
        StringBuilder sql = new StringBuilder(
                "SELECT m.id, m.level, m.title, m.content, m.ref_type, m.ref_id AS report_id, " +
                "m.is_read, m.created_at, " +
                "r.plan_id, r.total_score, r.total_rows, r.error_rows, r.trigger_type, r.executed_at, " +
                "p.name AS plan_name, p.score_threshold " +
                "FROM sys_message m " +
                "LEFT JOIN dq_report r ON m.ref_type = 'DQ_REPORT' AND m.ref_id = r.id " +
                "LEFT JOIN dq_plan p ON r.plan_id = p.id " +
                "WHERE m.category = 'QUALITY_ALERT' ");
        if ("UNREAD".equalsIgnoreCase(status)) {
            sql.append("AND m.is_read = FALSE ");
        } else if ("READ".equalsIgnoreCase(status)) {
            sql.append("AND m.is_read = TRUE ");
        }
        sql.append("ORDER BY m.created_at DESC, m.id DESC LIMIT 100");
        return jdbc.queryForList(sql.toString());
    }

    public Map<String, Object> getQualityAlertDetail(Long alertId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT m.id, m.level, m.title, m.content, m.ref_type, m.ref_id AS report_id, " +
                "m.is_read, m.created_at, " +
                "r.plan_id, r.total_score, r.total_rows, r.error_rows, r.trigger_type, r.duration_ms, " +
                "r.executed_at, r.details_json::text AS details_text, " +
                "p.name AS plan_name, p.score_threshold " +
                "FROM sys_message m " +
                "LEFT JOIN dq_report r ON m.ref_type = 'DQ_REPORT' AND m.ref_id = r.id " +
                "LEFT JOIN dq_plan p ON r.plan_id = p.id " +
                "WHERE m.id = ? AND m.category = 'QUALITY_ALERT'",
                alertId);
        if (rows.isEmpty()) throw new BusinessException(404, "预警消息不存在: " + alertId);
        Map<String, Object> rec = new LinkedHashMap<>(rows.get(0));
        List<Map<String, Object>> details = parseList(rec.remove("details_text"));
        rec.put("reportDetails", details);
        List<String> reasons = rec.get("content") != null
                ? Arrays.stream(rec.get("content").toString().split("；|;"))
                        .map(String::trim).filter(s -> !s.isEmpty()).toList()
                : List.of();
        rec.put("triggerReasons", reasons);
        return rec;
    }

    public void markAlertRead(Long alertId) {
        jdbc.update("UPDATE sys_message SET is_read = TRUE WHERE id = ? AND category = 'QUALITY_ALERT'", alertId);
    }

    public void markAllAlertsRead() {
        jdbc.update("UPDATE sys_message SET is_read = TRUE WHERE category = 'QUALITY_ALERT' AND is_read = FALSE");
    }

    private String classifyDimension(String ruleType) {
        String t = ruleType == null ? "" : ruleType.toUpperCase(Locale.ROOT);
        if (t.contains("NULL") || t.contains("EMPTY") || t.contains("COMPLET")) return "完整性";
        if (t.contains("UNIQUE") || t.contains("DUPLICATE") || t.contains("PK")) return "唯一性";
        if (t.contains("FRESH") || t.contains("TIME") || t.contains("DELAY") || t.contains("LAG")) return "及时性";
        if (t.contains("REGEX") || t.contains("RANGE") || t.contains("BETWEEN") || t.contains("IN_SET")
                || t.contains("ENUM") || t.contains("FORMAT") || t.contains("LENGTH") || t.contains("TYPE")
                || t.contains("EMAIL") || t.contains("PHONE")) return "有效性";
        if (t.contains("CROSS") || t.contains("FOREIGN") || t.contains("REF") || t.contains("COMPARE")
                || t.contains("DRIFT") || t.contains("SCHEMA") || t.contains("COLUMN")) return "一致性";
        return "准确性";
    }

    private long toLong(Object v) {
        if (v == null) return 0L;
        if (v instanceof Number n) return n.longValue();
        try { return Long.parseLong(v.toString().trim()); } catch (Exception e) { return 0L; }
    }

    private double toDouble(Object v, double def) {
        if (v == null) return def;
        if (v instanceof Number n) return n.doubleValue();
        try { return Double.parseDouble(v.toString().trim()); } catch (Exception e) { return def; }
    }

    /**
     * 阶段二联动：按 (datasourceId, tableName) 返回数据门户所需的质量健康摘要（最新评分、时间、待整改数、近7次趋势）
     */
    public Map<String, Object> getTableQualitySummary(Long datasourceId, String tableName) {
        if (datasourceId == null || tableName == null || tableName.isBlank()) return Map.of("monitored", false);

        List<Map<String, Object>> reports = jdbc.queryForList(
                "SELECT r.id AS report_id, r.plan_id, r.total_score, r.executed_at " +
                "FROM dq_report r " +
                "WHERE EXISTS (SELECT 1 FROM jsonb_array_elements(r.details_json) elem " +
                "              WHERE (elem->>'datasourceId')::bigint = ? AND elem->>'tableName' = ?) " +
                "ORDER BY r.executed_at DESC LIMIT 7",
                datasourceId, tableName);

        if (reports.isEmpty()) {
            // 兼容旧报告未含 datasourceId 字段的情况：仅按 tableName 匹配
            reports = jdbc.queryForList(
                    "SELECT r.id AS report_id, r.plan_id, r.total_score, r.executed_at " +
                    "FROM dq_report r " +
                    "WHERE EXISTS (SELECT 1 FROM jsonb_array_elements(r.details_json) elem WHERE elem->>'tableName' = ?) " +
                    "ORDER BY r.executed_at DESC LIMIT 7",
                    tableName);
        }

        if (reports.isEmpty()) {
            return Map.of("monitored", false, "datasourceId", datasourceId, "tableName", tableName);
        }

        Map<String, Object> latest = reports.get(0);
        double latestScore = ((Number) latest.get("total_score")).doubleValue();
        Long openErrs = jdbc.queryForObject(
                "SELECT COUNT(*) FROM dq_error_record WHERE datasource_id = ? AND table_name = ? AND fix_status = 'OPEN'",
                Long.class, datasourceId, tableName);

        List<Double> trend = new ArrayList<>();
        for (int i = reports.size() - 1; i >= 0; i--) {
            trend.add(((Number) reports.get(i).get("total_score")).doubleValue());
        }

        String grade = latestScore >= 95.0 ? "HEALTHY" : (latestScore >= 80.0 ? "WARN" : "RISK");
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("monitored", true);
        res.put("datasourceId", datasourceId);
        res.put("tableName", tableName);
        res.put("latestScore", latestScore);
        res.put("grade", grade);
        res.put("lastCheckedAt", latest.get("executed_at"));
        res.put("latestReportId", latest.get("report_id"));
        res.put("planId", latest.get("plan_id"));
        res.put("openErrors", openErrs != null ? openErrs : 0);
        res.put("trend", trend);
        return res;
    }

    private void validateRuleConfig(String ruleType, Map<String, Object> cfg) {
        if ("CUSTOM_SQL".equals(ruleType)) {
            String sql = String.valueOf(cfg.getOrDefault("sql", ""));
            SqlSafetyChecker.validateReadOnlySelect(sql.replace("${table}", "dq_placeholder_tbl"));
        }
    }

    private Map<String, String> loadColumnTypeMap(Long dsId, String tableName) {
        Map<String, String> map = new HashMap<>();
        try {
            for (Map<String, Object> c : dataSourceService.getTableSchema(dsId, tableName)) {
                if (c.get("name") != null) {
                    map.put(c.get("name").toString().toLowerCase(Locale.ROOT), String.valueOf(c.getOrDefault("type", "")));
                }
            }
        } catch (Exception ignored) {
        }
        return map;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> extractConfig(Object raw) {
        if (raw == null) return Map.of();
        if (raw instanceof Map<?, ?> m) return (Map<String, Object>) m;
        return parseMap(raw);
    }

    private Long parseOptionalLong(Object o) {
        if (o == null || o.toString().isBlank()) return null;
        return Long.parseLong(o.toString().trim());
    }

    private double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private String toJson(Object o) { try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "{}"; } }
    private Map<String, Object> parseMap(Object o) { if (o == null) return Map.of(); try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return Map.of(); } }
    private List<Map<String, Object>> parseList(Object o) { if (o == null) return List.of(); try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); } }
    private List<Long> parseLongList(Object o) {
        if (o == null) return List.of();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); }
    }
}
