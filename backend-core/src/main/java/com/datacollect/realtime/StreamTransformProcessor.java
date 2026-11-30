package com.datacollect.realtime;

import com.datacollect.common.CryptoService;
import com.datacollect.etl.DagModels.DagNode;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import org.springframework.stereotype.Component;

import java.util.*;

@Component
public class StreamTransformProcessor {
    private final ObjectMapper objectMapper;
    private final CryptoService cryptoService;

    public StreamTransformProcessor(ObjectMapper objectMapper, CryptoService cryptoService) {
        this.objectMapper = objectMapper;
        this.cryptoService = cryptoService;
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

    /**
     * 逐节点追踪实时流试跑结果，返回与离线预运行一致的节点预览结构，供画布按节点查看中间数据变化。
     */
    public Map<String, Object> tracePipeline(Map<String, Object> initialRecord, List<DagNode> orderedNodes) {
        List<Map<String, Object>> current = List.of(new LinkedHashMap<>(initialRecord));
        List<Map<String, Object>> nodeTraces = new ArrayList<>();
        boolean success = true;
        String errorMessage = null;
        long totalStart = System.currentTimeMillis();

        for (DagNode node : orderedNodes) {
            long start = System.currentTimeMillis();
            int inRows = current.size();
            String key = node.operatorKey();
            try {
                if (key.endsWith("_source")) {
                    nodeTraces.add(buildTrace(node, "SUCCESS", 1, current.size(), System.currentTimeMillis() - start, current, null));
                } else if (key.endsWith("_sink")) {
                    nodeTraces.add(buildTrace(node, "SUCCESS", inRows, current.size(), System.currentTimeMillis() - start, current, null));
                } else {
                    List<Map<String, Object>> next = new ArrayList<>();
                    for (Map<String, Object> rec : current) {
                        next.addAll(applySingle(new LinkedHashMap<>(rec), node));
                    }
                    current = next;
                    nodeTraces.add(buildTrace(node, "SUCCESS", inRows, current.size(), System.currentTimeMillis() - start, current, null));
                }
            } catch (Exception e) {
                success = false;
                errorMessage = "节点 [" + node.label() + "] 处理失败: " + e.getMessage();
                nodeTraces.add(buildTrace(node, "FAILED", inRows, 0, System.currentTimeMillis() - start, List.of(), e.getMessage()));
                break;
            }
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("success", success);
        res.put("errorMessage", errorMessage);
        res.put("totalDurationMs", System.currentTimeMillis() - totalStart);
        res.put("nodes", nodeTraces);
        res.put("outputRecords", current);
        return res;
    }

    private Map<String, Object> buildTrace(
            DagNode node, String status, int inRows, int outRows, long durationMs,
            List<Map<String, Object>> rows, String error) {
        LinkedHashSet<String> cols = new LinkedHashSet<>();
        List<Map<String, Object>> preview = new ArrayList<>();
        int limit = Math.min(rows.size(), 50);
        for (int i = 0; i < limit; i++) {
            Map<String, Object> flatRow = new LinkedHashMap<>();
            for (var e : rows.get(i).entrySet()) {
                cols.add(e.getKey());
                Object v = e.getValue();
                if (v instanceof Map<?, ?> || v instanceof List<?>) {
                    try { flatRow.put(e.getKey(), objectMapper.writeValueAsString(v)); }
                    catch (Exception ex) { flatRow.put(e.getKey(), String.valueOf(v)); }
                } else {
                    flatRow.put(e.getKey(), v);
                }
            }
            preview.add(flatRow);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("nodeId", node.id());
        m.put("nodeLabel", node.label());
        m.put("operatorKey", node.operatorKey());
        m.put("status", status);
        m.put("inRows", inRows);
        m.put("outRows", outRows);
        m.put("durationMs", durationMs);
        m.put("columns", new ArrayList<>(cols));
        m.put("previewRows", preview);
        m.put("error", error);
        return m;
    }

    private List<Map<String, Object>> applySingle(Map<String, Object> rec, DagNode node) throws Exception {
        Map<String, Object> p = node.safeParams();
        return switch (node.operatorKey()) {
            // 原生实时算子
            case "rt_filter" -> matchesFilter(rec, p) ? List.of(rec) : List.of();
            case "rt_json_split" -> splitJsonArray(rec, p);
            case "rt_json_extract" -> List.of(extractJsonFields(rec, p));
            case "rt_json_flatten" -> List.of(flattenMap(rec, str(p.get("separator"), "_")));
            // 批流共享无状态安全与清洗算子
            case "sec_mask" -> {
                String f = str(p.get("field"), "");
                String strategy = str(p.get("strategy"), "DEFAULT");
                if (!f.isEmpty() && rec.get(f) != null) {
                    rec.put(f, cryptoService.mask(rec.get(f).toString(), strategy));
                }
                yield List.of(rec);
            }
            case "sec_sm4" -> {
                String f = str(p.get("field"), "");
                String mode = str(p.get("mode"), "ENCRYPT").toUpperCase();
                if (!f.isEmpty() && rec.get(f) != null) {
                    String val = rec.get(f).toString();
                    rec.put(f, "DECRYPT".equals(mode) ? cryptoService.decryptSm4(val) : cryptoService.encryptSm4(val));
                }
                yield List.of(rec);
            }
            case "sec_md5" -> {
                String f = str(p.get("field"), "");
                if (!f.isEmpty() && rec.get(f) != null) {
                    rec.put(f, cryptoService.md5(rec.get(f).toString()));
                }
                yield List.of(rec);
            }
            case "sec_base64" -> {
                String f = str(p.get("field"), "");
                String mode = str(p.get("mode"), "ENCODE").toUpperCase();
                if (!f.isEmpty() && rec.get(f) != null) {
                    String val = rec.get(f).toString();
                    rec.put(f, "DECODE".equals(mode) ? cryptoService.base64Decode(val) : cryptoService.base64Encode(val));
                }
                yield List.of(rec);
            }
            case "sec_hex" -> {
                String f = str(p.get("field"), "");
                String mode = str(p.get("mode"), "ENCODE").toUpperCase();
                if (!f.isEmpty() && rec.get(f) != null) {
                    String val = rec.get(f).toString();
                    rec.put(f, "DECODE".equals(mode) ? cryptoService.hexDecode(val) : cryptoService.hexEncode(val));
                }
                yield List.of(rec);
            }
            case "clean_fill" -> {
                String f = str(p.get("field"), "");
                String fillValue = str(p.get("fillValue"), "");
                if (!f.isEmpty()) {
                    Object v = rec.get(f);
                    if (v == null || v.toString().isBlank()) {
                        rec.put(f, fillValue);
                    }
                }
                yield List.of(rec);
            }
            case "clean_replace" -> {
                String f = str(p.get("field"), "");
                String search = str(p.get("search"), "");
                String replacement = p.get("replacement") != null ? p.get("replacement").toString() : "";
                if (!f.isEmpty() && !search.isEmpty() && rec.get(f) != null) {
                    rec.put(f, rec.get(f).toString().replace(search, replacement));
                }
                yield List.of(rec);
            }
            case "regex_replace" -> {
                String f = str(p.get("field"), "");
                String pattern = str(p.get("pattern"), "");
                String replacement = p.get("replacement") != null ? p.get("replacement").toString() : "";
                if (!f.isEmpty() && !pattern.isEmpty() && rec.get(f) != null) {
                    rec.put(f, rec.get(f).toString().replaceAll(pattern, replacement));
                }
                yield List.of(rec);
            }
            case "clean_transform" -> {
                String f = str(p.get("field"), "");
                if (!f.isEmpty() && rec.get(f) != null) {
                    rec.put(f, rec.get(f).toString().trim());
                }
                yield List.of(rec);
            }
            case "case_convert" -> {
                String f = str(p.get("field"), "");
                String mode = str(p.get("mode"), "UPPER").toUpperCase();
                if (!f.isEmpty() && rec.get(f) != null) {
                    String val = rec.get(f).toString();
                    rec.put(f, "LOWER".equals(mode) ? val.toLowerCase(Locale.ROOT) : val.toUpperCase(Locale.ROOT));
                }
                yield List.of(rec);
            }
            case "clean_add_col" -> {
                String target = str(p.get("targetField"), "");
                String expr = str(p.get("expr"), "");
                if (expr.startsWith("'") && expr.endsWith("'") && expr.length() >= 2) {
                    expr = expr.substring(1, expr.length() - 1);
                }
                if (!target.isEmpty()) {
                    rec.put(target, expr);
                }
                yield List.of(rec);
            }
            case "clean_drop_col" -> {
                String fields = str(p.get("fields"), "");
                for (String col : fields.split(",")) {
                    String c = col.trim();
                    if (!c.isEmpty()) rec.remove(c);
                }
                yield List.of(rec);
            }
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
