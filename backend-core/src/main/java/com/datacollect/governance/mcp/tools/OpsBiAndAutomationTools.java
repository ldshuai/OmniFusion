package com.datacollect.governance.mcp.tools;

import com.datacollect.ai.OpsDiagnosisService;
import com.datacollect.ai.interaction.DraftService;
import com.datacollect.automate.AutomateService;
import com.datacollect.bi.BiService;
import com.datacollect.governance.mcp.ToolRegistry;
import com.datacollect.message.MessageService;
import com.datacollect.scheduler.TaskReadService;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * P12（运维/消息）与 P13（BI/自动化）MCP 工具适配。
 */
@Component
public class OpsBiAndAutomationTools {

    private final ToolRegistry registry;
    private final MessageService messageService;
    private final TaskReadService taskReadService;
    private final OpsDiagnosisService opsDiagnosisService;
    private final AutomateService automateService;
    private final BiService biService;
    private final DraftService draftService;

    public OpsBiAndAutomationTools(
            ToolRegistry registry,
            MessageService messageService,
            TaskReadService taskReadService,
            OpsDiagnosisService opsDiagnosisService,
            AutomateService automateService,
            BiService biService,
            DraftService draftService
    ) {
        this.registry = registry;
        this.messageService = messageService;
        this.taskReadService = taskReadService;
        this.opsDiagnosisService = opsDiagnosisService;
        this.automateService = automateService;
        this.biService = biService;
        this.draftService = draftService;
    }

    @PostConstruct
    @SuppressWarnings("unchecked")
    public void register() {
        // ---- P12 消息与运维 ----
        registry.registerHandler("message_list", (ctx, args) -> {
            String category = optStr(args, "category");
            List<Map<String, Object>> items = messageService.listByUser(ctx.ownerId(), category);
            long unread = messageService.unreadCount(ctx.ownerId());
            return Map.of("items", items, "unreadCount", unread);
        });
        registry.registerHandler("message_mark_read", (ctx, args) -> {
            long msgId = reqLong(args, "id");
            messageService.markRead(ctx.ownerId(), msgId);
            return Map.of("id", msgId, "read", true);
        });
        registry.registerHandler("message_mark_all_read", (ctx, args) -> {
            messageService.markRead(ctx.ownerId(), null);
            return Map.of("markedAllRead", true);
        });
        registry.registerHandler("ops_list_instances", (ctx, args) -> {
            String type = optStr(args, "taskType");
            Long taskId = optLong(args, "taskId");
            List<Map<String, Object>> items = taskReadService.listInstances(null, type, taskId, 50);
            return Map.of("items", items, "count", items.size());
        });
        registry.registerHandler("ops_node_logs", (ctx, args) -> {
            long instanceId = reqLong(args, "id");
            List<Map<String, Object>> logs = taskReadService.getNodeLogs(instanceId);
            return Map.of("instanceId", instanceId, "logs", logs);
        });
        registry.registerHandler("ops_failure_summary", (ctx, args) ->
                {
                    try {
                        return opsDiagnosisService.failureSummary(optStr(args, "from"), optStr(args, "to"),
                                optStr(args, "taskType"), null, 1, 20);
                    } catch (IllegalArgumentException e) {
                        throw new com.datacollect.common.BusinessException(400, e.getMessage());
                    }
                });
        registry.registerHandler("ops_diagnose", (ctx, args) ->
                opsDiagnosisService.diagnoseInstance(reqLong(args, "instanceId")));

        // ---- P13 自动化规则 ----
        registry.registerHandler("automation_list_rules", (ctx, args) ->
                Map.of("items", automateService.listRules(reqLong(args, "workspaceId"))));
        registry.registerHandler("automation_save_rule", (ctx, args) -> {
            long wsId = reqLong(args, "workspaceId");
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            Long id = automateService.saveRule(wsId, body, ctx.ownerId());
            return Map.of("id", id);
        });
        registry.registerHandler("automation_toggle_rule", (ctx, args) -> {
            long id = reqLong(args, "id");
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            boolean enabled = Boolean.TRUE.equals(body.get("enabled"));
            automateService.toggleRule(id, enabled);
            return Map.of("id", id, "enabled", enabled);
        });
        registry.registerHandler("automation_delete_rule", (ctx, args) -> {
            long id = reqLong(args, "id");
            automateService.deleteRule(id);
            return Map.of("id", id, "deleted", true);
        });
        registry.registerHandler("automation_run_scheduled", (ctx, args) ->
                automateService.runScheduledRule(reqLong(args, "id")));
        registry.registerHandler("automation_simulate", (ctx, args) -> {
            long id = reqLong(args, "id");
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            return automateService.simulateRule(id, body);
        });
        registry.registerHandler("automation_list_logs", (ctx, args) ->
                Map.of("items", automateService.listRunLogs(reqLong(args, "workspaceId"), optLong(args, "ruleId"))));

        // ---- P13 BI 分析 ----
        registry.registerHandler("bi_list_folders", (ctx, args) -> Map.of("items", biService.listFolders()));
        registry.registerHandler("bi_create_folder", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            return Map.of("id", biService.createFolder(reqStr(body, "name"), optLong(body, "parentId")));
        });
        registry.registerHandler("bi_delete_folder", (ctx, args) -> {
            long id = reqLong(args, "id");
            biService.deleteFolder(id);
            return Map.of("id", id, "deleted", true);
        });
        registry.registerHandler("bi_list_datasets", (ctx, args) ->
                Map.of("items", biService.listDatasets(optLong(args, "folderId"))));
        registry.registerHandler("bi_save_dataset", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            return Map.of("id", biService.saveDataset(body, ctx.ownerId()));
        });
        registry.registerHandler("bi_rename_dataset", (ctx, args) -> {
            long id = reqLong(args, "id");
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            biService.renameDataset(id, reqStr(body, "name"));
            return Map.of("id", id, "renamed", true);
        });
        registry.registerHandler("bi_move_dataset", (ctx, args) -> {
            long id = reqLong(args, "id");
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            biService.moveDataset(id, optLong(body, "folderId"));
            return Map.of("id", id, "moved", true);
        });
        registry.registerHandler("bi_copy_dataset", (ctx, args) ->
                Map.of("id", biService.copyDataset(reqLong(args, "id"), ctx.ownerId())));
        registry.registerHandler("bi_delete_dataset", (ctx, args) -> {
            long id = reqLong(args, "id");
            biService.deleteDataset(id);
            return Map.of("id", id, "deleted", true);
        });
        registry.registerHandler("bi_preview_dataset", (ctx, args) -> {
            long id = reqLong(args, "id");
            int limit = args.get("limit") instanceof Number n ? n.intValue() : 50;
            return biService.previewDataset(id, limit);
        });
        registry.registerHandler("bi_query_widget", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            Map<String, Object> spec = body.get("spec") instanceof Map<?, ?> m ? (Map<String, Object>) m : body;
            return biService.queryWidgetData(spec);
        });
        registry.registerHandler("bi_list_dashboards", (ctx, args) -> Map.of("items", biService.listDashboards()));
        registry.registerHandler("bi_save_dashboard", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            return Map.of("id", biService.saveDashboard(body, ctx.ownerId()));
        });
        registry.registerHandler("bi_delete_dashboard", (ctx, args) -> {
            long id = reqLong(args, "id");
            biService.deleteDashboard(id);
            return Map.of("id", id, "deleted", true);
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
