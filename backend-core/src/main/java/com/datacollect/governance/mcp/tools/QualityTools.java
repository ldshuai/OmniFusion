package com.datacollect.governance.mcp.tools;

import com.datacollect.ai.interaction.DraftService;
import com.datacollect.governance.mcp.ToolRegistry;
import com.datacollect.quality.AutoProfilerService;
import com.datacollect.quality.DqAlertDispatcher;
import com.datacollect.quality.QualityService;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * P10：数据质量管理 MCP 工具适配（core slice）。
 */
@Component
public class QualityTools {

    private final ToolRegistry registry;
    private final QualityService qualityService;
    private final DqAlertDispatcher alertDispatcher;
    private final AutoProfilerService autoProfiler;
    private final DraftService draftService;

    public QualityTools(
            ToolRegistry registry,
            QualityService qualityService,
            DqAlertDispatcher alertDispatcher,
            AutoProfilerService autoProfiler,
            DraftService draftService
    ) {
        this.registry = registry;
        this.qualityService = qualityService;
        this.alertDispatcher = alertDispatcher;
        this.autoProfiler = autoProfiler;
        this.draftService = draftService;
    }

    @PostConstruct
    @SuppressWarnings("unchecked")
    public void register() {
        registry.registerHandler("quality_list_models", (ctx, args) ->
                Map.of("items", qualityService.listModels()));

        registry.registerHandler("quality_create_model", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            return Map.of("id", qualityService.createModel(body, ctx.ownerId()));
        });

        registry.registerHandler("quality_list_rules", (ctx, args) ->
                Map.of("items", qualityService.listRules()));

        registry.registerHandler("quality_test_rule", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            return qualityService.testRule(body);
        });

        registry.registerHandler("quality_list_plans", (ctx, args) ->
                Map.of("items", qualityService.listPlans()));

        registry.registerHandler("quality_run_plan", (ctx, args) ->
                qualityService.runPlan(reqLong(args, "id"), "ASSISTANT"));

        registry.registerHandler("quality_list_reports", (ctx, args) ->
                Map.of("items", qualityService.listReports(optLong(args, "planId"), optStr(args, "tableName"))));

        registry.registerHandler("quality_get_report_detail", (ctx, args) ->
                qualityService.getReportDetail(reqLong(args, "id")));

        registry.registerHandler("quality_list_errors", (ctx, args) -> {
            List<Map<String, Object>> items = qualityService.listErrors(
                    optLong(args, "reportId"), optStr(args, "fixStatus"), optStr(args, "tableName"));
            return Map.of("items", items, "count", items.size());
        });

        registry.registerHandler("quality_get_error_row_detail", (ctx, args) ->
                qualityService.getErrorRowDetail(reqLong(args, "id")));

        registry.registerHandler("quality_fix_error", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            return qualityService.fixErrorOnline(
                    reqLong(args, "id"),
                    reqStr(body, "newValue"),
                    optStr(body, "fixComment"),
                    Boolean.TRUE.equals(body.get("forceOverride")),
                    ctx.ownerId()
            );
        });

        registry.registerHandler("quality_recheck_error", (ctx, args) ->
                qualityService.recheckError(reqLong(args, "id")));

        registry.registerHandler("quality_dashboard", (ctx, args) -> {
            Integer days = args.get("days") instanceof Number n ? n.intValue() : null;
            return days == null ? qualityService.dashboard() : qualityService.dashboard(days);
        });

        registry.registerHandler("quality_rule_catalog", (ctx, args) -> {
            var items = qualityService.ruleCatalog();
            return Map.of("items", items, "totalCount", items.size());
        });

        registry.registerHandler("quality_table_summary", (ctx, args) ->
                qualityService.getTableQualitySummary(reqLong(args, "datasourceId"), reqStr(args, "tableName")));

        registry.registerHandler("quality_update_model", (ctx, args) -> {
            long id = reqLong(args, "id");
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            qualityService.updateModel(id, body);
            return Map.of("id", id, "updated", true);
        });

        registry.registerHandler("quality_delete_model", (ctx, args) -> {
            long id = reqLong(args, "id");
            qualityService.deleteModel(id);
            return Map.of("id", id, "deleted", true);
        });

        registry.registerHandler("quality_create_rule", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            return Map.of("id", qualityService.createRule(body, ctx.ownerId()));
        });

        registry.registerHandler("quality_update_rule", (ctx, args) -> {
            long id = reqLong(args, "id");
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            qualityService.updateRule(id, body);
            return Map.of("id", id, "updated", true);
        });

        registry.registerHandler("quality_delete_rule", (ctx, args) -> {
            long id = reqLong(args, "id");
            qualityService.deleteRule(id);
            return Map.of("id", id, "deleted", true);
        });

        registry.registerHandler("quality_create_plan", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            return Map.of("id", qualityService.createPlan(body, ctx.ownerId()));
        });

        registry.registerHandler("quality_update_plan", (ctx, args) -> {
            long id = reqLong(args, "id");
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            qualityService.updatePlan(id, body);
            return Map.of("id", id, "updated", true);
        });

        registry.registerHandler("quality_delete_plan", (ctx, args) -> {
            long id = reqLong(args, "id");
            qualityService.deletePlan(id);
            return Map.of("id", id, "deleted", true);
        });

        registry.registerHandler("quality_batch_fix_errors", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            List<Long> ids = body.get("errorIds") instanceof List<?> l
                    ? l.stream().map(x -> Long.parseLong(String.valueOf(x))).toList() : List.of();
            return qualityService.batchFixErrors(
                    ids, reqStr(body, "newValue"), optStr(body, "fixComment"),
                    Boolean.TRUE.equals(body.get("forceOverride")), ctx.ownerId());
        });

        registry.registerHandler("quality_mark_alert_read", (ctx, args) -> {
            long id = reqLong(args, "id");
            qualityService.markAlertRead(id);
            return Map.of("id", id, "read", true);
        });

        registry.registerHandler("quality_mark_all_alerts_read", (ctx, args) -> {
            qualityService.markAllAlertsRead();
            return Map.of("markedAllRead", true);
        });

        registry.registerHandler("quality_list_alerts", (ctx, args) ->
                Map.of("items", qualityService.listQualityAlerts(optStr(args, "status"))));

        registry.registerHandler("quality_get_alert_detail", (ctx, args) ->
                qualityService.getQualityAlertDetail(reqLong(args, "id")));

        registry.registerHandler("quality_schedule_plan", (ctx, args) -> {
            long id = reqLong(args, "id");
            String type = reqStr(args, "scheduleType");
            String expr = optStr(args, "scheduleExpr");
            boolean enabled = Boolean.TRUE.equals(args.get("enabled"));
            qualityService.schedulePlan(id, type, expr, enabled);
            return Map.of("id", id, "scheduleType", type, "enabled", enabled);
        });

        registry.registerHandler("quality_list_alert_channels", (ctx, args) ->
                Map.of("items", alertDispatcher.listChannels()));

        registry.registerHandler("quality_create_alert_channel", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            return Map.of("id", alertDispatcher.createChannel(body, ctx.ownerId()));
        });

        registry.registerHandler("quality_update_alert_channel", (ctx, args) -> {
            long id = reqLong(args, "id");
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            alertDispatcher.updateChannel(id, body);
            return Map.of("id", id, "updated", true);
        });

        registry.registerHandler("quality_delete_alert_channel", (ctx, args) -> {
            long id = reqLong(args, "id");
            alertDispatcher.deleteChannel(id);
            return Map.of("id", id, "deleted", true);
        });

        registry.registerHandler("quality_test_alert_channel", (ctx, args) ->
                alertDispatcher.testChannel(reqLong(args, "id")));

        registry.registerHandler("quality_analyze_table", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            return autoProfiler.analyzeTable(reqLong(body, "datasourceId"), reqStr(body, "tableName"));
        });

        registry.registerHandler("quality_apply_recommendations", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            return autoProfiler.applyRecommendations(body, ctx.ownerId());
        });
    }

    private static long reqLong(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null) throw new IllegalArgumentException("缺少必填参数: " + key);
        return v instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(v));
    }

    private static Long optLong(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null || String.valueOf(v).isBlank()) return null;
        return v instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(v));
    }

    private static String reqStr(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null || String.valueOf(v).isBlank()) throw new IllegalArgumentException("缺少必填参数: " + key);
        return String.valueOf(v).trim();
    }

    private static String optStr(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null || String.valueOf(v).isBlank()) return null;
        return String.valueOf(v).trim();
    }
}
