package com.datacollect.form;

import com.datacollect.auth.AuthPrincipal;
import com.alibaba.excel.EasyExcel;
import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.message.MessageService;
import com.datacollect.message.MessageWebSocketHandler;
import com.datacollect.realtime.DynamicTableWriter;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

@Service
@Order(50)
public class FormService implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(FormService.class);
    private static final int MAX_PRECHECK_ERROR_PREVIEW = 200;

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final DataSourceService dataSourceService;
    private final FormSchemaValidator validator;
    private final FormTemplateExporter exporter;
    private final DynamicTableWriter tableWriter;
    private final MessageService messageService;
    private final MessageWebSocketHandler wsHandler;

    private final Map<Long, Map<String, Object>> importProgressMap = new ConcurrentHashMap<>();
    private final ExecutorService importExecutor = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "form-audit-import");
        t.setDaemon(true);
        return t;
    });

    private record PrecheckResult(int errorRowCount, List<Map<String, Object>> errorItems) {}
    private record ParsedFileResult(List<Map<String, Object>> rows, int dataStartRowNo) {}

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

    @PreDestroy
    public void shutdownExecutor() {
        importExecutor.shutdownNow();
    }

    @Override
    public void run(ApplicationArguments args) {
        // 防御性确保批次审核与历史关联列存在（与 V8 迁移脚本保持一致）
        jdbc.execute("ALTER TABLE form_submission ADD COLUMN IF NOT EXISTS record_count INT NOT NULL DEFAULT 1");
        jdbc.execute("ALTER TABLE form_submission ADD COLUMN IF NOT EXISTS source_file_name VARCHAR(255)");
        jdbc.execute("ALTER TABLE form_submission ADD COLUMN IF NOT EXISTS precheck_error_count INT NOT NULL DEFAULT 0");
        jdbc.execute("ALTER TABLE form_submission ADD COLUMN IF NOT EXISTS precheck_errors_json JSONB DEFAULT '[]'::jsonb");
        jdbc.execute("ALTER TABLE form_submission ADD COLUMN IF NOT EXISTS import_job_id BIGINT");

        jdbc.execute("ALTER TABLE form_import_job ADD COLUMN IF NOT EXISTS task_id BIGINT");
        jdbc.execute("ALTER TABLE form_import_job ADD COLUMN IF NOT EXISTS submission_id BIGINT");
        jdbc.execute("ALTER TABLE form_import_job ADD COLUMN IF NOT EXISTS source_mode VARCHAR(24)");
        jdbc.execute("ALTER TABLE form_import_job ADD COLUMN IF NOT EXISTS processed_rows INT NOT NULL DEFAULT 0");

        jdbc.update(
                "UPDATE form_import_job j " +
                "SET task_id = (SELECT MIN(t.id) FROM form_task t WHERE t.template_id = j.template_id) " +
                "WHERE j.task_id IS NULL");
        // 若上次进程意外中断导致残留进行中任务，启动时自动收口为失败，避免前端永久卡在入库中
        jdbc.update("UPDATE form_import_job SET status = 'FAILED' WHERE status = 'RUNNING'");
        jdbc.update("UPDATE form_submission SET audit_status = 'IMPORT_FAILED' WHERE audit_status = 'IMPORTING'");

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

    // ==================== 2. 填报任务与在线/离线/表格提交 ====================
    public List<Map<String, Object>> listTasks() {
        return jdbc.queryForList(
                "SELECT t.*, ft.name AS template_name, " +
                "COALESCE(ij.job_count, 0) AS import_job_count, " +
                "COALESCE(ij.success_rows, 0) AS import_success_rows, " +
                "COALESCE(ij.failed_rows, 0) AS import_failed_rows, " +
                "lj.status AS latest_import_status, " +
                "lj.id AS latest_import_job_id, " +
                "lj.created_at AS latest_import_at, " +
                "COALESCE(ps.pending_audit_count, 0) AS pending_audit_count, " +
                "COALESCE(ps.pending_record_count, 0) AS pending_record_count, " +
                "COALESCE(ps.importing_count, 0) AS importing_count " +
                "FROM form_task t " +
                "JOIN form_template ft ON t.template_id = ft.id " +
                "LEFT JOIN (" +
                "  SELECT task_id, COUNT(*) AS job_count, " +
                "         COALESCE(SUM(success_rows), 0) AS success_rows, " +
                "         COALESCE(SUM(failed_rows), 0) AS failed_rows " +
                "  FROM form_import_job WHERE task_id IS NOT NULL GROUP BY task_id" +
                ") ij ON ij.task_id = t.id " +
                "LEFT JOIN LATERAL (" +
                "  SELECT id, status, created_at FROM form_import_job " +
                "  WHERE task_id = t.id ORDER BY created_at DESC, id DESC LIMIT 1" +
                ") lj ON TRUE " +
                "LEFT JOIN (" +
                "  SELECT task_id, " +
                "         COUNT(*) FILTER (WHERE audit_status = 'PENDING_REVIEW') AS pending_audit_count, " +
                "         COALESCE(SUM(record_count) FILTER (WHERE audit_status = 'PENDING_REVIEW'), 0) AS pending_record_count, " +
                "         COUNT(*) FILTER (WHERE audit_status = 'IMPORTING') AS importing_count " +
                "  FROM form_submission GROUP BY task_id" +
                ") ps ON ps.task_id = t.id " +
                "ORDER BY t.id DESC");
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

    public void archiveTask(Long taskId) {
        int updated = jdbc.update("UPDATE form_task SET status = 'ARCHIVED' WHERE id = ?", taskId);
        if (updated == 0) throw new BusinessException(404, "填报任务不存在");
    }

    public void reopenTask(Long taskId) {
        int updated = jdbc.update("UPDATE form_task SET status = 'OPEN' WHERE id = ?", taskId);
        if (updated == 0) throw new BusinessException(404, "填报任务不存在");
    }

    public Map<String, Object> submit(Long taskId, String submitMode, Map<String, Object> data, Long userId) {
        return submit(taskId, submitMode, null, data, userId);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> submit(Long taskId, String submitMode, String fileName, Map<String, Object> data, Long userId) {
        Map<String, Object> task = requireOpenTask(taskId);
        if (data == null || data.isEmpty()) {
            throw new BusinessException("提交的数据内容不能为空");
        }
        Long templateId = ((Number) task.get("template_id")).longValue();
        Map<String, Object> tpl = getTemplate(templateId);
        Map<String, Object> schema = (Map<String, Object>) tpl.get("schema");
        String mode = (submitMode != null && !submitMode.isBlank()) ? submitMode.toUpperCase() : "ONLINE";
        String resolvedFileName = (fileName != null && !fileName.isBlank())
                ? fileName.trim()
                : ("OFFLINE_HTML".equals(mode) ? "离线数据包.json" : "在线单条填报");

        PrecheckResult precheck = precheckRecords(schema, List.of(data), 1);

        Long subId = jdbc.queryForObject(
                "INSERT INTO form_submission (task_id, template_id, submit_mode, data_json, record_count, source_file_name, precheck_error_count, precheck_errors_json, audit_status, submitted_by) " +
                "VALUES (?, ?, ?, CAST(? AS JSONB), 1, ?, ?, CAST(? AS JSONB), 'PENDING_REVIEW', ?) RETURNING id",
                Long.class,
                taskId, templateId, mode, toJson(data), resolvedFileName,
                precheck.errorRowCount(), toJson(precheck.errorItems()), userId);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("id", subId);
        res.put("taskId", taskId);
        res.put("recordCount", 1);
        res.put("precheckErrorCount", precheck.errorRowCount());
        res.put("auditStatus", "PENDING_REVIEW");
        return res;
    }

    public Map<String, Object> submitBatch(Long taskId, String submitMode, List<Map<String, Object>> records, Long userId) {
        return submitBatch(taskId, submitMode, null, records, userId);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> submitBatch(Long taskId, String submitMode, String fileName, List<Map<String, Object>> records, Long userId) {
        if (records == null || records.isEmpty()) {
            throw new BusinessException("数据包中没有可提交的记录");
        }
        Map<String, Object> task = requireOpenTask(taskId);
        Long templateId = ((Number) task.get("template_id")).longValue();
        Map<String, Object> tpl = getTemplate(templateId);
        Map<String, Object> schema = (Map<String, Object>) tpl.get("schema");
        String mode = (submitMode != null && !submitMode.isBlank()) ? submitMode.toUpperCase() : "OFFLINE_HTML";
        String resolvedFileName = (fileName != null && !fileName.isBlank()) ? fileName.trim() : "离线数据包.json";

        // 不阻断上传：执行预检并标注疑似异常行数，整包生成 1 条批次审核记录
        PrecheckResult precheck = precheckRecords(schema, records, 1);

        Long subId = jdbc.queryForObject(
                "INSERT INTO form_submission (task_id, template_id, submit_mode, data_json, record_count, source_file_name, precheck_error_count, precheck_errors_json, audit_status, submitted_by) " +
                "VALUES (?, ?, ?, CAST(? AS JSONB), ?, ?, ?, CAST(? AS JSONB), 'PENDING_REVIEW', ?) RETURNING id",
                Long.class,
                taskId, templateId, mode, toJson(records), records.size(), resolvedFileName,
                precheck.errorRowCount(), toJson(precheck.errorItems()), userId);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("id", subId);
        res.put("taskId", taskId);
        res.put("count", records.size());
        res.put("recordCount", records.size());
        res.put("precheckErrorCount", precheck.errorRowCount());
        res.put("auditStatus", "PENDING_REVIEW");
        return res;
    }

    // 上传表格（.xlsx / .xls / .csv）：解析并预检，直接生成 1 条待审核记录，审核通过并入库后再写库与关联导入历史
    public Map<String, Object> importDataFile(Long templateId, String importMode, MultipartFile file, Long userId) throws Exception {
        return importDataFile(templateId, null, importMode, file, userId);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> importDataFile(Long templateId, Long taskId, String importMode, MultipartFile file, Long userId) throws Exception {
        Long resolvedTaskId = taskId;
        Long resolvedTemplateId = templateId;

        if (resolvedTaskId != null) {
            Map<String, Object> task = requireOpenTask(resolvedTaskId);
            if (resolvedTemplateId == null) {
                resolvedTemplateId = ((Number) task.get("template_id")).longValue();
            }
        } else if (resolvedTemplateId != null) {
            List<Long> taskIds = jdbc.queryForList(
                    "SELECT id FROM form_task WHERE template_id = ? AND status <> 'ARCHIVED' ORDER BY id DESC LIMIT 1",
                    Long.class, resolvedTemplateId);
            if (!taskIds.isEmpty()) {
                resolvedTaskId = taskIds.get(0);
            }
        }
        if (resolvedTaskId == null) {
            throw new BusinessException("请先关联有效的进行中填报任务后再上传表格");
        }

        Map<String, Object> tpl = getTemplate(resolvedTemplateId);
        Map<String, Object> schema = (Map<String, Object>) tpl.get("schema");
        String fileName = file.getOriginalFilename() != null && !file.getOriginalFilename().isBlank()
                ? file.getOriginalFilename()
                : "batch_upload.xlsx";
        byte[] bytes = file.getBytes();

        ParsedFileResult parsed = parseImportFile(fileName, bytes, schema);
        if (parsed.rows().isEmpty()) {
            throw new BusinessException("上传文件中未解析到有效数据行，请检查表头与数据内容");
        }

        PrecheckResult precheck = precheckRecords(schema, parsed.rows(), parsed.dataStartRowNo());

        Long subId = jdbc.queryForObject(
                "INSERT INTO form_submission (task_id, template_id, submit_mode, data_json, record_count, source_file_name, precheck_error_count, precheck_errors_json, audit_status, submitted_by) " +
                "VALUES (?, ?, 'EXCEL_IMPORT', CAST(? AS JSONB), ?, ?, ?, CAST(? AS JSONB), 'PENDING_REVIEW', ?) RETURNING id",
                Long.class,
                resolvedTaskId, resolvedTemplateId, toJson(parsed.rows()), parsed.rows().size(), fileName,
                precheck.errorRowCount(), toJson(precheck.errorItems()), userId);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("submissionId", subId);
        res.put("taskId", resolvedTaskId);
        res.put("fileName", fileName);
        res.put("totalRows", parsed.rows().size());
        res.put("precheckErrorCount", precheck.errorRowCount());
        res.put("auditStatus", "PENDING_REVIEW");
        return res;
    }

    // ==================== 3. 填报记录审核（批次级）与异步入库进度 ====================
    public List<Map<String, Object>> listSubmissions(Long taskId, String auditStatus) {
        StringBuilder sql = new StringBuilder(
                "SELECT s.id, s.task_id, s.template_id, s.submit_mode, s.audit_status, s.audit_comment, " +
                "s.record_count, s.source_file_name, s.precheck_error_count, s.import_job_id, " +
                "s.submitted_by, s.submitted_at, s.audited_by, s.audited_at, " +
                "ft.name AS template_name, t.title AS task_title, t.reviewer_id, " +
                "COALESCE(u.real_name, u.username, '用户#' || s.submitted_by) AS submitted_by_name, " +
                "j.status AS import_status, j.total_rows AS import_total_rows, " +
                "j.processed_rows AS import_processed_rows, j.success_rows AS import_success_rows, " +
                "j.failed_rows AS import_failed_rows, j.duration_ms AS import_duration_ms " +
                "FROM form_submission s " +
                "JOIN form_template ft ON s.template_id = ft.id " +
                "JOIN form_task t ON s.task_id = t.id " +
                "LEFT JOIN sys_user u ON s.submitted_by = u.id " +
                "LEFT JOIN form_import_job j ON s.import_job_id = j.id " +
                "WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (taskId != null) {
            sql.append(" AND s.task_id = ?");
            args.add(taskId);
        }
        if (auditStatus != null && !auditStatus.isBlank()) {
            sql.append(" AND s.audit_status = ?");
            args.add(auditStatus.toUpperCase());
        }
        sql.append(" ORDER BY s.submitted_at DESC, s.id DESC LIMIT 200");
        List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), args.toArray());

        // 覆盖正在内存执行中的实时进度快照，确保列表加载即刻反映最新进度
        for (Map<String, Object> row : rows) {
            Long sid = ((Number) row.get("id")).longValue();
            Map<String, Object> live = importProgressMap.get(sid);
            if (live != null && "IMPORTING".equals(String.valueOf(row.get("audit_status")))) {
                row.put("import_processed_rows", live.get("processed"));
                row.put("import_success_rows", live.get("success"));
                row.put("import_failed_rows", live.get("failed"));
                row.put("import_total_rows", live.get("total"));
                row.put("import_percent", live.get("percent"));
            }
        }
        return rows;
    }

    public Map<String, Object> getSubmissionDetail(Long subId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT s.id, s.task_id, s.template_id, s.submit_mode, s.audit_status, s.audit_comment, " +
                "s.record_count, s.source_file_name, s.precheck_error_count, " +
                "s.precheck_errors_json::text AS precheck_errors_json, " +
                "s.import_job_id, s.submitted_by, s.submitted_at, s.audited_by, s.audited_at, " +
                "s.data_json::text AS data_json, " +
                "ft.name AS template_name, ft.schema_json::text AS template_schema_json, t.title AS task_title, t.reviewer_id, " +
                "COALESCE(u.real_name, u.username, '用户#' || s.submitted_by) AS submitted_by_name, " +
                "j.status AS import_status, j.total_rows AS import_total_rows, " +
                "j.processed_rows AS import_processed_rows, j.success_rows AS import_success_rows, " +
                "j.failed_rows AS import_failed_rows, j.duration_ms AS import_duration_ms " +
                "FROM form_submission s " +
                "JOIN form_template ft ON s.template_id = ft.id " +
                "JOIN form_task t ON s.task_id = t.id " +
                "LEFT JOIN sys_user u ON s.submitted_by = u.id " +
                "LEFT JOIN form_import_job j ON s.import_job_id = j.id " +
                "WHERE s.id = ?",
                subId);
        if (rows.isEmpty()) throw new BusinessException(404, "填报审核记录不存在: " + subId);
        Map<String, Object> rec = new LinkedHashMap<>(rows.get(0));
        Map<String, Object> live = importProgressMap.get(subId);
        if (live != null) {
            rec.put("liveProgress", live);
        }
        return rec;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> auditSubmission(Long subId, boolean approve, String comment, AuthPrincipal actor) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT s.*, t.reviewer_id, s.data_json::text AS data_json_text FROM form_submission s JOIN form_task t ON t.id=s.task_id WHERE s.id = ?", subId);
        if (rows.isEmpty()) throw new BusinessException(404, "填报审核记录不存在");
        Map<String, Object> sub = rows.get(0);
        Long auditorId = AuthPrincipal.requireReviewer(actor, (Long) sub.get("reviewer_id"));
        String currentStatus = String.valueOf(sub.get("audit_status"));
        Long taskId = ((Number) sub.get("task_id")).longValue();
        Long submitter = sub.get("submitted_by") != null ? ((Number) sub.get("submitted_by")).longValue() : 1L;

        if (!approve) {
            if (!"PENDING_REVIEW".equalsIgnoreCase(currentStatus)) {
                throw new BusinessException("当前记录状态不允许驳回");
            }
            jdbc.update("UPDATE form_submission SET audit_status='REJECTED', audit_comment=?, audited_by=?, audited_at=NOW() WHERE id=?",
                    comment, auditorId, subId);
            messageService.send(submitter, "FORM_AUDIT", "WARN",
                    "填报审核已驳回 (#" + subId + ")",
                    comment != null ? comment : "请核对后重新提交", "FORM_SUBMISSION", subId);
            return Map.of(
                    "submissionId", subId,
                    "taskId", taskId,
                    "auditStatus", "REJECTED"
            );
        }

        // 已在入库中：直接返回当前实时进度，幂等防重复触发
        if ("IMPORTING".equalsIgnoreCase(currentStatus)) {
            return getSubmissionImportProgress(subId);
        }
        if (!"PENDING_REVIEW".equalsIgnoreCase(currentStatus)) {
            throw new BusinessException("该批次审核记录已完成处理，无法重复入库");
        }

        Long tplId = ((Number) sub.get("template_id")).longValue();
        Map<String, Object> tpl = getTemplate(tplId);
        Map<String, Object> schema = (Map<String, Object>) tpl.get("schema");
        String submitMode = sub.get("submit_mode") != null ? String.valueOf(sub.get("submit_mode")) : "ONLINE";
        String sourceFileName = sub.get("source_file_name") != null && !String.valueOf(sub.get("source_file_name")).isBlank()
                ? String.valueOf(sub.get("source_file_name"))
                : defaultSourceFileName(submitMode, subId);

        List<Map<String, Object>> records = extractRecords(sub.get("data_json_text"));
        int totalRows = records.size();

        // 创建关联该任务与该审核批次的导入历史记录（初始 RUNNING）
        Long jobId = jdbc.queryForObject(
                "INSERT INTO form_import_job (template_id, task_id, submission_id, import_mode, source_mode, file_name, status, total_rows, processed_rows, success_rows, failed_rows, duration_ms, created_by) " +
                "VALUES (?, ?, ?, 'AUDIT_IMPORT', ?, ?, 'RUNNING', ?, 0, 0, 0, 0, ?) RETURNING id",
                Long.class, tplId, taskId, subId, submitMode, sourceFileName, totalRows, auditorId);

        // 先将审核记录切换为 IMPORTING 并绑定 import_job_id
        jdbc.update(
                "UPDATE form_submission SET audit_status='IMPORTING', audit_comment=?, audited_by=?, audited_at=NOW(), import_job_id=? WHERE id=?",
                comment, auditorId, jobId, subId);

        Map<String, Object> initialSnapshot = buildProgressPayload(
                subId, jobId, taskId, "RUNNING", "IMPORTING", totalRows, 0, 0, 0, 0L);
        importProgressMap.put(subId, initialSnapshot);
        wsHandler.broadcast(initialSnapshot);

        // 异步逐行校验写库并推送实时进度
        Long dsId = tpl.get("datasource_id") != null ? ((Number) tpl.get("datasource_id")).longValue() : null;
        String targetTbl = tpl.get("target_table") != null ? String.valueOf(tpl.get("target_table")) : null;
        int rowNoOffset = "EXCEL_IMPORT".equalsIgnoreCase(submitMode) ? 2 : 1;

        importExecutor.submit(() -> runAuditImportJob(
                subId, jobId, taskId, submitter, submitMode, sourceFileName,
                schema, dsId, targetTbl, records, rowNoOffset, comment));

        return initialSnapshot;
    }

    private void runAuditImportJob(
            Long subId,
            Long jobId,
            Long taskId,
            Long submitter,
            String submitMode,
            String sourceFileName,
            Map<String, Object> schema,
            Long dsId,
            String targetTbl,
            List<Map<String, Object>> records,
            int rowNoOffset,
            String comment) {
        long t0 = System.currentTimeMillis();
        int total = records.size();
        int success = 0;
        int failed = 0;
        int processed = 0;

        try {
            if (total == 0) {
                finalizeImportJob(subId, jobId, taskId, submitter, sourceFileName, "FAILED", "IMPORT_FAILED", 0, 0, 0, 0, System.currentTimeMillis() - t0, "数据包中无有效记录");
                return;
            }

            Set<String> seenKeys = new HashSet<>();
            // 适度节拍：让小批次也能清晰看到平滑推进的进度条，同时大批次总附加等待不超过 ~1.2s
            long stepDelayMs = total <= 1 ? 160L : (total <= 15 ? 55L : Math.max(8L, Math.min(25L, 1200L / total)));

            for (int i = 0; i < total; i++) {
                Map<String, Object> row = records.get(i);
                int rowNo = i + rowNoOffset;
                List<String> errs = new ArrayList<>(validator.validate(schema, row));

                if (total > 1) {
                    String firstVal = extractPrimaryKeyCandidate(schema, row);
                    if (!firstVal.isBlank() && !seenKeys.add(firstVal)) {
                        errs.add("检测到重复主键/标识: " + firstVal);
                    }
                }

                if (!errs.isEmpty()) {
                    failed++;
                    jdbc.update(
                            "INSERT INTO form_import_error (import_job_id, row_no, raw_row_json, error_reason) VALUES (?, ?, CAST(? AS JSONB), ?)",
                            jobId, rowNo, toJson(row), String.join("; ", errs));
                } else {
                    try {
                        if ("ods_place_manual".equalsIgnoreCase(targetTbl)) {
                            writePlaceManualAndRemediate(row, subId, rowNo);
                        } else if (dsId != null && targetTbl != null && !targetTbl.isBlank()) {
                            tableWriter.writeRecord(dsId, targetTbl, sanitizeRowForDb(schema, row), true);
                        }
                        success++;
                    } catch (Exception writeEx) {
                        failed++;
                        String reason = "写入目标表失败: " + (writeEx.getMessage() != null ? writeEx.getMessage() : writeEx.getClass().getSimpleName());
                        jdbc.update(
                                "INSERT INTO form_import_error (import_job_id, row_no, raw_row_json, error_reason) VALUES (?, ?, CAST(? AS JSONB), ?)",
                                jobId, rowNo, toJson(row), reason);
                    }
                }

                processed = i + 1;
                if (processed % 5 == 0 || processed == total) {
                    jdbc.update(
                            "UPDATE form_import_job SET processed_rows=?, success_rows=?, failed_rows=? WHERE id=?",
                            processed, success, failed, jobId);
                }

                Map<String, Object> snap = buildProgressPayload(
                        subId, jobId, taskId, "RUNNING", "IMPORTING", total, processed, success, failed, System.currentTimeMillis() - t0);
                importProgressMap.put(subId, snap);
                wsHandler.broadcast(snap);

                if (stepDelayMs > 0) {
                    try {
                        Thread.sleep(stepDelayMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }

            long dur = System.currentTimeMillis() - t0;
            String jobStatus = failed == 0 ? "SUCCESS" : (success > 0 ? "PARTIAL_SUCCESS" : "FAILED");
            String finalAuditStatus = failed == 0 ? "APPROVED" : (success > 0 ? "PARTIAL_APPROVED" : "IMPORT_FAILED");
            finalizeImportJob(subId, jobId, taskId, submitter, sourceFileName, jobStatus, finalAuditStatus, total, processed, success, failed, dur, comment);
        } catch (Throwable ex) {
            log.error("Batch audit import failed unexpectedly for submissionId={}", subId, ex);
            long dur = System.currentTimeMillis() - t0;
            try {
                jdbc.update(
                        "INSERT INTO form_import_error (import_job_id, row_no, raw_row_json, error_reason) VALUES (?, ?, CAST(? AS JSONB), ?)",
                        jobId, Math.max(1, processed + 1), "{}", "系统异常中断: " + (ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName()));
            } catch (Exception ignored) {}
            finalizeImportJob(subId, jobId, taskId, submitter, sourceFileName, "FAILED", "IMPORT_FAILED", total, processed, success, Math.max(failed, total - success), dur, comment);
        }
    }

    private void finalizeImportJob(
            Long subId,
            Long jobId,
            Long taskId,
            Long submitter,
            String sourceFileName,
            String jobStatus,
            String finalAuditStatus,
            int total,
            int processed,
            int success,
            int failed,
            long durMs,
            String comment) {
        jdbc.update(
                "UPDATE form_import_job SET status=?, processed_rows=?, success_rows=?, failed_rows=?, duration_ms=? WHERE id=?",
                jobStatus, processed, success, failed, durMs, jobId);
        jdbc.update(
                "UPDATE form_submission SET audit_status=? WHERE id=?",
                finalAuditStatus, subId);

        Map<String, Object> finalSnap = buildProgressPayload(
                subId, jobId, taskId, jobStatus, finalAuditStatus, total, processed, success, failed, durMs);
        importProgressMap.put(subId, finalSnap);
        wsHandler.broadcast(finalSnap);

        String titleSuffix = switch (finalAuditStatus) {
            case "APPROVED" -> "已全部入库";
            case "PARTIAL_APPROVED" -> "已部分入库";
            default -> "入库失败";
        };
        String level = "APPROVED".equals(finalAuditStatus) ? "INFO" : "WARN";
        String msgContent = String.format("批次「%s」处理完成：共 %d 条，成功 %d 条，失败 %d 条%s",
                sourceFileName, total, success, failed,
                (comment != null && !comment.isBlank()) ? "；审核意见：" + comment : "");
        messageService.send(submitter, "FORM_AUDIT", level,
                "填报审核" + titleSuffix + " (#" + subId + ")", msgContent, "FORM_SUBMISSION", subId);
    }

    public Map<String, Object> getSubmissionImportProgress(Long subId) {
        Map<String, Object> cached = importProgressMap.get(subId);
        if (cached != null) {
            return cached;
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT s.id, s.task_id, s.audit_status, s.record_count, s.import_job_id, " +
                "j.status AS job_status, j.total_rows, j.processed_rows, j.success_rows, j.failed_rows, j.duration_ms " +
                "FROM form_submission s LEFT JOIN form_import_job j ON s.import_job_id = j.id WHERE s.id = ?",
                subId);
        if (rows.isEmpty()) throw new BusinessException(404, "填报审核记录不存在: " + subId);
        Map<String, Object> r = rows.get(0);
        Long jobId = r.get("import_job_id") != null ? ((Number) r.get("import_job_id")).longValue() : null;
        Long taskId = ((Number) r.get("task_id")).longValue();
        String auditStatus = String.valueOf(r.get("audit_status"));
        String jobStatus = r.get("job_status") != null ? String.valueOf(r.get("job_status")) : ("IMPORTING".equals(auditStatus) ? "RUNNING" : "IDLE");
        int total = r.get("total_rows") != null ? ((Number) r.get("total_rows")).intValue() : ((Number) r.get("record_count")).intValue();
        int processed = r.get("processed_rows") != null ? ((Number) r.get("processed_rows")).intValue() : ("RUNNING".equals(jobStatus) ? 0 : total);
        int success = r.get("success_rows") != null ? ((Number) r.get("success_rows")).intValue() : 0;
        int failed = r.get("failed_rows") != null ? ((Number) r.get("failed_rows")).intValue() : 0;
        long durMs = r.get("duration_ms") != null ? ((Number) r.get("duration_ms")).longValue() : 0L;
        return buildProgressPayload(subId, jobId, taskId, jobStatus, auditStatus, total, processed, success, failed, durMs);
    }

    private Map<String, Object> buildProgressPayload(
            Long submissionId,
            Long jobId,
            Long taskId,
            String jobStatus,
            String auditStatus,
            int total,
            int processed,
            int success,
            int failed,
            long durationMs) {
        int percent;
        if (!"RUNNING".equalsIgnoreCase(jobStatus) && !"IDLE".equalsIgnoreCase(jobStatus)) {
            percent = 100;
        } else if (total <= 0) {
            percent = 100;
        } else {
            percent = Math.min(100, (int) Math.round(processed * 100.0 / total));
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "FORM_IMPORT_PROGRESS");
        payload.put("submissionId", submissionId);
        payload.put("jobId", jobId);
        payload.put("taskId", taskId);
        payload.put("status", jobStatus);
        payload.put("auditStatus", auditStatus);
        payload.put("total", total);
        payload.put("processed", processed);
        payload.put("success", success);
        payload.put("failed", failed);
        payload.put("percent", percent);
        payload.put("durationMs", durationMs);
        return payload;
    }

    // ==================== 4. 导入历史与异常明细 ====================
    public List<Map<String, Object>> listImportJobs(Long taskId) {
        String baseSql =
                "SELECT j.*, ft.name AS template_name, t.title AS task_title, " +
                "s.audit_status AS submission_audit_status, s.audit_comment AS audit_comment, " +
                "COALESCE(j.source_mode, s.submit_mode, 'EXCEL_IMPORT') AS resolved_source_mode " +
                "FROM form_import_job j " +
                "JOIN form_template ft ON j.template_id = ft.id " +
                "LEFT JOIN form_task t ON j.task_id = t.id " +
                "LEFT JOIN form_submission s ON j.submission_id = s.id ";
        if (taskId != null) {
            return jdbc.queryForList(baseSql + "WHERE j.task_id = ? ORDER BY j.created_at DESC, j.id DESC LIMIT 100", taskId);
        }
        return jdbc.queryForList(baseSql + "ORDER BY j.created_at DESC, j.id DESC LIMIT 100");
    }

    public List<Map<String, Object>> listImportErrors(Long jobId, String keyword) {
        if (keyword != null && !keyword.isBlank()) {
            return jdbc.queryForList(
                    "SELECT id, import_job_id, row_no, raw_row_json::text AS raw_row_json, error_reason FROM form_import_error WHERE import_job_id = ? AND error_reason ILIKE ? ORDER BY row_no ASC",
                    jobId, "%" + keyword + "%");
        }
        return jdbc.queryForList("SELECT id, import_job_id, row_no, raw_row_json::text AS raw_row_json, error_reason FROM form_import_error WHERE import_job_id = ? ORDER BY row_no ASC", jobId);
    }

    public byte[] exportImportErrors(Long jobId) throws Exception {
        return exporter.exportErrorExcel(listImportErrors(jobId, null));
    }

    // ==================== 5. 多周期统计 (日/周/月/季/年) ====================
    public Map<String, Object> stats(String granularity) {
        String g = granularity == null ? "day" : granularity.toLowerCase();
        String truncUnit = switch (g) {
            case "week", "month", "quarter", "year" -> g;
            default -> "day";
        };
        Long totalSub = jdbc.queryForObject("SELECT COUNT(*) FROM form_submission", Long.class);
        Long totalRecords = jdbc.queryForObject("SELECT COALESCE(SUM(record_count), 0) FROM form_submission", Long.class);
        Long pendingCount = jdbc.queryForObject("SELECT COUNT(*) FROM form_submission WHERE audit_status = 'PENDING_REVIEW'", Long.class);
        Long totalImportRows = jdbc.queryForObject("SELECT COALESCE(SUM(success_rows), 0) FROM form_import_job", Long.class);
        Long totalFailedRows = jdbc.queryForObject("SELECT COALESCE(SUM(failed_rows), 0) FROM form_import_job", Long.class);

        long okRows = totalImportRows != null ? totalImportRows : 0L;
        long failRows = totalFailedRows != null ? totalFailedRows : 0L;
        double importPassRate = (okRows + failRows) > 0
                ? Math.round(okRows * 1000.0 / (okRows + failRows)) / 10.0
                : 100.0;

        List<Map<String, Object>> statusDist = jdbc.queryForList(
                "SELECT audit_status AS status, COUNT(*) AS count, COALESCE(SUM(record_count), 0) AS records " +
                "FROM form_submission GROUP BY audit_status ORDER BY count DESC");

        List<Map<String, Object>> modeDist = jdbc.queryForList(
                "SELECT CASE " +
                "  WHEN UPPER(submit_mode) = 'EXCEL_IMPORT' THEN 'EXCEL_IMPORT' " +
                "  WHEN UPPER(submit_mode) IN ('OFFLINE', 'OFFLINE_HTML') THEN 'OFFLINE_HTML' " +
                "  ELSE 'ONLINE' END AS mode, " +
                "COUNT(*) AS count, COALESCE(SUM(record_count), 0) AS records " +
                "FROM form_submission GROUP BY 1 ORDER BY records DESC, count DESC");

        List<Map<String, Object>> trend = jdbc.queryForList(
                "SELECT TO_CHAR(DATE_TRUNC('" + truncUnit + "', submitted_at), 'YYYY-MM-DD') AS period, " +
                "COUNT(*) AS count, COALESCE(SUM(record_count), 0) AS records " +
                "FROM form_submission GROUP BY 1 ORDER BY 1 ASC");

        String domainCaseSql =
                "CASE " +
                "  WHEN COALESCE(t.title, '') || COALESCE(ft.name, '') ~ '测绘地理|控制点|岸线' THEN '测绘地理' " +
                "  WHEN COALESCE(t.title, '') || COALESCE(ft.name, '') ~ '气象水文|风浪|潮位|海流' THEN '气象水文' " +
                "  WHEN COALESCE(t.title, '') || COALESCE(ft.name, '') ~ '电磁频谱|辐射源|频段' THEN '电磁频谱' " +
                "  WHEN COALESCE(t.title, '') || COALESCE(ft.name, '') ~ '导航视频|北斗|GNSS|航拍|视频' THEN '导航视频' " +
                "  WHEN COALESCE(t.title, '') || COALESCE(ft.name, '') ~ '过航' THEN '过航专题' " +
                "  ELSE '通用监测' END";

        List<Map<String, Object>> domainQuality = jdbc.queryForList(
                "WITH sub_agg AS (" +
                "  SELECT " + domainCaseSql + " AS domain, COUNT(*) AS batches, COALESCE(SUM(s.record_count), 0) AS submitted_records " +
                "  FROM form_submission s JOIN form_task t ON s.task_id = t.id JOIN form_template ft ON s.template_id = ft.id " +
                "  GROUP BY 1" +
                "), imp_agg AS (" +
                "  SELECT " + domainCaseSql + " AS domain, COALESCE(SUM(j.success_rows), 0) AS success_rows, COALESCE(SUM(j.failed_rows), 0) AS failed_rows " +
                "  FROM form_import_job j LEFT JOIN form_task t ON j.task_id = t.id JOIN form_template ft ON j.template_id = ft.id " +
                "  GROUP BY 1" +
                ") " +
                "SELECT COALESCE(s.domain, i.domain) AS domain, " +
                "COALESCE(s.batches, 0) AS batches, " +
                "COALESCE(s.submitted_records, 0) AS submitted_records, " +
                "COALESCE(i.success_rows, 0) AS success_rows, " +
                "COALESCE(i.failed_rows, 0) AS failed_rows " +
                "FROM sub_agg s FULL OUTER JOIN imp_agg i ON s.domain = i.domain " +
                "ORDER BY (COALESCE(i.success_rows, 0) + COALESCE(s.submitted_records, 0)) DESC");

        List<Map<String, Object>> taskRanking = jdbc.queryForList(
                "SELECT t.id AS task_id, t.title AS task_title, " +
                "COUNT(DISTINCT s.id) AS batches, " +
                "COALESCE(SUM(s.record_count), 0) AS records, " +
                "COALESCE((SELECT SUM(j.success_rows) FROM form_import_job j WHERE j.task_id = t.id), 0) AS success_rows, " +
                "COALESCE((SELECT SUM(j.failed_rows) FROM form_import_job j WHERE j.task_id = t.id), 0) AS failed_rows " +
                "FROM form_task t LEFT JOIN form_submission s ON s.task_id = t.id " +
                "GROUP BY t.id, t.title " +
                "HAVING COUNT(s.id) > 0 OR EXISTS (SELECT 1 FROM form_import_job j WHERE j.task_id = t.id) " +
                "ORDER BY (COALESCE(SUM(s.record_count), 0) + COALESCE((SELECT SUM(j.success_rows) FROM form_import_job j WHERE j.task_id = t.id), 0)) DESC " +
                "LIMIT 8");

        List<Map<String, Object>> ranking = jdbc.queryForList(
                "SELECT COALESCE(u.real_name, u.username, '用户#' || s.submitted_by) AS user_name, COUNT(*) AS count " +
                "FROM form_submission s LEFT JOIN sys_user u ON s.submitted_by = u.id GROUP BY 1 ORDER BY count DESC LIMIT 10");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("granularity", truncUnit);
        result.put("totalSubmissions", totalSub != null ? totalSub : 0L);
        result.put("totalRecords", totalRecords != null ? totalRecords : 0L);
        result.put("pendingCount", pendingCount != null ? pendingCount : 0L);
        result.put("totalImportedRows", okRows);
        result.put("totalFailedRows", failRows);
        result.put("importPassRate", importPassRate);
        result.put("statusDistribution", statusDist);
        result.put("modeDistribution", modeDist);
        result.put("trend", trend);
        result.put("domainQuality", domainQuality);
        result.put("taskRanking", taskRanking);
        result.put("ranking", ranking);
        return result;
    }

    // ==================== 内部工具方法 ====================
    private Map<String, Object> requireOpenTask(Long taskId) {
        List<Map<String, Object>> tasks = jdbc.queryForList("SELECT * FROM form_task WHERE id = ?", taskId);
        if (tasks.isEmpty()) throw new BusinessException(404, "填报任务不存在");
        if ("ARCHIVED".equalsIgnoreCase(String.valueOf(tasks.get(0).get("status")))) {
            throw new BusinessException("该填报任务已归档，无法继续提交");
        }
        return tasks.get(0);
    }

    private PrecheckResult precheckRecords(Map<String, Object> schema, List<Map<String, Object>> records, int rowNoOffset) {
        int errorRowCount = 0;
        List<Map<String, Object>> previewErrors = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();
        boolean checkDuplicates = records.size() > 1;

        for (int i = 0; i < records.size(); i++) {
            Map<String, Object> row = records.get(i);
            List<String> errs = new ArrayList<>(validator.validate(schema, row));
            if (checkDuplicates) {
                String firstVal = extractPrimaryKeyCandidate(schema, row);
                if (!firstVal.isBlank() && !seenKeys.add(firstVal)) {
                    errs.add("检测到重复主键/标识: " + firstVal);
                }
            }
            if (!errs.isEmpty()) {
                errorRowCount++;
                if (previewErrors.size() < MAX_PRECHECK_ERROR_PREVIEW) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("rowIndex", i);
                    item.put("rowNo", i + rowNoOffset);
                    item.put("reason", String.join("; ", errs));
                    previewErrors.add(item);
                }
            }
        }
        return new PrecheckResult(errorRowCount, previewErrors);
    }

    @SuppressWarnings("unchecked")
    private String extractPrimaryKeyCandidate(Map<String, Object> schema, Map<String, Object> row) {
        if (row == null || row.isEmpty()) return "";
        if (schema != null && schema.get("fields") instanceof List<?> fields && !fields.isEmpty()) {
            Object first = fields.get(0);
            if (first instanceof Map<?, ?> fm && fm.get("key") != null) {
                Object val = row.get(String.valueOf(fm.get("key")));
                if (val != null && !val.toString().isBlank()) {
                    return val.toString().trim();
                }
            }
        }
        return row.values().stream()
                .filter(Objects::nonNull)
                .map(Object::toString)
                .map(String::trim)
                .filter(s -> !s.isBlank())
                .findFirst()
                .orElse("");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> sanitizeRowForDb(Map<String, Object> schema, Map<String, Object> rawRow) {
        Map<String, String> widgetByKey = new HashMap<>();
        if (schema != null && schema.get("fields") instanceof List<?> fields) {
            for (Object o : fields) {
                if (o instanceof Map<?, ?> fm && fm.get("key") != null) {
                    widgetByKey.put(String.valueOf(fm.get("key")),
                            fm.get("widget") != null ? String.valueOf(fm.get("widget")).toUpperCase() : "INPUT");
                }
            }
        }
        Map<String, Object> clean = new LinkedHashMap<>();
        for (var entry : rawRow.entrySet()) {
            String key = entry.getKey();
            if (key == null || key.isBlank()) continue;
            Object val = entry.getValue();
            if (val == null) {
                clean.put(key, null);
                continue;
            }
            if (val instanceof Collection<?> col) {
                String joined = col.stream().filter(Objects::nonNull).map(Object::toString).collect(Collectors.joining(","));
                clean.put(key, joined.isBlank() ? null : joined);
                continue;
            }
            if (val instanceof String s) {
                String trimmed = s.trim();
                if (trimmed.isEmpty()) {
                    clean.put(key, null);
                    continue;
                }
                if ("NUMBER".equals(widgetByKey.get(key))) {
                    try {
                        clean.put(key, Double.parseDouble(trimmed));
                        continue;
                    } catch (NumberFormatException ignored) {}
                }
                clean.put(key, trimmed);
                continue;
            }
            clean.put(key, val);
        }
        return clean;
    }

    private String defaultSourceFileName(String submitMode, Long subId) {
        if ("OFFLINE_HTML".equalsIgnoreCase(submitMode) || "OFFLINE".equalsIgnoreCase(submitMode)) {
            return "离线数据包_#" + subId + ".json";
        }
        if ("EXCEL_IMPORT".equalsIgnoreCase(submitMode)) {
            return "表格批次_#" + subId + ".xlsx";
        }
        return "在线填报_#" + subId;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> extractRecords(Object rawJson) {
        if (rawJson == null) return List.of();
        try {
            Object parsed = objectMapper.readValue(rawJson.toString(), Object.class);
            if (parsed instanceof List<?> list) {
                List<Map<String, Object>> out = new ArrayList<>();
                for (Object item : list) {
                    if (item instanceof Map<?, ?> m) {
                        out.add((Map<String, Object>) m);
                    }
                }
                return out;
            }
            if (parsed instanceof Map<?, ?> m) {
                Object inner = m.get("records");
                if (inner instanceof List<?> list) {
                    List<Map<String, Object>> out = new ArrayList<>();
                    for (Object item : list) {
                        if (item instanceof Map<?, ?> im) {
                            out.add((Map<String, Object>) im);
                        }
                    }
                    return out;
                }
                return List.of((Map<String, Object>) m);
            }
        } catch (Exception e) {
            log.warn("Failed to parse submission data_json", e);
        }
        return List.of();
    }

    @SuppressWarnings("unchecked")
    private ParsedFileResult parseImportFile(String fileName, byte[] bytes, Map<String, Object> schema) throws Exception {
        // 同时建立 label -> key 与 "* label" -> key 的映射，兼容用户使用中文列头或字段英文 key
        Map<String, String> labelToKey = new HashMap<>();
        Set<String> schemaLabels = new HashSet<>();
        if (schema != null && schema.get("fields") instanceof List<?> fList) {
            for (Object o : fList) {
                if (o instanceof Map<?, ?> fm && fm.get("key") != null) {
                    String key = String.valueOf(fm.get("key")).trim();
                    labelToKey.put(key, key);
                    if (fm.get("label") != null) {
                        String label = String.valueOf(fm.get("label")).trim();
                        schemaLabels.add(label);
                        labelToKey.put(label, key);
                        labelToKey.put("* " + label, key);
                        labelToKey.put("*" + label, key);
                    }
                }
            }
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        int dataStartRowNo = 2;

        if (fileName.toLowerCase().endsWith(".xlsx") || fileName.toLowerCase().endsWith(".xls")) {
            List<Map<Integer, String>> raw = EasyExcel.read(new ByteArrayInputStream(bytes)).sheet(0).headRowNumber(0).doReadSync();
            if (raw.size() > 1) {
                Map<Integer, String> header = raw.get(0);
                boolean secondRowIsLabel = raw.size() > 2 && raw.get(1).values().stream().anyMatch(v -> {
                    if (v == null) return false;
                    String s = v.trim();
                    return s.startsWith("* ") || schemaLabels.contains(s);
                });
                int startRow = secondRowIsLabel ? 2 : 1;
                dataStartRowNo = startRow + 1;
                for (int r = startRow; r < raw.size(); r++) {
                    Map<Integer, String> rawRow = raw.get(r);
                    boolean allBlank = rawRow.values().stream().allMatch(v -> v == null || v.isBlank());
                    if (allBlank) continue;
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (var e : header.entrySet()) {
                        String colHead = e.getValue() != null ? e.getValue().trim() : "";
                        if (colHead.isEmpty()) continue;
                        String mappedKey = labelToKey.getOrDefault(colHead, colHead);
                        row.put(mappedKey, rawRow.get(e.getKey()));
                    }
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
                            String colHead = headers[i].trim();
                            if (colHead.isEmpty()) continue;
                            String mappedKey = labelToKey.getOrDefault(colHead, colHead);
                            row.put(mappedKey, i < vals.size() ? vals.get(i).trim() : null);
                        }
                        rows.add(row);
                    }
                }
            }
        }
        return new ParsedFileResult(rows, dataStartRowNo);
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

    private void writePlaceManualAndRemediate(Map<String, Object> row, Long subId, int rowNo) {
        String sourceId = row.get("source_id") != null && !row.get("source_id").toString().isBlank()
                ? row.get("source_id").toString().trim()
                : ("manual-" + subId + "-" + rowNo);
        Long originQuarantineId = null;
        if (row.get("origin_quarantine_id") != null && !row.get("origin_quarantine_id").toString().isBlank()) {
            try { originQuarantineId = Long.parseLong(row.get("origin_quarantine_id").toString().trim()); } catch (Exception ignored) {}
        }
        String nameZh = row.get("name_zh") != null ? row.get("name_zh").toString().trim() : "";
        String primaryName = row.get("primary_name") != null && !row.get("primary_name").toString().isBlank()
                ? row.get("primary_name").toString().trim() : nameZh;
        if (nameZh.isBlank()) nameZh = primaryName;

        // 解析 aliases (支持数组、JSON 数组字符串或逗号分隔字符串)
        List<String> aliasList = new ArrayList<>();
        Object rawAliases = row.get("aliases");
        if (rawAliases instanceof Collection<?> col) {
            for (Object o : col) if (o != null && !o.toString().isBlank()) aliasList.add(o.toString().trim());
        } else if (rawAliases != null && !rawAliases.toString().isBlank()) {
            String s = rawAliases.toString().trim();
            if (s.startsWith("[")) {
                try {
                    List<String> parsed = objectMapper.readValue(s, new TypeReference<>() {});
                    for (String a : parsed) if (a != null && !a.isBlank()) aliasList.add(a.trim());
                } catch (Exception ignored) {}
            } else {
                for (String a : s.split("[,，;；]")) if (!a.isBlank()) aliasList.add(a.trim());
            }
        }

        // 解析经纬度 (兼容 lon/lat 或 GEO_POINT location)
        Double lon = parseDoubleObj(row.get("lon"));
        Double lat = parseDoubleObj(row.get("lat"));
        if ((lon == null || lat == null) && row.get("location") != null) {
            Object loc = row.get("location");
            if (loc instanceof Map<?, ?> m) {
                lon = parseDoubleObj(m.get("lon") != null ? m.get("lon") : m.get("lng"));
                lat = parseDoubleObj(m.get("lat"));
            } else {
                String[] parts = loc.toString().split("[,\\s]+");
                if (parts.length >= 2) {
                    lon = parseDoubleObj(parts[0]);
                    lat = parseDoubleObj(parts[1]);
                }
            }
        }
        if (lon == null || lat == null) {
            throw new IllegalArgumentException("缺少有效经纬度 (lon/lat 或 location)");
        }

        String catGroup = row.get("category_group") != null && !row.get("category_group").toString().isBlank()
                ? row.get("category_group").toString().trim() : "settlement";
        String catCode = row.get("category_code") != null && !row.get("category_code").toString().isBlank()
                ? row.get("category_code").toString().trim() : "unspecified_" + catGroup;
        String catName = row.get("category_name") != null && !row.get("category_name").toString().isBlank()
                ? row.get("category_name").toString().trim() : catGroup;
        String objStatus = row.get("object_status") != null && !row.get("object_status").toString().isBlank()
                ? row.get("object_status").toString().trim() : "active";
        int displayTier = 6;
        if (row.get("display_tier") != null && !row.get("display_tier").toString().isBlank()) {
            try { displayTier = Integer.parseInt(row.get("display_tier").toString().trim()); } catch (Exception ignored) {}
        }

        jdbc.update("""
                INSERT INTO ods_place_manual (
                    source_id, origin_quarantine_id, name_zh, primary_name, aliases,
                    category_group, category_code, category_name, object_status, display_tier,
                    lon, lat, properties, audit_status, updated_at
                ) VALUES (?, ?, ?, ?, CAST(? AS JSONB), ?, ?, ?, ?, ?, ?, ?, CAST(? AS JSONB), 'APPROVED', NOW())
                ON CONFLICT (source_id) DO UPDATE SET
                    origin_quarantine_id = EXCLUDED.origin_quarantine_id,
                    name_zh = EXCLUDED.name_zh,
                    primary_name = EXCLUDED.primary_name,
                    aliases = EXCLUDED.aliases,
                    category_group = EXCLUDED.category_group,
                    category_code = EXCLUDED.category_code,
                    category_name = EXCLUDED.category_name,
                    object_status = EXCLUDED.object_status,
                    display_tier = EXCLUDED.display_tier,
                    lon = EXCLUDED.lon,
                    lat = EXCLUDED.lat,
                    properties = EXCLUDED.properties,
                    audit_status = 'APPROVED',
                    updated_at = NOW()
                """,
                sourceId, originQuarantineId, nameZh, primaryName, toJson(aliasList),
                catGroup, catCode, catName, objStatus, displayTier,
                lon, lat, toJson(Map.of("submissionId", subId, "rowNo", rowNo)));

        if (originQuarantineId != null && originQuarantineId > 0) {
            jdbc.update("UPDATE dq_place_quarantine SET remediation_status = 'FIXED' WHERE id = ?", originQuarantineId);
        }
    }

    private Double parseDoubleObj(Object o) {
        if (o == null || o.toString().isBlank()) return null;
        try { return Double.parseDouble(o.toString().trim()); } catch (Exception e) { return null; }
    }

    private Map<String, Object> parseMap(Object val) {
        if (val == null) return Map.of();
        try { return objectMapper.readValue(val.toString(), new TypeReference<>() {}); } catch (Exception e) { return Map.of(); }
    }

    private String toJson(Object obj) {
        try { return objectMapper.writeValueAsString(obj); } catch (Exception e) { return "{}"; }
    }
}
