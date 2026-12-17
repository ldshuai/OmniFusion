package com.datacollect.spider;

import com.datacollect.common.BusinessException;
import com.datacollect.scheduler.TaskSchedulerService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;

@Service
@Order(40)
public class SpiderService implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final TaskSchedulerService schedulerService;
    private final String pythonServiceUrl;
    private final String internalToken;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public SpiderService(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            TaskSchedulerService schedulerService,
            @Value("${dc.internal.python-service-url:http://localhost:18000}") String pythonServiceUrl,
            @Value("${dc.internal.token:dc-internal-secret-2026}") String internalToken) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.schedulerService = schedulerService;
        this.pythonServiceUrl = pythonServiceUrl.replaceAll("/+$", "");
        this.internalToken = internalToken;
    }

    @Override
    public void run(ApplicationArguments args) {
        Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM spider_flow", Integer.class);
        if (cnt == null || cnt == 0) {
            List<Long> dsIds = jdbc.queryForList("SELECT id FROM ds_datasource ORDER BY id ASC LIMIT 1", Long.class);
            long dsId = dsIds.isEmpty() ? 1L : dsIds.get(0);
            String sampleFlow = """
                    {
                      "version": "1.0",
                      "nodes": [
                        {"id": "sp_start", "type": "START", "label": "开始", "position": {"x": 80, "y": 150}, "params": {}},
                        {"id": "sp_init_tbl", "type": "SQL", "label": "初始化目标表", "position": {"x": 380, "y": 150}, "params": {"datasourceId": %d, "sql": "CREATE TABLE IF NOT EXISTS spider_demo_news (id BIGSERIAL PRIMARY KEY, page_no INT, title TEXT, crawled_at TIMESTAMPTZ DEFAULT NOW())"}},
                        {"id": "sp_loop", "type": "LOOP", "label": "分页循环 (1..2)", "position": {"x": 680, "y": 120}, "params": {"mode": "RANGE", "varName": "page", "start": 1, "end": 2}},
                        {"id": "sp_crawl", "type": "CRAWL", "label": "HTTP爬取资讯页", "position": {"x": 1000, "y": 60}, "params": {"method": "GET", "url": "http://localhost:8000/demo-site/news?p={{page}}", "headers": {"User-Agent": "DataCollectSpider/1.0"}, "bodyType": "NONE", "delayMs": 100, "timeoutSec": 10, "retries": 2, "dedupUrl": true, "verifyTls": true, "extractors": [{"name": "titles", "mode": "CSS", "expr": ".news-title::text", "multiple": true}]}},
                        {"id": "sp_sql", "type": "SQL", "label": "批量写入PostgreSQL", "position": {"x": 1310, "y": 60}, "params": {"datasourceId": %d, "iterateVar": "titles", "sql": "INSERT INTO spider_demo_news (page_no, title) VALUES ({{page}}, '{{item}}')"}},
                        {"id": "sp_end", "type": "END", "label": "等待结束", "position": {"x": 1000, "y": 230}, "params": {}}
                      ],
                      "edges": [
                        {"id": "se1", "source": "sp_start", "target": "sp_init_tbl"},
                        {"id": "se2", "source": "sp_init_tbl", "target": "sp_loop"},
                        {"id": "se3", "source": "sp_loop", "target": "sp_crawl", "branch": "BODY"},
                        {"id": "se4", "source": "sp_crawl", "target": "sp_sql", "condition": "{{len(titles) > 0}}"},
                        {"id": "se5", "source": "sp_loop", "target": "sp_end", "branch": "DONE"}
                      ]
                    }
                    """.formatted(dsId, dsId);
            jdbc.update(
                    "INSERT INTO spider_flow (name, description, flow_json, schedule_type, enabled) VALUES (?, ?, CAST(? AS JSONB), 'MANUAL', FALSE)",
                    "分页循环抓取行业资讯并入库（示例）", "演示开始→初始化表→分页循环→CSS批量提取→条件流转→回调Java数据源入库", sampleFlow);
        }

        List<Map<String, Object>> scheduled = jdbc.queryForList(
                "SELECT id, schedule_type, schedule_expr FROM spider_flow WHERE enabled = TRUE AND schedule_type <> 'MANUAL'");
        for (Map<String, Object> row : scheduled) {
            try {
                schedulerService.scheduleSpiderJob(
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
                "SELECT id, name, description, schedule_type, schedule_expr, enabled, created_at, updated_at FROM spider_flow ORDER BY id DESC");
    }

    public Map<String, Object> getById(Long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM spider_flow WHERE id = ?", id);
        if (rows.isEmpty()) throw new BusinessException(404, "爬虫流程不存在: " + id);
        Map<String, Object> rec = rows.get(0);
        try {
            rec.put("flow", objectMapper.readValue(rec.get("flow_json").toString(), new TypeReference<Map<String, Object>>() {}));
        } catch (Exception e) {
            rec.put("flow", Map.of("version", "1.0", "nodes", List.of(), "edges", List.of()));
        }
        return rec;
    }

    public Long create(String name, String description, Map<String, Object> flow, Long userId) {
        return jdbc.queryForObject(
                "INSERT INTO spider_flow (name, description, flow_json, created_by) VALUES (?, ?, CAST(? AS JSONB), ?) RETURNING id",
                Long.class, name, description, toJson(flow), userId);
    }

    public void update(Long id, String name, String description, Map<String, Object> flow) {
        jdbc.update("UPDATE spider_flow SET name=?, description=?, flow_json=CAST(? AS JSONB), updated_at=NOW() WHERE id=?",
                name, description, toJson(flow), id);
    }

    public void delete(Long id) {
        schedulerService.scheduleSpiderJob(id, "MANUAL", null, false);
        jdbc.update("DELETE FROM spider_flow WHERE id = ?", id);
    }

    public void updateSchedule(Long id, String scheduleType, String scheduleExpr, boolean enabled) {
        jdbc.update(
                "UPDATE spider_flow SET schedule_type=?, schedule_expr=?, enabled=?, updated_at=NOW() WHERE id=?",
                scheduleType.toUpperCase(), scheduleExpr, enabled, id);
        schedulerService.scheduleSpiderJob(id, scheduleType, scheduleExpr, enabled);
    }

    public Map<String, Object> debugFlow(Map<String, Object> flow) {
        return callPythonSpider(null, flow, true);
    }

    public Map<String, Object> runFlow(Long flowId) {
        return runFlow(flowId, "MANUAL", null);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> runFlow(Long flowId, String triggerType, Long parentInstanceId) {
        Map<String, Object> rec = getById(flowId);
        Map<String, Object> flow = (Map<String, Object>) rec.get("flow");

        Long instId = jdbc.queryForObject(
                "INSERT INTO task_instance (task_type, task_id, trigger_type, parent_inst_id, status, started_at) VALUES ('SPIDER', ?, ?, ?, 'RUNNING', NOW()) RETURNING id",
                Long.class, flowId, triggerType, parentInstanceId);

        Map<String, Object> pyRes = callPythonSpider(instId, flow, false);
        boolean ok = Boolean.TRUE.equals(pyRes.get("success"));
        List<Map<String, Object>> logs = (List<Map<String, Object>>) pyRes.getOrDefault("logs", List.of());
        List<Map<String, Object>> outputs = (List<Map<String, Object>>) pyRes.getOrDefault("outputs", List.of());

        for (Map<String, Object> lg : logs) {
            jdbc.update(
                    "INSERT INTO task_node_log (instance_id, node_id, node_name, operator_key, status, in_rows, out_rows, log_text, error_detail, started_at, finished_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NOW(), NOW()) " +
                    "ON CONFLICT (instance_id, node_id) DO UPDATE SET " +
                    "in_rows=task_node_log.in_rows + EXCLUDED.in_rows, out_rows=task_node_log.out_rows + EXCLUDED.out_rows, " +
                    "log_text=concat_ws(chr(10), task_node_log.log_text, EXCLUDED.log_text), " +
                    "status=EXCLUDED.status, error_detail=EXCLUDED.error_detail, finished_at=NOW()",
                    instId, lg.get("nodeId"), lg.get("nodeName"), lg.get("operatorKey"), lg.get("status"),
                    lg.getOrDefault("inRows", 0), lg.getOrDefault("outRows", 0), lg.get("log"), lg.get("error"));
        }

        jdbc.update(
                "UPDATE task_instance SET status=?, output_rows=?, error_message=?, finished_at=NOW() WHERE id=?",
                ok ? "SUCCESS" : "FAILED", outputs.size(), pyRes.get("error"), instId);

        Map<String, Object> result = new LinkedHashMap<>(pyRes);
        result.put("instanceId", instId);
        return result;
    }

    private Map<String, Object> callPythonSpider(Long instanceId, Map<String, Object> flow, boolean dryRun) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("instance_id", instanceId);
            payload.put("flow_json", flow);
            payload.put("dry_run", dryRun);
            HttpResponse<String> resp = httpClient.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create(pythonServiceUrl + "/internal/spider/run"))
                            .header("Content-Type", "application/json")
                            .header("X-Internal-Token", internalToken)
                            .timeout(Duration.ofSeconds(120))
                            .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 300) {
                throw new BusinessException("Python 爬虫引擎调用失败: " + resp.body());
            }
            return objectMapper.readValue(resp.body(), new TypeReference<>() {});
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("调用 Python 爬虫引擎异常: " + e.getMessage());
        }
    }

    private String toJson(Object o) {
        try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "{}"; }
    }
}
