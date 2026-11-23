package com.datacollect.explore;

import com.datacollect.common.Result;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/explore")
public class ObjectExploreController {
    private final ObjectExploreService exploreService;

    public ObjectExploreController(ObjectExploreService exploreService) {
        this.exploreService = exploreService;
    }

    @PostMapping("/{ontologyId}/search")
    public Result<Map<String, Object>> search(@PathVariable Long ontologyId, @RequestBody(required = false) Map<String, Object> req) {
        return Result.ok(exploreService.search(ontologyId, req));
    }

    @PostMapping("/{ontologyId}/chart")
    public Result<Map<String, Object>> chart(@PathVariable Long ontologyId, @RequestBody(required = false) Map<String, Object> req) {
        return Result.ok(exploreService.aggregateChart(ontologyId, req));
    }

    @GetMapping("/{ontologyId}/profile/{instanceId}")
    public Result<Map<String, Object>> profile(@PathVariable Long ontologyId, @PathVariable Long instanceId) {
        return Result.ok(exploreService.getHolographicProfile(ontologyId, instanceId));
    }

    @PutMapping("/{ontologyId}/profile/{instanceId}")
    public Result<Map<String, Object>> updateProfile(@PathVariable Long ontologyId, @PathVariable Long instanceId,
                                                     @RequestBody Map<String, Object> body) {
        return Result.ok(exploreService.updateHolographicProfile(ontologyId, instanceId, body));
    }
}
