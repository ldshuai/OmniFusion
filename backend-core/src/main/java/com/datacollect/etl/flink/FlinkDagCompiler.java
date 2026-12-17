package com.datacollect.etl.flink;

import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.datasource.FileResourceService;
import com.datacollect.etl.DagModels;
import com.datacollect.etl.DagValidator;
import com.datacollect.etl.DuckRows;
import com.datacollect.etl.OperatorRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.sql.SQLException;
import java.util.*;

/**
 * 通用 X6 DAG 到 Flink Batch JobSpec JSON 编译器。
 */
@Component
public class FlinkDagCompiler {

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

    public String compileJobSpecJson(String jobName, Long instanceId, DagModels.ExecutionPlan plan, int parallelism) {
        if (!plan.validation().valid() || !"FLINK".equals(plan.validation().effectiveEngine())) {
            throw new BusinessException("需要通过校验的 Flink 执行计划");
        }
        var dag = plan.resolvedDag();
        if ("PLACE_DWD_STANDARDIZE".equals(plan.jobMode())) {
            return compilePlaceDwdJobSpecJson(jobName, instanceId, dag, parallelism);
        }

        List<DagModels.DagNode> ordered = validator.topologicalOrder(dag);
        return compileSubgraphJobSpecJson(jobName, instanceId, ordered, plan, parallelism);
    }

    public String compileSubgraphJobSpecJson(String jobName, Long instanceId,
                                             List<DagModels.DagNode> ordered,
                                             DagModels.ExecutionPlan plan, int parallelism) {
        var edges = plan.original().safeEdges();
        Set<String> nodeIds = new HashSet<>();
        for (DagModels.DagNode n : ordered) nodeIds.add(n.id());
        Map<String, List<String>> incoming = new HashMap<>();
        for (DagModels.DagEdge e : edges) {
            if (nodeIds.contains(e.source()) && nodeIds.contains(e.target())) {
                incoming.computeIfAbsent(e.target(), k -> new ArrayList<>()).add(e.source());
            }
        }

        boolean needsSchema = ordered.stream().anyMatch(n -> "spatial_join".equals(n.operatorKey()) || OperatorRegistry.BATCH_SQL.contains(n.operatorKey()));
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
                if (!"table_output".equals(op)) {
                    String where = Objects.toString(resolvedParams.get("whereClause"), "").trim();
                    String query = "sql_input".equals(op) ? resolvedParams.get("sql").toString()
                            : "SELECT * FROM " + resolvedParams.get("tableName") + (where.isEmpty() ? "" : " WHERE " + where);
                    resolvedParams.put("querySql", query);
                    if (needsSchema) resolvedParams.put("sourceColumns", describe(info, query, node));
                }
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
                var rules = plan.gateRules().get(node.id());
                if (rules == null || rules.isEmpty()) throw new BusinessException("缺少质量规则 " + node.label());
                resolvedParams.put("rules", rules);
                resolvedParams.remove("inlineRulesJson");
                Object qDsObj = "QUARANTINE".equalsIgnoreCase(Objects.toString(resolvedParams.get("failAction")))
                        ? resolvedParams.get("quarantineDatasourceId") : null;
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

    // PostgreSQL Describe 只读取结果类型，避免在 JobManager 注册 JDBC 驱动或重复执行输入查询。
    private List<Map<String, String>> describe(DataSourceConfigDto.ConnInfo info, String query, DagModels.DagNode node) {
        try (var db = dataSourceService.openJdbcConnection(info); var stmt = db.prepareStatement(query)) {
            var md = stmt.getMetaData();
            if (md == null) throw new BusinessException("节点 " + node.label() + " 的查询没有输出字段");
            var types = DuckRows.schema(md);
            var fields = new ArrayList<Map<String, String>>();
            for (int i = 1; i <= md.getColumnCount(); i++) {
                String name = md.getColumnLabel(i);
                String type = "bytea".equals(md.getColumnTypeName(i)) ? "BYTES" : types.get(name);
                fields.add(Map.of("name", name, "type", type));
            }
            return fields;
        } catch (SQLException e) {
            throw new BusinessException("节点 " + node.label() + " 无法获取输入列：" + e.getMessage());
        }
    }

    private String compilePlaceDwdJobSpecJson(String jobName, Long instanceId, DagModels.DagDefinition dag, int parallelism) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("jobMode", "PLACE_DWD_STANDARDIZE");
        spec.put("jobName", jobName);
        spec.put("instanceId", instanceId != null ? instanceId : 0L);
        spec.put("parallelism", Math.max(1, parallelism));

        boolean hasGeoNode = false;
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
            }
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
