package com.datacollect.etl;

import com.datacollect.common.BusinessException;
import com.datacollect.message.MessageService;
import com.datacollect.scheduler.TaskSchedulerService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

import static com.datacollect.etl.DagModels.*;

@Service
@Order(20)
public class EtlPipelineService implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final DuckDbEtlEngine engine;
    private final TaskSchedulerService schedulerService;
    private final MessageService messageService;

    public EtlPipelineService(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            DuckDbEtlEngine engine,
            TaskSchedulerService schedulerService,
            MessageService messageService) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.engine = engine;
        this.schedulerService = schedulerService;
        this.messageService = messageService;
    }

    @Override
    public void run(ApplicationArguments args) {
        // 自动注册一个开箱即用的示例整编流程，并恢复已启用的定时调度任务
        Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM etl_pipeline", Integer.class);
        if (cnt == null || cnt == 0) {
            List<Long> dsIds = jdbc.queryForList("SELECT id FROM ds_datasource ORDER BY id ASC LIMIT 1", Long.class);
            if (!dsIds.isEmpty()) {
                long dsId = dsIds.get(0);
                String sampleDag = """
                        {
                          "version": "1.0",
                          "nodes": [
                            {"id": "n1", "operatorKey": "table_input", "label": "表输入: 订单表", "position": {"x": 80, "y": 140}, "params": {"datasourceId": %d, "tableName": "demo_orders", "whereClause": ""}},
                            {"id": "n2", "operatorKey": "clean_fill", "label": "空值填充: 手机号", "position": {"x": 390, "y": 140}, "params": {"field": "phone", "fillValue": "13000000000"}},
                            {"id": "n3", "operatorKey": "sec_mask", "label": "数据脱敏: 手机号", "position": {"x": 700, "y": 140}, "params": {"field": "phone", "strategy": "PHONE"}},
                            {"id": "n4", "operatorKey": "agg_group", "label": "按地区汇总", "position": {"x": 1010, "y": 140}, "params": {"groupBy": "region", "aggExprs": "COUNT(*) AS order_cnt, SUM(amount) AS total_amount, AVG(amount) AS avg_amount"}},
                            {"id": "n5", "operatorKey": "table_output", "label": "表输出: 地区汇总表", "position": {"x": 1320, "y": 140}, "params": {"datasourceId": %d, "tableName": "etl_demo_region_summary", "writeMode": "OVERWRITE"}}
                          ],
                          "edges": [
                            {"id": "e1", "source": "n1", "target": "n2"},
                            {"id": "e2", "source": "n2", "target": "n3"},
                            {"id": "e3", "source": "n3", "target": "n4"},
                            {"id": "e4", "source": "n4", "target": "n5"}
                          ]
                        }
                        """.formatted(dsId, dsId);
                jdbc.update(
                        "INSERT INTO etl_pipeline (name, description, dag_json, schedule_type, enabled) VALUES (?, ?, CAST(? AS JSONB), 'MANUAL', FALSE)",
                        "订单清洗脱敏与地区汇总（示例）", "演示表输入→空值填充→手机号脱敏→地区聚合→表输出全链路", sampleDag);
            }
        }

        List<Map<String, Object>> scheduled = jdbc.queryForList(
                "SELECT id, schedule_type, schedule_expr FROM etl_pipeline WHERE enabled = TRUE AND schedule_type <> 'MANUAL'");
        for (Map<String, Object> row : scheduled) {
            try {
                schedulerService.scheduleEtlJob(
                        ((Number) row.get("id")).longValue(),
                        (String) row.get("schedule_type"),
                        (String) row.get("schedule_expr"),
                        true);
            } catch (Exception ignored) {
            }
        }
    }

    public List<Map<String, Object>> list() {
        return jdbc.queryForList(
                "SELECT id, name, description, schedule_type, schedule_expr, enabled, created_at, updated_at " +
                "FROM etl_pipeline ORDER BY id DESC");
    }

    public Map<String, Object> getById(Long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM etl_pipeline WHERE id = ?", id);
        if (rows.isEmpty()) throw new BusinessException(404, "整编流程不存在: " + id);
        Map<String, Object> rec = rows.get(0);
        try {
            rec.put("dag", objectMapper.readValue(rec.get("dag_json").toString(), DagDefinition.class));
        } catch (Exception e) {
            rec.put("dag", new DagDefinition("1.0", List.of(), List.of()));
        }
        return rec;
    }

    public Long create(String name, String description, DagDefinition dag, Long userId) {
        String dagJson = toJson(dag);
        return jdbc.queryForObject(
                "INSERT INTO etl_pipeline (name, description, dag_json, created_by) VALUES (?, ?, CAST(? AS JSONB), ?) RETURNING id",
                Long.class, name, description, dagJson, userId);
    }

    public void update(Long id, String name, String description, DagDefinition dag) {
        jdbc.update(
                "UPDATE etl_pipeline SET name=?, description=?, dag_json=CAST(? AS JSONB), updated_at=NOW() WHERE id=?",
                name, description, toJson(dag), id);
    }

    public void delete(Long id) {
        schedulerService.scheduleEtlJob(id, "MANUAL", null, false);
        jdbc.update("DELETE FROM etl_pipeline WHERE id = ?", id);
    }

    public void updateSchedule(Long id, String scheduleType, String scheduleExpr, boolean enabled) {
        jdbc.update(
                "UPDATE etl_pipeline SET schedule_type=?, schedule_expr=?, enabled=?, updated_at=NOW() WHERE id=?",
                scheduleType.toUpperCase(), scheduleExpr, enabled, id);
        schedulerService.scheduleEtlJob(id, scheduleType, scheduleExpr, enabled);
    }

    public RunResult executePipeline(Long pipelineId, String triggerType, Long parentInstanceId) {
        Map<String, Object> rec = getById(pipelineId);
        DagDefinition dag = (DagDefinition) rec.get("dag");
        Long createdBy = rec.get("created_by") != null ? ((Number) rec.get("created_by")).longValue() : 1L;

        Long instId = jdbc.queryForObject(
                "INSERT INTO task_instance (task_type, task_id, trigger_type, parent_inst_id, status, started_at) " +
                "VALUES ('ETL', ?, ?, ?, 'RUNNING', NOW()) RETURNING id",
                Long.class, pipelineId, triggerType, parentInstanceId);

        RunResult res = engine.execute(dag, false, 100, instId);

        long totalIn = res.nodes().isEmpty() ? 0 : res.nodes().get(0).outRows();
        long totalOut = res.nodes().isEmpty() ? 0 : res.nodes().get(res.nodes().size() - 1).outRows();

        for (NodeExecutionResult n : res.nodes()) {
            jdbc.update(
                    "INSERT INTO task_node_log (instance_id, node_id, node_name, operator_key, status, in_rows, out_rows, log_text, error_detail, started_at, finished_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NOW(), NOW())",
                    instId, n.nodeId(), n.nodeLabel(), n.operatorKey(), n.status(),
                    n.inRows(), n.outRows(), n.log(), n.error());
        }

        jdbc.update(
                "UPDATE task_instance SET status=?, input_rows=?, output_rows=?, error_message=?, finished_at=NOW() WHERE id=?",
                res.success() ? "SUCCESS" : "FAILED", totalIn, totalOut, res.errorMessage(), instId);

        if (!res.success()) {
            messageService.send(createdBy, "TASK_EVENT", "ERROR",
                    "整编任务执行失败: " + rec.get("name"),
                    res.errorMessage(), "ETL", pipelineId);
        }
        return res;
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new BusinessException("DAG 序列化失败: " + e.getMessage());
        }
    }
}
