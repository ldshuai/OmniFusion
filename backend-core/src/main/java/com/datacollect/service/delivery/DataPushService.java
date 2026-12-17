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
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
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
                "watermark_val=CASE WHEN watermark_col IS DISTINCT FROM ? OR sync_mode<>? THEN NULL ELSE watermark_val END, " +
                "watermark_keys=CASE WHEN watermark_col IS DISTINCT FROM ? OR sync_mode<>? THEN NULL ELSE watermark_keys END, " +
                "sync_mode=?, watermark_col=?, batch_size=?, max_retries=?, enabled=?, updated_at=NOW() WHERE id=?",
                name, targetType, targetCfg, scheduleType, cronExpr.isBlank() ? null : cronExpr,
                watermarkCol.isBlank() ? null : watermarkCol, syncMode, watermarkCol.isBlank() ? null : watermarkCol, syncMode,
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

        boolean incremental = "INCREMENTAL".equals(syncMode);
        Progress progress = new Progress(prevWatermark);
        String error = null;
        try {
            var svc = resolvePrimaryService(productId);
            var rules = maskingEngine.mergeRules(loadResourceMaskDefaults(((Number) svc.get("resource_id")).longValue()),
                    maskingEngine.parseRules(svc.get("masking_json")));
            BatchReceiver receiver = (records, cursor) -> {
                var masked = maskingEngine.maskRecords(records, rules);
                progress.httpStatus = null;
                for (int attempt = 1; ; attempt++) {
                    try {
                        progress.httpStatus = deliver(targetType, cfg, productId, masked);
                        break;
                    } catch (Exception ex) {
                        if (attempt >= maxRetries) throw ex;
                    }
                }
                progress.count += records.size();
                if (cursor != null) {
                    jdbc.update("UPDATE data_push_job SET watermark_val=?, watermark_keys=?, updated_at=NOW() WHERE id=?",
                            cursor.get(0), objectMapper.writeValueAsString(cursor.subList(1, cursor.size())), jobId);
                    progress.watermark = cursor.get(0);
                }
                progress.batch++;
            };
            long dsId = ((Number) svc.get("datasource_id")).longValue();
            var info = dataSourceService.getConnInfo(dsId);
            if ("ES_TEMPLATE".equals(svc.get("api_mode")) || Set.of("ES", "ELASTICSEARCH").contains(info.dsType())) {
                if (incremental) throw new BusinessException("增量推送需要有主键的关系表");
                svc.put("max_page_size", batchSize);
                for (int page = 1; ; page++) {
                    var result = queryEngine.execute(svc, Map.of("page", String.valueOf(page), "pageSize", String.valueOf(batchSize)));
                    if (result.records().isEmpty() && result.hasMore()) throw new BusinessException("未读取到下一批数据");
                    if (!result.records().isEmpty()) receiver.accept(result.records(), null);
                    if (!result.hasMore()) break;
                }
            } else {
                try (Connection conn = dataSourceService.openJdbcConnection(info)) {
                    if ("POSTGRESQL".equals(info.dsType())) conn.setAutoCommit(false);
                    var dialect = DqSqlDialect.fromDsType(info.dsType());
                    List<String> order = new ArrayList<>();
                    try (PreparedStatement ps = incremental
                            ? incrementalQuery(conn, dsId, str(svc.get("table_name")), dialect, watermarkCol, job, order)
                            : fullQuery(conn, svc, dialect)) {
                        ps.setFetchSize("MYSQL".equals(info.dsType()) ? Integer.MIN_VALUE : batchSize);
                        try (ResultSet rs = ps.executeQuery()) {
                            readBatches(rs, order, batchSize, receiver);
                        }
                    }
                }
            }
            jdbc.update("UPDATE data_push_job SET last_run_at=NOW(), updated_at=NOW() WHERE id=?", jobId);
        } catch (Exception ex) {
            error = Objects.toString(ex.getMessage(), ex.getClass().getSimpleName());
        }
        long duration = System.currentTimeMillis() - t0;
        jdbc.update("INSERT INTO data_push_log (push_job_id,trigger_type,status,record_count,prev_watermark,new_watermark,http_status,duration_ms,failed_batch,error_message) VALUES (?,?,?,?,?,?,?,?,?,?)",
                jobId, triggerType, error == null ? "SUCCESS" : "FAILED", progress.count, prevWatermark,
                progress.watermark, progress.httpStatus, duration, error == null ? null : progress.batch, error);
        if (error != null) throw new BusinessException("第 " + progress.batch + " 批失败，已确认 " + progress.count + " 条。" + error);
        Map<String,Object> out = new LinkedHashMap<>();
        out.put("status", "SUCCESS");
        out.put("targetType", targetType);
        out.put("recordCount", progress.count);
        out.put("batchCount", progress.batch - 1);
        out.put("prevWatermark", prevWatermark);
        out.put("newWatermark", progress.watermark);
        out.put("durationMs", duration);
        return out;
    }

    private static class Progress {
        int count;
        int batch = 1;
        Integer httpStatus;
        String watermark;
        Progress(String watermark) { this.watermark = watermark; }
    }

    @FunctionalInterface
    private interface BatchReceiver {
        void accept(List<Map<String,Object>> rows, List<String> cursor) throws Exception;
    }

    private PreparedStatement fullQuery(Connection conn, Map<String,Object> svc, DqSqlDialect dialect) throws SQLException {
        var query = queryEngine.compileForPush(svc, dialect);
        PreparedStatement ps = conn.prepareStatement(query.dataSql());
        int index = 1;
        for (Object value : query.dataParams()) ps.setObject(index++, value);
        return ps;
    }

    private PreparedStatement incrementalQuery(Connection conn, long dsId, String table, DqSqlDialect dialect,
                                                String column, Map<String,Object> job, List<String> order) throws Exception {
        if (column.isBlank()) throw new BusinessException("增量推送请指定水位字段");
        var keys = dataSourceService.getPrimaryKeyColumns(dsId, table);
        if (keys.isEmpty()) throw new BusinessException("增量推送需要可识别的表主键，请配置主键或使用全量推送");
        order.add(column);
        for (String key : keys) if (!column.equals(key)) order.add(key);
        String source = dialect.quoteTable(table);
        List<String> fields = order.stream().map(dialect::quoteIdent).toList();
        try (Statement st = conn.createStatement();
             ResultSet nulls = st.executeQuery("SELECT COUNT(*) FROM " + source + " WHERE " + fields.get(0) + " IS NULL")) {
            nulls.next();
            if (nulls.getLong(1) > 0) throw new BusinessException("水位字段 " + column + " 存在空值，请补齐后推送");
        }
        List<String> values = new ArrayList<>();
        if (job.get("watermark_val") != null) {
            values.add(job.get("watermark_val").toString());
            if (job.get("watermark_keys") != null) {
                values.addAll(objectMapper.readValue(job.get("watermark_keys").toString(), new TypeReference<List<String>>() {}));
                if (values.size() != order.size()) throw new BusinessException("表主键已变化，请重新创建推送任务");
            }
        }
        // (水位, 主键...) 的字典序条件。旧任务只有单列水位。
        String condition = "";
        for (int i = values.size() - 1; i >= 0; i--) {
            String f = fields.get(i);
            condition = f + " > ?" + (condition.isEmpty() ? "" : " OR (" + f + " = ? AND (" + condition + "))");
        }
        String sql = "SELECT * FROM " + source + (condition.isEmpty() ? "" : " WHERE " + condition)
                + " ORDER BY " + String.join(", ", fields);
        PreparedStatement ps = conn.prepareStatement(sql);
        if (!values.isEmpty()) {
            try (Statement st = conn.createStatement();
                 ResultSet meta = st.executeQuery("SELECT " + String.join(", ", fields) + " FROM " + source + " WHERE 1=0")) {
                int index = 1;
                for (int i = 0; i < values.size(); i++) {
                    int type = meta.getMetaData().getColumnType(i + 1);
                    ps.setObject(index++, values.get(i), type);
                    if (i + 1 < values.size()) ps.setObject(index++, values.get(i), type);
                }
            }
        }
        return ps;
    }

    private void readBatches(ResultSet rs, List<String> order, int size, BatchReceiver receiver) throws Exception {
        var md = rs.getMetaData();
        while (true) {
            List<Map<String,Object>> rows = new ArrayList<>(size);
            List<String> cursor = order.isEmpty() ? null : new ArrayList<>();
            while (rows.size() < size && rs.next()) {
                Map<String,Object> row = new LinkedHashMap<>();
                for (int i = 1; i <= md.getColumnCount(); i++) row.put(md.getColumnLabel(i), rs.getObject(i));
                rows.add(row);
                if (cursor != null) {
                    cursor.clear();
                    for (String field : order) cursor.add(rs.getString(field));
                }
            }
            if (rows.isEmpty()) break;
            receiver.accept(rows, cursor);
            if (rows.size() < size) break;
        }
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
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new BusinessException("Webhook 返回错误状态码: " + resp.statusCode());
            }
            return resp.statusCode();
        } else if ("DB_TABLE".equals(targetType)) {
            Long targetDsId = Long.parseLong(cfg.get("datasourceId").toString());
            String targetTable = DqSqlDialect.requireIdent(str(cfg.get("tableName")));
            try (Connection target = dataSourceService.openJdbcConnection(dataSourceService.getConnInfo(targetDsId))) {
                target.setAutoCommit(false);
                try {
                    insertRows(target, targetTable, records);
                    target.commit();
                } catch (Exception ex) {
                    target.rollback();
                    throw ex;
                }
            }
            return 200;
        } else if ("KAFKA".equals(targetType)) {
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
        throw new BusinessException("不支持的推送目标 " + targetType);
    }

    private void insertRows(Connection target, String table, List<Map<String,Object>> rows) throws SQLException {
        List<String> cols = new ArrayList<>(rows.get(0).keySet());
        String names = cols.stream().map(DqSqlDialect::requireIdent).collect(Collectors.joining(", "));
        String placeholders = String.join(", ", Collections.nCopies(cols.size(), "?"));
        try (PreparedStatement ps = target.prepareStatement("INSERT INTO " + table + " (" + names + ") VALUES (" + placeholders + ")")) {
            for (var row : rows) {
                if (!row.keySet().equals(rows.get(0).keySet())) throw new BusinessException("同一批次目标表字段不一致");
                for (int i = 0; i < cols.size(); i++) ps.setObject(i + 1, row.get(cols.get(i)));
                ps.addBatch();
            }
            int[] results = ps.executeBatch();
            if (results.length != rows.size()) throw new BusinessException("目标表未确认整批写入");
            for (int result : results) {
                if (result != 1 && result != Statement.SUCCESS_NO_INFO) throw new BusinessException("目标表未确认写入");
            }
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
