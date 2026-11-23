package com.datacollect.graph;

import com.datacollect.common.Result;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/graph")
public class GraphAnalysisController {
    private final GraphAnalysisService graphService;

    public GraphAnalysisController(GraphAnalysisService graphService) {
        this.graphService = graphService;
    }

    @GetMapping("/{ontologyId}/init")
    public Result<Map<String, Object>> initGraph(
            @PathVariable Long ontologyId,
            @RequestParam(required = false) Long objectTypeId,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "60") int limit) {
        return Result.ok(graphService.loadInitialGraph(ontologyId, objectTypeId, keyword, limit));
    }

    @GetMapping("/{ontologyId}/search-objects")
    public Result<Map<String, Object>> searchObjects(
            @PathVariable Long ontologyId,
            @RequestParam(required = false) Long objectTypeId,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String propKey,
            @RequestParam(required = false) String propVal,
            @RequestParam(defaultValue = "50") int limit) {
        return Result.ok(graphService.searchObjectsWithAggregation(ontologyId, objectTypeId, keyword, propKey, propVal, limit));
    }

    @SuppressWarnings("unchecked")
    @PostMapping("/{ontologyId}/expand")
    public Result<Map<String, Object>> expand(@PathVariable Long ontologyId, @RequestBody Map<String, Object> body) {
        List<Long> seedIds = ((List<?>) body.getOrDefault("seedNodeIds", List.of()))
                .stream().map(x -> Long.parseLong(x.toString())).toList();
        String mode = String.valueOf(body.getOrDefault("mode", "ALL"));
        String propKey = body.get("propKey") != null ? body.get("propKey").toString() : null;
        String propValue = body.get("propValue") != null ? body.get("propValue").toString() : null;
        return Result.ok(graphService.expandNodes(ontologyId, seedIds, mode, propKey, propValue));
    }

    @GetMapping("/{ontologyId}/node/{nodeId}/neighbors")
    public Result<Map<String, Object>> nodeNeighbors(@PathVariable Long ontologyId, @PathVariable Long nodeId) {
        return Result.ok(graphService.getNodeNeighbors(ontologyId, nodeId));
    }

    @SuppressWarnings("unchecked")
    @PostMapping("/algorithm")
    public Result<Map<String, Object>> runAlgorithm(@RequestBody Map<String, Object> body) {
        String algo = String.valueOf(body.getOrDefault("algorithm", "degree_centrality"));
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) body.getOrDefault("nodes", List.of());
        List<Map<String, Object>> edges = (List<Map<String, Object>>) body.getOrDefault("edges", List.of());
        return Result.ok(graphService.runAlgorithm(algo, nodes, edges));
    }
}
