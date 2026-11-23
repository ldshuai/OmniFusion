package com.datacollect.realtime;

import com.datacollect.etl.DagModels.DagNode;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import org.springframework.stereotype.Component;

import java.util.*;

@Component
public class StreamTransformProcessor {
    private final ObjectMapper objectMapper;

    public StreamTransformProcessor(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public List<Map<String, Object>> applyOperators(Map<String, Object> initialRecord, List<DagNode> processNodes) throws Exception {
        List<Map<String, Object>> current = List.of(new LinkedHashMap<>(initialRecord));
        for (DagNode node : processNodes) {
            List<Map<String, Object>> next = new ArrayList<>();
            for (Map<String, Object> rec : current) {
                next.addAll(applySingle(rec, node));
            }
            current = next;
            if (current.isEmpty()) break;
        }
        return current;
    }

    private List<Map<String, Object>> applySingle(Map<String, Object> rec, DagNode node) throws Exception {
        Map<String, Object> p = node.safeParams();
        return switch (node.operatorKey()) {
            case "rt_filter" -> matchesFilter(rec, p) ? List.of(rec) : List.of();
            case "rt_json_split" -> splitJsonArray(rec, p);
            case "rt_json_extract" -> List.of(extractJsonFields(rec, p));
            case "rt_json_flatten" -> List.of(flattenMap(rec, str(p.get("separator"), "_")));
            default -> List.of(rec);
        };
    }

    private boolean matchesFilter(Map<String, Object> rec, Map<String, Object> p) {
        String field = str(p.get("field"), "");
        String op = str(p.get("op"), "NOT_NULL").toUpperCase();
        String expected = str(p.get("value"), "");
        Object actual = resolvePath(rec, field);

        return switch (op) {
            case "NOT_NULL" -> actual != null && !actual.toString().isBlank();
            case "EQ" -> actual != null && actual.toString().equals(expected);
            case "NE" -> actual == null || !actual.toString().equals(expected);
            case "CONTAINS" -> actual != null && actual.toString().contains(expected);
            case "GT" -> actual != null && toDouble(actual) > toDouble(expected);
            case "LT" -> actual != null && toDouble(actual) < toDouble(expected);
            default -> true;
        };
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> splitJsonArray(Map<String, Object> rec, Map<String, Object> p) {
        String arrField = str(p.get("arrayField"), "items");
        boolean keepParent = !Boolean.FALSE.equals(p.get("keepParent"));
        Object arrObj = resolvePath(rec, arrField);
        if (!(arrObj instanceof List<?> list)) {
            return List.of(rec);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : list) {
            Map<String, Object> merged = new LinkedHashMap<>();
            if (keepParent) {
                for (var e : rec.entrySet()) {
                    if (!e.getKey().equals(arrField)) merged.put(e.getKey(), e.getValue());
                }
            }
            if (item instanceof Map<?, ?> m) {
                m.forEach((k, v) -> merged.put(String.valueOf(k), v));
            } else {
                merged.put("item", item);
            }
            out.add(merged);
        }
        return out;
    }

    private Map<String, Object> extractJsonFields(Map<String, Object> rec, Map<String, Object> p) throws Exception {
        String rawJson = objectMapper.writeValueAsString(rec);
        String mappingsStr = str(p.get("mappings"), "{}");
        Map<String, String> mappings = objectMapper.readValue(mappingsStr, new TypeReference<>() {});
        Map<String, Object> out = new LinkedHashMap<>();
        for (var e : mappings.entrySet()) {
            try {
                out.put(e.getKey(), JsonPath.read(rawJson, e.getValue()));
            } catch (Exception ignored) {
                out.put(e.getKey(), null);
            }
        }
        return out;
    }

    public Map<String, Object> flattenMap(Map<String, Object> input, String sep) {
        Map<String, Object> out = new LinkedHashMap<>();
        flattenRecursive("", input, sep, out);
        return out;
    }

    @SuppressWarnings("unchecked")
    private void flattenRecursive(String prefix, Map<String, Object> current, String sep, Map<String, Object> out) {
        for (var e : current.entrySet()) {
            String key = prefix.isEmpty() ? e.getKey() : prefix + sep + e.getKey();
            Object val = e.getValue();
            if (val instanceof Map<?, ?> nested) {
                flattenRecursive(key, (Map<String, Object>) nested, sep, out);
            } else if (val instanceof List<?>) {
                try {
                    out.put(key, objectMapper.writeValueAsString(val));
                } catch (Exception ex) {
                    out.put(key, val.toString());
                }
            } else {
                out.put(key, val);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private Object resolvePath(Map<String, Object> map, String path) {
        if (path == null || path.isBlank()) return null;
        if (map.containsKey(path)) return map.get(path);
        Object cur = map;
        for (String part : path.split("\\.")) {
            if (cur instanceof Map<?, ?> m) cur = ((Map<String, Object>) m).get(part);
            else return null;
        }
        return cur;
    }

    private double toDouble(Object v) {
        try { return Double.parseDouble(v.toString()); } catch (Exception e) { return 0.0; }
    }

    private String str(Object o, String def) {
        if (o == null) return def;
        String s = o.toString().trim();
        return s.isEmpty() ? def : s;
    }
}
