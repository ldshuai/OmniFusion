package com.datacollect.governance.mcp.tools;

import com.datacollect.ai.execution.PlanService;
import com.datacollect.ai.interaction.DraftService;
import com.datacollect.ai.interaction.PageBridge;
import com.datacollect.common.BusinessException;
import com.datacollect.governance.mcp.ToolRegistry;
import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * 注册 P05（M194-M205 页面交互与草稿）及 P06（M214-M218 计划控制）工具。
 */
@Component
public class InteractionAndPlanTools {

    private final ToolRegistry registry;
    private final PageBridge pageBridge;
    private final DraftService draftService;
    private final PlanService planService;
    private final JdbcTemplate jdbc;

    public InteractionAndPlanTools(
            ToolRegistry registry,
            PageBridge pageBridge,
            DraftService draftService,
            PlanService planService,
            JdbcTemplate jdbc
    ) {
        this.registry = registry;
        this.pageBridge = pageBridge;
        this.draftService = draftService;
        this.planService = planService;
        this.jdbc = jdbc;
    }

    @PostConstruct
    @SuppressWarnings("unchecked")
    public void register() {
        registry.registerHandler("ui_get_context", (ctx, args) ->
                pageBridge.snapshot(ctx.ownerId(), optStr(args, "pageRef"), ctx.requestId(), args));
        registry.registerHandler("ui_get_selection", (ctx, args) ->
                pageBridge.selection(ctx.ownerId(), optStr(args, "pageRef"), ctx.requestId(), args));
        registry.registerHandler("ui_get_canvas_state", (ctx, args) ->
                pageBridge.canvas(ctx.ownerId(), optStr(args, "pageRef"), ctx.requestId(), args));
        registry.registerHandler("ui_get_form_state", (ctx, args) ->
                pageBridge.form(ctx.ownerId(), optStr(args, "pageRef"), ctx.requestId(), args));
        registry.registerHandler("ui_navigate", (ctx, args) ->
                pageBridge.navigate(ctx.ownerId(), optStr(args, "pageRef"), ctx.requestId(),
                        optStr(args, "routeKey"), optStr(args, "targetRef")));
        registry.registerHandler("ui_open_dialog", (ctx, args) ->
                pageBridge.open(ctx.ownerId(), optStr(args, "pageRef"), ctx.requestId(), args));
        registry.registerHandler("ui_highlight", (ctx, args) ->
                pageBridge.highlight(ctx.ownerId(), optStr(args, "pageRef"), ctx.requestId(), optStr(args, "targetRef"), args));
        registry.registerHandler("ui_focus_node", (ctx, args) ->
                pageBridge.focus(ctx.ownerId(), optStr(args, "pageRef"), ctx.requestId(),
                        optStr(args, "targetRef"), optLong(args, "revision"), args));
        registry.registerHandler("ui_apply_draft", (ctx, args) -> {
            String draftRef = optStr(args, "draftRef");
            Map<String, Object> resolvedPayload = draftRef != null
                    ? draftService.resolvePayload(ctx.ownerId(), draftRef) : Map.of();
            Map<String, Object> cmdArgs = new LinkedHashMap<>(args);
            cmdArgs.put("draftPayload", resolvedPayload);
            return pageBridge.apply(ctx.ownerId(), optStr(args, "pageRef"), ctx.requestId(),
                    optStr(args, "targetRef"), optLong(args, "revision"), cmdArgs);
        });
        registry.registerHandler("ui_show_result", (ctx, args) ->
                pageBridge.show(ctx.ownerId(), optStr(args, "pageRef"), ctx.requestId(), args));

        registry.registerHandler("draft_describe", (ctx, args) -> {
            String toolName = DraftService.normalizeToolKey(String.valueOf(args.getOrDefault("tool", "")));
            Optional<ToolRegistry.ToolDefinition> defOpt = registry.findDefinition(toolName);
            if (defOpt.isPresent()) {
                if (!ctx.allowedTools().contains(toolName)) {
                    throw new BusinessException(403, "无权查看未授权工具的参数契约: " + toolName);
                }
                ToolRegistry.ToolDefinition def = defOpt.get();
                if (Set.of("spider_debug", "spider_create", "spider_update").contains(toolName)) {
                    return Map.of("tool", def.name(), "description", def.description(),
                            "inputSchema", def.inputSchema(), "fields", draftService.describe(toolName).get("fields"));
                }
                return Map.of(
                        "tool", def.name(),
                        "description", def.description(),
                        "inputSchema", def.inputSchema()
                );
            }
            return draftService.describe(toolName);
        });

        registry.registerHandler("draft_prepare", (ctx, args) -> {
            String toolName = DraftService.normalizeToolKey(String.valueOf(args.getOrDefault("tool", "")));
            if (registry.findDefinition(toolName).isPresent() && !ctx.allowedTools().contains(toolName)) {
                throw new BusinessException(403, "无权为未授权工具暂存草稿: " + toolName);
            }
            Map<String, Object> values = args.get("values") instanceof Map<?, ?> m
                    ? (Map<String, Object>) m : Map.of();
            String targetRef = args.get("targetRef") == null ? null : String.valueOf(args.get("targetRef"));
            return draftService.preparePayload(ctx.ownerId(), toolName, values, targetRef);
        });

        registry.registerHandler("plan_create", (ctx, args) -> {
            UUID convId = resolveConversationId(ctx.ownerId(), ctx.scopeRef(), ctx.requestId());
            String goal = String.valueOf(args.getOrDefault("goal", ""));
            List<Map<String, Object>> steps = args.get("steps") instanceof List<?> l
                    ? (List<Map<String, Object>>) l : List.of();
            return planService.createForRun(UUID.fromString(ctx.requestId()), ctx.ownerId(), convId, goal, steps);
        });

        registry.registerHandler("plan_get", (ctx, args) ->
                planService.getPlan(ctx.ownerId(), UUID.fromString(String.valueOf(args.get("planId")))));

        registry.registerHandler("plan_update", (ctx, args) -> {
            UUID planId = UUID.fromString(String.valueOf(args.get("planId")));
            long rev = ((Number) args.get("revision")).longValue();
            List<Map<String, Object>> steps = args.get("steps") instanceof List<?> l
                    ? (List<Map<String, Object>>) l : List.of();
            return planService.updateFromTool(ctx.ownerId(), UUID.fromString(ctx.requestId()), planId, rev, steps);
        });

        registry.registerHandler("plan_get_results", (ctx, args) ->
                planService.getResults(ctx.ownerId(), UUID.fromString(String.valueOf(args.get("planId"))), optStr(args, "stepId")));

        registry.registerHandler("plan_cancel", (ctx, args) ->
                planService.cancelFromTool(ctx.ownerId(), UUID.fromString(ctx.requestId()), args));
    }

    private UUID resolveConversationId(Long ownerId, String scopeRef, String requestId) {
        if (requestId != null && !requestId.isBlank()) {
            try {
                UUID runId = UUID.fromString(requestId.trim());
                List<UUID> byRun = jdbc.queryForList(
                        "SELECT conversation_id FROM ai_run WHERE id = ?", UUID.class, runId
                );
                if (!byRun.isEmpty() && byRun.get(0) != null) {
                    return byRun.get(0);
                }
            } catch (IllegalArgumentException ignored) {
            }
        }
        if (scopeRef != null && !scopeRef.isBlank()) {
            try {
                return UUID.fromString(scopeRef.trim());
            } catch (IllegalArgumentException ignored) {
            }
        }
        if (ownerId != null) {
            List<UUID> rows = jdbc.queryForList(
                    "SELECT id FROM ai_conversation WHERE owner_id = ? AND deleted_at IS NULL ORDER BY updated_at DESC LIMIT 1",
                    UUID.class, ownerId
            );
            if (!rows.isEmpty() && rows.get(0) != null) {
                return rows.get(0);
            }
        }
        throw new BusinessException(400, "缺少关联会话，请先在数据治理助手中创建或打开会话");
    }

    private static String optStr(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null || String.valueOf(v).isBlank()) return null;
        return String.valueOf(v).trim();
    }

    private static Long optLong(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null || String.valueOf(v).isBlank()) return null;
        return v instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(v));
    }
}
