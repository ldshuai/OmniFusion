package com.datacollect.realtime;

import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.Result;
import com.datacollect.common.BusinessException;
import java.util.UUID;
import com.datacollect.etl.DagModels.DagDefinition;
import com.datacollect.etl.DagModels.ValidationResult;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/realtime")
public class RealtimeController {
    private final RealtimeOperatorRegistry operatorRegistry;
    private final RealtimeJobManager jobManager;

    public RealtimeController(RealtimeOperatorRegistry operatorRegistry, RealtimeJobManager jobManager) {
        this.operatorRegistry = operatorRegistry;
        this.jobManager = jobManager;
    }

    public record StopJobReq(UUID executionId) {}

    private Long operator(AuthPrincipal user, String permission) {
        if (user == null || user.userId() == null) throw new BusinessException(401,"请先登录");
        if (!user.isAdmin() && !user.hasRole("OPERATOR") && !user.hasPermission(permission))
            throw new BusinessException(403,"无权控制实时作业");
        return user.userId();
    }

    public record SaveJobReq(@NotBlank String name, DagDefinition dag) {}
    public record SimulateReq(@NotBlank String jsonMessage, boolean sendViaKafka, String sourceNodeId) {}
    public record PreviewReq(DagDefinition dag, @NotBlank String jsonMessage, String sourceNodeId) {}

    @GetMapping("/operators")
    public Result<List<Map<String, Object>>> operators() {
        return Result.ok(operatorRegistry.listGrouped());
    }

    @PostMapping("/validate")
    public Result<ValidationResult> validate(@RequestBody DagDefinition dag) {
        return Result.ok(jobManager.validate(dag));
    }

    @PostMapping("/preview")
    public Result<Map<String, Object>> preview(@Valid @RequestBody PreviewReq req) {
        return Result.ok(jobManager.previewDag(req.dag(), req.jsonMessage(), req.sourceNodeId()));
    }

    @GetMapping("/jobs")
    public Result<List<Map<String, Object>>> list() {
        return Result.ok(jobManager.list());
    }

    @GetMapping("/jobs/{id}")
    public Result<Map<String, Object>> get(@PathVariable Long id) {
        return Result.ok(jobManager.getById(id));
    }

    @PostMapping("/jobs")
    public Result<Map<String, Long>> create(@Valid @RequestBody SaveJobReq req, @AuthenticationPrincipal AuthPrincipal user) {
        Long id = jobManager.create(req.name(), req.dag(), user != null ? user.userId() : null);
        return Result.ok(Map.of("id", id));
    }

    @PutMapping("/jobs/{id}")
    public Result<Void> update(@PathVariable Long id, @Valid @RequestBody SaveJobReq req) {
        jobManager.update(id, req.name(), req.dag());
        return Result.ok();
    }

    @DeleteMapping("/jobs/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        jobManager.delete(id);
        return Result.ok();
    }

    @PostMapping("/jobs/{id}/start")
    public Result<Map<String, Object>> start(@PathVariable Long id, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(jobManager.startJob(id,operator(user,"governance.realtime_start"),null));
    }

    @PostMapping("/jobs/{id}/stop")
    public Result<Map<String, Object>> stop(@PathVariable Long id, @RequestBody StopJobReq req,
                                           @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(jobManager.stopJob(id,operator(user,"governance.realtime_stop"),req.executionId()));
    }

    @PostMapping("/jobs/{id}/simulate")
    public Result<Map<String, Object>> simulate(@PathVariable Long id, @Valid @RequestBody SimulateReq req) {
        return Result.ok(jobManager.simulateMessage(id, req.jsonMessage(), req.sendViaKafka(), req.sourceNodeId()));
    }
}
