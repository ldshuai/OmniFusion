package com.datacollect.etl;

import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.Result;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

import static com.datacollect.etl.DagModels.*;

@RestController
@RequestMapping("/api/etl")
public class EtlController {
    private final OperatorRegistry operatorRegistry;
    private final DagValidator dagValidator;
    private final DuckDbEtlEngine etlEngine;
    private final EtlPipelineService pipelineService;

    public EtlController(
            OperatorRegistry operatorRegistry,
            DagValidator dagValidator,
            DuckDbEtlEngine etlEngine,
            EtlPipelineService pipelineService) {
        this.operatorRegistry = operatorRegistry;
        this.dagValidator = dagValidator;
        this.etlEngine = etlEngine;
        this.pipelineService = pipelineService;
    }

    public record SavePipelineReq(@NotBlank String name, String description, DagDefinition dag, String engineMode) {}
    public record UpdatePipelineReq(@NotBlank String name, String description,
                                    @jakarta.validation.constraints.NotNull com.fasterxml.jackson.databind.JsonNode dag,
                                    String engineMode) {}
    public record ScheduleReq(@NotBlank String scheduleType, String scheduleExpr, boolean enabled) {}

    @GetMapping("/operators")
    public Result<List<Map<String, Object>>> operators() {
        return Result.ok(operatorRegistry.listGrouped());
    }

    @PostMapping("/validate")
    public Result<ValidationResult> validate(@RequestBody DagDefinition dag) {
        return Result.ok(dagValidator.validate(dag));
    }

    @PostMapping("/preview")
    public Result<RunResult> preview(@RequestBody DagDefinition dag, @RequestParam(defaultValue = "100") int limit) {
        var plan = dagValidator.plan(dag, null);
        return Result.ok(etlEngine.execute(plan, true, Math.min(Math.max(limit, 1), 500), null)
                .withValidation(plan.validation()));
    }

    @GetMapping("/pipelines")
    public Result<List<Map<String, Object>>> listPipelines() {
        return Result.ok(pipelineService.list());
    }

    @GetMapping("/pipelines/{id}")
    public Result<Map<String, Object>> getPipeline(@PathVariable Long id) {
        return Result.ok(pipelineService.getById(id));
    }

    @PostMapping("/pipelines")
    public Result<Map<String, Long>> createPipeline(
            @Valid @RequestBody SavePipelineReq req,
            @AuthenticationPrincipal AuthPrincipal user) {
        Long id = pipelineService.create(req.name(), req.description(), req.dag(), req.engineMode(), user != null ? user.userId() : null);
        return Result.ok(Map.of("id", id));
    }

    @PutMapping("/pipelines/{id}")
    public Result<Void> updatePipeline(@PathVariable Long id, @Valid @RequestBody UpdatePipelineReq req) {
        pipelineService.update(id, req.name(), req.description(), req.dag(), req.engineMode());
        return Result.ok();
    }

    @DeleteMapping("/pipelines/{id}")
    public Result<Void> deletePipeline(@PathVariable Long id) {
        pipelineService.delete(id);
        return Result.ok();
    }

    @PostMapping("/pipelines/{id}/run")
    public Result<RunResult> runPipeline(@PathVariable Long id) {
        return Result.ok(pipelineService.executePipeline(id, "MANUAL", null));
    }

    @PostMapping("/pipelines/{id}/schedule")
    public Result<Void> schedulePipeline(@PathVariable Long id, @Valid @RequestBody ScheduleReq req) {
        pipelineService.updateSchedule(id, req.scheduleType(), req.scheduleExpr(), req.enabled());
        return Result.ok();
    }
}
