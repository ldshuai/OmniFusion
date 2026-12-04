package com.datacollect.etl.flink;

import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.etl.DagModels;
import com.datacollect.etl.DagValidator;
import com.datacollect.message.MessageService;
import com.datacollect.service.gateway.InMemoryGatewayResultCache;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.*;

/**
 * 通用拓扑分阶段编排引擎：
 * 1. 自动解析画布 blueGreenContext 注入蓝绿运行时变量 (${inactive_slot_lower}, ${next_version}, ${new_es_index} 等)；
 * 2. 按拓扑顺序将画布切分为 Flink 数据流子图 Stage 与 pg_sql_script Stage 串行执行；
 * 3. 支持 es_output 前置建索引与后置 _refresh / _count 回填 (${es_new_count})；
 * 4. 支持 pg_sql_script 单事务/非事务执行、assertSql 守恒熔断、网关缓存清空、ES 别名切换与旧索引删除。
 */
@Component
public class StagedPipelineExecutor {
    private static final Logger log = LoggerFactory.getLogger(StagedPipelineExecutor.class);

    private final JdbcTemplate jdbc;
    private final DagValidator validator;
    private final FlinkDagCompiler flinkCompiler;
    private final FlinkRestClient flinkRestClient;
    private final DataSourceService dataSourceService;
    private final InMemoryGatewayResultCache gatewayResultCache;
    private final MessageService messageService;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public StagedPipelineExecutor(
            JdbcTemplate jdbc,
            DagValidator validator,
            FlinkDagCompiler flinkCompiler,
            FlinkRestClient flinkRestClient,
            DataSourceService dataSourceService,
            InMemoryGatewayResultCache gatewayResultCache,
            MessageService messageService,
            ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.validator = validator;
        this.flinkCompiler = flinkCompiler;
        this.flinkRestClient = flinkRestClient;
        this.dataSourceService = dataSourceService;
        this.gatewayResultCache = gatewayResultCache;
        this.messageService = messageService;
        this.objectMapper = objectMapper;
    }

    private sealed interface Stage permits FlinkStage, PgSqlStage {}
    private record FlinkStage(int index, List<DagModels.DagNode> nodes) implements Stage {}
    private record PgSqlStage(int index, DagModels.DagNode node) implements Stage {}

    public void executeForInstance(Long instId, Long pipelineId, String pipelineName,
                                   DagModels.DagDefinition dag, Long createdBy, int parallelism) {
        long t0 = System.currentTimeMillis();
        try {
            DagModels.ValidationResult vr = validator.validate(dag);
            if (!vr.valid()) {
                String msg = !vr.graphErrors().isEmpty()
                        ? String.join("; ", vr.graphErrors())
                        : vr.nodeErrors().stream().map(e -> e.nodeLabel() + ": " + e.message())
                        .reduce((a, b) -> a + "; " + b).orElse("DAG 校验失败");
                throw new BusinessException("分阶段编排 DAG 校验未通过: " + msg);
            }

            Map<String, String> ctx = resolveBlueGreenContext(dag);
            List<DagModels.DagNode> ordered = validator.topologicalOrder(dag);
            List<Stage> stages = partitionIntoStages(ordered);

            long totalIn = 0L;
            long totalOut = 0L;
            List<Map<String, Object>> stageSummaries = new ArrayList<>();

            for (Stage stage : stages) {
                long st0 = System.currentTimeMillis();
                if (stage instanceof PgSqlStage pgStage) {
                    Map<String, Object> summary = runPgSqlStage(instId, pgStage, ctx);
                    summary.put("durationMs", System.currentTimeMillis() - st0);
                    stageSummaries.add(summary);
                } else if (stage instanceof FlinkStage flinkStage) {
                    Map<String, Object> summary = runFlinkStage(instId, pipelineId, flinkStage, dag.safeEdges(), ctx, parallelism);
                    totalIn += ((Number) summary.getOrDefault("stageIn", 0L)).longValue();
                    totalOut += ((Number) summary.getOrDefault("stageOut", 0L)).longValue();
                    summary.put("durationMs", System.currentTimeMillis() - st0);
                    stageSummaries.add(summary);
                }
            }

            Map<String, Object> reconcile = new LinkedHashMap<>();
            reconcile.put("managedBy", "COORDINATOR");
            reconcile.put("engine", "STAGED_ZERO_CODE");
            reconcile.put("stageCount", stages.size());
            reconcile.put("context", ctx);
            reconcile.put("stages", stageSummaries);
            reconcile.put("durationMs", System.currentTimeMillis() - t0);

            jdbc.update(
                    "UPDATE task_instance SET status='SUCCESS', input_rows=?, output_rows=?, reconcile_json=CAST(? AS JSONB), finished_at=NOW() WHERE id=?",
                    totalIn, totalOut, objectMapper.writeValueAsString(reconcile), instId);
            log.info("Staged zero-code pipeline '{}' (id={}, inst={}) completed in {} ms ({} stages).",
                    pipelineName, pipelineId, instId, System.currentTimeMillis() - t0, stages.size());
        } catch (Exception ex) {
            String err = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            log.error("Staged zero-code pipeline '{}' (id={}, inst={}) failed: {}", pipelineName, pipelineId, instId, err);
            jdbc.update("UPDATE task_instance SET status='FAILED', error_message=?, finished_at=NOW() WHERE id=?", err, instId);
            jdbc.update("UPDATE task_node_log SET status='FAILED', error_detail=COALESCE(error_detail, ?), finished_at=NOW() WHERE instance_id=? AND status='RUNNING'",
                    err, instId);
            if (createdBy != null) {
                messageService.send(createdBy, "TASK_EVENT", "ERROR", "零代码分阶段整编失败: " + pipelineName, err, "ETL", pipelineId);
            }
        }
    }

    private Map<String, String> resolveBlueGreenContext(DagModels.DagDefinition dag) throws Exception {
        Map<String, String> ctx = new LinkedHashMap<>();
        Map<String, Object> bg = dag.safeBlueGreenContext();
        if (bg.isEmpty()) return ctx;

        String stateSql = bg.get("stateQuerySql") != null ? bg.get("stateQuerySql").toString().trim() : "";
        String esAlias = bg.get("esAlias") != null ? bg.get("esAlias").toString().trim() : "place-fused-search";
        if (!stateSql.isBlank()) {
            Map<String, Object> row;
            if (bg.get("stateDatasourceId") != null && !bg.get("stateDatasourceId").toString().isBlank()) {
                Long dsId = Long.parseLong(bg.get("stateDatasourceId").toString());
                DataSourceConfigDto.ConnInfo info = dataSourceService.getConnInfo(dsId);
                try (Connection c = openPgConnection(info);
                     Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery(stateSql)) {
                    if (!rs.next()) throw new BusinessException("蓝绿状态查询无返回行: " + stateSql);
                    row = new LinkedHashMap<>();
                    row.put("publish_version", rs.getLong("publish_version"));
                    row.put("active_slot", rs.getString("active_slot"));
                    row.put("active_es_index", rs.getString("active_es_index"));
                }
            } else {
                row = jdbc.queryForMap(stateSql);
            }
            long currentVer = ((Number) row.get("publish_version")).longValue();
            String activeSlot = String.valueOf(row.get("active_slot")).trim().toUpperCase(Locale.ROOT);
            String inactiveSlot = "A".equals(activeSlot) ? "B" : "A";
            long nextVer = currentVer + 1;
            String prevEs = row.get("active_es_index") != null ? row.get("active_es_index").toString().trim() : "";
            String newEs = esAlias + "-v" + nextVer;

            ctx.put("active_slot", activeSlot);
            ctx.put("active_slot_lower", activeSlot.toLowerCase(Locale.ROOT));
            ctx.put("inactive_slot", inactiveSlot);
            ctx.put("inactive_slot_lower", inactiveSlot.toLowerCase(Locale.ROOT));
            ctx.put("current_version", String.valueOf(currentVer));
            ctx.put("next_version", String.valueOf(nextVer));
            ctx.put("es_alias", esAlias);
            ctx.put("prev_es_index", prevEs);
            ctx.put("new_es_index", newEs);
            ctx.put("es_new_count", "0");
        }
        return ctx;
    }

    private List<Stage> partitionIntoStages(List<DagModels.DagNode> ordered) {
        List<Stage> stages = new ArrayList<>();
        List<DagModels.DagNode> pendingFlink = new ArrayList<>();
        int idx = 1;
        for (DagModels.DagNode n : ordered) {
            if ("pg_sql_script".equals(n.operatorKey())) {
                if (!pendingFlink.isEmpty()) {
                    stages.add(new FlinkStage(idx++, new ArrayList<>(pendingFlink)));
                    pendingFlink.clear();
                }
                stages.add(new PgSqlStage(idx++, n));
            } else {
                pendingFlink.add(n);
            }
        }
        if (!pendingFlink.isEmpty()) {
            stages.add(new FlinkStage(idx, pendingFlink));
        }
        return stages;
    }

    private Map<String, Object> runPgSqlStage(Long instId, PgSqlStage stage, Map<String, String> ctx) throws Exception {
        DagModels.DagNode node = stage.node();
        Map<String, Object> p = node.safeParams();
        Long dsId = Long.parseLong(p.get("datasourceId").toString());
        DataSourceConfigDto.ConnInfo info = dataSourceService.getConnInfo(dsId);

        String rawSql = substitute(str(p.get("sql")), ctx);
        boolean transactional = p.get("transactional") == null || Boolean.parseBoolean(p.get("transactional").toString());
        String assertSql = substitute(str(p.get("assertSql")), ctx);
        boolean clearCache = Boolean.parseBoolean(str(p.get("clearGatewayCache")));
        String switchEsAlias = substitute(str(p.get("switchEsAlias")), ctx);
        boolean deletePrevEs = Boolean.parseBoolean(str(p.get("deletePrevEsIndex")));

        List<String> statements = splitPgStatements(rawSql);
        long affectedTotal = 0L;
        try (Connection conn = openPgConnection(info)) {
            if (transactional) {
                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    for (String stmt : statements) {
                        boolean hasRs = st.execute(stmt);
                        if (!hasRs && st.getUpdateCount() > 0) affectedTotal += st.getUpdateCount();
                    }
                    conn.commit();
                } catch (Exception e) {
                    conn.rollback();
                    throw e;
                }
            } else {
                conn.setAutoCommit(true);
                try (Statement st = conn.createStatement()) {
                    for (String stmt : statements) {
                        boolean hasRs = st.execute(stmt);
                        if (!hasRs && st.getUpdateCount() > 0) affectedTotal += st.getUpdateCount();
                    }
                }
            }

            if (!assertSql.isBlank()) {
                conn.setAutoCommit(true);
                try (Statement st = conn.createStatement();
                     ResultSet rs = st.executeQuery(assertSql)) {
                    boolean passed = false;
                    if (rs.next()) {
                        Object val = rs.getObject(1);
                        if (val instanceof Boolean b) passed = b;
                        else if (val instanceof Number n) passed = n.doubleValue() > 0;
                        else if (val != null) passed = "true".equalsIgnoreCase(val.toString()) || "t".equalsIgnoreCase(val.toString());
                    }
                    if (!passed) {
                        String msg = "节点 [" + node.label() + "] 守恒/业务断言未通过，已熔断后续阶段";
                        jdbc.update("UPDATE task_node_log SET status='FAILED', error_detail=?, finished_at=NOW() WHERE instance_id=? AND node_id=?",
                                msg, instId, node.id());
                        throw new BusinessException(msg);
                    }
                }
            }
        }

        if (clearCache) {
            gatewayResultCache.clearAll();
        }
        if (!switchEsAlias.isBlank() && p.get("esDatasourceId") != null && !p.get("esDatasourceId").toString().isBlank()) {
            Long esDsId = Long.parseLong(p.get("esDatasourceId").toString());
            DataSourceConfigDto.ConnInfo esInfo = dataSourceService.getConnInfo(esDsId);
            String newIdx = ctx.getOrDefault("new_es_index", "");
            String prevIdx = ctx.getOrDefault("prev_es_index", "");
            if (!newIdx.isBlank()) {
                switchEsAlias(esInfo, switchEsAlias, newIdx);
                if (deletePrevEs && !prevIdx.isBlank() && !prevIdx.equals(newIdx)) {
                    deleteEsIndexQuietly(esInfo, prevIdx);
                }
            }
        }

        String logText = "Stage " + stage.index() + " PG SQL 执行成功 (" + statements.size() + " 条语句"
                + (!assertSql.isBlank() ? ", 断言 PASS" : "")
                + (clearCache ? ", 已清缓存" : "")
                + (!switchEsAlias.isBlank() ? ", 已切ES别名" : "") + ")";
        jdbc.update("UPDATE task_node_log SET status='SUCCESS', out_rows=?, log_text=?, finished_at=NOW() WHERE instance_id=? AND node_id=?",
                affectedTotal, logText, instId, node.id());

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("stage", stage.index());
        summary.put("type", "PG_SQL_SCRIPT");
        summary.put("nodeId", node.id());
        summary.put("statements", statements.size());
        summary.put("assertChecked", !assertSql.isBlank());
        return summary;
    }

    private Map<String, Object> runFlinkStage(Long instId, Long pipelineId, FlinkStage stage,
                                              List<DagModels.DagEdge> allEdges, Map<String, String> ctx, int parallelism) throws Exception {
        List<DagModels.DagNode> resolvedNodes = new ArrayList<>();
        List<DagModels.DagNode> esOutputNodes = new ArrayList<>();

        for (DagModels.DagNode n : stage.nodes()) {
            Map<String, Object> substituted = new LinkedHashMap<>();
            for (var e : n.safeParams().entrySet()) {
                Object v = e.getValue();
                substituted.put(e.getKey(), v instanceof String s ? substitute(s, ctx) : v);
            }
            DagModels.DagNode rn = new DagModels.DagNode(n.id(), n.operatorKey(), n.label(), n.position(), substituted);
            resolvedNodes.add(rn);
            if ("es_output".equals(rn.operatorKey())) {
                esOutputNodes.add(rn);
                if (Boolean.parseBoolean(str(substituted.get("recreateIndex")))) {
                    Long esDsId = Long.parseLong(substituted.get("datasourceId").toString());
                    DataSourceConfigDto.ConnInfo esInfo = dataSourceService.getConnInfo(esDsId);
                    recreateEsIndex(esInfo, str(substituted.get("indexName")), str(substituted.get("indexSettingsJson")));
                }
            }
        }

        String jobName = "staged-etl-" + pipelineId + "-inst-" + instId + "-s" + stage.index();
        String specJson = flinkCompiler.compileSubgraphJobSpecJson(jobName, instId, resolvedNodes, allEdges, parallelism);
        String flinkJobId = flinkRestClient.submitJobAsync(specJson, parallelism);
        jdbc.update("UPDATE task_instance SET flink_job_id=? WHERE id=?", flinkJobId, instId);

        FlinkRestClient.JobStatus finalStatus = waitForFlinkJob(flinkJobId, jobName);
        Map<String, Long> acc = finalStatus.accumulators();
        long stageIn = 0L;
        long stageOut = 0L;

        for (DagModels.DagNode rn : resolvedNodes) {
            long inRows = acc.getOrDefault("node." + rn.id() + ".in", 0L);
            long outRows = acc.getOrDefault("node." + rn.id() + ".out", 0L);
            if ("sql_input".equals(rn.operatorKey()) || "table_input".equals(rn.operatorKey())
                    || "spatial_file_input".equals(rn.operatorKey()) || "csv_input".equals(rn.operatorKey())) {
                stageIn += outRows;
            }
            if ("table_output".equals(rn.operatorKey()) || "es_output".equals(rn.operatorKey())) {
                stageOut += outRows;
            }
            jdbc.update(
                    "UPDATE task_node_log SET status='SUCCESS', in_rows=?, out_rows=?, log_text=?, finished_at=NOW() WHERE instance_id=? AND node_id=?",
                    inRows, outRows, "Stage " + stage.index() + " Flink Job " + flinkJobId + " [FINISHED] in=" + inRows + " out=" + outRows, instId, rn.id());
        }

        for (DagModels.DagNode esNode : esOutputNodes) {
            Map<String, Object> p = esNode.safeParams();
            Long esDsId = Long.parseLong(p.get("datasourceId").toString());
            DataSourceConfigDto.ConnInfo esInfo = dataSourceService.getConnInfo(esDsId);
            String idxName = str(p.get("indexName"));
            String refreshAfter = str(p.get("refreshIntervalAfter"));
            if (!refreshAfter.isBlank()) {
                updateEsRefreshInterval(esInfo, idxName, refreshAfter);
            }
            refreshEsIndex(esInfo, idxName);
            long esCount = queryEsCount(esInfo, idxName);
            ctx.put("es_new_count", String.valueOf(esCount));
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("stage", stage.index());
        summary.put("type", "FLINK_SUBGRAPH");
        summary.put("flinkJobId", flinkJobId);
        summary.put("stageIn", stageIn);
        summary.put("stageOut", stageOut);
        return summary;
    }

    private FlinkRestClient.JobStatus waitForFlinkJob(String jobId, String label) throws Exception {
        while (true) {
            FlinkRestClient.JobStatus st = flinkRestClient.queryJobStatus(jobId);
            if ("FINISHED".equals(st.state())) return st;
            if ("FAILED".equals(st.state()) || "CANCELED".equals(st.state())) {
                throw new BusinessException("Flink Stage 作业 " + label + " (" + jobId + ") 失败: " + st.failureCause());
            }
            Thread.sleep(1000L);
        }
    }

    private static Connection openPgConnection(DataSourceConfigDto.ConnInfo info) throws Exception {
        String host = info.host();
        int port = info.port() != null ? info.port() : 5432;
        if ("localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host)) {
            host = "postgres";
            if (port == 15432) port = 5432;
        }
        String url = "jdbc:postgresql://" + host + ":" + port + "/" + (info.databaseName() != null ? info.databaseName() : "datacollect");
        return DriverManager.getConnection(url, info.username(), info.plainPassword());
    }

    private HttpRequest.Builder esReq(DataSourceConfigDto.ConnInfo info, String path, Duration timeout) {
        int port = info.port() != null ? info.port() : 9200;
        String base = "http://" + info.host() + ":" + port;
        HttpRequest.Builder b = HttpRequest.newBuilder().uri(URI.create(base + path)).timeout(timeout);
        if (info.username() != null && !info.username().isBlank()) {
            String raw = info.username() + ":" + (info.plainPassword() != null ? info.plainPassword() : "");
            b.header("Authorization", "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8)));
        }
        return b;
    }

    private void recreateEsIndex(DataSourceConfigDto.ConnInfo info, String indexName, String templateJson) throws Exception {
        httpClient.send(esReq(info, "/" + indexName, Duration.ofSeconds(30)).DELETE().build(), HttpResponse.BodyHandlers.ofString());
        String body = (templateJson != null && !templateJson.isBlank()) ? templateJson : "{}";
        HttpResponse<String> resp = httpClient.send(
                esReq(info, "/" + indexName, Duration.ofSeconds(30))
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 300) {
            throw new BusinessException("重建 ES 索引 " + indexName + " 失败 (" + resp.statusCode() + "): " + resp.body());
        }
    }

    private void updateEsRefreshInterval(DataSourceConfigDto.ConnInfo info, String indexName, String interval) throws Exception {
        String body = "{\"index\":{\"refresh_interval\":\"" + interval + "\"}}";
        HttpResponse<String> resp = httpClient.send(
                esReq(info, "/" + indexName + "/_settings", Duration.ofSeconds(30))
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 300) {
            throw new BusinessException("更新 ES refresh_interval 失败: " + resp.body());
        }
    }

    private void refreshEsIndex(DataSourceConfigDto.ConnInfo info, String indexName) throws Exception {
        HttpResponse<String> resp = httpClient.send(
                esReq(info, "/" + indexName + "/_refresh", Duration.ofSeconds(60))
                        .POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 300) {
            throw new BusinessException("ES _refresh 失败: " + resp.body());
        }
    }

    private long queryEsCount(DataSourceConfigDto.ConnInfo info, String indexName) throws Exception {
        HttpResponse<String> resp = httpClient.send(
                esReq(info, "/" + indexName + "/_count", Duration.ofSeconds(30)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 300) {
            throw new BusinessException("查询 ES _count 失败: " + resp.body());
        }
        return objectMapper.readTree(resp.body()).path("count").asLong(-1L);
    }

    private void switchEsAlias(DataSourceConfigDto.ConnInfo info, String alias, String newIndex) throws Exception {
        List<Map<String, Object>> actions = List.of(
                Map.of("remove", Map.of("index", "*", "alias", alias)),
                Map.of("add", Map.of("index", newIndex, "alias", alias))
        );
        HttpResponse<String> resp = httpClient.send(
                esReq(info, "/_aliases", Duration.ofSeconds(30))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(Map.of("actions", actions))))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 300) {
            throw new BusinessException("切换 ES 别名失败: " + resp.body());
        }
    }

    private void deleteEsIndexQuietly(DataSourceConfigDto.ConnInfo info, String oldIndex) {
        try {
            httpClient.send(esReq(info, "/" + oldIndex, Duration.ofSeconds(30)).DELETE().build(), HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            log.warn("Failed to delete previous ES index '{}': {}", oldIndex, e.getMessage());
        }
    }

    private static String substitute(String text, Map<String, String> ctx) {
        if (text == null || text.isEmpty() || ctx.isEmpty()) return text == null ? "" : text;
        String out = text;
        for (var e : ctx.entrySet()) {
            out = out.replace("${" + e.getKey() + "}", e.getValue());
        }
        return out;
    }

    private static List<String> splitPgStatements(String sql) {
        List<String> list = new ArrayList<>();
        if (sql == null || sql.isBlank()) return list;
        StringBuilder cur = new StringBuilder();
        boolean inSingle = false;
        boolean inDollar = false;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (!inSingle && c == '$' && i + 1 < sql.length() && sql.charAt(i + 1) == '$') {
                inDollar = !inDollar;
                cur.append("$$");
                i++;
            } else if (!inDollar && c == '\'') {
                inSingle = !inSingle;
                cur.append(c);
            } else if (!inSingle && !inDollar && c == ';') {
                String s = cur.toString().trim();
                if (!s.isEmpty()) list.add(s);
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        String tail = cur.toString().trim();
        if (!tail.isEmpty()) list.add(tail);
        return list;
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString().trim();
    }
}
