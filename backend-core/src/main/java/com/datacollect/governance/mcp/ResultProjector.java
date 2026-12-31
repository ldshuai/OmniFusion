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
    private static final int MAX_TABLE_CATALOG_ITEMS = 500;
    private static final int MAX_SQL_ROWS = 1000;
    private static final int MAX_STRING_LEN = 2000;
    private static final int MAX_INLINE_BASE64_LEN = 90000;
    private static final int MAX_PREVIEW_TEXT_LEN = 16384;
    private static final java.util.regex.Pattern MICROSECOND_TS =
            java.util.regex.Pattern.compile("^(\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}:\\d{2})\\.\\d+((?:[+-]\\d{2}(?::?\\d{2})?|Z)?)$");
    private static final Set<String> PRESERVE_EMPTY_KEYS = Set.of(
            "items", "logs", "tables", "nodes", "edges", "columns", "categories",
            "errors", "error", "data", "result", "sourcePort", "targetPort",
            "rows", "redactedColumns", "notices", "indexes", "matchedMetrics",
            "logicalRelations", "semanticMetrics"
    );
    private static final Set<String> SENSITIVE_KEYS = Set.of(
            "password", "passwd", "pwd", "secret", "appsecret", "token",
            "accesstoken", "refreshtoken", "apikey", "privatekey", "credential", "sm4key", "gdaldsn", "psycopgdsn", "sqlalchemyurl"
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
        if (raw == null) return depth == 0 ? Map.of() : null;
        if (depth > 10) return "[truncated]";
        if (raw instanceof String s) {
            var m = MICROSECOND_TS.matcher(s);
            if (m.matches()) {
                return m.group(1) + m.group(2);
            }
            return s.length() > MAX_STRING_LEN ? s.substring(0, MAX_STRING_LEN) + "...(truncated)" : s;
        }
        if (raw instanceof Number || raw instanceof Boolean) {
            return raw;
        }
        if (raw instanceof Enum<?> || raw instanceof UUID || raw instanceof Temporal || raw instanceof Date) {
            String str = String.valueOf(raw);
            var m = MICROSECOND_TS.matcher(str);
            return m.matches() ? m.group(1) + m.group(2) : str;
        }
        if ("org.postgresql.util.PGobject".equals(raw.getClass().getName())) {
            return sanitizePgObject(raw, depth);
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
                } else if ("rows".equals(k) && e.getValue() instanceof Collection<?> rowCol) {
                    out.put(k, sanitizeCollection(rowCol, depth + 1, MAX_SQL_ROWS));
                } else if ("tables".equals(k) && e.getValue() instanceof Collection<?> tableCol) {
                    out.put(k, sanitizeCollection(tableCol, depth + 1, MAX_TABLE_CATALOG_ITEMS));
                } else {
                    Object sanitized = sanitize(e.getValue(), depth + 1);
                    if (depth >= 1 && !PRESERVE_EMPTY_KEYS.contains(k) && isIgnorableEmpty(sanitized)) {
                        continue;
                    }
                    out.put(k, sanitized);
                }
            }
            return out;
        }
        if (raw instanceof Collection<?> col) {
            return sanitizeCollection(col, depth, MAX_LIST_ITEMS);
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

    private Object sanitizePgObject(Object pgObj, int depth) {
        try {
            Object valObj = pgObj.getClass().getMethod("getValue").invoke(pgObj);
            if (valObj == null) return null;
            String val = String.valueOf(valObj).trim();
            if (val.isEmpty()) return null;
            Object typeObj = pgObj.getClass().getMethod("getType").invoke(pgObj);
            String type = typeObj == null ? "" : String.valueOf(typeObj).toLowerCase(Locale.ROOT);
            if ("json".equals(type) || "jsonb".equals(type)) {
                try {
                    Object parsed = objectMapper.readValue(val, Object.class);
                    return sanitize(parsed, depth + 1);
                } catch (Exception ignored) {
                }
            }
            return sanitize(val, depth + 1);
        } catch (Exception ignored) {
            return String.valueOf(pgObj);
        }
    }

    private Object sanitizeCollection(Collection<?> col, int depth, int maxItems) {
        List<Object> out = new ArrayList<>();
        int idx = 0;
        for (Object item : col) {
            if (idx >= maxItems) break;
            out.add(sanitize(item, depth + 1));
            idx++;
        }
        if (col.size() > maxItems) {
            Map<String, Object> wrapped = new LinkedHashMap<>();
            wrapped.put("items", out);
            wrapped.put("totalCount", col.size());
            wrapped.put("truncated", true);
            return wrapped;
        }
        return out;
    }

    private static boolean isIgnorableEmpty(Object val) {
        if (val instanceof Map<?, ?> m && m.isEmpty()) return true;
        return val instanceof String s && s.isEmpty();
    }
}
