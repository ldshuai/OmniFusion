package com.datacollect.governance.mcp.tools;

import com.datacollect.common.BusinessException;
import com.datacollect.etl.DagModels;
import com.datacollect.etl.DagValidator;
import com.datacollect.etl.EtlOperatorMeta;
import com.datacollect.etl.EtlPipelineService;
import com.datacollect.etl.GraphPatchService;
import com.datacollect.etl.OperatorRegistry;
import com.datacollect.governance.mcp.ToolRegistry;
import com.datacollect.quality.QualityService;
import com.datacollect.scheduler.TaskInstanceEventBus;
import com.datacollect.scheduler.TaskInstanceTerminalEvent;
import com.datacollect.scheduler.TaskReadService;
import com.datacollect.spider.SpiderService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.*;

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
    private final TaskInstanceEventBus taskInstanceEventBus;
    private final TaskReadService taskReadService;

    public EtlAndOpsTools(
            ToolRegistry registry,
            EtlPipelineService etlService,
            SpiderService spiderService,
            QualityService qualityService,
            OperatorRegistry operatorRegistry,
            DagValidator dagValidator,
            GraphPatchService graphPatchService,
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            TaskInstanceEventBus taskInstanceEventBus,
            TaskReadService taskReadService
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
        this.taskInstanceEventBus = taskInstanceEventBus;
        this.taskReadService = taskReadService;
    }

    @PostConstruct
    public void register() {
        registry.registerHandler("etl_list_pipelines", (ctx, args) -> {
            String kw = optStr(args, "keyword");
            String kwLower = kw == null ? null : kw.toLowerCase(Locale.ROOT);
            int limit = args.get("limit") instanceof Number n ? Math.min(100, Math.max(1, n.intValue())) : 20;
            List<Map<String, Object>> all = etlService.list();
            List<Map<String, Object>> slim = new ArrayList<>();
            for (Map<String, Object> row : all) {
                String name = String.valueOf(row.getOrDefault("name", ""));
                String desc = String.valueOf(row.getOrDefault("description", ""));
                if (kwLower != null && !(name + " " + desc).toLowerCase(Locale.ROOT).contains(kwLower)) {
                    continue;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", row.get("id"));
                item.put("name", name);
                if (row.get("engine_mode") != null) item.put("engine_mode", row.get("engine_mode"));
                if (row.get("enabled") != null) item.put("enabled", row.get("enabled"));
                if (row.get("schedule_type") != null) item.put("schedule_type", row.get("schedule_type"));
                if (!desc.isBlank()) {
                    item.put("description", desc.length() > 80 ? desc.substring(0, 80) + "…" : desc);
                }
                slim.add(item);
                if (slim.size() >= limit) break;
            }
            return Map.of("items", slim, "count", slim.size(), "total", all.size());
        });

        registry.registerHandler("etl_get_pipeline", (ctx, args) -> {
            Map<String, Object> raw = etlService.getById(reqLong(args, "id"));
            return stripPipelinePositions(raw);
        });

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
            int waitSeconds = parseWaitSeconds(args, 25);
            DagModels.RunResult res = etlService.executePipeline(id, "ASSISTANT", null);
            String st = res.status() == null ? "" : res.status().toUpperCase();
            Map<String, Object> data = new java.util.LinkedHashMap<>();
            data.put("pipelineId", id);
            if (res.instanceId() != null) {
                data.put("instanceRef", "task:" + res.instanceId());
                data.put("instanceId", res.instanceId());
            }
            if ("RUNNING".equals(st) || "SUBMITTED".equals(st) || "PENDING".equals(st) || "ACCEPTED".equals(st)) {
                if (res.instanceId() != null && waitSeconds > 0) {
                    Optional<TaskInstanceTerminalEvent> done = taskInstanceEventBus.awaitTerminal(
                            res.instanceId(), waitSeconds, () -> taskReadService.probeTerminalEvent(res.instanceId()));
                    if (done.isPresent()) {
                        return buildTerminalRunResponse(data, done.get());
                    }
                }
                data.put("result", EtlReceipt.project(res, args));
                data.put("waitedSeconds", waitSeconds);
                data.put("note", "作业仍在后台运行；可调用 ops_wait_instance(instanceId) 继续事件等待，或结束本轮等待站内完成通知，请勿高频轮询 ops_list_instances。");
                return Map.of("status", "accepted", "data", data);
            }
            data.put("result", EtlReceipt.project(res, args));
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
                    .<Object>map(o -> {
                        Map<String, Object> out = new LinkedHashMap<>();
                        out.put("operatorKey", o.operatorKey());
                        out.put("name", o.name());
                        out.put("category", o.category());
                        out.put("engines", o.supportedEngines());
                        if (o.supportsPreview()) {
                            out.put("supportsPreview", true);
                        }
                        if (o.description() != null && !o.description().isBlank()) {
                            out.put("description", o.description());
                        }
                        out.put("paramSchema", compactParamSchema(o.paramSchema()));
                        return out;
                    })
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
                int waitSeconds = parseWaitSeconds(args, 25);
                var res = etlService.executePipeline(refId, "RERUN", instanceId);
                Map<String, Object> out = new java.util.LinkedHashMap<>();
                out.put("parentInstanceId", instanceId);
                out.put("taskType", "ETL");
                if (res.instanceId() != null) {
                    out.put("instanceId", res.instanceId());
                    out.put("instanceRef", "task:" + res.instanceId());
                }
                String st = res.status() == null ? "" : res.status().toUpperCase();
                if (("RUNNING".equals(st) || "SUBMITTED".equals(st) || "PENDING".equals(st) || "ACCEPTED".equals(st))
                        && res.instanceId() != null && waitSeconds > 0) {
                    Optional<TaskInstanceTerminalEvent> done = taskInstanceEventBus.awaitTerminal(
                            res.instanceId(), waitSeconds, () -> taskReadService.probeTerminalEvent(res.instanceId()));
                    if (done.isPresent()) {
                        return buildTerminalRunResponse(out, done.get());
                    }
                    out.put("status", "RUNNING");
                    out.put("waitedSeconds", waitSeconds);
                    out.put("note", "重跑作业仍在后台运行；可调用 ops_wait_instance(instanceId) 继续等待，或等待站内通知，请勿高频轮询 ops_list_instances。");
                    return out;
                }
                out.put("result", EtlReceipt.project(res, args));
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

    private Map<String, Object> buildTerminalRunResponse(Map<String, Object> base, TaskInstanceTerminalEvent event) {
        base.put("terminal", true);
        base.put("status", event.status());
        base.put("success", event.isSuccess());
        base.put("inputRows", event.inputRows());
        base.put("outputRows", event.outputRows());
        if (event.errorMessage() != null && !event.errorMessage().isBlank()) {
            base.put("errorMessage", event.errorMessage());
        }
        if (!event.isSuccess()) {
            List<Map<String, Object>> failedNodes = taskReadService.getNodeLogs(event.instanceId()).stream()
                    .filter(n -> !"SUCCESS".equalsIgnoreCase(String.valueOf(n.getOrDefault("status", ""))))
                    .toList();
            if (!failedNodes.isEmpty()) {
                base.put("failedNodes", failedNodes);
            }
        }
        return base;
    }

    private static int parseWaitSeconds(Map<String, Object> args, int defaultSec) {
        Object raw = args == null ? null : args.get("waitSeconds");
        int val = defaultSec;
        if (raw instanceof Number n) {
            val = n.intValue();
        } else if (raw != null && !String.valueOf(raw).isBlank()) {
            try {
                val = Integer.parseInt(String.valueOf(raw).trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return Math.max(0, Math.min(60, val));
    }

    private Map<String, Object> stripPipelinePositions(Map<String, Object> raw) {
        if (raw == null) return Map.of();
        Map<String, Object> copy = new LinkedHashMap<>(raw);
        Object dagObj = copy.get("dag");
        if (dagObj != null) {
            @SuppressWarnings("unchecked")
            Map<String, Object> dagMap = dagObj instanceof Map<?, ?> m
                    ? new LinkedHashMap<>((Map<String, Object>) m)
                    : objectMapper.convertValue(dagObj, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
            if (dagMap != null && dagMap.get("nodes") instanceof List<?> rawNodes) {
                List<Object> slimNodes = new ArrayList<>(rawNodes.size());
                for (Object item : rawNodes) {
                    if (item instanceof Map<?, ?> nm) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> nCopy = new LinkedHashMap<>((Map<String, Object>) nm);
                        nCopy.remove("position");
                        slimNodes.add(nCopy);
                    } else {
                        slimNodes.add(item);
                    }
                }
                dagMap.put("nodes", slimNodes);
            }
            copy.put("dag", dagMap);
        }
        return copy;
    }

    /**
     * 裁剪算子参数 Schema 中的前端 UI 渲染字段（如 placeholder、空 options/defaultValue、false required），
     * 仅保留供模型正确拼装节点 params 所需的精简语义字段。
     */
    static List<Map<String, Object>> compactParamSchema(List<EtlOperatorMeta.ParamField> fields) {
        if (fields == null || fields.isEmpty()) return List.of();
        List<Map<String, Object>> out = new ArrayList<>(fields.size());
        for (EtlOperatorMeta.ParamField f : fields) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", f.name());
            m.put("type", f.type());
            if (f.required()) {
                m.put("required", true);
            }
            if (f.defaultValue() != null && !"".equals(f.defaultValue())) {
                m.put("default", f.defaultValue());
            }
            if (f.options() != null && !f.options().isEmpty()) {
                m.put("options", f.options());
            }
            if (f.label() != null && !f.label().isBlank()) {
                m.put("desc", f.label());
            }
            out.add(m);
        }
        return out;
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
