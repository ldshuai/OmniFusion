package com.datacollect.governance.mcp.tools;

import com.datacollect.ai.interaction.DraftService;
import com.datacollect.form.FormService;
import com.datacollect.governance.mcp.ToolRegistry;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * P09：数据填报采集 MCP 工具适配（全量对齐 payloadRef 契约）。
 */
@Component
public class FormTools {

    private final ToolRegistry registry;
    private final FormService formService;
    private final DraftService draftService;

    public FormTools(ToolRegistry registry, FormService formService, DraftService draftService) {
        this.registry = registry;
        this.formService = formService;
        this.draftService = draftService;
    }

    @PostConstruct
    @SuppressWarnings("unchecked")
    public void register() {
        registry.registerHandler("form_list_templates", (ctx, args) -> {
            List<Map<String, Object>> items = formService.listTemplates();
            return Map.of("items", items, "count", items.size());
        });

        registry.registerHandler("form_get_template", (ctx, args) ->
                formService.getTemplate(reqLong(args, "id")));

        registry.registerHandler("form_create_template", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            String name = reqStr(body, "name");
            String mode = optStr(body, "mode");
            Long dsId = optLong(body, "datasourceId");
            String targetTable = optStr(body, "targetTable");
            Map<String, Object> schema = body.get("schema") instanceof Map<?, ?> m
                    ? (Map<String, Object>) m : Map.of();
            Long id = formService.createTemplate(name, mode == null ? "ONLINE" : mode, dsId, targetTable, schema, ctx.ownerId());
            return Map.of("id", id, "name", name);
        });

        registry.registerHandler("form_from_datasource", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            return formService.generateSchemaFromDatasource(reqLong(body, "datasourceId"), reqStr(body, "tableName"));
        });

        registry.registerHandler("form_list_tasks", (ctx, args) -> {
            List<Map<String, Object>> items = formService.listTasks();
            return Map.of("items", items, "count", items.size());
        });

        registry.registerHandler("form_list_submissions", (ctx, args) -> {
            List<Map<String, Object>> items = formService.listSubmissions(optLong(args, "taskId"), optStr(args, "auditStatus"));
            return Map.of("items", items, "count", items.size());
        });

        registry.registerHandler("form_get_submission", (ctx, args) ->
                formService.getSubmissionDetail(reqLong(args, "id")));

        registry.registerHandler("form_import_jobs", (ctx, args) ->
                Map.of("items", formService.listImportJobs(optLong(args, "taskId"))));

        registry.registerHandler("form_update_template", (ctx, args) -> {
            long id = reqLong(args, "id");
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            String name = reqStr(body, "name");
            String mode = optStr(body, "mode");
            Long dsId = optLong(body, "datasourceId");
            String targetTable = optStr(body, "targetTable");
            Map<String, Object> schema = body.get("schema") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            formService.updateTemplate(id, name, mode == null ? "ONLINE" : mode, dsId, targetTable, schema);
            return Map.of("id", id, "updated", true);
        });

        registry.registerHandler("form_create_task", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            long templateId = reqLong(body, "templateId");
            String title = reqStr(body, "title");
            List<Long> assignees = body.get("assigneeIds") instanceof List<?> l
                    ? l.stream().map(x -> Long.parseLong(String.valueOf(x))).toList() : List.of();
            Long reviewerId = optLong(body, "reviewerId");
            String deadline = optStr(body, "deadline");
            Long id = formService.createTask(templateId, title, assignees, reviewerId, deadline, ctx.ownerId());
            return Map.of("id", id, "title", title);
        });

        registry.registerHandler("form_archive_task", (ctx, args) -> {
            long id = reqLong(args, "id");
            formService.archiveTask(id);
            return Map.of("id", id, "archived", true);
        });

        registry.registerHandler("form_reopen_task", (ctx, args) -> {
            long id = reqLong(args, "id");
            formService.reopenTask(id);
            return Map.of("id", id, "reopened", true);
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
