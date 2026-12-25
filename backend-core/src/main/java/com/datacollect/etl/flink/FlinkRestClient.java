package com.datacollect.etl.flink;

import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

/**
 * Apache Flink REST API (:8081) 异步作业提交与累加器轮询客户端。
 */
@Component
public class FlinkRestClient {
    private static final String ENTRY_CLASS = "com.datacollect.flink.DcFlinkBatchJobMain";

    private final String flinkRestUrl;
    private final Path usrlibJarPath;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private volatile String cachedJarId;

    public FlinkRestClient(
            @Value("${dc.flink.rest-url:http://localhost:18082}") String flinkRestUrl,
            @Value("${dc.flink.usrlib-jar:/opt/flink/usrlib/dc-flink-operators.jar}") String usrlibJarPath,
            ObjectMapper objectMapper) {
        this.flinkRestUrl = flinkRestUrl.replaceAll("/+$", "");
        this.usrlibJarPath = Path.of(usrlibJarPath);
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public record JobStatus(String state, String failureCause, Map<String, Long> accumulators) {}

    public String submitJobAsync(String jobSpecJson, int parallelism) {
        String jarId = ensureJarUploaded();
        String base64Spec = Base64.getEncoder().encodeToString(jobSpecJson.getBytes(StandardCharsets.UTF_8));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("entryClass", ENTRY_CLASS);
        body.put("parallelism", Math.max(1, parallelism));
        body.put("programArgsList", List.of(base64Spec));

        try {
            HttpResponse<String> resp = httpClient.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create(flinkRestUrl + "/jars/" + jarId + "/run"))
                            .header("Content-Type", "application/json")
                            .timeout(Duration.ofSeconds(30))
                            .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());

            // 若 Flink 重启导致旧 jarId 失效，重新上传一次重试
            if (resp.statusCode() == 404 || (resp.statusCode() == 500
                    && resp.body().contains("RestHandlerException: Jar file ")
                    && resp.body().contains("/" + jarId + " does not exist"))) {
                cachedJarId = null;
                jarId = ensureJarUploaded();
                resp = httpClient.send(
                        HttpRequest.newBuilder()
                                .uri(URI.create(flinkRestUrl + "/jars/" + jarId + "/run"))
                                .header("Content-Type", "application/json")
                                .timeout(Duration.ofSeconds(30))
                                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
            }

            if (resp.statusCode() >= 300) {
                throw new BusinessException("提交 Flink 作业失败 (HTTP " + resp.statusCode() + "): " + resp.body());
            }
            JsonNode root = objectMapper.readTree(resp.body());
            String jobId = root.path("jobid").asText("");
            if (jobId.isBlank()) {
                throw new BusinessException("Flink 未返回有效 jobid: " + resp.body());
            }
            return jobId;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("调用 Flink REST API 提交作业失败: " + e.getMessage());
        }
    }

    public JobStatus queryJobStatus(String jobId) {
        try {
            HttpResponse<String> resp = httpClient.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create(flinkRestUrl + "/jobs/" + jobId))
                            .timeout(Duration.ofSeconds(10))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 300) {
                return new JobStatus("UNKNOWN", "HTTP " + resp.statusCode(), Map.of());
            }
            JsonNode root = objectMapper.readTree(resp.body());
            String state = root.path("state").asText("RUNNING").toUpperCase(Locale.ROOT);
            String failure = null;
            if ("FAILED".equals(state)) {
                failure = queryFailureCause(jobId);
            }
            Map<String, Long> accs = queryAccumulators(jobId);
            return new JobStatus(state, failure, accs);
        } catch (Exception e) {
            return new JobStatus("UNKNOWN", e.getMessage(), Map.of());
        }
    }

    private Map<String, Long> queryAccumulators(String jobId) {
        Map<String, Long> result = new LinkedHashMap<>();
        try {
            HttpResponse<String> resp = httpClient.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create(flinkRestUrl + "/jobs/" + jobId + "/accumulators"))
                            .timeout(Duration.ofSeconds(10))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                JsonNode arr = objectMapper.readTree(resp.body()).path("user-task-accumulators");
                if (arr.isArray()) {
                    for (JsonNode n : arr) {
                        String name = n.path("name").asText("");
                        String val = n.path("value").asText("0");
                        if (!name.isBlank()) {
                            try {
                                result.put(name, Long.parseLong(val.trim()));
                            } catch (NumberFormatException ignored) {
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return result;
    }

    private String queryFailureCause(String jobId) {
        try {
            HttpResponse<String> resp = httpClient.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create(flinkRestUrl + "/jobs/" + jobId + "/exceptions"))
                            .timeout(Duration.ofSeconds(10))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                JsonNode root = objectMapper.readTree(resp.body());
                String summary = extractFailureSummary(root);
                if (!summary.isBlank()) {
                    return summary;
                }
            }
        } catch (Exception ignored) {
        }
        return "Flink 作业执行失败";
    }

    public static String extractFailureSummary(JsonNode root) {
        if (root == null || root.isMissingNode() || root.isNull()) return "";
        String ex = root.path("root-exception").asText("");
        String failedTask = "";
        JsonNode allEx = root.path("all-exceptions");
        if (allEx.isArray() && !allEx.isEmpty()) {
            JsonNode first = allEx.get(0);
            failedTask = first.path("task").asText("").trim();
            if (ex.isBlank()) {
                ex = first.path("exception").asText("");
            }
        }
        if (ex.isBlank()) {
            JsonNode entries = root.path("exceptionHistory").path("entries");
            if (entries.isArray() && !entries.isEmpty()) {
                JsonNode first = entries.get(0);
                if (failedTask.isBlank()) {
                    failedTask = first.path("taskName").asText("").trim();
                }
                ex = first.path("stacktrace").asText("");
            }
        }
        if (ex.isBlank()) return "";

        int gate = ex.indexOf("质量门禁阻断 [");
        if (gate >= 0) {
            return ex.substring(gate).lines().findFirst().orElse(ex);
        }

        List<String> causes = new ArrayList<>();
        String firstLine = "";
        for (String rawLine : ex.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.isEmpty()) continue;
            if (firstLine.isEmpty()) firstLine = line;
            if (line.startsWith("Caused by:")) {
                String msg = line.substring("Caused by:".length()).trim();
                if (!msg.isEmpty()) {
                    causes.add(msg);
                }
            }
        }

        StringBuilder sb = new StringBuilder();
        if (!failedTask.isBlank()) {
            sb.append("[Task: ").append(failedTask).append("] ");
        }
        if (!causes.isEmpty()) {
            String deepest = causes.get(causes.size() - 1);
            sb.append("Root cause: ").append(truncate(deepest, 600));
            for (int i = causes.size() - 2; i >= 0; i--) {
                String parent = causes.get(i);
                if (!parent.equals(deepest) && !parent.contains("Recovery is suppressed")
                        && !parent.contains("current transaction is aborted")) {
                    sb.append("\nCaused by: ").append(truncate(parent, 400));
                    break;
                }
            }
            if (!firstLine.isEmpty() && !firstLine.contains(deepest)) {
                sb.append("\nTop error: ").append(truncate(firstLine, 260));
            }
        } else {
            sb.append(ex);
        }
        return truncate(sb.toString(), 1500);
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) return s == null ? "" : s;
        return s.substring(0, max) + "...(truncated)";
    }

    private synchronized String ensureJarUploaded() {
        if (cachedJarId != null && !cachedJarId.isBlank()) {
            return cachedJarId;
        }
        if (!Files.isRegularFile(usrlibJarPath)) {
            throw new BusinessException("未找到 Flink 插件包: " + usrlibJarPath);
        }
        try {
            String boundary = "----DcFlinkJarBoundary" + UUID.randomUUID().toString().replace("-", "");
            byte[] jarBytes = Files.readAllBytes(usrlibJarPath);
            String fileName = usrlibJarPath.getFileName().toString();

            ByteArrayOutputStream baos = new ByteArrayOutputStream(jarBytes.length + 512);
            baos.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            baos.write(("Content-Disposition: form-data; name=\"jarfile\"; filename=\"" + fileName + "\"\r\n").getBytes(StandardCharsets.UTF_8));
            baos.write("Content-Type: application/java-archive\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            baos.write(jarBytes);
            baos.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

            HttpResponse<String> resp = httpClient.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create(flinkRestUrl + "/jars/upload"))
                            .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                            .timeout(Duration.ofSeconds(60))
                            .POST(HttpRequest.BodyPublishers.ofByteArray(baos.toByteArray()))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 300) {
                throw new BusinessException("上传 Flink 插件 JAR 失败 (HTTP " + resp.statusCode() + "): " + resp.body());
            }
            String filename = objectMapper.readTree(resp.body()).path("filename").asText("");
            int slash = filename.lastIndexOf('/');
            cachedJarId = slash >= 0 ? filename.substring(slash + 1) : filename;
            return cachedJarId;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("上传 Flink 插件 JAR 异常: " + e.getMessage());
        }
    }
}
