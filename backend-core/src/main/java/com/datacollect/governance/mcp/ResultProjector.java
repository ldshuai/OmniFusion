package com.datacollect.governance.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.temporal.Temporal;
import java.util.*;

/**
 * MCP 工具输出投影与脱敏器（P03）。
 * 统一封装 {requestId, status, data?, error?, operationId?}，将 Record/DTO 结构化展开并剥离敏感字段与过大明细。
 */
@Component
public class ResultProjector {

    private static final int MAX_LIST_ITEMS = 100;
    private static final int MAX_STRING_LEN = 2000;
    private static final int MAX_INLINE_BASE64_LEN = 90000;
    private static final int MAX_PREVIEW_TEXT_LEN = 16384;
    private static final Set<String> SENSITIVE_KEYS = Set.of(
            "password", "passwd", "pwd", "secret", "appsecret", "token",
            "accesstoken", "refreshtoken", "apikey", "privatekey", "credential", "sm4key"
    );

    private final ObjectMapper objectMapper;

    public ResultProjector() {
        this(new ObjectMapper().findAndRegisterModules());
    }

    @Autowired
    public ResultProjector(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public Map<String, Object> ok(String requestId, Object data, String operationId) {
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("requestId", requestId);
        env.put("status", "ok");
        env.put("data", sanitize(data));
        if (operationId != null && !operationId.isBlank()) {
            env.put("operationId", operationId);
        }
        return env;
    }

    public Map<String, Object> accepted(String requestId, Object data, String operationId) {
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("requestId", requestId);
        env.put("status", "accepted");
        env.put("data", sanitize(data));
        if (operationId != null && !operationId.isBlank()) {
            env.put("operationId", operationId);
        }
        return env;
    }

    public Map<String, Object> error(String requestId, String status, String code, String safeMessage, boolean retryable) {
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("requestId", requestId);
        env.put("status", status == null ? "failed" : status);
        env.put("error", Map.of(
                "code", code == null ? "TOOL_ERROR" : code,
                "safeMessage", safeMessage == null ? "工具调用失败" : safeMessage,
                "retryable", retryable
        ));
        return env;
    }

    public Object sanitize(Object raw) {
        return sanitize(raw, 0);
    }

    private Object sanitize(Object raw, int depth) {
        if (raw == null) return Map.of();
        if (depth > 10) return "[truncated]";
        if (raw instanceof String s) {
            return s.length() > MAX_STRING_LEN ? s.substring(0, MAX_STRING_LEN) + "...(truncated)" : s;
        }
        if (raw instanceof Number || raw instanceof Boolean) {
            return raw;
        }
        if (raw instanceof Enum<?> || raw instanceof UUID || raw instanceof Temporal || raw instanceof Date) {
            return String.valueOf(raw);
        }
        if (raw instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String k = String.valueOf(e.getKey());
                String norm = k.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
                if (Set.of("parameterizedsql","script","rawsql").contains(norm)) continue;
                if (SENSITIVE_KEYS.contains(norm) || norm.endsWith("password") || norm.endsWith("secret")) {
                    out.put(k, "***");
                } else if ("inlineBase64".equals(k) && e.getValue() instanceof String b64) {
                    out.put(k, b64.length() > MAX_INLINE_BASE64_LEN ? b64.substring(0, MAX_INLINE_BASE64_LEN) : b64);
                } else if ("previewText".equals(k) && e.getValue() instanceof String txt) {
                    out.put(k, txt.length() > MAX_PREVIEW_TEXT_LEN ? txt.substring(0, MAX_PREVIEW_TEXT_LEN) + "...(truncated)" : txt);
                } else {
                    out.put(k, sanitize(e.getValue(), depth + 1));
                }
            }
            return out;
        }
        if (raw instanceof Collection<?> col) {
            List<Object> out = new ArrayList<>();
            int idx = 0;
            for (Object item : col) {
                if (idx >= MAX_LIST_ITEMS) break;
                out.add(sanitize(item, depth + 1));
                idx++;
            }
            if (col.size() > MAX_LIST_ITEMS) {
                Map<String, Object> wrapped = new LinkedHashMap<>();
                wrapped.put("items", out);
                wrapped.put("totalCount", col.size());
                wrapped.put("truncated", true);
                return wrapped;
            }
            return out;
        }
        if (raw.getClass().isArray()) {
            int len = java.lang.reflect.Array.getLength(raw);
            List<Object> out = new ArrayList<>(Math.min(len, MAX_LIST_ITEMS));
            for (int i = 0; i < Math.min(len, MAX_LIST_ITEMS); i++) {
                out.add(sanitize(java.lang.reflect.Array.get(raw, i), depth + 1));
            }
            return out;
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> asMap = objectMapper.convertValue(raw, Map.class);
            if (asMap != null) {
                return sanitize(asMap, depth + 1);
            }
        } catch (IllegalArgumentException ignored) {
        }
        return String.valueOf(raw);
    }
}
