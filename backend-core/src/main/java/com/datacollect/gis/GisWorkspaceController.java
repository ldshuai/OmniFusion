package com.datacollect.gis;

import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.Result;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/gis")
public class GisWorkspaceController {
    private final GisWorkspaceService workspaceService;

    public GisWorkspaceController(GisWorkspaceService workspaceService) {
        this.workspaceService = workspaceService;
    }

    @GetMapping("/{ontologyId}/tracks")
    public Result<Map<String, Object>> tracks(
            @PathVariable Long ontologyId,
            @RequestParam(required = false) String instanceIds,
            @RequestParam(required = false) String startTime,
            @RequestParam(required = false) String endTime) {
        List<Long> ids = (instanceIds == null || instanceIds.isBlank()) ? List.of()
                : Arrays.stream(instanceIds.split(",")).map(String::trim).filter(s -> !s.isBlank()).map(Long::parseLong).toList();
        return Result.ok(workspaceService.queryTracks(ontologyId, ids, startTime, endTime));
    }

    @GetMapping("/{ontologyId}/heatmap")
    public Result<Map<String, Object>> heatmap(
            @PathVariable Long ontologyId,
            @RequestParam(required = false) String startTime,
            @RequestParam(required = false) String endTime) {
        return Result.ok(workspaceService.getTrackHeatmap(ontologyId, startTime, endTime));
    }

    @PostMapping("/{ontologyId}/query")
    public Result<Map<String, Object>> query(@PathVariable Long ontologyId, @RequestBody(required = false) Map<String, Object> body) {
        return Result.ok(workspaceService.multiDimQuery(ontologyId, body));
    }

    @GetMapping("/{ontologyId}/drawings")
    public Result<List<Map<String, Object>>> listDrawings(@PathVariable Long ontologyId) {
        return Result.ok(workspaceService.listDrawings(ontologyId));
    }

    @PostMapping("/{ontologyId}/drawings")
    public Result<Map<String, Long>> saveDrawing(@PathVariable Long ontologyId, @RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(Map.of("id", workspaceService.saveDrawing(ontologyId, body, user != null ? user.userId() : 1L)));
    }

    @DeleteMapping("/drawings/{id}")
    public Result<Void> deleteDrawing(@PathVariable Long id) {
        workspaceService.deleteDrawing(id);
        return Result.ok();
    }

    @GetMapping("/{ontologyId}/watch-groups")
    public Result<List<Map<String, Object>>> listWatchGroups(@PathVariable Long ontologyId) {
        return Result.ok(workspaceService.listWatchGroups(ontologyId));
    }

    @PostMapping("/{ontologyId}/watch-groups")
    public Result<Map<String, Long>> saveWatchGroup(@PathVariable Long ontologyId, @RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(Map.of("id", workspaceService.saveWatchGroup(ontologyId, body, user != null ? user.userId() : 1L)));
    }

    @DeleteMapping("/watch-groups/{id}")
    public Result<Void> deleteWatchGroup(@PathVariable Long id) {
        workspaceService.deleteWatchGroup(id);
        return Result.ok();
    }

    @GetMapping("/scenarios")
    public Result<List<Map<String, Object>>> listScenarios(
            @RequestParam(required = false) Long ontologyId,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String startTime,
            @RequestParam(required = false) String endTime) {
        return Result.ok(workspaceService.listScenarios(ontologyId, keyword, startTime, endTime));
    }

    @PostMapping("/{ontologyId}/scenarios")
    public Result<Map<String, Long>> saveScenario(@PathVariable Long ontologyId, @RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(Map.of("id", workspaceService.saveScenario(ontologyId, body, user != null ? user.userId() : 1L)));
    }

    @DeleteMapping("/scenarios/{id}")
    public Result<Void> deleteScenario(@PathVariable Long id) {
        workspaceService.deleteScenario(id);
        return Result.ok();
    }
}
