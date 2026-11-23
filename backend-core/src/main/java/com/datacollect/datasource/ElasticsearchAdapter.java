package com.datacollect.datasource;

import com.datacollect.common.BusinessException;
import com.datacollect.common.PageResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

@Component
public class ElasticsearchAdapter implements DataSourceAdapter {
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper objectMapper;

    public ElasticsearchAdapter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean supports(String dsType) {
        return "ES".equalsIgnoreCase(dsType) || "ELASTICSEARCH".equalsIgnoreCase(dsType);
    }

    @Override
    public String buildJdbcUrl(DataSourceConfigDto.ConnInfo info) {
        int port = info.port() != null ? info.port() : 9200;
        return String.format("http://%s:%d", info.host(), port);
    }

    private HttpRequest.Builder reqBuilder(DataSourceConfigDto.ConnInfo info, String path) {
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(buildJdbcUrl(info) + path))
                .timeout(Duration.ofSeconds(10));
        if (info.username() != null && !info.username().isBlank()) {
            String auth = Base64.getEncoder().encodeToString(
                    (info.username() + ":" + (info.plainPassword() == null ? "" : info.plainPassword()))
                            .getBytes(StandardCharsets.UTF_8));
            b.header("Authorization", "Basic " + auth);
        }
        return b;
    }

    @Override
    public Map<String, Object> testConnection(DataSourceConfigDto.ConnInfo info) {
        long start = System.currentTimeMillis();
        try {
            HttpResponse<String> resp = httpClient.send(reqBuilder(info, "/").GET().build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                JsonNode root = objectMapper.readTree(resp.body());
                return Map.of(
                        "success", true,
                        "latencyMs", System.currentTimeMillis() - start,
                        "productName", "Elasticsearch",
                        "productVersion", root.path("version").path("number").asText("unknown"),
                        "jdbcUrl", buildJdbcUrl(info)
                );
            }
            return Map.of("success", false, "message", "HTTP " + resp.statusCode(), "jdbcUrl", buildJdbcUrl(info));
        } catch (Exception e) {
            return Map.of("success", false, "message", e.getMessage(), "jdbcUrl", buildJdbcUrl(info));
        }
    }

    @Override
    public List<String> listTables(DataSourceConfigDto.ConnInfo info) {
        try {
            HttpResponse<String> resp = httpClient.send(reqBuilder(info, "/_cat/indices?format=json").GET().build(), HttpResponse.BodyHandlers.ofString());
            JsonNode arr = objectMapper.readTree(resp.body());
            List<String> indices = new ArrayList<>();
            if (arr.isArray()) {
                for (JsonNode n : arr) {
                    String idx = n.path("index").asText();
                    if (!idx.startsWith(".")) indices.add(idx);
                }
            }
            return indices;
        } catch (Exception e) {
            throw new BusinessException("获取 ES 索引列表失败: " + e.getMessage());
        }
    }

    @Override
    public List<Map<String, Object>> getTableSchema(DataSourceConfigDto.ConnInfo info, String tableName) {
        try {
            HttpResponse<String> resp = httpClient.send(reqBuilder(info, "/" + tableName + "/_mapping").GET().build(), HttpResponse.BodyHandlers.ofString());
            JsonNode props = objectMapper.readTree(resp.body()).path(tableName).path("mappings").path("properties");
            List<Map<String, Object>> cols = new ArrayList<>();
            props.fields().forEachRemaining(e -> cols.add(Map.of("name", e.getKey(), "type", e.getValue().path("type").asText("object"), "nullable", true)));
            return cols;
        } catch (Exception e) {
            throw new BusinessException("获取 ES Mapping 失败: " + e.getMessage());
        }
    }

    @Override
    public PageResult<Map<String, Object>> queryTable(DataSourceConfigDto.ConnInfo info, DataSourceConfigDto.QueryRequest req) {
        try {
            int from = (req.safePage() - 1) * req.safeSize();
            String path = String.format("/%s/_search?from=%d&size=%d", req.tableName(), from, req.safeSize());
            HttpResponse<String> resp = httpClient.send(reqBuilder(info, path).GET().build(), HttpResponse.BodyHandlers.ofString());
            JsonNode root = objectMapper.readTree(resp.body());
            long total = root.path("hits").path("total").path("value").asLong(0);
            List<Map<String, Object>> rows = new ArrayList<>();
            for (JsonNode hit : root.path("hits").path("hits")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> src = objectMapper.convertValue(hit.path("_source"), Map.class);
                src.put("_id", hit.path("_id").asText());
                rows.add(src);
            }
            return new PageResult<>(rows, total, req.safePage(), req.safeSize());
        } catch (Exception e) {
            throw new BusinessException("查询 ES 索引失败: " + e.getMessage());
        }
    }

    @Override
    public Map<String, Object> statsTable(DataSourceConfigDto.ConnInfo info, String tableName) {
        try {
            HttpResponse<String> resp = httpClient.send(reqBuilder(info, "/" + tableName + "/_count").GET().build(), HttpResponse.BodyHandlers.ofString());
            long count = objectMapper.readTree(resp.body()).path("count").asLong(0);
            return Map.of("tableName", tableName, "rowCount", count, "columns", getTableSchema(info, tableName));
        } catch (Exception e) {
            throw new BusinessException("统计 ES 索引失败: " + e.getMessage());
        }
    }

    @Override
    public Map<String, Object> executeSql(DataSourceConfigDto.ConnInfo info, String sql) {
        throw new BusinessException("Elasticsearch 数据源请使用索引查询接口");
    }
}
