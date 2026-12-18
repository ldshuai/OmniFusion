package com.datacollect.ai;

import com.datacollect.etl.DagModels;
import com.datacollect.etl.DagModels.DagDefinition;
import com.datacollect.etl.DagModels.DagEdge;
import com.datacollect.etl.DagModels.DagNode;
import com.datacollect.etl.DagModels.NodeError;
import com.datacollect.etl.DagModels.Position;
import com.datacollect.etl.DagModels.ValidationResult;
import com.datacollect.etl.DagValidator;
import com.datacollect.etl.EtlOperatorMeta.OperatorDef;
import com.datacollect.etl.EtlOperatorMeta.ParamField;
import com.datacollect.etl.OperatorRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * S4 离线 ETL 画布自然语言草稿生成、受控算子校验、内存应用与差异计算服务。
 * 严格约束：
 * 1. 仅允许首批受控算子清单参与生成与修改；未开放/脚本/自定义SQL节点视为受保护节点，禁止修改或绕过依赖。
 * 2. 严禁调用 preview、保存或 run；仅在 Java 副本上应用变更并调用 DagValidator.validate。
 * 3. 保留原图 version、engineMode、jobMode、blueGreenContext、已有节点坐标、连线端口和未编辑参数。
 */
@Service
public class AiEtlDraftService {

    public static final String OPERATOR_CATALOG_VERSION = "etl-draft-v1";

    /**
     * S4-B1 首批受控可生成算子清单（与 OperatorRegistry 真实键完全一致）。
     */
    public static final Set<String> ALLOWED_GENERATABLE_OPERATORS = Set.of(
            "table_input",
            "resource_input",
            "csv_input",
            "clean_drop_col",
            "filter",
            "clean_filter",
            "clean_dedup",
            "type_cast",
            "table_output"
    );

    private static final Set<String> ALLOWED_OPS = Set.of(
            "node.add", "node.update", "node.remove", "edge.add", "edge.remove"
    );

    private static final Set<String> SENSITIVE_KEY_TOKENS = Set.of(
            "password", "passwd", "secret", "token", "apikey", "api_key",
            "credential", "auth", "sql", "code", "script", "privatekey"
    );

    private static final Pattern DANGEROUS_CONDITION_PATTERN = Pattern.compile(
            "(?i)(;|--|/\\*|\\*/|\\b(drop|delete|update|insert|alter|create|truncate|exec|execute|union|select|copy|grant|revoke|into)\\b)"
    );

    private static final Pattern SIMPLE_CONDITION_EXTRACT = Pattern.compile(
            "(?i)([a-zA-Z_][a-zA-Z0-9_]*\\s*(?:>=|<=|!=|<>|=|>|<)\\s*(?:'[^']*'|\\d+(?:\\.\\d+)?))"
    );

    private final OperatorRegistry operatorRegistry;
    private final DagValidator dagValidator;
    private final ObjectMapper canonicalMapper;

    public AiEtlDraftService(OperatorRegistry operatorRegistry, DagValidator dagValidator) {
        this.operatorRegistry = operatorRegistry;
        this.dagValidator = dagValidator;
        this.canonicalMapper = new ObjectMapper();
        this.canonicalMapper.configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
    }

    /**
     * 返回 S4 首批可生成算子清单及其真实参数定义（版本化）。
     */
    public Map<String, Object> generatableCatalog() {
        List<Map<String, Object>> items = new ArrayList<>();
        for (OperatorDef op : operatorRegistry.listAll()) {
            if (!ALLOWED_GENERATABLE_OPERATORS.contains(op.operatorKey())) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("operatorKey", op.operatorKey());
            item.put("name", op.name());
            item.put("category", op.category());
            item.put("inPorts", op.inPorts());
            item.put("outPorts", op.outPorts());
            item.put("supportedEngines", op.supportedEngines());
            item.put("previewSupported", op.supportsPreview());
            List<Map<String, Object>> params = new ArrayList<>();
            for (ParamField f : op.paramSchema()) {
                Map<String, Object> pm = new LinkedHashMap<>();
                pm.put("name", f.name());
                pm.put("label", f.label());
                pm.put("type", f.type());
                pm.put("required", f.required());
                if (f.options() != null && !f.options().isEmpty()) {
                    if ("table_output".equals(op.operatorKey()) && "writeMode".equals(f.name())) {
                        pm.put("options", List.of("APPEND", "UPSERT"));
                    } else {
                        pm.put("options", f.options());
                    }
                }
                params.add(pm);
            }
            item.put("params", params);
            items.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("catalogVersion", OPERATOR_CATALOG_VERSION);
        out.put("count", items.size());
        out.put("operators", items);
        return out;
    }

    /**
     * 计算画布快照的确定性 SHA-256 摘要，用于应用前基线核对。
     */
    public String computeSnapshotDigest(DagDefinition dag) {
        try {
            DagDefinition normalized = normalizeDag(dag);
            byte[] json = canonicalMapper.writeValueAsBytes(normalized);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(json);
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compute DAG digest", e);
        }
    }

    /**
     * 为外部模型生成脱敏后的图摘要：仅保留拓扑、允许字段与非敏感参数，受保护节点替换为不可修改引用。
     */
    public Map<String, Object> sanitizeForModel(DagDefinition dag) {
        DagDefinition safe = normalizeDag(dag);
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (DagNode n : safe.safeNodes()) {
            boolean isProtected = isProtectedOperator(n.operatorKey());
            Map<String, Object> nm = new LinkedHashMap<>();
            nm.put("id", n.id());
            nm.put("operatorKey", n.operatorKey());
            nm.put("label", n.label());
            nm.put("protected", isProtected);
            if (isProtected) {
                nm.put("paramsSummary", "<protected:immutable>");
            } else {
                nm.put("params", maskSensitiveParams(n.safeParams()));
            }
            nodes.add(nm);
        }
        List<Map<String, Object>> edges = new ArrayList<>();
        for (DagEdge e : safe.safeEdges()) {
            Map<String, Object> em = new LinkedHashMap<>();
            em.put("id", e.id());
            em.put("source", e.source());
            em.put("target", e.target());
            em.put("sourcePort", e.sourcePort());
            em.put("targetPort", e.targetPort());
            edges.add(em);
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("version", safe.version());
        summary.put("engineMode", safe.safeEngineMode());
        summary.put("jobMode", safe.safeJobMode());
        summary.put("hasBlueGreenContext", !safe.safeBlueGreenContext().isEmpty());
        summary.put("nodes", nodes);
        summary.put("edges", edges);
        return summary;
    }

    /**
     * S4-B2 / S4-B3 主入口：根据自然语言问题或显式操作列表生成并校验 ETL 草稿。
     */
    public Map<String, Object> propose(
            long baseRevision,
            String contextRef,
            DagDefinition currentDag,
            String question,
            Map<String, Object> bindings,
            List<Map<String, Object>> explicitOperations
    ) {
        DagDefinition base = normalizeDag(currentDag);
        String digest = computeSnapshotDigest(base);

        if (explicitOperations != null && !explicitOperations.isEmpty()) {
            return applyAndValidate(baseRevision, contextRef, base, digest, explicitOperations);
        }

        String q = question == null ? "" : question.trim();
        if (q.isEmpty()) {
            return rejectedResult(baseRevision, contextRef, digest, List.of("请输入需要生成或修改的离线 ETL 需求"));
        }

        // 检查是否尝试修改/删除已有受保护节点（如脚本、PG SQL、Flink SQL）
        Optional<DagNode> targetedProtected = detectProtectedTarget(base, q);
        if (targetedProtected.isPresent()) {
            DagNode pn = targetedProtected.get();
            List<Map<String, Object>> attempted = List.of(Map.of(
                    "op", "node.update",
                    "nodeId", pn.id(),
                    "paramsPatch", Map.of("sql", "<blocked>")
            ));
            return applyAndValidate(baseRevision, contextRef, base, digest, attempted);
        }

        // 禁止生成不受支持的脚本/SQL 节点
        if (mentionsDisallowedOperator(q)) {
            String opKey = q.toLowerCase(Locale.ROOT).contains("python") ? "script_python"
                    : q.toLowerCase(Locale.ROOT).contains("shell") ? "script_shell"
                    : "script_sql";
            List<Map<String, Object>> attempted = List.of(Map.of(
                    "op", "node.add",
                    "nodeId", "n_blocked_script",
                    "operatorKey", opKey,
                    "label", "受限脚本节点",
                    "params", Map.of()
            ));
            return applyAndValidate(baseRevision, contextRef, base, digest, attempted);
        }

        // 1. 空白画布生成
        if (base.safeNodes().isEmpty()) {
            return proposeOnBlankCanvas(baseRevision, contextRef, base, digest, q, bindings);
        }

        // 2. 已有画布修改
        return proposeOnExistingCanvas(baseRevision, contextRef, base, digest, q, bindings);
    }

    /**
     * 在 Java 副本上按序应用操作，校验受保护节点/参数/端口/引擎/DAG 合法性并生成脱敏差异。
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> applyAndValidate(
            long baseRevision,
            String contextRef,
            DagDefinition currentDag,
            String snapshotDigest,
            List<Map<String, Object>> operations
    ) {
        DagDefinition base = normalizeDag(currentDag);
        String digest = (snapshotDigest != null && !snapshotDigest.isBlank())
                ? snapshotDigest : computeSnapshotDigest(base);

        List<String> proposalErrors = new ArrayList<>();
        if (operations == null || operations.isEmpty()) {
            proposalErrors.add("未生成任何可应用的图变更操作");
        }

        // 保留原图元信息与保护节点集合
        Map<String, DagNode> originalNodes = new LinkedHashMap<>();
        Set<String> protectedNodeIds = new LinkedHashSet<>();
        for (DagNode n : base.safeNodes()) {
            originalNodes.put(n.id(), deepCopyNode(n));
            if (isProtectedOperator(n.operatorKey())) {
                protectedNodeIds.add(n.id());
            }
        }
        Map<String, DagEdge> originalEdges = new LinkedHashMap<>();
        for (DagEdge e : base.safeEdges()) {
            originalEdges.put(e.id(), e);
        }

        // 计算受保护节点的上游依赖节点与连线（禁止通过删除依赖绕过保护）
        Set<String> protectedUpstreamNodes = new LinkedHashSet<>();
        Set<String> protectedUpstreamEdges = new LinkedHashSet<>();
        collectProtectedDependencies(base, protectedNodeIds, protectedUpstreamNodes, protectedUpstreamEdges);

        // 在副本上按序应用
        Map<String, DagNode> workingNodes = new LinkedHashMap<>();
        for (var entry : originalNodes.entrySet()) {
            workingNodes.put(entry.getKey(), deepCopyNode(entry.getValue()));
        }
        Map<String, DagEdge> workingEdges = new LinkedHashMap<>(originalEdges);

        double nextAutoX = computeNextAutoX(workingNodes.values());
        double nextAutoY = computeBaseAutoY(workingNodes.values());

        List<Map<String, Object>> normalizedOps = new ArrayList<>();
        if (operations != null) {
            for (int idx = 0; idx < operations.size(); idx++) {
                Map<String, Object> rawOp = operations.get(idx);
                if (rawOp == null) {
                    proposalErrors.add("第 " + (idx + 1) + " 条操作为空");
                    continue;
                }
                String opType = strVal(rawOp.get("op"));
                if (!ALLOWED_OPS.contains(opType)) {
                    proposalErrors.add("不支持或伪造的操作类型: " + opType);
                    continue;
                }
                switch (opType) {
                    case "node.add" -> {
                        String nodeId = strVal(rawOp.get("nodeId"));
                        String operatorKey = strVal(rawOp.get("operatorKey"));
                        String label = strVal(rawOp.get("label"));
                        Map<String, Object> params = rawOp.get("params") instanceof Map<?, ?> m
                                ? copyMap((Map<String, Object>) m) : new LinkedHashMap<>();

                        if (nodeId.isBlank()) {
                            proposalErrors.add("node.add 缺少 nodeId");
                            continue;
                        }
                        if (workingNodes.containsKey(nodeId)) {
                            proposalErrors.add("节点 ID 冲突，已存在节点: " + nodeId);
                            continue;
                        }
                        if (!ALLOWED_GENERATABLE_OPERATORS.contains(operatorKey)) {
                            proposalErrors.add("算子 [" + operatorKey + "] 不在 S4 受控可生成清单内，禁止生成");
                            continue;
                        }
                        Optional<OperatorDef> defOpt = operatorRegistry.find(operatorKey);
                        if (defOpt.isEmpty()) {
                            proposalErrors.add("未知算子类型: " + operatorKey);
                            continue;
                        }
                        OperatorDef def = defOpt.get();
                        validateOperatorParams(def, params, proposalErrors, nodeId);

                        Position pos = parsePosition(rawOp.get("position"));
                        if (pos == null) {
                            pos = new Position(nextAutoX, nextAutoY);
                            nextAutoX += 280;
                        }
                        String finalLabel = label.isBlank() ? def.name() : label;
                        workingNodes.put(nodeId, new DagNode(nodeId, operatorKey, finalLabel, pos, params));
                        normalizedOps.add(rawOp);
                    }
                    case "node.update" -> {
                        String nodeId = strVal(rawOp.get("nodeId"));
                        if (!workingNodes.containsKey(nodeId)) {
                            proposalErrors.add("待更新节点不存在: " + nodeId);
                            continue;
                        }
                        DagNode existing = workingNodes.get(nodeId);
                        if (protectedNodeIds.contains(nodeId) || isProtectedOperator(existing.operatorKey())) {
                            proposalErrors.add("节点 [" + existing.label() + " (" + nodeId + ")] 为受保护/未开放节点，禁止 AI 修改");
                            continue;
                        }
                        if (rawOp.containsKey("operatorKey")
                                && !existing.operatorKey().equals(strVal(rawOp.get("operatorKey")))) {
                            proposalErrors.add("禁止通过 node.update 变更节点算子类型: " + nodeId);
                            continue;
                        }
                        OperatorDef def = operatorRegistry.find(existing.operatorKey()).orElse(null);
                        if (def == null) {
                            proposalErrors.add("待更新节点算子未注册: " + existing.operatorKey());
                            continue;
                        }
                        Map<String, Object> patch = rawOp.get("paramsPatch") instanceof Map<?, ?> m
                                ? copyMap((Map<String, Object>) m) : Map.of();
                        validateOperatorParams(def, patch, proposalErrors, nodeId);

                        // 仅合并指定参数，未提及字段原样保留
                        Map<String, Object> mergedParams = copyMap(existing.safeParams());
                        mergedParams.putAll(patch);
                        String updatedLabel = rawOp.containsKey("label") && !strVal(rawOp.get("label")).isBlank()
                                ? strVal(rawOp.get("label")) : existing.label();
                        // 原坐标原样保留
                        workingNodes.put(nodeId, new DagNode(existing.id(), existing.operatorKey(), updatedLabel, existing.position(), mergedParams));
                        normalizedOps.add(rawOp);
                    }
                    case "node.remove" -> {
                        String nodeId = strVal(rawOp.get("nodeId"));
                        if (!workingNodes.containsKey(nodeId)) {
                            proposalErrors.add("待删除节点不存在: " + nodeId);
                            continue;
                        }
                        if (protectedNodeIds.contains(nodeId)) {
                            proposalErrors.add("受保护节点 [" + nodeId + "] 禁止删除");
                            continue;
                        }
                        if (protectedUpstreamNodes.contains(nodeId)) {
                            proposalErrors.add("节点 [" + nodeId + "] 是受保护节点的上游依赖，禁止通过删除依赖绕过保护");
                            continue;
                        }
                        workingNodes.remove(nodeId);
                        workingEdges.entrySet().removeIf(e ->
                                nodeId.equals(e.getValue().source()) || nodeId.equals(e.getValue().target()));
                        normalizedOps.add(rawOp);
                    }
                    case "edge.add" -> {
                        String edgeId = strVal(rawOp.get("edgeId"));
                        String source = strVal(rawOp.get("source"));
                        String target = strVal(rawOp.get("target"));
                        String sourcePort = strVal(rawOp.get("sourcePort"));
                        String targetPort = strVal(rawOp.get("targetPort"));
                        if (sourcePort.isBlank()) sourcePort = "out";
                        if (targetPort.isBlank()) targetPort = "in";
                        if (edgeId.isBlank()) {
                            edgeId = "e_" + source + "_" + target;
                        }
                        if (workingEdges.containsKey(edgeId)) {
                            proposalErrors.add("连线 ID 冲突: " + edgeId);
                            continue;
                        }
                        if (!workingNodes.containsKey(source) || !workingNodes.containsKey(target)) {
                            proposalErrors.add("连线引用了不存在的节点: " + source + " -> " + target);
                            continue;
                        }
                        if (source.equals(target)) {
                            proposalErrors.add("节点不能自环连线: " + source);
                            continue;
                        }
                        DagNode srcNode = workingNodes.get(source);
                        DagNode tgtNode = workingNodes.get(target);
                        int srcOut = operatorRegistry.find(srcNode.operatorKey()).map(OperatorDef::outPorts).orElse(1);
                        int tgtIn = operatorRegistry.find(tgtNode.operatorKey()).map(OperatorDef::inPorts).orElse(1);
                        if (srcOut <= 0) {
                            proposalErrors.add("源节点 [" + srcNode.label() + "] 无输出端口，禁止作为连线起点");
                            continue;
                        }
                        if (tgtIn <= 0) {
                            proposalErrors.add("目标节点 [" + tgtNode.label() + "] 无输入端口，禁止作为连线终点");
                            continue;
                        }
                        final String sp = sourcePort;
                        final String tp = targetPort;
                        boolean dup = workingEdges.values().stream().anyMatch(e ->
                                source.equals(e.source()) && target.equals(e.target())
                                        && Objects.equals(sp, e.sourcePort()) && Objects.equals(tp, e.targetPort()));
                        if (dup) {
                            proposalErrors.add("重复连线: " + source + " -> " + target);
                            continue;
                        }
                        workingEdges.put(edgeId, new DagEdge(edgeId, source, target, sourcePort, targetPort));
                        normalizedOps.add(rawOp);
                    }
                    case "edge.remove" -> {
                        String edgeId = strVal(rawOp.get("edgeId"));
                        if (!workingEdges.containsKey(edgeId)) {
                            proposalErrors.add("待删除连线不存在: " + edgeId);
                            continue;
                        }
                        if (protectedUpstreamEdges.contains(edgeId)) {
                            proposalErrors.add("连线 [" + edgeId + "] 是受保护节点的上游依赖连线，禁止删除");
                            continue;
                        }
                        workingEdges.remove(edgeId);
                        normalizedOps.add(rawOp);
                    }
                }
            }
        }

        // 构造候选图：严格保留 version, engineMode, jobMode, blueGreenContext
        DagDefinition proposedDag = new DagDefinition(
                base.version(),
                new ArrayList<>(workingNodes.values()),
                new ArrayList<>(workingEdges.values()),
                base.engineMode(),
                base.jobMode(),
                base.blueGreenContext() != null ? copyMap(base.blueGreenContext()) : null
        );

        // 调用原 /api/etl/validate 对应的 DagValidator（不调用 preview、保存、run）
        ValidationResult validation = dagValidator.validate(proposedDag);

        boolean valid = proposalErrors.isEmpty() && validation.valid();
        boolean formalOnly = validation.valid()
                && validation.previewErrors() != null
                && !validation.previewErrors().isEmpty();

        Map<String, Object> diff = computeMaskedDiff(originalNodes, originalEdges, workingNodes, workingEdges);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("catalogVersion", OPERATOR_CATALOG_VERSION);
        result.put("baseRevision", baseRevision);
        result.put("contextRef", contextRef == null ? "" : contextRef);
        result.put("snapshotDigest", digest);
        result.put("operations", normalizedOps);
        result.put("diff", diff);
        result.put("proposalErrors", proposalErrors);
        result.put("valid", valid);
        result.put("applyAllowed", valid);
        result.put("nodeErrors", validation.nodeErrors() != null ? validation.nodeErrors() : List.of());
        result.put("graphErrors", validation.graphErrors() != null ? validation.graphErrors() : List.of());
        result.put("effectiveEngine", validation.effectiveEngine());
        result.put("routeReason", validation.routeReason());
        result.put("previewErrors", validation.previewErrors() != null ? validation.previewErrors() : List.of());
        result.put("formalOnly", formalOnly);
        result.put("formalOnlyHint", formalOnly
                ? "当前流程包含仅支持正式运行的节点，无法本地预运行，已保留其原配置。"
                : null);
        // 无效图不得返回可应用的 proposedDag
        result.put("proposedDag", valid ? proposedDag : null);
        return result;
    }

    private Map<String, Object> proposeOnBlankCanvas(
            long baseRevision,
            String contextRef,
            DagDefinition base,
            String digest,
            String question,
            Map<String, Object> bindings
    ) {
        Map<String, Object> safeBindings = bindings != null ? bindings : Map.of();
        Long sourceDsId = parseLong(safeBindings.get("sourceDatasourceId"));
        String sourceTable = strVal(safeBindings.get("sourceTable"));
        Long resourceId = parseLong(safeBindings.get("resourceId"));
        Long targetDsId = parseLong(safeBindings.get("targetDatasourceId"));
        String targetTable = strVal(safeBindings.get("targetTable"));

        boolean hasInputBinding = (sourceDsId != null && !sourceTable.isBlank()) || resourceId != null;
        boolean hasOutputBinding = targetDsId != null && !targetTable.isBlank();

        if (!hasInputBinding || !hasOutputBinding) {
            List<String> missing = new ArrayList<>();
            if (!hasInputBinding) missing.add("输入数据源与源表（或已登记数据资源）");
            if (!hasOutputBinding) missing.add("输出目标数据源与目标表");
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("catalogVersion", OPERATOR_CATALOG_VERSION);
            res.put("baseRevision", baseRevision);
            res.put("contextRef", contextRef == null ? "" : contextRef);
            res.put("snapshotDigest", digest);
            res.put("needsBindings", true);
            res.put("missingBindings", missing);
            res.put("valid", false);
            res.put("applyAllowed", false);
            res.put("proposalErrors", List.of("请先从现有资源中选择 " + String.join("、", missing) + "，AI 禁止猜测连接与表名。"));
            res.put("operations", List.of());
            res.put("diff", emptyDiff());
            res.put("nodeErrors", List.of());
            res.put("graphErrors", List.of());
            res.put("previewErrors", List.of());
            res.put("formalOnly", false);
            res.put("proposedDag", null);
            return res;
        }

        List<Map<String, Object>> ops = new ArrayList<>();
        String inputId = "n_ai_input_1";
        if (resourceId != null) {
            ops.add(Map.of(
                    "op", "node.add",
                    "nodeId", inputId,
                    "operatorKey", "resource_input",
                    "label", "数据资源输入",
                    "position", Map.of("x", 100, "y", 160),
                    "params", Map.of("resourceId", resourceId)
            ));
        } else {
            ops.add(Map.of(
                    "op", "node.add",
                    "nodeId", inputId,
                    "operatorKey", "table_input",
                    "label", "表输入",
                    "position", Map.of("x", 100, "y", 160),
                    "params", Map.of("datasourceId", sourceDsId, "tableName", sourceTable)
            ));
        }

        String prevId = inputId;
        double curX = 380;

        // 解析过滤条件（如 "过滤 id > 5"）
        String cond = extractCondition(question);
        if (!cond.isBlank()) {
            String filterId = "n_ai_filter_1";
            ops.add(Map.of(
                    "op", "node.add",
                    "nodeId", filterId,
                    "operatorKey", "filter",
                    "label", "数据过滤",
                    "position", Map.of("x", curX, "y", 160),
                    "params", Map.of("condition", cond)
            ));
            ops.add(Map.of(
                    "op", "edge.add",
                    "edgeId", "e_ai_" + prevId + "_" + filterId,
                    "source", prevId,
                    "target", filterId,
                    "sourcePort", "out",
                    "targetPort", "in"
            ));
            prevId = filterId;
            curX += 280;
        }

        // 去重
        if (question.contains("去重")) {
            String dedupId = "n_ai_dedup_1";
            ops.add(Map.of(
                    "op", "node.add",
                    "nodeId", dedupId,
                    "operatorKey", "clean_dedup",
                    "label", "数据去重",
                    "position", Map.of("x", curX, "y", 160),
                    "params", Map.of("keys", "")
            ));
            ops.add(Map.of(
                    "op", "edge.add",
                    "edgeId", "e_ai_" + prevId + "_" + dedupId,
                    "source", prevId,
                    "target", dedupId,
                    "sourcePort", "out",
                    "targetPort", "in"
            ));
            prevId = dedupId;
            curX += 280;
        }

        // 输出（默认 APPEND，禁止自动 OVERWRITE）
        String outputId = "n_ai_output_1";
        ops.add(Map.of(
                "op", "node.add",
                "nodeId", outputId,
                "operatorKey", "table_output",
                "label", "表输出",
                "position", Map.of("x", curX, "y", 160),
                "params", Map.of(
                        "datasourceId", targetDsId,
                        "tableName", targetTable,
                        "writeMode", "APPEND"
                )
        ));
        ops.add(Map.of(
                "op", "edge.add",
                "edgeId", "e_ai_" + prevId + "_" + outputId,
                "source", prevId,
                "target", outputId,
                "sourcePort", "out",
                "targetPort", "in"
        ));

        return applyAndValidate(baseRevision, contextRef, base, digest, ops);
    }

    private Map<String, Object> proposeOnExistingCanvas(
            long baseRevision,
            String contextRef,
            DagDefinition base,
            String digest,
            String question,
            Map<String, Object> bindings
    ) {
        List<Map<String, Object>> ops = new ArrayList<>();

        // 1. 尝试识别对已有过滤节点的条件修改（如 "将条件改为 id >= 6"）
        String cond = extractCondition(question);
        if (!cond.isBlank()) {
            Optional<DagNode> existingFilter = base.safeNodes().stream()
                    .filter(n -> "filter".equals(n.operatorKey()) || "clean_filter".equals(n.operatorKey()))
                    .findFirst();
            if (existingFilter.isPresent()) {
                ops.add(Map.of(
                        "op", "node.update",
                        "nodeId", existingFilter.get().id(),
                        "paramsPatch", Map.of("condition", cond)
                ));
                return applyAndValidate(baseRevision, contextRef, base, digest, ops);
            }
            // 若没有过滤节点，则在输入节点后或输出节点前插入过滤节点
            String newId = uniqueNodeId(base, "n_ai_filter");
            ops.add(Map.of(
                    "op", "node.add",
                    "nodeId", newId,
                    "operatorKey", "filter",
                    "label", "数据过滤",
                    "params", Map.of("condition", cond)
            ));
            // 连接最后一个非输出节点 -> filter
            base.safeNodes().stream()
                    .filter(n -> !"table_output".equals(n.operatorKey()) && !"es_output".equals(n.operatorKey()))
                    .reduce((first, second) -> second)
                    .ifPresent(src -> ops.add(Map.of(
                            "op", "edge.add",
                            "edgeId", uniqueEdgeId(base, "e_ai_" + src.id() + "_" + newId),
                            "source", src.id(),
                            "target", newId,
                            "sourcePort", "out",
                            "targetPort", "in"
                    )));
            return applyAndValidate(baseRevision, contextRef, base, digest, ops);
        }

        // 2. 去重节点追加
        if (question.contains("去重")) {
            String newId = uniqueNodeId(base, "n_ai_dedup");
            ops.add(Map.of(
                    "op", "node.add",
                    "nodeId", newId,
                    "operatorKey", "clean_dedup",
                    "label", "数据去重",
                    "params", Map.of("keys", "")
            ));
            base.safeNodes().stream()
                    .filter(n -> !"table_output".equals(n.operatorKey()) && !"es_output".equals(n.operatorKey()))
                    .reduce((first, second) -> second)
                    .ifPresent(src -> ops.add(Map.of(
                            "op", "edge.add",
                            "edgeId", uniqueEdgeId(base, "e_ai_" + src.id() + "_" + newId),
                            "source", src.id(),
                            "target", newId,
                            "sourcePort", "out",
                            "targetPort", "in"
                    )));
            return applyAndValidate(baseRevision, contextRef, base, digest, ops);
        }

        return rejectedResult(baseRevision, contextRef, digest,
                List.of("未能从指令中解析出明确的受控算子修改（支持：过滤条件修改/新增、去重、类型转换、删列及空白画布构建），请明确目标条件或字段。"));
    }

    private void validateOperatorParams(OperatorDef def, Map<String, Object> params, List<String> errors, String nodeId) {
        if (params == null) return;
        Map<String, ParamField> schemaMap = new LinkedHashMap<>();
        for (ParamField f : def.paramSchema()) {
            schemaMap.put(f.name(), f);
        }
        for (var entry : params.entrySet()) {
            String key = entry.getKey();
            Object val = entry.getValue();
            if (!schemaMap.containsKey(key)) {
                errors.add("节点 [" + nodeId + "] 包含未知参数字段: " + key);
                continue;
            }
            if ("table_output".equals(def.operatorKey()) && "writeMode".equals(key)) {
                String wm = strVal(val).toUpperCase(Locale.ROOT);
                if ("OVERWRITE".equals(wm)) {
                    errors.add("节点 [" + nodeId + "] 禁止 AI 自动设置 writeMode=OVERWRITE（防覆盖保护）");
                } else if (!wm.isBlank() && !Set.of("APPEND", "UPSERT").contains(wm)) {
                    errors.add("节点 [" + nodeId + "] 的 writeMode 仅允许 APPEND 或 UPSERT");
                }
            }
            if (("filter".equals(def.operatorKey()) || "clean_filter".equals(def.operatorKey()))
                    && "condition".equals(key)) {
                String cond = strVal(val);
                if (DANGEROUS_CONDITION_PATTERN.matcher(cond).find()) {
                    errors.add("节点 [" + nodeId + "] 过滤条件包含禁止的 SQL 关键字或语句分隔符");
                }
            }
            if ("table_input".equals(def.operatorKey()) && "whereClause".equals(key)) {
                String where = strVal(val);
                if (!where.isBlank() && DANGEROUS_CONDITION_PATTERN.matcher(where).find()) {
                    errors.add("节点 [" + nodeId + "] whereClause 包含禁止的 SQL 关键字或语句分隔符");
                }
            }
            ParamField pf = schemaMap.get(key);
            if ("select".equals(pf.type()) && pf.options() != null && !pf.options().isEmpty()) {
                String s = strVal(val);
                if (!s.isBlank() && !pf.options().contains(s)) {
                    errors.add("节点 [" + nodeId + "] 参数 [" + key + "] 取值非法: " + s);
                }
            }
        }
    }

    private void collectProtectedDependencies(
            DagDefinition dag,
            Set<String> protectedNodeIds,
            Set<String> upstreamNodes,
            Set<String> upstreamEdges
    ) {
        if (protectedNodeIds.isEmpty()) return;
        Map<String, List<DagEdge>> incoming = new HashMap<>();
        for (DagEdge e : dag.safeEdges()) {
            incoming.computeIfAbsent(e.target(), k -> new ArrayList<>()).add(e);
        }
        Deque<String> queue = new ArrayDeque<>(protectedNodeIds);
        Set<String> visited = new HashSet<>(protectedNodeIds);
        while (!queue.isEmpty()) {
            String cur = queue.poll();
            for (DagEdge e : incoming.getOrDefault(cur, List.of())) {
                upstreamEdges.add(e.id());
                if (!protectedNodeIds.contains(e.source())) {
                    upstreamNodes.add(e.source());
                }
                if (visited.add(e.source())) {
                    queue.add(e.source());
                }
            }
        }
    }

    private Map<String, Object> computeMaskedDiff(
            Map<String, DagNode> origNodes,
            Map<String, DagEdge> origEdges,
            Map<String, DagNode> newNodes,
            Map<String, DagEdge> newEdges
    ) {
        List<Map<String, Object>> addedNodes = new ArrayList<>();
        List<Map<String, Object>> updatedNodes = new ArrayList<>();
        List<Map<String, Object>> removedNodes = new ArrayList<>();

        for (var entry : newNodes.entrySet()) {
            String id = entry.getKey();
            DagNode now = entry.getValue();
            if (!origNodes.containsKey(id)) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("nodeId", now.id());
                m.put("operatorKey", now.operatorKey());
                m.put("label", now.label());
                m.put("params", maskSensitiveParams(now.safeParams()));
                addedNodes.add(m);
            } else {
                DagNode before = origNodes.get(id);
                List<Map<String, Object>> paramChanges = new ArrayList<>();
                Set<String> allKeys = new LinkedHashSet<>();
                allKeys.addAll(before.safeParams().keySet());
                allKeys.addAll(now.safeParams().keySet());
                for (String k : allKeys) {
                    Object bv = before.safeParams().get(k);
                    Object av = now.safeParams().get(k);
                    if (!Objects.equals(bv, av)) {
                        Map<String, Object> ch = new LinkedHashMap<>();
                        ch.put("field", k);
                        ch.put("before", maskIfSensitive(k, bv));
                        ch.put("after", maskIfSensitive(k, av));
                        paramChanges.add(ch);
                    }
                }
                if (!Objects.equals(before.label(), now.label()) || !paramChanges.isEmpty()) {
                    Map<String, Object> u = new LinkedHashMap<>();
                    u.put("nodeId", now.id());
                    u.put("operatorKey", now.operatorKey());
                    u.put("labelBefore", before.label());
                    u.put("labelAfter", now.label());
                    u.put("paramChanges", paramChanges);
                    updatedNodes.add(u);
                }
            }
        }
        for (var entry : origNodes.entrySet()) {
            if (!newNodes.containsKey(entry.getKey())) {
                DagNode old = entry.getValue();
                removedNodes.add(Map.of(
                        "nodeId", old.id(),
                        "operatorKey", old.operatorKey(),
                        "label", old.label()
                ));
            }
        }

        List<Map<String, Object>> addedEdges = new ArrayList<>();
        List<Map<String, Object>> removedEdges = new ArrayList<>();
        for (var entry : newEdges.entrySet()) {
            if (!origEdges.containsKey(entry.getKey())) {
                DagEdge e = entry.getValue();
                addedEdges.add(Map.of(
                        "edgeId", e.id(),
                        "source", e.source(),
                        "target", e.target(),
                        "sourcePort", e.sourcePort() == null ? "out" : e.sourcePort(),
                        "targetPort", e.targetPort() == null ? "in" : e.targetPort()
                ));
            }
        }
        for (var entry : origEdges.entrySet()) {
            if (!newEdges.containsKey(entry.getKey())) {
                DagEdge e = entry.getValue();
                removedEdges.add(Map.of(
                        "edgeId", e.id(),
                        "source", e.source(),
                        "target", e.target()
                ));
            }
        }

        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("addedNodes", addedNodes);
        diff.put("updatedNodes", updatedNodes);
        diff.put("removedNodes", removedNodes);
        diff.put("addedEdges", addedEdges);
        diff.put("removedEdges", removedEdges);
        return diff;
    }

    private static Map<String, Object> emptyDiff() {
        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("addedNodes", List.of());
        diff.put("updatedNodes", List.of());
        diff.put("removedNodes", List.of());
        diff.put("addedEdges", List.of());
        diff.put("removedEdges", List.of());
        return diff;
    }

    private Map<String, Object> rejectedResult(long baseRevision, String contextRef, String digest, List<String> errors) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("catalogVersion", OPERATOR_CATALOG_VERSION);
        res.put("baseRevision", baseRevision);
        res.put("contextRef", contextRef == null ? "" : contextRef);
        res.put("snapshotDigest", digest);
        res.put("operations", List.of());
        res.put("diff", emptyDiff());
        res.put("proposalErrors", errors);
        res.put("valid", false);
        res.put("applyAllowed", false);
        res.put("nodeErrors", List.of());
        res.put("graphErrors", List.of());
        res.put("previewErrors", List.of());
        res.put("formalOnly", false);
        res.put("proposedDag", null);
        return res;
    }

    public static boolean isProtectedOperator(String operatorKey) {
        return operatorKey == null || !ALLOWED_GENERATABLE_OPERATORS.contains(operatorKey);
    }

    private Optional<DagNode> detectProtectedTarget(DagDefinition dag, String question) {
        String lower = question.toLowerCase(Locale.ROOT);
        boolean mentionsScript = lower.contains("脚本") || lower.contains("script") || lower.contains("pg_sql")
                || lower.contains("flink_sql") || lower.contains("python") || lower.contains("shell")
                || lower.contains("删除") || lower.contains("修改sql");
        if (!mentionsScript) return Optional.empty();
        return dag.safeNodes().stream()
                .filter(n -> isProtectedOperator(n.operatorKey()))
                .filter(n -> lower.contains(n.operatorKey().toLowerCase(Locale.ROOT))
                        || (n.label() != null && !n.label().isBlank() && lower.contains(n.label().toLowerCase(Locale.ROOT)))
                        || lower.contains("脚本"))
                .findFirst();
    }

    private boolean mentionsDisallowedOperator(String question) {
        String lower = question.toLowerCase(Locale.ROOT);
        return lower.contains("python脚本") || lower.contains("script_python")
                || lower.contains("shell脚本") || lower.contains("script_shell")
                || lower.contains("pg_sql_script") || lower.contains("flink_sql")
                || lower.contains("自定义sql") || lower.contains("原生sql");
    }

    private String extractCondition(String question) {
        Matcher m = SIMPLE_CONDITION_EXTRACT.matcher(question);
        if (m.find()) {
            return m.group(1).trim().replaceAll("\\s+", " ");
        }
        return "";
    }

    private static DagDefinition normalizeDag(DagDefinition dag) {
        if (dag == null) {
            return new DagDefinition("1.0", List.of(), List.of(), "AUTO", null, null);
        }
        return new DagDefinition(
                dag.version() == null ? "1.0" : dag.version(),
                dag.safeNodes(),
                dag.safeEdges(),
                dag.engineMode(),
                dag.jobMode(),
                dag.blueGreenContext()
        );
    }

    private static DagNode deepCopyNode(DagNode n) {
        Position p = n.position() != null ? new Position(n.position().x(), n.position().y()) : new Position(100, 160);
        return new DagNode(n.id(), n.operatorKey(), n.label(), p, copyMap(n.safeParams()));
    }

    private static Map<String, Object> copyMap(Map<String, Object> src) {
        if (src == null) return new LinkedHashMap<>();
        Map<String, Object> out = new LinkedHashMap<>();
        for (var e : src.entrySet()) {
            Object v = e.getValue();
            if (v instanceof Map<?, ?> m) {
                @SuppressWarnings("unchecked")
                Map<String, Object> sub = copyMap((Map<String, Object>) m);
                out.put(e.getKey(), sub);
            } else if (v instanceof List<?> l) {
                out.put(e.getKey(), new ArrayList<>(l));
            } else {
                out.put(e.getKey(), v);
            }
        }
        return out;
    }

    private static Map<String, Object> maskSensitiveParams(Map<String, Object> params) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (params == null) return out;
        for (var e : params.entrySet()) {
            out.put(e.getKey(), maskIfSensitive(e.getKey(), e.getValue()));
        }
        return out;
    }

    private static Object maskIfSensitive(String key, Object val) {
        if (val == null) return null;
        String lowerKey = key == null ? "" : key.toLowerCase(Locale.ROOT);
        for (String tok : SENSITIVE_KEY_TOKENS) {
            if (lowerKey.contains(tok)) {
                return "***";
            }
        }
        return val;
    }

    private static double computeNextAutoX(Collection<DagNode> nodes) {
        double maxX = 100;
        boolean any = false;
        for (DagNode n : nodes) {
            if (n.position() != null) {
                any = true;
                maxX = Math.max(maxX, n.position().x());
            }
        }
        return any ? maxX + 280 : 100;
    }

    private static double computeBaseAutoY(Collection<DagNode> nodes) {
        for (DagNode n : nodes) {
            if (n.position() != null) {
                return n.position().y();
            }
        }
        return 160;
    }

    private static Position parsePosition(Object raw) {
        if (raw instanceof Map<?, ?> m) {
            Object xObj = m.get("x");
            Object yObj = m.get("y");
            if (xObj instanceof Number x && yObj instanceof Number y) {
                return new Position(x.doubleValue(), y.doubleValue());
            }
        }
        return null;
    }

    private static String uniqueNodeId(DagDefinition dag, String prefix) {
        Set<String> used = new HashSet<>();
        for (DagNode n : dag.safeNodes()) used.add(n.id());
        int i = 1;
        while (used.contains(prefix + "_" + i)) i++;
        return prefix + "_" + i;
    }

    private static String uniqueEdgeId(DagDefinition dag, String prefix) {
        Set<String> used = new HashSet<>();
        for (DagEdge e : dag.safeEdges()) used.add(e.id());
        if (!used.contains(prefix)) return prefix;
        int i = 2;
        while (used.contains(prefix + "_" + i)) i++;
        return prefix + "_" + i;
    }

    private static String strVal(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static Long parseLong(Object o) {
        if (o == null) return null;
        if (o instanceof Number n) return n.longValue();
        String s = String.valueOf(o).trim();
        if (s.isEmpty()) return null;
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
