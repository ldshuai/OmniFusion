package com.datacollect.service;

import com.alibaba.excel.EasyExcel;
import com.datacollect.common.BusinessException;
import com.datacollect.common.PageResult;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.datasource.FileResourceService;
import com.datacollect.quality.QualityService;
import com.datacollect.quality.engine.SqlSafetyChecker;
import com.datacollect.service.engine.OpenApiDocGenerator;
import com.datacollect.service.gateway.OpenApiGatewayService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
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
    private QualityService qualityService;
    private OpenApiGatewayService gatewayService;
    private OpenApiDocGenerator openApiDocGenerator;
    private FileResourceService fileResourceService;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10)).build();

    @Autowired(required = false)
    public void setQualityService(@Lazy QualityService qualityService) {
        this.qualityService = qualityService;
    }

    @Autowired(required = false)
    public void setGatewayService(@Lazy OpenApiGatewayService gatewayService) {
        this.gatewayService = gatewayService;
    }

    @Autowired(required = false)
    public void setOpenApiDocGenerator(@Lazy OpenApiDocGenerator openApiDocGenerator) {
        this.openApiDocGenerator = openApiDocGenerator;
    }

    @Autowired(required = false)
    public void setFileResourceService(@Lazy FileResourceService fileResourceService) {
        this.fileResourceService = fileResourceService;
    }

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
        return jdbc.queryForList(
                "SELECT r.*, ds.name AS datasource_name, ds.ds_type AS datasource_type, " +
                "f.name AS file_name, f.file_type AS file_type, " +
                "(SELECT COUNT(*) FROM data_resource_column c WHERE c.resource_id = r.id) AS dictionary_count " +
                "FROM data_resource r " +
                "LEFT JOIN ds_datasource ds ON r.datasource_id = ds.id " +
                "LEFT JOIN ds_file_resource f ON r.file_id = f.id " +
                "ORDER BY r.id DESC");
    }

    public Long createResource(String name, String resourceType, Long datasourceId, String tableName, Long fileId, Long userId) {
        return createResource(name, resourceType, datasourceId, tableName, fileId, "", userId);
    }

    public Long createResource(String name, String resourceType, Long datasourceId, String tableName, Long fileId, String description, Long userId) {
        if (name == null || name.isBlank()) throw new BusinessException("资源名称不能为空");
        String type = (resourceType == null || resourceType.isBlank()) ? "DB_TABLE" : resourceType.toUpperCase(Locale.ROOT);
        if ("DATA_FILE".equals(type) || "FILE".equals(type)) {
            if (fileId == null) throw new BusinessException("数据文件类型资源必须绑定已上传文件");
        } else {
            if (datasourceId == null || tableName == null || tableName.isBlank()) {
                throw new BusinessException("数据库/表输出资源必须选择数据源并填写表名");
            }
        }
        return jdbc.queryForObject(
                "INSERT INTO data_resource (name, resource_type, datasource_id, table_name, file_id, description, created_by) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id",
                Long.class, name.trim(), type, datasourceId, tableName != null ? tableName.trim() : null,
                fileId, description != null ? description : "", userId);
    }

    public void updateResource(Long id, Map<String, Object> body) {
        Map<String, Object> existing = getResource(id);
        String name = body.get("name") != null ? String.valueOf(body.get("name")).trim() : String.valueOf(existing.get("name"));
        if (name.isBlank()) throw new BusinessException("资源名称不能为空");
        String type = body.get("resourceType") != null
                ? String.valueOf(body.get("resourceType")).toUpperCase(Locale.ROOT)
                : String.valueOf(existing.getOrDefault("resource_type", "DB_TABLE"));
        Long dsId = body.containsKey("datasourceId")
                ? (body.get("datasourceId") != null && !body.get("datasourceId").toString().isBlank() ? Long.parseLong(body.get("datasourceId").toString()) : null)
                : (existing.get("datasource_id") != null ? ((Number) existing.get("datasource_id")).longValue() : null);
        String tbl = body.containsKey("tableName")
                ? (body.get("tableName") != null ? String.valueOf(body.get("tableName")).trim() : null)
                : (String) existing.get("table_name");
        Long fileId = body.containsKey("fileId")
                ? (body.get("fileId") != null && !body.get("fileId").toString().isBlank() ? Long.parseLong(body.get("fileId").toString()) : null)
                : (existing.get("file_id") != null ? ((Number) existing.get("file_id")).longValue() : null);
        String sensitivity = body.get("sensitivity") != null
                ? String.valueOf(body.get("sensitivity")).toUpperCase(Locale.ROOT)
                : String.valueOf(existing.getOrDefault("sensitivity", "L1"));
        String desc = body.containsKey("description")
                ? String.valueOf(body.getOrDefault("description", ""))
                : String.valueOf(existing.getOrDefault("description", ""));
        jdbc.update(
                "UPDATE data_resource SET name=?, resource_type=?, datasource_id=?, table_name=?, file_id=?, sensitivity=?, description=? WHERE id=?",
                name, type, dsId, tbl, fileId, sensitivity, desc, id);
    }

    public void deleteResource(Long id) {
        jdbc.update("DELETE FROM data_resource WHERE id = ?", id);
    }

    public PageResult<Map<String, Object>> previewResource(Long id, DataSourceConfigDto.QueryRequest req) {
        Map<String, Object> res = getResource(id);
        Long dsId = res.get("datasource_id") != null ? ((Number) res.get("datasource_id")).longValue() : null;
        String tbl = (String) res.get("table_name");
        Long fileId = res.get("file_id") != null ? ((Number) res.get("file_id")).longValue() : null;
        if (dsId != null && tbl != null && !tbl.isBlank()) {
            DataSourceConfigDto.QueryRequest actualReq = new DataSourceConfigDto.QueryRequest(
                    tbl, req.filterColumn(), req.filterOp(), req.filterValue(), req.safePage(), req.safeSize());
            return dataSourceService.queryTable(dsId, actualReq);
        }
        if (fileId != null) {
            List<Map<String, Object>> allRows = loadFileRows(fileId);
            List<Map<String, Object>> filtered = filterInMemoryRows(allRows, req.filterColumn(), req.filterOp(), req.filterValue());
            int page = req.safePage();
            int size = req.safeSize();
            int from = Math.min((page - 1) * size, filtered.size());
            int to = Math.min(from + size, filtered.size());
            return new PageResult<>(filtered.subList(from, to), filtered.size(), page, size);
        }
        throw new BusinessException("该资源未绑定数据库表或可解析数据文件，无法进行表格预览");
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> profileResource(Long id) {
        Map<String, Object> res = getResource(id);
        Long dsId = res.get("datasource_id") != null ? ((Number) res.get("datasource_id")).longValue() : null;
        String tbl = (String) res.get("table_name");
        Long fileId = res.get("file_id") != null ? ((Number) res.get("file_id")).longValue() : null;

        Map<String, Object> stats;
        if (dsId != null && tbl != null && !tbl.isBlank()) {
            stats = new LinkedHashMap<>(dataSourceService.statsTable(dsId, tbl));
            List<Map<String, Object>> cols = (List<Map<String, Object>>) stats.getOrDefault("columns", List.of());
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
        } else if (fileId != null) {
            List<Map<String, Object>> rows = loadFileRows(fileId);
            stats = computeInMemoryProfile(rows);
        } else {
            throw new BusinessException("该资源未绑定数据库表或可解析数据文件，无法进行字段级统计");
        }
        jdbc.update("UPDATE data_resource SET profile_json = CAST(? AS JSONB) WHERE id = ?", toJson(stats), id);
        return stats;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> loadFileRows(Long fileId) {
        if (fileResourceService == null) throw new BusinessException("文件服务未就绪");
        Map<String, Object> fRec = fileResourceService.getById(fileId);
        String fileType = String.valueOf(fRec.getOrDefault("file_type", "")).toUpperCase(Locale.ROOT);
        String fileName = String.valueOf(fRec.getOrDefault("name", "")).toLowerCase(Locale.ROOT);
        try (InputStream is = fileResourceService.openStream(fRec)) {
            byte[] bytes = is.readAllBytes();
            if ("CSV".equals(fileType) || fileName.endsWith(".csv")) {
                List<Map<String, Object>> out = new ArrayList<>();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8))) {
                    String headerLine = br.readLine();
                    if (headerLine == null) return out;
                    if (headerLine.startsWith("\uFEFF")) headerLine = headerLine.substring(1);
                    String[] headers = headerLine.split(",", -1);
                    String line;
                    while ((line = br.readLine()) != null && out.size() < 5000) {
                        if (line.isBlank()) continue;
                        String[] vals = line.split(",", -1);
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int i = 0; i < headers.length; i++) {
                            String h = headers[i].trim().replaceAll("^\"|\"$", "");
                            String v = i < vals.length ? vals[i].trim().replaceAll("^\"|\"$", "") : null;
                            row.put(h.isEmpty() ? "col_" + i : h, (v == null || v.isEmpty()) ? null : v);
                        }
                        out.add(row);
                    }
                }
                return out;
            } else if ("EXCEL".equals(fileType) || fileName.endsWith(".xlsx") || fileName.endsWith(".xls")) {
                List<Map<Integer, String>> raw = EasyExcel.read(new ByteArrayInputStream(bytes)).sheet(0).headRowNumber(0).doReadSync();
                List<Map<String, Object>> out = new ArrayList<>();
                if (raw.isEmpty()) return out;
                Map<Integer, String> headerMap = raw.get(0);
                for (int r = 1; r < raw.size() && out.size() < 5000; r++) {
                    Map<Integer, String> src = raw.get(r);
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (Map.Entry<Integer, String> h : headerMap.entrySet()) {
                        String col = h.getValue() != null && !h.getValue().isBlank() ? h.getValue().trim() : "col_" + h.getKey();
                        String v = src.get(h.getKey());
                        row.put(col, (v == null || v.isBlank()) ? null : v);
                    }
                    out.add(row);
                }
                return out;
            } else if ("JSON".equals(fileType) || fileName.endsWith(".json")) {
                Object parsed = objectMapper.readValue(bytes, Object.class);
                if (parsed instanceof List<?> list) {
                    List<Map<String, Object>> out = new ArrayList<>();
                    for (Object item : list) {
                        if (item instanceof Map<?, ?> m && out.size() < 5000) {
                            Map<String, Object> row = new LinkedHashMap<>();
                            m.forEach((k, v) -> row.put(String.valueOf(k), v));
                            out.add(row);
                        }
                    }
                    return out;
                } else if (parsed instanceof Map<?, ?> m) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    m.forEach((k, v) -> row.put(String.valueOf(k), v));
                    return List.of(row);
                }
            }
            throw new BusinessException("暂仅支持 CSV / Excel / JSON 格式数据文件的表格预览与统计");
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("解析数据文件失败: " + e.getMessage());
        }
    }

    private List<Map<String, Object>> filterInMemoryRows(List<Map<String, Object>> rows, String col, String op, String val) {
        if (col == null || col.isBlank() || val == null || val.isBlank()) return rows;
        String normOp = op == null ? "LIKE" : op.trim().toUpperCase(Locale.ROOT);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Object raw = r.get(col);
            if (raw == null) continue;
            String s = raw.toString();
            boolean hit = switch (normOp) {
                case "EQ", "=" -> s.equals(val);
                case "NE", "!=", "<>" -> !s.equals(val);
                case "GT", ">" -> compareNumericOrLex(s, val) > 0;
                case "LT", "<" -> compareNumericOrLex(s, val) < 0;
                default -> s.toLowerCase(Locale.ROOT).contains(val.toLowerCase(Locale.ROOT));
            };
            if (hit) out.add(r);
        }
        return out;
    }

    private int compareNumericOrLex(String a, String b) {
        try {
            return Double.compare(Double.parseDouble(a), Double.parseDouble(b));
        } catch (Exception e) {
            return a.compareTo(b);
        }
    }

    private Map<String, Object> computeInMemoryProfile(List<Map<String, Object>> rows) {
        LinkedHashSet<String> colNames = new LinkedHashSet<>();
        for (Map<String, Object> r : rows) colNames.addAll(r.keySet());
        List<Map<String, Object>> colStats = new ArrayList<>();
        for (String col : colNames) {
            long nullCnt = 0;
            List<Double> nums = new ArrayList<>();
            Map<String, Long> freq = new HashMap<>();
            boolean allNumeric = true;
            for (Map<String, Object> r : rows) {
                Object v = r.get(col);
                if (v == null || v.toString().isBlank()) {
                    nullCnt++;
                    continue;
                }
                String s = v.toString();
                freq.merge(s, 1L, Long::sum);
                try {
                    nums.add(Double.parseDouble(s));
                } catch (Exception e) {
                    allNumeric = false;
                }
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("column", col);
            item.put("type", (allNumeric && !nums.isEmpty()) ? "NUMBER" : "VARCHAR");
            item.put("nullCount", nullCnt);
            item.put("distinctCount", (long) freq.size());
            if (allNumeric && !nums.isEmpty()) {
                double min = nums.stream().mapToDouble(Double::doubleValue).min().orElse(0);
                double max = nums.stream().mapToDouble(Double::doubleValue).max().orElse(0);
                double avg = nums.stream().mapToDouble(Double::doubleValue).average().orElse(0);
                item.put("min", min);
                item.put("max", max);
                item.put("avg", Math.round(avg * 100.0) / 100.0);
            } else {
                List<Map<String, Object>> top = freq.entrySet().stream()
                        .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                        .limit(5)
                        .map(e -> {
                            Map<String, Object> m = new LinkedHashMap<>();
                            m.put("val", e.getKey());
                            m.put("cnt", e.getValue());
                            return m;
                        })
                        .toList();
                item.put("topValues", top);
            }
            colStats.add(item);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("rowCount", (long) rows.size());
        res.put("columnCount", colStats.size());
        res.put("columns", colStats);
        return res;
    }

    private Map<String, Object> getResource(Long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM data_resource WHERE id = ?", id);
        if (rows.isEmpty()) throw new BusinessException(404, "数据资源不存在: " + id);
        return rows.get(0);
    }

    // ==================== 2. 数据服务封装与内置动态 API 网关 ====================
    public List<Map<String, Object>> listServices() {
        return jdbc.queryForList(
                "SELECT s.*, r.name AS resource_name, r.table_name, r.datasource_id, df.name AS doc_file_name, " +
                "(SELECT v.published_at FROM data_service_api_version v WHERE v.service_id=s.id " +
                " ORDER BY v.version_no DESC LIMIT 1) AS last_published_at " +
                "FROM data_service_api s " +
                "JOIN data_resource r ON s.resource_id = r.id " +
                "LEFT JOIN ds_file_resource df ON s.doc_file_id = df.id " +
                "ORDER BY s.id DESC");
    }

    public Long createService(Map<String, Object> body, Long userId) {
        String apiMode = String.valueOf(body.getOrDefault("apiMode", "WIZARD")).toUpperCase(Locale.ROOT);
        String sqlTemplate = body.get("sqlTemplate") != null ? body.get("sqlTemplate").toString().trim() : null;
        if ("SQL".equals(apiMode)) {
            if (sqlTemplate == null || sqlTemplate.isBlank()) {
                throw new BusinessException("SQL 模板模式必须填写只读 SELECT SQL");
            }
            String sanitized = sqlTemplate.replaceAll("#\\{\\s*[a-zA-Z_][a-zA-Z0-9_]*\\s*}", "''")
                    .replaceAll("/\\*\\[|\\]\\*/", " ");
            SqlSafetyChecker.validateReadOnlySelect(sanitized);
        }
        String status = String.valueOf(body.getOrDefault("status", "PUBLISHED")).toUpperCase(Locale.ROOT);
        boolean enabled = !"OFFLINE".equals(status);
        String authMode = String.valueOf(body.getOrDefault("authMode", "NONE")).toUpperCase(Locale.ROOT);
        int cacheTtl = body.get("cacheTtlSec") instanceof Number n ? n.intValue() : 0;
        int timeoutSec = body.get("timeoutSec") instanceof Number n ? n.intValue() : 30;
        int maxPageSize = body.get("maxPageSize") instanceof Number n ? n.intValue() : 1000;
        int qpsLimit = body.get("qpsLimit") instanceof Number n ? n.intValue() : 50;

        Long id = jdbc.queryForObject(
                "INSERT INTO data_service_api (service_code, name, category, resource_id, http_method, headers_json, req_params_json, resp_fields_json, doc_file_id, enabled, " +
                "api_mode, sql_template, order_by_json, masking_json, auth_mode, status, current_version, cache_ttl_sec, timeout_sec, max_page_size, qps_limit, description, created_by) " +
                "VALUES (?, ?, ?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB), CAST(? AS JSONB), ?, ?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB), ?, ?, 1, ?, ?, ?, ?, ?, ?) RETURNING id",
                Long.class,
                body.get("serviceCode"), body.get("name"), body.getOrDefault("category", "通用服务"),
                Long.parseLong(body.get("resourceId").toString()),
                body.getOrDefault("httpMethod", "GET"),
                toJson(body.getOrDefault("headers", List.of())),
                toJson(body.getOrDefault("reqParams", List.of())),
                toJson(body.getOrDefault("respFields", List.of())),
                body.get("docFileId") != null ? Long.parseLong(body.get("docFileId").toString()) : null,
                enabled,
                apiMode, sqlTemplate,
                toJson(body.getOrDefault("orderBy", List.of())),
                toJson(body.getOrDefault("masking", List.of())),
                authMode, status, cacheTtl, timeoutSec, maxPageSize, qpsLimit,
                String.valueOf(body.getOrDefault("description", "")),
                userId);

        if (id != null && "PUBLISHED".equals(status)) {
            saveApiVersionSnapshot(id, 1, "初始发布", userId);
        }
        return id;
    }

    public void updateService(Long id, Map<String, Object> body) {
        Map<String, Object> existing = getServiceById(id);
        String apiMode = body.containsKey("apiMode")
                ? String.valueOf(body.get("apiMode")).toUpperCase(Locale.ROOT)
                : String.valueOf(existing.getOrDefault("api_mode", "WIZARD"));
        String sqlTemplate = body.containsKey("sqlTemplate")
                ? (body.get("sqlTemplate") != null ? body.get("sqlTemplate").toString().trim() : null)
                : (String) existing.get("sql_template");
        if ("SQL".equals(apiMode)) {
            if (sqlTemplate == null || sqlTemplate.isBlank()) {
                throw new BusinessException("SQL 模板模式必须填写只读 SELECT SQL");
            }
            String sanitized = sqlTemplate.replaceAll("#\\{\\s*[a-zA-Z_][a-zA-Z0-9_]*\\s*}", "''")
                    .replaceAll("/\\*\\[|\\]\\*/", " ");
            SqlSafetyChecker.validateReadOnlySelect(sanitized);
        }

        jdbc.update(
                "UPDATE data_service_api SET name=?, category=?, resource_id=?, http_method=?, " +
                "headers_json=CAST(? AS JSONB), req_params_json=CAST(? AS JSONB), resp_fields_json=CAST(? AS JSONB), " +
                "api_mode=?, sql_template=?, order_by_json=CAST(? AS JSONB), masking_json=CAST(? AS JSONB), " +
                "auth_mode=?, cache_ttl_sec=?, timeout_sec=?, max_page_size=?, qps_limit=?, description=?, updated_at=NOW() " +
                "WHERE id=?",
                body.getOrDefault("name", existing.get("name")),
                body.getOrDefault("category", existing.get("category")),
                body.get("resourceId") != null ? Long.parseLong(body.get("resourceId").toString()) : ((Number) existing.get("resource_id")).longValue(),
                body.getOrDefault("httpMethod", existing.getOrDefault("http_method", "GET")),
                body.containsKey("headers") ? toJson(body.get("headers")) : String.valueOf(existing.getOrDefault("headers_json", "[]")),
                body.containsKey("reqParams") ? toJson(body.get("reqParams")) : String.valueOf(existing.getOrDefault("req_params_json", "[]")),
                body.containsKey("respFields") ? toJson(body.get("respFields")) : String.valueOf(existing.getOrDefault("resp_fields_json", "[]")),
                apiMode, sqlTemplate,
                body.containsKey("orderBy") ? toJson(body.get("orderBy")) : String.valueOf(existing.getOrDefault("order_by_json", "[]")),
                body.containsKey("masking") ? toJson(body.get("masking")) : String.valueOf(existing.getOrDefault("masking_json", "[]")),
                body.containsKey("authMode") ? String.valueOf(body.get("authMode")).toUpperCase(Locale.ROOT) : String.valueOf(existing.getOrDefault("auth_mode", "NONE")),
                body.get("cacheTtlSec") instanceof Number n ? n.intValue() : ((Number) existing.getOrDefault("cache_ttl_sec", 0)).intValue(),
                body.get("timeoutSec") instanceof Number n ? n.intValue() : ((Number) existing.getOrDefault("timeout_sec", 30)).intValue(),
                body.get("maxPageSize") instanceof Number n ? n.intValue() : ((Number) existing.getOrDefault("max_page_size", 1000)).intValue(),
                body.get("qpsLimit") instanceof Number n ? n.intValue() : ((Number) existing.getOrDefault("qps_limit", 50)).intValue(),
                body.getOrDefault("description", existing.getOrDefault("description", "")),
                id);
        if (gatewayService != null) {
            gatewayService.clearServiceCache(id);
        }
    }

    public void deleteService(Long id) {
        if (gatewayService != null) gatewayService.clearServiceCache(id);
        jdbc.update("DELETE FROM data_service_api WHERE id = ?", id);
    }

    public Map<String, Object> publishService(Long id, String changeNote, Long userId) {
        Map<String, Object> svc = getServiceById(id);
        Integer maxVer = jdbc.queryForObject(
                "SELECT COALESCE(MAX(version_no), 0) FROM data_service_api_version WHERE service_id = ?",
                Integer.class, id);
        int nextVer = (maxVer != null ? maxVer : 0) + 1;
        jdbc.update("UPDATE data_service_api SET status='PUBLISHED', enabled=TRUE, current_version=?, updated_at=NOW() WHERE id=?",
                nextVer, id);
        saveApiVersionSnapshot(id, nextVer, changeNote != null && !changeNote.isBlank() ? changeNote : "发布版本 v" + nextVer, userId);
        if (gatewayService != null) gatewayService.clearServiceCache(id);
        return Map.of("id", id, "serviceCode", svc.get("service_code"), "version", nextVer, "status", "PUBLISHED");
    }

    public void changeServiceStatus(Long id, String targetStatus) {
        getServiceById(id);
        String st = targetStatus.toUpperCase(Locale.ROOT);
        boolean enabled = !"OFFLINE".equals(st) && !"DRAFT".equals(st);
        jdbc.update("UPDATE data_service_api SET status=?, enabled=?, updated_at=NOW() WHERE id=?", st, enabled, id);
        if (gatewayService != null) gatewayService.clearServiceCache(id);
    }

    public List<Map<String, Object>> listServiceVersions(Long id) {
        return jdbc.queryForList(
                "SELECT id, service_id, version_no, change_note, published_by, published_at FROM data_service_api_version WHERE service_id = ? ORDER BY version_no DESC",
                id);
    }

    public Map<String, Object> rollbackServiceVersion(Long id, int versionNo, Long userId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT snapshot_json FROM data_service_api_version WHERE service_id = ? AND version_no = ?",
                id, versionNo);
        if (rows.isEmpty()) throw new BusinessException(404, "未找到指定版本快照: v" + versionNo);
        Map<String, Object> snap = parseMap(rows.get(0).get("snapshot_json"));
        jdbc.update(
                "UPDATE data_service_api SET name=?, category=?, http_method=?, api_mode=?, sql_template=?, " +
                "req_params_json=CAST(? AS JSONB), resp_fields_json=CAST(? AS JSONB), order_by_json=CAST(? AS JSONB), masking_json=CAST(? AS JSONB), " +
                "auth_mode=?, cache_ttl_sec=?, timeout_sec=?, max_page_size=?, qps_limit=?, description=?, updated_at=NOW() WHERE id=?",
                snap.get("name"), snap.get("category"), snap.getOrDefault("http_method", "GET"),
                snap.getOrDefault("api_mode", "WIZARD"), snap.get("sql_template"),
                String.valueOf(snap.getOrDefault("req_params_json", "[]")),
                String.valueOf(snap.getOrDefault("resp_fields_json", "[]")),
                String.valueOf(snap.getOrDefault("order_by_json", "[]")),
                String.valueOf(snap.getOrDefault("masking_json", "[]")),
                snap.getOrDefault("auth_mode", "NONE"),
                snap.getOrDefault("cache_ttl_sec", 0),
                snap.getOrDefault("timeout_sec", 30),
                snap.getOrDefault("max_page_size", 1000),
                snap.getOrDefault("qps_limit", 50),
                snap.getOrDefault("description", ""),
                id);
        return publishService(id, "回滚至历史版本 v" + versionNo, userId);
    }

    public Map<String, Object> getServiceOpenApiDoc(Long id, String baseUrl) {
        Map<String, Object> svc = getServiceById(id);
        return openApiDocGenerator.generate(svc, baseUrl);
    }

    private void saveApiVersionSnapshot(Long serviceId, int versionNo, String changeNote, Long userId) {
        Map<String, Object> svc = getServiceById(serviceId);
        jdbc.update(
                "INSERT INTO data_service_api_version (service_id, version_no, snapshot_json, change_note, published_by) " +
                "VALUES (?, ?, CAST(? AS JSONB), ?, ?) ON CONFLICT (service_id, version_no) DO UPDATE SET snapshot_json = EXCLUDED.snapshot_json, change_note = EXCLUDED.change_note",
                serviceId, versionNo, toJson(svc), changeNote, userId);
    }

    private Map<String, Object> getServiceById(Long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM data_service_api WHERE id = ?", id);
        if (rows.isEmpty()) throw new BusinessException(404, "数据服务接口不存在: " + id);
        return rows.get(0);
    }

    public void updateServiceDoc(Long serviceId, Long docFileId) {
        jdbc.update("UPDATE data_service_api SET doc_file_id = ? WHERE id = ?", docFileId, serviceId);
    }

    public Map<String, Object> invokeOpenApi(String serviceCode, Map<String, String> queryParams, String callerKey) {
        if (gatewayService != null) {
            return gatewayService.invoke(new OpenApiGatewayService.GatewayRequest(
                    serviceCode, "GET", queryParams, callerKey, null, null, null, "127.0.0.1"));
        }
        throw new BusinessException("网关服务未初始化");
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
        if (name == null || name.isBlank()) throw new BusinessException("标签名称不能为空");
        String dim = (dimension == null || dimension.isBlank()) ? "DOMAIN" : dimension.trim().toUpperCase(Locale.ROOT);
        Integer exists = jdbc.queryForObject(
                "SELECT COUNT(*) FROM data_tag WHERE UPPER(dimension) = ? AND LOWER(name) = LOWER(?)",
                Integer.class, dim, name.trim());
        if (exists != null && exists > 0) throw new BusinessException("该维度下已存在同名标签: " + name.trim());
        return jdbc.queryForObject("INSERT INTO data_tag (dimension, name) VALUES (?, ?) RETURNING id",
                Long.class, dim, name.trim());
    }

    public void updateTag(Long id, String dimension, String name) {
        if (name == null || name.isBlank()) throw new BusinessException("标签名称不能为空");
        String dim = (dimension == null || dimension.isBlank()) ? "DOMAIN" : dimension.trim().toUpperCase(Locale.ROOT);
        int rows = jdbc.update("UPDATE data_tag SET dimension = ?, name = ? WHERE id = ?", dim, name.trim(), id);
        if (rows == 0) throw new BusinessException(404, "标签不存在: " + id);
    }

    public void deleteTag(Long id) {
        jdbc.update("DELETE FROM data_tag WHERE id = ?", id);
        // 清理已绑定数据产品中的残留 tag_id
        List<Map<String, Object>> prods = jdbc.queryForList("SELECT id, tag_ids FROM data_product");
        for (Map<String, Object> p : prods) {
            List<Long> ids = parseLongList(p.get("tag_ids"));
            if (ids.contains(id)) {
                List<Long> cleaned = ids.stream().filter(t -> !Objects.equals(t, id)).toList();
                jdbc.update("UPDATE data_product SET tag_ids = CAST(? AS JSONB) WHERE id = ?", toJson(cleaned), p.get("id"));
            }
        }
    }

    public List<Map<String, Object>> listProducts(boolean onlyPublished, String keyword, List<Long> tagIds) {
        List<Map<String, Object>> all = jdbc.queryForList(
                onlyPublished ? "SELECT * FROM data_product WHERE published = TRUE ORDER BY id DESC"
                              : "SELECT * FROM data_product ORDER BY id DESC");
        List<Map<String, Object>> tags = listTags();
        Map<Long, Map<String, Object>> tagMap = new HashMap<>();
        for (Map<String, Object> t : tags) tagMap.put(((Number) t.get("id")).longValue(), t);

        // Resolve the compact catalogue metadata once for the whole product list.
        Map<Long, Map<String, Object>> serviceCatalog = new HashMap<>();
        for (var service : jdbc.queryForList("""
                SELECT s.id, s.name AS service_name, r.id AS resource_id, r.name AS resource_name,
                       (SELECT COUNT(*) FROM data_resource_column c WHERE c.resource_id=r.id) AS dictionary_count,
                       v.version_no, v.published_at
                FROM data_service_api s JOIN data_resource r ON r.id=s.resource_id
                LEFT JOIN LATERAL (SELECT version_no, published_at FROM data_service_api_version
                                   WHERE service_id=s.id ORDER BY version_no DESC LIMIT 1) v ON TRUE
                """)) {
            serviceCatalog.put(((Number) service.get("id")).longValue(), service);
        }

        List<Map<String, Object>> filtered = new ArrayList<>();
        for (Map<String, Object> p : all) {
            String name = String.valueOf(p.getOrDefault("name", ""));
            String code = String.valueOf(p.getOrDefault("product_code", ""));
            String desc = String.valueOf(p.getOrDefault("description", ""));
            if (keyword != null && !keyword.isBlank()) {
                String kw = keyword.toLowerCase();
                if (!name.toLowerCase().contains(kw) && !code.toLowerCase().contains(kw) && !desc.toLowerCase().contains(kw)) continue;
            }
            List<Long> pTagIds = parseLongList(p.get("tag_ids"));
            if (tagIds != null && !tagIds.isEmpty()) {
                boolean matchAll = tagIds.stream().allMatch(pTagIds::contains);
                if (!matchAll) continue;
            }
            p.put("tags", pTagIds.stream().map(tagMap::get).filter(Objects::nonNull).toList());
            List<Long> svcIds = parseLongList(p.get("service_ids"));
            p.put("serviceIds", svcIds);
            p.put("catalogServices", svcIds.stream().map(serviceCatalog::get).filter(Objects::nonNull).toList());
            p.put("qualitySummary", resolveProductQualitySummary(svcIds));
            filtered.add(p);
        }
        return filtered;
    }

    private Map<String, Object> resolveProductQualitySummary(List<Long> svcIds) {
        if (qualityService == null || svcIds == null || svcIds.isEmpty()) {
            return Map.of("monitored", false);
        }
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT r.datasource_id, r.table_name FROM data_service_api s " +
                    "JOIN data_resource r ON s.resource_id = r.id WHERE s.id = ? LIMIT 1",
                    svcIds.get(0));
            if (rows.isEmpty() || rows.get(0).get("datasource_id") == null || rows.get(0).get("table_name") == null) {
                return Map.of("monitored", false);
            }
            Long dsId = ((Number) rows.get(0).get("datasource_id")).longValue();
            String tbl = String.valueOf(rows.get(0).get("table_name"));
            return qualityService.getTableQualitySummary(dsId, tbl);
        } catch (Exception ignored) {
            return Map.of("monitored", false);
        }
    }

    public Long createProduct(Map<String, Object> body, Long userId) {
        String status = Boolean.TRUE.equals(body.get("published")) ? "PUBLISHED"
                : String.valueOf(body.getOrDefault("status", "PUBLISHED")).toUpperCase(Locale.ROOT);
        boolean published = "PUBLISHED".equals(status);
        String accessPolicy = String.valueOf(body.getOrDefault("accessPolicy", "PUBLIC")).toUpperCase(Locale.ROOT);
        String slaDesc = String.valueOf(body.getOrDefault("slaDesc", "T+1 更新 / 99.5% 可用性"));
        String productCode = body.get("productCode") != null && !body.get("productCode").toString().isBlank()
                ? body.get("productCode").toString().trim()
                : "prod_" + System.currentTimeMillis();

        return jdbc.queryForObject(
                "INSERT INTO data_product (name, product_code, description, delivery_type, access_policy, status, sla_desc, service_ids, delivery_cfg, tag_ids, published, owner_id, created_by) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB), CAST(? AS JSONB), ?, ?, ?) RETURNING id",
                Long.class,
                body.get("name"), productCode, body.getOrDefault("description", ""),
                String.valueOf(body.getOrDefault("deliveryType", "API")).toUpperCase(),
                accessPolicy, status, slaDesc,
                toJson(body.getOrDefault("serviceIds", List.of())),
                toJson(body.getOrDefault("deliveryCfg", Map.of())),
                toJson(body.getOrDefault("tagIds", List.of())),
                published, userId, userId);
    }

    public void updateProduct(Long id, Map<String, Object> body) {
        Map<String, Object> existing = getProduct(id);
        String status = body.containsKey("status")
                ? String.valueOf(body.get("status")).toUpperCase(Locale.ROOT)
                : String.valueOf(existing.getOrDefault("status", "PUBLISHED"));
        boolean published = "PUBLISHED".equals(status);
        jdbc.update(
                "UPDATE data_product SET name=?, description=?, delivery_type=?, access_policy=?, status=?, published=?, sla_desc=?, " +
                "service_ids=CAST(? AS JSONB), delivery_cfg=CAST(? AS JSONB), tag_ids=CAST(? AS JSONB), updated_at=NOW() WHERE id=?",
                body.getOrDefault("name", existing.get("name")),
                body.getOrDefault("description", existing.getOrDefault("description", "")),
                String.valueOf(body.getOrDefault("deliveryType", existing.getOrDefault("delivery_type", "API"))).toUpperCase(Locale.ROOT),
                String.valueOf(body.getOrDefault("accessPolicy", existing.getOrDefault("access_policy", "PUBLIC"))).toUpperCase(Locale.ROOT),
                status, published,
                body.getOrDefault("slaDesc", existing.getOrDefault("sla_desc", "")),
                body.containsKey("serviceIds") ? toJson(body.get("serviceIds")) : String.valueOf(existing.getOrDefault("service_ids", "[]")),
                body.containsKey("deliveryCfg") ? toJson(body.get("deliveryCfg")) : String.valueOf(existing.getOrDefault("delivery_cfg", "{}")),
                body.containsKey("tagIds") ? toJson(body.get("tagIds")) : String.valueOf(existing.getOrDefault("tag_ids", "[]")),
                id);
    }

    public void deleteProduct(Long id) {
        jdbc.update("DELETE FROM data_product WHERE id = ?", id);
    }

    public Map<String, Object> getProductDetail(Long id, Long userId, String baseUrl) {
        Map<String, Object> p = new LinkedHashMap<>(getProduct(id));
        jdbc.update("UPDATE data_product SET view_count = view_count + 1 WHERE id = ?", id);
        p.put("view_count", ((Number) p.getOrDefault("view_count", 0)).longValue() + 1);

        List<Long> tagIds = parseLongList(p.get("tag_ids"));
        List<Map<String, Object>> allTags = listTags();
        Map<Long, Map<String, Object>> tagMap = new HashMap<>();
        for (Map<String, Object> t : allTags) tagMap.put(((Number) t.get("id")).longValue(), t);
        p.put("tags", tagIds.stream().map(tagMap::get).filter(Objects::nonNull).toList());

        List<Long> svcIds = parseLongList(p.get("service_ids"));
        p.put("serviceIds", svcIds);
        p.put("qualitySummary", resolveProductQualitySummary(svcIds));

        List<Map<String, Object>> boundApis = new ArrayList<>();
        List<Map<String, Object>> columns = new ArrayList<>();
        Map<Long, List<Map<String, Object>>> serviceColumnsMap = new LinkedHashMap<>();
        for (Long svcId : svcIds) {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT s.*, r.name AS resource_name, r.datasource_id, r.table_name, df.name AS doc_file_name " +
                    "FROM data_service_api s " +
                    "JOIN data_resource r ON s.resource_id = r.id " +
                    "LEFT JOIN ds_file_resource df ON s.doc_file_id = df.id " +
                    "WHERE s.id = ?", svcId);
            if (!rows.isEmpty()) {
                Map<String, Object> api = new LinkedHashMap<>(rows.get(0));
                if (openApiDocGenerator != null) {
                    api.put("openapiDoc", openApiDocGenerator.generate(api, baseUrl));
                }
                boundApis.add(api);
                if (api.get("resource_id") != null) {
                    Long resId = ((Number) api.get("resource_id")).longValue();
                    List<Map<String, Object>> svcCols = jdbc.queryForList(
                            "SELECT * FROM data_resource_column WHERE resource_id = ? ORDER BY ordinal_position, id", resId);
                    if (svcCols.isEmpty() && api.get("datasource_id") != null && api.get("table_name") != null) {
                        try {
                            svcCols = dataSourceService.getTableSchema(
                                    ((Number) api.get("datasource_id")).longValue(), String.valueOf(api.get("table_name")));
                        } catch (Exception ignored) {
                        }
                    }
                    serviceColumnsMap.put(svcId, svcCols);
                    if (columns.isEmpty()) {
                        columns = svcCols;
                    }
                }
            }
        }
        p.put("services", boundApis);
        p.put("columns", columns);
        p.put("serviceColumnsMap", serviceColumnsMap);

        Integer favCnt = jdbc.queryForObject(
                "SELECT COUNT(*) FROM data_product_favorite WHERE user_id = ? AND product_id = ?",
                Integer.class, userId, id);
        p.put("favorited", favCnt != null && favCnt > 0);

        List<Map<String, Object>> mySubs = jdbc.queryForList(
                "SELECT s.*, a.name AS app_name, a.app_key FROM data_product_subscription s " +
                "JOIN data_service_app a ON s.app_id = a.id WHERE s.product_id = ? AND s.applicant_id = ? ORDER BY s.created_at DESC",
                id, userId);
        p.put("mySubscriptions", mySubs);
        return p;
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
