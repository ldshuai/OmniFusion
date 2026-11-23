package com.datacollect.automate;

import com.datacollect.common.BusinessException;
import com.datacollect.ontology.OntologyManageService;
import com.datacollect.ontology.OntologyObjectChangedEvent;
import com.datacollect.ontology.OntologyObjectService;
import com.datacollect.scheduler.TaskSchedulerService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@Order(100)
public class AutomateService implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(AutomateService.class);
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([a-zA-Z0-9_.-]+)\\s*\\}\\}");
    private static final ThreadLocal<Integer> CASCADE_DEPTH = ThreadLocal.withInitial(() -> 0);

    private final JdbcTemplate jdbc;
    private final OntologyManageService manageService;
    private final TaskSchedulerService schedulerService;
    private final ObjectMapper objectMapper;

    public AutomateService(JdbcTemplate jdbc, OntologyManageService manageService,
                           TaskSchedulerService schedulerService, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.manageService = manageService;
        this.schedulerService = schedulerService;
        this.objectMapper = objectMapper;
    }

    @Override
    public void run(ApplicationArguments args) {
        seedSampleAutomateRules();
    }

    public void seedSampleAutomateRules() {
        try {
            Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM automate_rule", Integer.class);
            if (cnt != null && cnt > 0) return;

            List<Map<String, Object>> onts = jdbc.queryForList("SELECT id FROM ont_ontology WHERE code = 'trade_kg'");
            if (onts.isEmpty()) return;
            Long ontId = ((Number) onts.get(0).get("id")).longValue();

            List<Map<String, Object>> ots = jdbc.queryForList(
                    "SELECT id FROM ont_object_type WHERE ontology_id = ? AND api_name = 'Order'", ontId);
            List<Map<String, Object>> fns = jdbc.queryForList(
                    "SELECT id FROM ont_function WHERE ontology_id = ? AND code = 'calc_order_risk_score'", ontId);
            if (ots.isEmpty() || fns.isEmpty()) return;

            Long orderTypeId = ((Number) ots.get(0).get("id")).longValue();
            Long riskFnId = ((Number) fns.get(0).get("id")).longValue();

            Long rule1Id = jdbc.queryForObject(
                    "INSERT INTO automate_rule (ontology_id, name, object_type_id, monitor_mode, trigger_type, trigger_cfg, filter_json, listen_fields, function_id, action_params, enabled, created_by) " +
                    "VALUES (?, '大额订单阈值越界实时风控', ?, 'REALTIME', 'THRESHOLD_BREACH', CAST(? AS JSONB), CAST(? AS JSONB), CAST(? AS JSONB), ?, CAST(? AS JSONB), true, 1) RETURNING id",
                    Long.class,
                    ontId, orderTypeId,
                    toJson(Map.of("field", "amount", "op", ">=", "threshold", 10000)),
                    toJson(Map.of("logic", "AND", "conditions", List.of(Map.of("field", "status", "op", "ne", "value", "CANCELLED")))),
                    toJson(List.of("amount", "status")),
                    riskFnId,
                    toJson(Map.of("amount", "{{after.amount}}", "vip_level", "NORMAL", "history_count", 1))
            );

            jdbc.update(
                    "INSERT INTO automate_rule (ontology_id, name, object_type_id, monitor_mode, trigger_type, trigger_cfg, filter_json, listen_fields, function_id, action_params, depends_on_id, enabled, created_by) " +
                    "VALUES (?, '高风险订单级联复核任务', ?, 'REALTIME', 'DEPENDENCY', CAST('{}' AS JSONB), CAST('{}' AS JSONB), CAST('[]' AS JSONB), ?, CAST(? AS JSONB), ?, true, 1)",
                    ontId, orderTypeId,
                    riskFnId,
                    toJson(Map.of("amount", "{{after.amount}}", "vip_level", "GOLD", "history_count", 2)),
                    rule1Id
            );
            log.info("已初始化示例自动化监控规则 2 条 (trade_kg)");
        } catch (Exception e) {
            log.warn("初始化示例自动化规则跳过: {}", e.getMessage());
        }
    }

    public List<Map<String, Object>> listRules(Long ontologyId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT r.*, ot.display_name AS object_type_name, ot.api_name AS object_type_api, " +
                "a.name AS action_name, f.name AS function_name, dep.name AS depends_on_name " +
                "FROM automate_rule r " +
                "LEFT JOIN ont_object_type ot ON r.object_type_id = ot.id " +
                "LEFT JOIN ont_action_type a ON r.action_type_id = a.id " +
                "LEFT JOIN ont_function f ON r.function_id = f.id " +
                "LEFT JOIN automate_rule dep ON r.depends_on_id = dep.id " +
                "WHERE r.ontology_id = ? ORDER BY r.id DESC", ontologyId);
        rows.forEach(this::hydrateRule);
        return rows;
    }

    public Long saveRule(Long ontologyId, Map<String, Object> body, Long userId) {
        Long id = parseLong(body.get("id"));
        String name = reqStr(body, "name");
        Long objectTypeId = parseLong(body.get("objectTypeId"));
        String monitorMode = strOr(body, "monitorMode", "REALTIME").toUpperCase();
        String triggerType = reqStr(body, "triggerType").toUpperCase();
        String triggerCfg = toJson(body.getOrDefault("triggerCfg", Map.of()));
        String filterJson = toJson(body.getOrDefault("filter", Map.of()));
        String listenFields = toJson(body.getOrDefault("listenFields", List.of()));
        Long actionTypeId = parseLong(body.get("actionTypeId"));
        Long functionId = parseLong(body.get("functionId"));
        String actionParams = toJson(body.getOrDefault("actionParams", Map.of()));
        Long dependsOnId = parseLong(body.get("dependsOnId"));
        String scheduleExpr = strOr(body, "scheduleExpr", "");
        boolean enabled = Boolean.parseBoolean(String.valueOf(body.getOrDefault("enabled", true)));

        if (id == null) {
            id = jdbc.queryForObject(
                    "INSERT INTO automate_rule (ontology_id, name, object_type_id, monitor_mode, trigger_type, trigger_cfg, filter_json, listen_fields, action_type_id, function_id, action_params, depends_on_id, schedule_expr, enabled, created_by) " +
                    "VALUES (?, ?, ?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB), CAST(? AS JSONB), ?, ?, CAST(? AS JSONB), ?, ?, ?, ?) RETURNING id",
                    Long.class, ontologyId, name, objectTypeId, monitorMode, triggerType, triggerCfg, filterJson,
                    listenFields, actionTypeId, functionId, actionParams, dependsOnId, scheduleExpr, enabled, userId);
        } else {
            jdbc.update(
                    "UPDATE automate_rule SET name=?, object_type_id=?, monitor_mode=?, trigger_type=?, trigger_cfg=CAST(? AS JSONB), " +
                    "filter_json=CAST(? AS JSONB), listen_fields=CAST(? AS JSONB), action_type_id=?, function_id=?, action_params=CAST(? AS JSONB), " +
                    "depends_on_id=?, schedule_expr=?, enabled=? WHERE id=? AND ontology_id=?",
                    name, objectTypeId, monitorMode, triggerType, triggerCfg, filterJson, listenFields,
                    actionTypeId, functionId, actionParams, dependsOnId, scheduleExpr, enabled, id, ontologyId);
        }

        if ("SCHEDULED".equals(monitorMode)) {
            schedulerService.scheduleAutomateJob(id, scheduleExpr, enabled);
        } else {
            schedulerService.scheduleAutomateJob(id, null, false);
        }
        return id;
    }

    public void toggleRule(Long ruleId, boolean enabled) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT monitor_mode, schedule_expr FROM automate_rule WHERE id = ?", ruleId);
        if (rows.isEmpty()) throw new BusinessException(404, "监控规则不存在: " + ruleId);
        jdbc.update("UPDATE automate_rule SET enabled = ? WHERE id = ?", enabled, ruleId);
        String mode = String.valueOf(rows.get(0).get("monitor_mode"));
        String expr = rows.get(0).get("schedule_expr") == null ? null : rows.get(0).get("schedule_expr").toString();
        if ("SCHEDULED".equalsIgnoreCase(mode)) {
            schedulerService.scheduleAutomateJob(ruleId, expr, enabled);
        }
    }

    public void deleteRule(Long ruleId) {
        schedulerService.scheduleAutomateJob(ruleId, null, false);
        jdbc.update("DELETE FROM automate_rule WHERE id = ?", ruleId);
    }

    public List<Map<String, Object>> listRunLogs(Long ontologyId, Long ruleId) {
        StringBuilder sql = new StringBuilder(
                "SELECT l.*, r.name AS rule_name, r.trigger_type, r.monitor_mode " +
                "FROM automate_run_log l JOIN automate_rule r ON l.rule_id = r.id WHERE r.ontology_id = ? ");
        List<Object> params = new ArrayList<>();
        params.add(ontologyId);
        if (ruleId != null) {
            sql.append(" AND l.rule_id = ? ");
            params.add(ruleId);
        }
        sql.append(" ORDER BY l.executed_at DESC, l.id DESC LIMIT 100");
        List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), params.toArray());
        for (Map<String, Object> row : rows) {
            row.put("before", parseMap(row.get("before_json")));
            row.put("after", parseMap(row.get("after_json")));
        }
        return rows;
    }

    // ==================== 实时事件感知监听 ====================
    @EventListener
    public void onObjectChanged(OntologyObjectChangedEvent event) {
        int depth = CASCADE_DEPTH.get();
        if (depth >= 3) {
            log.warn("自动化级联深度达到上限(3)，跳过进一步触发 pk={}", event.pkValue());
            return;
        }
        try {
            CASCADE_DEPTH.set(depth + 1);
            List<Map<String, Object>> rules = jdbc.queryForList(
                    "SELECT * FROM automate_rule WHERE ontology_id = ? AND object_type_id = ? AND enabled = true AND monitor_mode = 'REALTIME' AND trigger_type <> 'DEPENDENCY'",
                    event.ontologyId(), event.objectTypeId());
            for (Map<String, Object> rule : rules) {
                evaluateAndExecute(rule, event.changeType(), event.pkValue(), event.beforeProps(), event.afterProps(), event.tags());
            }
        } catch (Exception e) {
            log.error("实时监控感知处理异常: {}", e.getMessage());
        } finally {
            CASCADE_DEPTH.set(depth);
        }
    }

    // ==================== 定时扫描模式 ====================
    public Map<String, Object> runScheduledRule(Long ruleId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM automate_rule WHERE id = ?", ruleId);
        if (rows.isEmpty()) throw new BusinessException(404, "监控规则不存在: " + ruleId);
        Map<String, Object> rule = rows.get(0);
        Long ontId = ((Number) rule.get("ontology_id")).longValue();
        Long otId = parseLong(rule.get("object_type_id"));

        int triggered = 0;
        if (otId == null) {
            // 纯时间触发，无对象扫描
            executeRuleAction(rule, "TIME", "SCHEDULED", Map.of(), Map.of());
            triggered = 1;
        } else {
            List<Map<String, Object>> objs = jdbc.queryForList(
                    "SELECT pk_value, props_json, tags_json FROM ont_object_instance WHERE ontology_id = ? AND object_type_id = ? LIMIT 200",
                    ontId, otId);
            for (Map<String, Object> o : objs) {
                String pk = String.valueOf(o.get("pk_value"));
                Map<String, Object> props = parseMap(o.get("props_json"));
                List<String> tags = parseStringList(o.get("tags_json"));
                if (evaluateAndExecute(rule, "SCHEDULED", pk, props, props, tags)) {
                    triggered++;
                }
            }
        }
        return Map.of("ruleId", ruleId, "triggered", triggered);
    }

    // ==================== 手动模拟测试 ====================
    @SuppressWarnings("unchecked")
    public Map<String, Object> simulateRule(Long ruleId, Map<String, Object> body) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM automate_rule WHERE id = ?", ruleId);
        if (rows.isEmpty()) throw new BusinessException(404, "监控规则不存在: " + ruleId);
        Map<String, Object> rule = rows.get(0);

        String changeType = strOr(body, "changeType", "UPDATED").toUpperCase();
        String pk = strOr(body, "pkValue", "SIM-001");
        Map<String, Object> before = body.get("before") instanceof Map<?, ?> m ? castMap(m) : Map.of();
        Map<String, Object> after = body.get("after") instanceof Map<?, ?> m ? castMap(m) : Map.of();
        List<String> tags = body.get("tags") instanceof List<?> l ? l.stream().map(Object::toString).toList() : List.of();

        boolean matched = evaluateAndExecute(rule, changeType, pk, before, after, tags);
        return Map.of("ruleId", ruleId, "matched", matched, "pkValue", pk);
    }

    private boolean evaluateAndExecute(Map<String, Object> rule, String changeType, String pkValue,
                                       Map<String, Object> before, Map<String, Object> after, List<String> tags) {
        String triggerType = String.valueOf(rule.get("trigger_type")).toUpperCase();
        Map<String, Object> cfg = parseMap(rule.get("trigger_cfg"));
        Map<String, Object> filter = parseMap(rule.get("filter_json"));
        List<String> listenFields = parseStringList(rule.get("listen_fields"));

        // 1. 监听属性范围校验（仅针对 UPDATED 事件）
        if ("UPDATED".equals(changeType) && !listenFields.isEmpty()) {
            boolean anyChanged = listenFields.stream().anyMatch(f -> !Objects.equals(before.get(f), after.get(f)));
            if (!anyChanged) return false;
        }

        // 2. 8 类触发条件校验
        boolean hit = switch (triggerType) {
            case "TIME" -> "TIME".equals(changeType) || "SCHEDULED".equals(changeType);
            case "OBJECT_ADDED" -> "CREATED".equals(changeType);
            case "OBJECT_EDITED" -> "UPDATED".equals(changeType);
            case "OBJECT_MODIFIED" -> "CREATED".equals(changeType) || "UPDATED".equals(changeType);
            case "METRIC_CHANGE" -> checkMetricChange(cfg, before, after);
            case "THRESHOLD_BREACH" -> checkThresholdBreach(cfg, after);
            case "IN_OBJECT_SET" -> checkInObjectSet(cfg, pkValue, tags, after);
            case "DEPENDENCY" -> "DEPENDENCY".equals(changeType);
            default -> false;
        };
        if (!hit) return false;

        // 3. 多层嵌套条件过滤
        if (!filter.isEmpty() && !evaluateNestedFilter(filter, after.isEmpty() ? before : after)) {
            return false;
        }

        // 4. 执行自动化动作或函数（透传 before / after）
        executeRuleAction(rule, changeType, pkValue, before, after);
        return true;
    }

    private boolean checkMetricChange(Map<String, Object> cfg, Map<String, Object> before, Map<String, Object> after) {
        String field = String.valueOf(cfg.getOrDefault("field", ""));
        if (field.isBlank()) return false;
        double oldVal = toDouble(before.get(field));
        double newVal = toDouble(after.get(field));
        double diff = Math.abs(newVal - oldVal);
        double minDelta = toDouble(cfg.getOrDefault("minDelta", 0.0001));
        return diff >= minDelta;
    }

    private boolean checkThresholdBreach(Map<String, Object> cfg, Map<String, Object> after) {
        String field = String.valueOf(cfg.getOrDefault("field", ""));
        String op = String.valueOf(cfg.getOrDefault("op", ">=")).toLowerCase();
        Object threshold = cfg.get("threshold");
        if (field.isBlank() || threshold == null) return false;
        return OntologyObjectService.matchesCondition(after.get(field), op, threshold);
    }

    private boolean checkInObjectSet(Map<String, Object> cfg, String pkValue, List<String> tags, Map<String, Object> after) {
        if (cfg.get("pks") instanceof List<?> pks && !pks.isEmpty()) {
            if (pks.stream().anyMatch(p -> Objects.equals(String.valueOf(p), pkValue))) return true;
        }
        if (cfg.get("tag") != null && !cfg.get("tag").toString().isBlank()) {
            if (tags != null && tags.contains(cfg.get("tag").toString())) return true;
        }
        if (cfg.get("filter") instanceof Map<?, ?> subFilter && !subFilter.isEmpty()) {
            return evaluateNestedFilter(castMap(subFilter), after);
        }
        return false;
    }

    private boolean evaluateNestedFilter(Map<String, Object> node, Map<String, Object> props) {
        if (node.containsKey("conditions") && node.get("conditions") instanceof List<?> list) {
            if (list.isEmpty()) return true;
            String logic = String.valueOf(node.getOrDefault("logic", "AND")).toUpperCase();
            if ("OR".equals(logic)) {
                return list.stream().filter(Map.class::isInstance)
                        .anyMatch(c -> evaluateNestedFilter(castMap((Map<?, ?>) c), props));
            } else {
                return list.stream().filter(Map.class::isInstance)
                        .allMatch(c -> evaluateNestedFilter(castMap((Map<?, ?>) c), props));
            }
        }
        if (!node.containsKey("field")) return true;
        String field = String.valueOf(node.get("field"));
        String op = String.valueOf(node.getOrDefault("op", "eq")).toLowerCase();
        return OntologyObjectService.matchesCondition(props.get(field), op, node.get("value"));
    }

    private void executeRuleAction(Map<String, Object> rule, String triggerEvent, String pkValue,
                                   Map<String, Object> before, Map<String, Object> after) {
        Long ruleId = ((Number) rule.get("id")).longValue();
        Long actionTypeId = parseLong(rule.get("action_type_id"));
        Long functionId = parseLong(rule.get("function_id"));
        Map<String, Object> rawParams = parseMap(rule.get("action_params"));

        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("pk", pkValue);
        ctx.put("changeType", triggerEvent);
        ctx.put("before", before == null ? Map.of() : before);
        ctx.put("after", after == null ? Map.of() : after);

        Map<String, Object> resolvedParams = renderParams(rawParams, ctx);
        String status = "SUCCESS";
        String resultText;
        try {
            if (actionTypeId != null) {
                Map<String, Object> res = manageService.executeAction(actionTypeId, resolvedParams);
                resultText = toJson(res);
            } else if (functionId != null) {
                Map<String, Object> res = manageService.executeFunction(functionId, resolvedParams);
                resultText = toJson(res);
            } else {
                resultText = "已感知并记录事件，参数快照: " + toJson(resolvedParams);
            }
        } catch (Exception e) {
            status = "FAILED";
            resultText = e.getMessage();
        }

        jdbc.update(
                "INSERT INTO automate_run_log (rule_id, trigger_event, object_pk, before_json, after_json, status, result_text, executed_at) " +
                "VALUES (?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB), ?, ?, NOW())",
                ruleId, triggerEvent, pkValue, toJson(before == null ? Map.of() : before),
                toJson(after == null ? Map.of() : after), status, resultText);

        // 级联触发依赖当前规则的下游 DEPENDENCY 规则
        if ("SUCCESS".equals(status)) {
            List<Map<String, Object>> deps = jdbc.queryForList(
                    "SELECT * FROM automate_rule WHERE depends_on_id = ? AND enabled = true", ruleId);
            for (Map<String, Object> dep : deps) {
                evaluateAndExecute(dep, "DEPENDENCY", pkValue, before, after, List.of());
            }
        }
    }

    private Map<String, Object> renderParams(Map<String, Object> raw, Map<String, Object> ctx) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            Object v = e.getValue();
            if (v instanceof String s) {
                Matcher full = PLACEHOLDER.matcher(s.trim());
                if (full.matches()) {
                    out.put(e.getKey(), resolvePath(ctx, full.group(1)));
                } else {
                    Matcher m = PLACEHOLDER.matcher(s);
                    StringBuffer sb = new StringBuffer();
                    while (m.find()) {
                        Object val = resolvePath(ctx, m.group(1));
                        m.appendReplacement(sb, Matcher.quoteReplacement(val == null ? "" : val.toString()));
                    }
                    m.appendTail(sb);
                    out.put(e.getKey(), sb.toString());
                }
            } else {
                out.put(e.getKey(), v);
            }
        }
        return out;
    }

    private Object resolvePath(Map<String, Object> ctx, String path) {
        String[] parts = path.split("\\.");
        Object cur = ctx;
        for (String p : parts) {
            if (cur instanceof Map<?, ?> m) cur = m.get(p);
            else return null;
        }
        return cur;
    }

    private void hydrateRule(Map<String, Object> r) {
        r.put("triggerCfg", parseMap(r.get("trigger_cfg")));
        r.put("filter", parseMap(r.get("filter_json")));
        r.put("listenFields", parseStringList(r.get("listen_fields")));
        r.put("actionParams", parseMap(r.get("action_params")));
    }

    private double toDouble(Object o) {
        if (o == null) return 0.0;
        try { return Double.parseDouble(o.toString()); } catch (Exception e) { return 0.0; }
    }

    private Long parseLong(Object o) {
        if (o == null || o.toString().isBlank()) return null;
        return Long.parseLong(o.toString());
    }

    private String reqStr(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (v == null || v.toString().isBlank()) throw new BusinessException("缺少必填字段: " + k);
        return v.toString().trim();
    }

    private String strOr(Map<String, Object> m, String k, String def) {
        Object v = m.get(k);
        return (v == null || v.toString().isBlank()) ? def : v.toString().trim();
    }

    private String toJson(Object o) {
        try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "{}"; }
    }

    private Map<String, Object> parseMap(Object o) {
        if (o == null) return new LinkedHashMap<>();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return new LinkedHashMap<>(); }
    }

    private List<String> parseStringList(Object o) {
        if (o == null) return List.of();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); }
    }

    private Map<String, Object> castMap(Map<?, ?> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }
}
