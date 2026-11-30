package com.datacollect.form;

import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class FormSchemaValidator {
    private static final Pattern LOGIC_EXPR = Pattern.compile("^([a-zA-Z0-9_]+)\\s*(>=|<=|>|<|==|!=)\\s*([a-zA-Z0-9_.-]+)$");

    @SuppressWarnings("unchecked")
    public List<String> validate(Map<String, Object> schema, Map<String, Object> data) {
        List<String> errors = new ArrayList<>();
        if (schema == null) return errors;
        List<Map<String, Object>> fields = (List<Map<String, Object>>) schema.getOrDefault("fields", List.of());

        for (Map<String, Object> f : fields) {
            String key = str(f.get("key"));
            String label = str(f.get("label"), key);
            String widget = str(f.get("widget"), "INPUT").toUpperCase();
            boolean required = Boolean.TRUE.equals(f.get("required"));
            Object val = data != null ? data.get(key) : null;
            boolean empty = val == null
                    || (val instanceof Collection<?> col && col.isEmpty())
                    || (!(val instanceof Collection<?>) && val.toString().isBlank());

            if (required && empty) {
                errors.add("[" + label + "] 为必填项，不能为空");
                continue;
            }
            if (empty) continue;

            String sVal = val.toString().trim();
            // 格式校验
            if ("NUMBER".equals(widget)) {
                try {
                    double num = Double.parseDouble(sVal);
                    if (f.get("min") != null && num < Double.parseDouble(f.get("min").toString())) {
                        errors.add("[" + label + "] 数值 " + num + " 小于最小值 " + f.get("min"));
                    }
                    if (f.get("max") != null && num > Double.parseDouble(f.get("max").toString())) {
                        errors.add("[" + label + "] 数值 " + num + " 超过最大值 " + f.get("max"));
                    }
                } catch (NumberFormatException e) {
                    errors.add("[" + label + "] 必须为合法数字格式");
                }
            } else if ("DATE".equals(widget)) {
                try {
                    LocalDate.parse(sVal.length() >= 10 ? sVal.substring(0, 10) : sVal);
                } catch (Exception e) {
                    errors.add("[" + label + "] 必须为合法日期格式 (YYYY-MM-DD)");
                }
            } else if ("GEO_POINT".equals(widget)) {
                if (!sVal.matches("^-?\\d+(\\.\\d+)?\\s*,\\s*-?\\d+(\\.\\d+)?$")) {
                    errors.add("[" + label + "] 经纬度格式应为 '经度,纬度'");
                }
            }

            if (f.get("pattern") != null && !f.get("pattern").toString().isBlank()) {
                if (!Pattern.matches(f.get("pattern").toString(), sVal)) {
                    errors.add("[" + label + "] 不符合正则格式要求");
                }
            }
        }

        // 跨字段逻辑校验
        List<Map<String, Object>> logicRules = (List<Map<String, Object>>) schema.getOrDefault("logicRules", List.of());
        for (Map<String, Object> rule : logicRules) {
            String expr = str(rule.get("expr"));
            String msg = str(rule.get("message"), "逻辑校验未通过: " + expr);
            if (!evaluateLogicRule(expr, data)) {
                errors.add(msg);
            }
        }
        return errors;
    }

    private boolean evaluateLogicRule(String expr, Map<String, Object> data) {
        if (expr.isBlank() || data == null) return true;
        Matcher m = LOGIC_EXPR.matcher(expr.trim());
        if (!m.matches()) return true;
        String leftKey = m.group(1);
        String op = m.group(2);
        String rightToken = m.group(3);

        Object lv = data.get(leftKey);
        Object rv = data.containsKey(rightToken) ? data.get(rightToken) : rightToken;
        if (lv == null || rv == null || lv.toString().isBlank() || rv.toString().isBlank()) return true;

        int cmp = compareValues(lv.toString().trim(), rv.toString().trim());
        return switch (op) {
            case ">=" -> cmp >= 0;
            case "<=" -> cmp <= 0;
            case ">" -> cmp > 0;
            case "<" -> cmp < 0;
            case "==" -> cmp == 0;
            case "!=" -> cmp != 0;
            default -> true;
        };
    }

    private int compareValues(String a, String b) {
        try {
            return Double.compare(Double.parseDouble(a), Double.parseDouble(b));
        } catch (NumberFormatException ignored) {
            return a.compareTo(b);
        }
    }

    private String str(Object o) { return o == null ? "" : o.toString().trim(); }
    private String str(Object o, String def) { String s = str(o); return s.isEmpty() ? def : s; }
}
