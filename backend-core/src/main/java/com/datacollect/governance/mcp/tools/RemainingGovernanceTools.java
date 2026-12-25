package com.datacollect.governance.mcp.tools;

import com.datacollect.ai.AiCatalogService;
import com.datacollect.ai.AiQualityService;
import com.datacollect.ai.interaction.DraftService;
import com.datacollect.auth.AuthPrincipal;
import com.datacollect.auth.AuthService;
import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.datasource.FileResourceService;
import com.datacollect.etl.DagModels;
import com.datacollect.etl.DagValidator;
import com.datacollect.etl.DuckDbEtlEngine;
import com.datacollect.etl.GraphPatchService;
import com.datacollect.form.FormService;
import com.datacollect.governance.mcp.ToolRegistry;
import com.datacollect.quality.QualityService;
import com.datacollect.service.DataServiceHubService;
import com.datacollect.service.delivery.DeliveryExportService;
import com.datacollect.service.monitor.ServiceMonitorAlertService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * 为其余 MCP 治理工具绑定业务服务。
 */
@Component
public class RemainingGovernanceTools {

    private static final int MAX_INLINE_PREVIEW_BYTES = 64 * 1024;

    private final ToolRegistry registry;
    private final DataSourceService dataSourceService;
    private final FileResourceService fileResourceService;
    private final DagValidator dagValidator;
    private final DuckDbEtlEngine duckDbEtlEngine;
    private final GraphPatchService graphPatchService;
    private final FormService formService;
    private final QualityService qualityService;
    private final AiQualityService aiQualityService;
    private final DataServiceHubService hubService;
    private final ServiceMonitorAlertService monitorService;
    private final DeliveryExportService exportService;
    private final AiCatalogService aiCatalogService;
    private final DraftService draftService;
    private final AuthService authService;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public RemainingGovernanceTools(
            ToolRegistry registry,
            DataSourceService dataSourceService,
            FileResourceService fileResourceService,
            DagValidator dagValidator,
            DuckDbEtlEngine duckDbEtlEngine,
            GraphPatchService graphPatchService,
            FormService formService,
            QualityService qualityService,
            AiQualityService aiQualityService,
            DataServiceHubService hubService,
            ServiceMonitorAlertService monitorService,
            DeliveryExportService exportService,
            AiCatalogService aiCatalogService,
            DraftService draftService,
            AuthService authService,
            JdbcTemplate jdbc,
            ObjectMapper objectMapper
    ) {
        this.registry = registry;
        this.dataSourceService = dataSourceService;
        this.fileResourceService = fileResourceService;
        this.dagValidator = dagValidator;
        this.duckDbEtlEngine = duckDbEtlEngine;
        this.graphPatchService = graphPatchService;
        this.formService = formService;
        this.qualityService = qualityService;
        this.aiQualityService = aiQualityService;
        this.hubService = hubService;
        this.monitorService = monitorService;
        this.exportService = exportService;
        this.aiCatalogService = aiCatalogService;
        this.draftService = draftService;
        this.authService = authService;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    @SuppressWarnings("unchecked")
    public void register() {
        // ---- Stage 7: 数据源写入/即席测试 & 文件上传/下载/预览 (6) ----
        registry.registerHandler("datasource_create", (ctx, args) -> {
            Map<String, Object> payload = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"), "datasource_create");
            DataSourceConfigDto.SaveRequest req = toSaveRequest(payload);
            Long id = dataSourceService.create(req, ctx.ownerId());
            return Map.of("id", id, "name", req.name());
        });
        registry.registerHandler("datasource_update", (ctx, args) -> {
            long id = reqLong(args, "id");
            Map<String, Object> payload = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"), "datasource_update");
            dataSourceService.update(id, toSaveRequest(payload));
            return Map.of("id", id, "updated", true);
        });
        registry.registerHandler("datasource_test_adhoc", (ctx, args) -> {
            Map<String, Object> payload = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"), "datasource_test_adhoc");
            return dataSourceService.testAdhoc(toSaveRequest(payload));
        });

        registry.registerHandler("file_upload", (ctx, args) -> {
            MultipartFile file = resolveFileRef(ctx.ownerId(), ctx.scopeRef(), reqStr(args, "fileRef"));
            Map<String, Object> uploaded = fileResourceService.upload(file, optStr(args, "folderPath"), ctx.ownerId());
            Map<String, Object> out = new LinkedHashMap<>(uploaded);
            if (uploaded.get("id") != null) {
                out.put("resourceRef", "file:" + uploaded.get("id"));
            }
            return out;
        });
        registry.registerHandler("file_download", (ctx, args) -> {
            long id = reqLong(args, "id");
            Map<String, Object> rec = fileResourceService.getById(id);
            byte[] bytes = readLimited(fileResourceService.openStream(rec), MAX_INLINE_PREVIEW_BYTES);
            return Map.of(
                    "id", id,
                    "fileName", rec.getOrDefault("file_name", rec.getOrDefault("original_name", "")),
                    "downloadUrl", "/api/files/" + id + "/download",
                    "inlineBase64", Base64.getEncoder().encodeToString(bytes),
                    "inlineBytes", bytes.length
            );
        });
        registry.registerHandler("file_preview", (ctx, args) -> {
            long id = reqLong(args, "id");
            Map<String, Object> rec = fileResourceService.getById(id);
            return FilePreviewHelper.buildPreview(id, rec, args, () -> fileResourceService.openStream(rec));
        });

        // ---- Stage 8: ETL 预览与结构化改图 (3) ----
        registry.registerHandler("etl_preview_pipeline", (ctx, args) -> {
            DagModels.DagDefinition dag = graphPatchService.resolveDag(ctx.ownerId(), reqStr(args, "dagRef"));
            int limit = args.get("limit") instanceof Number n ? Math.min(200, Math.max(1, n.intValue())) : 50;
            var plan = dagValidator.plan(dag, "LOCAL");
            if (!plan.validation().valid()) {
                return Map.of("valid", false, "validation", plan.validation());
            }
            var result = duckDbEtlEngine.execute(plan.resolvedDag(), true, limit, null);
            return Map.of("valid", true, "validation", plan.validation(), "result", EtlReceipt.project(result, args));
        });
        registry.registerHandler("etl_new_dag", (ctx, args) -> {
            List<?> nodes = args.get("nodes") instanceof List<?> nl ? nl : List.of();
            List<?> edges = args.get("edges") instanceof List<?> el ? el : List.of();
            Map<String, Object> created = graphPatchService.create(ctx.ownerId(), nodes, edges);
            return projectDagReceipt(created, Boolean.TRUE.equals(args.get("includeDag")));
        });
        registry.registerHandler("etl_apply_patch", (ctx, args) -> {
            String dagRef = reqStr(args, "dagRef");
            List<Map<String, Object>> changes = args.get("changes") instanceof List<?> l
                    ? (List<Map<String, Object>>) l : List.of();
            Map<String, Object> patched = graphPatchService.apply(ctx.ownerId(), dagRef, changes);
            return projectDagReceipt(patched, Boolean.TRUE.equals(args.get("includeDag")));
        });

        // ---- Stage 9: 数据填报提交/审核/导入导出/统计 (10) ----
        registry.registerHandler("form_export_excel", (ctx, args) -> {
            long id = reqLong(args, "id");
            byte[] data = formService.exportExcel(id);
            return Map.of("templateId", id, "sizeBytes", data.length, "downloadUrl", "/api/form/templates/" + id + "/export/excel");
        });
        registry.registerHandler("form_export_html", (ctx, args) -> {
            long id = reqLong(args, "id");
            byte[] data = formService.exportHtml(id);
            return Map.of("templateId", id, "sizeBytes", data.length, "downloadUrl", "/api/form/templates/" + id + "/export/html");
        });
        registry.registerHandler("form_submit", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            long taskId = reqLong(body, "taskId");
            String mode = optStr(body, "submitMode") == null ? "ONLINE" : optStr(body, "submitMode");
            Map<String, Object> data = body.get("data") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            return formService.submit(taskId, mode, data, ctx.ownerId());
        });
        registry.registerHandler("form_submit_batch", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            long taskId = reqLong(body, "taskId");
            String mode = optStr(body, "submitMode") == null ? "OFFLINE" : optStr(body, "submitMode");
            List<Map<String, Object>> records = body.get("records") instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
            return formService.submitBatch(taskId, mode, records, ctx.ownerId());
        });
        registry.registerHandler("form_audit", (ctx, args) -> {
            long subId = reqLong(args, "id");
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"), "form_audit");
            boolean approve = Boolean.TRUE.equals(body.get("approve"));
            String comment = optStr(body, "comment");
            AuthPrincipal actor = authService.loadPrincipal(ctx.ownerId());
            return formService.auditSubmission(subId, approve, comment == null ? "" : comment, actor);
        });
        registry.registerHandler("form_import_progress", (ctx, args) ->
                formService.getSubmissionImportProgress(reqLong(args, "id")));
        registry.registerHandler("form_import_file", (ctx, args) -> {
            long templateId = reqLong(args, "templateId");
            Long taskId = optLong(args, "taskId");
            String mode = optStr(args, "importMode") == null ? "APPEND" : optStr(args, "importMode");
            MultipartFile file = resolveFileRef(ctx.ownerId(), ctx.scopeRef(), reqStr(args, "fileRef"));
            return taskId == null
                    ? formService.importDataFile(templateId, mode, file, ctx.ownerId())
                    : formService.importDataFile(templateId, taskId, mode, file, ctx.ownerId());
        });
        registry.registerHandler("form_import_errors", (ctx, args) ->
                Map.of("items", formService.listImportErrors(reqLong(args, "id"), optStr(args, "keyword"))));
        registry.registerHandler("form_export_errors", (ctx, args) -> {
            long jobId = reqLong(args, "id");
            byte[] data = formService.exportImportErrors(jobId);
            return Map.of("jobId", jobId, "sizeBytes", data.length, "downloadUrl", "/api/form/import-jobs/" + jobId + "/errors/export");
        });
        registry.registerHandler("form_stats", (ctx, args) ->
                formService.stats(optStr(args, "granularity") == null ? "day" : optStr(args, "granularity")));

        // ---- Stage 10: 质量错误导出 & 报告对比 (2) ----
        registry.registerHandler("quality_export_errors", (ctx, args) -> {
            Long reportId = optLong(args, "reportId");
            if (reportId == null) {
                List<Long> latest = jdbc.queryForList("SELECT id FROM dq_report ORDER BY id DESC LIMIT 1", Long.class);
                if (latest.isEmpty()) {
                    throw new BusinessException(404, "暂无可导出的质量检查报告");
                }
                reportId = latest.get(0);
            }
            byte[] data = qualityService.exportErrorsExcel(reportId);
            return Map.of("reportId", reportId, "sizeBytes", data.length, "downloadUrl", "/api/quality/reports/" + reportId + "/errors/export");
        });
        registry.registerHandler("quality_compare", (ctx, args) ->
                aiQualityService.compareReport(reqLong(args, "reportId"), optLong(args, "baselineId")));

        // ---- Stage 11: 文档上传/调用日志/导出/AI目录检索统计 (9) ----
        registry.registerHandler("service_upload_doc", (ctx, args) -> {
            long serviceId = reqLong(args, "id");
            MultipartFile file = resolveFileRef(ctx.ownerId(), ctx.scopeRef(), reqStr(args, "fileRef"));
            Map<String, Object> uploaded = fileResourceService.upload(file, "/service-docs", ctx.ownerId());
            Long docFileId = uploaded.get("id") instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(uploaded.get("id")));
            hubService.updateServiceDoc(serviceId, docFileId);
            return Map.of("serviceId", serviceId, "docFileId", docFileId);
        });
        registry.registerHandler("service_search_call_logs", (ctx, args) -> {
            int hours = args.get("hours") instanceof Number n ? n.intValue() : 24;
            int page = args.get("page") instanceof Number n ? n.intValue() : 1;
            int size = args.get("pageSize") instanceof Number n ? n.intValue() : 20;
            Integer statusCode = args.get("statusCode") instanceof Number n ? n.intValue() : null;
            Integer minLatency = args.get("minLatencyMs") instanceof Number n ? n.intValue() : null;
            return monitorService.searchCallLogs(optStr(args, "serviceCode"), statusCode, optStr(args, "clientIp"),
                    minLatency, hours, page, size, optStr(args, "excludeServiceCode"));
        });
        registry.registerHandler("service_export_call_logs", (ctx, args) -> {
            int hours = args.get("hours") instanceof Number n ? n.intValue() : 24;
            Integer statusCode = args.get("statusCode") instanceof Number n ? n.intValue() : null;
            Integer minLatency = args.get("minLatencyMs") instanceof Number n ? n.intValue() : null;
            byte[] csv = monitorService.exportCallLogsCsv(optStr(args, "serviceCode"), statusCode,
                    optStr(args, "clientIp"), minLatency, hours, optStr(args, "excludeServiceCode"));
            return Map.of("sizeBytes", csv.length, "format", "csv", "downloadUrl", "/api/service/monitor/call-logs/export");
        });
        registry.registerHandler("portal_download_product", (ctx, args) -> {
            long productId = reqLong(args, "id");
            String format = optStr(args, "format") == null ? "csv" : optStr(args, "format");
            DeliveryExportService.ExportBinary bin = exportService.exportSync(productId, format, toStringMap(args.get("filters")));
            return Map.of("productId", productId, "fileName", bin.fileName(), "contentType", bin.contentType(),
                    "sizeBytes", bin.bytes().length, "downloadUrl", "/api/service/products/" + productId + "/download?format=" + format);
        });
        registry.registerHandler("portal_submit_async_export", (ctx, args) -> {
            long productId = reqLong(args, "id");
            Map<String, Object> body = draftService.resolveOptionalPayload(ctx.ownerId(), args.get("payloadRef"), "portal_submit_async_export");
            String format = optStr(body, "format") == null ? "csv" : optStr(body, "format");
            Map<String, Object> res = exportService.submitAsyncExport(productId, format, toStringMap(body.get("params")), ctx.ownerId());
            Map<String, Object> data = new LinkedHashMap<>(res);
            Object jobId = res.getOrDefault("jobId", res.get("id"));
            if (jobId != null) {
                data.put("instanceRef", "export:" + jobId);
            }
            return Map.of("status", "accepted", "data", data);
        });
        registry.registerHandler("portal_my_exports", (ctx, args) ->
                Map.of("items", exportService.listMyExports(ctx.ownerId(), false)));
        registry.registerHandler("portal_download_export_job", (ctx, args) -> {
            long jobId = reqLong(args, "jobId");
            DeliveryExportService.ExportBinary bin = exportService.downloadExportJob(jobId, ctx.ownerId(), false);
            return Map.of("jobId", jobId, "fileName", bin.fileName(), "contentType", bin.contentType(),
                    "sizeBytes", bin.bytes().length, "downloadUrl", "/api/service/exports/" + jobId + "/download");
        });
        registry.registerHandler("portal_search", (ctx, args) -> {
            String kw = optStr(args, "keyword");
            List<String> tags = args.get("tags") instanceof List<?> l ? l.stream().map(String::valueOf).toList() : List.of();
            return aiCatalogService.searchProducts(kw, tags, 1, 20);
        });
        registry.registerHandler("portal_aggregate", (ctx, args) -> {
            long productId = reqLong(args, "productId");
            List<Map<String, Object>> filters = args.get("filters") instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
            return aiCatalogService.aggregateProduct(productId, List.of(), reqStr(args, "metric"),
                    optStr(args, "groupBy"), filters);
        });
    }

    @SuppressWarnings("unchecked")
    private DataSourceConfigDto.SaveRequest toSaveRequest(Map<String, Object> args) {
        Map<String, Object> b = args.get("body") instanceof Map<?, ?> m ? (Map<String, Object>) m : args;
        Integer port = b.get("port") instanceof Number n ? n.intValue() : null;
        Map<String, Object> extra = b.get("extraProps") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        return new DataSourceConfigDto.SaveRequest(
                reqStr(b, "name"), reqStr(b, "dsType"), reqStr(b, "host"), port,
                optStr(b, "databaseName"), optStr(b, "username"), optStr(b, "password"), extra
        );
    }

    private MultipartFile resolveFileRef(Long ownerId, String conversationId, String fileRef) throws IOException {
        if (fileRef == null || fileRef.isBlank()) {
            throw new BusinessException(400, "缺少必填参数: fileRef");
        }
        String ref = fileRef.trim();
        if (ref.startsWith("draft:")) {
            return toMultipartFile(draftService.resolvePayload(ownerId, ref));
        }
        Long fileResourceId = null;
        String mimeHint = null;
        if (ref.startsWith("file:")) {
            try {
                fileResourceId = Long.parseLong(ref.substring(5).trim());
            } catch (NumberFormatException e) {
                throw new BusinessException(400, "无效的文件资源引用: " + ref);
            }
        } else {
            UUID attId;
            try {
                attId = UUID.fromString(ref);
            } catch (IllegalArgumentException e) {
                throw new BusinessException(400, "无效的 fileRef 格式，请先通过 /api/ai/v2/files 上传或引用文件: " + ref);
            }
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT resource_ref, mime, expires_at FROM ai_attachment WHERE id = ? AND owner_id = ? AND conversation_id=?",
                    attId, ownerId, UUID.fromString(conversationId)
            );
            if (rows.isEmpty()) {
                throw new BusinessException(404, "附件引用不存在或无权访问: " + ref);
            }
            Map<String, Object> att = rows.get(0);
            Object exp = att.get("expires_at");
            if (exp instanceof java.sql.Timestamp ts && ts.toInstant().isBefore(java.time.Instant.now())) {
                throw new BusinessException(410, "附件引用已过期，请重新上传或附加资源");
            }
            String resourceRef = String.valueOf(att.getOrDefault("resource_ref", "")).trim();
            mimeHint = att.get("mime") == null ? null : String.valueOf(att.get("mime"));
            if (resourceRef.startsWith("file:")) {
                fileResourceId = Long.parseLong(resourceRef.substring(5).trim());
            } else {
                fileResourceId = Long.parseLong(resourceRef);
            }
        }
        Map<String, Object> rec = fileResourceService.getById(fileResourceId);
        Object createdBy = rec.get("created_by");
        if (createdBy instanceof Number n && ownerId != null && n.longValue() != ownerId) {
            AuthPrincipal actor = authService.loadPrincipal(ownerId);
            if (!actor.isAdmin()) {
                throw new BusinessException(403, "无权访问该文件资源: file:" + fileResourceId);
            }
        }
        byte[] bytes = readLimited(fileResourceService.openStream(rec), 20 * 1024 * 1024);
        String name = String.valueOf(rec.getOrDefault("name", rec.getOrDefault("file_name", "attachment.bin")));
        String contentType = mimeHint != null && !mimeHint.isBlank()
                ? mimeHint : String.valueOf(rec.getOrDefault("mime_type", "application/octet-stream"));
        return new InMemoryMultipartFile("file", name, contentType, bytes);
    }

    private static MultipartFile toMultipartFile(Map<String, Object> args) {
        String name = optStr(args, "fileName");
        if (name == null) throw new BusinessException(400, "缺少必填参数: fileName");
        String contentType = optStr(args, "contentType");
        byte[] bytes;
        if (args.get("contentBase64") != null) {
            bytes = Base64.getDecoder().decode(String.valueOf(args.get("contentBase64")));
        } else if (args.get("contentText") != null) {
            bytes = String.valueOf(args.get("contentText")).getBytes(StandardCharsets.UTF_8);
        } else {
            throw new BusinessException(400, "缺少文件内容: contentBase64 或 contentText");
        }
        return new InMemoryMultipartFile("file", name, contentType == null ? "application/octet-stream" : contentType, bytes);
    }

    private static byte[] readLimited(InputStream in, int maxBytes) throws IOException {
        try (in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int remaining = maxBytes;
            int n;
            while (remaining > 0 && (n = in.read(buf, 0, Math.min(buf.length, remaining))) != -1) {
                out.write(buf, 0, n);
                remaining -= n;
            }
            return out.toByteArray();
        }
    }

    private static Map<String, String> toStringMap(Object raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> m) {
            m.forEach((k, v) -> out.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
        }
        return out;
    }

    private static long reqLong(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null) throw new IllegalArgumentException("缺少必填参数: " + key);
        return v instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(v));
    }

    private static Map<String, Object> projectDagReceipt(Map<String, Object> raw, boolean includeDag) {
        if (raw == null) return Map.of();
        Map<String, Object> out = new LinkedHashMap<>(raw);
        Object dagObj = out.get("dag");
        if (dagObj instanceof Map<?, ?> dagMap) {
            List<String> nodeIds = new ArrayList<>();
            if (dagMap.get("nodes") instanceof List<?> nodes) {
                for (Object n : nodes) {
                    if (n instanceof Map<?, ?> nm && nm.get("id") != null) {
                        nodeIds.add(String.valueOf(nm.get("id")));
                    }
                }
            }
            out.put("nodeIds", nodeIds);
            if (!includeDag) {
                out.remove("dag");
            }
        }
        return out;
    }

    private static Long optLong(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null || String.valueOf(v).isBlank()) return null;
        return v instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(v));
    }

    private static String reqStr(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null || String.valueOf(v).isBlank()) throw new IllegalArgumentException("缺少必填参数: " + key);
        return String.valueOf(v).trim();
    }

    private static String optStr(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null || String.valueOf(v).isBlank()) return null;
        return String.valueOf(v).trim();
    }

    private record InMemoryMultipartFile(String name, String originalFilename, String contentType, byte[] bytes) implements MultipartFile {
        @Override public String getName() { return name; }
        @Override public String getOriginalFilename() { return originalFilename; }
        @Override public String getContentType() { return contentType; }
        @Override public boolean isEmpty() { return bytes.length == 0; }
        @Override public long getSize() { return bytes.length; }
        @Override public byte[] getBytes() { return bytes; }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(bytes); }
        @Override public void transferTo(File dest) throws IOException {
            try (FileOutputStream fos = new FileOutputStream(dest)) { fos.write(bytes); }
        }
    }
}
