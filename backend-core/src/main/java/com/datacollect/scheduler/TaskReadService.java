package com.datacollect.scheduler;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 任务实例与节点日志只读查询服务（按 Java方法映射.md 提取，供 P12 ops_* MCP 工具复用）。
 */
@Service
public class TaskReadService {

    private final JdbcTemplate jdbc;

    public TaskReadService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Map<String, Object>> listInstances(String status, String taskType, int limit) {
        return listInstances(status, taskType, null, limit);
    }

    public List<Map<String, Object>> listInstances(String status, String taskType, Long taskId, int limit) {
        StringBuilder sql = new StringBuilder(
                "SELECT id, task_type, task_id, status, trigger_type, input_rows, output_rows, engine_used, flink_job_id, error_message, started_at, finished_at " +
                "FROM task_instance WHERE 1=1 "
        );
        List<Object> params = new ArrayList<>();
        if (status != null && !status.isBlank()) {
            sql.append("AND UPPER(status) = ? ");
            params.add(status.trim().toUpperCase());
        }
        if (taskType != null && !taskType.isBlank()) {
            sql.append("AND UPPER(task_type) = ? ");
            params.add(taskType.trim().toUpperCase());
        }
        if (taskId != null) {
            sql.append("AND task_id = ? ");
            params.add(taskId);
        }
        sql.append("ORDER BY started_at DESC, id DESC LIMIT ?");
        params.add(Math.min(100, Math.max(1, limit)));
        return jdbc.queryForList(sql.toString(), params.toArray());
    }

    public List<Map<String, Object>> getNodeLogs(Long instanceId) {
        return jdbc.queryForList(
                "SELECT id, instance_id, node_id, node_name, operator_key, status, in_rows, out_rows, error_detail, log_text, started_at, finished_at " +
                "FROM task_node_log WHERE instance_id = ? ORDER BY id ASC",
                instanceId
        );
    }

    public Long findInstanceIdByNodeLogId(Long nodeLogId) {
        List<Long> rows = jdbc.queryForList(
                "SELECT instance_id FROM task_node_log WHERE id = ? LIMIT 1",
                Long.class,
                nodeLogId
        );
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> getInstance(Long instanceId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, task_type, task_id, status, trigger_type, input_rows, output_rows, engine_used, flink_job_id, error_message, started_at, finished_at " +
                "FROM task_instance WHERE id = ? LIMIT 1",
                instanceId
        );
        return rows.isEmpty() ? null : rows.get(0);
    }

    public java.util.Optional<TaskInstanceTerminalEvent> probeTerminalEvent(Long instanceId) {
        Map<String, Object> row = getInstance(instanceId);
        if (row == null) return java.util.Optional.empty();
        String st = String.valueOf(row.getOrDefault("status", "")).trim().toUpperCase();
        if (!"SUCCESS".equals(st) && !"SUCCEEDED".equals(st) && !"FAILED".equals(st) && !"CANCELED".equals(st) && !"CANCELLED".equals(st)) {
            return java.util.Optional.empty();
        }
        String taskType = String.valueOf(row.getOrDefault("task_type", ""));
        Long taskId = row.get("task_id") instanceof Number n ? n.longValue() : null;
        long inRows = row.get("input_rows") instanceof Number n ? n.longValue() : 0L;
        long outRows = row.get("output_rows") instanceof Number n ? n.longValue() : 0L;
        String err = row.get("error_message") == null ? null : String.valueOf(row.get("error_message"));
        return java.util.Optional.of(new TaskInstanceTerminalEvent(
                instanceId, taskType, taskId, taskType + "#" + taskId, st, inRows, outRows, err, null));
    }
}
