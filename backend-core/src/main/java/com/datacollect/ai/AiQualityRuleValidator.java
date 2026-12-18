package com.datacollect.ai;

import com.datacollect.quality.engine.DqRuleCatalog;
import com.datacollect.quality.engine.DqRuleCatalog.ParamSpec;
import com.datacollect.quality.engine.DqRuleCatalog.RuleTypeMeta;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * S2-B3 质量规则草稿强校验器。
 * 基于 DqRuleCatalog 元数据校验规则类型、参数枚举、上下界、单位及必填项，
 * 严格拒绝未知参数、脚本和 CUSTOM_SQL。
 */
@Component
public class AiQualityRuleValidator {

    public static final String CATALOG_VERSION = "dq-catalog-v2-23";
    private static final Set<String> FORBIDDEN_RULE_TYPES = Set.of("CUSTOM_SQL", "SCRIPT", "SQL");
    private static final Set<String> ALLOWED_SEVERITIES = Set.of("INFO", "WARN", "CRITICAL");

    public record ValidationOutcome(boolean valid, List<String> errors, Map<String, Object> normalizedDraft) {
        public static ValidationOutcome ok(Map<String, Object> draft) {
            return new ValidationOutcome(true, List.of(), draft);
        }

        public static ValidationOutcome fail(List<String> errors) {
            return new ValidationOutcome(false, List.copyOf(errors), null);
        }
    }

    @SuppressWarnings("unchecked")
    public ValidationOutcome validateDraft(Map<String, Object> draft) {
        List<String> errors = new ArrayList<>();
        if (draft == null) {
            return ValidationOutcome.fail(List.of("规则草稿不能为空"));
        }

        String name = draft.get("name") == null ? "" : String.valueOf(draft.get("name")).trim();
        if (name.isEmpty() || name.length() > 128) {
            errors.add("规则名称必填且长度不超过 128 字符");
        }

        String ruleType = draft.get("ruleType") == null ? "" : String.valueOf(draft.get("ruleType")).trim().toUpperCase(Locale.ROOT);
        if (ruleType.isEmpty()) {
            errors.add("缺少 ruleType");
            return ValidationOutcome.fail(errors);
        }
        if (FORBIDDEN_RULE_TYPES.contains(ruleType)) {
            errors.add("禁止 AI 生成自定义 SQL 或脚本类规则: " + ruleType);
            return ValidationOutcome.fail(errors);
        }

        RuleTypeMeta meta = DqRuleCatalog.get(ruleType);
        if (meta == null) {
            errors.add("未知的规则类型: " + ruleType);
            return ValidationOutcome.fail(errors);
        }

        String severity = draft.get("severity") == null ? "WARN" : String.valueOf(draft.get("severity")).trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_SEVERITIES.contains(severity)) {
            errors.add("severity 仅允许 INFO / WARN / CRITICAL");
        }

        Double mostly = asDouble(draft.get("mostly"));
        if (mostly == null || mostly < 0.0 || mostly > 1.0) {
            errors.add("mostly（通过率下限）必须在 [0.0, 1.0] 范围内");
        }

        Double alertThreshold = asDouble(draft.get("alertThreshold"));
        if (alertThreshold == null || alertThreshold < 0.0 || alertThreshold > 100.0) {
            errors.add("alertThreshold（告警异常率阈值，单位 %）必须在 [0.0, 100.0] 范围内");
        }

        Map<String, Object> rawCfg = draft.get("config") instanceof Map<?, ?> m
                ? (Map<String, Object>) m
                : Map.of();

        Map<String, ParamSpec> specByKey = new LinkedHashMap<>();
        for (ParamSpec spec : meta.params()) {
            specByKey.put(spec.key(), spec);
        }

        // Reject unknown keys or sql-typed params
        for (String key : rawCfg.keySet()) {
            if (!specByKey.containsKey(key)) {
                errors.add("包含未在规则目录声明的未知参数: " + key);
            }
        }

        Map<String, Object> normalizedCfg = new LinkedHashMap<>();
        for (ParamSpec spec : meta.params()) {
            if ("sql".equalsIgnoreCase(spec.type())) {
                errors.add("禁止包含 SQL 类型参数: " + spec.key());
                continue;
            }
            Object val = rawCfg.containsKey(spec.key()) ? rawCfg.get(spec.key()) : spec.defaultValue();
            if (spec.required() && isBlankValue(val)) {
                errors.add("缺少必填参数: " + spec.key());
                continue;
            }
            if (val == null) {
                continue;
            }
            switch (spec.type()) {
                case "boolean" -> {
                    if (val instanceof Boolean b) {
                        normalizedCfg.put(spec.key(), b);
                    } else if ("true".equalsIgnoreCase(String.valueOf(val)) || "false".equalsIgnoreCase(String.valueOf(val))) {
                        normalizedCfg.put(spec.key(), Boolean.parseBoolean(String.valueOf(val)));
                    } else {
                        errors.add("参数 " + spec.key() + " 必须为布尔值");
                    }
                }
                case "number" -> {
                    Double num = asDouble(val);
                    if (num == null || num.isNaN() || num.isInfinite()) {
                        errors.add("参数 " + spec.key() + " 必须为有效数值");
                    } else {
                        normalizedCfg.put(spec.key(), num);
                    }
                }
                case "select" -> {
                    String s = String.valueOf(val).trim();
                    if (!spec.options().isEmpty() && !spec.options().contains(s)) {
                        errors.add("参数 " + spec.key() + " 取值不在允许枚举内: " + spec.options());
                    } else {
                        normalizedCfg.put(spec.key(), s);
                    }
                }
                case "tags" -> {
                    if (val instanceof List<?> list) {
                        List<String> cleaned = new ArrayList<>();
                        for (Object item : list) {
                            if (item != null && !String.valueOf(item).isBlank()) {
                                cleaned.add(String.valueOf(item).trim());
                            }
                        }
                        if (spec.required() && cleaned.isEmpty()) {
                            errors.add("参数 " + spec.key() + " 至少包含一个值");
                        } else {
                            normalizedCfg.put(spec.key(), cleaned);
                        }
                    } else {
                        errors.add("参数 " + spec.key() + " 必须为列表");
                    }
                }
                default -> normalizedCfg.put(spec.key(), String.valueOf(val).trim());
            }
        }

        // Cross-field bounds checks
        checkBounds(ruleType, normalizedCfg, errors);

        if (!errors.isEmpty()) {
            return ValidationOutcome.fail(errors);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", name);
        out.put("ruleType", ruleType);
        out.put("ruleLevel", meta.ruleLevel());
        out.put("severity", severity);
        out.put("mostly", mostly);
        out.put("alertThreshold", alertThreshold);
        out.put("alertThresholdUnit", "%");
        out.put("config", normalizedCfg);
        out.put("catalogVersion", CATALOG_VERSION);
        if (draft.get("description") != null) {
            out.put("description", String.valueOf(draft.get("description")).trim());
        }
        if (draft.get("basis") != null) {
            out.put("basis", draft.get("basis"));
        }
        if (draft.get("warnings") != null) {
            out.put("warnings", draft.get("warnings"));
        }
        if (draft.get("suggestionKind") != null) {
            out.put("suggestionKind", draft.get("suggestionKind"));
        }
        return ValidationOutcome.ok(out);
    }

    private void checkBounds(String ruleType, Map<String, Object> cfg, List<String> errors) {
        if ("RANGE".equals(ruleType) || "STAT_MEAN_RANGE".equals(ruleType)
                || "STAT_STDDEV_RANGE".equals(ruleType) || "STAT_QUANTILE_RANGE".equals(ruleType)) {
            Double min = asDouble(cfg.get("min"));
            Double max = asDouble(cfg.get("max"));
            if (min != null && max != null && min > max) {
                errors.add("区间下限 min 不能大于上限 max");
            }
        }
        if ("LENGTH_RANGE".equals(ruleType)) {
            Double minLen = asDouble(cfg.get("minLen"));
            Double maxLen = asDouble(cfg.get("maxLen"));
            if (minLen != null && minLen < 0) errors.add("minLen 不能为负数");
            if (maxLen != null && maxLen < 0) errors.add("maxLen 不能为负数");
            if (minLen != null && maxLen != null && minLen > maxLen) errors.add("minLen 不能大于 maxLen");
        }
        if ("STAT_QUANTILE_RANGE".equals(ruleType)) {
            Double q = asDouble(cfg.get("quantile"));
            if (q != null && (q < 0.0 || q > 1.0)) errors.add("quantile 必须在 [0, 1] 范围内");
        }
        if ("STAT_DISTINCT_RATIO".equals(ruleType)) {
            Double minR = asDouble(cfg.get("minRatio"));
            Double maxR = asDouble(cfg.get("maxRatio"));
            if (minR != null && (minR < 0.0 || minR > 1.0)) errors.add("minRatio 必须在 [0, 1] 范围内");
            if (maxR != null && (maxR < 0.0 || maxR > 1.0)) errors.add("maxRatio 必须在 [0, 1] 范围内");
            if (minR != null && maxR != null && minR > maxR) errors.add("minRatio 不能大于 maxRatio");
        }
        if ("FRESHNESS".equals(ruleType)) {
            Double lag = asDouble(cfg.get("maxLagMinutes"));
            if (lag != null && lag <= 0) errors.add("maxLagMinutes 必须大于 0");
        }
        if ("ROW_COUNT".equals(ruleType)) {
            Double minRows = asDouble(cfg.get("minRows"));
            Double maxRows = asDouble(cfg.get("maxRows"));
            if (minRows != null && minRows < 0) errors.add("minRows 不能为负数");
            if (minRows != null && maxRows != null && minRows > maxRows) errors.add("minRows 不能大于 maxRows");
        }
    }

    private static boolean isBlankValue(Object val) {
        if (val == null) return true;
        if (val instanceof String s) return s.isBlank();
        if (val instanceof List<?> l) return l.isEmpty();
        return false;
    }

    private static Double asDouble(Object val) {
        if (val == null) return null;
        if (val instanceof Number n) return n.doubleValue();
        try {
            String s = String.valueOf(val).trim();
            return s.isEmpty() ? null : Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
