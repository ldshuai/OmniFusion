package com.datacollect.service.delivery;

import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.quality.engine.DqSqlDialect;
import com.datacollect.service.engine.ApiQueryEngine;
import com.datacollect.service.engine.DataMaskingEngine;
import com.datacollect.service.gateway.HmacSignVerifier;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.quartz.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 数据产品 Quartz 增量定时推送引擎（支持 Webhook 签名 / Kafka / JDBC 目标表 + 增量水位线 + 失败重试）
 */
@Service
@Order(70)
public class DataPushService implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(DataPushService.class);
    private static final String QUARTZ_GROUP = "DATA_PUSH";

    private final JdbcTemplate jdbc;
    private final Scheduler scheduler;
    private final DataSourceService dataSourceService;
    private final ApiQueryEngine queryEngine;
    private final DataMaskingEngine maskingEngine;
    private final ObjectMapper objectMapper;
    private final String kafkaBootstrap;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public DataPushService(
            JdbcTemplate jdbc,
            Scheduler scheduler,
            DataSourceService dataSourceService,
            ApiQueryEngine queryEngine,
            DataMaskingEngine maskingEngine,
            ObjectMapper objectMapper,
            @Value("${KAFKA_BOOTSTRAP_SERVERS:kafka:9092}") String kafkaBootstrap) {
        this.jdbc = jdbc;
        this.scheduler = scheduler;
        this.dataSourceService = dataSourceService;
        this.queryEngine = queryEngine;
        this.maskingEngine = maskingEngine;
        this.objectMapper = objectMapper;
        this.kafkaBootstrap = kafkaBootstrap;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            List<Map<String, Object>> enabledJobs = jdbc.queryForList(
                    "SELECT id, cron_expr FROM data_push_job WHERE enabled = TRUE AND schedule_type = 'CRON' AND cron_expr IS NOT NULL");
            for (Map<String, Object> job : enabledJobs) {
                scheduleQuartz(((Number) job.get("id")).longValue(), String.valueOf(job.get("cron_expr")));
            }
        } catch (Exception e) {
            log.warn("初始化数据推送 Quartz 任务跳过: {}", e.getMessage());
        }
    }

    public List<Map<String, Object>> listPushJobs(Long productId) {
        if (productId != null) {
            return jdbc.queryForList(
                    "SELECT j.*, p.name AS product_name FROM data_push_job j JOIN data_product p ON j.product_id = p.id WHERE j.product_id = ? ORDER BY j.id DESC",
                    productId);
        }
        return jdbc.queryForList(
                "SELECT j.*, p.name AS product_name FROM data_push_job j JOIN data_product p ON j.product_id = p.id ORDER BY j.id DESC");
    }

    public Long createPushJob(Map<String, Object> body, Long userId) {
        Long productId = Long.parseLong(body.get("productId").toString());
        String name = str(body.get("name"));
        if (name.isBlank()) throw new BusinessException("推送任务名称不能为空");
        String targetType = str(body.getOrDefault("targetType", "WEBHOOK")).toUpperCase(Locale.ROOT);
        String scheduleType = str(body.getOrDefault("scheduleType", "MANUAL")).toUpperCase(Locale.ROOT);
        String cronExpr = str(body.get("cronExpr"));
        String syncMode = str(body.getOrDefault("syncMode", "FULL")).toUpperCase(Locale.ROOT);
        String watermarkCol = str(body.get("watermarkCol"));
        int batchSize = intOrDefault(body.get("batchSize"), 500);
        int maxRetries = intOrDefault(body.get("maxRetries"), 3);
        boolean enabled = Boolean.TRUE.equals(body.get("enabled"));

        Long id = jdbc.queryForObject(
                "INSERT INTO data_push_job (product_id, name, target_type, target_cfg_json, schedule_type, cron_expr, sync_mode, watermark_col, batch_size, max_retries, enabled, created_by) " +
                "VALUES (?, ?, ?, CAST(? AS JSONB), ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id",
                Long.class, productId, name, targetType, toJson(body.getOrDefault("targetCfg", Map.of())),
                scheduleType, cronExpr.isBlank() ? null : cronExpr, syncMode, watermarkCol.isBlank() ? null : watermarkCol,
                batchSize, maxRetries, enabled, userId);

        if (id != null && enabled && "CRON".equals(scheduleType) && !cronExpr.isBlank()) {
            scheduleQuartz(id, cronExpr);
        }
        return id;
    }

    public void updatePushJob(Long id, Map<String, Object> body) {
        Map<String, Object> job = getPushJob(id);
        String name = body.containsKey("name") ? str(body.get("name")) : str(job.get("name"));
        String targetType = body.containsKey("targetType") ? str(body.get("targetType")).toUpperCase(Locale.ROOT) : str(job.get("target_type"));
        String scheduleType = body.containsKey("scheduleType") ? str(body.get("scheduleType")).toUpperCase(Locale.ROOT) : str(job.get("schedule_type"));
        String cronExpr = body.containsKey("cronExpr") ? str(body.get("cronExpr")) : str(job.get("cron_expr"));
        String syncMode = body.containsKey("syncMode") ? str(body.get("syncMode")).toUpperCase(Locale.ROOT) : str(job.get("sync_mode"));
        String watermarkCol = body.containsKey("watermarkCol") ? str(body.get("watermarkCol")) : str(job.get("watermark_col"));
        int batchSize = body.containsKey("batchSize") ? intOrDefault(body.get("batchSize"), 500) : intOrDefault(job.get("batch_size"), 500);
        int maxRetries = body.containsKey("maxRetries") ? intOrDefault(body.get("maxRetries"), 3) : intOrDefault(job.get("max_retries"), 3);
        boolean enabled = body.containsKey("enabled") ? Boolean.TRUE.equals(body.get("enabled")) : Boolean.TRUE.equals(job.get("enabled"));
        String targetCfg = body.containsKey("targetCfg") ? toJson(body.get("targetCfg")) : String.valueOf(job.getOrDefault("target_cfg_json", "{}"));

        jdbc.update(
                "UPDATE data_push_job SET name=?, target_type=?, target_cfg_json=CAST(? AS JSONB), schedule_type=?, cron_expr=?, " +
                "sync_mode=?, watermark_col=?, batch_size=?, max_retries=?, enabled=?, updated_at=NOW() WHERE id=?",
                name, targetType, targetCfg, scheduleType, cronExpr.isBlank() ? null : cronExpr,
                syncMode, watermarkCol.isBlank() ? null : watermarkCol, batchSize, maxRetries, enabled, id);

        unscheduleQuartz(id);
        if (enabled && "CRON".equals(scheduleType) && !cronExpr.isBlank()) {
            scheduleQuartz(id, cronExpr);
        }
    }

    public void deletePushJob(Long id) {
        unscheduleQuartz(id);
        jdbc.update("DELETE FROM data_push_job WHERE id = ?", id);
    }

    public List<Map<String, Object>> listPushLogs(Long jobId) {
        if (jobId != null) {
            return jdbc.queryForList("SELECT * FROM data_push_log WHERE push_job_id = ? ORDER BY executed_at DESC LIMIT 100", jobId);
        }
        return jdbc.queryForList(
                "SELECT l.*, j.name AS job_name, j.target_type FROM data_push_log l JOIN data_push_job j ON l.push_job_id = j.id ORDER BY l.executed_at DESC LIMIT 100");
    }

    public Map<String, Object> executePushJob(Long jobId, String triggerType) {
        long t0 = System.currentTimeMillis();
        Map<String, Object> job = getPushJob(jobId);
        Long productId = ((Number) job.get("product_id")).longValue();
        String targetType = str(job.get("target_type")).toUpperCase(Locale.ROOT);
        String syncMode = str(job.getOrDefault("sync_mode", "FULL")).toUpperCase(Locale.ROOT);
        String watermarkCol = str(job.get("watermark_col"));
        String prevWatermark = job.get("watermark_val") != null ? job.get("watermark_val").toString() : null;
        int batchSize = Math.min(Math.max(intOrDefault(job.get("batch_size"), 500), 1), 5000);
        int maxRetries = Math.min(Math.max(intOrDefault(job.get("max_retries"), 1), 1), 5);
        Map<String, Object> cfg = parseMap(job.get("target_cfg_json"));

        String newWatermark = prevWatermark;
        Integer httpStatus = null;
        int count = 0;
        Exception lastErr = null;

        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                Map<String, Object> svc = resolvePrimaryService(productId);
                List<Map<String, Object>> records = pullRecords(svc, syncMode, watermarkCol, prevWatermark, batchSize);
                count = records.size();

                if ("INCREMENTAL".equals(syncMode) && !watermarkCol.isBlank() && !records.isEmpty()) {
                    Object lastVal = records.get(records.size() - 1).get(watermarkCol);
                    if (lastVal != null) newWatermark = lastVal.toString();
                }

                // 全链路脱敏
                Long resId = svc.get("resource_id") != null ? ((Number) svc.get("resource_id")).longValue() : null;
                Map<String, DataMaskingEngine.MaskRule> rules = maskingEngine.mergeRules(
                        loadResourceMaskDefaults(resId), maskingEngine.parseRules(svc.get("masking_json")));
                List<Map<String, Object>> masked = maskingEngine.maskRecords(records, rules);

                if (count > 0 || "FULL".equals(syncMode)) {
                    httpStatus = deliver(targetType, cfg, productId, masked);
                }

                long duration = System.currentTimeMillis() - t0;
                jdbc.update("UPDATE data_push_job SET watermark_val=?, last_run_at=NOW(), updated_at=NOW() WHERE id=?",
                        newWatermark, jobId);
                jdbc.update(
                        "INSERT INTO data_push_log (push_job_id, trigger_type, status, record_count, prev_watermark, new_watermark, http_status, duration_ms) " +
                        "VALUES (?, ?, 'SUCCESS', ?, ?, ?, ?, ?)",
                        jobId, triggerType, count, prevWatermark, newWatermark, httpStatus, duration);

                Map<String, Object> out = new LinkedHashMap<>();
                out.put("status", "SUCCESS");
                out.put("targetType", targetType);
                out.put("recordCount", count);
                out.put("prevWatermark", prevWatermark);
                out.put("newWatermark", newWatermark);
                out.put("durationMs", duration);
                return out;
            } catch (Exception e) {
                lastErr = e;
                log.warn("推送任务 [id={}] 第 {}/{} 次尝试失败: {}", jobId, attempt, maxRetries, e.getMessage());
            }
        }

        long duration = System.currentTimeMillis() - t0;
        String errMsg = lastErr != null ? lastErr.getMessage() : "推送失败";
        jdbc.update(
                "INSERT INTO data_push_log (push_job_id, trigger_type, status, record_count, prev_watermark, new_watermark, duration_ms, error_message) " +
                "VALUES (?, ?, 'FAILED', ?, ?, ?, ?, ?)",
                jobId, triggerType, count, prevWatermark, prevWatermark, duration, errMsg);
        throw new BusinessException("推送任务执行失败: " + errMsg);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> pullRecords(Map<String, Object> svc, String syncMode, String watermarkCol, String prevWatermark, int batchSize) {
        if ("INCREMENTAL".equals(syncMode) && !watermarkCol.isBlank()) {
            Long dsId = ((Number) svc.get("datasource_id")).longValue();
            String table = String.valueOf(svc.get("table_name"));
            DqSqlDialect dialect = DqSqlDialect.POSTGRESQL;
            try { dialect = DqSqlDialect.fromDsType(dataSourceService.getConnInfo(dsId).dsType()); } catch (Exception ignored) {}
            String qTable = dialect.quoteTable(table);
            String qCol = dialect.quoteIdent(watermarkCol);
            List<Object> params = new ArrayList<>();
            StringBuilder sql = new StringBuilder("SELECT * FROM ").append(qTable);
            if (prevWatermark != null && !prevWatermark.isBlank()) {
                sql.append(" WHERE ").append(dialect.castToVarchar(qCol)).append(" > ?");
                params.add(prevWatermark);
            }
            sql.append(" ORDER BY ").append(qCol).append(" ASC LIMIT ").append(batchSize);
            Map<String, Object> res = dataSourceService.executeParameterizedQuery(dsId, sql.toString(), params, 30);
            return new ArrayList<>((List<Map<String, Object>>) res.getOrDefault("rows", List.of()));
        }
        Map<String, Object> copySvc = new LinkedHashMap<>(svc);
        copySvc.put("max_page_size", Math.max(batchSize, 1000));
        return queryEngine.execute(copySvc, Map.of("page", "1", "pageSize", String.valueOf(batchSize))).records();
    }

    private Integer deliver(String targetType, Map<String, Object> cfg, Long productId, List<Map<String, Object>> records) throws Exception {
        String payload = objectMapper.writeValueAsString(Map.of(
                "productId", productId,
                "count", records.size(),
                "pushedAt", System.currentTimeMillis(),
                "records", records
        ));
        if ("WEBHOOK".equals(targetType)) {
            String url = str(cfg.get("webhookUrl"));
            if (url.isBlank()) throw new BusinessException("Webhook 推送缺少 webhookUrl 配置");
            HttpRequest.Builder req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload));
            String secret = str(cfg.get("secret"));
            if (!secret.isBlank()) {
                req.header("X-Hub-Signature-256", "sha256=" + HmacSignVerifier.hmacSha256Hex(secret, payload));
            }
            HttpResponse<String> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 400) {
                throw new BusinessException("Webhook 返回错误状态码: " + resp.statusCode());
            }
            return resp.statusCode();
        } else if ("DB_TABLE".equals(targetType)) {
            Long targetDsId = Long.parseLong(cfg.get("datasourceId").toString());
            String targetTable = DqSqlDialect.requireIdent(str(cfg.get("tableName")));
            for (Map<String, Object> row : records) {
                List<String> cols = new ArrayList<>(row.keySet());
                String colSql = cols.stream().map(DqSqlDialect::requireIdent).collect(Collectors.joining(", "));
                String placeholders = String.join(", ", Collections.nCopies(cols.size(), "?"));
                List<Object> vals = cols.stream().map(row::get).toList();
                dataSourceService.executeParameterizedUpdate(targetDsId,
                        "INSERT INTO " + targetTable + " (" + colSql + ") VALUES (" + placeholders + ")", vals);
            }
            return 200;
        } else {
            String topic = str(cfg.getOrDefault("topic", "dc-product-push"));
            Properties props = new Properties();
            props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaBootstrap);
            props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
            props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
            try (KafkaProducer<String, String> producer = new KafkaProducer<>(props)) {
                producer.send(new ProducerRecord<>(topic, String.valueOf(productId), payload)).get(5, TimeUnit.SECONDS);
            }
            return 200;
        }
    }

    private void scheduleQuartz(Long jobId, String cronExpr) {
        try {
            JobKey key = JobKey.jobKey("push_" + jobId, QUARTZ_GROUP);
            if (scheduler.checkExists(key)) {
                scheduler.deleteJob(key);
            }
            JobDetail detail = JobBuilder.newJob(DataPushQuartzJob.class)
                    .withIdentity(key)
                    .usingJobData("pushJobId", jobId)
                    .build();
            Trigger trigger = TriggerBuilder.newTrigger()
                    .withIdentity("push_trig_" + jobId, QUARTZ_GROUP)
                    .withSchedule(CronScheduleBuilder.cronSchedule(cronExpr))
                    .build();
            scheduler.scheduleJob(detail, trigger);
        } catch (Exception e) {
            throw new BusinessException("配置推送定时 Cron 失败（请检查表达式）: " + e.getMessage());
        }
    }

    private void unscheduleQuartz(Long jobId) {
        try {
            JobKey key = JobKey.jobKey("push_" + jobId, QUARTZ_GROUP);
            if (scheduler.checkExists(key)) scheduler.deleteJob(key);
        } catch (Exception ignored) {}
    }

    private Map<String, Object> getPushJob(Long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM data_push_job WHERE id = ?", id);
        if (rows.isEmpty()) throw new BusinessException(404, "推送任务不存在: " + id);
        return rows.get(0);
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
            for (Map<String, Object> c : cols) map.put(str(c.get("column_name")), str(c.get("default_mask_rule")));
            return map;
        } catch (Exception ignored) { return Map.of(); }
    }

    private Map<String, Object> parseMap(Object o) {
        if (o == null) return Map.of();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return Map.of(); }
    }

    private List<Long> parseLongList(Object o) {
        if (o == null) return List.of();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); }
    }

    private String toJson(Object o) {
        try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "{}"; }
    }

    private String str(Object o) { return o == null ? "" : o.toString().trim(); }
    private int intOrDefault(Object o, int def) { return o instanceof Number n ? n.intValue() : def; }
}
