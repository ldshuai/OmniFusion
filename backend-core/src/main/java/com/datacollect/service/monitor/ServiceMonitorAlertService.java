package com.datacollect.service.monitor;

import com.datacollect.common.BusinessException;
import com.datacollect.message.MessageService;
import com.datacollect.quality.DqAlertDispatcher;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.quartz.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 数据服务多维可观测监控、审计日志检索与多通道告警服务（直接复用质量模块 DqAlertDispatcher）
 */
@Service
@Order(75)
public class ServiceMonitorAlertService implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(ServiceMonitorAlertService.class);

    private final JdbcTemplate jdbc;
    private final Scheduler scheduler;
    private final MessageService messageService;
    private final DqAlertDispatcher alertDispatcher;
    private final ObjectMapper objectMapper;

    public ServiceMonitorAlertService(
            JdbcTemplate jdbc,
            Scheduler scheduler,
            MessageService messageService,
            DqAlertDispatcher alertDispatcher,
            ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.scheduler = scheduler;
        this.messageService = messageService;
        this.alertDispatcher = alertDispatcher;
        this.objectMapper = objectMapper;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            JobKey key = JobKey.jobKey("service_alert_巡检", "SERVICE_MONITOR");
            if (!scheduler.checkExists(key)) {
                JobDetail job = JobBuilder.newJob(ServiceAlertCheckJob.class).withIdentity(key).build();
                Trigger trigger = TriggerBuilder.newTrigger()
                        .withIdentity("service_alert_trig", "SERVICE_MONITOR")
                        .withSchedule(SimpleScheduleBuilder.repeatMinutelyForever(1))
                        .build();
                scheduler.scheduleJob(job, trigger);
            }
        } catch (Exception e) {
            log.warn("注册数据服务告警巡检任务跳过: {}", e.getMessage());
        }
    }

    // ==================== 1. ECharts 四图多维监控概览 ====================
    public Map<String, Object> getMonitorOverview(int hours, Long serviceId, Long appId, String excludeServiceCode) {
        int safeHours = Math.min(Math.max(hours, 1), 720);
        Timestamp since = Timestamp.from(Instant.now().minus(safeHours, ChronoUnit.HOURS));

        StringBuilder filter = new StringBuilder(" WHERE l.called_at >= ? ");
        List<Object> args = new ArrayList<>();
        args.add(since);
        if (serviceId != null) {
            filter.append(" AND l.service_id = ? ");
            args.add(serviceId);
        }
        if (appId != null) {
            filter.append(" AND l.app_id = ? ");
            args.add(appId);
        }

        List<Object> categoryArgs = new ArrayList<>(args);
        if (excludeServiceCode != null) {
            filter.append(" AND l.service_code IS DISTINCT FROM ? ");
            args.add(excludeServiceCode);
            categoryArgs.add(excludeServiceCode);
        }

        Long apiCount = jdbc.queryForObject("SELECT COUNT(*) FROM data_service_api WHERE enabled = TRUE", Long.class);
        Long activeProducts = jdbc.queryForObject("SELECT COUNT(*) FROM data_product WHERE published = TRUE", Long.class);

        Map<String, Object> kpi = jdbc.queryForMap(
                "SELECT COUNT(*) AS total_calls, " +
                "SUM(CASE WHEN l.status_code = 200 THEN 1 ELSE 0 END) AS ok_calls, " +
                "SUM(CASE WHEN l.cache_hit = TRUE THEN 1 ELSE 0 END) AS cache_hits, " +
                "ROUND(COALESCE(AVG(l.latency_ms), 0)::numeric, 1) AS avg_latency, " +
                "ROUND(COALESCE(PERCENTILE_CONT(0.95) WITHIN GROUP (ORDER BY l.latency_ms), 0)::numeric, 1) AS p95_latency, " +
                "ROUND(COALESCE(PERCENTILE_CONT(0.99) WITHIN GROUP (ORDER BY l.latency_ms), 0)::numeric, 1) AS p99_latency " +
                "FROM data_service_call_log l" + filter, args.toArray());

        long totalCalls = ((Number) kpi.getOrDefault("total_calls", 0)).longValue();
        long okCalls = kpi.get("ok_calls") instanceof Number n ? n.longValue() : 0L;
        long cacheHits = kpi.get("cache_hits") instanceof Number n ? n.longValue() : 0L;
        double successRate = totalCalls == 0 ? 100.0 : Math.round(okCalls * 1000.0 / totalCalls) / 10.0;
        double cacheHitRate = totalCalls == 0 ? 0.0 : Math.round(cacheHits * 1000.0 / totalCalls) / 10.0;

        String bucketExpr = safeHours <= 48
                ? "TO_CHAR(DATE_TRUNC('hour', l.called_at), 'MM-DD HH24:00')"
                : "TO_CHAR(DATE_TRUNC('day', l.called_at), 'YYYY-MM-DD')";
        List<Map<String, Object>> trend = jdbc.queryForList(
                "SELECT " + bucketExpr + " AS bucket, COUNT(*) AS total, " +
                "SUM(CASE WHEN l.status_code <> 200 THEN 1 ELSE 0 END) AS errors, " +
                "ROUND(COALESCE(AVG(l.latency_ms), 0)::numeric, 1) AS avg_latency " +
                "FROM data_service_call_log l" + filter + " GROUP BY 1 ORDER BY 1 ASC", args.toArray());

        List<Map<String, Object>> statusDist = jdbc.queryForList(
                "SELECT COALESCE(l.status_code, 200) AS status_code, COUNT(*) AS cnt " +
                "FROM data_service_call_log l" + filter + " GROUP BY 1 ORDER BY cnt DESC", args.toArray());

        List<Map<String, Object>> topApis = jdbc.queryForList(
                "SELECT l.service_code, COALESCE(s.name, l.service_code) AS name, COUNT(*) AS call_count, " +
                "SUM(CASE WHEN l.status_code <> 200 THEN 1 ELSE 0 END) AS error_count, " +
                "ROUND(COALESCE(AVG(l.latency_ms), 0)::numeric, 1) AS avg_latency, " +
                "ROUND(COALESCE(PERCENTILE_CONT(0.95) WITHIN GROUP (ORDER BY l.latency_ms), 0)::numeric, 1) AS p95_latency " +
                "FROM data_service_call_log l LEFT JOIN data_service_api s ON l.service_id = s.id" + filter +
                " GROUP BY l.service_code, s.name ORDER BY call_count DESC LIMIT 10", args.toArray());

        List<Map<String, Object>> slowApis = jdbc.queryForList(
                "SELECT l.service_code, COALESCE(s.name, l.service_code) AS name, COUNT(*) AS call_count, " +
                "ROUND(COALESCE(PERCENTILE_CONT(0.95) WITHIN GROUP (ORDER BY l.latency_ms), 0)::numeric, 1) AS p95_latency " +
                "FROM data_service_call_log l LEFT JOIN data_service_api s ON l.service_id = s.id" + filter +
                " GROUP BY l.service_code, s.name ORDER BY p95_latency DESC LIMIT 10", args.toArray());

        List<Map<String, Object>> appUsage = jdbc.queryForList(
                "SELECT COALESCE(a.name, l.caller_key, 'anonymous') AS app_name, COUNT(*) AS call_count, " +
                "SUM(CASE WHEN l.status_code <> 200 THEN 1 ELSE 0 END) AS error_count " +
                "FROM data_service_call_log l LEFT JOIN data_service_app a ON l.app_id = a.id" + filter +
                " GROUP BY 1 ORDER BY call_count DESC LIMIT 10", args.toArray());

        List<Map<String, Object>> byCategory = jdbc.queryForList(
                "SELECT COALESCE(NULLIF(TRIM(s.category), ''), '通用服务') AS category, " +
                "COUNT(DISTINCT s.id) AS api_count, " +
                "COUNT(l.id) AS call_count, " +
                "SUM(CASE WHEN l.id IS NOT NULL AND l.status_code <> 200 THEN 1 ELSE 0 END) AS error_count " +
                "FROM data_service_api s " +
                "LEFT JOIN data_service_call_log l ON l.service_id = s.id AND l.called_at >= ?" +
                (serviceId != null ? " AND l.service_id = ?" : "") +
                (appId != null ? " AND l.app_id = ?" : "") +
                (excludeServiceCode != null ? " WHERE s.service_code <> ?" : "") +
                " GROUP BY 1 ORDER BY call_count DESC, api_count DESC",
                categoryArgs.toArray());

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("apiCount", apiCount != null ? apiCount : 0);
        summary.put("activeProducts", activeProducts != null ? activeProducts : 0);
        summary.put("totalCalls", totalCalls);
        summary.put("successRate", successRate);
        summary.put("cacheHitRate", cacheHitRate);
        summary.put("avgLatencyMs", kpi.get("avg_latency"));
        summary.put("p95LatencyMs", kpi.get("p95_latency"));
        summary.put("p99LatencyMs", kpi.get("p99_latency"));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("summary", summary);
        result.put("trend", trend);
        result.put("statusDist", statusDist);
        result.put("byCategory", byCategory);
        result.put("topApis", topApis);
        result.put("slowApis", slowApis);
        result.put("appUsage", appUsage);
        return result;
    }

    // ==================== 2. 调用审计日志检索与导出 ====================
    public Map<String, Object> searchCallLogs(String serviceCode, Integer statusCode, String clientIp,
                                              Integer minLatencyMs, int hours, int page, int pageSize, String excludeServiceCode) {
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(pageSize, 1), 200);
        Timestamp since = Timestamp.from(Instant.now().minus(Math.min(Math.max(hours, 1), 720), ChronoUnit.HOURS));

        StringBuilder where = new StringBuilder(" WHERE called_at >= ? ");
        List<Object> args = new ArrayList<>();
        args.add(since);
        if (excludeServiceCode != null) {
            where.append(" AND service_code IS DISTINCT FROM ? ");
            args.add(excludeServiceCode);
        }
        if (serviceCode != null && !serviceCode.isBlank()) {
            where.append(" AND service_code LIKE ? ");
            args.add("%" + serviceCode.trim() + "%");
        }
        if (statusCode != null) {
            where.append(" AND status_code = ? ");
            args.add(statusCode);
        }
        if (clientIp != null && !clientIp.isBlank()) {
            where.append(" AND client_ip LIKE ? ");
            args.add("%" + clientIp.trim() + "%");
        }
        if (minLatencyMs != null && minLatencyMs > 0) {
            where.append(" AND latency_ms >= ? ");
            args.add(minLatencyMs);
        }

        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM data_service_call_log" + where, Long.class, args.toArray());
        List<Object> dataArgs = new ArrayList<>(args);
        dataArgs.add(safeSize);
        dataArgs.add((safePage - 1) * safeSize);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM data_service_call_log" + where + " ORDER BY called_at DESC LIMIT ? OFFSET ?",
                dataArgs.toArray());
        return Map.of("total", total != null ? total : 0L, "page", safePage, "pageSize", safeSize, "records", rows);
    }

    @SuppressWarnings("unchecked")
    public byte[] exportCallLogsCsv(String serviceCode, Integer statusCode, String clientIp, Integer minLatencyMs, int hours, String excludeServiceCode) {
        Map<String, Object> res = searchCallLogs(serviceCode, statusCode, clientIp, minLatencyMs, hours, 1, 2000, excludeServiceCode);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) res.getOrDefault("records", List.of());
        List<String> cols = List.of("id", "service_code", "caller_key", "client_ip", "http_method", "status_code", "latency_ms", "row_count", "cache_hit", "error_code", "error_message", "called_at");
        StringBuilder sb = new StringBuilder("\uFEFF");
        sb.append(String.join(",", cols)).append("\n");
        for (Map<String, Object> r : rows) {
            sb.append(cols.stream().map(c -> {
                Object v = r.get(c);
                String s = v == null ? "" : v.toString().replace("\"", "\"\"");
                return (s.contains(",") || s.contains("\n")) ? "\"" + s + "\"" : s;
            }).collect(Collectors.joining(","))).append("\n");
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    // ==================== 3. 告警规则管理与定时巡检 ====================
    public List<Map<String, Object>> listAlertRules() {
        return jdbc.queryForList(
                "SELECT r.*, s.service_code, s.name AS service_name FROM data_service_alert_rule r " +
                "LEFT JOIN data_service_api s ON r.service_id = s.id ORDER BY r.id DESC");
    }

    public Long createAlertRule(Map<String, Object> body, Long userId) {
        String name = String.valueOf(body.getOrDefault("name", "")).trim();
        if (name.isBlank()) throw new BusinessException("告警规则名称不能为空");
        Long svcId = body.get("serviceId") != null && !body.get("serviceId").toString().isBlank()
                ? Long.parseLong(body.get("serviceId").toString()) : null;
        String metricType = String.valueOf(body.getOrDefault("metricType", "ERROR_RATE")).toUpperCase(Locale.ROOT);
        double threshold = Double.parseDouble(body.getOrDefault("thresholdVal", 10.0).toString());
        int windowMin = body.get("windowMinutes") instanceof Number n ? n.intValue() : 5;
        int minCalls = body.get("minCalls") instanceof Number n ? n.intValue() : 10;
        int cooldown = body.get("cooldownMinutes") instanceof Number n ? n.intValue() : 15;
        boolean enabled = !Boolean.FALSE.equals(body.get("enabled"));

        return jdbc.queryForObject(
                "INSERT INTO data_service_alert_rule (name, service_id, metric_type, threshold_val, window_minutes, min_calls, alert_channel_ids, cooldown_minutes, enabled, created_by) " +
                "VALUES (?, ?, ?, ?, ?, ?, CAST(? AS JSONB), ?, ?, ?) RETURNING id",
                Long.class, name, svcId, metricType, threshold, windowMin, minCalls,
                toJson(body.getOrDefault("alertChannelIds", List.of())), cooldown, enabled, userId);
    }

    public void deleteAlertRule(Long id) {
        jdbc.update("DELETE FROM data_service_alert_rule WHERE id = ?", id);
    }

    public void evaluateAllRules() {
        List<Map<String, Object>> rules = jdbc.queryForList("SELECT * FROM data_service_alert_rule WHERE enabled = TRUE");
        for (Map<String, Object> rule : rules) {
            try {
                evaluateSingleRule(rule);
            } catch (Exception e) {
                log.warn("数据服务告警规则 [id={}] 评估异常: {}", rule.get("id"), e.getMessage());
            }
        }
    }

    private void evaluateSingleRule(Map<String, Object> rule) {
        Long ruleId = ((Number) rule.get("id")).longValue();
        int cooldownMin = ((Number) rule.getOrDefault("cooldown_minutes", 15)).intValue();
        if (rule.get("last_fired_at") instanceof Timestamp lastFired
                && lastFired.toInstant().isAfter(Instant.now().minus(cooldownMin, ChronoUnit.MINUTES))) {
            return;
        }

        String metricType = String.valueOf(rule.get("metric_type")).toUpperCase(Locale.ROOT);
        double threshold = ((Number) rule.get("threshold_val")).doubleValue();
        int windowMin = ((Number) rule.getOrDefault("window_minutes", 5)).intValue();
        int minCalls = ((Number) rule.getOrDefault("min_calls", 10)).intValue();
        Long svcId = rule.get("service_id") != null ? ((Number) rule.get("service_id")).longValue() : null;

        boolean triggered = false;
        String detail = "";

        if ("QUOTA_PCT".equals(metricType)) {
            List<Map<String, Object>> usages = jdbc.queryForList(
                    "SELECT u.app_id, a.name AS app_name, u.service_id, u.call_count, g.daily_quota " +
                    "FROM data_service_quota_usage u " +
                    "JOIN data_app_api_grant g ON u.app_id = g.app_id AND u.service_id = g.service_id " +
                    "JOIN data_service_app a ON u.app_id = a.id " +
                    "WHERE u.usage_date = ? AND g.daily_quota > 0", LocalDate.now());
            for (Map<String, Object> u : usages) {
                double pct = ((Number) u.get("call_count")).doubleValue() * 100.0 / ((Number) u.get("daily_quota")).doubleValue();
                if (pct >= threshold) {
                    triggered = true;
                    detail = String.format("应用「%s」今日配额使用率已达 %.1f%%（阈值 %.1f%%）", u.get("app_name"), pct, threshold);
                    break;
                }
            }
        } else {
            Timestamp since = Timestamp.from(Instant.now().minus(windowMin, ChronoUnit.MINUTES));
            String sql = "SELECT COUNT(*) AS cnt, " +
                    "SUM(CASE WHEN status_code <> 200 THEN 1 ELSE 0 END) AS err_cnt, " +
                    "COALESCE(PERCENTILE_CONT(0.95) WITHIN GROUP (ORDER BY latency_ms), 0) AS p95 " +
                    "FROM data_service_call_log WHERE called_at >= ?" + (svcId != null ? " AND service_id = ?" : "");
            Map<String, Object> stats = svcId != null
                    ? jdbc.queryForMap(sql, since, svcId)
                    : jdbc.queryForMap(sql, since);
            long cnt = ((Number) stats.getOrDefault("cnt", 0)).longValue();
            if (cnt < minCalls) return;

            if ("ERROR_RATE".equals(metricType)) {
                long err = stats.get("err_cnt") instanceof Number n ? n.longValue() : 0L;
                double errRate = err * 100.0 / cnt;
                if (errRate >= threshold) {
                    triggered = true;
                    detail = String.format("近 %d 分钟共调用 %d 次，错误率 %.1f%% >= 阈值 %.1f%%", windowMin, cnt, errRate, threshold);
                }
            } else if ("P95_LATENCY".equals(metricType)) {
                double p95 = ((Number) stats.getOrDefault("p95", 0)).doubleValue();
                if (p95 >= threshold) {
                    triggered = true;
                    detail = String.format("近 %d 分钟 P95 响应耗时 %.1f ms >= 阈值 %.1f ms", windowMin, p95, threshold);
                }
            }
        }

        if (triggered) {
            jdbc.update("UPDATE data_service_alert_rule SET last_fired_at = NOW() WHERE id = ?", ruleId);
            String title = "数据服务告警：" + rule.get("name");
            try {
                messageService.send(1L, "SERVICE", "ERROR", title, detail, "SERVICE_ALERT", ruleId);
            } catch (Exception ignored) {}
            List<Long> chIds = parseLongList(rule.get("alert_channel_ids"));
            if (!chIds.isEmpty()) {
                alertDispatcher.dispatchAlerts(chIds, title, detail, Map.of("ruleId", ruleId, "metricType", metricType));
            }
        }
    }

    private List<Long> parseLongList(Object o) {
        if (o == null) return List.of();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); }
    }

    private String toJson(Object o) {
        try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "[]"; }
    }
}
