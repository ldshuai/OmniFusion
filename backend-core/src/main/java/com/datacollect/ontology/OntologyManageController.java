package com.datacollect.ontology;

import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.Result;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/ontology/manage")
public class OntologyManageController {
    private final OntologyManageService manageService;
    private final OntologyObjectService objectService;

    public OntologyManageController(OntologyManageService manageService, OntologyObjectService objectService) {
        this.manageService = manageService;
        this.objectService = objectService;
    }

    @GetMapping("/{ontologyId}/overview")
    public Result<Map<String, Object>> overview(@PathVariable Long ontologyId) {
        return Result.ok(manageService.getOverview(ontologyId));
    }

    @GetMapping("/object-types/{id}/archive")
    public Result<Map<String, Object>> objectTypeArchive(@PathVariable Long id) {
        return Result.ok(manageService.getObjectTypeArchive(id));
    }

    @GetMapping("/link-types/{id}/archive")
    public Result<Map<String, Object>> linkTypeArchive(@PathVariable Long id) {
        return Result.ok(manageService.getLinkTypeArchive(id));
    }

    @PutMapping("/object-types/{id}/cond-icons")
    public Result<Void> updateCondIcons(@PathVariable Long id, @RequestBody List<Map<String, Object>> rules) {
        manageService.updateCondIcons(id, rules);
        return Result.ok();
    }

    @GetMapping("/{ontologyId}/objects")
    public Result<Map<String, Object>> queryObjects(
            @PathVariable Long ontologyId,
            @RequestParam(required = false) Long objectTypeId,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String propKey,
            @RequestParam(required = false) String propVal,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return Result.ok(objectService.queryObjects(ontologyId, objectTypeId, keyword, propKey, propVal, page, pageSize));
    }

    @GetMapping("/{ontologyId}/links")
    public Result<Map<String, Object>> queryLinks(
            @PathVariable Long ontologyId,
            @RequestParam(required = false) Long linkTypeId,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return Result.ok(objectService.queryLinks(ontologyId, linkTypeId, keyword, page, pageSize));
    }

    @GetMapping("/{ontologyId}/properties")
    public Result<List<Map<String, Object>>> searchAllProperties(
            @PathVariable Long ontologyId,
            @RequestParam(required = false) String keyword) {
        return Result.ok(manageService.searchAllProperties(ontologyId, keyword));
    }

    @GetMapping("/{ontologyId}/shared-properties")
    public Result<List<Map<String, Object>>> sharedPropertiesWithStats(
            @PathVariable Long ontologyId,
            @RequestParam(required = false) String keyword) {
        return Result.ok(manageService.listSharedPropertiesWithStats(ontologyId, keyword));
    }

    // ==================== Python 本体函数 ====================
    @GetMapping("/{ontologyId}/functions")
    public Result<List<Map<String, Object>>> listFunctions(
            @PathVariable Long ontologyId,
            @RequestParam(required = false) String keyword) {
        return Result.ok(manageService.listFunctions(ontologyId, keyword));
    }

    @PostMapping("/functions/parse")
    public Result<Map<String, Object>> parseFunction(@RequestBody Map<String, String> body) {
        return Result.ok(manageService.parsePythonFunction(body.get("code")));
    }

    @PostMapping("/{ontologyId}/functions")
    public Result<Map<String, Object>> saveFunction(
            @PathVariable Long ontologyId,
            @RequestBody Map<String, Object> body,
            @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(manageService.saveFunction(ontologyId, body, user != null ? user.userId() : 1L));
    }

    @PutMapping("/functions/{id}/publish")
    public Result<Void> togglePublish(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        boolean published = Boolean.parseBoolean(String.valueOf(body.getOrDefault("published", true)));
        manageService.setFunctionPublished(id, published);
        return Result.ok();
    }

    @DeleteMapping("/functions/{id}")
    public Result<Void> deleteFunction(@PathVariable Long id) {
        manageService.deleteFunction(id);
        return Result.ok();
    }

    @PostMapping("/functions/{id}/execute")
    public Result<Map<String, Object>> executeFunction(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> args) {
        return Result.ok(manageService.executeFunction(id, args));
    }

    // ==================== 动作类型 ====================
    @GetMapping("/{ontologyId}/actions")
    public Result<List<Map<String, Object>>> listActions(@PathVariable Long ontologyId) {
        return Result.ok(manageService.listActions(ontologyId));
    }

    @PostMapping("/{ontologyId}/actions")
    public Result<Map<String, Long>> saveAction(@PathVariable Long ontologyId, @RequestBody Map<String, Object> body) {
        return Result.ok(Map.of("id", manageService.saveAction(ontologyId, body)));
    }

    @DeleteMapping("/actions/{id}")
    public Result<Void> deleteAction(@PathVariable Long id) {
        manageService.deleteAction(id);
        return Result.ok();
    }

    @PostMapping("/actions/{id}/execute")
    public Result<Map<String, Object>> executeAction(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> params) {
        return Result.ok(manageService.executeAction(id, params));
    }

    // ==================== 状态模型 ====================
    @GetMapping("/{ontologyId}/state-models")
    public Result<List<Map<String, Object>>> listStateModels(
            @PathVariable Long ontologyId,
            @RequestParam(required = false) String keyword) {
        return Result.ok(manageService.listStateModels(ontologyId, keyword));
    }

    @PostMapping("/{ontologyId}/state-models")
    public Result<Map<String, Long>> saveStateModel(@PathVariable Long ontologyId, @RequestBody Map<String, Object> body) {
        return Result.ok(Map.of("id", manageService.saveStateModel(ontologyId, body)));
    }

    @DeleteMapping("/state-models/{id}")
    public Result<Void> deleteStateModel(@PathVariable Long id) {
        manageService.deleteStateModel(id);
        return Result.ok();
    }
}
