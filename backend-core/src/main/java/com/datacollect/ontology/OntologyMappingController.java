package com.datacollect.ontology;

import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.Result;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/ontology/mappings")
public class OntologyMappingController {
    private final OntologyMappingService mappingService;

    public OntologyMappingController(OntologyMappingService mappingService) {
        this.mappingService = mappingService;
    }

    @GetMapping
    public Result<List<Map<String, Object>>> list(@RequestParam Long ontologyId) {
        return Result.ok(mappingService.listMappings(ontologyId));
    }

    @PostMapping
    public Result<Map<String, Long>> save(@RequestParam Long ontologyId,
                                          @RequestBody Map<String, Object> body,
                                          @AuthenticationPrincipal AuthPrincipal user) {
        Long id = mappingService.saveMapping(ontologyId, body, user != null ? user.userId() : 1L);
        return Result.ok(Map.of("id", id));
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        mappingService.deleteMapping(id);
        return Result.ok();
    }

    @PostMapping("/{id}/run")
    public Result<Map<String, Object>> run(@PathVariable Long id) {
        return Result.ok(mappingService.runMapping(id));
    }

    @PostMapping("/{id}/schedule")
    public Result<Void> schedule(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        String type = String.valueOf(body.getOrDefault("scheduleType", "MANUAL"));
        String expr = body.get("scheduleExpr") != null ? body.get("scheduleExpr").toString() : null;
        boolean enabled = Boolean.parseBoolean(String.valueOf(body.getOrDefault("enabled", false)));
        mappingService.configureSchedule(id, type, expr, enabled);
        return Result.ok();
    }

    @GetMapping("/{id}/logs")
    public Result<List<Map<String, Object>>> logs(@PathVariable Long id) {
        return Result.ok(mappingService.listSyncLogs(id));
    }
}
