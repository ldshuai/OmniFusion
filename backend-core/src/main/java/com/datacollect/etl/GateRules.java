package com.datacollect.etl;

import com.datacollect.common.BusinessException;
import com.datacollect.quality.engine.DqRuleCompiler;
import com.datacollect.quality.engine.DqSqlDialect;
import com.datacollect.quality.engine.SqlPushdownEngine;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.*;

/** 方案优先，按同一口径展开本地和分布式门禁的规则。 */
@Component
public class GateRules {
    public static final Set<String> FLINK = Set.of("NOT_NULL","RANGE","REGEX","ENUM_SET","EMAIL","LENGTH_RANGE","GEOM_VALID");
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public GateRules(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    public List<SqlPushdownEngine.CheckItemSpec> resolve(Map<String,Object> p, String in0) {
        try {
            return parse(p,in0);
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BusinessException("无法解析质量规则，请检查方案 ID、JSON 和参数类型");
        }
    }

    private List<SqlPushdownEngine.CheckItemSpec> parse(Map<String,Object> p, String in0) throws Exception {
        Long planId = asLong(p.get("planId"));
        String action = asStr(p.get("failAction"),"BLOCK").toUpperCase(Locale.ROOT);
        if (!Set.of("BLOCK","WARN","QUARANTINE").contains(action)) throw new BusinessException("未知门禁处置策略");
        double threshold = asDouble(p.get("scoreThreshold"),95);
        if (!(threshold >= 0 && threshold <= 100)) throw new BusinessException("门禁阈值应在 0 到 100 之间");
        String inlineJson = asStr(p.get("inlineRulesJson"), "");

        List<SqlPushdownEngine.CheckItemSpec> specs = new ArrayList<>();
        if (planId != null) {
            if (jdbc == null) throw new BusinessException("质量方案服务不可用");
            List<Map<String, Object>> planRows = jdbc.queryForList("SELECT * FROM dq_plan WHERE id = ?", planId);
            if (planRows.isEmpty()) throw new BusinessException("质量门禁引用的方案不存在: " + planId);
            Map<String, Object> plan = planRows.get(0);
            List<Map<String, Object>> items = objectMapper.readValue(plan.get("items_json").toString(), new TypeReference<>() {});
            int idx = 0;
            for (Map<String, Object> item : items) {
                Long ruleId = asLong(item.get("ruleId"));
                List<Map<String, Object>> rRows = jdbc.queryForList("SELECT * FROM dq_rule WHERE id = ?", ruleId);
                if (rRows.isEmpty()) throw new BusinessException("质量方案缺少规则 " + ruleId);
                Map<String, Object> rule = rRows.get(0);
                Map<String, Object> cfg = rule.get("config_json") == null ? new LinkedHashMap<>()
                        : objectMapper.readValue(rule.get("config_json").toString(), new TypeReference<>() {});
                double mostly = rule.get("mostly") != null ? ((Number) rule.get("mostly")).doubleValue() : 1.0;
                double alertTh = rule.get("alert_threshold") != null ? ((Number) rule.get("alert_threshold")).doubleValue() : 5.0;
                String sev = rule.get("severity") != null ? rule.get("severity").toString() : "WARN";
                String level = rule.get("rule_level") != null ? rule.get("rule_level").toString() : "COLUMN";
                specs.add(new SqlPushdownEngine.CheckItemSpec(
                        idx++, 0L, in0, asStr(item.get("pkColumn"), "id"), asStr(item.get("columnName")),
                        ruleId, asStr(rule.get("name")), asStr(rule.get("rule_type")).toUpperCase(Locale.ROOT),
                        level, sev, mostly, alertTh, asDouble(item.get("weight"), 10.0), cfg));
            }
        } else if (!inlineJson.isBlank() && !"[]".equals(inlineJson.trim())) {
            List<Map<String, Object>> inlineItems = objectMapper.readValue(inlineJson, new TypeReference<>() {});
            int idx = 0;
            for (Map<String, Object> it : inlineItems) {
                Map<String, Object> cfg = new LinkedHashMap<>();
                for (String key : List.of("min","max","pattern","values","inclusive","ignoreNull","allowWhitespace","minLen","maxLen"))
                    if (it.containsKey(key)) cfg.put(key,it.get(key));
                if (it.get("config") instanceof Map<?, ?> m) m.forEach((k,v) -> cfg.put(k.toString(), v));
                String rt = asStr(it.get("ruleType")).toUpperCase(Locale.ROOT);
                specs.add(new SqlPushdownEngine.CheckItemSpec(
                        idx++, 0L, in0, asStr(it.get("pkColumn"), "id"), asStr(it.get("columnName")),
                        0L, asStr(it.get("ruleName"), rt), rt, "COLUMN",
                        asStr(it.get("severity"), "WARN"),
                        asDouble(it.get("mostly"), 1.0),
                        asDouble(it.get("alertThreshold"), 5.0),
                        asDouble(it.get("weight"), 10.0), cfg));
            }
        }

        if (specs.isEmpty()) throw new BusinessException("质量门禁需要有效方案或至少一条内联规则");
        for (var spec : specs) {
            String type = spec.ruleType();
            if ("EMAIL".equals(type)) spec.config().put("pattern", DqRuleCompiler.EMAIL_REGEX);
            if (!Double.isFinite(spec.weight()) || spec.weight() < 0 || !(spec.mostly() >= 0 && spec.mostly() <= 1))
                throw new BusinessException("规则权重应为非负数，mostly 应在 0 到 1 之间");
            if ("GEOM_VALID".equals(type)) {
                if (spec.columnName().isBlank()) throw new BusinessException("GEOM_VALID 缺少几何列名");
            } else if (DqRuleCompiler.isSinglePassRowRule(type)) {
                if (FLINK.contains(type) && spec.columnName().isBlank()) throw new BusinessException(type + " 缺少列名");
                DqRuleCompiler.buildViolationPredicate(DqSqlDialect.DUCKDB,type,spec.columnName(),spec.config());
            } else if (!DqRuleCompiler.isSinglePassStatRule(type) && !DqRuleCompiler.isSchemaRule(type)
                    && !Set.of("STAT_QUANTILE_RANGE","UNIQUE","COMPOUND_UNIQUE","REFERENTIAL","CUSTOM_SQL").contains(type)) {
                throw new BusinessException("门禁不支持规则 " + type);
            } else if ("QUARANTINE".equals(action)) {
                throw new BusinessException("无法按行隔离规则 " + type);
            }
        }
        if (specs.stream().noneMatch(r -> r.weight() > 0)) throw new BusinessException("规则总权重必须大于零");
        return specs;
    }

    private static String asStr(Object v) { return Objects.toString(v,"").trim(); }
    private static String asStr(Object v, String fallback) { return asStr(v).isEmpty() ? fallback : asStr(v); }
    private static Long asLong(Object v) { return asStr(v).isEmpty() ? null : Long.valueOf(asStr(v)); }
    private static double asDouble(Object v, double fallback) { return asStr(v).isEmpty() ? fallback : Double.parseDouble(asStr(v)); }
}
