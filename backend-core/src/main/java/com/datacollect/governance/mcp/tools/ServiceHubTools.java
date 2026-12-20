package com.datacollect.governance.mcp.tools;

import com.datacollect.ai.interaction.DraftService;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.governance.mcp.ToolRegistry;
import com.datacollect.service.DataServiceHubService;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * P11：数据服务与资源中心 MCP 工具适配（全量对齐 payloadRef 契约）。
 */
@Component
public class ServiceHubTools {

    private final ToolRegistry registry;
    private final DataServiceHubService hubService;
    private final DraftService draftService;

    public ServiceHubTools(ToolRegistry registry, DataServiceHubService hubService, DraftService draftService) {
        this.registry = registry;
        this.hubService = hubService;
        this.draftService = draftService;
    }

    @PostConstruct
    public void register() {
        registry.registerHandler("service_list_resources", (ctx, args) -> {
            List<Map<String, Object>> items = hubService.listResources();
            return Map.of("items", items, "count", items.size());
        });

        registry.registerHandler("service_profile_resource", (ctx, args) ->
                hubService.profileResource(reqLong(args, "id")));

        registry.registerHandler("service_preview_resource", (ctx, args) -> {
            long id = reqLong(args, "id");
            String tableName = reqStr(args, "tableName");
            int page = args.get("page") instanceof Number n ? n.intValue() : 1;
            int size = args.get("size") instanceof Number n ? Math.min(200, n.intValue()) : 20;
            return hubService.previewResource(id, new DataSourceConfigDto.QueryRequest(
                    tableName, optStr(args, "filterColumn"), optStr(args, "filterOp"), optStr(args, "filterValue"), page, size));
        });

        registry.registerHandler("service_list_apis", (ctx, args) -> {
            List<Map<String, Object>> items = hubService.listServices();
            return Map.of("items", items, "count", items.size());
        });

        registry.registerHandler("service_create_api", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            return Map.of("id", hubService.createService(body, ctx.ownerId()));
        });

        registry.registerHandler("service_publish_api", (ctx, args) -> {
            Map<String, Object> body = draftService.resolveOptionalPayload(ctx.ownerId(), args.get("payloadRef"));
            return hubService.publishService(reqLong(args, "id"), optStr(body, "changeNote"), ctx.ownerId());
        });

        registry.registerHandler("service_list_api_versions", (ctx, args) ->
                Map.of("items", hubService.listServiceVersions(reqLong(args, "id"))));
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
