package com.datacollect.etl;

import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.datasource.FileResourceService;

import java.util.*;

import static com.datacollect.etl.DagModels.*;

/** 每次规划独立收集两种执行路径的阻塞项，预览能力单独判定。 */
final class EngineRouting {
    private final OperatorRegistry registry;
    private final GateRules gateRules;
    final Map<String,List<com.datacollect.quality.engine.SqlPushdownEngine.CheckItemSpec>> resolvedRules = new HashMap<>();
    private final FileResourceService files;
    private final DataSourceService sources;
    private final List<NodeError> local = new ArrayList<>();
    private final List<NodeError> flink = new ArrayList<>();
    private final List<NodeError> preview = new ArrayList<>();
    private final List<NodeError> errors = new ArrayList<>();
    private boolean largeFile;
    private boolean spatial;

    EngineRouting(OperatorRegistry registry, FileResourceService files, DataSourceService sources, GateRules gateRules) {
        this.gateRules = gateRules;
        this.registry = registry;
        this.files = files;
        this.sources = sources;
    }

    ValidationResult evaluate(DagDefinition dag, String requested, String job) {
        Set<String> allowed = switch (Objects.toString(job, "")) {
            case "PLACE_DWD_STANDARDIZE" -> Set.of("csv_input", "spatial_file_input", "spatial_make_point",
                    "spatial_validate_fix", "spatial_simplify", "quality_gate", "table_output");
            case "PLACE_DWS_FUSE_AND_PUBLISH" -> Set.of("table_input", "filter", "spatial_join", "table_output", "es_output");
            default -> Set.of();
        };
        boolean dedicated = !allowed.isEmpty();
        if (job != null) {
            DagNode anchor = dag.safeNodes().stream().filter(n -> "pg_sql_script".equals(n.operatorKey()))
                    .findFirst().orElse(dag.safeNodes().get(0));
            if (dedicated || !"pg_sql_script".equals(anchor.operatorKey())) {
                local.add(error(anchor, "jobMode", job + " 作业不支持本地执行"));
                preview.add(error(anchor, "jobMode", job + " 作业仅支持正式执行"));
            }
        }
        for (var n : dag.safeNodes()) {
            String key = n.operatorKey();
            spatial |= key.startsWith("spatial_");
            if (dedicated) {
                if (!allowed.contains(key)) flink.add(error(n, "operatorKey", job + " 不支持 " + key));
            } else if ("json_file_input".equals(key)) {
                flink.add(error(n, "resourceId", "Flink 不支持普通 JSON 文件资源"));
            } else {
                var def = registry.find(key).orElseThrow();
                if (!def.supportedEngines().contains("LOCAL"))
                    local.add(error(n, "operatorKey", "本地引擎不支持" + def.name()));
                if (!def.supportedEngines().contains("FLINK"))
                    flink.add(error(n, "operatorKey", "Flink 暂不支持" + def.name()));
                if (!def.supportsPreview())
                    preview.add(error(n, "operatorKey", def.name() + "仅支持正式执行，无法预运行"));
            }
            checkParameters(dag, n, dedicated);
        }
        if ("PLACE_DWD_STANDARDIZE".equals(job)) {
            if (dag.safeNodes().stream().noneMatch(n -> "csv_input".equals(n.operatorKey()) || "spatial_file_input".equals(n.operatorKey())))
                errors.add(error(dag.safeNodes().get(0), "jobMode", "地名标准化需要 CSV 或空间文件输入"));
            if (dag.safeNodes().stream().noneMatch(n -> "table_output".equals(n.operatorKey())))
                errors.add(error(dag.safeNodes().get(0), "jobMode", "地名标准化需要表输出"));
        }
        boolean auto = "AUTO".equals(requested);
        boolean preferFlink = largeFile || spatial || !local.isEmpty();
        boolean useFlink = auto ? preferFlink && flink.isEmpty() : "FLINK".equals(requested);
        if (auto && !local.isEmpty() && !flink.isEmpty()) {
            errors.addAll(local);
            errors.addAll(flink);
        } else {
            errors.addAll(useFlink ? flink : local);
        }
        if (!errors.isEmpty()) return new ValidationResult(false, errors, List.of(), null,
                auto ? "没有能执行完整流程的引擎" : requested + " 无法执行当前流程", List.of());
        String reason = "STAGED_ZERO_CODE".equals(job) ? "分阶段执行，PG 脚本由 PostgreSQL 执行"
                : job != null ? "作业模式 " + job
                : !auto ? "已指定执行引擎，全部节点兼容"
                : !useFlink && !flink.isEmpty() ? flink.get(0).nodeLabel() + " · " + flink.get(0).message()
                : !local.isEmpty() ? local.get(0).message()
                : largeFile ? "输入文件超过 50 MiB，全部节点兼容 Flink"
                : spatial ? "包含空间算子，全部节点兼容 Flink" : "全部节点兼容本地引擎";
        if (useFlink && !dedicated && dag.safeNodes().stream().anyMatch(n -> "csv_input".equals(n.operatorKey())))
            reason += "。Flink 读取 CSV 会附加 _record_locator 列，直写时请核对目标表结构";
        return new ValidationResult(true, List.of(), List.of(), useFlink ? "FLINK" : "LOCAL", reason, preview);
    }

    private void checkParameters(DagDefinition dag, DagNode n, boolean dedicated) {
        String key = n.operatorKey();
        switch (key) {
            case "table_input", "sql_input", "table_output", "es_output", "pg_sql_script" -> checkSource(n);
            case "csv_input", "spatial_file_input", "excel_input", "json_file_input" -> checkFile(n, dedicated);
            case "pivot" -> {
                String values = value(n, "pivotValues");
                if (values.isEmpty()) {
                    flink.add(error(n, "pivotValues", "Flink 需要指定透视列值，请按输出顺序填写并用逗号分隔"));
                } else {
                    Set<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
                    for (String v : values.split(",", -1)) {
                        if (v.isBlank() || !names.add(v.trim())) {
                            errors.add(error(n, "pivotValues", "透视列值不能为空或重复"));
                            break;
                        }
                    }
                }
            }
            case "quality_gate" -> {
                String field = value(n,"planId").isEmpty() ? "inlineRulesJson" : "planId";
                if (dedicated) {
                    if (!value(n,"planId").isEmpty() || !Set.of("", "[]").contains(value(n,"inlineRulesJson")))
                        errors.add(error(n,field,"地名专用作业使用固定质检，无法执行自定义门禁"));
                    break;
                }
                try {
                    var rules = gateRules.resolve(n.safeParams(), n.id());
                    resolvedRules.put(n.id(),List.copyOf(rules));
                    for (var rule : rules) {
                        if ("GEOM_VALID".equals(rule.ruleType())) {
                            var reason = error(n,field,"GEOM_VALID 仅支持 Flink 正式运行，本地可先校验几何再检查有效标记");
                            local.add(reason);
                            preview.add(reason);
                        }
                        if (!GateRules.FLINK.contains(rule.ruleType()))
                            flink.add(error(n,field,"Flink 门禁不支持规则 " + rule.ruleType()));
                    }
                    if ("QUARANTINE".equalsIgnoreCase(value(n,"failAction"))) {
                        String ds = value(n,"quarantineDatasourceId");
                        if (ds.isEmpty() != value(n,"quarantineTable").isEmpty())
                            errors.add(error(n,"quarantineTable","隔离数据源与隔离表需同时填写或同时留空"));
                        if (!ds.isEmpty() && sources != null && !"POSTGRESQL".equalsIgnoreCase(sources.getConnInfo(Long.parseLong(ds)).dsType()))
                            flink.add(error(n,"quarantineDatasourceId","Flink 隔离表需要 PostgreSQL 数据源"));
                    }
                } catch (RuntimeException ex) {
                    errors.add(error(n,field,ex.getMessage()));
                }
            }
            case "spatial_join" -> {
                String precision = value(n,"gridPrecision");
                if (!precision.isBlank() && !precision.matches("([1-9]|1[0-2])"))
                    errors.add(error(n,"gridPrecision","GeoHash 精度需为 1 至 12 的整数"));
                String type = value(n,"joinType").toUpperCase(Locale.ROOT);
                if (!Set.of("", "INNER", "LEFT", "FULL").contains(type))
                    errors.add(error(n,"joinType","空间关联仅支持 INNER、LEFT 或 FULL"));
                if (dedicated && !type.isEmpty() && !"INNER".equals(type))
                    flink.add(error(n,"joinType","地名专用作业仅支持 INNER"));
            }
            case "flink_sql" -> {
                if ("TRANSFORM".equalsIgnoreCase(value(n, "mode"))) {
                    if (value(n, "inputSchema").isEmpty())
                        errors.add(error(n, "inputSchema", "TRANSFORM 需要输入列 Schema"));
                    if (dag.safeEdges().stream().noneMatch(e -> n.id().equals(e.target())))
                        errors.add(error(n, "_input", "TRANSFORM 需要上游数据流"));
                } else if (!"STANDALONE".equalsIgnoreCase(value(n, "mode"))) {
                    errors.add(error(n, "mode", "仅支持 TRANSFORM 或 STANDALONE"));
                } else if (value(n, "resultViewName").isEmpty()) {
                    for (var edge : dag.safeEdges()) {
                        if (n.id().equals(edge.source()) && dag.safeNodes().stream().anyMatch(target ->
                                target.id().equals(edge.target()) && !"pg_sql_script".equals(target.operatorKey()))) {
                            errors.add(error(n, "resultViewName", "STANDALONE 向下游输出数据需要指定结果视图"));
                            break;
                        }
                    }
                }
            }
        }
        if ("es_output".equals(key) && Boolean.parseBoolean(value(n,"recreateIndex")) && hasBlockingGate(dag,n.id()))
            flink.add(error(n,"recreateIndex","重建索引先于批次评分执行，请关闭重建或将其放在门禁通过后的独立阶段"));
        if ("table_output".equals(key)) {
            String mode = value(n, "writeMode").toUpperCase(Locale.ROOT);
            if ("UPSERT".equals(mode) && value(n, "upsertKeys").isBlank())
                errors.add(error(n, "upsertKeys", "UPSERT 需要配置冲突键 upsertKeys"));
            if (!mode.isEmpty() && !Set.of("APPEND", "OVERWRITE", "UPSERT").contains(mode))
                errors.add(error(n, "writeMode", "未知写入模式 " + mode));
        }
        if ("es_output".equals(key) && !value(n, "indexSettingsJson").isEmpty())
            local.add(error(n, "indexSettingsJson", "本地 ES 输出不支持索引模板 indexSettingsJson，请清空该参数或选择 Flink"));
    }

    // PG 脚本是分阶段执行的边界，之前的门禁将在当前阶段开始前完成。
    private boolean hasBlockingGate(DagDefinition dag, String target) {
        var nodes = new HashMap<String,DagNode>();
        for (var n : dag.safeNodes()) nodes.put(n.id(),n);
        var seen = new HashSet<String>();
        var pending = new ArrayDeque<String>();
        pending.add(target);
        while (!pending.isEmpty()) {
            String id = pending.remove();
            if (!seen.add(id)) continue;
            var node = nodes.get(id);
            if ("pg_sql_script".equals(node.operatorKey())) continue;
            if ("quality_gate".equals(node.operatorKey()) && Set.of("","BLOCK").contains(value(node,"failAction").toUpperCase(Locale.ROOT))) return true;
            for (var e : dag.safeEdges()) if (id.equals(e.target())) pending.add(e.source());
        }
        return false;
    }

    private void checkSource(DagNode n) {
        if (sources == null) return;
        try {
            String type = sources.getConnInfo(Long.parseLong(value(n, "datasourceId"))).dsType().toUpperCase(Locale.ROOT);
            if ("es_output".equals(n.operatorKey())) {
                if (!Set.of("ELASTICSEARCH", "ES").contains(type))
                    errors.add(error(n, "datasourceId", "ES 输出需要 Elasticsearch 数据源"));
            } else if (!"POSTGRESQL".equals(type)) {
                if ("pg_sql_script".equals(n.operatorKey()) || !Set.of("MYSQL", "HIVE", "TRINO", "ICEBERG", "ORACLE", "DAMENG").contains(type)) {
                    errors.add(error(n, "datasourceId", "当前节点不支持数据源 " + type));
                    return;
                }
                flink.add(error(n, "datasourceId", "Flink 关系型读写仅支持 PostgreSQL"));
                if ("table_output".equals(n.operatorKey()) && (!"MYSQL".equals(type)
                        || "UPSERT".equalsIgnoreCase(value(n, "writeMode"))
                        || !value(n, "geomColumns").isEmpty() || !value(n, "jsonbColumns").isEmpty()))
                    local.add(error(n, "datasourceId", "本地引擎不支持该写入配置，请使用 PostgreSQL"));
            }
        } catch (NumberFormatException ex) {
            errors.add(error(n, "datasourceId", "数据源 ID 必须为整数"));
        } catch (BusinessException ex) {
            errors.add(error(n, "datasourceId", ex.getMessage()));
        }
    }

    private void checkFile(DagNode n, boolean dedicated) {
        if (files == null) return;
        try {
            var file = files.getById(Long.parseLong(value(n, "fileId")));
            largeFile |= file.get("size_bytes") instanceof Number size && size.longValue() > 50L * 1024 * 1024;
            if (!"spatial_file_input".equals(n.operatorKey())) return;
            String format = SpatialPreviewReader.detectFormat(value(n, "format"), Objects.toString(file.get("name"), ""));
            String layer = value(n, "layer").toUpperCase(Locale.ROOT);
            if (!Set.of("GEOJSON", "OSM_PBF", "GEOPACKAGE").contains(format)) {
                errors.add(error(n, "format", "不支持的空间文件格式 " + format));
            } else if (!dedicated) {
                NodeError limitation = null;
                if ("GEOPACKAGE".equals(format)) limitation = error(n, "format", "GeoPackage 仅支持 Flink 正式执行");
                else if (!layer.isEmpty() && !"ALL".equals(layer) && !("OSM_PBF".equals(format) && "POINTS".equals(layer)))
                    limitation = error(n, "layer", "本地读取不支持 " + format + " 的 " + layer + " 图层筛选");
                if (limitation != null) {
                    local.add(limitation);
                    preview.add(limitation);
                }
            }
        } catch (NumberFormatException ex) {
            errors.add(error(n, "fileId", "文件 ID 必须为整数"));
        } catch (BusinessException ex) {
            errors.add(error(n, "fileId", ex.getMessage()));
        }
    }

    private static String value(DagNode n, String field) {
        return Objects.toString(n.safeParams().get(field), "").trim();
    }

    private static NodeError error(DagNode n, String field, String message) {
        return new NodeError(n.id(), n.label(), field, message);
    }
}
