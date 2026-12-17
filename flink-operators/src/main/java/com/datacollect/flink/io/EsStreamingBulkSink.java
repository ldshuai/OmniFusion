package com.datacollect.flink.io;

import com.datacollect.flink.GenericRow;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.api.common.accumulators.LongCounter;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.streaming.api.functions.sink.RichSinkFunction;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/**
 * 通用 Elasticsearch 流式分批 Bulk 写入 Sink（支持建索引模板、BasicAuth 与 _refresh）。
 * 蓝绿别名切换由外部协调器在 PG+ES 双库守恒对账通过后统一执行。
 */
public class EsStreamingBulkSink extends RichSinkFunction<GenericRow> {
    private static final long serialVersionUID = 1L;

    private final String nodeId;
    private final String baseUrl;
    private final String username;
    private final String password;
    private final String indexName;
    private final String docIdField;
    private final int batchSize;
    private final String indexSettingsJson;
    private transient boolean prepared;

    private transient HttpClient http;
    private transient ObjectMapper mapper;
    private transient String authHeader;
    private transient List<GenericRow> buffer;
    private transient LongCounter writtenCounter;

    public EsStreamingBulkSink(
            String nodeId,
            String baseUrl,
            String username,
            String password,
            String indexName,
            String docIdField,
            int batchSize,
            String indexSettingsJson) {
        this.nodeId = nodeId;
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.username = username;
        this.password = password;
        this.indexName = indexName;
        this.docIdField = docIdField;
        this.batchSize = Math.max(batchSize, 100);
        this.indexSettingsJson = indexSettingsJson;
    }

    @Override
    public void open(Configuration parameters) throws Exception {
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        this.mapper = new ObjectMapper();
        this.buffer = new ArrayList<>(batchSize);
        this.writtenCounter = getRuntimeContext().getLongCounter("node." + nodeId + ".out");
        if (username != null && !username.isBlank()) {
            String raw = username + ":" + (password == null ? "" : password);
            this.authHeader = "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        }
    }

    private void ensureIndexExists() throws Exception {
        HttpResponse<String> head = http.send(req("/" + indexName).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        if (head.statusCode() == 404) {
            String body = (indexSettingsJson != null && !indexSettingsJson.isBlank()) ? indexSettingsJson : "{}";
            HttpResponse<String> create = http.send(req("/" + indexName)
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (create.statusCode() >= 300 && create.statusCode() != 400) {
                throw new IllegalStateException("Create ES index failed (" + create.statusCode() + "): " + create.body());
            }
        }
    }

    @Override
    public void invoke(GenericRow value, Context context) throws Exception {
        if (value == null || value.getFields().isEmpty()) return;
        if (!prepared) {
            ensureIndexExists();
            prepared = true;
        }
        buffer.add(value);
        if (buffer.size() >= batchSize) {
            flush();
        }
    }

    private void flush() throws Exception {
        if (buffer.isEmpty()) return;
        StringBuilder ndjson = new StringBuilder(buffer.size() * 256);
        for (GenericRow row : buffer) {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("_index", indexName);
            if (docIdField != null && !docIdField.isBlank() && row.get(docIdField) != null) {
                meta.put("_id", row.get(docIdField).toString());
            }
            ndjson.append(mapper.writeValueAsString(Map.of("index", meta))).append('\n');
            Map<String, Object> doc = new LinkedHashMap<>();
            for (var e : row.getFields().entrySet()) {
                Object val = e.getValue();
                if (val instanceof byte[]) continue;
                if ("aliases".equals(e.getKey()) && val instanceof String s) {
                    String trimmed = s.trim();
                    if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                        try {
                            JsonNode arr = mapper.readTree(trimmed);
                            if (arr.isArray()) {
                                List<String> list = new ArrayList<>();
                                for (JsonNode n : arr) {
                                    String t = n.asText("").trim();
                                    if (!t.isEmpty()) list.add(t);
                                }
                                doc.put(e.getKey(), list);
                                continue;
                            }
                        } catch (Exception ignored) {}
                    }
                }
                doc.put(e.getKey(), val);
            }
            ndjson.append(mapper.writeValueAsString(doc)).append('\n');
        }
        HttpResponse<String> resp = http.send(req("/_bulk")
                .header("Content-Type", "application/x-ndjson")
                .timeout(Duration.ofSeconds(120))
                .POST(HttpRequest.BodyPublishers.ofString(ndjson.toString())).build(),
                HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 300) {
            throw new IllegalStateException("ES bulk write failed (" + resp.statusCode() + "): " + resp.body());
        }
        JsonNode root = mapper.readTree(resp.body());
        if (root.path("errors").asBoolean(false)) {
            throw new IllegalStateException("ES bulk response reported item errors");
        }
        writtenCounter.add(buffer.size());
        buffer.clear();
    }

    @Override
    public void close() throws Exception {
        if (buffer != null && !buffer.isEmpty()) {
            flush();
        }
        if (http != null) {
            http.send(req("/" + indexName + "/_refresh").POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }

    private HttpRequest.Builder req(String path) {
        HttpRequest.Builder b = HttpRequest.newBuilder().uri(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(30));
        if (authHeader != null) b.header("Authorization", authHeader);
        return b;
    }
}
