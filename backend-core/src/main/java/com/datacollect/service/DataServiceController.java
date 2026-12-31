package com.datacollect.service;

import com.datacollect.ai.sql.SqlSemanticService;
import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.BusinessException;
import com.datacollect.common.PageResult;
import com.datacollect.common.Result;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.FileResourceService;
import com.datacollect.service.catalog.AssetCatalogLineageService;
import com.datacollect.service.delivery.DataPushService;
import com.datacollect.service.delivery.DeliveryExportService;
import com.datacollect.service.gateway.DataServiceAppService;
import com.datacollect.service.gateway.OpenApiGatewayService;
import com.datacollect.service.monitor.ServiceMonitorAlertService;
import com.datacollect.service.portal.SubscriptionApprovalService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.*;

@RestController
public class DataServiceController {
    private final DataServiceHubService hubService;
    private final FileResourceService fileService;
    private final OpenApiGatewayService gatewayService;
    private final DataServiceAppService appService;
    private final SubscriptionApprovalService subscriptionService;
    private final DeliveryExportService exportService;
    private final DataPushService pushService;
    private final AssetCatalogLineageService catalogLineageService;
    private final ServiceMonitorAlertService monitorAlertService;
    private SqlSemanticService sqlSemanticService;

    @Autowired(required = false)
    public void setSqlSemanticService(SqlSemanticService sqlSemanticService) {
        this.sqlSemanticService = sqlSemanticService;
    }

    public DataServiceController(
            DataServiceHubService hubService,
            FileResourceService fileService,
            OpenApiGatewayService gatewayService,
            DataServiceAppService appService,
            SubscriptionApprovalService subscriptionService,
            DeliveryExportService exportService,
            DataPushService pushService,
            AssetCatalogLineageService catalogLineageService,
            ServiceMonitorAlertService monitorAlertService) {
        this.hubService = hubService;
        this.fileService = fileService;
        this.gatewayService = gatewayService;
        this.appService = appService;
        this.subscriptionService = subscriptionService;
        this.exportService = exportService;
        this.pushService = pushService;
        this.catalogLineageService = catalogLineageService;
        this.monitorAlertService = monitorAlertService;
    }

    // ==================== 数据资源 ====================
    @GetMapping("/api/service/resources")
    public Result<List<Map<String, Object>>> listResources() {
        return Result.ok(hubService.listResources());
    }

    @PostMapping("/api/service/resources")
    public Result<Map<String, Long>> createResource(@RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        Long dsId = body.get("datasourceId") != null && !body.get("datasourceId").toString().isBlank()
                ? Long.parseLong(body.get("datasourceId").toString()) : null;
        Long fileId = body.get("fileId") != null && !body.get("fileId").toString().isBlank()
                ? Long.parseLong(body.get("fileId").toString()) : null;
        Long id = hubService.createResource(
                String.valueOf(body.get("name")),
                String.valueOf(body.getOrDefault("resourceType", "DB_TABLE")),
                dsId, (String) body.get("tableName"), fileId,
                body.get("description") != null ? String.valueOf(body.get("description")) : "",
                user != null ? user.userId() : 1L);
        return Result.ok(Map.of("id", id));
    }

    @PutMapping("/api/service/resources/{id}")
    public Result<Void> updateResource(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        hubService.updateResource(id, body);
        return Result.ok();
    }

    @DeleteMapping("/api/service/resources/{id}")
    public Result<Void> deleteResource(@PathVariable Long id) {
        hubService.deleteResource(id);
        return Result.ok();
    }

    @PostMapping("/api/service/resources/{id}/preview")
    public Result<PageResult<Map<String, Object>>> previewResource(@PathVariable Long id, @RequestBody DataSourceConfigDto.QueryRequest req) {
        return Result.ok(hubService.previewResource(id, req));
    }

    @GetMapping("/api/service/resources/{id}/profile")
    public Result<Map<String, Object>> profileResource(@PathVariable Long id) {
        return Result.ok(hubService.profileResource(id));
    }

    @PostMapping("/api/service/resources/scan")
    public Result<Map<String, Object>> scanDatasource(@RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        Long dsId = body.get("datasourceId") != null ? Long.parseLong(body.get("datasourceId").toString()) : null;
        String prefix = body.get("tablePrefix") != null ? body.get("tablePrefix").toString() : "";
        return Result.ok(catalogLineageService.scanDatasource(dsId, prefix, user != null ? user.userId() : 1L));
    }

    @GetMapping("/api/service/resources/{id}/columns")
    public Result<List<Map<String, Object>>> listResourceColumns(@PathVariable Long id) {
        return Result.ok(catalogLineageService.listResourceColumns(id));
    }

    @PutMapping("/api/service/resources/{id}/columns")
    public Result<Void> saveResourceColumns(@PathVariable Long id, @RequestBody List<Map<String, Object>> columns) {
        catalogLineageService.saveResourceColumns(id, columns);
        return Result.ok();
    }

    @GetMapping("/api/service/resources/{id}/columns/{columnName}/sample-values")
    public Result<List<String>> sampleColumnValues(@PathVariable Long id, @PathVariable String columnName) {
        return Result.ok(catalogLineageService.sampleColumnValues(id, columnName));
    }

    @GetMapping("/api/service/resources/{id}/relations")
    public Result<List<Map<String, Object>>> listResourceRelations(@PathVariable Long id) {
        if (sqlSemanticService == null) return Result.ok(List.of());
        return Result.ok(sqlSemanticService.listResourceRelations(id));
    }

    @PostMapping("/api/service/resources/{id}/relations")
    public Result<Map<String, Long>> saveResourceRelation(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        if (sqlSemanticService == null) throw new BusinessException(503, "语义层服务未就绪");
        return Result.ok(Map.of("id", sqlSemanticService.saveRelation(id, body)));
    }

    @DeleteMapping("/api/service/relations/{relationId}")
    public Result<Void> deleteResourceRelation(@PathVariable Long relationId) {
        if (sqlSemanticService != null) sqlSemanticService.deleteRelation(relationId);
        return Result.ok();
    }

    @GetMapping("/api/service/semantic-metrics")
    public Result<List<Map<String, Object>>> listSemanticMetrics(@RequestParam(required = false) Long datasourceId) {
        if (sqlSemanticService == null) return Result.ok(List.of());
        return Result.ok(sqlSemanticService.listMetrics(datasourceId));
    }

    @PostMapping("/api/service/semantic-metrics")
    public Result<Map<String, Long>> saveSemanticMetric(@RequestBody Map<String, Object> body) {
        if (sqlSemanticService == null) throw new BusinessException(503, "语义层服务未就绪");
        return Result.ok(Map.of("id", sqlSemanticService.saveMetric(body)));
    }

    @DeleteMapping("/api/service/semantic-metrics/{id}")
    public Result<Void> deleteSemanticMetric(@PathVariable Long id) {
        if (sqlSemanticService != null) sqlSemanticService.deleteMetric(id);
        return Result.ok();
    }

    @GetMapping("/api/service/lineage")
    public Result<Map<String, Object>> lineage(
            @RequestParam(required = false) String nodeType,
            @RequestParam(required = false) Long nodeId) {
        return Result.ok(catalogLineageService.buildLineageGraph(nodeType, nodeId));
    }

    // ==================== 数据服务 API 封装与监控 ====================
    @GetMapping("/api/service/apis")
    public Result<List<Map<String, Object>>> listApis() {
        return Result.ok(hubService.listServices());
    }

    @PostMapping("/api/service/apis")
    public Result<Map<String, Long>> createApi(@RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(Map.of("id", hubService.createService(body, user != null ? user.userId() : 1L)));
    }

    @PutMapping("/api/service/apis/{id}")
    public Result<Void> updateApi(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        hubService.updateService(id, body);
        return Result.ok();
    }

    @DeleteMapping("/api/service/apis/{id}")
    public Result<Void> deleteApi(@PathVariable Long id) {
        hubService.deleteService(id);
        return Result.ok();
    }

    @PostMapping("/api/service/apis/{id}/publish")
    public Result<Map<String, Object>> publishApi(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        String note = body != null && body.get("changeNote") != null ? body.get("changeNote").toString() : "";
        return Result.ok(hubService.publishService(id, note, user != null ? user.userId() : 1L));
    }

    @PostMapping("/api/service/apis/{id}/offline")
    public Result<Void> offlineApi(@PathVariable Long id) {
        hubService.changeServiceStatus(id, "OFFLINE");
        return Result.ok();
    }

    @PostMapping("/api/service/apis/{id}/deprecate")
    public Result<Void> deprecateApi(@PathVariable Long id) {
        hubService.changeServiceStatus(id, "DEPRECATED");
        return Result.ok();
    }

    @GetMapping("/api/service/apis/{id}/versions")
    public Result<List<Map<String, Object>>> listApiVersions(@PathVariable Long id) {
        return Result.ok(hubService.listServiceVersions(id));
    }

    @PostMapping("/api/service/apis/{id}/rollback/{versionNo}")
    public Result<Map<String, Object>> rollbackApiVersion(@PathVariable Long id, @PathVariable int versionNo, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(hubService.rollbackServiceVersion(id, versionNo, user != null ? user.userId() : 1L));
    }

    @PostMapping("/api/service/apis/{id}/debug")
    public Result<Map<String, Object>> debugApi(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body) {
        Map<String, String> params = new LinkedHashMap<>();
        boolean applyMasking = true;
        if (body != null) {
            if (body.get("applyMasking") != null) {
                applyMasking = Boolean.parseBoolean(body.get("applyMasking").toString());
            }
            Object pObj = body.get("params");
            if (pObj instanceof Map<?, ?> m) {
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        params.put(e.getKey().toString(), e.getValue().toString());
                    }
                }
            }
        }
        return Result.ok(gatewayService.debugInvoke(id, params, applyMasking));
    }

    @GetMapping("/api/service/apis/{id}/openapi")
    public Result<Map<String, Object>> apiOpenApiDoc(@PathVariable Long id, HttpServletRequest request) {
        String baseUrl = request.getScheme() + "://" + request.getServerName()
                + ((request.getServerPort() == 80 || request.getServerPort() == 443) ? "" : ":" + request.getServerPort());
        return Result.ok(hubService.getServiceOpenApiDoc(id, baseUrl));
    }

    @DeleteMapping("/api/service/apis/{id}/cache")
    public Result<Map<String, Integer>> clearApiCache(@PathVariable Long id) {
        return Result.ok(Map.of("removed", gatewayService.clearServiceCache(id)));
    }

    @PostMapping("/api/service/apis/{id}/doc")
    public Result<Map<String, Object>> uploadDoc(@PathVariable Long id, @RequestParam("file") MultipartFile file, @AuthenticationPrincipal AuthPrincipal user) {
        Map<String, Object> rec = fileService.upload(file, "/api-docs", user != null ? user.userId() : 1L);
        hubService.updateServiceDoc(id, ((Number) rec.get("id")).longValue());
        return Result.ok(rec);
    }

    @GetMapping("/api/service/monitor")
    public Result<Map<String, Object>> monitor() {
        return Result.ok(hubService.apiMonitorStats());
    }

    @GetMapping("/api/service/monitor/overview")
    public Result<Map<String, Object>> monitorOverview(
            @RequestParam(required = false) String excludeServiceCode,
            @RequestParam(defaultValue = "24") int hours,
            @RequestParam(required = false) Long serviceId,
            @RequestParam(required = false) Long appId) {
        return Result.ok(monitorAlertService.getMonitorOverview(hours, serviceId, appId, excludeServiceCode));
    }

    @GetMapping("/api/service/monitor/logs")
    public Result<Map<String, Object>> searchCallLogs(
            @RequestParam(required = false) String excludeServiceCode,
            @RequestParam(required = false) String serviceCode,
            @RequestParam(required = false) Integer statusCode,
            @RequestParam(required = false) String clientIp,
            @RequestParam(required = false) Integer minLatencyMs,
            @RequestParam(defaultValue = "72") int hours,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return Result.ok(monitorAlertService.searchCallLogs(serviceCode, statusCode, clientIp, minLatencyMs, hours, page, pageSize, excludeServiceCode));
    }

    @GetMapping("/api/service/monitor/logs/export")
    public ResponseEntity<byte[]> exportCallLogs(
            @RequestParam(required = false) String excludeServiceCode,
            @RequestParam(required = false) String serviceCode,
            @RequestParam(required = false) Integer statusCode,
            @RequestParam(required = false) String clientIp,
            @RequestParam(required = false) Integer minLatencyMs,
            @RequestParam(defaultValue = "72") int hours) {
        byte[] csv = monitorAlertService.exportCallLogsCsv(serviceCode, statusCode, clientIp, minLatencyMs, hours, excludeServiceCode);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("api_audit_logs.csv", StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.parseMediaType("text/csv; charset=UTF-8"))
                .body(csv);
    }

    @GetMapping("/api/service/alert-rules")
    public Result<List<Map<String, Object>>> listAlertRules() {
        return Result.ok(monitorAlertService.listAlertRules());
    }

    @PostMapping("/api/service/alert-rules")
    public Result<Map<String, Long>> createAlertRule(@RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(Map.of("id", monitorAlertService.createAlertRule(body, user != null ? user.userId() : 1L)));
    }

    @DeleteMapping("/api/service/alert-rules/{id}")
    public Result<Void> deleteAlertRule(@PathVariable Long id) {
        monitorAlertService.deleteAlertRule(id);
        return Result.ok();
    }

    // ==================== 消费者应用与密钥管理 ====================
    @GetMapping("/api/service/apps")
    public Result<List<Map<String, Object>>> listApps(@AuthenticationPrincipal AuthPrincipal user) {
        Long uid = user != null ? user.userId() : 1L;
        boolean isAdmin = user != null && user.roles() != null && user.roles().contains("ADMIN");
        return Result.ok(appService.listApps(uid, isAdmin));
    }

    @PostMapping("/api/service/apps")
    public Result<Map<String, Object>> createApp(@RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(appService.createApp(body, user != null ? user.userId() : 1L));
    }

    @PutMapping("/api/service/apps/{id}")
    public Result<Void> updateApp(@PathVariable Long id, @RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        Long uid = user != null ? user.userId() : 1L;
        boolean isAdmin = user != null && user.roles() != null && user.roles().contains("ADMIN");
        appService.updateApp(id, body, uid, isAdmin);
        return Result.ok();
    }

    @DeleteMapping("/api/service/apps/{id}")
    public Result<Void> deleteApp(@PathVariable Long id, @AuthenticationPrincipal AuthPrincipal user) {
        Long uid = user != null ? user.userId() : 1L;
        boolean isAdmin = user != null && user.roles() != null && user.roles().contains("ADMIN");
        appService.deleteApp(id, uid, isAdmin);
        return Result.ok();
    }

    @PostMapping("/api/service/apps/{id}/rotate-secret")
    public Result<Map<String, Object>> rotateAppSecret(@PathVariable Long id, @AuthenticationPrincipal AuthPrincipal user) {
        Long uid = user != null ? user.userId() : 1L;
        boolean isAdmin = user != null && user.roles() != null && user.roles().contains("ADMIN");
        return Result.ok(appService.rotateSecret(id, uid, isAdmin));
    }

    @GetMapping("/api/service/apps/{id}/secret")
    public Result<Map<String, Object>> revealAppSecret(@PathVariable Long id, @AuthenticationPrincipal AuthPrincipal user) {
        Long uid = user != null ? user.userId() : 1L;
        boolean isAdmin = user != null && user.roles() != null && user.roles().contains("ADMIN");
        return Result.ok(appService.revealSecret(id, uid, isAdmin));
    }

    // ==================== 内置动态 API 网关 ====================
    @RequestMapping(value = "/open-api/{serviceCode}", method = {RequestMethod.GET, RequestMethod.POST})
    public Result<Map<String, Object>> invokeOpenApi(
            @PathVariable String serviceCode,
            @RequestParam Map<String, String> queryParams,
            @RequestBody(required = false) Map<String, Object> bodyParams,
            @RequestHeader(value = "X-App-Key", required = false) String appKey,
            @RequestHeader(value = "X-API-Key", required = false) String legacyApiKey,
            @RequestHeader(value = "X-Timestamp", required = false) String timestamp,
            @RequestHeader(value = "X-Nonce", required = false) String nonce,
            @RequestHeader(value = "X-Signature", required = false) String signature,
            HttpServletRequest request) {
        Map<String, String> mergedParams = new LinkedHashMap<>(queryParams);
        if (bodyParams != null) {
            for (Map.Entry<String, Object> e : bodyParams.entrySet()) {
                if (e.getKey() != null && e.getValue() != null && !mergedParams.containsKey(e.getKey())) {
                    mergedParams.put(e.getKey(), e.getValue().toString());
                }
            }
        }
        String effectiveKey = (appKey != null && !appKey.isBlank()) ? appKey : legacyApiKey;
        String clientIp = resolveClientIp(request);
        return Result.ok(gatewayService.invoke(new OpenApiGatewayService.GatewayRequest(
                serviceCode, request.getMethod(), mergedParams, effectiveKey, timestamp, nonce, signature, clientIp)));
    }

    private String resolveClientIp(HttpServletRequest req) {
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            return xff.split(",")[0].trim();
        }
        return req.getRemoteAddr();
    }

    // ==================== 标签、产品与门户 ====================
    @GetMapping("/api/service/tags")
    public Result<List<Map<String, Object>>> listTags() {
        return Result.ok(hubService.listTags());
    }

    @PostMapping("/api/service/tags")
    public Result<Map<String, Long>> createTag(@RequestBody Map<String, String> body) {
        return Result.ok(Map.of("id", hubService.createTag(body.getOrDefault("dimension", "DOMAIN"), body.get("name"))));
    }

    @PutMapping("/api/service/tags/{id}")
    public Result<Void> updateTag(@PathVariable Long id, @RequestBody Map<String, String> body) {
        hubService.updateTag(id, body.getOrDefault("dimension", "DOMAIN"), body.get("name"));
        return Result.ok();
    }

    @DeleteMapping("/api/service/tags/{id}")
    public Result<Void> deleteTag(@PathVariable Long id) {
        hubService.deleteTag(id);
        return Result.ok();
    }

    @GetMapping("/api/service/products")
    public Result<List<Map<String, Object>>> listProducts(
            @RequestParam(defaultValue = "false") boolean onlyPublished,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) List<Long> tagIds) {
        return Result.ok(hubService.listProducts(onlyPublished, keyword, tagIds));
    }

    @PostMapping("/api/service/products")
    public Result<Map<String, Long>> createProduct(@RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(Map.of("id", hubService.createProduct(body, user != null ? user.userId() : 1L)));
    }

    @PutMapping("/api/service/products/{id}")
    public Result<Void> updateProduct(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        hubService.updateProduct(id, body);
        return Result.ok();
    }

    @DeleteMapping("/api/service/products/{id}")
    public Result<Void> deleteProduct(@PathVariable Long id) {
        hubService.deleteProduct(id);
        return Result.ok();
    }

    @GetMapping("/api/service/products/{id}")
    public Result<Map<String, Object>> productDetail(@PathVariable Long id, @AuthenticationPrincipal AuthPrincipal user, HttpServletRequest request) {
        String baseUrl = request.getScheme() + "://" + request.getServerName()
                + ((request.getServerPort() == 80 || request.getServerPort() == 443) ? "" : ":" + request.getServerPort());
        return Result.ok(hubService.getProductDetail(id, user != null ? user.userId() : 1L, baseUrl));
    }

    @PostMapping("/api/service/products/{id}/favorite")
    public Result<Map<String, Object>> toggleFavorite(@PathVariable Long id, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(subscriptionService.toggleFavorite(user != null ? user.userId() : 1L, id));
    }

    @GetMapping("/api/service/favorites/mine")
    public Result<List<Map<String, Object>>> myFavorites(@AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(subscriptionService.listMyFavorites(user != null ? user.userId() : 1L));
    }

    // ==================== 订阅申请与审批中心 ====================
    @PostMapping("/api/service/subscriptions")
    public Result<Map<String, Object>> applySubscription(@RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        Long uid = user != null ? user.userId() : 1L;
        boolean isAdmin = user != null && user.roles() != null && user.roles().contains("ADMIN");
        return Result.ok(subscriptionService.applySubscription(body, uid, isAdmin));
    }

    @GetMapping("/api/service/subscriptions/mine")
    public Result<List<Map<String, Object>>> mySubscriptions(@AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(subscriptionService.listMySubscriptions(user != null ? user.userId() : 1L));
    }

    @GetMapping("/api/service/subscriptions")
    public Result<List<Map<String, Object>>> listSubscriptions(@RequestParam(required = false) String status) {
        return Result.ok(subscriptionService.listSubscriptions(status));
    }

    @PostMapping("/api/service/subscriptions/{id}/review")
    public Result<Map<String, Object>> reviewSubscription(@PathVariable Long id, @RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(subscriptionService.reviewSubscription(id, body, user));
    }

    // ==================== 多格式导出与异步下载任务 ====================
    @GetMapping("/api/service/products/{id}/download")
    public ResponseEntity<byte[]> downloadProduct(
            @PathVariable Long id,
            @RequestParam(defaultValue = "CSV") String format,
            @RequestParam Map<String, String> allParams) {
        Map<String, String> query = new LinkedHashMap<>(allParams);
        query.remove("format");
        query.remove("token");
        DeliveryExportService.ExportBinary bin = exportService.exportSync(id, format, query);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(bin.fileName(), StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.parseMediaType(bin.contentType()))
                .body(bin.bytes());
    }

    @PostMapping("/api/service/products/{id}/export")
    public Result<Map<String, Object>> submitAsyncExport(
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> body,
            @AuthenticationPrincipal AuthPrincipal user) {
        String format = body != null && body.get("format") != null ? body.get("format").toString() : "CSV";
        Map<String, String> params = new LinkedHashMap<>();
        if (body != null && body.get("params") instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) params.put(e.getKey().toString(), e.getValue().toString());
            }
        }
        return Result.ok(exportService.submitAsyncExport(id, format, params, user != null ? user.userId() : 1L));
    }

    @GetMapping("/api/service/exports/mine")
    public Result<List<Map<String, Object>>> myExports(@AuthenticationPrincipal AuthPrincipal user) {
        Long uid = user != null ? user.userId() : 1L;
        boolean isAdmin = user != null && user.roles() != null && user.roles().contains("ADMIN");
        return Result.ok(exportService.listMyExports(uid, isAdmin));
    }

    @GetMapping("/api/service/exports/{jobId}/download")
    public ResponseEntity<byte[]> downloadExportJob(@PathVariable Long jobId, @AuthenticationPrincipal AuthPrincipal user) {
        Long uid = user != null ? user.userId() : 1L;
        boolean isAdmin = user != null && user.roles() != null && user.roles().contains("ADMIN");
        DeliveryExportService.ExportBinary bin = exportService.downloadExportJob(jobId, uid, isAdmin);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(bin.fileName(), StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.parseMediaType(bin.contentType()))
                .body(bin.bytes());
    }

    // ==================== Quartz 增量定时推送与日志 ====================
    @PostMapping("/api/service/products/{id}/push")
    public Result<Map<String, Object>> pushProduct(@PathVariable Long id) throws Exception {
        return Result.ok(hubService.triggerProductPush(id));
    }

    @GetMapping("/api/service/push-jobs")
    public Result<List<Map<String, Object>>> listPushJobs(@RequestParam(required = false) Long productId) {
        return Result.ok(pushService.listPushJobs(productId));
    }

    @PostMapping("/api/service/push-jobs")
    public Result<Map<String, Long>> createPushJob(@RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(Map.of("id", pushService.createPushJob(body, user != null ? user.userId() : 1L)));
    }

    @PutMapping("/api/service/push-jobs/{id}")
    public Result<Void> updatePushJob(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        pushService.updatePushJob(id, body);
        return Result.ok();
    }

    @DeleteMapping("/api/service/push-jobs/{id}")
    public Result<Void> deletePushJob(@PathVariable Long id) {
        pushService.deletePushJob(id);
        return Result.ok();
    }

    @PostMapping("/api/service/push-jobs/{id}/trigger")
    public Result<Map<String, Object>> triggerPushJob(@PathVariable Long id) {
        return Result.ok(pushService.executePushJob(id, "MANUAL"));
    }

    @GetMapping("/api/service/push-logs")
    public Result<List<Map<String, Object>>> listPushLogs(@RequestParam(required = false) Long jobId) {
        return Result.ok(pushService.listPushLogs(jobId));
    }
}
