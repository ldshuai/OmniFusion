package com.datacollect.realtime;

import com.datacollect.common.CryptoService;
import com.datacollect.common.BusinessException;
import com.datacollect.etl.DagModels.DagEdge;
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
                next.addAll(applySingle(rec, node, null));
            }
            current = next;
            if (current.isEmpty()) break;
        }
        return current;
    }

    /** 图按作业编译一次。每条消息独立收集各节点的到达记录，保留相同记录的多次到达。 */
    static final class Plan {
        final List<DagNode> ordered;
        final List<DagNode> sources;
        final Map<String,List<String>> targets = new HashMap<>();
        final Map<String,StreamExpression.Formula> formulas;

        Plan(List<DagNode> ordered, List<DagEdge> edges, Map<String,StreamExpression.Formula> formulas) {
            this.ordered = List.copyOf(ordered);
            sources = ordered.stream().filter(n -> n.operatorKey().endsWith("_source")).toList();
            for (var edge : edges) targets.computeIfAbsent(edge.source(), k -> new ArrayList<>()).add(edge.target());
            this.formulas = Map.copyOf(formulas);
        }

        DagNode source(String id) {
            if (id == null || id.isBlank()) {
                if (sources.size() == 1) return sources.get(0);
                throw new BusinessException("请指定测试消息的来源节点 sourceNodeId");
            }
            return sources.stream().filter(n -> n.id().equals(id)).findFirst()
                    .orElseThrow(() -> new BusinessException("找不到实时来源节点 " + id));
        }
    }

    @FunctionalInterface
    interface Sink {
        void write(DagNode node, Map<String,Object> record) throws Exception;
    }

    record Step(DagNode node, int inRows, List<Map<String,Object>> output, int errors, String error, long millis) {}

    void route(Plan plan, DagNode source, Map<String,Object> record, Sink sink, java.util.function.Consumer<Step> observer) {
        Map<String,List<Map<String,Object>>> pending = new HashMap<>();
        pending.put(source.id(),List.of(record));
        for (DagNode node : plan.ordered) {
            var input = pending.remove(node.id());
            if (input == null) input = List.of();
            long start = System.nanoTime();
            List<Map<String,Object>> output = new ArrayList<>();
            int errors = 0;
            String error = null;
            for (var row : input) {
                try {
                    if (node.id().equals(source.id())) output.add(row);
                    else if (node.operatorKey().endsWith("_sink")) {
                        sink.write(node,new LinkedHashMap<>(row));
                        output.add(row);
                    } else {
                        output.addAll(applySingle(new LinkedHashMap<>(row),node,plan.formulas.get(node.id())));
                    }
                } catch (Exception e) {
                    errors++;
                    error = Objects.toString(e.getMessage(),e.getClass().getSimpleName());
                }
            }
            observer.accept(new Step(node,input.size(),output,errors,error,(System.nanoTime()-start)/1_000_000));
            if (!output.isEmpty()) for (String target : plan.targets.getOrDefault(node.id(),List.of()))
                pending.computeIfAbsent(target,k -> new ArrayList<>()).addAll(output);
        }
    }

    Map<String,Object> tracePipeline(Map<String,Object> input, Plan plan, DagNode source) {
        long start = System.currentTimeMillis();
        List<Map<String,Object>> traces = new ArrayList<>();
        List<Map<String,Object>> finalRows = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        route(plan,source,input,(n,row) -> {}, step -> {
            var n = step.node();
            if (step.error() != null) errors.add("节点 [" + n.label() + "] 处理失败: " + step.error());
            var trace = buildTrace(n, step.errors() > 0 ? "FAILED" : step.inRows() == 0 ? "SKIPPED" : "SUCCESS",
                    step.inRows(),step.output().size(),step.millis(),step.output(),step.error());
            trace.put("errorCount",step.errors());
            traces.add(trace);
            if (!plan.targets.containsKey(n.id())) finalRows.addAll(step.output());
        });
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("sourceNodeId",source.id());
        result.put("success",errors.isEmpty());
        result.put("errorMessage",errors.isEmpty() ? null : String.join("；",errors));
        result.put("totalDurationMs",System.currentTimeMillis()-start);
        result.put("nodes",traces);
        result.put("outputRecords",finalRows);
        return result;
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

    private List<Map<String, Object>> applySingle(Map<String, Object> rec, DagNode node, StreamExpression.Formula formula) throws Exception {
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
                String mode = str(p.get("valueMode"),"CONSTANT");
                if ("EXPRESSION".equals(mode)) {
                    rec.put(target,(formula == null ? StreamExpression.compile(expr) : formula).apply(rec));
                } else if ("CONSTANT".equals(mode)) {
                    if (expr.startsWith("'") && expr.endsWith("'") && expr.length() >= 2)
                        expr = expr.substring(1,expr.length()-1);
                    rec.put(target,expr);
                } else throw new BusinessException("未知新增列模式 " + mode);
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
            default -> throw new BusinessException("未知实时处理算子 " + node.operatorKey());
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
            default -> throw new BusinessException("未知过滤条件 " + op);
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
    static Object resolvePath(Map<String, Object> map, String path) {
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
