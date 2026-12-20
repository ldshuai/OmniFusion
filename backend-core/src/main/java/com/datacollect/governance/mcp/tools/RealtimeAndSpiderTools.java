package com.datacollect.governance.mcp.tools;

import com.datacollect.ai.interaction.DraftService;
import com.datacollect.etl.DagModels;
import com.datacollect.etl.GraphPatchService;
import com.datacollect.governance.mcp.ToolRegistry;
import com.datacollect.realtime.RealtimeJobManager;
import com.datacollect.realtime.RealtimeOperatorRegistry;
import com.datacollect.spider.SpiderService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * P08：实时流作业与网络爬虫全量 MCP 工具适配（realtime_* 11 项 + spider_* 8 项）。
 */
@Component
public class RealtimeAndSpiderTools {

    private final ToolRegistry registry;
    private final RealtimeOperatorRegistry realtimeOperatorRegistry;
    private final RealtimeJobManager realtimeJobManager;
    private final SpiderService spiderService;
    private final GraphPatchService graphPatchService;
    private final DraftService draftService;
    private final ObjectMapper objectMapper;

    public RealtimeAndSpiderTools(
            ToolRegistry registry,
            RealtimeOperatorRegistry realtimeOperatorRegistry,
            RealtimeJobManager realtimeJobManager,
            SpiderService spiderService,
            GraphPatchService graphPatchService,
            DraftService draftService,
            ObjectMapper objectMapper
    ) {
        this.registry = registry;
        this.realtimeOperatorRegistry = realtimeOperatorRegistry;
        this.realtimeJobManager = realtimeJobManager;
        this.spiderService = spiderService;
        this.graphPatchService = graphPatchService;
        this.draftService = draftService;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    @SuppressWarnings("unchecked")
    public void register() {
        // ---- Realtime (11 项) ----
        registry.registerHandler("realtime_list_operators", (ctx, args) ->
                Map.of("operators", realtimeOperatorRegistry.listGrouped()));

        registry.registerHandler("realtime_validate", (ctx, args) ->
                realtimeJobManager.validate(convertDag(graphPatchService.resolveRaw(ctx.ownerId(), reqStr(args, "dagRef")))));

        registry.registerHandler("realtime_preview", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            return realtimeJobManager.previewDag(
                    resolveDagFromBody(ctx.ownerId(), body),
                    reqStr(body, "jsonMessage"),
                    optStr(body, "sourceNodeId")
            );
        });

        registry.registerHandler("realtime_list", (ctx, args) -> {
            List<Map<String, Object>> items = realtimeJobManager.list();
            return Map.of("items", items, "count", items.size());
        });

        registry.registerHandler("realtime_get", (ctx, args) ->
                realtimeJobManager.getById(reqLong(args, "id")));

        registry.registerHandler("realtime_create", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            String name = reqStr(body, "name");
            Long id = realtimeJobManager.create(name, resolveDagFromBody(ctx.ownerId(), body), ctx.ownerId());
            return Map.of("id", id, "name", name);
        });

        registry.registerHandler("realtime_update", (ctx, args) -> {
            long id = reqLong(args, "id");
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            realtimeJobManager.update(id, reqStr(body, "name"), resolveDagFromBody(ctx.ownerId(), body));
            return Map.of("id", id, "updated", true);
        });

        registry.registerHandler("realtime_delete", (ctx, args) -> {
            long id = reqLong(args, "id");
            realtimeJobManager.delete(id);
            return Map.of("id", id, "deleted", true);
        });

        registry.registerHandler("realtime_start", (ctx, args) -> {
            long id = reqLong(args, "id");
            Object res = realtimeJobManager.startJob(id);
            Map<String, Object> data = new java.util.LinkedHashMap<>();
            data.put("jobId", id);
            data.put("instanceRef", "stream:" + id);
            data.put("result", res);
            return Map.of("status", "accepted", "data", data);
        });

        registry.registerHandler("realtime_stop", (ctx, args) ->
                realtimeJobManager.stopJob(reqLong(args, "id")));

        registry.registerHandler("realtime_simulate", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            return realtimeJobManager.simulateMessage(
                    reqLong(args, "id"),
                    reqStr(body, "jsonMessage"),
                    Boolean.TRUE.equals(body.get("sendViaKafka")),
                    optStr(body, "sourceNodeId")
            );
        });

        // ---- Spider (8 项) ----
        registry.registerHandler("spider_list", (ctx, args) -> {
            List<Map<String, Object>> items = spiderService.list();
            return Map.of("items", items, "count", items.size());
        });

        registry.registerHandler("spider_get", (ctx, args) ->
                spiderService.getById(reqLong(args, "id")));

        registry.registerHandler("spider_create", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            String name = reqStr(body, "name");
            String desc = optStr(body, "description");
            Map<String, Object> flow = body.get("flow") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            Long id = spiderService.create(name, desc == null ? "" : desc, flow, ctx.ownerId());
            return Map.of("id", id, "name", name);
        });

        registry.registerHandler("spider_update", (ctx, args) -> {
            long id = reqLong(args, "id");
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            String desc = optStr(body, "description");
            Map<String, Object> flow = body.get("flow") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            spiderService.update(id, reqStr(body, "name"), desc == null ? "" : desc, flow);
            return Map.of("id", id, "updated", true);
        });

        registry.registerHandler("spider_delete", (ctx, args) -> {
            long id = reqLong(args, "id");
            spiderService.delete(id);
            return Map.of("id", id, "deleted", true);
        });

        registry.registerHandler("spider_debug", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            Map<String, Object> flow = body.get("flow") instanceof Map<?, ?> m ? (Map<String, Object>) m : body;
            return spiderService.debugFlow(flow);
        });

        registry.registerHandler("spider_run", (ctx, args) -> {
            long id = reqLong(args, "id");
            Map<String, Object> res = spiderService.runFlow(id, "ASSISTANT", null);
            Object instId = res.get("instanceId");
            Map<String, Object> data = new java.util.LinkedHashMap<>(res);
            if (instId != null) {
                data.put("instanceRef", "crawl:" + instId);
            }
            String st = String.valueOf(res.getOrDefault("status", "")).toUpperCase();
            if ("RUNNING".equals(st) || "ACCEPTED".equals(st) || "PENDING".equals(st)) {
                return Map.of("status", "accepted", "data", data);
            }
            return data;
        });

        registry.registerHandler("spider_schedule", (ctx, args) -> {
            long id = reqLong(args, "id");
            String type = reqStr(args, "scheduleType");
            String expr = optStr(args, "scheduleExpr");
            boolean enabled = Boolean.TRUE.equals(args.get("enabled"));
            spiderService.updateSchedule(id, type, expr, enabled);
            return Map.of("id", id, "scheduleType", type, "enabled", enabled);
        });
    }

    private DagModels.DagDefinition resolveDagFromBody(Long ownerId, Map<String, Object> body) {
        if (body.get("dagRef") instanceof String ref && !ref.isBlank()) {
            return convertDag(graphPatchService.resolveRaw(ownerId, ref));
        }
        return convertDag(body.get("dag"));
    }

    private DagModels.DagDefinition convertDag(Object raw) {
        return objectMapper.convertValue(raw == null ? Map.of() : raw, DagModels.DagDefinition.class);
    }

    private static long reqLong(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null) throw new IllegalArgumentException("缺少必填参数: " + key);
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
