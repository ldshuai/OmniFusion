package com.datacollect.governance.mcp.tools;

import com.datacollect.common.BusinessException;
import com.datacollect.etl.DagModels;
import com.datacollect.etl.DagValidator;
import com.datacollect.etl.EtlPipelineService;
import com.datacollect.etl.GraphPatchService;
import com.datacollect.etl.OperatorRegistry;
import com.datacollect.governance.mcp.ToolRegistry;
import com.datacollect.quality.QualityService;
import com.datacollect.spider.SpiderService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * P08：离线 ETL 编排、校验、创建、运行与调度 MCP 工具适配（core slice）。
 * 注：etl_list_operators 已在 ProbeGovernanceTools 中注册。
 */
@Component
public class EtlAndOpsTools {

    private final ToolRegistry registry;
    private final EtlPipelineService etlService;
    private final SpiderService spiderService;
    private final QualityService qualityService;
    private final OperatorRegistry operatorRegistry;
    private final DagValidator dagValidator;
    private final GraphPatchService graphPatchService;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public EtlAndOpsTools(
            ToolRegistry registry,
            EtlPipelineService etlService,
            SpiderService spiderService,
            QualityService qualityService,
            OperatorRegistry operatorRegistry,
            DagValidator dagValidator,
            GraphPatchService graphPatchService,
            JdbcTemplate jdbc,
            ObjectMapper objectMapper
    ) {
        this.registry = registry;
        this.etlService = etlService;
        this.spiderService = spiderService;
        this.qualityService = qualityService;
        this.operatorRegistry = operatorRegistry;
        this.dagValidator = dagValidator;
        this.graphPatchService = graphPatchService;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void register() {
        registry.registerHandler("etl_list_pipelines", (ctx, args) -> {
            List<Map<String, Object>> items = etlService.list();
            return Map.of("items", items, "count", items.size());
        });

        registry.registerHandler("etl_get_pipeline", (ctx, args) ->
                etlService.getById(reqLong(args, "id")));

        registry.registerHandler("etl_validate_pipeline", (ctx, args) -> {
            DagModels.DagDefinition dag = graphPatchService.resolveDag(ctx.ownerId(), reqStr(args, "dagRef"));
            return dagValidator.validate(dag);
        });

        registry.registerHandler("etl_create_pipeline", (ctx, args) -> {
            String name = reqStr(args, "name");
            String desc = optStr(args, "description");
            String engineMode = optStr(args, "engineMode");
            DagModels.DagDefinition dag = graphPatchService.resolveDag(ctx.ownerId(), reqStr(args, "dagRef"));
            Long id = etlService.create(name, desc == null ? "" : desc, dag, engineMode == null ? "AUTO" : engineMode, ctx.ownerId());
            return Map.of("id", id, "name", name);
        });

        registry.registerHandler("etl_delete_pipeline", (ctx, args) -> {
            long id = reqLong(args, "id");
            etlService.delete(id);
            return Map.of("id", id, "deleted", true);
        });

        registry.registerHandler("etl_run_pipeline", (ctx, args) -> {
            long id = reqLong(args, "id");
            DagModels.RunResult res = etlService.executePipeline(id, "ASSISTANT", null);
            String st = res.status() == null ? "" : res.status().toUpperCase();
            Map<String, Object> data = new java.util.LinkedHashMap<>();
            data.put("pipelineId", id);
            if (res.instanceId() != null) {
                data.put("instanceRef", "task:" + res.instanceId());
            }
            data.put("result", res);
            if ("RUNNING".equals(st) || "SUBMITTED".equals(st) || "PENDING".equals(st) || "ACCEPTED".equals(st)) {
                return Map.of("status", "accepted", "data", data);
            }
            if (!res.success()) {
                String msg = res.errorMessage() != null && !res.errorMessage().isBlank()
                        ? res.errorMessage() : "离线 ETL 执行失败";
                throw new BusinessException(422, msg);
            }
            return data;
        });

        registry.registerHandler("etl_schedule_pipeline", (ctx, args) -> {
            long id = reqLong(args, "id");
            String type = reqStr(args, "scheduleType");
            String expr = optStr(args, "scheduleExpr");
            boolean enabled = Boolean.TRUE.equals(args.get("enabled"));
            etlService.updateSchedule(id, type, expr, enabled);
            return Map.of("id", id, "scheduleType", type, "enabled", enabled);
        });

        registry.registerHandler("etl_get_operator_schema", (ctx, args) -> {
            String key = reqStr(args, "operatorKey");
            return operatorRegistry.listAll().stream()
                    .filter(o -> o.operatorKey().equals(key))
                    .findFirst()
                    .<Object>map(o -> Map.of(
                            "operatorKey", o.operatorKey(),
                            "name", o.name(),
                            "category", o.category(),
                            "engines", o.supportedEngines(),
                            "supportsPreview", o.supportsPreview(),
                            "description", o.description(),
                            "paramSchema", o.paramSchema()
                    ))
                    .orElseThrow(() -> new IllegalArgumentException("未找到算子: " + key));
        });

        registry.registerHandler("etl_update_pipeline", (ctx, args) -> {
            long id = reqLong(args, "id");
            String name = reqStr(args, "name");
            String desc = optStr(args, "description");
            String engineMode = optStr(args, "engineMode");
            DagModels.DagDefinition dag = graphPatchService.resolveDag(ctx.ownerId(), reqStr(args, "dagRef"));
            var patch = objectMapper.valueToTree(dag);
            etlService.updateChecked(id, name, desc == null ? "" : desc, patch, engineMode, reqStr(args,"expectedVersion"));
            return Map.of("id", id, "updated", true);
        });

        registry.registerHandler("ops_rerun", (ctx, args) -> {
            long instanceId = reqLong(args, "id");
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT task_type, task_id FROM task_instance WHERE id = ?", instanceId);
            if (rows.isEmpty()) throw new BusinessException(404, "未找到任务实例: " + instanceId);
            String type = String.valueOf(rows.get(0).get("task_type")).toUpperCase();
            long refId = ((Number) rows.get(0).get("task_id")).longValue();
            if ("ETL".equals(type)) {
                var res = etlService.executePipeline(refId, "RERUN", instanceId);
                Map<String, Object> out = new java.util.LinkedHashMap<>();
                out.put("instanceId", instanceId);
                out.put("taskType", "ETL");
                if (res.instanceId() != null) out.put("instanceRef", "task:" + res.instanceId());
                out.put("result", res);
                return out;
            }
            if ("SPIDER".equals(type)) {
                var res = spiderService.runFlow(refId, "RERUN", instanceId);
                return Map.of("instanceId", instanceId, "taskType", "SPIDER", "result", res);
            }
            if ("QUALITY".equals(type)) {
                var res = qualityService.runPlan(refId, "RERUN");
                return Map.of("instanceId", instanceId, "taskType", "QUALITY", "result", res);
            }
            throw new BusinessException(400, "暂不支持重跑的任务类型: " + type);
        });
    }

    private static long reqLong(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null) throw new IllegalArgumentException("缺少必填参数: " + key);
        return v instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(v));
    }

    private static String reqStr(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null || String.valueOf(v).isBlank()) throw new IllegalArgumentException("缺少必填参数: " + key);
        return String.valueOf(v).trim();
    }

    private static String optStr(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null || String.valueOf(v).isBlank()) return null;
        return String.valueOf(v).trim();
    }
}
