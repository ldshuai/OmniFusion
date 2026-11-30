package com.datacollect.service.delivery;

import com.alibaba.excel.EasyExcel;
import com.datacollect.common.BusinessException;
import com.datacollect.message.MessageService;
import com.datacollect.service.engine.ApiQueryEngine;
import com.datacollect.service.engine.DataMaskingEngine;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.minio.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

/**
 * 多格式数据产品导出服务（CSV / Excel / JSON；支持全链路脱敏 + 小包同步直下 + 大包异步存 MinIO）
 */
@Service
public class DeliveryExportService {
    private static final int SYNC_ROW_LIMIT = 10_000;
    private static final int ASYNC_MAX_ROWS = 200_000;
    private static final int BATCH_SIZE = 2000;

    private final JdbcTemplate jdbc;
    private final ApiQueryEngine queryEngine;
    private final DataMaskingEngine maskingEngine;
    private final MinioClient minioClient;
    private final MessageService messageService;
    private final ObjectMapper objectMapper;
    private final String defaultBucket;
    private final ExecutorService exportPool = Executors.newFixedThreadPool(2);

    public DeliveryExportService(
            JdbcTemplate jdbc,
            ApiQueryEngine queryEngine,
            DataMaskingEngine maskingEngine,
            MinioClient minioClient,
            MessageService messageService,
            ObjectMapper objectMapper,
            @Value("${dc.minio.default-bucket:datacollect-files}") String defaultBucket) {
        this.jdbc = jdbc;
        this.queryEngine = queryEngine;
        this.maskingEngine = maskingEngine;
        this.minioClient = minioClient;
        this.messageService = messageService;
        this.objectMapper = objectMapper;
        this.defaultBucket = defaultBucket;
    }

    public record ExportBinary(byte[] bytes, String fileName, String contentType) {}

    public ExportBinary exportSync(Long productId, String format, Map<String, String> params) {
        String fmt = normalizeFormat(format);
        Map<String, Object> svc = resolvePrimaryService(productId);
        List<Map<String, Object>> records = fetchMaskedRecords(svc, params, SYNC_ROW_LIMIT);
        byte[] bytes = renderBytes(records, fmt);
        String ext = "EXCEL".equals(fmt) ? "xlsx" : fmt.toLowerCase(Locale.ROOT);
        String contentType = switch (fmt) {
            case "EXCEL" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "JSON" -> "application/json; charset=UTF-8";
            default -> "text/csv; charset=UTF-8";
        };
        return new ExportBinary(bytes, "data_product_" + productId + "." + ext, contentType);
    }

    public Map<String, Object> submitAsyncExport(Long productId, String format, Map<String, String> params, Long userId) {
        String fmt = normalizeFormat(format);
        Map<String, Object> svc = resolvePrimaryService(productId);
        Long svcId = ((Number) svc.get("id")).longValue();
        String ext = "EXCEL".equals(fmt) ? "xlsx" : fmt.toLowerCase(Locale.ROOT);
        String fileName = "product_" + productId + "_" + LocalDate.now() + "." + ext;

        Long jobId = jdbc.queryForObject(
                "INSERT INTO data_export_job (product_id, service_id, user_id, format, params_json, status, file_name) " +
                "VALUES (?, ?, ?, ?, CAST(? AS JSONB), 'PENDING', ?) RETURNING id",
                Long.class, productId, svcId, userId, fmt, toJson(params != null ? params : Map.of()), fileName);

        if (jobId != null) {
            exportPool.submit(() -> runAsyncJob(jobId, productId, svc, fmt, params, userId, fileName));
        }
        return Map.of("jobId", jobId != null ? jobId : 0L, "status", "PENDING", "format", fmt, "fileName", fileName);
    }

    private void runAsyncJob(Long jobId, Long productId, Map<String, Object> svc, String fmt,
                             Map<String, String> params, Long userId, String fileName) {
        Path tempFile = null;
        try {
            jdbc.update("UPDATE data_export_job SET status = 'RUNNING' WHERE id = ?", jobId);
            List<Map<String, Object>> records = fetchMaskedRecords(svc, params, ASYNC_MAX_ROWS);
            byte[] bytes = renderBytes(records, fmt);

            tempFile = Files.createTempFile("dc-export-" + jobId + "-", "." + fmt.toLowerCase(Locale.ROOT));
            Files.write(tempFile, bytes);

            ensureBucket();
            String objectKey = "exports/" + LocalDate.now() + "/" + UUID.randomUUID() + "_" + fileName;
            String mime = "EXCEL".equals(fmt)
                    ? "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                    : ("JSON".equals(fmt) ? "application/json" : "text/csv");
            try (InputStream is = Files.newInputStream(tempFile)) {
                minioClient.putObject(PutObjectArgs.builder()
                        .bucket(defaultBucket)
                        .object(objectKey)
                        .stream(is, bytes.length, -1)
                        .contentType(mime)
                        .build());
            }

            Timestamp expiresAt = Timestamp.from(Instant.now().plus(7, ChronoUnit.DAYS));
            jdbc.update(
                    "UPDATE data_export_job SET status='SUCCESS', total_rows=?, file_size=?, bucket=?, object_key=?, expires_at=?, finished_at=NOW() WHERE id=?",
                    records.size(), (long) bytes.length, defaultBucket, objectKey, expiresAt, jobId);

            try {
                messageService.send(userId, "SERVICE", "INFO",
                        "数据产品异步导出完成",
                        "文件「" + fileName + "」（共 " + records.size() + " 条）已生成，请前往数据门户 → 我的消费台下载。",
                        "EXPORT_JOB", jobId);
            } catch (Exception ignored) {}
        } catch (Exception e) {
            String err = e.getMessage() != null && e.getMessage().length() > 500 ? e.getMessage().substring(0, 500) : e.getMessage();
            jdbc.update("UPDATE data_export_job SET status='FAILED', error_message=?, finished_at=NOW() WHERE id=?", err, jobId);
        } finally {
            if (tempFile != null) {
                try { Files.deleteIfExists(tempFile); } catch (Exception ignored) {}
            }
        }
    }

    public List<Map<String, Object>> listMyExports(Long userId, boolean isAdmin) {
        if (isAdmin) {
            return jdbc.queryForList(
                    "SELECT j.*, p.name AS product_name FROM data_export_job j JOIN data_product p ON j.product_id = p.id ORDER BY j.created_at DESC LIMIT 100");
        }
        return jdbc.queryForList(
                "SELECT j.*, p.name AS product_name FROM data_export_job j JOIN data_product p ON j.product_id = p.id WHERE j.user_id = ? ORDER BY j.created_at DESC LIMIT 100",
                userId);
    }

    public ExportBinary downloadExportJob(Long jobId, Long userId, boolean isAdmin) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM data_export_job WHERE id = ?", jobId);
        if (rows.isEmpty()) throw new BusinessException(404, "导出任务不存在: " + jobId);
        Map<String, Object> job = rows.get(0);
        if (!isAdmin && !userId.equals(((Number) job.get("user_id")).longValue())) {
            throw new BusinessException(403, "无权下载他人的导出文件");
        }
        if (!"SUCCESS".equalsIgnoreCase(String.valueOf(job.get("status")))) {
            throw new BusinessException(400, "导出任务尚未完成或已失败");
        }
        String bucket = String.valueOf(job.get("bucket"));
        String objectKey = String.valueOf(job.get("object_key"));
        String fileName = String.valueOf(job.getOrDefault("file_name", "export_" + jobId + ".csv"));
        String fmt = String.valueOf(job.getOrDefault("format", "CSV")).toUpperCase(Locale.ROOT);
        String contentType = "EXCEL".equals(fmt)
                ? "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                : ("JSON".equals(fmt) ? "application/json; charset=UTF-8" : "text/csv; charset=UTF-8");
        try (InputStream is = minioClient.getObject(GetObjectArgs.builder().bucket(bucket).object(objectKey).build())) {
            return new ExportBinary(is.readAllBytes(), fileName, contentType);
        } catch (Exception e) {
            throw new BusinessException("从对象存储读取导出文件失败: " + e.getMessage());
        }
    }

    public byte[] renderBytes(List<Map<String, Object>> records, String format) {
        String fmt = normalizeFormat(format);
        return switch (fmt) {
            case "JSON" -> renderJson(records);
            case "EXCEL" -> renderExcel(records);
            default -> renderCsv(records);
        };
    }

    private byte[] renderCsv(List<Map<String, Object>> records) {
        StringBuilder sb = new StringBuilder("\uFEFF"); // UTF-8 BOM for Excel compatibility
        if (!records.isEmpty()) {
            List<String> cols = new ArrayList<>(records.get(0).keySet());
            sb.append(cols.stream().map(this::csvCell).collect(Collectors.joining(","))).append("\n");
            for (Map<String, Object> r : records) {
                sb.append(cols.stream().map(c -> csvCell(r.get(c))).collect(Collectors.joining(","))).append("\n");
            }
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private byte[] renderJson(List<Map<String, Object>> records) {
        try {
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(records);
        } catch (Exception e) {
            throw new BusinessException("生成 JSON 导出失败: " + e.getMessage());
        }
    }

    private byte[] renderExcel(List<Map<String, Object>> records) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        List<String> cols = records.isEmpty() ? List.of("empty") : new ArrayList<>(records.get(0).keySet());
        List<List<String>> head = cols.stream().map(List::of).toList();
        List<List<Object>> data = new ArrayList<>(records.size());
        for (Map<String, Object> r : records) {
            List<Object> row = new ArrayList<>(cols.size());
            for (String c : cols) {
                Object v = r.get(c);
                row.add(v == null ? "" : v.toString());
            }
            data.add(row);
        }
        EasyExcel.write(baos).head(head).sheet("数据导出").doWrite(data);
        return baos.toByteArray();
    }

    private List<Map<String, Object>> fetchMaskedRecords(Map<String, Object> svc, Map<String, String> params, int maxRows) {
        List<Map<String, Object>> all = new ArrayList<>();
        int page = 1;
        while (all.size() < maxRows) {
            int remaining = maxRows - all.size();
            int size = Math.min(BATCH_SIZE, remaining);
            Map<String, String> pageParams = new LinkedHashMap<>(params != null ? params : Map.of());
            pageParams.put("page", String.valueOf(page));
            pageParams.put("pageSize", String.valueOf(size));
            Map<String, Object> copySvc = new LinkedHashMap<>(svc);
            copySvc.put("max_page_size", Math.max(BATCH_SIZE, ((Number) svc.getOrDefault("max_page_size", 1000)).intValue()));

            ApiQueryEngine.QueryExecutionResult res = queryEngine.execute(copySvc, pageParams);
            if (res.records().isEmpty()) break;
            all.addAll(res.records());
            if (!res.hasMore() || res.records().size() < size) break;
            page++;
        }

        Long resId = svc.get("resource_id") != null ? ((Number) svc.get("resource_id")).longValue() : null;
        Map<String, String> defaults = loadResourceMaskDefaults(resId);
        Map<String, DataMaskingEngine.MaskRule> merged = maskingEngine.mergeRules(defaults, maskingEngine.parseRules(svc.get("masking_json")));
        return maskingEngine.maskRecords(all, merged);
    }

    private Map<String, Object> resolvePrimaryService(Long productId) {
        List<Map<String, Object>> prods = jdbc.queryForList("SELECT * FROM data_product WHERE id = ?", productId);
        if (prods.isEmpty()) throw new BusinessException(404, "数据产品不存在: " + productId);
        List<Long> svcIds = parseLongList(prods.get(0).get("service_ids"));
        if (svcIds.isEmpty()) throw new BusinessException("该数据产品未绑定任何数据服务");
        List<Map<String, Object>> svcs = jdbc.queryForList(
                "SELECT s.*, r.datasource_id, r.table_name FROM data_service_api s " +
                "JOIN data_resource r ON s.resource_id = r.id WHERE s.id = ?", svcIds.get(0));
        if (svcs.isEmpty()) throw new BusinessException(404, "关联的数据服务不存在");
        return svcs.get(0);
    }

    private Map<String, String> loadResourceMaskDefaults(Long resourceId) {
        if (resourceId == null) return Map.of();
        try {
            List<Map<String, Object>> cols = jdbc.queryForList(
                    "SELECT column_name, default_mask_rule FROM data_resource_column WHERE resource_id = ? AND default_mask_rule <> 'NONE'",
                    resourceId);
            Map<String, String> map = new LinkedHashMap<>();
            for (Map<String, Object> c : cols) {
                map.put(String.valueOf(c.get("column_name")), String.valueOf(c.get("default_mask_rule")));
            }
            return map;
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    private void ensureBucket() throws Exception {
        if (!minioClient.bucketExists(BucketExistsArgs.builder().bucket(defaultBucket).build())) {
            minioClient.makeBucket(MakeBucketArgs.builder().bucket(defaultBucket).build());
        }
    }

    private String normalizeFormat(String format) {
        String f = format == null ? "CSV" : format.trim().toUpperCase(Locale.ROOT);
        if ("XLSX".equals(f)) return "EXCEL";
        if (!Set.of("CSV", "EXCEL", "JSON").contains(f)) return "CSV";
        return f;
    }

    private String csvCell(Object v) {
        String s = v == null ? "" : v.toString().replace("\"", "\"\"");
        return (s.contains(",") || s.contains("\n") || s.contains("\"")) ? "\"" + s + "\"" : s;
    }

    private List<Long> parseLongList(Object o) {
        if (o == null) return List.of();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); }
    }

    private String toJson(Object o) {
        try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "{}"; }
    }
}
