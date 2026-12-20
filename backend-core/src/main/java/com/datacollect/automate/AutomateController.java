package com.datacollect.automate;

import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.Result;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/automate")
public class AutomateController {
    private final AutomateService automateService;

    public AutomateController(AutomateService automateService) {
        this.automateService = automateService;
    }

    @GetMapping("/rules")
    public Result<List<Map<String, Object>>> listRules(@RequestParam Long workspaceId) {
        return Result.ok(automateService.listRules(workspaceId));
    }

    @PostMapping("/rules")
    public Result<Map<String, Long>> saveRule(@RequestParam Long workspaceId,
                                              @RequestBody Map<String, Object> body,
                                              @AuthenticationPrincipal AuthPrincipal user) {
        Long id = automateService.saveRule(workspaceId, body, user != null ? user.userId() : 1L);
        return Result.ok(Map.of("id", id));
    }

    @PutMapping("/rules/{id}/toggle")
    public Result<Void> toggleRule(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        boolean enabled = Boolean.parseBoolean(String.valueOf(body.getOrDefault("enabled", true)));
        automateService.toggleRule(id, enabled);
        return Result.ok();
    }

    @DeleteMapping("/rules/{id}")
    public Result<Void> deleteRule(@PathVariable Long id) {
        automateService.deleteRule(id);
        return Result.ok();
    }

    @PostMapping("/rules/{id}/run-scheduled")
    public Result<Map<String, Object>> runScheduled(@PathVariable Long id) {
        return Result.ok(automateService.runScheduledRule(id));
    }

    @PostMapping("/rules/{id}/simulate")
    public Result<Map<String, Object>> simulate(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        return Result.ok(automateService.simulateRule(id, body));
    }

    @GetMapping("/logs")
    public Result<List<Map<String, Object>>> listLogs(@RequestParam Long workspaceId,
                                                      @RequestParam(required = false) Long ruleId) {
        return Result.ok(automateService.listRunLogs(workspaceId, ruleId));
    }
}
