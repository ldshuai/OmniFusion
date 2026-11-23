package com.datacollect.mcp;

import com.datacollect.common.BusinessException;
import com.datacollect.common.Result;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;

@RestController
public class McpAdminController {
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    @Value("${dc.internal.python-service-url:http://localhost:18000}")
    private String pythonServiceUrl;

    @Value("${dc.internal.token:dc-internal-secret-2026}")
    private String internalToken;

    public McpAdminController(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    @GetMapping("/api/mcp/tools")
    public Result<Map<String, Object>> listTools(@RequestParam(required = false) String ontologyCode) {
        String q = (ontologyCode != null && !ontologyCode.isBlank()) ? ("?ontology_code=" + ontologyCode) : "";
        return Result.ok(callPython("GET", "/internal/mcp/tools" + q, null));
    }

    @PostMapping("/api/mcp/refresh")
    public Result<Map<String, Object>> refreshTools() {
        return Result.ok(callPython("POST", "/internal/mcp/refresh", Map.of()));
    }

    @PostMapping("/api/mcp/invoke")
    public Result<Map<String, Object>> invokeTool(@RequestBody Map<String, Object> body) {
        String toolName = String.valueOf(body.getOrDefault("name", ""));
        Object args = body.getOrDefault("arguments", Map.of());
        Map<String, Object> rpcReq = Map.of(
                "jsonrpc", "2.0",
                "id", UUID.randomUUID().toString(),
                "method", "tools/call",
                "params", Map.of("name", toolName, "arguments", args)
        );
        return Result.ok(callPython("POST", "/mcp/rpc", rpcReq));
    }

    @GetMapping("/api/mcp/logs")
    public Result<List<Map<String, Object>>> listLogs(
            @RequestParam(required = false) String ontologyCode,
            @RequestParam(required = false) String toolKind,
            @RequestParam(required = false) String status) {
        StringBuilder sql = new StringBuilder("SELECT * FROM mcp_call_log WHERE 1=1 ");
        List<Object> params = new ArrayList<>();
        if (ontologyCode != null && !ontologyCode.isBlank()) {
            sql.append(" AND ontology_code = ? ");
            params.add(ontologyCode);
        }
        if (toolKind != null && !toolKind.isBlank()) {
            sql.append(" AND tool_kind = ? ");
            params.add(toolKind);
        }
        if (status != null && !status.isBlank()) {
            sql.append(" AND status = ? ");
            params.add(status);
        }
        sql.append(" ORDER BY called_at DESC, id DESC LIMIT 100");
        return Result.ok(jdbc.queryForList(sql.toString(), params.toArray()));
    }

    @PostMapping("/internal/mcp/log")
    public Result<Void> recordLog(@RequestBody Map<String, Object> body, @RequestHeader("X-Internal-Token") String token) {
        if (!internalToken.equals(token)) {
            throw new BusinessException(403, "Invalid internal token");
        }
        jdbc.update(
                "INSERT INTO mcp_call_log (ontology_code, tool_name, tool_kind, args_summary, status, result_summary, latency_ms, called_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, NOW())",
                truncate(body.get("ontology_code"), 64),
                truncate(body.get("tool_name"), 128),
                truncate(body.get("tool_kind"), 32),
                truncate(body.get("args_summary"), 2000),
                truncate(body.get("status"), 16),
                truncate(body.get("result_summary"), 2000),
                body.get("latency_ms") instanceof Number n ? n.intValue() : 0
        );
        return Result.ok();
    }

    private Map<String, Object> callPython(String method, String path, Object payload) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder()
                    .uri(URI.create(pythonServiceUrl + path))
                    .header("X-Internal-Token", internalToken)
                    .timeout(Duration.ofSeconds(20));
            if ("POST".equals(method)) {
                b.header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload == null ? Map.of() : payload)));
            } else {
                b.GET();
            }
            HttpResponse<String> resp = httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 400) {
                throw new BusinessException("MCP 服务调用失败: " + resp.body());
            }
            return objectMapper.readValue(resp.body(), new TypeReference<>() {});
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("连接 MCP 服务失败: " + e.getMessage());
        }
    }

    private String truncate(Object o, int max) {
        if (o == null) return "";
        String s = o.toString();
        return s.length() > max ? s.substring(0, max) : s;
    }
}
