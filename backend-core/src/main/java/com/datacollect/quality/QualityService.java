package com.datacollect.quality;

import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.message.MessageService;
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
import java.util.regex.Pattern;

@Service
@Order(70)
public class QualityService implements ApplicationRunner {
    private static final Pattern SAFE_IDENT = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*$");
    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final DataSourceService dataSourceService;
    private final DynamicTableWriter dynamicTableWriter;
    private final MessageService messageService;
    private final TaskSchedulerService schedulerService;

    public QualityService(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            DataSourceService dataSourceService,
            DynamicTableWriter dynamicTableWriter,
            MessageService messageService,
            TaskSchedulerService schedulerService) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.dataSourceService = dataSourceService;
        this.dynamicTableWriter = dynamicTableWriter;
        this.messageService = messageService;
        this.schedulerService = schedulerService;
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
                    "INSERT INTO dq_rule (name, rule_type, config_json, alert_threshold, created_by) VALUES ('字段非空检查', 'NOT_NULL', '{}'::jsonb, 5.0, 1) RETURNING id",
                    Long.class);
            Long r2 = jdbc.queryForObject(
                    "INSERT INTO dq_rule (name, rule_type, config_json, alert_threshold, created_by) VALUES ('订单金额值域检查', 'RANGE', '{\"min\":0,\"max\":100000}'::jsonb, 5.0, 1) RETURNING id",
                    Long.class);
            Long r3 = jdbc.queryForObject(
                    "INSERT INTO dq_rule (name, rule_type, config_json, alert_threshold, created_by) VALUES ('订单编号正则检查', 'REGEX', '{\"pattern\":\"^ORD-\\\\d{4}-\\\\d{4}$\" }'::jsonb, 5.0, 1) RETURNING id",
                    Long.class);
            jdbc.update(
                    "INSERT INTO dq_rule (name, rule_type, config_json, alert_threshold, created_by) VALUES ('邮箱格式校验', 'EMAIL', '{}'::jsonb, 5.0, 1)");

            if (modelId != null && r1 != null && r2 != null && r3 != null) {
                String itemsJson = """
                        [
                          {"datasourceId": %d, "tableName": "demo_orders", "pkColumn": "id", "columnName": "phone", "ruleId": %d, "weight": 40},
                          {"datasourceId": %d, "tableName": "demo_orders", "pkColumn": "id", "columnName": "amount", "ruleId": %d, "weight": 30},
                          {"datasourceId": %d, "tableName": "demo_orders", "pkColumn": "id", "columnName": "order_no", "ruleId": %d, "weight": 30}
                        ]
                        """.formatted(dsId, r1, dsId, r2, dsId, r3);
                jdbc.update(
                        "INSERT INTO dq_plan (name, model_id, items_json, score_threshold, schedule_type, enabled, created_by) " +
                        "VALUES ('订单核心表综合质检方案（示例）', ?, CAST(? AS JSONB), 95.0, 'MANUAL', FALSE, 1)",
                        modelId, itemsJson);
            }
        }
    }

    // ==================== 1. 质量模型、规则、方案 CRUD ====================
    public List<Map<String, Object>> listModels() {
        return jdbc.queryForList("SELECT * FROM dq_model ORDER BY id DESC");
    }

    public Long createModel(Map<String, Object> body, Long userId) {
        Long outDs = body.get("outputDatasourceId") != null ? Long.parseLong(body.get("outputDatasourceId").toString()) : null;
        return jdbc.queryForObject(
                "INSERT INTO dq_model (name, output_datasource_id, output_table, description, created_by) VALUES (?, ?, ?, ?, ?) RETURNING id",
                Long.class, body.get("name"), outDs, body.get("outputTable"), body.getOrDefault("description", ""), userId);
    }

    public List<Map<String, Object>> listRules() {
        return jdbc.queryForList("SELECT * FROM dq_rule ORDER BY id DESC");
    }

    public Long createRule(Map<String, Object> body, Long userId) {
        Double th = body.get("alertThreshold") != null ? Double.parseDouble(body.get("alertThreshold").toString()) : 5.0;
        return jdbc.queryForObject(
                "INSERT INTO dq_rule (name, rule_type, config_json, alert_threshold, created_by) VALUES (?, ?, CAST(? AS JSONB), ?, ?) RETURNING id",
                Long.class, body.get("name"), String.valueOf(body.get("ruleType")).toUpperCase(),
                toJson(body.getOrDefault("config", Map.of())), th, userId);
    }

    public List<Map<String, Object>> listPlans() {
        return jdbc.queryForList(
                "SELECT p.*, m.name AS model_name FROM dq_plan p LEFT JOIN dq_model m ON p.model_id = m.id ORDER BY p.id DESC");
    }

    public Long createPlan(Map<String, Object> body, Long userId) {
        Long modelId = body.get("modelId") != null ? Long.parseLong(body.get("modelId").toString()) : null;
        Double scoreTh = body.get("scoreThreshold") != null ? Double.parseDouble(body.get("scoreThreshold").toString()) : 80.0;
        return jdbc.queryForObject(
                "INSERT INTO dq_plan (name, model_id, items_json, score_threshold, schedule_type, enabled, created_by) " +
                "VALUES (?, ?, CAST(? AS JSONB), ?, 'MANUAL', FALSE, ?) RETURNING id",
                Long.class, body.get("name"), modelId, toJson(body.getOrDefault("items", List.of())), scoreTh, userId);
    }

    public void schedulePlan(Long planId, String scheduleType, String scheduleExpr, boolean enabled) {
        jdbc.update("UPDATE dq_plan SET schedule_type=?, schedule_expr=?, enabled=? WHERE id=?",
                scheduleType.toUpperCase(), scheduleExpr, enabled, planId);
        schedulerService.scheduleQualityJob(planId, scheduleType, scheduleExpr, enabled);
    }

    // ==================== 2. 执行质量方案、输出外部源与阈值预警 ====================
    @SuppressWarnings("unchecked")
    public Map<String, Object> runPlan(Long planId, String triggerType) {
        List<Map<String, Object>> pRows = jdbc.queryForList("SELECT * FROM dq_plan WHERE id = ?", planId);
        if (pRows.isEmpty()) throw new BusinessException(404, "质量方案不存在: " + planId);
        Map<String, Object> plan = pRows.get(0);
        String planName = String.valueOf(plan.get("name"));
        double scoreThreshold = plan.get("score_threshold") != null ? ((Number) plan.get("score_threshold")).doubleValue() : 80.0;
        Long modelId = plan.get("model_id") != null ? ((Number) plan.get("model_id")).longValue() : null;
        Long createdBy = plan.get("created_by") != null ? ((Number) plan.get("created_by")).longValue() : 1L;

        Long instId = jdbc.queryForObject(
                "INSERT INTO task_instance (task_type, task_id, trigger_type, status, started_at) VALUES ('QUALITY', ?, ?, 'RUNNING', NOW()) RETURNING id",
                Long.class, planId, triggerType);

        List<Map<String, Object>> items = parseList(plan.get("items_json"));
        List<Map<String, Object>> itemDetails = new ArrayList<>();
        List<Map<String, Object>> collectedErrors = new ArrayList<>();
        List<String> alerts = new ArrayList<>();

        long sumRows = 0;
        long sumErrors = 0;
        double weightedPass = 0.0;
        double totalWeight = 0.0;

        for (Map<String, Object> item : items) {
            Long dsId = Long.parseLong(item.get("datasourceId").toString());
            String tableName = String.valueOf(item.get("tableName"));
            String pkCol = String.valueOf(item.getOrDefault("pkColumn", "id"));
            String colName = String.valueOf(item.get("columnName"));
            Long ruleId = Long.parseLong(item.get("ruleId").toString());
            double weight = item.get("weight") != null ? Double.parseDouble(item.get("weight").toString()) : 10.0;

            Map<String, Object> rule = jdbc.queryForMap("SELECT * FROM dq_rule WHERE id = ?", ruleId);
            String ruleType = String.valueOf(rule.get("rule_type")).toUpperCase();
            String ruleName = String.valueOf(rule.get("name"));
            Map<String, Object> cfg = parseMap(rule.get("config_json"));
            double ruleAlertTh = rule.get("alert_threshold") != null ? ((Number) rule.get("alert_threshold")).doubleValue() : 5.0;

            Map<String, Object> queryRes = dataSourceService.executeSql(dsId, "SELECT * FROM " + sanitizeIdent(tableName) + " LIMIT 5000");
            List<Map<String, Object>> tableRows = (List<Map<String, Object>>) queryRes.getOrDefault("rows", List.of());

            long total = tableRows.size();
            long errCnt = 0;
            Set<String> seenUnique = new HashSet<>();

            for (Map<String, Object> row : tableRows) {
                Object val = row.get(colName);
                boolean ok = checkRule(ruleType, val, cfg, seenUnique);
                if (!ok) {
                    errCnt++;
                    Object pkVal = row.get(pkCol);
                    Map<String, Object> errRec = new LinkedHashMap<>();
                    errRec.put("datasourceId", dsId);
                    errRec.put("tableName", tableName);
                    errRec.put("pkColumn", pkCol);
                    errRec.put("pkValue", pkVal != null ? pkVal.toString() : "");
                    errRec.put("ruleId", ruleId);
                    errRec.put("columnName", colName);
                    errRec.put("badValue", val != null ? val.toString() : "NULL");
                    errRec.put("rowSnapshot", row);
                    collectedErrors.add(errRec);
                }
            }

            double errRate = total == 0 ? 0.0 : Math.round(errCnt * 10000.0 / total) / 100.0;
            double passRate = Math.max(0.0, 100.0 - errRate);
            sumRows += total;
            sumErrors += errCnt;
            weightedPass += passRate * weight;
            totalWeight += weight;

            itemDetails.add(Map.of(
                    "tableName", tableName,
                    "columnName", colName,
                    "ruleId", ruleId,
                    "ruleName", ruleName,
                    "ruleType", ruleType,
                    "totalRows", total,
                    "errorRows", errCnt,
                    "errorRate", errRate,
                    "passRate", passRate
            ));

            if (errRate > ruleAlertTh) {
                alerts.add(String.format("规则[%s] 表 %s.%s 错误率 %.2f%% 超过阈值 %.2f%%", ruleName, tableName, colName, errRate, ruleAlertTh));
            }
        }

        double totalScore = totalWeight == 0 ? 100.0 : Math.round((weightedPass / totalWeight) * 100.0) / 100.0;
        if (totalScore < scoreThreshold) {
            alerts.add(String.format("方案[%s] 综合评分 %.2f 低于告警阈值 %.2f", planName, totalScore, scoreThreshold));
        }

        Long reportId = jdbc.queryForObject(
                "INSERT INTO dq_report (plan_id, instance_id, total_score, total_rows, error_rows, details_json) " +
                "VALUES (?, ?, ?, ?, ?, CAST(? AS JSONB)) RETURNING id",
                Long.class, planId, instId, totalScore, sumRows, sumErrors, toJson(itemDetails));

        for (Map<String, Object> er : collectedErrors) {
            jdbc.update(
                    "INSERT INTO dq_error_record (report_id, datasource_id, table_name, pk_column, pk_value, rule_id, column_name, bad_value, row_snapshot, fix_status) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS JSONB), 'OPEN')",
                    reportId, er.get("datasourceId"), er.get("tableName"), er.get("pkColumn"), er.get("pkValue"),
                    er.get("ruleId"), er.get("columnName"), er.get("badValue"), toJson(er.get("rowSnapshot")));
        }

        jdbc.update("UPDATE task_instance SET status='SUCCESS', input_rows=?, output_rows=?, finished_at=NOW() WHERE id=?",
                sumRows, sumErrors, instId);

        // 若质量模型配置了外部输出数据源，将质检汇总写入目标表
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
                        "checked_at", Instant.now().toString()
                ), true);
            }
        }

        // 触发预警推送至消息中心
        if (!alerts.isEmpty()) {
            messageService.send(createdBy, "QUALITY_ALERT", "WARN",
                    "数据质量预警: " + planName + " (评分 " + totalScore + ")",
                    String.join("；", alerts), "DQ_REPORT", reportId);
        }

        return Map.of(
                "reportId", reportId,
                "instanceId", instId,
                "planName", planName,
                "totalScore", totalScore,
                "totalRows", sumRows,
                "errorRows", sumErrors,
                "alerts", alerts,
                "details", itemDetails
        );
    }

    private boolean checkRule(String ruleType, Object val, Map<String, Object> cfg, Set<String> seenUnique) {
        String sVal = val == null ? "" : val.toString().trim();
        return switch (ruleType) {
            case "NOT_NULL" -> val != null && !sVal.isEmpty();
            case "RANGE" -> {
                if (sVal.isEmpty()) yield false;
                try {
                    double n = Double.parseDouble(sVal);
                    boolean okMin = cfg.get("min") == null || n >= Double.parseDouble(cfg.get("min").toString());
                    boolean okMax = cfg.get("max") == null || n <= Double.parseDouble(cfg.get("max").toString());
                    yield okMin && okMax;
                } catch (Exception e) { yield false; }
            }
            case "REGEX" -> !sVal.isEmpty() && Pattern.matches(String.valueOf(cfg.getOrDefault("pattern", ".*")), sVal);
            case "EMAIL" -> !sVal.isEmpty() && EMAIL_PATTERN.matcher(sVal).matches();
            case "UNIQUE" -> !sVal.isEmpty() && seenUnique.add(sVal);
            default -> true;
        };
    }

    // ==================== 3. 错误数据整改闭环（在线回写 + 离线导出） ====================
    public List<Map<String, Object>> listErrors(Long reportId, String fixStatus) {
        StringBuilder sql = new StringBuilder(
                "SELECT e.*, r.name AS rule_name, r.rule_type FROM dq_error_record e " +
                "LEFT JOIN dq_rule r ON e.rule_id = r.id WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (reportId != null) { sql.append(" AND e.report_id = ?"); args.add(reportId); }
        if (fixStatus != null && !fixStatus.isBlank()) { sql.append(" AND e.fix_status = ?"); args.add(fixStatus.toUpperCase()); }
        sql.append(" ORDER BY e.id DESC LIMIT 200");
        return jdbc.queryForList(sql.toString(), args.toArray());
    }

    public Map<String, Object> fixErrorOnline(Long errorId, String newValue, Long userId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM dq_error_record WHERE id = ?", errorId);
        if (rows.isEmpty()) throw new BusinessException(404, "异常记录不存在: " + errorId);
        Map<String, Object> er = rows.get(0);
        Long dsId = ((Number) er.get("datasource_id")).longValue();
        String tbl = sanitizeIdent(String.valueOf(er.get("table_name")));
        String col = sanitizeIdent(String.valueOf(er.get("column_name")));
        String pkCol = sanitizeIdent(String.valueOf(er.get("pk_column")));
        String pkVal = String.valueOf(er.get("pk_value"));

        String valExpr = isNumeric(newValue) ? newValue : "'" + esc(newValue) + "'";
        String pkExpr = isNumeric(pkVal) ? pkVal : "'" + esc(pkVal) + "'";
        String updateSql = "UPDATE " + tbl + " SET " + col + " = " + valExpr + " WHERE " + pkCol + " = " + pkExpr;
        dataSourceService.executeSql(dsId, updateSql);

        jdbc.update("UPDATE dq_error_record SET fix_status='FIXED', fixed_value=?, fixed_by=?, fixed_at=NOW() WHERE id=?",
                newValue, userId, errorId);
        return Map.of("fixed", true, "errorId", errorId, "updatedSql", updateSql);
    }

    public byte[] exportErrorsExcel(Long reportId) throws Exception {
        List<Map<String, Object>> errs = listErrors(reportId, null);
        try (Workbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("质量异常待整改数据");
            Row h = sheet.createRow(0);
            String[] cols = {"异常ID", "表名", "主键值", "字段名", "违规规则", "当前异常值", "整改状态"};
            for (int i = 0; i < cols.length; i++) h.createCell(i).setCellValue(cols[i]);
            for (int r = 0; r < errs.size(); r++) {
                Map<String, Object> e = errs.get(r);
                Row row = sheet.createRow(r + 1);
                row.createCell(0).setCellValue(String.valueOf(e.get("id")));
                row.createCell(1).setCellValue(String.valueOf(e.get("table_name")));
                row.createCell(2).setCellValue(String.valueOf(e.get("pk_value")));
                row.createCell(3).setCellValue(String.valueOf(e.get("column_name")));
                row.createCell(4).setCellValue(String.valueOf(e.get("rule_name")));
                row.createCell(5).setCellValue(String.valueOf(e.get("bad_value")));
                row.createCell(6).setCellValue(String.valueOf(e.get("fix_status")));
            }
            wb.write(out);
            return out.toByteArray();
        }
    }

    // ==================== 4. 质量报告与监控大盘 ====================
    public List<Map<String, Object>> listReports(Long planId) {
        if (planId != null) {
            return jdbc.queryForList(
                    "SELECT r.*, p.name AS plan_name FROM dq_report r JOIN dq_plan p ON r.plan_id = p.id WHERE r.plan_id = ? ORDER BY r.executed_at DESC LIMIT 50",
                    planId);
        }
        return jdbc.queryForList(
                "SELECT r.*, p.name AS plan_name FROM dq_report r JOIN dq_plan p ON r.plan_id = p.id ORDER BY r.executed_at DESC LIMIT 50");
    }

    public Map<String, Object> dashboard() {
        Double avgScore = jdbc.queryForObject("SELECT COALESCE(ROUND(AVG(total_score)::numeric, 2), 100) FROM dq_report", Double.class);
        Long planCount = jdbc.queryForObject("SELECT COUNT(*) FROM dq_plan", Long.class);
        Long ruleCount = jdbc.queryForObject("SELECT COUNT(*) FROM dq_rule", Long.class);
        Long reportCount = jdbc.queryForObject("SELECT COUNT(*) FROM dq_report", Long.class);
        Long openErrors = jdbc.queryForObject("SELECT COUNT(*) FROM dq_error_record WHERE fix_status = 'OPEN'", Long.class);

        List<Map<String, Object>> scoreTrend = jdbc.queryForList(
                "SELECT id AS report_id, TO_CHAR(executed_at, 'MM-DD HH24:MI') AS time, total_score AS score, error_rows FROM dq_report ORDER BY executed_at ASC LIMIT 30");
        List<Map<String, Object>> byRule = jdbc.queryForList(
                "SELECT COALESCE(r.name, '未知规则') AS rule_name, r.rule_type, COUNT(e.id) AS error_count " +
                "FROM dq_error_record e LEFT JOIN dq_rule r ON e.rule_id = r.id GROUP BY 1, 2 ORDER BY error_count DESC");
        List<Map<String, Object>> byTable = jdbc.queryForList(
                "SELECT table_name, COUNT(*) AS error_count, SUM(CASE WHEN fix_status='FIXED' THEN 1 ELSE 0 END) AS fixed_count " +
                "FROM dq_error_record GROUP BY table_name ORDER BY error_count DESC");
        List<Map<String, Object>> planDist = jdbc.queryForList(
                "SELECT p.name AS plan_name, COUNT(r.id) AS run_count, COALESCE(ROUND(AVG(r.total_score)::numeric, 2), 0) AS avg_score " +
                "FROM dq_plan p LEFT JOIN dq_report r ON p.id = r.plan_id GROUP BY p.name");

        return Map.of(
                "avgScore", avgScore != null ? avgScore : 100.0,
                "planCount", planCount != null ? planCount : 0,
                "ruleCount", ruleCount != null ? ruleCount : 0,
                "reportCount", reportCount != null ? reportCount : 0,
                "openErrors", openErrors != null ? openErrors : 0,
                "scoreTrend", scoreTrend,
                "byRule", byRule,
                "byTable", byTable,
                "planDistribution", planDist
        );
    }

    private String sanitizeIdent(String s) {
        if (s == null || !SAFE_IDENT.matcher(s.trim()).matches()) throw new BusinessException("非法标识符: " + s);
        return s.trim();
    }

    private boolean isNumeric(String s) { return s != null && s.matches("^-?\\d+(\\.\\d+)?$"); }
    private String esc(String s) { return s.replace("'", "''"); }
    private String toJson(Object o) { try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "{}"; } }
    private Map<String, Object> parseMap(Object o) { if (o == null) return Map.of(); try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return Map.of(); } }
    private List<Map<String, Object>> parseList(Object o) { if (o == null) return List.of(); try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); } }
}
