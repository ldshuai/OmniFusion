package com.datacollect.service;

import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.PageResult;
import com.datacollect.common.Result;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.FileResourceService;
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

    public DataServiceController(DataServiceHubService hubService, FileResourceService fileService) {
        this.hubService = hubService;
        this.fileService = fileService;
    }

    // ==================== 数据资源 ====================
    @GetMapping("/api/service/resources")
    public Result<List<Map<String, Object>>> listResources() {
        return Result.ok(hubService.listResources());
    }

    @PostMapping("/api/service/resources")
    public Result<Map<String, Long>> createResource(@RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        Long dsId = body.get("datasourceId") != null ? Long.parseLong(body.get("datasourceId").toString()) : null;
        Long fileId = body.get("fileId") != null ? Long.parseLong(body.get("fileId").toString()) : null;
        Long id = hubService.createResource(
                String.valueOf(body.get("name")),
                String.valueOf(body.getOrDefault("resourceType", "DB_TABLE")),
                dsId, (String) body.get("tableName"), fileId, user != null ? user.userId() : 1L);
        return Result.ok(Map.of("id", id));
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

    // ==================== 数据服务 API 封装与监控 ====================
    @GetMapping("/api/service/apis")
    public Result<List<Map<String, Object>>> listApis() {
        return Result.ok(hubService.listServices());
    }

    @PostMapping("/api/service/apis")
    public Result<Map<String, Long>> createApi(@RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(Map.of("id", hubService.createService(body, user != null ? user.userId() : 1L)));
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

    // ==================== 内置动态 API 网关 ====================
    @RequestMapping(value = "/open-api/{serviceCode}", method = {RequestMethod.GET, RequestMethod.POST})
    public Result<Map<String, Object>> invokeOpenApi(
            @PathVariable String serviceCode,
            @RequestParam Map<String, String> queryParams,
            @RequestHeader(value = "X-API-Key", required = false) String apiKey) {
        return Result.ok(hubService.invokeOpenApi(serviceCode, queryParams, apiKey));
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

    @GetMapping("/api/service/products/{id}/download")
    public ResponseEntity<byte[]> downloadProduct(@PathVariable Long id) {
        byte[] csv = hubService.downloadProductCsv(id);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("data_product_" + id + ".csv", StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.parseMediaType("text/csv; charset=UTF-8"))
                .body(csv);
    }

    @PostMapping("/api/service/products/{id}/push")
    public Result<Map<String, Object>> pushProduct(@PathVariable Long id) throws Exception {
        return Result.ok(hubService.triggerProductPush(id));
    }
}
