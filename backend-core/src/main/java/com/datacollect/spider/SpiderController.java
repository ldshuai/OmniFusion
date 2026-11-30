package com.datacollect.spider;

import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.BusinessException;
import com.datacollect.common.Result;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
public class SpiderController {
    private final SpiderService spiderService;
    private final String internalToken;

    public SpiderController(SpiderService spiderService, @Value("${dc.internal.token}") String internalToken) {
        this.spiderService = spiderService;
        this.internalToken = internalToken;
    }

    public record SaveFlowReq(@NotBlank String name, String description, Map<String, Object> flow) {}
    public record ScheduleReq(@NotBlank String scheduleType, String scheduleExpr, boolean enabled) {}

    @GetMapping("/api/spider/flows")
    public Result<List<Map<String, Object>>> list() {
        return Result.ok(spiderService.list());
    }

    @GetMapping("/api/spider/flows/{id}")
    public Result<Map<String, Object>> get(@PathVariable Long id) {
        return Result.ok(spiderService.getById(id));
    }

    @PostMapping("/api/spider/flows")
    public Result<Map<String, Long>> create(@Valid @RequestBody SaveFlowReq req, @AuthenticationPrincipal AuthPrincipal user) {
        Long id = spiderService.create(req.name(), req.description(), req.flow(), user != null ? user.userId() : null);
        return Result.ok(Map.of("id", id));
    }

    @PutMapping("/api/spider/flows/{id}")
    public Result<Void> update(@PathVariable Long id, @Valid @RequestBody SaveFlowReq req) {
        spiderService.update(id, req.name(), req.description(), req.flow());
        return Result.ok();
    }

    @DeleteMapping("/api/spider/flows/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        spiderService.delete(id);
        return Result.ok();
    }

    @PostMapping("/api/spider/debug")
    public Result<Map<String, Object>> debug(@RequestBody Map<String, Object> flow) {
        return Result.ok(spiderService.debugFlow(flow));
    }

    @PostMapping("/api/spider/flows/{id}/run")
    public Result<Map<String, Object>> run(@PathVariable Long id) {
        return Result.ok(spiderService.runFlow(id));
    }

    @PostMapping("/api/spider/flows/{id}/schedule")
    public Result<Void> schedule(@PathVariable Long id, @Valid @RequestBody ScheduleReq req) {
        spiderService.updateSchedule(id, req.scheduleType(), req.scheduleExpr(), req.enabled());
        return Result.ok();
    }

    @GetMapping("/internal/spider/flow/{id}")
    public Result<Map<String, Object>> internalGetFlow(
            @PathVariable Long id,
            @RequestHeader(value = "X-Internal-Token", required = false) String token) {
        if (!internalToken.equals(token)) {
            throw new BusinessException(403, "非法的内部调用令牌");
        }
        return Result.ok(spiderService.getById(id));
    }
}
