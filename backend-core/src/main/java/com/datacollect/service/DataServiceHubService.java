package com.datacollect.service;

import com.datacollect.common.BusinessException;
import com.datacollect.common.PageResult;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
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
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
@Order(60)
public class DataServiceHubService implements ApplicationRunner {
    private static final Pattern SAFE_IDENT = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*$");
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final DataSourceService dataSourceService;
    private final String kafkaBootstrap;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10)).build();

    public DataServiceHubService(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            DataSourceService dataSourceService,
            @Value("${KAFKA_BOOTSTRAP_SERVERS:kafka:9092}") String kafkaBootstrap) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.dataSourceService = dataSourceService;
        this.kafkaBootstrap = kafkaBootstrap;
    }

    @Override
    public void run(ApplicationArguments args) {
        Integer tagCnt = jdbc.queryForObject("SELECT COUNT(*) FROM data_tag", Integer.class);
        if (tagCnt == null || tagCnt == 0) {
            jdbc.update("INSERT INTO data_tag (dimension, name) VALUES ('DOMAIN','订单交易'),('DOMAIN','监测采集'),('DATA_TYPE','关系型表'),('DATA_TYPE','汇总宽表'),('SCENE','对外API开放'),('SCENE','报表导出分析')");
        }

        Integer resCnt = jdbc.queryForObject("SELECT COUNT(*) FROM data_resource", Integer.class);
        if (resCnt == null || resCnt == 0) {
            List<Long> dsIds = jdbc.queryForList("SELECT id FROM ds_datasource ORDER BY id ASC LIMIT 1", Long.class);
            long dsId = dsIds.isEmpty() ? 1L : dsIds.get(0);
            Long resId = jdbc.queryForObject(
                    "INSERT INTO data_resource (name, resource_type, datasource_id, table_name, created_by) VALUES (?, 'DB_TABLE', ?, 'demo_orders', 1) RETURNING id",
                    Long.class, "示例订单业务表", dsId);
            if (resId != null) {
                String reqParams = """
                        [
                          {"name": "region", "field": "region", "op": "EQ", "multiValue": true, "nullable": true, "defaultVal": ""},
                          {"name": "status", "field": "status", "op": "EQ", "multiValue": false, "nullable": true, "defaultVal": ""},
                          {"name": "min_amount", "field": "amount", "op": "GT", "multiValue": false, "nullable": true, "defaultVal": ""}
                        ]
                        """;
                String respFields = "[\"id\",\"order_no\",\"customer\",\"region\",\"amount\",\"status\",\"created_at\"]";
                Long svcId = jdbc.queryForObject(
                        "INSERT INTO data_service_api (service_code, name, category, resource_id, http_method, req_params_json, resp_fields_json, enabled, created_by) " +
                        "VALUES ('orders_query', '订单明细标准查询API', '交易服务', ?, 'GET', CAST(? AS JSONB), CAST(? AS JSONB), TRUE, 1) RETURNING id",
                        Long.class, resId, reqParams, respFields);

                List<Long> tagIds = jdbc.queryForList("SELECT id FROM data_tag ORDER BY id ASC", Long.class);
                if (svcId != null && tagIds.size() >= 6) {
                    jdbc.update(
                            "INSERT INTO data_product (name, description, delivery_type, service_ids, delivery_cfg, tag_ids, published, created_by) VALUES " +
                            "('订单开放查询 API 产品', '提供按地区、状态与金额过滤的标准 REST API 查询能力', 'API', CAST(? AS JSONB), '{}'::jsonb, CAST(? AS JSONB), TRUE, 1)," +
                            "('订单数据一键打包下载', '实时导出标准 CSV 格式订单明细文件供离线分析', 'DOWNLOAD', CAST(? AS JSONB), '{\"format\":\"CSV\"}'::jsonb, CAST(? AS JSONB), TRUE, 1)," +
                            "('订单数据流推送产品', '支持将订单明细实时推送至 Kafka Topic 或外部 Webhook', 'PUSH', CAST(? AS JSONB), '{\"targetType\":\"KAFKA\",\"topic\":\"dc-product-push\"}'::jsonb, CAST(? AS JSONB), TRUE, 1)",
                            "[" + svcId + "]", "[" + tagIds.get(0) + "," + tagIds.get(2) + "," + tagIds.get(4) + "]",
                            "[" + svcId + "]", "[" + tagIds.get(0) + "," + tagIds.get(2) + "," + tagIds.get(5) + "]",
                            "[" + svcId + "]", "[" + tagIds.get(0) + "," + tagIds.get(3) + "," + tagIds.get(4) + "]");
                }
            }
        }
    }

    // ==================== 1. 统一数据资源管理、预览与字段级统计 ====================
    public List<Map<String, Object>> listResources() {
        return jdbc.queryForList("SELECT * FROM data_resource ORDER BY id DESC");
    }

    public Long createResource(String name, String resourceType, Long datasourceId, String tableName, Long fileId, Long userId) {
        return jdbc.queryForObject(
                "INSERT INTO data_resource (name, resource_type, datasource_id, table_name, file_id, created_by) VALUES (?, ?, ?, ?, ?, ?) RETURNING id",
                Long.class, name, resourceType.toUpperCase(), datasourceId, tableName, fileId, userId);
    }

    public void deleteResource(Long id) {
        jdbc.update("DELETE FROM data_resource WHERE id = ?", id);
    }

    public PageResult<Map<String, Object>> previewResource(Long id, DataSourceConfigDto.QueryRequest req) {
        Map<String, Object> res = getResource(id);
        Long dsId = res.get("datasource_id") != null ? ((Number) res.get("datasource_id")).longValue() : null;
        String tbl = (String) res.get("table_name");
        if (dsId == null || tbl == null) {
            throw new BusinessException("该资源未绑定数据库表，无法进行表格预览");
        }
        DataSourceConfigDto.QueryRequest actualReq = new DataSourceConfigDto.QueryRequest(
                tbl, req.filterColumn(), req.filterOp(), req.filterValue(), req.safePage(), req.safeSize());
        return dataSourceService.queryTable(dsId, actualReq);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> profileResource(Long id) {
        Map<String, Object> res = getResource(id);
        Long dsId = res.get("datasource_id") != null ? ((Number) res.get("datasource_id")).longValue() : null;
        String tbl = (String) res.get("table_name");
        if (dsId == null || tbl == null) {
            throw new BusinessException("该资源未绑定数据库表，无法进行字段级统计");
        }
        Map<String, Object> stats = new LinkedHashMap<>(dataSourceService.statsTable(dsId, tbl));
        List<Map<String, Object>> cols = (List<Map<String, Object>>) stats.getOrDefault("columns", List.of());
        // 为非数值字段补充枚举值 Top-5 分布
        for (Map<String, Object> col : cols) {
            if (!col.containsKey("avg")) {
                String colName = String.valueOf(col.get("column"));
                try {
                    Map<String, Object> dist = dataSourceService.executeSql(dsId,
                            "SELECT CAST(" + colName + " AS TEXT) AS val, COUNT(*) AS cnt FROM " + tbl +
                            " WHERE " + colName + " IS NOT NULL GROUP BY 1 ORDER BY cnt DESC LIMIT 5");
                    col.put("topValues", dist.getOrDefault("rows", List.of()));
                } catch (Exception ignored) {
                    col.put("topValues", List.of());
                }
            }
        }
        jdbc.update("UPDATE data_resource SET profile_json = CAST(? AS JSONB) WHERE id = ?", toJson(stats), id);
        return stats;
    }

    private Map<String, Object> getResource(Long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM data_resource WHERE id = ?", id);
        if (rows.isEmpty()) throw new BusinessException(404, "数据资源不存在: " + id);
        return rows.get(0);
    }

    // ==================== 2. 数据服务封装与内置动态 API 网关 ====================
    public List<Map<String, Object>> listServices() {
        return jdbc.queryForList(
                "SELECT s.*, r.name AS resource_name, r.table_name FROM data_service_api s " +
                "JOIN data_resource r ON s.resource_id = r.id ORDER BY s.id DESC");
    }

    public Long createService(Map<String, Object> body, Long userId) {
        return jdbc.queryForObject(
                "INSERT INTO data_service_api (service_code, name, category, resource_id, http_method, headers_json, req_params_json, resp_fields_json, doc_file_id, enabled, created_by) " +
                "VALUES (?, ?, ?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB), CAST(? AS JSONB), ?, TRUE, ?) RETURNING id",
                Long.class,
                body.get("serviceCode"), body.get("name"), body.getOrDefault("category", "通用服务"),
                Long.parseLong(body.get("resourceId").toString()),
                body.getOrDefault("httpMethod", "GET"),
                toJson(body.getOrDefault("headers", List.of())),
                toJson(body.getOrDefault("reqParams", List.of())),
                toJson(body.getOrDefault("respFields", List.of())),
                body.get("docFileId") != null ? Long.parseLong(body.get("docFileId").toString()) : null,
                userId);
    }

    public void updateServiceDoc(Long serviceId, Long docFileId) {
        jdbc.update("UPDATE data_service_api SET doc_file_id = ? WHERE id = ?", docFileId, serviceId);
    }

    public Map<String, Object> invokeOpenApi(String serviceCode, Map<String, String> queryParams, String callerKey) {
        long t0 = System.currentTimeMillis();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT s.*, r.datasource_id, r.table_name FROM data_service_api s JOIN data_resource r ON s.resource_id = r.id WHERE s.service_code = ?",
                serviceCode);
        if (rows.isEmpty()) throw new BusinessException(404, "数据服务接口不存在: " + serviceCode);
        Map<String, Object> svc = rows.get(0);
        Long svcId = ((Number) svc.get("id")).longValue();
        if (!Boolean.TRUE.equals(svc.get("enabled"))) {
            logCall(svcId, serviceCode, callerKey, 403, System.currentTimeMillis() - t0);
            throw new BusinessException(403, "该数据服务已下线");
        }

        try {
            Long dsId = ((Number) svc.get("datasource_id")).longValue();
            String tbl = String.valueOf(svc.get("table_name"));
            List<Map<String, Object>> paramDefs = parseList(svc.get("req_params_json"));
            List<String> respFields = parseStringList(svc.get("resp_fields_json"));

            String selectCols = respFields.isEmpty() ? "*" : respFields.stream().filter(this::isSafeIdent).collect(Collectors.joining(", "));
            List<String> wheres = new ArrayList<>();

            for (Map<String, Object> pd : paramDefs) {
                String pName = String.valueOf(pd.get("name"));
                String field = String.valueOf(pd.get("field"));
                String op = String.valueOf(pd.getOrDefault("op", "EQ")).toUpperCase();
                boolean multi = Boolean.TRUE.equals(pd.get("multiValue"));
                boolean nullable = !Boolean.FALSE.equals(pd.get("nullable"));
                String defVal = pd.get("defaultVal") != null ? pd.get("defaultVal").toString() : "";

                String rawVal = queryParams.getOrDefault(pName, defVal);
                if (rawVal == null || rawVal.isBlank()) {
                    if (!nullable) throw new BusinessException("缺少必填参数: " + pName);
                    continue;
                }
                if (!isSafeIdent(field)) continue;

                if (multi && rawVal.contains(",")) {
                    String inVals = Arrays.stream(rawVal.split(","))
                            .map(v -> "'" + esc(v.trim()) + "'").collect(Collectors.joining(","));
                    wheres.add("CAST(" + field + " AS TEXT) IN (" + inVals + ")");
                } else {
                    switch (op) {
                        case "NE" -> wheres.add("CAST(" + field + " AS TEXT) <> '" + esc(rawVal) + "'");
                        case "LIKE" -> wheres.add("CAST(" + field + " AS TEXT) LIKE '%" + esc(rawVal) + "%'");
                        case "GT" -> wheres.add(field + " > " + numOrQuote(rawVal));
                        case "LT" -> wheres.add(field + " < " + numOrQuote(rawVal));
                        default -> wheres.add("CAST(" + field + " AS TEXT) = '" + esc(rawVal) + "'");
                    }
                }
            }

            int limit = Math.min(Math.max(parseInt(queryParams.get("limit"), 100), 1), 1000);
            String sql = "SELECT " + selectCols + " FROM " + tbl +
                    (wheres.isEmpty() ? "" : " WHERE " + String.join(" AND ", wheres)) +
                    " LIMIT " + limit;

            Map<String, Object> execRes = dataSourceService.executeSql(dsId, sql);
            long latency = System.currentTimeMillis() - t0;
            logCall(svcId, serviceCode, callerKey, 200, latency);
            return Map.of(
                    "serviceCode", serviceCode,
                    "serviceName", svc.get("name"),
                    "latencyMs", latency,
                    "count", execRes.getOrDefault("count", 0),
                    "records", execRes.getOrDefault("rows", List.of())
            );
        } catch (Exception e) {
            logCall(svcId, serviceCode, callerKey, 500, System.currentTimeMillis() - t0);
            throw e instanceof BusinessException be ? be : new BusinessException("数据服务调用失败: " + e.getMessage());
        }
    }

    private void logCall(Long svcId, String code, String caller, int status, long latency) {
        jdbc.update("INSERT INTO data_service_call_log (service_id, service_code, caller_key, status_code, latency_ms) VALUES (?, ?, ?, ?, ?)",
                svcId, code, caller != null ? caller : "anonymous", status, (int) latency);
    }

    public Map<String, Object> apiMonitorStats() {
        Long apiCount = jdbc.queryForObject("SELECT COUNT(*) FROM data_service_api", Long.class);
        Long totalCalls = jdbc.queryForObject("SELECT COUNT(*) FROM data_service_call_log", Long.class);
        List<Map<String, Object>> byCategory = jdbc.queryForList(
                "SELECT s.category, COUNT(l.id) AS call_count FROM data_service_api s LEFT JOIN data_service_call_log l ON s.id = l.service_id GROUP BY s.category");
        List<Map<String, Object>> ranking = jdbc.queryForList(
                "SELECT s.service_code, s.name, COUNT(l.id) AS call_count, ROUND(COALESCE(AVG(l.latency_ms),0)::numeric, 1) AS avg_latency " +
                "FROM data_service_api s LEFT JOIN data_service_call_log l ON s.id = l.service_id GROUP BY s.service_code, s.name ORDER BY call_count DESC LIMIT 10");
        List<Map<String, Object>> trend = jdbc.queryForList(
                "SELECT TO_CHAR(DATE_TRUNC('day', called_at), 'YYYY-MM-DD') AS day, COUNT(*) AS call_count FROM data_service_call_log GROUP BY 1 ORDER BY 1 ASC");
        List<Map<String, Object>> recentLogs = jdbc.queryForList(
                "SELECT * FROM data_service_call_log ORDER BY called_at DESC LIMIT 50");

        return Map.of(
                "apiCount", apiCount != null ? apiCount : 0,
                "totalCalls", totalCalls != null ? totalCalls : 0,
                "byCategory", byCategory,
                "ranking", ranking,
                "trend", trend,
                "recentLogs", recentLogs
        );
    }

    // ==================== 3. 多维标签、数据产品与门户 ====================
    public List<Map<String, Object>> listTags() {
        return jdbc.queryForList("SELECT * FROM data_tag ORDER BY dimension, id");
    }

    public Long createTag(String dimension, String name) {
        return jdbc.queryForObject("INSERT INTO data_tag (dimension, name) VALUES (?, ?) RETURNING id",
                Long.class, dimension.toUpperCase(), name);
    }

    public void deleteTag(Long id) {
        jdbc.update("DELETE FROM data_tag WHERE id = ?", id);
    }

    public List<Map<String, Object>> listProducts(boolean onlyPublished, String keyword, List<Long> tagIds) {
        List<Map<String, Object>> all = jdbc.queryForList(
                onlyPublished ? "SELECT * FROM data_product WHERE published = TRUE ORDER BY id DESC"
                              : "SELECT * FROM data_product ORDER BY id DESC");
        List<Map<String, Object>> tags = listTags();
        Map<Long, Map<String, Object>> tagMap = new HashMap<>();
        for (Map<String, Object> t : tags) tagMap.put(((Number) t.get("id")).longValue(), t);

        List<Map<String, Object>> filtered = new ArrayList<>();
        for (Map<String, Object> p : all) {
            String name = String.valueOf(p.getOrDefault("name", ""));
            String desc = String.valueOf(p.getOrDefault("description", ""));
            if (keyword != null && !keyword.isBlank()) {
                String kw = keyword.toLowerCase();
                if (!name.toLowerCase().contains(kw) && !desc.toLowerCase().contains(kw)) continue;
            }
            List<Long> pTagIds = parseLongList(p.get("tag_ids"));
            if (tagIds != null && !tagIds.isEmpty()) {
                boolean matchAll = tagIds.stream().allMatch(pTagIds::contains);
                if (!matchAll) continue;
            }
            p.put("tags", pTagIds.stream().map(tagMap::get).filter(Objects::nonNull).toList());
            p.put("serviceIds", parseLongList(p.get("service_ids")));
            filtered.add(p);
        }
        return filtered;
    }

    public Long createProduct(Map<String, Object> body, Long userId) {
        return jdbc.queryForObject(
                "INSERT INTO data_product (name, description, delivery_type, service_ids, delivery_cfg, tag_ids, published, created_by) " +
                "VALUES (?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB), CAST(? AS JSONB), ?, ?) RETURNING id",
                Long.class,
                body.get("name"), body.getOrDefault("description", ""),
                String.valueOf(body.getOrDefault("deliveryType", "API")).toUpperCase(),
                toJson(body.getOrDefault("serviceIds", List.of())),
                toJson(body.getOrDefault("deliveryCfg", Map.of())),
                toJson(body.getOrDefault("tagIds", List.of())),
                Boolean.TRUE.equals(body.get("published")),
                userId);
    }

    @SuppressWarnings("unchecked")
    public byte[] downloadProductCsv(Long productId) {
        Map<String, Object> prod = getProduct(productId);
        List<Long> svcIds = parseLongList(prod.get("service_ids"));
        if (svcIds.isEmpty()) throw new BusinessException("该数据产品未绑定任何数据服务");
        String code = jdbc.queryForObject("SELECT service_code FROM data_service_api WHERE id = ?", String.class, svcIds.get(0));
        Map<String, Object> res = invokeOpenApi(code, Map.of("limit", "1000"), "portal-download");
        List<Map<String, Object>> records = (List<Map<String, Object>>) res.getOrDefault("records", List.of());

        StringBuilder csv = new StringBuilder();
        if (!records.isEmpty()) {
            List<String> cols = new ArrayList<>(records.get(0).keySet());
            csv.append(String.join(",", cols)).append("\n");
            for (Map<String, Object> r : records) {
                csv.append(cols.stream().map(c -> {
                    Object v = r.get(c);
                    String s = v == null ? "" : v.toString().replace("\"", "\"\"");
                    return s.contains(",") ? "\"" + s + "\"" : s;
                }).collect(Collectors.joining(","))).append("\n");
            }
        }
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> triggerProductPush(Long productId) throws Exception {
        Map<String, Object> prod = getProduct(productId);
        List<Long> svcIds = parseLongList(prod.get("service_ids"));
        if (svcIds.isEmpty()) throw new BusinessException("该数据产品未绑定任何数据服务");
        String code = jdbc.queryForObject("SELECT service_code FROM data_service_api WHERE id = ?", String.class, svcIds.get(0));
        Map<String, Object> data = invokeOpenApi(code, Map.of("limit", "100"), "portal-push");
        Map<String, Object> cfg = parseMap(prod.get("delivery_cfg"));
        String targetType = String.valueOf(cfg.getOrDefault("targetType", "KAFKA")).toUpperCase();
        String payload = objectMapper.writeValueAsString(data);

        if ("WEBHOOK".equals(targetType) && cfg.get("webhookUrl") != null) {
            HttpResponse<String> r = httpClient.send(
                    HttpRequest.newBuilder().uri(URI.create(cfg.get("webhookUrl").toString()))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(payload)).build(),
                    HttpResponse.BodyHandlers.ofString());
            return Map.of("pushed", true, "targetType", "WEBHOOK", "httpStatus", r.statusCode(), "recordCount", data.get("count"));
        } else {
            String topic = String.valueOf(cfg.getOrDefault("topic", "dc-product-push"));
            Properties props = new Properties();
            props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaBootstrap);
            props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
            props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
            try (KafkaProducer<String, String> producer = new KafkaProducer<>(props)) {
                producer.send(new ProducerRecord<>(topic, payload)).get(5, TimeUnit.SECONDS);
            }
            return Map.of("pushed", true, "targetType", "KAFKA", "topic", topic, "recordCount", data.get("count"));
        }
    }

    private Map<String, Object> getProduct(Long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM data_product WHERE id = ?", id);
        if (rows.isEmpty()) throw new BusinessException(404, "数据产品不存在: " + id);
        return rows.get(0);
    }

    private boolean isSafeIdent(String s) { return s != null && SAFE_IDENT.matcher(s).matches(); }
    private String esc(String s) { return s.replace("'", "''"); }
    private String numOrQuote(String s) { try { Double.parseDouble(s); return s; } catch (Exception e) { return "'" + esc(s) + "'"; } }
    private int parseInt(String s, int def) { try { return s == null ? def : Integer.parseInt(s); } catch (Exception e) { return def; } }
    private String toJson(Object o) { try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "{}"; } }
    private Map<String, Object> parseMap(Object o) { if (o == null) return Map.of(); try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return Map.of(); } }
    private List<Map<String, Object>> parseList(Object o) { if (o == null) return List.of(); try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); } }
    private List<String> parseStringList(Object o) { if (o == null) return List.of(); try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); } }
    private List<Long> parseLongList(Object o) { if (o == null) return List.of(); try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); } }
}
