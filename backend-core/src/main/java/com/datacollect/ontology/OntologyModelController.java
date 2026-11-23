package com.datacollect.ontology;

import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.Result;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/ontology")
public class OntologyModelController {
    private final OntologyModelService modelService;

    public OntologyModelController(OntologyModelService modelService) {
        this.modelService = modelService;
    }

    @GetMapping("/ontologies")
    public Result<List<Map<String, Object>>> listOntologies() {
        return Result.ok(modelService.listOntologies());
    }

    @PostMapping("/ontologies")
    public Result<Map<String, Long>> createOntology(@RequestBody Map<String, String> body, @AuthenticationPrincipal AuthPrincipal user) {
        Long id = modelService.createOntology(body.get("code"), body.get("name"), body.getOrDefault("description", ""), user != null ? user.userId() : 1L);
        return Result.ok(Map.of("id", id));
    }

    @DeleteMapping("/ontologies/{id}")
    public Result<Void> deleteOntology(@PathVariable Long id) {
        modelService.deleteOntology(id);
        return Result.ok();
    }

    @GetMapping("/ontologies/{id}/model")
    public Result<Map<String, Object>> getModel(@PathVariable Long id, @RequestParam(required = false) String keyword) {
        return Result.ok(modelService.getFullModel(id, keyword));
    }

    @PutMapping("/ontologies/{id}/layout")
    public Result<Void> saveLayout(@PathVariable Long id, @RequestBody Map<String, Object> layout) {
        modelService.saveLayout(id, layout);
        return Result.ok();
    }

    @PostMapping("/ontologies/{id}/groups")
    public Result<Map<String, Long>> createGroup(@PathVariable Long id, @RequestBody Map<String, String> body) {
        return Result.ok(Map.of("id", modelService.createGroup(id, body.get("name"))));
    }

    @DeleteMapping("/groups/{id}")
    public Result<Void> deleteGroup(@PathVariable Long id) {
        modelService.deleteGroup(id);
        return Result.ok();
    }

    @PostMapping("/ontologies/{id}/mirrors")
    public Result<Map<String, Long>> createMirror(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        Long mid = modelService.createMirror(
                id,
                Long.parseLong(body.get("objectTypeId").toString()),
                Long.parseLong(body.get("targetGroupId").toString()),
                (String) body.get("aliasName"));
        return Result.ok(Map.of("id", mid));
    }

    @DeleteMapping("/mirrors/{id}")
    public Result<Void> deleteMirror(@PathVariable Long id) {
        modelService.deleteMirror(id);
        return Result.ok();
    }

    @PostMapping("/ontologies/{id}/object-types")
    public Result<Map<String, Long>> createObjectType(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        return Result.ok(Map.of("id", modelService.createObjectType(id, body)));
    }

    @PutMapping("/object-types/{id}")
    public Result<Void> updateObjectType(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        modelService.updateObjectType(id, body);
        return Result.ok();
    }

    @DeleteMapping("/object-types/{id}")
    public Result<Void> deleteObjectType(@PathVariable Long id) {
        modelService.deleteObjectType(id);
        return Result.ok();
    }

    @PostMapping("/ontologies/{id}/link-types")
    public Result<Map<String, Long>> createLinkType(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        return Result.ok(Map.of("id", modelService.createLinkType(id, body)));
    }

    @PutMapping("/link-types/{id}")
    public Result<Void> updateLinkType(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        modelService.updateLinkType(id, body);
        return Result.ok();
    }

    @DeleteMapping("/link-types/{id}")
    public Result<Void> deleteLinkType(@PathVariable Long id) {
        modelService.deleteLinkType(id);
        return Result.ok();
    }

    @PostMapping("/ontologies/{id}/shared-properties")
    public Result<Map<String, Long>> createSharedProp(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        return Result.ok(Map.of("id", modelService.createSharedProperty(id, body)));
    }

    @DeleteMapping("/shared-properties/{id}")
    public Result<Void> deleteSharedProp(@PathVariable Long id) {
        modelService.deleteSharedProperty(id);
        return Result.ok();
    }

    @GetMapping("/ontologies/{ontologyId}/shared-properties/{spId}/stats")
    public Result<Map<String, Object>> sharedPropStats(@PathVariable Long ontologyId, @PathVariable Long spId) {
        return Result.ok(modelService.sharedPropertyStats(ontologyId, spId));
    }
}
