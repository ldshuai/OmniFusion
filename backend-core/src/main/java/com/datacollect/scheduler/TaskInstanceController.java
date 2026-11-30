package com.datacollect.scheduler;

import com.datacollect.common.BusinessException;
import com.datacollect.common.Result;
import com.datacollect.etl.EtlPipelineService;
import com.datacollect.spider.SpiderService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/tasks")
public class TaskInstanceController {
    private final JdbcTemplate jdbc;
    private final EtlPipelineService etlPipelineService;
    private final SpiderService spiderService;

    public TaskInstanceController(JdbcTemplate jdbc, EtlPipelineService etlPipelineService, SpiderService spiderService) {
        this.jdbc = jdbc;
        this.etlPipelineService = etlPipelineService;
        this.spiderService = spiderService;
    }

    @GetMapping("/instances")
    public Result<List<Map<String, Object>>> listInstances(
            @RequestParam(required = false) String taskType,
            @RequestParam(required = false) Long taskId) {
        StringBuilder sql = new StringBuilder("SELECT * FROM task_instance WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (taskType != null && !taskType.isBlank()) {
            sql.append(" AND task_type = ?");
            args.add(taskType.toUpperCase());
        }
        if (taskId != null) {
            sql.append(" AND task_id = ?");
            args.add(taskId);
        }
        sql.append(" ORDER BY created_at DESC LIMIT 100");
        return Result.ok(jdbc.queryForList(sql.toString(), args.toArray()));
    }

    @GetMapping("/instances/{id}/logs")
    public Result<List<Map<String, Object>>> nodeLogs(@PathVariable Long id) {
        return Result.ok(jdbc.queryForList(
                "SELECT * FROM task_node_log WHERE instance_id = ? ORDER BY id ASC", id));
    }

    @PostMapping("/instances/{id}/rerun")
    public Result<Object> rerun(@PathVariable Long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT task_type, task_id FROM task_instance WHERE id = ?", id);
        if (rows.isEmpty()) {
            throw new BusinessException(404, "任务实例不存在: " + id);
        }
        String type = (String) rows.get(0).get("task_type");
        Long taskId = ((Number) rows.get(0).get("task_id")).longValue();
        if ("ETL".equalsIgnoreCase(type)) {
            return Result.ok(etlPipelineService.executePipeline(taskId, "RERUN", id));
        }
        if ("SPIDER".equalsIgnoreCase(type)) {
            return Result.ok(spiderService.runFlow(taskId, "RERUN", id));
        }
        throw new BusinessException("暂不支持该类型任务重跑: " + type);
    }
}
