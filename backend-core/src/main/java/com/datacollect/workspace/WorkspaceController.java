package com.datacollect.workspace;

import com.datacollect.common.Result;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/workspaces")
public class WorkspaceController {

    private final WorkspaceService workspaceService;

    public WorkspaceController(WorkspaceService workspaceService) {
        this.workspaceService = workspaceService;
    }

    @GetMapping
    public Result<List<Map<String, Object>>> list() {
        return Result.ok(workspaceService.listWorkspaces());
    }

    @GetMapping("/{id}/model")
    public Result<Map<String, Object>> model(@PathVariable Long id) {
        return Result.ok(workspaceService.getWorkspaceModel(id));
    }
}
