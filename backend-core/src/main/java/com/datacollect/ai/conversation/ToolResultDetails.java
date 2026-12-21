package com.datacollect.ai.conversation;

import com.datacollect.governance.mcp.ResultProjector;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;

/** Sanitize before the same event is persisted and sent to live subscribers. */
final class ToolResultDetails {
    private static final int MAX_CHARS = 262144;
    private static final String MASK = "***";
    private static final String KEY = "(?:password|passwd|pwd|secret|token|api[-_ ]?key|private[-_ ]?key|"
            + "credentials?|sm4key|(?:access|secret)[-_ ]?key(?:[-_ ]?id)?|authorization|cookie|session[-_ ]?id|密码|密钥|令牌)";
    private static final Pattern SENSITIVE = Pattern.compile("(?i)" + KEY + "$");
    private static final Pattern ASSIGNMENT = Pattern.compile(
            "(?i)(" + KEY + "[\"']?\\h*[:=]\\h*)(?:\"(?:[^\"\\\\]++|\\\\.)*+\"|'[^']*+'|[^\\r\\n,;&}]+)");
    private static final Pattern HEADER = Pattern.compile("(?im)^([\\h]*(?:authorization|cookie|set-cookie)\\h*:\\h*).*$");
    private static final Pattern AUTH = Pattern.compile("(?i)\\b(Bearer|Basic)\\h+[^\\s\"',;]+");
    private static final Pattern USER_INFO = Pattern.compile("(://[^/\\s:@]+:)[^/\\s@]+@");
    private static final Pattern PRIVATE_KEY = Pattern.compile(
            "(?s)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*?(?:-----END [A-Z0-9 ]*PRIVATE KEY-----|\\z)");

    private ToolResultDetails() {}

    static void populate(Map<String, Object> event, Object content, ObjectMapper mapper, boolean unwrap) {
        boolean platform = String.valueOf(event.get("tool")).startsWith("omni_platform_");
        Object value = content;
        if (content instanceof String text) {
            String trimmed = text.stripLeading();
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                try {
                    value = mapper.readerFor(Object.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                            .readValue(trimmed);
                } catch (IOException ignored) {
                    // Mixed prose and JSON must still be redacted as text.
                }
            }
        }
        if (unwrap && platform && value instanceof Map<?, ?> envelope) {
            if (envelope.get("operationId") instanceof String id) event.put("operationId", id);
            if (!"failed".equals(event.get("status")) && envelope.get("status") instanceof String status) {
                event.put("status", status);
            }
            if (envelope.get("data") != null) value = envelope.get("data");
            else if (envelope.get("error") != null) value = envelope.get("error");
        }
        Object safe = redact(value, 0);
        if (safe instanceof Map || safe instanceof List) {
            if (platform) safe = new ResultProjector(mapper).sanitize(safe);
            String json = mapper.valueToTree(safe).toString();
            if (json.length() > MAX_CHARS) safe = limit(json);
        }
        event.put("data", safe);
    }

    static Map<String, Object> directEvent(Map<String, Object> event, ObjectMapper mapper) {
        Map<String, Object> metadata = new LinkedHashMap<>(event);
        metadata.remove("data");
        Map<String, Object> safe = redactMap(metadata, 0);
        Object result = event.get("data");
        if (result == null) result = event.get("error");
        if (result == null) result = event.get("content");
        if (result != null) populate(safe, result, mapper, false);
        return safe;
    }

    private static Map<String, Object> redactMap(Map<?, ?> map, int depth) {
        Map<String, Object> safe = new LinkedHashMap<>();
        map.forEach((key, item) -> {
            String name = String.valueOf(key);
            safe.put(name, SENSITIVE.matcher(name).find() ? MASK : redact(item, depth + 1));
        });
        return safe;
    }

    private static Object redact(Object value, int depth) {
        if (depth > 32) return "[truncated]";
        if (value instanceof Map<?, ?> map) return redactMap(map, depth);
        if (value instanceof List<?> list) return list.stream().map(v -> redact(v, depth + 1)).toList();
        if (!(value instanceof String text)) return value;
        text = PRIVATE_KEY.matcher(text).replaceAll(MASK);
        text = HEADER.matcher(text).replaceAll("$1***");
        text = AUTH.matcher(text).replaceAll("$1 ***");
        text = USER_INFO.matcher(text).replaceAll("$1***@");
        return limit(ASSIGNMENT.matcher(text).replaceAll("$1***"));
    }

    private static String limit(String text) {
        if (text.length() <= MAX_CHARS) return text;
        int end = Character.isHighSurrogate(text.charAt(MAX_CHARS - 1)) ? MAX_CHARS - 1 : MAX_CHARS;
        return text.substring(0, end) + "\n…（内容过长，已截断）";
    }
}
