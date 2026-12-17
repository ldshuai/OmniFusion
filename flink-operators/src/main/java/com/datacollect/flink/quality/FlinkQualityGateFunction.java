package com.datacollect.flink.quality;

import com.datacollect.flink.GenericRow;
import com.datacollect.flink.spatial.JtsSpatialFunctions;
import com.datacollect.flink.spatial.SpatialMatch;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeutils.TypeSerializer;
import org.apache.flink.core.memory.DataInputViewStreamWrapper;
import org.apache.flink.core.memory.DataOutputViewStreamWrapper;
import org.apache.flink.streaming.api.operators.AbstractStreamOperator;
import org.apache.flink.streaming.api.operators.BoundedOneInput;
import org.apache.flink.streaming.api.operators.OneInputStreamOperator;
import org.apache.flink.streaming.runtime.streamrecord.StreamRecord;
import org.apache.flink.util.OutputTag;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

/** 单个有界门禁汇总全批规则计数。仅 BLOCK 需暂存原始行，判定通过后才回放。 */
public final class FlinkQualityGateFunction extends AbstractStreamOperator<GenericRow>
        implements OneInputStreamOperator<GenericRow,GenericRow>, BoundedOneInput {
    public static final OutputTag<GenericRow> QUARANTINE_TAG = new OutputTag<>("quality-quarantine") {};
    private final String nodeId, json, action;
    private final double threshold;
    private transient List<Rule> rules;
    private transient Path file;
    private transient DataOutputViewStreamWrapper spool;
    private transient TypeSerializer<GenericRow> serializer;
    private long rows, quarantined;

    public FlinkQualityGateFunction(String nodeId, JsonNode params) {
        this.nodeId = nodeId;
        json = params.path("rules").toString();
        action = params.path("failAction").asText("BLOCK").toUpperCase(Locale.ROOT);
        threshold = params.path("scoreThreshold").asDouble(95);
        if (!Set.of("BLOCK","WARN","QUARANTINE").contains(action)) throw new IllegalArgumentException("未知处置动作 " + action);
    }

    @Override public void open() throws Exception {
        super.open();
        rules = new ArrayList<>();
        for (var item : new ObjectMapper().readTree(json)) rules.add(new Rule(item));
        if (rules.isEmpty()) throw new IllegalArgumentException("质量门禁缺少规则");
        if ("BLOCK".equals(action)) {
            serializer = TypeInformation.of(GenericRow.class).createSerializer(getExecutionConfig().getSerializerConfig());
            file = Files.createTempFile("dc-gate-", ".bin");
            spool = new DataOutputViewStreamWrapper(new BufferedOutputStream(Files.newOutputStream(file)));
        }
    }

    @Override public void processElement(StreamRecord<GenericRow> record) throws Exception {
        rows++;
        GenericRow row = record.getValue();
        boolean bad = false;
        for (var rule : rules) {
            if (!row.getFields().containsKey(rule.column)) throw new IllegalArgumentException("质量规则缺少字段 " + rule.column);
            if (!rule.accept(row.get(rule.column))) {
                rule.errors++;
                bad = true;
            }
        }
        if (spool != null) serializer.serialize(row, spool);
        else if (bad && "QUARANTINE".equals(action)) {
            quarantined++;
            output.collect(QUARANTINE_TAG, record);
        } else output.collect(record);
    }

    private void count(String metric, long value) {
        getRuntimeContext().getLongCounter("node." + nodeId + "." + metric).add(value);
    }

    @Override public void endInput() throws Exception {
        var result = evaluate(rules, rows, threshold);
        count("in", rows);
        count("quarantined", quarantined);
        count("score100", Math.round(result.score * 100));
        count("failed", result.passed ? 0 : 1);
        count("critical", result.critical ? 1 : 0);
        if (spool != null) {
            spool.close();
            spool = null;
            if (!result.passed) {
                // 抛出异常终止整个图，防止空输入聚合等下游算子继续产生结果。
                throw new IllegalStateException(String.format(Locale.ROOT,
                        "质量门禁阻断 [%s] 输入 %d 行，综合评分 %.2f，阈值 %.2f，%s，BLOCK 放行 0 行，隔离 0 行",
                        nodeId, rows, result.score, threshold, result.critical ? "严重规则未通过" : "评分低于阈值"));
            }
            try (var input = new DataInputViewStreamWrapper(new BufferedInputStream(Files.newInputStream(file)))) {
                for (long i=0; i<rows; i++) output.collect(new StreamRecord<>(serializer.deserialize(input)));
            }
        }
        count("out", rows - quarantined);
    }

    @Override public void close() throws Exception {
        try {
            if (spool != null) spool.close();
        } finally {
            try { if (file != null) Files.deleteIfExists(file); }
            finally { super.close(); }
        }
    }

    record Result(double score, boolean passed, boolean critical) {}
    static Result evaluate(List<Rule> rules, long rows, double threshold) {
        double weighted = 0, weights = 0;
        boolean critical = false;
        for (Rule rule : rules) {
            double rate = rows == 0 ? 100 : (10000 - Math.round(10000.0 * rule.errors / rows)) / 100.0;
            weighted += rate * rule.weight;
            weights += rule.weight;
            if (rule.critical && rate / 100 < rule.mostly) critical = true;
        }
        if (!(weights > 0)) throw new IllegalArgumentException("规则总权重必须大于零");
        double score = Math.round(weighted / weights * 100) / 100.0;
        return new Result(score, !critical && score >= threshold, critical);
    }

    static final class Rule {
        final String column, type;
        final double weight, mostly;
        final boolean critical, ignoreNull, inclusive, allowWhitespace;
        final double min, max;
        final Pattern regex;
        final Set<String> values = new HashSet<>();
        long errors;

        Rule(JsonNode item) {
            column = item.path("columnName").asText();
            type = item.path("ruleType").asText();
            weight = item.path("weight").asDouble(10);
            mostly = item.path("mostly").asDouble(1);
            critical = "CRITICAL".equalsIgnoreCase(item.path("severity").asText());
            var cfg = item.path("config");
            ignoreNull = cfg.path("ignoreNull").asBoolean(false);
            allowWhitespace = cfg.path("allowWhitespace").asBoolean(false);
            inclusive = cfg.path("inclusive").asBoolean(true);
            boolean length = "LENGTH_RANGE".equals(type);
            min = cfg.path(length ? "minLen" : "min").asDouble(Double.NEGATIVE_INFINITY);
            max = cfg.path(length ? "maxLen" : "max").asDouble(Double.POSITIVE_INFINITY);
            regex = Set.of("REGEX","EMAIL").contains(type) ? Pattern.compile(cfg.path("pattern").asText(".*")) : null;
            var options = cfg.path("values");
            if (options.isArray()) options.forEach(v -> values.add(v.asText().trim()));
            else for (String s : options.asText().split(",")) values.add(s.trim());
            values.remove("");
            if (!Set.of("NOT_NULL","RANGE","LENGTH_RANGE","EMAIL","REGEX","ENUM_SET","GEOM_VALID").contains(type))
                throw new IllegalArgumentException("门禁不支持规则 " + type);
        }

        boolean accept(Object raw) {
            if ("NOT_NULL".equals(type)) return raw != null && (allowWhitespace || !raw.toString().trim().isEmpty());
            if (raw == null) return ignoreNull;
            String text = raw.toString();
            return switch (type) {
                case "EMAIL", "REGEX" -> text.trim().isEmpty() ? ignoreNull : regex.matcher(text).find();
                case "GEOM_VALID" -> JtsSpatialFunctions.validateAndFix(SpatialMatch.toWkb(raw),false).valid();
                case "ENUM_SET" -> values.contains(text.trim());
                case "LENGTH_RANGE" -> {
                    int length = text.codePointCount(0,text.length());
                    yield length >= min && length <= max;
                }
                case "RANGE" -> {
                    double value = Double.parseDouble(text);
                    yield inclusive ? value >= min && value <= max : value > min && value < max;
                }
                default -> throw new IllegalArgumentException(type);
            };
        }
    }
}
