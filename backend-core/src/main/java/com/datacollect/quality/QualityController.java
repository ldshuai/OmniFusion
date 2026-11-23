package com.datacollect.quality;

import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.Result;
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

    public QualityController(QualityService qualityService) {
        this.qualityService = qualityService;
    }

    public record ScheduleReq(String scheduleType, String scheduleExpr, boolean enabled) {}
    public record FixReq(String newValue) {}

    @GetMapping("/dashboard")
    public Result<Map<String, Object>> dashboard() {
        return Result.ok(qualityService.dashboard());
    }

    @GetMapping("/models")
    public Result<List<Map<String, Object>>> listModels() {
        return Result.ok(qualityService.listModels());
    }

    @PostMapping("/models")
    public Result<Map<String, Long>> createModel(@RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(Map.of("id", qualityService.createModel(body, user != null ? user.userId() : 1L)));
    }

    @GetMapping("/rules")
    public Result<List<Map<String, Object>>> listRules() {
        return Result.ok(qualityService.listRules());
    }

    @PostMapping("/rules")
    public Result<Map<String, Long>> createRule(@RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(Map.of("id", qualityService.createRule(body, user != null ? user.userId() : 1L)));
    }

    @GetMapping("/plans")
    public Result<List<Map<String, Object>>> listPlans() {
        return Result.ok(qualityService.listPlans());
    }

    @PostMapping("/plans")
    public Result<Map<String, Long>> createPlan(@RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(Map.of("id", qualityService.createPlan(body, user != null ? user.userId() : 1L)));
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

    @GetMapping("/reports")
    public Result<List<Map<String, Object>>> listReports(@RequestParam(required = false) Long planId) {
        return Result.ok(qualityService.listReports(planId));
    }

    @GetMapping("/errors")
    public Result<List<Map<String, Object>>> listErrors(
            @RequestParam(required = false) Long reportId,
            @RequestParam(required = false) String fixStatus) {
        return Result.ok(qualityService.listErrors(reportId, fixStatus));
    }

    @PostMapping("/errors/{id}/fix")
    public Result<Map<String, Object>> fixError(
            @PathVariable Long id,
            @RequestBody FixReq req,
            @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(qualityService.fixErrorOnline(id, req.newValue(), user != null ? user.userId() : 1L));
    }

    @GetMapping("/errors/export")
    public ResponseEntity<byte[]> exportErrors(@RequestParam(required = false) Long reportId) throws Exception {
        byte[] data = qualityService.exportErrorsExcel(reportId);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("dq_errors.xlsx", StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(data);
    }
}
