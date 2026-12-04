package com.datacollect.etl.flink;

import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.datasource.FileResourceService;
import com.datacollect.etl.DagModels;
import com.datacollect.etl.DagValidator;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * 通用 X6 DAG 到 Flink Batch JobSpec JSON 编译器与自动路由决策器。
 */
@Component
public class FlinkDagCompiler {
    private static final long AUTO_FLINK_FILE_BYTES_THRESHOLD = 50L * 1024 * 1024;

    private final DagValidator validator;
    private final FileResourceService fileResourceService;
    private final DataSourceService dataSourceService;
    private final ObjectMapper objectMapper;

    public FlinkDagCompiler(
            DagValidator validator,
            FileResourceService fileResourceService,
            DataSourceService dataSourceService,
            ObjectMapper objectMapper) {
        this.validator = validator;
        this.fileResourceService = fileResourceService;
        this.dataSourceService = dataSourceService;
        this.objectMapper = objectMapper;
    }

    public boolean shouldUseFlink(DagModels.DagDefinition dag, String pipelineEngineMode) {
        String mode = (pipelineEngineMode != null && !pipelineEngineMode.isBlank())
                ? pipelineEngineMode.toUpperCase(Locale.ROOT)
                : dag.safeEngineMode();
        if ("FLINK".equals(mode)) return true;
        if ("LOCAL".equals(mode)) return false;

        // AUTO 模式：包含任意 spatial_* / flink_sql 算子或输入文件 > 50MB 时自动路由至 Flink 批引擎
        for (DagModels.DagNode node : dag.safeNodes()) {
            String key = node.operatorKey();
            if (key != null && (key.startsWith("spatial_") || "flink_sql".equals(key))) {
                return true;
            }
            if ("csv_input".equals(key) || "spatial_file_input".equals(key)) {
                Object fileIdObj = node.safeParams().get("fileId");
                if (fileIdObj != null && !fileIdObj.toString().isBlank()) {
                    try {
                        Map<String, Object> fileRec = fileResourceService.getById(Long.parseLong(fileIdObj.toString()));
                        Object sz = fileRec.get("size_bytes");
                        if (sz instanceof Number n && n.longValue() > AUTO_FLINK_FILE_BYTES_THRESHOLD) {
                            return true;
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        return false;
    }

    public String detectPlaceJobMode(DagModels.DagDefinition dag) {
        if (dag == null) return null;
        String explicit = dag.safeJobMode();
        if ("STAGED_ZERO_CODE".equals(explicit)) {
            return "STAGED_ZERO_CODE";
        }
        if ("PLACE_DWD_STANDARDIZE".equals(explicit) || "PLACE_DWS_FUSE_AND_PUBLISH".equals(explicit)) {
            return explicit;
        }
        // 若画布包含 pg_sql_script 或声明了 blueGreenContext，则进入通用分阶段编排引擎
        if (!dag.safeBlueGreenContext().isEmpty()) {
            return "STAGED_ZERO_CODE";
        }
        for (DagModels.DagNode n : dag.safeNodes()) {
            if ("pg_sql_script".equals(n.operatorKey())) {
                return "STAGED_ZERO_CODE";
            }
        }
        boolean hasDwdSink = false;
        boolean hasSpatialOrCsv = false;
        boolean hasSpatialJoin = false;
        boolean hasPlaceEsSink = false;
        for (DagModels.DagNode n : dag.safeNodes()) {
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

    public String compileJobSpecJson(String jobName, Long instanceId, DagModels.DagDefinition dag, int parallelism) {
        String placeJobMode = detectPlaceJobMode(dag);
        if ("PLACE_DWD_STANDARDIZE".equals(placeJobMode)) {
            return compilePlaceDwdJobSpecJson(jobName, instanceId, dag, parallelism);
        }

        DagModels.ValidationResult vr = validator.validate(dag);
        if (!vr.valid()) {
            String msg = !vr.graphErrors().isEmpty()
                    ? String.join("; ", vr.graphErrors())
                    : vr.nodeErrors().stream().map(e -> e.nodeLabel() + ": " + e.message()).reduce((a, b) -> a + "; " + b).orElse("DAG 校验失败");
            throw new BusinessException("Flink DAG 参数校验未通过: " + msg);
        }

        List<DagModels.DagNode> ordered = validator.topologicalOrder(dag);
        return compileNodesToJobSpecJson(jobName, instanceId, ordered, dag.safeEdges(), parallelism);
    }

    public String compileSubgraphJobSpecJson(String jobName, Long instanceId,
                                             List<DagModels.DagNode> orderedNodes,
                                             List<DagModels.DagEdge> edges,
                                             int parallelism) {
        return compileNodesToJobSpecJson(jobName, instanceId, orderedNodes, edges, parallelism);
    }

    private String compileNodesToJobSpecJson(String jobName, Long instanceId,
                                             List<DagModels.DagNode> ordered,
                                             List<DagModels.DagEdge> edges,
                                             int parallelism) {
        Set<String> nodeIds = new HashSet<>();
        for (DagModels.DagNode n : ordered) nodeIds.add(n.id());
        Map<String, List<String>> incoming = new HashMap<>();
        for (DagModels.DagEdge e : edges) {
            if (nodeIds.contains(e.source()) && nodeIds.contains(e.target())) {
                incoming.computeIfAbsent(e.target(), k -> new ArrayList<>()).add(e.source());
            }
        }

        List<Map<String, Object>> compiledNodes = new ArrayList<>();
        for (DagModels.DagNode node : ordered) {
            Map<String, Object> resolvedParams = new LinkedHashMap<>(node.safeParams());
            String op = node.operatorKey();

            if ("csv_input".equals(op) || "spatial_file_input".equals(op)) {
                Long fileId = Long.parseLong(resolvedParams.get("fileId").toString());
                Map<String, Object> fileRec = fileResourceService.getById(fileId);
                String bucket = String.valueOf(fileRec.get("bucket"));
                String objKey = String.valueOf(fileRec.get("object_key"));
                resolvedParams.put("uri", "s3a://" + bucket + "/" + objKey);
                resolvedParams.put("fileName", String.valueOf(fileRec.getOrDefault("name", "")));
            } else if ("table_input".equals(op) || "sql_input".equals(op) || "table_output".equals(op)) {
                Long dsId = Long.parseLong(resolvedParams.get("datasourceId").toString());
                DataSourceConfigDto.ConnInfo info = dataSourceService.getConnInfo(dsId);
                resolvedParams.put("jdbcUrl", buildContainerJdbcUrl(info));
                resolvedParams.put("username", info.username());
                resolvedParams.put("password", info.plainPassword());
            } else if ("es_output".equals(op)) {
                Long dsId = Long.parseLong(resolvedParams.get("datasourceId").toString());
                DataSourceConfigDto.ConnInfo info = dataSourceService.getConnInfo(dsId);
                int port = info.port() != null ? info.port() : 9200;
                resolvedParams.put("baseUrl", "http://" + info.host() + ":" + port);
                resolvedParams.put("username", info.username() != null ? info.username() : "");
                resolvedParams.put("password", info.plainPassword() != null ? info.plainPassword() : "");
            } else if ("quality_gate".equals(op)) {
                Object qDsObj = resolvedParams.get("quarantineDatasourceId");
                if (qDsObj != null && !qDsObj.toString().isBlank()) {
                    Long qDsId = Long.parseLong(qDsObj.toString());
                    DataSourceConfigDto.ConnInfo info = dataSourceService.getConnInfo(qDsId);
                    resolvedParams.put("quarantineJdbcUrl", buildContainerJdbcUrl(info));
                    resolvedParams.put("quarantineUsername", info.username());
                    resolvedParams.put("quarantinePassword", info.plainPassword());
                }
            }

            Map<String, Object> cn = new LinkedHashMap<>();
            cn.put("id", node.id());
            cn.put("label", node.label());
            cn.put("operatorKey", op);
            cn.put("upstreams", incoming.getOrDefault(node.id(), List.of()));
            cn.put("params", resolvedParams);
            compiledNodes.add(cn);
        }

        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("jobName", jobName);
        spec.put("instanceId", instanceId != null ? instanceId : 0L);
        spec.put("parallelism", Math.max(1, parallelism));
        spec.put("nodes", compiledNodes);
        try {
            return objectMapper.writeValueAsString(spec);
        } catch (Exception e) {
            throw new BusinessException("序列化 Flink JobSpec 失败: " + e.getMessage());
        }
    }

    private String compilePlaceDwdJobSpecJson(String jobName, Long instanceId, DagModels.DagDefinition dag, int parallelism) {
        DagModels.ValidationResult vr = validator.validate(dag);
        if (!vr.valid()) {
            String msg = !vr.graphErrors().isEmpty()
                    ? String.join("; ", vr.graphErrors())
                    : vr.nodeErrors().stream().map(e -> e.nodeLabel() + ": " + e.message()).reduce((a, b) -> a + "; " + b).orElse("DAG 校验失败");
            throw new BusinessException("地名标准化 DAG 参数校验未通过: " + msg);
        }

        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("jobMode", "PLACE_DWD_STANDARDIZE");
        spec.put("jobName", jobName);
        spec.put("instanceId", instanceId != null ? instanceId : 0L);
        spec.put("parallelism", Math.max(1, parallelism));

        boolean hasGeoNode = false;
        boolean hasOsmNode = false;
        boolean hasDbSink = false;
        double simplifyTol = 0.0008;

        for (DagModels.DagNode node : dag.safeNodes()) {
            String op = node.operatorKey();
            Map<String, Object> p = node.safeParams();
            if ("csv_input".equals(op) && p.get("fileId") != null && !p.get("fileId").toString().isBlank()) {
                Long fileId = Long.parseLong(p.get("fileId").toString());
                Map<String, Object> fileRec = fileResourceService.getById(fileId);
                spec.put("geoUri", "s3a://" + fileRec.get("bucket") + "/" + fileRec.get("object_key"));
                spec.put("geoFileName", String.valueOf(fileRec.getOrDefault("name", "allCountries.zip")));
                spec.put("geoZipEntry", String.valueOf(p.getOrDefault("zipEntry", "allCountries.txt")));
                if (p.get("maxRows") != null && !p.get("maxRows").toString().isBlank()) {
                    spec.put("geoMaxRows", Long.parseLong(p.get("maxRows").toString()));
                }
                hasGeoNode = true;
            } else if ("spatial_file_input".equals(op) && p.get("fileId") != null && !p.get("fileId").toString().isBlank()) {
                Long fileId = Long.parseLong(p.get("fileId").toString());
                Map<String, Object> fileRec = fileResourceService.getById(fileId);
                spec.put("osmUri", "s3a://" + fileRec.get("bucket") + "/" + fileRec.get("object_key"));
                spec.put("osmFileName", String.valueOf(fileRec.getOrDefault("name", "")));
                Object cc = p.get("defaultCountryCode");
                if (cc != null && !cc.toString().isBlank()) {
                    spec.put("defaultCountryCode", cc.toString().trim().toUpperCase(Locale.ROOT));
                }
                if (p.get("maxRows") != null && !p.get("maxRows").toString().isBlank()) {
                    spec.put("osmMaxRows", Long.parseLong(p.get("maxRows").toString()));
                }
                hasOsmNode = true;
            } else if ("spatial_simplify".equals(op) && p.get("tolerance") != null && !p.get("tolerance").toString().isBlank()) {
                try {
                    simplifyTol = Double.parseDouble(p.get("tolerance").toString());
                } catch (Exception ignored) {}
            } else if ("table_output".equals(op) && p.get("datasourceId") != null && !p.get("datasourceId").toString().isBlank()) {
                Long dsId = Long.parseLong(p.get("datasourceId").toString());
                DataSourceConfigDto.ConnInfo info = dataSourceService.getConnInfo(dsId);
                spec.put("jdbcUrl", buildContainerJdbcUrl(info));
                spec.put("dbUser", info.username());
                spec.put("dbPass", info.plainPassword());
                hasDbSink = true;
            }
        }

        if (!hasGeoNode && !hasOsmNode) {
            throw new BusinessException("PLACE_DWD_STANDARDIZE 画布缺少有效的 csv_input 或 spatial_file_input 输入节点");
        }
        if (!hasDbSink) {
            throw new BusinessException("PLACE_DWD_STANDARDIZE 画布缺少 table_output 目标数据源配置");
        }
        spec.put("simplifyTolerance", simplifyTol);
        spec.put("includeManual", hasGeoNode);

        try {
            return objectMapper.writeValueAsString(spec);
        } catch (Exception e) {
            throw new BusinessException("序列化 PLACE_DWD_STANDARDIZE JobSpec 失败: " + e.getMessage());
        }
    }

    private static String buildContainerJdbcUrl(DataSourceConfigDto.ConnInfo info) {
        String host = info.host();
        int port = info.port() != null ? info.port() : 5432;
        if ("localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host)) {
            host = "postgres";
            if (port == 15432) port = 5432;
        }
        return "jdbc:postgresql://" + host + ":" + port + "/" + (info.databaseName() != null ? info.databaseName() : "datacollect");
    }
}
