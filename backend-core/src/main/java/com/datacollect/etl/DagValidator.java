package com.datacollect.etl;

import com.datacollect.datasource.DataSourceService;
import com.datacollect.datasource.FileResourceService;
import com.datacollect.common.BusinessException;
import com.datacollect.service.DataServiceHubService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.function.Function;

import static com.datacollect.etl.DagModels.*;
import static com.datacollect.etl.EtlOperatorMeta.*;

@Component
public class DagValidator {
    private final OperatorRegistry registry;

    private DataServiceHubService resources;
    private GateRules gateRules = new GateRules(null, new com.fasterxml.jackson.databind.ObjectMapper());

    @Autowired
    void setGateRules(GateRules gateRules) { this.gateRules = gateRules; }

    private FileResourceService files;
    private DataSourceService sources;

    @Autowired
    public void setResources(DataServiceHubService resources) {
        this.resources = resources;
    }

    public DagValidator(OperatorRegistry registry) {
        this.registry = registry;
    }

    @Autowired
    void setCatalog(FileResourceService files, DataSourceService sources) {
        this.files = files;
        this.sources = sources;
    }

    public ValidationResult validate(DagDefinition dag) {
        return plan(dag, null).validation();
    }

    static String normalizeEngineMode(String engineMode, DagDefinition dag) {
        String raw = (engineMode != null && !engineMode.isBlank()) ? engineMode : (dag != null ? dag.safeEngineMode() : "AUTO");
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        return Set.of("AUTO", "FLINK", "LOCAL").contains(upper) ? upper : "AUTO";
    }

    public ExecutionPlan plan(DagDefinition dag, String requested) {
        Map<String, DagNode> inputs = new HashMap<>();
        var checks = validateWithLookup(dag, registry::find, false, inputs);
        if (!checks.valid()) return new ExecutionPlan(dag, inputs, null, checks, Map.of());
        String mode = normalizeEngineMode(requested, dag);
        var resolved = dag.resolveInputs(inputs);
        String job = detectPlaceJobMode(resolved);
        var routing = new EngineRouting(registry, files, sources, gateRules);
        var route = routing.evaluate(resolved, mode, job);
        return new ExecutionPlan(dag, inputs, job, route, Map.copyOf(routing.resolvedRules));
    }

    private static boolean isStaged(DagDefinition dag) {
        String mode = dag.safeJobMode();
        if ("PLACE_DWD_STANDARDIZE".equals(mode) || "PLACE_DWS_FUSE_AND_PUBLISH".equals(mode)) return false;
        return "STAGED_ZERO_CODE".equals(mode) || !dag.safeBlueGreenContext().isEmpty()
                || dag.safeNodes().stream().anyMatch(n -> "pg_sql_script".equals(n.operatorKey()));
    }

    static String detectPlaceJobMode(DagDefinition dag) {
        if (dag == null) return null;
        String explicit = dag.safeJobMode();
        if (isStaged(dag)) return "STAGED_ZERO_CODE";
        if ("PLACE_DWD_STANDARDIZE".equals(explicit) || "PLACE_DWS_FUSE_AND_PUBLISH".equals(explicit)) {
            return explicit;
        }
        boolean hasDwdSink = false;
        boolean hasSpatialOrCsv = false;
        boolean hasSpatialJoin = false;
        boolean hasPlaceEsSink = false;
        for (DagNode n : dag.safeNodes()) {
            String op = n.operatorKey();
            Map<String, Object> p = n.safeParams();
            if ("spatial_file_input".equals(op) || "csv_input".equals(op)) {
                hasSpatialOrCsv = true;
            }
            if ("table_output".equals(op) && "dwd_place_standard".equalsIgnoreCase(String.valueOf(p.getOrDefault("tableName", "")))) {
                hasDwdSink = true;
            }
            if ("spatial_join".equals(op)) {
                hasSpatialJoin = true;
            }
            if ("es_output".equals(op) && String.valueOf(p.getOrDefault("indexName", "")).startsWith("place-fused-search")) {
                hasPlaceEsSink = true;
            }
        }
        if (hasDwdSink && hasSpatialOrCsv) return "PLACE_DWD_STANDARDIZE";
        if (hasSpatialJoin && hasPlaceEsSink) return "PLACE_DWS_FUSE_AND_PUBLISH";
        return null;
    }

    public ValidationResult validateRealtime(DagDefinition dag, Function<String, Optional<OperatorDef>> lookup) {
        return validateWithLookup(dag, lookup, true, null);
    }

    private ValidationResult validateWithLookup(
            DagDefinition dag, Function<String, Optional<OperatorDef>> lookup,
            boolean requireRealtimeSource, Map<String, DagNode> inputs) {
        boolean offline = inputs != null;
        List<NodeError> nodeErrors = new ArrayList<>();
        List<String> graphErrors = new ArrayList<>();

        if (dag == null || dag.safeNodes().isEmpty()) {
            graphErrors.add("画布为空，请至少添加一个算子节点");
            return new ValidationResult(false, nodeErrors, graphErrors);
        }

        boolean staged = offline && isStaged(dag);
        boolean placeDwd = offline && "PLACE_DWD_STANDARDIZE".equals(dag.safeJobMode());
        Map<String, DagNode> nodeMap = new LinkedHashMap<>();
        Map<String, Integer> inDegree = new HashMap<>();
        Map<String, List<String>> adj = new HashMap<>();
        boolean hasRtSource = false;

        for (DagNode node : dag.safeNodes()) {
            if (node.id() == null || node.id().isBlank()) {
                graphErrors.add("存在缺少 ID 的节点");
                continue;
            }
            if (nodeMap.containsKey(node.id())) {
                graphErrors.add("存在重复节点 ID: " + node.id());
                continue;
            }
            nodeMap.put(node.id(), node);
            inDegree.put(node.id(), 0);
            adj.put(node.id(), new ArrayList<>());

            Optional<OperatorDef> defOpt = lookup.apply(node.operatorKey());
            if (defOpt.isEmpty()) {
                nodeErrors.add(new NodeError(node.id(), node.label(), "operatorKey", "未知算子类型: " + node.operatorKey()));
                continue;
            }
            OperatorDef def = defOpt.get();
            if ("RT_SOURCE".equals(def.category())) {
                hasRtSource = true;
            }
            Map<String, Object> params = node.safeParams();
            for (ParamField field : def.paramSchema()) {
                if (field.required()) {
                    // 早期地名专用流程使用固定的几何标记和质检，未存储通用算子的这两个参数。
                    if (placeDwd && !params.containsKey(field.name()) &&
                            (("spatial_validate_fix".equals(node.operatorKey()) && "validFlagField".equals(field.name()))
                            || ("quality_gate".equals(node.operatorKey()) && "scoreThreshold".equals(field.name())))) continue;
                    Object v = params.get(field.name());
                    if (v == null || v.toString().isBlank()) {
                        nodeErrors.add(new NodeError(node.id(), node.label(), field.name(),
                                "必填参数 [" + field.label() + "] 不能为空"));
                    }
                }
            }
            if ("resource_input".equals(node.operatorKey()) && !Objects.toString(params.get("resourceId"), "").isBlank()) {
                try {
                    DagNode resolved = resolveResource(node, Long.parseLong(params.get("resourceId").toString().trim()));
                    if (offline) inputs.put(node.id(), resolved);
                } catch (NumberFormatException ex) {
                    nodeErrors.add(new NodeError(node.id(), node.label(), "resourceId", "资源 ID 必须为整数"));
                } catch (BusinessException ex) {
                    nodeErrors.add(new NodeError(node.id(), node.label(), "resourceId", ex.getMessage()));
                }
            }
            if ("api_input".equals(node.operatorKey())) {
                String method = Objects.toString(params.get("method"), "GET").trim().toUpperCase(Locale.ROOT);
                if (!Set.of("GET", "POST").contains(method)) {
                    nodeErrors.add(new NodeError(node.id(), node.label(), "method", "请求方式仅支持 GET 或 POST"));
                } else if (offline) {
                    var normalized = new HashMap<>(params);
                    normalized.put("method", method);
                    inputs.put(node.id(), new DagNode(node.id(), node.operatorKey(), node.label(), node.position(), normalized));
                }
            }
            if ("es_output".equals(node.operatorKey())) {
                if (!Objects.toString(params.get("aliasName"), "").isBlank()) {
                    nodeErrors.add(new NodeError(node.id(), node.label(), "aliasName", "节点不支持 aliasName，请在分阶段流程的蓝绿配置中设置别名"));
                }
                if (!staged && Boolean.parseBoolean(Objects.toString(params.get("recreateIndex")))) {
                    nodeErrors.add(new NodeError(node.id(), node.label(), "recreateIndex", "仅分阶段流程支持写入前重建索引"));
                }
                if (!staged && !Objects.toString(params.get("refreshIntervalAfter"), "").isBlank()) {
                    nodeErrors.add(new NodeError(node.id(), node.label(), "refreshIntervalAfter", "仅分阶段流程支持设置刷新间隔"));
                }
            }
            // 实时数据源/输出需至少配置已纳管数据源或手填连接端点
            if (requireRealtimeSource && ("rt_kafka_source".equals(node.operatorKey()) || "rt_kafka_sink".equals(node.operatorKey()))) {
                Object dsId = params.get("datasourceId");
                Object bs = params.get("bootstrapServers");
                if ((dsId == null || dsId.toString().isBlank()) && (bs == null || bs.toString().isBlank())) {
                    nodeErrors.add(new NodeError(node.id(), node.label(), "bootstrapServers", "请选择 Kafka 数据源或填写 Kafka 地址"));
                }
            } else if (requireRealtimeSource && ("rt_rabbitmq_source".equals(node.operatorKey()) || "rt_rabbitmq_sink".equals(node.operatorKey()))) {
                Object dsId = params.get("datasourceId");
                Object host = params.get("host");
                if ((dsId == null || dsId.toString().isBlank()) && (host == null || host.toString().isBlank())) {
                    nodeErrors.add(new NodeError(node.id(), node.label(), "host", "请选择 RabbitMQ 数据源或填写主机地址"));
                }
            } else if (requireRealtimeSource && ("rt_ws_source".equals(node.operatorKey()) || "rt_ws_sink".equals(node.operatorKey()))) {
                Object dsId = params.get("datasourceId");
                Object url = params.get("url");
                if ((dsId == null || dsId.toString().isBlank()) && (url == null || url.toString().isBlank())) {
                    nodeErrors.add(new NodeError(node.id(), node.label(), "url", "请选择 WebSocket 数据源或填写 URL"));
                }
            }
        }

        if (requireRealtimeSource && !hasRtSource) {
            graphErrors.add("实时流画布至少需要一个实时数据源节点 (Kafka / RabbitMQ / WebSocket)");
        }

        for (DagEdge edge : dag.safeEdges()) {
            if (!nodeMap.containsKey(edge.source()) || !nodeMap.containsKey(edge.target())) {
                graphErrors.add("连线引用了不存在的节点: " + edge.source() + " -> " + edge.target());
                continue;
            }
            if (edge.source().equals(edge.target())) {
                graphErrors.add("节点不能自环连线: " + edge.source());
                continue;
            }
            adj.get(edge.source()).add(edge.target());
            inDegree.put(edge.target(), inDegree.get(edge.target()) + 1);
            DagNode from = nodeMap.get(edge.source());
            DagNode to = nodeMap.get(edge.target());
            if (requireRealtimeSource) {
                if (from.operatorKey().endsWith("_sink"))
                    nodeErrors.add(new NodeError(from.id(),from.label(),"_output","实时输出节点不能连接下游"));
                if (to.operatorKey().endsWith("_source"))
                    nodeErrors.add(new NodeError(to.id(),to.label(),"_input","实时来源不能接收上游连线"));
            }
            if (offline && ("pg_sql_script".equals(from.operatorKey()) || "table_output".equals(from.operatorKey())
                    || "es_output".equals(from.operatorKey()))) {
                boolean needsStream = lookup.apply(to.operatorKey()).map(def -> def.inPorts() > 0).orElse(false)
                        || ("flink_sql".equals(to.operatorKey()) && "TRANSFORM".equalsIgnoreCase(
                                Objects.toString(to.safeParams().get("mode"), "").trim()));
                if (needsStream) nodeErrors.add(new NodeError(to.id(), to.label(), "_input",
                        "上游 [" + from.label() + "] 不提供数据流，请连接实际输入节点"));
            }
        }

        // 检查非输入节点的上游连接数
        for (DagNode node : nodeMap.values()) {
            Optional<OperatorDef> defOpt = lookup.apply(node.operatorKey());
            if (defOpt.isPresent()) {
                int requiredIn = defOpt.get().inPorts();
                int actualIn = inDegree.getOrDefault(node.id(), 0);
                if (requiredIn > 0 && actualIn < requiredIn) {
                    nodeErrors.add(new NodeError(node.id(), node.label(), "_input",
                            "需要至少 " + requiredIn + " 个上游输入连线，当前为 " + actualIn));
                } else if (offline && OperatorRegistry.BATCH_SQL.contains(node.operatorKey()) && actualIn > requiredIn) {
                    nodeErrors.add(new NodeError(node.id(), node.label(), "_input",
                            "该算子仅接受 " + requiredIn + " 路输入，请移除多余连线"));
                }
            }
        }

        // Kahn 拓扑排序检测环路
        Queue<String> q = new LinkedList<>();
        Map<String, Integer> degCopy = new HashMap<>(inDegree);
        for (var e : degCopy.entrySet()) {
            if (e.getValue() == 0) q.add(e.getKey());
        }
        int visited = 0;
        while (!q.isEmpty()) {
            String cur = q.poll();
            visited++;
            for (String nxt : adj.getOrDefault(cur, List.of())) {
                int nd = degCopy.get(nxt) - 1;
                degCopy.put(nxt, nd);
                if (nd == 0) q.add(nxt);
            }
        }
        if (visited < nodeMap.size()) {
            graphErrors.add("流程图中存在循环依赖（环路），请检查连线方向");
        }

        boolean valid = nodeErrors.isEmpty() && graphErrors.isEmpty();
        return new ValidationResult(valid, nodeErrors, graphErrors);
    }

    private DagNode resolveResource(DagNode node, long id) {
        var resource = resources.getResource(id);
        String type = Objects.toString(resource.get("resource_type"), "").toUpperCase(Locale.ROOT);
        String operator;
        Map<String,Object> params = new HashMap<>();
        switch (type) {
            case "DB_TABLE", "TABLE_OUTPUT" -> {
                String table = Objects.toString(resource.get("table_name"), "").trim();
                if (resource.get("bound_datasource") == null || table.isEmpty())
                    throw new BusinessException("资源 #" + id + " 的数据源或表绑定已失效");
                operator = "table_input";
                params.put("datasourceId", resource.get("datasource_id"));
                params.put("tableName", table);
            }
            case "DATA_FILE", "FILE" -> {
                String name = Objects.toString(resource.get("file_name"), "").toLowerCase(Locale.ROOT);
                if (name.isBlank()) throw new BusinessException("资源 #" + id + " 的文件绑定已失效");
                params.put("fileId", resource.get("file_id"));
                if (name.endsWith(".xls") || name.endsWith(".xlsx")) operator = "excel_input";
                else if (name.endsWith(".gpkg") || name.endsWith(".geojson") || name.endsWith(".pbf")) operator = "spatial_file_input";
                else if (name.endsWith(".json")) operator = "json_file_input";
                else if (name.matches(".*[.](csv|tsv|txt)([.]gz)?") || name.endsWith(".zip")) {
                    operator = "csv_input";
                    if (name.endsWith(".tsv") || name.endsWith(".tsv.gz")) params.put("delimiter", "\\t");
                } else throw new BusinessException("资源 #" + id + " 不支持读取此文件：" + name);
            }
            default -> throw new BusinessException("资源 #" + id + " 不支持此资源类型：" + type);
        }
        return new DagNode(node.id(), operator, node.label(), node.position(), params);
    }

    public List<DagNode> topologicalOrder(DagDefinition dag) {
        Map<String, DagNode> nodeMap = new LinkedHashMap<>();
        Map<String, Integer> inDegree = new HashMap<>();
        Map<String, List<String>> adj = new HashMap<>();
        for (DagNode n : dag.safeNodes()) {
            nodeMap.put(n.id(), n);
            inDegree.put(n.id(), 0);
            adj.put(n.id(), new ArrayList<>());
        }
        for (DagEdge e : dag.safeEdges()) {
            if (nodeMap.containsKey(e.source()) && nodeMap.containsKey(e.target())) {
                adj.get(e.source()).add(e.target());
                inDegree.put(e.target(), inDegree.get(e.target()) + 1);
            }
        }
        Queue<String> q = new LinkedList<>();
        for (var e : inDegree.entrySet()) {
            if (e.getValue() == 0) q.add(e.getKey());
        }
        List<DagNode> order = new ArrayList<>();
        while (!q.isEmpty()) {
            String cur = q.poll();
            order.add(nodeMap.get(cur));
            for (String nxt : adj.get(cur)) {
                int nd = inDegree.get(nxt) - 1;
                inDegree.put(nxt, nd);
                if (nd == 0) q.add(nxt);
            }
        }
        return order;
    }
}
