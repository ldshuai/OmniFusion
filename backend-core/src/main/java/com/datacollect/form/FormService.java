package com.datacollect.form;

import com.alibaba.excel.EasyExcel;
import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.message.MessageService;
import com.datacollect.message.MessageWebSocketHandler;
import com.datacollect.realtime.DynamicTableWriter;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;

@Service
@Order(50)
public class FormService implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final DataSourceService dataSourceService;
    private final FormSchemaValidator validator;
    private final FormTemplateExporter exporter;
    private final DynamicTableWriter tableWriter;
    private final MessageService messageService;
    private final MessageWebSocketHandler wsHandler;

    public FormService(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            DataSourceService dataSourceService,
            FormSchemaValidator validator,
            FormTemplateExporter exporter,
            DynamicTableWriter tableWriter,
            MessageService messageService,
            MessageWebSocketHandler wsHandler) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.dataSourceService = dataSourceService;
        this.validator = validator;
        this.exporter = exporter;
        this.tableWriter = tableWriter;
        this.messageService = messageService;
        this.wsHandler = wsHandler;
    }

    @Override
    public void run(ApplicationArguments args) {
        Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM form_template", Integer.class);
        if (cnt == null || cnt == 0) {
            List<Long> dsIds = jdbc.queryForList("SELECT id FROM ds_datasource ORDER BY id ASC LIMIT 1", Long.class);
            long dsId = dsIds.isEmpty() ? 1L : dsIds.get(0);
            String sampleSchema = """
                    {
                      "version": "1.0",
                      "layout": {"columns": 2},
                      "fields": [
                        {"key": "station_name", "label": "监测站点名称", "widget": "INPUT", "required": true},
                        {"key": "monitor_type", "label": "监测类型", "widget": "SELECT", "required": true, "options": ["气象", "水文", "空气质量", "地质"]},
                        {"key": "temperature", "label": "实测温度(℃)", "widget": "NUMBER", "required": true, "min": -50, "max": 80},
                        {"key": "location", "label": "站点经纬度", "widget": "GEO_POINT", "required": true},
                        {"key": "start_date", "label": "统计开始日期", "widget": "DATE", "required": true},
                        {"key": "end_date", "label": "统计结束日期", "widget": "DATE", "required": true},
                        {"key": "remarks", "label": "巡检备注(富文本)", "widget": "RICHTEXT", "required": false}
                      ],
                      "logicRules": [
                        {"expr": "end_date >= start_date", "message": "统计结束日期不能早于开始日期"}
                      ]
                    }
                    """;
            Long tplId = jdbc.queryForObject(
                    "INSERT INTO form_template (name, mode, datasource_id, target_table, schema_json, created_by) VALUES (?, 'MANUAL', ?, 'form_station_reports', CAST(? AS JSONB), 1) RETURNING id",
                    Long.class, "监测站点月度数据采集表（示例）", dsId, sampleSchema);
            if (tplId != null) {
                jdbc.update(
                        "INSERT INTO form_task (template_id, title, assignee_ids, reviewer_id, deadline, status, created_by) VALUES (?, ?, CAST('[1]' AS JSONB), 1, NOW() + INTERVAL '7 day', 'OPEN', 1)",
                        tplId, "2026年11月监测站点巡检填报任务");
            }
        }
    }

    // ==================== 1. 模板管理 ====================
    public List<Map<String, Object>> listTemplates() {
        return jdbc.queryForList("SELECT * FROM form_template ORDER BY id DESC");
    }

    public Map<String, Object> getTemplate(Long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM form_template WHERE id = ?", id);
        if (rows.isEmpty()) throw new BusinessException(404, "填报模板不存在: " + id);
        Map<String, Object> rec = rows.get(0);
        rec.put("schema", parseMap(rec.get("schema_json")));
        return rec;
    }

    public Long createTemplate(String name, String mode, Long datasourceId, String targetTable, Map<String, Object> schema, Long userId) {
        return jdbc.queryForObject(
                "INSERT INTO form_template (name, mode, datasource_id, target_table, schema_json, created_by) VALUES (?, ?, ?, ?, CAST(? AS JSONB), ?) RETURNING id",
                Long.class, name, mode != null ? mode : "MANUAL", datasourceId, targetTable, toJson(schema), userId);
    }

    public void updateTemplate(Long id, String name, String mode, Long datasourceId, String targetTable, Map<String, Object> schema) {
        jdbc.update("UPDATE form_template SET name=?, mode=?, datasource_id=?, target_table=?, schema_json=CAST(? AS JSONB), updated_at=NOW() WHERE id=?",
                name, mode, datasourceId, targetTable, toJson(schema), id);
    }

    public Map<String, Object> generateSchemaFromDatasource(Long datasourceId, String tableName) {
        List<Map<String, Object>> cols = dataSourceService.getTableSchema(datasourceId, tableName);
        List<Map<String, Object>> fields = new ArrayList<>();
        for (Map<String, Object> col : cols) {
            String colName = String.valueOf(col.get("name"));
            if ("id".equalsIgnoreCase(colName)) continue;
            String colType = String.valueOf(col.get("type")).toUpperCase();
            String widget = colType.contains("INT") || colType.contains("NUM") || colType.contains("DEC") || colType.contains("DOUBLE")
                    ? "NUMBER"
                    : colType.contains("DATE") || colType.contains("TIME") ? "DATE" : "INPUT";
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("key", colName);
            f.put("label", col.get("remarks") != null && !col.get("remarks").toString().isBlank() ? col.get("remarks") : colName);
            f.put("widget", widget);
            f.put("required", Boolean.FALSE.equals(col.get("nullable")));
            fields.add(f);
        }
        return Map.of("version", "1.0", "layout", Map.of("columns", 2), "fields", fields, "logicRules", List.of());
    }

    @SuppressWarnings("unchecked")
    public byte[] exportExcel(Long templateId) throws Exception {
        Map<String, Object> tpl = getTemplate(templateId);
        return exporter.exportExcelTemplate((String) tpl.get("name"), (Map<String, Object>) tpl.get("schema"));
    }

    @SuppressWarnings("unchecked")
    public byte[] exportHtml(Long templateId) throws Exception {
        Map<String, Object> tpl = getTemplate(templateId);
        return exporter.exportOfflineHtml(templateId, (String) tpl.get("name"), (Map<String, Object>) tpl.get("schema"));
    }

    // ==================== 2. 填报任务与在线/离线提交 ====================
    public List<Map<String, Object>> listTasks() {
        return jdbc.queryForList(
                "SELECT t.*, ft.name AS template_name FROM form_task t JOIN form_template ft ON t.template_id = ft.id ORDER BY t.id DESC");
    }

    public Long createTask(Long templateId, String title, List<Long> assigneeIds, Long reviewerId, String deadline, Long userId) {
        Long id = jdbc.queryForObject(
                "INSERT INTO form_task (template_id, title, assignee_ids, reviewer_id, deadline, status, created_by) " +
                "VALUES (?, ?, CAST(? AS JSONB), ?, CAST(? AS TIMESTAMPTZ), 'OPEN', ?) RETURNING id",
                Long.class, templateId, title, toJson(assigneeIds == null ? List.of(1L) : assigneeIds),
                reviewerId != null ? reviewerId : 1L, deadline, userId);
        for (Long uid : (assigneeIds == null ? List.of(1L) : assigneeIds)) {
            messageService.send(uid, "FORM_AUDIT", "INFO", "收到新填报任务: " + title, "请按期完成在线或离线数据填报", "FORM_TASK", id);
        }
        return id;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> submit(Long taskId, String submitMode, Map<String, Object> data, Long userId) {
        List<Map<String, Object>> tasks = jdbc.queryForList("SELECT * FROM form_task WHERE id = ?", taskId);
        if (tasks.isEmpty()) throw new BusinessException(404, "填报任务不存在");
        Long templateId = ((Number) tasks.get(0).get("template_id")).longValue();
        Map<String, Object> tpl = getTemplate(templateId);
        Map<String, Object> schema = (Map<String, Object>) tpl.get("schema");

        List<String> errs = validator.validate(schema, data);
        if (!errs.isEmpty()) {
            throw new BusinessException("数据校验未通过: " + String.join("; ", errs));
        }

        Long subId = jdbc.queryForObject(
                "INSERT INTO form_submission (task_id, template_id, submit_mode, data_json, audit_status, submitted_by) " +
                "VALUES (?, ?, ?, CAST(? AS JSONB), 'PENDING_REVIEW', ?) RETURNING id",
                Long.class, taskId, templateId, submitMode != null ? submitMode : "ONLINE", toJson(data), userId);
        return Map.of("id", subId, "auditStatus", "PENDING_REVIEW");
    }

    public List<Map<String, Object>> listSubmissions(Long taskId, String auditStatus) {
        StringBuilder sql = new StringBuilder(
                "SELECT s.*, ft.name AS template_name, t.title AS task_title " +
                "FROM form_submission s JOIN form_template ft ON s.template_id = ft.id JOIN form_task t ON s.task_id = t.id WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (taskId != null) { sql.append(" AND s.task_id = ?"); args.add(taskId); }
        if (auditStatus != null && !auditStatus.isBlank()) { sql.append(" AND s.audit_status = ?"); args.add(auditStatus.toUpperCase()); }
        sql.append(" ORDER BY s.submitted_at DESC LIMIT 200");
        return jdbc.queryForList(sql.toString(), args.toArray());
    }

    public void auditSubmission(Long subId, boolean approve, String comment, Long auditorId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM form_submission WHERE id = ?", subId);
        if (rows.isEmpty()) throw new BusinessException(404, "填报记录不存在");
        Map<String, Object> sub = rows.get(0);
        String nextStatus = approve ? "APPROVED" : "REJECTED";

        jdbc.update("UPDATE form_submission SET audit_status=?, audit_comment=?, audited_by=?, audited_at=NOW() WHERE id=?",
                nextStatus, comment, auditorId, subId);

        if (approve) {
            Long tplId = ((Number) sub.get("template_id")).longValue();
            Map<String, Object> tpl = getTemplate(tplId);
            if (tpl.get("datasource_id") != null && tpl.get("target_table") != null) {
                Long dsId = ((Number) tpl.get("datasource_id")).longValue();
                String tbl = String.valueOf(tpl.get("target_table"));
                tableWriter.writeRecord(dsId, tbl, parseMap(sub.get("data_json")), true);
            }
        }
        Long submitter = sub.get("submitted_by") != null ? ((Number) sub.get("submitted_by")).longValue() : 1L;
        messageService.send(submitter, "FORM_AUDIT", approve ? "INFO" : "WARN",
                "填报审核" + (approve ? "已通过" : "已驳回") + " (#" + subId + ")",
                comment != null ? comment : "", "FORM_SUBMISSION", subId);
    }

    // ==================== 3. 分类/直接批量导入、进度推送与异常数据 ====================
    @SuppressWarnings("unchecked")
    public Map<String, Object> importDataFile(Long templateId, String importMode, MultipartFile file, Long userId) throws Exception {
        long t0 = System.currentTimeMillis();
        Map<String, Object> tpl = getTemplate(templateId);
        Map<String, Object> schema = (Map<String, Object>) tpl.get("schema");
        String fileName = file.getOriginalFilename() != null ? file.getOriginalFilename() : "import.csv";
        byte[] bytes = file.getBytes();

        List<Map<String, Object>> parsedRows = parseImportFile(fileName, bytes);
        Long jobId = jdbc.queryForObject(
                "INSERT INTO form_import_job (template_id, import_mode, file_name, status, total_rows, created_by) VALUES (?, ?, ?, 'RUNNING', ?, ?) RETURNING id",
                Long.class, templateId, importMode != null ? importMode : "CLASSIFIED", fileName, parsedRows.size(), userId);

        int success = 0;
        int failed = 0;
        Set<String> seenKeys = new HashSet<>();
        Long dsId = tpl.get("datasource_id") != null ? ((Number) tpl.get("datasource_id")).longValue() : null;
        String targetTbl = tpl.get("target_table") != null ? String.valueOf(tpl.get("target_table")) : null;

        for (int i = 0; i < parsedRows.size(); i++) {
            Map<String, Object> row = parsedRows.get(i);
            int rowNo = i + 2;
            List<String> errs = new ArrayList<>(validator.validate(schema, row));
            // 重复主键/首列检查
            String firstVal = row.values().stream().filter(Objects::nonNull).map(Object::toString).findFirst().orElse("");
            if (!firstVal.isBlank() && !seenKeys.add(firstVal)) {
                errs.add("检测到重复主键/标识: " + firstVal);
            }

            if (!errs.isEmpty()) {
                failed++;
                jdbc.update(
                        "INSERT INTO form_import_error (import_job_id, row_no, raw_row_json, error_reason) VALUES (?, ?, CAST(? AS JSONB), ?)",
                        jobId, rowNo, toJson(row), String.join("; ", errs));
            } else {
                success++;
                if (dsId != null && targetTbl != null) {
                    tableWriter.writeRecord(dsId, targetTbl, row, true);
                }
            }
            // 实时推送导入进度
            wsHandler.broadcast(Map.of(
                    "type", "FORM_IMPORT_PROGRESS",
                    "jobId", jobId,
                    "total", parsedRows.size(),
                    "processed", i + 1,
                    "success", success,
                    "failed", failed,
                    "percent", parsedRows.isEmpty() ? 100 : (int) Math.round((i + 1) * 100.0 / parsedRows.size())
            ));
        }

        long dur = System.currentTimeMillis() - t0;
        String status = failed == 0 ? "SUCCESS" : (success > 0 ? "PARTIAL" : "FAILED");
        jdbc.update("UPDATE form_import_job SET status=?, success_rows=?, failed_rows=?, duration_ms=? WHERE id=?",
                status, success, failed, dur, jobId);

        return Map.of("jobId", jobId, "status", status, "totalRows", parsedRows.size(), "successRows", success, "failedRows", failed, "durationMs", dur);
    }

    public List<Map<String, Object>> listImportJobs() {
        return jdbc.queryForList(
                "SELECT j.*, ft.name AS template_name FROM form_import_job j JOIN form_template ft ON j.template_id = ft.id ORDER BY j.created_at DESC LIMIT 50");
    }

    public List<Map<String, Object>> listImportErrors(Long jobId, String keyword) {
        if (keyword != null && !keyword.isBlank()) {
            return jdbc.queryForList(
                    "SELECT * FROM form_import_error WHERE import_job_id = ? AND error_reason ILIKE ? ORDER BY row_no ASC",
                    jobId, "%" + keyword + "%");
        }
        return jdbc.queryForList("SELECT * FROM form_import_error WHERE import_job_id = ? ORDER BY row_no ASC", jobId);
    }

    public byte[] exportImportErrors(Long jobId) throws Exception {
        return exporter.exportErrorExcel(listImportErrors(jobId, null));
    }

    // ==================== 4. 多周期统计 (日/周/月/季/年) ====================
    public Map<String, Object> stats(String granularity) {
        String g = granularity == null ? "day" : granularity.toLowerCase();
        String truncUnit = switch (g) {
            case "week", "month", "quarter", "year" -> g;
            default -> "day";
        };
        Long totalSub = jdbc.queryForObject("SELECT COUNT(*) FROM form_submission", Long.class);
        Long totalImportRows = jdbc.queryForObject("SELECT COALESCE(SUM(success_rows), 0) FROM form_import_job", Long.class);
        List<Map<String, Object>> statusDist = jdbc.queryForList(
                "SELECT audit_status AS status, COUNT(*) AS count FROM form_submission GROUP BY audit_status");
        List<Map<String, Object>> trend = jdbc.queryForList(
                "SELECT TO_CHAR(DATE_TRUNC('" + truncUnit + "', submitted_at), 'YYYY-MM-DD') AS period, COUNT(*) AS count " +
                "FROM form_submission GROUP BY 1 ORDER BY 1 ASC");
        List<Map<String, Object>> ranking = jdbc.queryForList(
                "SELECT COALESCE(u.real_name, u.username, '用户#' || s.submitted_by) AS user_name, COUNT(*) AS count " +
                "FROM form_submission s LEFT JOIN sys_user u ON s.submitted_by = u.id GROUP BY 1 ORDER BY count DESC LIMIT 10");

        return Map.of(
                "granularity", truncUnit,
                "totalSubmissions", totalSub != null ? totalSub : 0,
                "totalImportedRows", totalImportRows != null ? totalImportRows : 0,
                "statusDistribution", statusDist,
                "trend", trend,
                "ranking", ranking
        );
    }

    private List<Map<String, Object>> parseImportFile(String fileName, byte[] bytes) throws Exception {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (fileName.toLowerCase().endsWith(".xlsx") || fileName.toLowerCase().endsWith(".xls")) {
            List<Map<Integer, String>> raw = EasyExcel.read(new ByteArrayInputStream(bytes)).sheet(0).headRowNumber(0).doReadSync();
            if (raw.size() > 1) {
                Map<Integer, String> header = raw.get(0);
                int startRow = raw.size() > 2 && raw.get(1).values().stream().anyMatch(v -> v != null && v.startsWith("* ")) ? 2 : 1;
                for (int r = startRow; r < raw.size(); r++) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (var e : header.entrySet()) row.put(e.getValue(), raw.get(r).get(e.getKey()));
                    rows.add(row);
                }
            }
        } else {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8))) {
                String headLine = br.readLine();
                if (headLine != null) {
                    String[] headers = headLine.replace("\uFEFF", "").split(",", -1);
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (line.isBlank()) continue;
                        List<String> vals = parseCsvLine(line);
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int i = 0; i < headers.length; i++) {
                            row.put(headers[i].trim(), i < vals.size() ? vals.get(i).trim() : null);
                        }
                        rows.add(row);
                    }
                }
            }
        }
        return rows;
    }

    private List<String> parseCsvLine(String line) {
        List<String> res = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"') {
                inQuotes = !inQuotes;
            } else if (c == ',' && !inQuotes) {
                res.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        res.add(cur.toString());
        return res;
    }

    private Map<String, Object> parseMap(Object val) {
        if (val == null) return Map.of();
        try { return objectMapper.readValue(val.toString(), new TypeReference<>() {}); } catch (Exception e) { return Map.of(); }
    }

    private String toJson(Object obj) {
        try { return objectMapper.writeValueAsString(obj); } catch (Exception e) { return "{}"; }
    }
}
