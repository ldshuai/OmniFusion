package com.datacollect.etl;

import com.datacollect.common.BusinessException;
import com.datacollect.etl.flink.FlinkDagCompiler;
import com.datacollect.etl.flink.GateReport;
import com.datacollect.etl.flink.FlinkRestClient;
import com.datacollect.etl.flink.StagedPipelineExecutor;
import com.datacollect.message.MessageService;
import com.datacollect.place.PlaceGovernanceService;
import com.datacollect.scheduler.TaskInstanceEventBus;
import com.datacollect.scheduler.TaskInstanceTerminalEvent;
import com.datacollect.scheduler.TaskSchedulerService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.*;

import static com.datacollect.etl.DagModels.*;

@Service
@Order(20)
public class EtlPipelineService implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(EtlPipelineService.class);

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final DuckDbEtlEngine engine;
    private final DagValidator validator;
    private final OperatorRegistry operatorRegistry;
    private final FlinkDagCompiler flinkCompiler;
    private final FlinkRestClient flinkRestClient;
    private final TaskSchedulerService schedulerService;
    private final MessageService messageService;
    private final PlaceGovernanceService placeGovernanceService;
    private final StagedPipelineExecutor stagedPipelineExecutor;
    private final TaskInstanceEventBus taskInstanceEventBus;

    public EtlPipelineService(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            DuckDbEtlEngine engine,
            DagValidator validator,
            OperatorRegistry operatorRegistry,
            FlinkDagCompiler flinkCompiler,
            FlinkRestClient flinkRestClient,
            TaskSchedulerService schedulerService,
            MessageService messageService,
            @Lazy PlaceGovernanceService placeGovernanceService,
            StagedPipelineExecutor stagedPipelineExecutor) {
        this(jdbc, objectMapper, engine, validator, operatorRegistry, flinkCompiler, flinkRestClient,
                schedulerService, messageService, placeGovernanceService, stagedPipelineExecutor, new TaskInstanceEventBus());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public EtlPipelineService(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            DuckDbEtlEngine engine,
            DagValidator validator,
            OperatorRegistry operatorRegistry,
            FlinkDagCompiler flinkCompiler,
            FlinkRestClient flinkRestClient,
            TaskSchedulerService schedulerService,
            MessageService messageService,
            @Lazy PlaceGovernanceService placeGovernanceService,
            StagedPipelineExecutor stagedPipelineExecutor,
            TaskInstanceEventBus taskInstanceEventBus) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.engine = engine;
        this.validator = validator;
        this.operatorRegistry = operatorRegistry;
        this.flinkCompiler = flinkCompiler;
        this.flinkRestClient = flinkRestClient;
        this.schedulerService = schedulerService;
        this.messageService = messageService;
        this.placeGovernanceService = placeGovernanceService;
        this.stagedPipelineExecutor = stagedPipelineExecutor;
        this.taskInstanceEventBus = taskInstanceEventBus;
    }

    @Override
    public void run(ApplicationArguments args) {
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
                "SELECT id, name, description, engine_mode, schedule_type, schedule_expr, enabled, created_at, updated_at " +
                "FROM etl_pipeline ORDER BY id DESC");
    }

    public Map<String, Object> getById(Long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT *, md5(ROW(name,description,engine_mode,dag_json,updated_at)::text) AS \"expectedVersion\" FROM etl_pipeline WHERE id = ?", id);
        if (rows.isEmpty()) throw new BusinessException(404, "整编流程不存在: " + id);
        Map<String, Object> rec = rows.get(0);
        try {
            rec.put("dag", objectMapper.readValue(rec.get("dag_json").toString(), DagDefinition.class));
        } catch (Exception e) {
            rec.put("dag", new DagDefinition("1.0", List.of(), List.of()));
        }
        return rec;
    }

    public Long create(String name, String description, DagDefinition dag, String engineMode, Long userId) {
        requireKnownOperators(dag);
        String mode = DagValidator.normalizeEngineMode(engineMode, dag);
        String dagJson = toJson(dag.withSettings(mode, dag.jobMode(), dag.blueGreenContext()));
        return jdbc.queryForObject(
                "INSERT INTO etl_pipeline (name, description, dag_json, engine_mode, created_by) VALUES (?, ?, CAST(? AS JSONB), ?, ?) RETURNING id",
                Long.class, name, description, dagJson, mode, userId);
    }

    private void requireKnownOperators(DagDefinition dag) {
        if (dag == null) return;
        for (DagNode node : dag.safeNodes()) {
            if (operatorRegistry.find(node.operatorKey()).isEmpty()) {
                throw new BusinessException("节点 [" + node.label() + "] (" + node.id() + ") 未知算子类型: " + node.operatorKey());
            }
        }
    }

    @org.springframework.transaction.annotation.Transactional
    public void update(Long id, String name, String description, com.fasterxml.jackson.databind.JsonNode patch, String engineMode) {
        updateChecked(id,name,description,patch,engineMode,null);
    }

    @org.springframework.transaction.annotation.Transactional
    public void updateChecked(Long id,String name,String description,com.fasterxml.jackson.databind.JsonNode patch,
                              String engineMode,String expectedVersion) {
        if (!patch.isObject()) throw new BusinessException("缺少流程定义");
        var saved = jdbc.queryForMap("SELECT dag_json, engine_mode, md5(ROW(name,description,engine_mode,dag_json,updated_at)::text) AS version FROM etl_pipeline WHERE id=? FOR UPDATE", id);
        if (expectedVersion!=null && !expectedVersion.equals(saved.get("version")))
            throw new BusinessException(409,"流程已修改，请重新读取并复核");
        try {
            DagDefinition old = objectMapper.readValue(saved.get("dag_json").toString(), DagDefinition.class);
            DagDefinition dag = objectMapper.treeToValue(patch, DagDefinition.class);
            requireKnownOperators(dag);
            // 缺字段表示旧客户端未编辑该配置，显式 null / {} 表示清除。
            String requested = engineMode == null && !patch.has("engineMode")
                    ? Objects.toString(saved.get("engine_mode"),old.engineMode()) : engineMode;
            String mode = DagValidator.normalizeEngineMode(requested, dag);
            DagDefinition effectiveDag = dag.withSettings(mode, patch.has("jobMode") ? dag.jobMode() : old.jobMode(),
                    patch.has("blueGreenContext") ? dag.blueGreenContext() : old.blueGreenContext());
            jdbc.update(
                "UPDATE etl_pipeline SET name=?, description=?, dag_json=CAST(? AS JSONB), engine_mode=?, updated_at=NOW() WHERE id=?",
                name, description, toJson(effectiveDag), mode, id);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new BusinessException("流程定义格式不正确，请检查节点和蓝绿配置");
        }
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
        String pipelineName = String.valueOf(rec.getOrDefault("name", "etl-" + pipelineId));
        String engineMode = rec.get("engine_mode") != null ? rec.get("engine_mode").toString() : null;
        Long createdBy = rec.get("created_by") != null ? ((Number) rec.get("created_by")).longValue() : 1L;

        var plan = validator.plan(dag, engineMode);
        if (!plan.validation().valid()) return plan.rejected(null).withValidation(plan.validation());
        String placeJobMode = plan.jobMode();
        if ("STAGED_ZERO_CODE".equals(placeJobMode)) {
            return submitStagedZeroCodeAsync(pipelineId, pipelineName, triggerType, parentInstanceId, plan, createdBy);
        }
        if ("PLACE_DWS_FUSE_AND_PUBLISH".equals(placeJobMode)) {
            return submitPlaceBlueGreenAsync(pipelineId, pipelineName, triggerType, parentInstanceId, plan.resolvedDag(), createdBy);
        }

        boolean useFlink = "FLINK".equals(plan.validation().effectiveEngine());
        Long instId = jdbc.queryForObject(
                "INSERT INTO task_instance (task_type, task_id, trigger_type, parent_inst_id, status, engine_used, started_at) " +
                "VALUES ('ETL', ?, ?, ?, 'RUNNING', ?, NOW()) RETURNING id",
                Long.class, pipelineId, triggerType, parentInstanceId, useFlink ? "FLINK" : "LOCAL");

        if (useFlink) {
            return submitFlinkAsync(instId, pipelineId, pipelineName, plan, createdBy);
        }

        RunResult res = engine.execute(plan, false, 100, instId);
        long totalIn = sumNodesByPort(dag, res.nodes(), true);
        long totalOut = sumNodesByPort(dag, res.nodes(), false);

        for (NodeExecutionResult n : res.nodes()) {
            jdbc.update(
                    "INSERT INTO task_node_log (instance_id, node_id, node_name, operator_key, status, in_rows, out_rows, log_text, error_detail, started_at, finished_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NOW(), NOW()) " +
                    "ON CONFLICT (instance_id, node_id) DO UPDATE SET status=EXCLUDED.status, in_rows=EXCLUDED.in_rows, out_rows=EXCLUDED.out_rows, log_text=EXCLUDED.log_text, error_detail=EXCLUDED.error_detail, finished_at=NOW()",
                    instId, n.nodeId(), n.nodeLabel(), n.operatorKey(), n.status(),
                    n.inRows(), n.outRows(), n.log(), n.error());
            if ("quality_gate".equals(n.operatorKey()) && "SUCCESS".equals(n.status()))
                jdbc.update("UPDATE task_node_log SET quarantined_rows=? WHERE instance_id=? AND node_id=?",
                        n.inRows() - n.outRows(),instId,n.nodeId());
        }

        Map<String, Object> reconcile = Map.of(
                "engine", "LOCAL",
                "sourceTotalRead", totalIn,
                "sinkTotalWritten", totalOut,
                "nodeCount", res.nodes().size()
        );
        jdbc.update(
                "UPDATE task_instance SET status=?, input_rows=?, output_rows=?, reconcile_json=CAST(? AS JSONB), error_message=?, finished_at=NOW() WHERE id=?",
                res.success() ? "SUCCESS" : "FAILED", totalIn, totalOut, toJson(reconcile), res.errorMessage(), instId);

        if (!res.success()) {
            messageService.send(createdBy, "TASK_EVENT", "ERROR",
                    "整编任务执行失败: " + pipelineName,
                    res.errorMessage(), "ETL", pipelineId);
        }
        return res;
    }

    private RunResult submitStagedZeroCodeAsync(Long pipelineId, String pipelineName, String triggerType,
                                                Long parentInstanceId, ExecutionPlan plan, Long createdBy) {
        var dag = plan.resolvedDag();
        long t0 = System.currentTimeMillis();
        Long instId = jdbc.queryForObject(
                "INSERT INTO task_instance (task_type, task_id, trigger_type, parent_inst_id, status, engine_used, reconcile_json, started_at) " +
                "VALUES ('ETL', ?, ?, ?, 'RUNNING', 'FLINK', CAST('{\"managedBy\":\"COORDINATOR\",\"engine\":\"STAGED_ZERO_CODE\"}' AS JSONB), NOW()) RETURNING id",
                Long.class, pipelineId, triggerType, parentInstanceId);
        List<NodeExecutionResult> initialNodes = new ArrayList<>();
        for (DagNode n : dag.safeNodes()) {
            jdbc.update(
                    "INSERT INTO task_node_log (instance_id, node_id, node_name, operator_key, status, in_rows, out_rows, quarantined_rows, log_text, started_at) " +
                    "VALUES (?, ?, ?, ?, 'RUNNING', 0, 0, 0, '零代码分阶段编排引擎等待执行', NOW()) " +
                    "ON CONFLICT (instance_id, node_id) DO UPDATE SET status='RUNNING', started_at=NOW()",
                    instId, n.id(), n.label(), n.operatorKey());
            initialNodes.add(new NodeExecutionResult(n.id(), n.label(), n.operatorKey(), "RUNNING", 0, 0, 0, "分阶段编排运行中", null, List.of(), List.of()));
        }
        Thread worker = new Thread(() -> {
            try {
                stagedPipelineExecutor.executeForInstance(instId, pipelineId, pipelineName, plan, createdBy, 4);
            } finally {
                publishTerminalFromDb(instId, pipelineId, pipelineName, createdBy);
            }
        }, "staged-etl-inst-" + instId);
        worker.setDaemon(true);
        worker.start();
        return new RunResult(instId, true, System.currentTimeMillis() - t0, null, initialNodes, "RUNNING", null);
    }

    private RunResult submitPlaceBlueGreenAsync(Long pipelineId, String pipelineName, String triggerType,
                                                Long parentInstanceId, DagDefinition dag, Long createdBy) {
        long t0 = System.currentTimeMillis();
        Long instId = jdbc.queryForObject(
                "INSERT INTO task_instance (task_type, task_id, trigger_type, parent_inst_id, status, engine_used, reconcile_json, started_at) " +
                "VALUES ('ETL', ?, ?, ?, 'RUNNING', 'FLINK', CAST('{\"managedBy\":\"COORDINATOR\"}' AS JSONB), NOW()) RETURNING id",
                Long.class, pipelineId, triggerType, parentInstanceId);
        List<NodeExecutionResult> initialNodes = new ArrayList<>();
        for (DagNode n : dag.safeNodes()) {
            jdbc.update(
                    "INSERT INTO task_node_log (instance_id, node_id, node_name, operator_key, status, in_rows, out_rows, quarantined_rows, log_text, started_at) " +
                    "VALUES (?, ?, ?, ?, 'RUNNING', 0, 0, 0, '蓝绿融合与热冷双槽发布协调执行中', NOW()) " +
                    "ON CONFLICT (instance_id, node_id) DO UPDATE SET status='RUNNING', started_at=NOW()",
                    instId, n.id(), n.label(), n.operatorKey());
            initialNodes.add(new NodeExecutionResult(n.id(), n.label(), n.operatorKey(), "RUNNING", 0, 0, 0, "蓝绿发布运行中", null, List.of(), List.of()));
        }
        Thread worker = new Thread(() -> {
            try {
                placeGovernanceService.publishBlueGreenForInstance(instId, dag.safeNodes(), 4, 5000);
            } catch (Exception ex) {
                log.error("Canvas blue-green publish (pipeline={}, inst={}) failed: {}", pipelineId, instId, ex.getMessage());
                messageService.send(createdBy, "TASK_EVENT", "ERROR", "蓝绿融合发布失败: " + pipelineName, ex.getMessage(), "ETL", pipelineId);
            } finally {
                publishTerminalFromDb(instId, pipelineId, pipelineName, createdBy);
            }
        }, "place-blue-green-inst-" + instId);
        worker.setDaemon(true);
        worker.start();
        return new RunResult(instId, true, System.currentTimeMillis() - t0, null, initialNodes, "RUNNING", null);
    }

    private RunResult submitFlinkAsync(Long instId, Long pipelineId, String pipelineName, ExecutionPlan plan, Long createdBy) {
        DagDefinition dag = plan.original();
        long t0 = System.currentTimeMillis();
        List<NodeExecutionResult> initialNodes = new ArrayList<>();
        try {
            String jobSpec = flinkCompiler.compileJobSpecJson("etl-" + pipelineId + "-inst-" + instId, instId, plan, 4);
            for (DagNode n : dag.safeNodes()) {
                jdbc.update(
                        "INSERT INTO task_node_log (instance_id, node_id, node_name, operator_key, status, in_rows, out_rows, quarantined_rows, log_text, started_at) " +
                        "VALUES (?, ?, ?, ?, 'RUNNING', 0, 0, 0, '已提交至 Flink 集群异步执行', NOW()) " +
                        "ON CONFLICT (instance_id, node_id) DO UPDATE SET status='RUNNING', started_at=NOW()",
                        instId, n.id(), n.label(), n.operatorKey());
                initialNodes.add(new NodeExecutionResult(n.id(), n.label(), n.operatorKey(), "RUNNING", 0, 0, 0, "Flink 作业运行中", null, List.of(), List.of()));
            }
            String flinkJobId = flinkRestClient.submitJobAsync(jobSpec, 4);
            jdbc.update("UPDATE task_instance SET flink_job_id = ? WHERE id = ?", flinkJobId, instId);
            return new RunResult(instId, true, System.currentTimeMillis() - t0, null, initialNodes, "RUNNING", flinkJobId);
        } catch (Exception ex) {
            String err = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            jdbc.update("UPDATE task_instance SET status='FAILED', error_message=?, finished_at=NOW() WHERE id=?", err, instId);
            jdbc.update("UPDATE task_node_log SET status='FAILED', error_detail=?, finished_at=NOW() WHERE instance_id=?", err, instId);
            messageService.send(createdBy, "TASK_EVENT", "ERROR", "Flink 整编提交失败: " + pipelineName, err, "ETL", pipelineId);
            taskInstanceEventBus.publishTerminal(new TaskInstanceTerminalEvent(
                    instId, "ETL", pipelineId, pipelineName, "FAILED", 0L, 0L, err, createdBy));
            return new RunResult(instId, false, System.currentTimeMillis() - t0, err, initialNodes, "FAILED", null);
        }
    }

    @Scheduled(fixedDelay = 2000)
    public void pollRunningFlinkInstances() {
        List<Map<String, Object>> running;
        try {
            running = jdbc.queryForList(
                    "SELECT id, task_id, flink_job_id FROM task_instance " +
                    "WHERE task_type = 'ETL' AND engine_used = 'FLINK' AND status = 'RUNNING' AND flink_job_id IS NOT NULL " +
                    "AND COALESCE(reconcile_json->>'managedBy', '') <> 'COORDINATOR'");
        } catch (Exception e) {
            return;
        }

        for (Map<String, Object> inst : running) {
            Long instId = ((Number) inst.get("id")).longValue();
            Long pipelineId = ((Number) inst.get("task_id")).longValue();
            String flinkJobId = String.valueOf(inst.get("flink_job_id"));
            try {
                FlinkRestClient.JobStatus js = flinkRestClient.queryJobStatus(flinkJobId);
                if ("UNKNOWN".equals(js.state())) continue;

                Map<String, Object> pipe = getById(pipelineId);
                DagDefinition dag = (DagDefinition) pipe.get("dag");
                Map<String, Long> acc = js.accumulators();

                long totalSourceRead = 0L;
                long totalSinkWritten = 0L;
                long totalQuarantined = 0L;
                long totalFiltered = 0L;
                for (var entry : acc.entrySet()) {
                    if (entry.getKey().endsWith(".quarantined")) totalQuarantined += entry.getValue();
                    if (entry.getKey().endsWith(".filtered")) totalFiltered += entry.getValue();
                }
                boolean changesCardinality = false;
                String gateError = null;
                Map<String,String> gateResults = new LinkedHashMap<>();
                Map<String, Object> perSource = new LinkedHashMap<>();
                Map<String, Object> perSink = new LinkedHashMap<>();

                boolean terminal = "FINISHED".equals(js.state()) || "FAILED".equals(js.state()) || "CANCELED".equals(js.state());
                String nodeStatus = switch (js.state()) {
                    case "FINISHED" -> "SUCCESS";
                    case "FAILED", "CANCELED" -> "FAILED";
                    default -> "RUNNING";
                };

                long osmStdOut = acc.getOrDefault("node.osm_std.out", 0L);
                long geoStdOut = acc.getOrDefault("node.geo_std.out", 0L);
                long osmSrcOut = acc.getOrDefault("node.osm_src.out", 0L);
                long geoSrcOut = acc.getOrDefault("node.geo_src.out", 0L);

                for (DagNode n : dag.safeNodes()) {
                    long inRows = acc.getOrDefault("node." + n.id() + ".in", 0L);
                    long outRows = acc.getOrDefault("node." + n.id() + ".out", 0L);
                    long qRows = acc.getOrDefault("node." + n.id() + ".quarantined", 0L);
                    String gateLog = "";
                    if ("quality_gate".equals(n.operatorKey())) {
                        if ("FINISHED".equals(js.state()) && !("PLACE_DWD_STANDARDIZE".equals(DagValidator.detectPlaceJobMode(dag)))) {
                            GateReport report = GateReport.read(n, acc);
                            gateLog = report.summary() + "\n";
                            gateResults.put(n.id(),report.summary());
                            if (report.error() != null) gateError = n.label() + " " + report.error();
                            if (report.warning()) log.warn("ETL {} 节点 {} {}",instId,n.id(),report.summary());
                        }
                        if (js.failureCause() != null && js.failureCause().contains("质量门禁阻断 [" + n.id() + "]"))
                            gateLog = js.failureCause() + "\n";
                        if (qRows == 0L && totalQuarantined > 0L && (osmSrcOut + geoSrcOut) > 0L) qRows = totalQuarantined;
                        if (outRows == 0L && (osmStdOut + geoStdOut) > 0L) {
                            inRows = osmSrcOut + geoSrcOut;
                            outRows = osmStdOut + geoStdOut;
                        }
                    } else if (("spatial_validate_fix".equals(n.operatorKey()) || "spatial_simplify".equals(n.operatorKey()))
                            && outRows == 0L && osmStdOut > 0L) {
                        inRows = osmSrcOut;
                        outRows = osmStdOut;
                    } else if ("spatial_make_point".equals(n.operatorKey()) && outRows == 0L && geoStdOut > 0L) {
                        inRows = geoSrcOut;
                        outRows = geoStdOut;
                    }

                    var defOpt = operatorRegistry.find(n.operatorKey());
                    if (defOpt.isPresent()) {
                        // TRANSFORM 复用脚本的零输入端口定义，但其结果来自上游，不能重复计入源端。
                        boolean sqlTransform = "flink_sql".equals(n.operatorKey())
                                && !"STANDALONE".equalsIgnoreCase(Objects.toString(n.safeParams().get("mode"), "").trim());
                        if (sqlTransform) changesCardinality = true;
                        if (defOpt.get().inPorts() == 0 && !sqlTransform) {
                            totalSourceRead += outRows;
                            perSource.put(n.id() + ":" + n.operatorKey(), outRows);
                        }
                        if (defOpt.get().outPorts() == 0) {
                            totalSinkWritten += outRows;
                            perSink.put(n.id() + ":" + n.operatorKey(), outRows);
                        }
                    }
                    if (Set.of("spatial_join", "filter", "clean_filter", "join", "intersect", "except",
                            "pivot", "unpivot", "clean_sample", "clean_dedup").contains(n.operatorKey())
                            || n.operatorKey().startsWith("agg_")
                            || ("union".equals(n.operatorKey()) && "false".equalsIgnoreCase(String.valueOf(n.safeParams().get("all"))))) {
                        changesCardinality = true;
                    }

                    String effectiveNodeStatus = nodeStatus;
                    String effectiveNodeErr = js.failureCause();
                    if ("FAILED".equals(js.state())) {
                        boolean isSinkNode = defOpt.isPresent() && defOpt.get().outPorts() == 0;
                        boolean failureMentionsNode = js.failureCause() != null
                                && (js.failureCause().contains("[" + n.id() + "]")
                                    || (n.label() != null && !n.label().isBlank() && js.failureCause().contains(n.label())));
                        if (!isSinkNode && outRows > 0L && !failureMentionsNode) {
                            effectiveNodeStatus = "SUCCESS";
                            effectiveNodeErr = null;
                        }
                    }

                    jdbc.update(
                            "INSERT INTO task_node_log (instance_id, node_id, node_name, operator_key, status, in_rows, out_rows, quarantined_rows, log_text, error_detail, started_at, finished_at) " +
                            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW(), CASE WHEN ? THEN NOW() ELSE NULL END) " +
                            "ON CONFLICT (instance_id, node_id) DO UPDATE SET status=EXCLUDED.status, in_rows=EXCLUDED.in_rows, out_rows=EXCLUDED.out_rows, quarantined_rows=EXCLUDED.quarantined_rows, log_text=EXCLUDED.log_text, error_detail=EXCLUDED.error_detail, finished_at=CASE WHEN ? THEN NOW() ELSE task_node_log.finished_at END",
                            instId, n.id(), n.label(), n.operatorKey(), effectiveNodeStatus, inRows, outRows, qRows,
                            gateLog + "Flink Job " + flinkJobId + " [" + js.state() + "] in=" + inRows + " out=" + outRows + " quarantined=" + qRows,
                            effectiveNodeErr, terminal, terminal);
                }

                if (terminal) {
                    boolean conservationApplicable = !changesCardinality && !perSource.isEmpty() && !perSink.isEmpty();
                    boolean conservationPassed = !conservationApplicable || (totalSourceRead == totalSinkWritten + totalQuarantined + totalFiltered);
                    Map<String, Object> reconcile = new LinkedHashMap<>();
                    reconcile.put("flinkJobId", flinkJobId);
                    reconcile.put("flinkState", js.state());
                    reconcile.put("qualityGates",gateResults);
                    reconcile.put("sources", perSource);
                    reconcile.put("sinks", perSink);
                    reconcile.put("sourceTotalRead", totalSourceRead);
                    reconcile.put("sinkTotalWritten", totalSinkWritten);
                    reconcile.put("quarantinedTotal", totalQuarantined);
                    reconcile.put("filteredTotal", totalFiltered);
                    reconcile.put("conservationApplicable", conservationApplicable);
                    reconcile.put("conservationPassed", conservationPassed);

                    String finalStatus = "FINISHED".equals(js.state()) && conservationPassed && gateError == null ? "SUCCESS" : "FAILED";
                    String finalErr = gateError != null ? gateError : js.failureCause();
                    if ("FINISHED".equals(js.state()) && !conservationPassed) {
                        finalErr = String.format("守恒对账失败: sourceTotalRead(%d) != sinkTotalWritten(%d) + quarantinedTotal(%d) + filteredTotal(%d)",
                                totalSourceRead, totalSinkWritten, totalQuarantined, totalFiltered);
                    }
                    jdbc.update(
                            "UPDATE task_instance SET status=?, input_rows=?, output_rows=?, reconcile_json=CAST(? AS JSONB), error_message=?, finished_at=NOW() WHERE id=?",
                            finalStatus, totalSourceRead, totalSinkWritten, toJson(reconcile), finalErr, instId);
                    String pipeName = String.valueOf(pipe.getOrDefault("name", "ETL#" + pipelineId));
                    Long ownerId = pipe.get("created_by") instanceof Number n ? n.longValue() : null;
                    taskInstanceEventBus.publishTerminal(new TaskInstanceTerminalEvent(
                            instId, "ETL", pipelineId, pipeName, finalStatus,
                            totalSourceRead, totalSinkWritten, finalErr, ownerId));
                } else {
                    jdbc.update("UPDATE task_instance SET input_rows=?, output_rows=? WHERE id=?", totalSourceRead, totalSinkWritten, instId);
                }
            } catch (Exception ex) {
                log.warn("Poll Flink instance {} (job {}) failed: {}", instId, flinkJobId, ex.getMessage());
            }
        }
    }

    private void publishTerminalFromDb(Long instId, Long pipelineId, String pipelineName, Long createdBy) {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT status, input_rows, output_rows, error_message FROM task_instance WHERE id = ?", instId);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            String st = String.valueOf(r.getOrDefault("status", "FAILED"));
            long inRows = r.get("input_rows") instanceof Number n ? n.longValue() : 0L;
            long outRows = r.get("output_rows") instanceof Number n ? n.longValue() : 0L;
            String err = r.get("error_message") == null ? null : String.valueOf(r.get("error_message"));
            taskInstanceEventBus.publishTerminal(new TaskInstanceTerminalEvent(
                    instId, "ETL", pipelineId, pipelineName, st, inRows, outRows, err, createdBy));
        } catch (Exception ex) {
            log.debug("Failed to publish terminal event for instId={}: {}", instId, ex.getMessage());
        }
    }

    private long sumNodesByPort(DagDefinition dag, List<NodeExecutionResult> results, boolean sources) {
        Map<String, NodeExecutionResult> byId = new HashMap<>();
        for (NodeExecutionResult r : results) byId.put(r.nodeId(), r);
        long sum = 0;
        for (DagNode n : dag.safeNodes()) {
            var defOpt = operatorRegistry.find(n.operatorKey());
            if (defOpt.isPresent()) {
                boolean match = sources ? (defOpt.get().inPorts() == 0) : (defOpt.get().outPorts() == 0);
                if (match && byId.containsKey(n.id())) {
                    sum += byId.get(n.id()).outRows();
                }
            }
        }
        return sum;
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new BusinessException("JSON 序列化失败: " + e.getMessage());
        }
    }
}
