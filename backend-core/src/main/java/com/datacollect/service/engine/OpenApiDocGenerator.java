package com.datacollect.service.engine;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * 基于数据服务元数据自动生成 OpenAPI 3.0 规范文档与多语言调用代码示例
 */
@Component
public class OpenApiDocGenerator {
    private final ObjectMapper objectMapper;

    public OpenApiDocGenerator(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public Map<String, Object> generate(Map<String, Object> svc, String baseUrl) {
        String code = str(svc.get("service_code"));
        String name = str(svc.get("name"));
        String desc = str(svc.get("description"));
        String method = str(svc.getOrDefault("http_method", "GET")).toLowerCase(Locale.ROOT);
        String authMode = str(svc.getOrDefault("auth_mode", "NONE")).toUpperCase(Locale.ROOT);
        int version = svc.get("current_version") instanceof Number n ? n.intValue() : 1;
        String endpoint = "/open-api/" + code;
        String fullBase = (baseUrl == null || baseUrl.isBlank()) ? "http://localhost:8080" : baseUrl.replaceAll("/+$", "");

        List<Map<String, Object>> paramDefs = parseListOfMaps(svc.get("req_params_json"));
        List<Map<String, Object>> parameters = new ArrayList<>();

        // 鉴权请求头参数说明
        if ("APP_KEY".equals(authMode) || "APP_SIGN".equals(authMode)) {
            parameters.add(headerParam("X-App-Key", "应用 AppKey", true, "ak_demo_key"));
        }
        if ("APP_SIGN".equals(authMode)) {
            parameters.add(headerParam("X-Timestamp", "请求时间戳（秒，允许 ±300s 偏移）", true, "1763890000"));
            parameters.add(headerParam("X-Nonce", "防重放随机串（5 分钟内唯一）", true, "nonce-uuid-001"));
            parameters.add(headerParam("X-Signature", "HMAC-SHA256 签名（HEX 小写）", true, "<hmac_sha256_hex>"));
        }

        // 业务查询参数
        Map<String, String> sampleQuery = new LinkedHashMap<>();
        for (Map<String, Object> pd : paramDefs) {
            String pName = str(pd.get("name"));
            if (pName.isBlank()) continue;
            boolean required = Boolean.TRUE.equals(pd.get("required")) || Boolean.FALSE.equals(pd.get("nullable"));
            String dt = str(pd.getOrDefault("dataType", "STRING")).toUpperCase(Locale.ROOT);
            String op = str(pd.getOrDefault("op", "EQ")).toUpperCase(Locale.ROOT);
            String example = str(pd.getOrDefault("example", pd.getOrDefault("defaultVal", "")));
            String pDesc = str(pd.get("desc"));
            if (pDesc.isBlank()) {
                pDesc = "字段 " + str(pd.getOrDefault("field", pName)) + " (" + op + ")";
            }

            Map<String, Object> p = new LinkedHashMap<>();
            p.put("name", pName);
            p.put("in", "query");
            p.put("required", required);
            p.put("description", pDesc);
            p.put("schema", Map.of("type", toOpenApiType(dt)));
            if (!example.isBlank()) {
                p.put("example", example);
                sampleQuery.put(pName, example);
            }
            parameters.add(p);
        }

        // 统一分页排序参数
        parameters.add(queryParam("page", "页码（从 1 开始）", "integer", 1));
        parameters.add(queryParam("pageSize", "每页条数（上限 " + svc.getOrDefault("max_page_size", 1000) + "）", "integer", 20));
        parameters.add(queryParam("sortBy", "排序字段（需在白名单内）", "string", null));
        parameters.add(queryParam("sortOrder", "排序方向（ASC / DESC）", "string", "ASC"));

        // 响应字段 Schema
        Map<String, Object> recordProps = new LinkedHashMap<>();
        List<Object> respFields = parseRawList(svc.get("resp_fields_json"));
        for (Object item : respFields) {
            if (item instanceof String s && !s.isBlank()) {
                recordProps.put(s, Map.of("type", "string"));
            } else if (item instanceof Map<?, ?> m) {
                String alias = str(m.get("alias"));
                String field = alias.isBlank() ? str(m.get("field")) : alias;
                if (!field.isBlank()) {
                    String fDesc = m.get("desc") != null ? str(m.get("desc")) : field;
                    recordProps.put(field, Map.of("type", "string", "description", fDesc));
                }
            }
        }

        Map<String, Object> operation = new LinkedHashMap<>();
        operation.put("summary", name);
        operation.put("description", desc.isBlank() ? "标准化只读数据服务接口" : desc);
        operation.put("operationId", "invoke_" + code);
        operation.put("parameters", parameters);
        operation.put("responses", Map.of(
                "200", Map.of(
                        "description", "调用成功",
                        "content", Map.of(
                                "application/json", Map.of(
                                        "schema", Map.of(
                                                "type", "object",
                                                "properties", Map.of(
                                                        "code", Map.of("type", "integer", "example", 0),
                                                        "data", Map.of(
                                                                "type", "object",
                                                                "properties", Map.of(
                                                                        "serviceCode", Map.of("type", "string", "example", code),
                                                                        "total", Map.of("type", "integer", "example", 128),
                                                                        "page", Map.of("type", "integer", "example", 1),
                                                                        "pageSize", Map.of("type", "integer", "example", 20),
                                                                        "hasMore", Map.of("type", "boolean", "example", true),
                                                                        "records", Map.of("type", "array", "items", Map.of("type", "object", "properties", recordProps))
                                                                )
                                                        )
                                                )
                                        )
                                )
                        )
                )
        ));

        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("openapi", "3.0.3");
        spec.put("info", Map.of(
                "title", name,
                "version", "v" + version,
                "description", desc.isBlank() ? ("数据服务编码: " + code) : desc
        ));
        spec.put("servers", List.of(Map.of("url", fullBase)));
        spec.put("paths", Map.of(endpoint, Map.of(method, operation)));

        Map<String, String> snippets = buildCodeSnippets(fullBase + endpoint, code, method.toUpperCase(Locale.ROOT), authMode, sampleQuery);

        return Map.of(
                "openapi", spec,
                "authMode", authMode,
                "endpoint", endpoint,
                "version", version,
                "snippets", snippets
        );
    }

    private Map<String, String> buildCodeSnippets(String url, String code, String method, String authMode, Map<String, String> sampleQuery) {
        StringBuilder qs = new StringBuilder("page=1&pageSize=20");
        for (Map.Entry<String, String> e : sampleQuery.entrySet()) {
            qs.append("&").append(e.getKey()).append("=").append(e.getValue());
        }
        String fullUrl = url + "?" + qs;

        StringBuilder curl = new StringBuilder("curl -X ").append(method).append(" \"").append(fullUrl).append("\"");
        if ("APP_KEY".equals(authMode)) {
            curl.append(" \\\n  -H \"X-App-Key: <YOUR_APP_KEY>\"");
        } else if ("APP_SIGN".equals(authMode)) {
            curl.append(" \\\n  -H \"X-App-Key: <YOUR_APP_KEY>\"")
                .append(" \\\n  -H \"X-Timestamp: <EPOCH_SECONDS>\"")
                .append(" \\\n  -H \"X-Nonce: <RANDOM_NONCE>\"")
                .append(" \\\n  -H \"X-Signature: <HMAC_SHA256_HEX>\"");
        }

        String python = """
                import time, uuid, hmac, hashlib, requests

                url = "%s"
                params = {"page": 1, "pageSize": 20}
                headers = {}
                """.formatted(url);
        if ("APP_KEY".equals(authMode)) {
            python += """
                    headers["X-App-Key"] = "<YOUR_APP_KEY>"
                    """;
        } else if ("APP_SIGN".equals(authMode)) {
            python += """
                    app_key = "<YOUR_APP_KEY>"
                    app_secret = "<YOUR_APP_SECRET>"
                    ts = str(int(time.time()))
                    nonce = uuid.uuid4().hex
                    canonical = "&".join(f"{k}={params[k]}" for k in sorted(params))
                    sign_str = f"%s\\n%s\\n{canonical}\\n{ts}\\n{nonce}"
                    sig = hmac.new(app_secret.encode(), sign_str.encode(), hashlib.sha256).hexdigest()
                    headers.update({"X-App-Key": app_key, "X-Timestamp": ts, "X-Nonce": nonce, "X-Signature": sig})
                    """.formatted(method, code);
        }
        python += """
                resp = requests.request("%s", url, params=params, headers=headers, timeout=15)
                print(resp.json())
                """.formatted(method);

        String java = """
                HttpClient client = HttpClient.newHttpClient();
                HttpRequest.Builder req = HttpRequest.newBuilder()
                        .uri(URI.create("%s"))
                        .GET();
                %s
                HttpResponse<String> resp = client.send(req.build(), HttpResponse.BodyHandlers.ofString());
                System.out.println(resp.body());
                """.formatted(
                fullUrl,
                "APP_KEY".equals(authMode) ? "req.header(\"X-App-Key\", \"<YOUR_APP_KEY>\");"
                        : "APP_SIGN".equals(authMode)
                        ? "req.header(\"X-App-Key\", \"<YOUR_APP_KEY>\").header(\"X-Timestamp\", ts).header(\"X-Nonce\", nonce).header(\"X-Signature\", signature);"
                        : "// 公开接口无需鉴权头"
        );

        Map<String, String> out = new LinkedHashMap<>();
        out.put("curl", curl.toString());
        out.put("python", python);
        out.put("java", java);
        return out;
    }

    private Map<String, Object> headerParam(String name, String desc, boolean required, String example) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("in", "header");
        m.put("required", required);
        m.put("description", desc);
        m.put("schema", Map.of("type", "string"));
        m.put("example", example);
        return m;
    }

    private Map<String, Object> queryParam(String name, String desc, String type, Object example) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("in", "query");
        m.put("required", false);
        m.put("description", desc);
        m.put("schema", Map.of("type", type));
        if (example != null) m.put("example", example);
        return m;
    }

    private String toOpenApiType(String dt) {
        return switch (dt) {
            case "INT", "INTEGER", "LONG" -> "integer";
            case "DECIMAL", "NUMBER", "DOUBLE", "FLOAT" -> "number";
            case "BOOLEAN", "BOOL" -> "boolean";
            default -> "string";
        };
    }

    private List<Map<String, Object>> parseListOfMaps(Object o) {
        if (o == null) return List.of();
        try {
            return objectMapper.readValue(o.toString(), new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private List<Object> parseRawList(Object o) {
        if (o == null) return List.of();
        try {
            return objectMapper.readValue(o.toString(), new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private String str(Object o) {
        return o == null ? "" : o.toString().trim();
    }
}
