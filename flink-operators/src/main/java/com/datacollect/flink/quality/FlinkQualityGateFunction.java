package com.datacollect.flink.quality;

import com.datacollect.flink.GenericRow;
import com.datacollect.flink.spatial.JtsSpatialFunctions;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.api.common.accumulators.LongCounter;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.streaming.api.functions.ProcessFunction;
import org.apache.flink.util.Collector;
import org.apache.flink.util.OutputTag;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Flink 质量门禁旁路分流算子：合规记录走主流，违规记录带错误码走 SideOutput 隔离流。
 */
public class FlinkQualityGateFunction extends ProcessFunction<GenericRow, GenericRow> {
    private static final long serialVersionUID = 1L;
    public static final OutputTag<GenericRow> QUARANTINE_TAG = new OutputTag<>("quality-quarantine") {};

    private final String nodeId;
    private final String rulesJson;
    private final String failAction;
    private final long runInstanceId;

    private transient List<RuleSpec> rules;
    private transient ObjectMapper mapper;
    private transient LongCounter inCounter;
    private transient LongCounter outCounter;
    private transient LongCounter quarantineCounter;

    private static final class RuleSpec {
        final String columnName;
        final String ruleType;
        final Double min;
        final Double max;
        final Pattern regex;
        final Set<String> enumSet;

        RuleSpec(String columnName, String ruleType, Double min, Double max, Pattern regex, Set<String> enumSet) {
            this.columnName = columnName;
            this.ruleType = ruleType;
            this.min = min;
            this.max = max;
            this.regex = regex;
            this.enumSet = enumSet;
        }
    }

    public FlinkQualityGateFunction(String nodeId, String rulesJson, String failAction, long runInstanceId) {
        this.nodeId = nodeId;
        this.rulesJson = rulesJson;
        this.failAction = failAction != null ? failAction.toUpperCase(Locale.ROOT) : "QUARANTINE";
        this.runInstanceId = runInstanceId;
    }

    @Override
    public void open(Configuration parameters) throws Exception {
        this.mapper = new ObjectMapper();
        this.inCounter = getRuntimeContext().getLongCounter("node." + nodeId + ".in");
        this.outCounter = getRuntimeContext().getLongCounter("node." + nodeId + ".out");
        this.quarantineCounter = getRuntimeContext().getLongCounter("node." + nodeId + ".quarantined");
        this.rules = new ArrayList<>();
        if (rulesJson != null && !rulesJson.isBlank()) {
            JsonNode arr = mapper.readTree(rulesJson);
            if (arr.isArray()) {
                for (JsonNode n : arr) {
                    String col = n.path("columnName").asText("");
                    String rt = n.path("ruleType").asText("").toUpperCase(Locale.ROOT);
                    Double min = n.hasNonNull("min") ? n.get("min").asDouble() : null;
                    Double max = n.hasNonNull("max") ? n.get("max").asDouble() : null;
                    Pattern regex = n.hasNonNull("pattern") ? Pattern.compile(n.get("pattern").asText()) : null;
                    Set<String> enums = new HashSet<>();
                    if (n.has("values") && n.get("values").isArray()) {
                        for (JsonNode v : n.get("values")) enums.add(v.asText());
                    }
                    if (!col.isBlank() && !rt.isBlank()) {
                        rules.add(new RuleSpec(col, rt, min, max, regex, enums));
                    }
                }
            }
        }
    }

    @Override
    public void processElement(GenericRow row, Context ctx, Collector<GenericRow> out) throws Exception {
        inCounter.add(1L);
        List<String> errors = new ArrayList<>();
        for (RuleSpec r : rules) {
            Object v = row.get(r.columnName);
            switch (r.ruleType) {
                case "NOT_NULL" -> {
                    if (v == null || v.toString().trim().isEmpty()) {
                        errors.add("NOT_NULL:" + r.columnName);
                    }
                }
                case "RANGE" -> {
                    Double num = toDouble(v);
                    if (num == null || (r.min != null && num < r.min) || (r.max != null && num > r.max)) {
                        errors.add("RANGE:" + r.columnName);
                    }
                }
                case "REGEX" -> {
                    if (v == null || r.regex == null || !r.regex.matcher(v.toString()).matches()) {
                        errors.add("REGEX:" + r.columnName);
                    }
                }
                case "ENUM_SET" -> {
                    if (v == null || !r.enumSet.contains(v.toString())) {
                        errors.add("ENUM_SET:" + r.columnName);
                    }
                }
                case "GEOM_VALID" -> {
                    byte[] wkb = v instanceof byte[] b ? b : (v instanceof String s ? JtsSpatialFunctions.hexToBytes(s) : null);
                    var res = JtsSpatialFunctions.validateAndFix(wkb, false);
                    if (!res.valid()) {
                        errors.add("GEOM_VALID:" + r.columnName);
                    }
                }
                default -> {
                    // ignore unknown rule types
                }
            }
        }

        if (errors.isEmpty() || "WARN".equals(failAction)) {
            out.collect(row);
            outCounter.add(1L);
        } else {
            quarantineCounter.add(1L);
            Map<String, Object> rawClean = new LinkedHashMap<>();
            for (var e : row.getFields().entrySet()) {
                if (!(e.getValue() instanceof byte[])) rawClean.put(e.getKey(), e.getValue());
            }
            GenericRow qRow = new GenericRow()
                    .put("run_instance_id", runInstanceId > 0 ? runInstanceId : null)
                    .put("source_type", strOrDefault(row.get("source_type"), "unknown"))
                    .put("source_id", row.get("source_id") != null ? row.get("source_id").toString()
                            : (row.get("fid") != null ? row.get("fid").toString() : null))
                    .put("record_locator", row.get("_record_locator") != null ? row.get("_record_locator").toString()
                            : (row.get("fid") != null ? row.get("fid").toString() : null))
                    .put("raw_name", row.get("name") != null ? row.get("name").toString()
                            : (row.get("primary_name") != null ? row.get("primary_name").toString() : null))
                    .put("error_codes", String.join(",", errors))
                    .put("raw_payload", mapper.writeValueAsString(rawClean));
            ctx.output(QUARANTINE_TAG, qRow);
        }
    }

    private static Double toDouble(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.doubleValue();
        try {
            return Double.parseDouble(v.toString().trim());
        } catch (Exception e) {
            return null;
        }
    }

    private static String strOrDefault(Object v, String def) {
        return v == null || v.toString().isBlank() ? def : v.toString();
    }
}
