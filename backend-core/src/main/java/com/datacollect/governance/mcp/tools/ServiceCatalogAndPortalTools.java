package com.datacollect.governance.mcp.tools;

import com.datacollect.ai.interaction.DraftService;
import com.datacollect.auth.AuthPrincipal;
import com.datacollect.auth.AuthService;
import com.datacollect.governance.mcp.ToolRegistry;
import com.datacollect.service.DataServiceHubService;
import com.datacollect.service.catalog.AssetCatalogLineageService;
import com.datacollect.service.delivery.DataPushService;
import com.datacollect.service.gateway.DataServiceAppService;
import com.datacollect.service.gateway.OpenApiGatewayService;
import com.datacollect.service.monitor.ServiceMonitorAlertService;
import com.datacollect.service.portal.SubscriptionApprovalService;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * P11 & P12：数据资产目录、血缘、接口治理、监控告警、应用授权、产品门户、订阅审批与推送任务全量 MCP 工具适配。
 * 遵循 Java方法映射.md：严禁注册 revealAppSecret / rotateAppSecret。
 */
@Component
public class ServiceCatalogAndPortalTools {

    private final ToolRegistry registry;
    private final DataServiceHubService hubService;
    private final AssetCatalogLineageService lineageService;
    private final SubscriptionApprovalService subscriptionService;
    private final DataPushService pushService;
    private final ServiceMonitorAlertService monitorService;
    private final DataServiceAppService appService;
    private final OpenApiGatewayService gatewayService;
    private final DraftService draftService;
    private final AuthService authService;

    public ServiceCatalogAndPortalTools(
            ToolRegistry registry,
            DataServiceHubService hubService,
            AssetCatalogLineageService lineageService,
            SubscriptionApprovalService subscriptionService,
            DataPushService pushService,
            ServiceMonitorAlertService monitorService,
            DataServiceAppService appService,
            OpenApiGatewayService gatewayService,
            DraftService draftService,
            AuthService authService
    ) {
        this.registry = registry;
        this.hubService = hubService;
        this.lineageService = lineageService;
        this.subscriptionService = subscriptionService;
        this.pushService = pushService;
        this.monitorService = monitorService;
        this.appService = appService;
        this.gatewayService = gatewayService;
        this.draftService = draftService;
        this.authService = authService;
    }

    @PostConstruct
    @SuppressWarnings("unchecked")
    public void register() {
        // ---- P12 血缘 ----
        registry.registerHandler("lineage_get", (ctx, args) ->
                lineageService.buildLineageGraph(optStr(args, "nodeType"), optLong(args, "nodeId")));

        // ---- P11 资源与目录 ----
        registry.registerHandler("service_create_resource", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            Long id = hubService.createResource(
                    reqStr(body, "name"),
                    optStr(body, "resourceType") == null ? "TABLE" : optStr(body, "resourceType"),
                    optLong(body, "datasourceId"),
                    optStr(body, "tableName"),
                    optLong(body, "fileId"),
                    optStr(body, "description"),
                    ctx.ownerId()
            );
            return Map.of("id", id);
        });
        registry.registerHandler("service_update_resource", (ctx, args) -> {
            long id = reqLong(args, "id");
            hubService.updateResource(id, draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef")));
            return Map.of("id", id, "updated", true);
        });
        registry.registerHandler("service_delete_resource", (ctx, args) -> {
            long id = reqLong(args, "id");
            hubService.deleteResource(id);
            return Map.of("id", id, "deleted", true);
        });
        registry.registerHandler("service_scan_datasource", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            return lineageService.scanDatasource(reqLong(body, "datasourceId"), optStr(body, "tablePrefix"), ctx.ownerId());
        });
        registry.registerHandler("service_list_resource_columns", (ctx, args) ->
                Map.of("items", lineageService.listResourceColumns(reqLong(args, "id"))));
        registry.registerHandler("service_save_resource_columns", (ctx, args) -> {
            long resourceId = reqLong(args, "id");
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            List<Map<String, Object>> cols = body.get("columns") instanceof List<?> l
                    ? (List<Map<String, Object>>) l : List.of();
            lineageService.saveResourceColumns(resourceId, cols);
            return Map.of("resourceId", resourceId, "saved", true);
        });

        // ---- P11 API 生命周期与调试 ----
        registry.registerHandler("service_update_api", (ctx, args) -> {
            long id = reqLong(args, "id");
            hubService.updateService(id, draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef")));
            return Map.of("id", id, "updated", true);
        });
        registry.registerHandler("service_delete_api", (ctx, args) -> {
            long id = reqLong(args, "id");
            hubService.deleteService(id);
            return Map.of("id", id, "deleted", true);
        });
        registry.registerHandler("service_offline_api", (ctx, args) -> {
            long id = reqLong(args, "id");
            hubService.changeServiceStatus(id, "OFFLINE");
            return Map.of("id", id, "status", "OFFLINE");
        });
        registry.registerHandler("service_deprecate_api", (ctx, args) -> {
            long id = reqLong(args, "id");
            hubService.changeServiceStatus(id, "DEPRECATED");
            return Map.of("id", id, "status", "DEPRECATED");
        });
        registry.registerHandler("service_rollback_api_version", (ctx, args) ->
                hubService.rollbackServiceVersion(reqLong(args, "id"), (int) reqLong(args, "versionNo"), ctx.ownerId()));
        registry.registerHandler("service_debug_api", (ctx, args) -> {
            long id = reqLong(args, "id");
            Map<String, Object> body = draftService.resolveOptionalPayload(ctx.ownerId(), args.get("payloadRef"));
            Map<String, String> params = new LinkedHashMap<>();
            if (body.get("params") instanceof Map<?, ?> pm) {
                pm.forEach((k, v) -> params.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
            }
            boolean applyMask = !Boolean.FALSE.equals(body.get("applyMasking"));
            return gatewayService.debugInvoke(id, params, applyMask);
        });
        registry.registerHandler("service_api_open_api_doc", (ctx, args) ->
                hubService.getServiceOpenApiDoc(reqLong(args, "id"), null));
        registry.registerHandler("service_clear_api_cache", (ctx, args) -> {
            long id = reqLong(args, "id");
            return Map.of("id", id, "clearedEntries", gatewayService.clearServiceCache(id));
        });

        // ---- P11 监控、告警规则与应用（不含 secret 查看/轮换） ----
        registry.registerHandler("service_monitor", (ctx, args) -> hubService.apiMonitorStats());
        registry.registerHandler("service_monitor_overview", (ctx, args) -> {
            int hours = args.get("hours") instanceof Number n ? n.intValue() : 24;
            return monitorService.getMonitorOverview(hours, optLong(args, "serviceId"), optLong(args, "appId"), optStr(args, "excludeServiceCode"));
        });
        registry.registerHandler("service_list_alert_rules", (ctx, args) ->
                Map.of("items", monitorService.listAlertRules()));
        registry.registerHandler("service_create_alert_rule", (ctx, args) ->
                Map.of("id", monitorService.createAlertRule(draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef")), ctx.ownerId())));
        registry.registerHandler("service_delete_alert_rule", (ctx, args) -> {
            long id = reqLong(args, "id");
            monitorService.deleteAlertRule(id);
            return Map.of("id", id, "deleted", true);
        });
        registry.registerHandler("service_list_apps", (ctx, args) -> {
            AuthPrincipal actor = authService.loadPrincipal(ctx.ownerId());
            return Map.of("items", appService.listApps(actor.userId(), actor.isAdmin()));
        });
        registry.registerHandler("service_create_app", (ctx, args) ->
                appService.createApp(draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"), "service_create_app"), ctx.ownerId()));
        registry.registerHandler("service_update_app", (ctx, args) -> {
            AuthPrincipal actor = authService.loadPrincipal(ctx.ownerId());
            long id = reqLong(args, "id");
            appService.updateApp(id, draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"), "service_update_app"), actor.userId(), actor.isAdmin());
            return Map.of("id", id, "updated", true);
        });
        registry.registerHandler("service_delete_app", (ctx, args) -> {
            AuthPrincipal actor = authService.loadPrincipal(ctx.ownerId());
            long id = reqLong(args, "id");
            appService.deleteApp(id, actor.userId(), actor.isAdmin());
            return Map.of("id", id, "deleted", true);
        });

        // ---- P11 门户标签与产品 ----
        registry.registerHandler("portal_list_tags", (ctx, args) -> Map.of("items", hubService.listTags()));
        registry.registerHandler("portal_create_tag", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            return Map.of("id", hubService.createTag(reqStr(body, "dimension"), reqStr(body, "name")));
        });
        registry.registerHandler("portal_update_tag", (ctx, args) -> {
            long id = reqLong(args, "id");
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            hubService.updateTag(id, reqStr(body, "dimension"), reqStr(body, "name"));
            return Map.of("id", id, "updated", true);
        });
        registry.registerHandler("portal_delete_tag", (ctx, args) -> {
            long id = reqLong(args, "id");
            hubService.deleteTag(id);
            return Map.of("id", id, "deleted", true);
        });
        registry.registerHandler("portal_list_products", (ctx, args) -> {
            boolean onlyPub = Boolean.TRUE.equals(args.get("onlyPublished"));
            List<Long> tagIds = args.get("tagIds") instanceof List<?> l
                    ? l.stream().map(x -> Long.parseLong(String.valueOf(x))).toList() : List.of();
            return Map.of("items", hubService.listProducts(onlyPub, optStr(args, "keyword"), tagIds));
        });
        registry.registerHandler("portal_create_product", (ctx, args) ->
                Map.of("id", hubService.createProduct(draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef")), ctx.ownerId())));
        registry.registerHandler("portal_update_product", (ctx, args) -> {
            long id = reqLong(args, "id");
            hubService.updateProduct(id, draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef")));
            return Map.of("id", id, "updated", true);
        });
        registry.registerHandler("portal_delete_product", (ctx, args) -> {
            long id = reqLong(args, "id");
            hubService.deleteProduct(id);
            return Map.of("id", id, "deleted", true);
        });
        registry.registerHandler("portal_product_detail", (ctx, args) ->
                hubService.getProductDetail(reqLong(args, "id"), ctx.ownerId(), null));

        // ---- P11 收藏、订阅与审批 ----
        registry.registerHandler("portal_toggle_favorite", (ctx, args) ->
                subscriptionService.toggleFavorite(ctx.ownerId(), reqLong(args, "id")));
        registry.registerHandler("portal_my_favorites", (ctx, args) ->
                Map.of("items", subscriptionService.listMyFavorites(ctx.ownerId())));
        registry.registerHandler("portal_apply_subscription", (ctx, args) ->
                subscriptionService.applySubscription(draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef")), ctx.ownerId(), false));
        registry.registerHandler("portal_my_subscriptions", (ctx, args) ->
                Map.of("items", subscriptionService.listMySubscriptions(ctx.ownerId())));
        registry.registerHandler("portal_list_subscriptions", (ctx, args) ->
                Map.of("items", subscriptionService.listSubscriptions(optStr(args, "status"))));
        registry.registerHandler("portal_review_subscription", (ctx, args) -> {
            long subId = reqLong(args, "id");
            AuthPrincipal actor = authService.loadPrincipal(ctx.ownerId());
            return subscriptionService.reviewSubscription(subId, draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"), "portal_review_subscription"), actor);
        });

        // ---- P11 推送任务 ----
        registry.registerHandler("portal_push_product", (ctx, args) ->
                hubService.triggerProductPush(reqLong(args, "id")));
        registry.registerHandler("portal_list_push_jobs", (ctx, args) ->
                Map.of("items", pushService.listPushJobs(optLong(args, "productId"))));
        registry.registerHandler("portal_create_push_job", (ctx, args) ->
                Map.of("id", pushService.createPushJob(draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef")), ctx.ownerId())));
        registry.registerHandler("portal_update_push_job", (ctx, args) -> {
            long id = reqLong(args, "id");
            pushService.updatePushJob(id, draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef")));
            return Map.of("id", id, "updated", true);
        });
        registry.registerHandler("portal_delete_push_job", (ctx, args) -> {
            long id = reqLong(args, "id");
            pushService.deletePushJob(id);
            return Map.of("id", id, "deleted", true);
        });
        registry.registerHandler("portal_trigger_push_job", (ctx, args) ->
                pushService.executePushJob(reqLong(args, "id"), "ASSISTANT"));
        registry.registerHandler("portal_list_push_logs", (ctx, args) ->
                Map.of("items", pushService.listPushLogs(optLong(args, "jobId"))));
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
