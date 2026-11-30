package com.datacollect.quality;

import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.Result;
import com.datacollect.quality.engine.DqRuleCatalog;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/quality")
public class QualityController {
    private final QualityService qualityService;
    private final DqAlertDispatcher alertDispatcher;
    private final AutoProfilerService profilerService;

    public QualityController(
            QualityService qualityService,
            DqAlertDispatcher alertDispatcher,
            AutoProfilerService profilerService) {
        this.qualityService = qualityService;
        this.alertDispatcher = alertDispatcher;
        this.profilerService = profilerService;
    }

    public record ScheduleReq(String scheduleType, String scheduleExpr, boolean enabled) {}
    public record FixReq(String newValue, String fixComment, Boolean forceOverride) {}
    public record BatchFixReq(List<Long> errorIds, String newValue, String fixComment, Boolean forceOverride) {}
    public record ProfileReq(Long datasourceId, String tableName) {}

    // ==================== 大盘与规则目录 ====================
    @GetMapping("/dashboard")
    public Result<Map<String, Object>> dashboard(@RequestParam(required = false) Integer days) {
        return Result.ok(qualityService.dashboard(days));
    }

    @GetMapping("/rule-catalog")
    public Result<List<DqRuleCatalog.RuleTypeMeta>> ruleCatalog() {
        return Result.ok(qualityService.ruleCatalog());
    }

    @GetMapping("/table-summary")
    public Result<Map<String, Object>> tableSummary(@RequestParam Long datasourceId, @RequestParam String tableName) {
        return Result.ok(qualityService.getTableQualitySummary(datasourceId, tableName));
    }

    // ==================== 质量模型 CRUD ====================
    @GetMapping("/models")
    public Result<List<Map<String, Object>>> listModels() {
        return Result.ok(qualityService.listModels());
    }

    @PostMapping("/models")
    public Result<Map<String, Long>> createModel(@RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(Map.of("id", qualityService.createModel(body, user != null ? user.userId() : 1L)));
    }

    @PutMapping("/models/{id}")
    public Result<Void> updateModel(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        qualityService.updateModel(id, body);
        return Result.ok();
    }

    @DeleteMapping("/models/{id}")
    public Result<Void> deleteModel(@PathVariable Long id) {
        qualityService.deleteModel(id);
        return Result.ok();
    }

    // ==================== 质量规则 CRUD & 试跑 ====================
    @GetMapping("/rules")
    public Result<List<Map<String, Object>>> listRules() {
        return Result.ok(qualityService.listRules());
    }

    @PostMapping("/rules")
    public Result<Map<String, Long>> createRule(@RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(Map.of("id", qualityService.createRule(body, user != null ? user.userId() : 1L)));
    }

    @PutMapping("/rules/{id}")
    public Result<Void> updateRule(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        qualityService.updateRule(id, body);
        return Result.ok();
    }

    @DeleteMapping("/rules/{id}")
    public Result<Void> deleteRule(@PathVariable Long id) {
        qualityService.deleteRule(id);
        return Result.ok();
    }

    @PostMapping("/rules/test")
    public Result<Map<String, Object>> testRule(@RequestBody Map<String, Object> body) {
        return Result.ok(qualityService.testRule(body));
    }

    // ==================== 质量方案 CRUD & 执行调度 ====================
    @GetMapping("/plans")
    public Result<List<Map<String, Object>>> listPlans() {
        return Result.ok(qualityService.listPlans());
    }

    @PostMapping("/plans")
    public Result<Map<String, Long>> createPlan(@RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(Map.of("id", qualityService.createPlan(body, user != null ? user.userId() : 1L)));
    }

    @PutMapping("/plans/{id}")
    public Result<Void> updatePlan(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        qualityService.updatePlan(id, body);
        return Result.ok();
    }

    @DeleteMapping("/plans/{id}")
    public Result<Void> deletePlan(@PathVariable Long id) {
        qualityService.deletePlan(id);
        return Result.ok();
    }

    @PostMapping("/plans/{id}/run")
    public Result<Map<String, Object>> runPlan(@PathVariable Long id) {
        return Result.ok(qualityService.runPlan(id, "MANUAL"));
    }

    @PostMapping("/plans/{id}/schedule")
    public Result<Void> schedulePlan(@PathVariable Long id, @RequestBody ScheduleReq req) {
        qualityService.schedulePlan(id, req.scheduleType(), req.scheduleExpr(), req.enabled());
        return Result.ok();
    }

    // ==================== 报告查询与明细下钻 ====================
    @GetMapping("/reports")
    public Result<List<Map<String, Object>>> listReports(
            @RequestParam(required = false) Long planId,
            @RequestParam(required = false) String tableName) {
        return Result.ok(qualityService.listReports(planId, tableName));
    }

    @GetMapping("/reports/{id}")
    public Result<Map<String, Object>> getReportDetail(@PathVariable Long id) {
        return Result.ok(qualityService.getReportDetail(id));
    }

    // ==================== 异常整改闭环 ====================
    @GetMapping("/errors")
    public Result<List<Map<String, Object>>> listErrors(
            @RequestParam(required = false) Long reportId,
            @RequestParam(required = false) String fixStatus,
            @RequestParam(required = false) String tableName) {
        return Result.ok(qualityService.listErrors(reportId, fixStatus, tableName));
    }

    @GetMapping("/errors/{id}/row")
    public Result<Map<String, Object>> getErrorRowDetail(@PathVariable Long id) {
        return Result.ok(qualityService.getErrorRowDetail(id));
    }

    @PostMapping("/errors/{id}/fix")
    public Result<Map<String, Object>> fixError(
            @PathVariable Long id,
            @RequestBody FixReq req,
            @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(qualityService.fixErrorOnline(
                id, req.newValue(), req.fixComment(), Boolean.TRUE.equals(req.forceOverride()),
                user != null ? user.userId() : 1L));
    }

    @PostMapping("/errors/batch-fix")
    public Result<Map<String, Object>> batchFixErrors(
            @RequestBody BatchFixReq req,
            @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(qualityService.batchFixErrors(
                req.errorIds(), req.newValue(), req.fixComment(), Boolean.TRUE.equals(req.forceOverride()),
                user != null ? user.userId() : 1L));
    }

    @PostMapping("/errors/{id}/recheck")
    public Result<Map<String, Object>> recheckError(@PathVariable Long id) {
        return Result.ok(qualityService.recheckError(id));
    }

    @GetMapping("/errors/export")
    public ResponseEntity<byte[]> exportErrors(@RequestParam(required = false) Long reportId) throws Exception {
        byte[] data = qualityService.exportErrorsExcel(reportId);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("dq_errors.xlsx", StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(data);
    }

    // ==================== 质量预警消息中心 ====================
    @GetMapping("/alerts")
    public Result<List<Map<String, Object>>> listAlerts(@RequestParam(required = false) String status) {
        return Result.ok(qualityService.listQualityAlerts(status));
    }

    @GetMapping("/alerts/{id}")
    public Result<Map<String, Object>> getAlertDetail(@PathVariable Long id) {
        return Result.ok(qualityService.getQualityAlertDetail(id));
    }

    @PostMapping("/alerts/{id}/read")
    public Result<Void> markAlertRead(@PathVariable Long id) {
        qualityService.markAlertRead(id);
        return Result.ok();
    }

    @PostMapping("/alerts/read-all")
    public Result<Void> markAllAlertsRead() {
        qualityService.markAllAlertsRead();
        return Result.ok();
    }

    // ==================== 外部告警通道管理 ====================
    @GetMapping("/alert-channels")
    public Result<List<Map<String, Object>>> listAlertChannels() {
        return Result.ok(alertDispatcher.listChannels());
    }

    @PostMapping("/alert-channels")
    public Result<Map<String, Long>> createAlertChannel(@RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(Map.of("id", alertDispatcher.createChannel(body, user != null ? user.userId() : 1L)));
    }

    @PutMapping("/alert-channels/{id}")
    public Result<Void> updateAlertChannel(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        alertDispatcher.updateChannel(id, body);
        return Result.ok();
    }

    @DeleteMapping("/alert-channels/{id}")
    public Result<Void> deleteAlertChannel(@PathVariable Long id) {
        alertDispatcher.deleteChannel(id);
        return Result.ok();
    }

    @PostMapping("/alert-channels/{id}/test")
    public Result<Map<String, Object>> testAlertChannel(@PathVariable Long id) {
        return Result.ok(alertDispatcher.testChannel(id));
    }

    // ==================== 阶段二：智能数据画像与规则自动推荐 ====================
    @PostMapping("/profiler/analyze")
    public Result<Map<String, Object>> analyzeTable(@RequestBody ProfileReq req) {
        return Result.ok(profilerService.analyzeTable(req.datasourceId(), req.tableName()));
    }

    @PostMapping("/profiler/apply")
    public Result<Map<String, Object>> applyRecommendations(@RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(profilerService.applyRecommendations(body, user != null ? user.userId() : 1L));
    }
}
