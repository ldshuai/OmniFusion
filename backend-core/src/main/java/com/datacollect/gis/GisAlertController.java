package com.datacollect.gis;

import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.Result;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/gis/alerts")
public class GisAlertController {
    private final GisAlertService alertService;

    public GisAlertController(GisAlertService alertService) {
        this.alertService = alertService;
    }

    @GetMapping("/models")
    public Result<List<Map<String, Object>>> listModels(@RequestParam Long ontologyId) {
        return Result.ok(alertService.listModels(ontologyId));
    }

    @PostMapping("/models")
    public Result<Map<String, Long>> saveModel(@RequestParam Long ontologyId, @RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(Map.of("id", alertService.saveModel(ontologyId, body, user != null ? user.userId() : 1L)));
    }

    @PutMapping("/models/{id}/toggle")
    public Result<Void> toggleModel(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        alertService.toggleModel(id, Boolean.parseBoolean(String.valueOf(body.getOrDefault("enabled", true))));
        return Result.ok();
    }

    @DeleteMapping("/models/{id}")
    public Result<Void> deleteModel(@PathVariable Long id) {
        alertService.deleteModel(id);
        return Result.ok();
    }

    @PostMapping("/models/{id}/evaluate")
    public Result<Map<String, Object>> evaluate(@PathVariable Long id) {
        return Result.ok(alertService.evaluateModel(id));
    }

    @GetMapping("/events")
    public Result<List<Map<String, Object>>> listEvents(
            @RequestParam Long ontologyId,
            @RequestParam(required = false) String severity,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String keyword) {
        return Result.ok(alertService.listEvents(ontologyId, severity, status, keyword));
    }

    @PutMapping("/events/{id}/status")
    public Result<Void> updateStatus(@PathVariable Long id, @RequestBody Map<String, String> body) {
        alertService.updateEventStatus(id, body.getOrDefault("status", "ACK"));
        return Result.ok();
    }

    @GetMapping("/stats")
    public Result<Map<String, Object>> stats(@RequestParam Long ontologyId) {
        return Result.ok(alertService.getAlertStats(ontologyId));
    }
}
