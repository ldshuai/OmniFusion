package com.datacollect.bi;

import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.Result;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/bi")
public class BiController {
    private final BiService biService;

    public BiController(BiService biService) {
        this.biService = biService;
    }

    @GetMapping("/folders")
    public Result<List<Map<String, Object>>> listFolders() {
        return Result.ok(biService.listFolders());
    }

    @PostMapping("/folders")
    public Result<Map<String, Long>> createFolder(@RequestBody Map<String, Object> body) {
        Long parentId = body.get("parentId") != null && !body.get("parentId").toString().isBlank()
                ? Long.parseLong(body.get("parentId").toString()) : null;
        return Result.ok(Map.of("id", biService.createFolder(String.valueOf(body.get("name")), parentId)));
    }

    @DeleteMapping("/folders/{id}")
    public Result<Void> deleteFolder(@PathVariable Long id) {
        biService.deleteFolder(id);
        return Result.ok();
    }

    @GetMapping("/datasets")
    public Result<List<Map<String, Object>>> listDatasets(@RequestParam(required = false) Long folderId) {
        return Result.ok(biService.listDatasets(folderId));
    }

    @PostMapping("/datasets")
    public Result<Map<String, Long>> saveDataset(@RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(Map.of("id", biService.saveDataset(body, user != null ? user.userId() : 1L)));
    }

    @PutMapping("/datasets/{id}/rename")
    public Result<Void> renameDataset(@PathVariable Long id, @RequestBody Map<String, String> body) {
        biService.renameDataset(id, body.get("name"));
        return Result.ok();
    }

    @PutMapping("/datasets/{id}/move")
    public Result<Void> moveDataset(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        Long folderId = body.get("folderId") != null && !body.get("folderId").toString().isBlank()
                ? Long.parseLong(body.get("folderId").toString()) : null;
        biService.moveDataset(id, folderId);
        return Result.ok();
    }

    @PostMapping("/datasets/{id}/copy")
    public Result<Map<String, Long>> copyDataset(@PathVariable Long id, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(Map.of("id", biService.copyDataset(id, user != null ? user.userId() : 1L)));
    }

    @DeleteMapping("/datasets/{id}")
    public Result<Void> deleteDataset(@PathVariable Long id) {
        biService.deleteDataset(id);
        return Result.ok();
    }

    @GetMapping("/datasets/{id}/preview")
    public Result<Map<String, Object>> previewDataset(@PathVariable Long id, @RequestParam(defaultValue = "50") int limit) {
        return Result.ok(biService.previewDataset(id, limit));
    }

    @PostMapping("/query")
    public Result<Map<String, Object>> queryWidget(@RequestBody Map<String, Object> spec) {
        return Result.ok(biService.queryWidgetData(spec));
    }

    @GetMapping("/dashboards")
    public Result<List<Map<String, Object>>> listDashboards() {
        return Result.ok(biService.listDashboards());
    }

    @PostMapping("/dashboards")
    public Result<Map<String, Long>> saveDashboard(@RequestBody Map<String, Object> body, @AuthenticationPrincipal AuthPrincipal user) {
        return Result.ok(Map.of("id", biService.saveDashboard(body, user != null ? user.userId() : 1L)));
    }

    @DeleteMapping("/dashboards/{id}")
    public Result<Void> deleteDashboard(@PathVariable Long id) {
        biService.deleteDashboard(id);
        return Result.ok();
    }
}
