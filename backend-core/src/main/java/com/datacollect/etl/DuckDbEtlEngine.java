package com.datacollect.etl;

import cn.hutool.crypto.asymmetric.SM2;
import com.alibaba.excel.EasyExcel;
import com.datacollect.common.BusinessException;
import com.datacollect.common.CryptoService;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.datasource.FileResourceService;
import com.datacollect.message.MessageService;
import com.datacollect.quality.engine.DqRuleCompiler;
import com.datacollect.quality.engine.DqSqlDialect;
import com.datacollect.quality.engine.SqlPushdownEngine;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;

import static com.datacollect.etl.DagModels.*;

@Service
public class DuckDbEtlEngine {
    private final DagValidator validator;
    private final DataSourceService dataSourceService;
    private final FileResourceService fileResourceService;
    private final CryptoService cryptoService;
    private final ObjectMapper objectMapper;
    private final String pythonServiceUrl;
    private final String internalToken;
    private JdbcTemplate jdbc;
    private SqlPushdownEngine sqlPushdownEngine;
    private MessageService messageService;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @Autowired(required = false)
    public void setQualityDependencies(JdbcTemplate jdbc, SqlPushdownEngine sqlPushdownEngine, MessageService messageService) {
        this.jdbc = jdbc;
        this.sqlPushdownEngine = sqlPushdownEngine;
        this.messageService = messageService;
    }

    public DuckDbEtlEngine(
            DagValidator validator,
            DataSourceService dataSourceService,
            FileResourceService fileResourceService,
            CryptoService cryptoService,
            ObjectMapper objectMapper,
            @Value("${dc.internal.python-service-url:http://localhost:18000}") String pythonServiceUrl,
            @Value("${dc.internal.token:dc-internal-secret-2026}") String internalToken) {
        this.validator = validator;
        this.dataSourceService = dataSourceService;
        this.fileResourceService = fileResourceService;
        this.cryptoService = cryptoService;
        this.objectMapper = objectMapper;
        this.pythonServiceUrl = pythonServiceUrl;
        this.internalToken = internalToken;
    }

    public RunResult execute(DagDefinition dag, boolean dryRun, int previewLimit, Long instanceId) {
        long totalStart = System.currentTimeMillis();
        ValidationResult vr = validator.validate(dag);
        if (!vr.valid()) {
            String msg = !vr.graphErrors().isEmpty()
                    ? String.join("; ", vr.graphErrors())
                    : vr.nodeErrors().stream().map(e -> e.nodeLabel() + ": " + e.message()).collect(Collectors.joining("; "));
            return new RunResult(instanceId, false, System.currentTimeMillis() - totalStart, "参数检查未通过: " + msg, List.of());
        }

        List<DagNode> order = validator.topologicalOrder(dag);
        Map<String, List<String>> incomingMap = new HashMap<>();
        for (DagEdge e : dag.safeEdges()) {
            incomingMap.computeIfAbsent(e.target(), k -> new ArrayList<>()).add(e.source());
        }

        List<NodeExecutionResult> results = new ArrayList<>();
        try (Connection duck = DriverManager.getConnection("jdbc:duckdb:")) {
            for (DagNode node : order) {
                long nStart = System.currentTimeMillis();
                String outTable = safeTable(node.id());
                List<String> upstreamIds = incomingMap.getOrDefault(node.id(), List.of());
                List<String> inTables = upstreamIds.stream().map(this::safeTable).toList();
                long inRows = inTables.isEmpty() ? 0 : countRows(duck, inTables.get(0));
                StringBuilder logBuf = new StringBuilder();
                logBuf.append("[").append(node.operatorKey()).append("] 开始执行节点: ").append(node.label()).append("\n");

                try {
                    executeOperator(duck, node, inTables, outTable, dryRun, logBuf);
                    long outRows = tableExists(duck, outTable) ? countRows(duck, outTable) : inRows;
                    List<String> cols = tableExists(duck, outTable) ? listColumns(duck, outTable) : List.of();
                    List<Map<String, Object>> preview = tableExists(duck, outTable)
                            ? readRows(duck, outTable, previewLimit) : List.of();
                    long dur = System.currentTimeMillis() - nStart;
                    logBuf.append("执行完成，输入 ").append(inRows).append(" 行，输出 ").append(outRows)
                            .append(" 行，耗时 ").append(dur).append(" ms");
                    results.add(new NodeExecutionResult(
                            node.id(), node.label(), node.operatorKey(), "SUCCESS",
                            inRows, outRows, dur, logBuf.toString(), null, cols, preview));
                } catch (Exception ex) {
                    long dur = System.currentTimeMillis() - nStart;
                    String err = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                    logBuf.append("执行失败: ").append(err);
                    results.add(new NodeExecutionResult(
                            node.id(), node.label(), node.operatorKey(), "FAILED",
                            inRows, 0, dur, logBuf.toString(), err, List.of(), List.of()));
                    return new RunResult(instanceId, false, System.currentTimeMillis() - totalStart,
                            "节点 [" + node.label() + "] 执行失败: " + err, results);
                }
            }
            return new RunResult(instanceId, true, System.currentTimeMillis() - totalStart, null, results);
        } catch (Exception e) {
            return new RunResult(instanceId, false, System.currentTimeMillis() - totalStart,
                    "DuckDB 引擎初始化失败: " + e.getMessage(), results);
        }
    }

    private void executeOperator(Connection duck, DagNode node, List<String> inTables, String outTable,
                                 boolean dryRun, StringBuilder log) throws Exception {
        String key = node.operatorKey();
        Map<String, Object> p = node.safeParams();
        String in0 = inTables.isEmpty() ? null : inTables.get(0);
        String in1 = inTables.size() > 1 ? inTables.get(1) : null;

        switch (key) {
            // ==================== 1. 输入输出 ====================
            case "table_input" -> {
                Long dsId = asLong(p.get("datasourceId"));
                String tbl = asStr(p.get("tableName"));
                String where = asStr(p.get("whereClause"));
                String sql = "SELECT * FROM " + tbl + (where.isBlank() ? "" : " WHERE " + where) + (dryRun ? " LIMIT 500" : "");
                Map<String, Object> res = dataSourceService.executeSql(dsId, sql);
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> rows = (List<Map<String, Object>>) res.getOrDefault("rows", List.of());
                loadRowsToDuckDb(duck, outTable, rows);
                log.append("从数据源 #").append(dsId).append(" 表 ").append(tbl).append(" 读取 ").append(rows.size()).append(" 行\n");
            }
            case "sql_input" -> {
                Long dsId = asLong(p.get("datasourceId"));
                String sql = asStr(p.get("sql"));
                Map<String, Object> res = dataSourceService.executeSql(dsId, sql);
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> rows = (List<Map<String, Object>>) res.getOrDefault("rows", List.of());
                loadRowsToDuckDb(duck, outTable, rows);
                log.append("SQL 输入读取 ").append(rows.size()).append(" 行\n");
            }
            case "csv_input" -> {
                Long fileId = asLong(p.get("fileId"));
                String delim = asStr(p.get("delimiter"), ",");
                boolean hasHeader = p.get("hasHeader") == null || Boolean.TRUE.equals(p.get("hasHeader")) || "true".equalsIgnoreCase(String.valueOf(p.get("hasHeader")));
                String columnNames = asStr(p.get("columnNames"));
                String zipEntry = asStr(p.get("zipEntry"));
                String quoteChar = asStr(p.get("quoteChar"), "\"");
                Map<String, Object> rec = fileResourceService.getById(fileId);
                String fileName = String.valueOf(rec.getOrDefault("name", ""));
                int maxRows = dryRun ? 500 : 100000;
                List<Map<String, Object>> rows;
                try (InputStream is = fileResourceService.openStream(rec)) {
                    rows = SpatialPreviewReader.readCsvStream(is, fileName, delim, hasHeader, columnNames, zipEntry, quoteChar, maxRows);
                }
                loadRowsToDuckDb(duck, outTable, rows);
                log.append("从文件 #").append(fileId).append(" (").append(fileName).append(") 流式读取 ").append(rows.size()).append(" 行")
                        .append(dryRun ? " [预运行采样上限 500]" : "").append("\n");
            }
            case "spatial_file_input" -> {
                Long fileId = asLong(p.get("fileId"));
                String format = asStr(p.get("format"), "AUTO");
                String layer = asStr(p.get("layer"), "ALL");
                String requiredTagKeys = asStr(p.get("requiredTagKeys"));
                Map<String, Object> rec = fileResourceService.getById(fileId);
                String fileName = String.valueOf(rec.getOrDefault("name", ""));
                int maxRows = dryRun ? 500 : 50000;
                List<Map<String, Object>> rows;
                try (InputStream is = fileResourceService.openStream(rec)) {
                    rows = SpatialPreviewReader.readSpatialStream(is, fileName, format, layer, requiredTagKeys, maxRows);
                }
                loadRowsToDuckDb(duck, outTable, rows);
                log.append("从空间矢量文件 #").append(fileId).append(" (").append(fileName).append(") 流式读取 ").append(rows.size()).append(" 条要素")
                        .append(dryRun ? " [预运行采样上限 500]" : "").append("\n");
            }
            case "excel_input" -> {
                Long fileId = asLong(p.get("fileId"));
                int sheetIdx = asInt(p.get("sheetIndex"), 0);
                Map<String, Object> rec = fileResourceService.getById(fileId);
                List<Map<String, Object>> rows = new ArrayList<>();
                try (InputStream is = fileResourceService.openStream(rec)) {
                    List<Map<Integer, String>> raw = EasyExcel.read(is).sheet(sheetIdx).headRowNumber(0).doReadSync();
                    if (raw.size() > 1) {
                        Map<Integer, String> header = raw.get(0);
                        for (int r = 1; r < raw.size(); r++) {
                            Map<String, Object> row = new LinkedHashMap<>();
                            for (var entry : header.entrySet()) {
                                row.put(entry.getValue(), raw.get(r).get(entry.getKey()));
                            }
                            rows.add(row);
                        }
                    }
                }
                loadRowsToDuckDb(duck, outTable, rows);
                log.append("从 Excel 文件 #").append(fileId).append(" 读取 ").append(rows.size()).append(" 行\n");
            }
            case "api_input" -> {
                String url = asStr(p.get("url"));
                HttpResponse<String> resp = httpClient.send(
                        HttpRequest.newBuilder().uri(URI.create(url)).GET().timeout(Duration.ofSeconds(15)).build(),
                        HttpResponse.BodyHandlers.ofString());
                JsonNode root = objectMapper.readTree(resp.body());
                String dataPath = asStr(p.get("dataPath"));
                if (!dataPath.isBlank()) {
                    for (String seg : dataPath.split("\\.")) root = root.path(seg);
                }
                List<Map<String, Object>> rows = new ArrayList<>();
                if (root.isArray()) {
                    for (JsonNode n : root) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> m = objectMapper.convertValue(n, Map.class);
                        rows.add(m);
                    }
                }
                loadRowsToDuckDb(duck, outTable, rows);
                log.append("从 API 读取 ").append(rows.size()).append(" 行\n");
            }
            case "table_output" -> {
                execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * FROM " + in0);
                Long dsId = asLong(p.get("datasourceId"));
                String targetTable = asStr(p.get("tableName"));
                String writeMode = asStr(p.get("writeMode"), "APPEND");
                if (dryRun) {
                    log.append("[预运行模式] 跳过真实写库，目标数据源 #").append(dsId).append(" 表 ").append(targetTable).append("\n");
                } else {
                    List<Map<String, Object>> rows = readRows(duck, in0, 10000);
                    writeToTargetDataSource(dsId, targetTable, writeMode, rows);
                    log.append("已写入数据源 #").append(dsId).append(" 表 ").append(targetTable)
                            .append("（模式: ").append(writeMode).append("），共 ").append(rows.size()).append(" 行\n");
                }
            }
            case "es_output" -> {
                execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * FROM " + in0);
                Long dsId = asLong(p.get("datasourceId"));
                String indexName = asStr(p.get("indexName"));
                if (dryRun) {
                    log.append("[预运行模式] 跳过真实写入 ES 索引 ").append(indexName).append("\n");
                } else {
                    DataSourceConfigDto.ConnInfo info = dataSourceService.getConnInfo(dsId);
                    List<Map<String, Object>> rows = readRows(duck, in0, 5000);
                    StringBuilder ndjson = new StringBuilder();
                    for (Map<String, Object> r : rows) {
                        ndjson.append("{\"index\":{\"_index\":\"").append(indexName).append("\"}}\n");
                        ndjson.append(objectMapper.writeValueAsString(r)).append("\n");
                    }
                    int port = info.port() != null ? info.port() : 9200;
                    String url = "http://" + info.host() + ":" + port + "/_bulk";
                    HttpResponse<String> resp = httpClient.send(
                            HttpRequest.newBuilder().uri(URI.create(url))
                                    .header("Content-Type", "application/x-ndjson")
                                    .POST(HttpRequest.BodyPublishers.ofString(ndjson.toString())).build(),
                            HttpResponse.BodyHandlers.ofString());
                    if (resp.statusCode() >= 300) {
                        throw new BusinessException("ES 写入失败: HTTP " + resp.statusCode());
                    }
                    log.append("已批量写入 ES 索引 ").append(indexName).append("，共 ").append(rows.size()).append(" 条\n");
                }
            }

            // ==================== 2. 数据转换 ====================
            case "filter", "clean_filter" -> execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * FROM " + in0 + " WHERE " + asStr(p.get("condition")));
            case "join" -> {
                String jt = asStr(p.get("joinType"), "INNER");
                String lk = asStr(p.get("leftKey"));
                String rk = asStr(p.get("rightKey"));
                execSql(duck, "CREATE TABLE " + outTable + " AS SELECT a.*, b.* EXCLUDE (" + rk + ") FROM " + in0 + " a " + jt + " JOIN " + in1 + " b ON a." + lk + " = b." + rk);
            }
            case "sort" -> execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * FROM " + in0 + " ORDER BY " + asStr(p.get("orderBy")));
            case "expression", "clean_add_col", "num_expr" -> execSql(duck, "CREATE TABLE " + outTable + " AS SELECT *, (" + asStr(p.get("expr")) + ") AS " + asStr(p.get("targetField")) + " FROM " + in0);
            case "union" -> {
                boolean all = Boolean.TRUE.equals(p.get("all")) || "true".equalsIgnoreCase(String.valueOf(p.get("all")));
                execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * FROM " + in0 + (all ? " UNION ALL " : " UNION ") + "SELECT * FROM " + in1);
            }
            case "intersect" -> execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * FROM " + in0 + " INTERSECT SELECT * FROM " + in1);
            case "except" -> execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * FROM " + in0 + " EXCEPT SELECT * FROM " + in1);
            case "row_number" -> {
                String ob = asStr(p.get("orderBy"));
                String over = ob.isBlank() ? "()" : "(ORDER BY " + ob + ")";
                execSql(duck, "CREATE TABLE " + outTable + " AS SELECT *, ROW_NUMBER() OVER " + over + " AS " + asStr(p.get("targetField"), "row_num") + " FROM " + in0);
            }
            case "type_cast" -> {
                String f = asStr(p.get("field"));
                String tt = asStr(p.get("targetType"), "VARCHAR");
                execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * REPLACE (TRY_CAST(" + f + " AS " + tt + ") AS " + f + ") FROM " + in0);
            }
            case "case_convert" -> {
                String f = asStr(p.get("field"));
                String fn = "UPPER".equalsIgnoreCase(asStr(p.get("mode"))) ? "UPPER" : "LOWER";
                execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * REPLACE (" + fn + "(CAST(" + f + " AS VARCHAR)) AS " + f + ") FROM " + in0);
            }
            case "regex_replace" -> {
                String f = asStr(p.get("field"));
                execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * REPLACE (REGEXP_REPLACE(CAST(" + f + " AS VARCHAR), '" + esc(asStr(p.get("pattern"))) + "', '" + esc(asStr(p.get("replacement"))) + "', 'g') AS " + f + ") FROM " + in0);
            }
            case "cond_expr" -> execSql(duck, "CREATE TABLE " + outTable + " AS SELECT *, CASE WHEN " + asStr(p.get("whenExpr")) + " THEN " + asStr(p.get("thenVal")) + " ELSE " + asStr(p.get("elseVal")) + " END AS " + asStr(p.get("targetField")) + " FROM " + in0);
            case "str_length" -> execSql(duck, "CREATE TABLE " + outTable + " AS SELECT *, LENGTH(CAST(" + asStr(p.get("field")) + " AS VARCHAR)) AS " + asStr(p.get("targetField")) + " FROM " + in0);
            case "regex_count" -> execSql(duck, "CREATE TABLE " + outTable + " AS SELECT *, LENGTH(REGEXP_EXTRACT_ALL(CAST(" + asStr(p.get("field")) + " AS VARCHAR), '" + esc(asStr(p.get("pattern"))) + "')) AS " + asStr(p.get("targetField")) + " FROM " + in0);
            case "json_query" -> execSql(duck, "CREATE TABLE " + outTable + " AS SELECT *, json_extract_string(CAST(" + asStr(p.get("field")) + " AS VARCHAR), '" + esc(asStr(p.get("jsonPath"))) + "') AS " + asStr(p.get("targetField")) + " FROM " + in0);
            case "pivot" -> execSql(duck, "CREATE TABLE " + outTable + " AS PIVOT " + in0 + " ON " + asStr(p.get("pivotColumn")) + " USING " + asStr(p.get("valueExpr")) + " GROUP BY " + asStr(p.get("groupBy")));
            case "unpivot" -> execSql(duck, "CREATE TABLE " + outTable + " AS UNPIVOT " + in0 + " ON " + asStr(p.get("columns")) + " INTO NAME " + asStr(p.get("nameCol"), "metric_name") + " VALUE " + asStr(p.get("valueCol"), "metric_value"));

            // ==================== 3. 数据聚合 ====================
            case "agg_group" -> {
                String gb = asStr(p.get("groupBy"));
                String exprs = asStr(p.get("aggExprs"));
                String sql = gb.isBlank()
                        ? "CREATE TABLE " + outTable + " AS SELECT " + exprs + " FROM " + in0
                        : "CREATE TABLE " + outTable + " AS SELECT " + gb + ", " + exprs + " FROM " + in0 + " GROUP BY " + gb;
                execSql(duck, sql);
            }
            case "agg_sum", "agg_count", "agg_count_distinct", "agg_avg", "agg_max", "agg_min",
                 "agg_median", "agg_stddev", "agg_variance" -> {
                String gb = asStr(p.get("groupBy"));
                String f = asStr(p.get("field"));
                String tf = asStr(p.get("targetField"), "agg_val");
                String fnExpr = switch (key) {
                    case "agg_sum" -> "SUM(" + f + ")";
                    case "agg_count" -> "COUNT(" + f + ")";
                    case "agg_count_distinct" -> "COUNT(DISTINCT " + f + ")";
                    case "agg_avg" -> "AVG(" + f + ")";
                    case "agg_max" -> "MAX(" + f + ")";
                    case "agg_min" -> "MIN(" + f + ")";
                    case "agg_median" -> "MEDIAN(" + f + ")";
                    case "agg_stddev" -> "STDDEV_SAMP(" + f + ")";
                    default -> "VAR_SAMP(" + f + ")";
                };
                String sql = gb.isBlank()
                        ? "CREATE TABLE " + outTable + " AS SELECT " + fnExpr + " AS " + tf + " FROM " + in0
                        : "CREATE TABLE " + outTable + " AS SELECT " + gb + ", " + fnExpr + " AS " + tf + " FROM " + in0 + " GROUP BY " + gb;
                execSql(duck, sql);
            }
            case "agg_arg_max", "agg_arg_min" -> {
                String gb = asStr(p.get("groupBy"));
                String fn = "agg_arg_max".equals(key) ? "ARG_MAX" : "ARG_MIN";
                String expr = fn + "(" + asStr(p.get("valueField")) + ", " + asStr(p.get("orderField")) + ") AS " + asStr(p.get("targetField"));
                String sql = gb.isBlank()
                        ? "CREATE TABLE " + outTable + " AS SELECT " + expr + " FROM " + in0
                        : "CREATE TABLE " + outTable + " AS SELECT " + gb + ", " + expr + " FROM " + in0 + " GROUP BY " + gb;
                execSql(duck, sql);
            }

            // ==================== 4. 数据清洗 ====================
            case "clean_fill" -> {
                String f = asStr(p.get("field"));
                execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * REPLACE (COALESCE(CAST(" + f + " AS VARCHAR), '" + esc(asStr(p.get("fillValue"))) + "') AS " + f + ") FROM " + in0);
            }
            case "clean_dedup" -> {
                String keys = asStr(p.get("keys"));
                if (keys.isBlank()) {
                    execSql(duck, "CREATE TABLE " + outTable + " AS SELECT DISTINCT * FROM " + in0);
                } else {
                    execSql(duck, "CREATE TABLE " + outTable + " AS SELECT DISTINCT ON (" + keys + ") * FROM " + in0);
                }
            }
            case "clean_split" -> execSql(duck, "CREATE TABLE " + outTable + " AS SELECT *, SPLIT_PART(CAST(" + asStr(p.get("field")) + " AS VARCHAR), '" + esc(asStr(p.get("delimiter"), "-")) + "', " + asInt(p.get("index"), 1) + ") AS " + asStr(p.get("targetField")) + " FROM " + in0);
            case "clean_extract" -> execSql(duck, "CREATE TABLE " + outTable + " AS SELECT *, REGEXP_EXTRACT(CAST(" + asStr(p.get("field")) + " AS VARCHAR), '" + esc(asStr(p.get("pattern"))) + "', 1) AS " + asStr(p.get("targetField")) + " FROM " + in0);
            case "clean_merge" -> {
                String sep = esc(asStr(p.get("separator"), "-"));
                String cols = Arrays.stream(asStr(p.get("fields")).split(",")).map(String::trim).collect(Collectors.joining(", "));
                execSql(duck, "CREATE TABLE " + outTable + " AS SELECT *, CONCAT_WS('" + sep + "', " + cols + ") AS " + asStr(p.get("targetField")) + " FROM " + in0);
            }
            case "clean_replace" -> {
                String f = asStr(p.get("field"));
                execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * REPLACE (REPLACE(CAST(" + f + " AS VARCHAR), '" + esc(asStr(p.get("search"))) + "', '" + esc(asStr(p.get("replacement"))) + "') AS " + f + ") FROM " + in0);
            }
            case "clean_compare" -> execSql(duck, "CREATE TABLE " + outTable + " AS SELECT *, (" + asStr(p.get("fieldA")) + " = " + asStr(p.get("fieldB")) + ") AS " + asStr(p.get("targetField"), "is_equal") + " FROM " + in0);
            case "clean_drop_col" -> execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * EXCLUDE (" + asStr(p.get("fields")) + ") FROM " + in0);
            case "clean_transform" -> {
                String f = asStr(p.get("field"));
                execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * REPLACE (TRIM(CAST(" + f + " AS VARCHAR)) AS " + f + ") FROM " + in0);
            }
            case "clean_sample" -> execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * FROM " + in0 + " USING SAMPLE " + asInt(p.get("sampleSize"), 10) + " ROWS");

            // ==================== 5. 日期时间 ====================
            case "dt_calc" -> execSql(duck, "CREATE TABLE " + outTable + " AS SELECT *, (CAST(" + asStr(p.get("field")) + " AS TIMESTAMP) + INTERVAL '" + asInt(p.get("amount"), 1) + " " + asStr(p.get("unit"), "DAY") + "') AS " + asStr(p.get("targetField")) + " FROM " + in0);
            case "dt_diff" -> execSql(duck, "CREATE TABLE " + outTable + " AS SELECT *, DATE_DIFF('" + asStr(p.get("unit"), "day") + "', CAST(" + asStr(p.get("startField")) + " AS TIMESTAMP), CAST(" + asStr(p.get("endExpr"), "CURRENT_TIMESTAMP") + " AS TIMESTAMP)) AS " + asStr(p.get("targetField")) + " FROM " + in0);
            case "dt_extract" -> execSql(duck, "CREATE TABLE " + outTable + " AS SELECT *, EXTRACT(" + asStr(p.get("part"), "year") + " FROM CAST(" + asStr(p.get("field")) + " AS TIMESTAMP)) AS " + asStr(p.get("targetField")) + " FROM " + in0);
            case "dt_stage" -> {
                String f = asStr(p.get("field"));
                execSql(duck, "CREATE TABLE " + outTable + " AS SELECT *, CASE WHEN EXTRACT(hour FROM CAST(" + f + " AS TIMESTAMP)) BETWEEN 6 AND 11 THEN '上午' WHEN EXTRACT(hour FROM CAST(" + f + " AS TIMESTAMP)) BETWEEN 12 AND 17 THEN '下午' WHEN EXTRACT(hour FROM CAST(" + f + " AS TIMESTAMP)) BETWEEN 18 AND 22 THEN '晚间' ELSE '凌晨' END AS " + asStr(p.get("targetField"), "time_stage") + " FROM " + in0);
            }
            case "dt_timestamp" -> execSql(duck, "CREATE TABLE " + outTable + " AS SELECT *, EPOCH(CAST(" + asStr(p.get("field")) + " AS TIMESTAMP)) AS " + asStr(p.get("targetField"), "unix_ts") + " FROM " + in0);

            // ==================== 6. 数据安全 (Java CryptoService) ====================
            case "sec_mask", "sec_md5", "sec_base64", "sec_hex", "sec_sm2", "sec_sm4" -> {
                String field = asStr(p.get("field"));
                String mode = asStr(p.get("mode"), "ENCODE");
                String strategy = asStr(p.get("strategy"), "PHONE");
                List<Map<String, Object>> rows = readRows(duck, in0, 100000);
                SM2 sm2 = "sec_sm2".equals(key) ? cryptoService.createSm2() : null;
                for (Map<String, Object> row : rows) {
                    Object raw = row.get(field);
                    if (raw == null) continue;
                    String s = raw.toString();
                    String out = switch (key) {
                        case "sec_mask" -> cryptoService.mask(s, strategy);
                        case "sec_md5" -> cryptoService.md5(s);
                        case "sec_base64" -> "DECODE".equalsIgnoreCase(mode) ? cryptoService.base64Decode(s) : cryptoService.base64Encode(s);
                        case "sec_hex" -> "DECODE".equalsIgnoreCase(mode) ? cryptoService.hexDecode(s) : cryptoService.hexEncode(s);
                        case "sec_sm2" -> cryptoService.encryptSm2(sm2, s);
                        case "sec_sm4" -> "DECRYPT".equalsIgnoreCase(mode) ? cryptoService.decryptSm4(s) : cryptoService.encryptSm4(s);
                        default -> s;
                    };
                    row.put(field, out);
                }
                loadRowsToDuckDb(duck, outTable, rows);
                log.append("对字段 ").append(field).append(" 执行安全算子 ").append(key).append(" 完成\n");
            }

            // ==================== 7. 数字计算 ====================
            case "num_normalize" -> {
                String f = asStr(p.get("field"));
                String tf = asStr(p.get("targetField"));
                String expr = "Z_SCORE".equalsIgnoreCase(asStr(p.get("method")))
                        ? "(CAST(" + f + " AS DOUBLE) - AVG(" + f + ") OVER ()) / NULLIF(STDDEV_POP(" + f + ") OVER (), 0)"
                        : "(CAST(" + f + " AS DOUBLE) - MIN(" + f + ") OVER ()) / NULLIF(MAX(" + f + ") OVER () - MIN(" + f + ") OVER (), 0)";
                execSql(duck, "CREATE TABLE " + outTable + " AS SELECT *, " + expr + " AS " + tf + " FROM " + in0);
            }
            case "num_log" -> execSql(duck, "CREATE TABLE " + outTable + " AS SELECT *, LN(CAST(" + asStr(p.get("field")) + " AS DOUBLE)) AS " + asStr(p.get("targetField")) + " FROM " + in0);
            case "num_pow" -> execSql(duck, "CREATE TABLE " + outTable + " AS SELECT *, POWER(CAST(" + asStr(p.get("field")) + " AS DOUBLE), " + asDouble(p.get("exponent"), 2.0) + ") AS " + asStr(p.get("targetField")) + " FROM " + in0);
            case "num_sqrt" -> execSql(duck, "CREATE TABLE " + outTable + " AS SELECT *, SQRT(CAST(" + asStr(p.get("field")) + " AS DOUBLE)) AS " + asStr(p.get("targetField")) + " FROM " + in0);
            case "num_cbrt" -> execSql(duck, "CREATE TABLE " + outTable + " AS SELECT *, CBRT(CAST(" + asStr(p.get("field")) + " AS DOUBLE)) AS " + asStr(p.get("targetField")) + " FROM " + in0);
            case "num_round" -> {
                String f = asStr(p.get("field"));
                execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * REPLACE (ROUND(CAST(" + f + " AS DOUBLE), " + asInt(p.get("scale"), 0) + ") AS " + f + ") FROM " + in0);
            }
            case "num_ceil" -> {
                String f = asStr(p.get("field"));
                execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * REPLACE (CEIL(CAST(" + f + " AS DOUBLE)) AS " + f + ") FROM " + in0);
            }
            case "num_floor" -> {
                String f = asStr(p.get("field"));
                execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * REPLACE (FLOOR(CAST(" + f + " AS DOUBLE)) AS " + f + ") FROM " + in0);
            }
            case "num_radix_encode", "num_radix_decode" -> {
                String f = asStr(p.get("field"));
                String tf = asStr(p.get("targetField"));
                int radix = asInt(p.get("radix"), 16);
                List<Map<String, Object>> rows = readRows(duck, in0, 100000);
                for (Map<String, Object> r : rows) {
                    Object v = r.get(f);
                    if (v == null) { r.put(tf, null); continue; }
                    if ("num_radix_encode".equals(key)) {
                        long num = Long.parseLong(v.toString().split("\\.")[0]);
                        r.put(tf, Long.toString(num, radix).toUpperCase());
                    } else {
                        r.put(tf, Long.parseLong(v.toString().trim(), radix));
                    }
                }
                loadRowsToDuckDb(duck, outTable, rows);
            }
            case "num_random" -> execSql(duck, "CREATE TABLE " + outTable + " AS SELECT *, RANDOM() AS " + asStr(p.get("targetField"), "rand_val") + " FROM " + in0);

            // ==================== 8. 脚本执行 ====================
            case "script_sql" -> {
                String sql = asStr(p.get("sql")).replace("${input}", in0);
                execSql(duck, "CREATE TABLE " + outTable + " AS " + sql);
            }
            case "script_python", "script_shell" -> {
                String lang = "script_python".equals(key) ? "python" : "shell";
                List<Map<String, Object>> rows = readRows(duck, in0, 1000);
                Map<String, Object> body = Map.of("language", lang, "code", asStr(p.get("code")), "input_rows", rows, "timeout_sec", 15);
                HttpResponse<String> resp = httpClient.send(
                        HttpRequest.newBuilder()
                                .uri(URI.create(pythonServiceUrl + "/internal/sandbox/exec"))
                                .header("Content-Type", "application/json")
                                .header("X-Internal-Token", internalToken)
                                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() >= 300) {
                    throw new BusinessException("沙箱脚本执行失败: " + resp.body());
                }
                JsonNode resNode = objectMapper.readTree(resp.body());
                log.append("Sandbox stdout: ").append(resNode.path("stdout").asText("")).append("\n");
                execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * FROM " + in0);
            }
            case "script_java" -> {
                log.append("Java 脚本节点透传执行完成\n");
                execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * FROM " + in0);
            }
            case "quality_gate" -> executeQualityGate(duck, in0, outTable, p, dryRun, log);

            // ==================== 9. 空间计算 (本地 500 行试跑预览) ====================
            case "spatial_make_point" -> {
                String lonF = asStr(p.get("lonField"), "longitude");
                String latF = asStr(p.get("latField"), "latitude");
                String targetF = asStr(p.get("targetGeomField"), "geom");
                List<Map<String, Object>> rows = readRows(duck, in0, dryRun ? 500 : 10000);
                var gf = new org.locationtech.jts.geom.GeometryFactory(new org.locationtech.jts.geom.PrecisionModel(), 4326);
                var writer = new org.locationtech.jts.io.WKBWriter(2, false);
                for (Map<String, Object> r : rows) {
                    Double lon = tryParseDouble(r.get(lonF));
                    Double lat = tryParseDouble(r.get(latF));
                    if (lon != null && lat != null && lon >= -180 && lon <= 180 && lat >= -90 && lat <= 90) {
                        byte[] wkb = writer.write(gf.createPoint(new org.locationtech.jts.geom.Coordinate(lon, lat)));
                        r.put(targetF, toHex(wkb));
                    } else {
                        r.put(targetF, null);
                    }
                }
                loadRowsToDuckDb(duck, outTable, rows);
                log.append("本地构建点几何完成，共 ").append(rows.size()).append(" 行\n");
            }
            case "spatial_validate_fix" -> {
                String geomF = asStr(p.get("geomField"), "geom_wkb");
                boolean autoFix = p.get("autoFix") == null || Boolean.TRUE.equals(p.get("autoFix")) || "true".equalsIgnoreCase(String.valueOf(p.get("autoFix")));
                String flagF = asStr(p.get("validFlagField"), "is_geom_valid");
                List<Map<String, Object>> rows = readRows(duck, in0, dryRun ? 500 : 10000);
                var reader = new org.locationtech.jts.io.WKBReader();
                var writer = new org.locationtech.jts.io.WKBWriter(2, false);
                for (Map<String, Object> r : rows) {
                    byte[] wkb = fromHex(r.get(geomF));
                    boolean valid = false;
                    if (wkb != null) {
                        try {
                            var g = reader.read(wkb);
                            if (g != null && !g.isEmpty()) {
                                if (!g.isValid() && autoFix) {
                                    g = org.locationtech.jts.geom.util.GeometryFixer.fix(g);
                                }
                                valid = g != null && !g.isEmpty() && g.isValid();
                                if (valid) r.put(geomF, toHex(writer.write(g)));
                            }
                        } catch (Exception ignored) {
                        }
                    }
                    r.put(flagF, valid);
                }
                loadRowsToDuckDb(duck, outTable, rows);
                log.append("本地空间几何校验/修复完成，共 ").append(rows.size()).append(" 行\n");
            }
            case "spatial_simplify" -> {
                String geomF = asStr(p.get("geomField"), "geom_wkb");
                String targetF = asStr(p.get("targetGeomField"), "geom_simplified");
                double tol = asDouble(p.get("tolerance"), 0.0008);
                List<Map<String, Object>> rows = readRows(duck, in0, dryRun ? 500 : 10000);
                var reader = new org.locationtech.jts.io.WKBReader();
                var writer = new org.locationtech.jts.io.WKBWriter(2, false);
                for (Map<String, Object> r : rows) {
                    byte[] wkb = fromHex(r.get(geomF));
                    if (wkb != null) {
                        try {
                            var g = reader.read(wkb);
                            if (g != null && !(g instanceof org.locationtech.jts.geom.Point) && g.getNumPoints() > 4) {
                                var s = org.locationtech.jts.simplify.TopologyPreservingSimplifier.simplify(g, tol);
                                if (s != null && !s.isEmpty() && s.isValid()) {
                                    wkb = writer.write(s);
                                }
                            }
                        } catch (Exception ignored) {
                        }
                    }
                    r.put(targetF, wkb != null ? toHex(wkb) : null);
                }
                loadRowsToDuckDb(duck, outTable, rows);
                log.append("本地保拓扑抽稀完成，共 ").append(rows.size()).append(" 行\n");
            }
            case "spatial_join" -> {
                log.append("[预运行模式] 空间关联算子正式运行时将由 Flink 分布式 GeoHash 分桶引擎执行\n");
                execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * FROM " + in0 + " LIMIT 50");
            }
            default -> throw new BusinessException("未实现的算子执行器: " + key);
        }
    }

    @SuppressWarnings("unchecked")
    private void executeQualityGate(Connection duck, String in0, String outTable,
                                    Map<String, Object> p, boolean dryRun, StringBuilder log) throws Exception {
        long t0 = System.currentTimeMillis();
        Long planId = p.get("planId") != null && !p.get("planId").toString().isBlank() ? asLong(p.get("planId")) : null;
        double scoreThreshold = asDouble(p.get("scoreThreshold"), 95.0);
        String failAction = asStr(p.get("failAction"), "BLOCK").toUpperCase(Locale.ROOT);
        String inlineJson = asStr(p.get("inlineRulesJson"), "");

        List<SqlPushdownEngine.CheckItemSpec> specs = new ArrayList<>();
        if (planId != null && jdbc != null) {
            List<Map<String, Object>> planRows = jdbc.queryForList("SELECT * FROM dq_plan WHERE id = ?", planId);
            if (planRows.isEmpty()) throw new BusinessException("质量门禁引用的方案不存在: " + planId);
            Map<String, Object> plan = planRows.get(0);
            List<Map<String, Object>> items = objectMapper.readValue(plan.get("items_json").toString(), new TypeReference<>() {});
            int idx = 0;
            for (Map<String, Object> item : items) {
                Long ruleId = asLong(item.get("ruleId"));
                List<Map<String, Object>> rRows = jdbc.queryForList("SELECT * FROM dq_rule WHERE id = ?", ruleId);
                if (rRows.isEmpty()) continue;
                Map<String, Object> rule = rRows.get(0);
                Map<String, Object> cfg = rule.get("config_json") == null ? Map.of()
                        : objectMapper.readValue(rule.get("config_json").toString(), new TypeReference<>() {});
                double mostly = rule.get("mostly") != null ? ((Number) rule.get("mostly")).doubleValue() : 1.0;
                double alertTh = rule.get("alert_threshold") != null ? ((Number) rule.get("alert_threshold")).doubleValue() : 5.0;
                String sev = rule.get("severity") != null ? rule.get("severity").toString() : "WARN";
                String level = rule.get("rule_level") != null ? rule.get("rule_level").toString() : "COLUMN";
                specs.add(new SqlPushdownEngine.CheckItemSpec(
                        idx++, 0L, in0, asStr(item.get("pkColumn"), "id"), asStr(item.get("columnName")),
                        ruleId, asStr(rule.get("name")), asStr(rule.get("rule_type")).toUpperCase(Locale.ROOT),
                        level, sev, mostly, alertTh, asDouble(item.get("weight"), 10.0), cfg));
            }
        } else if (!inlineJson.isBlank() && !"[]".equals(inlineJson.trim())) {
            List<Map<String, Object>> inlineItems = objectMapper.readValue(inlineJson, new TypeReference<>() {});
            int idx = 0;
            for (Map<String, Object> it : inlineItems) {
                Map<String, Object> cfg = it.get("config") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
                String rt = asStr(it.get("ruleType"), "NOT_NULL").toUpperCase(Locale.ROOT);
                specs.add(new SqlPushdownEngine.CheckItemSpec(
                        idx++, 0L, in0, asStr(it.get("pkColumn"), "id"), asStr(it.get("columnName")),
                        0L, asStr(it.get("ruleName"), rt), rt, "COLUMN",
                        asStr(it.get("severity"), "WARN"),
                        asDouble(it.get("mostly"), 1.0),
                        asDouble(it.get("alertThreshold"), 5.0),
                        asDouble(it.get("weight"), 10.0), cfg));
            }
        }

        if (specs.isEmpty()) {
            log.append("质量门禁未配置任何规则，直接放行数据\n");
            execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * FROM " + in0);
            return;
        }

        SqlPushdownEngine engine = this.sqlPushdownEngine != null ? this.sqlPushdownEngine : new SqlPushdownEngine(dataSourceService);
        List<SqlPushdownEngine.CheckItemOutcome> outcomes = engine.executeInDuckDb(duck, in0, specs, 200);

        double weightedPass = 0.0, totalWeight = 0.0;
        long totalRows = 0, totalErrors = 0;
        boolean hasCriticalFail = false;
        List<Map<String, Object>> details = new ArrayList<>();
        for (SqlPushdownEngine.CheckItemOutcome o : outcomes) {
            totalRows = Math.max(totalRows, o.totalRows());
            totalErrors += o.errorRows();
            weightedPass += o.passRate() * o.spec().weight();
            totalWeight += o.spec().weight();
            if (!o.passed() && "CRITICAL".equalsIgnoreCase(o.spec().severity())) {
                hasCriticalFail = true;
            }
            details.add(Map.of(
                    "columnName", o.spec().columnName() == null ? "" : o.spec().columnName(),
                    "ruleName", o.spec().ruleName(),
                    "ruleType", o.spec().ruleType(),
                    "passRate", o.passRate(),
                    "errorRows", o.errorRows(),
                    "passed", o.passed(),
                    "message", o.message()
            ));
            log.append(String.format("  - 规则[%s](%s): 通过率 %.2f%%, 异常 %d 行 — %s\n",
                    o.spec().ruleName(), o.spec().ruleType(), o.passRate(), o.errorRows(), o.message()));
        }

        double totalScore = totalWeight == 0 ? 100.0 : Math.round((weightedPass / totalWeight) * 100.0) / 100.0;
        boolean gatePassed = totalScore >= scoreThreshold && !hasCriticalFail;
        log.append(String.format("质量门禁综合评分: %.2f（阈值 %.2f，策略 %s，结果: %s）\n",
                totalScore, scoreThreshold, failAction, gatePassed ? "通过" : "未通过"));

        if (planId != null && jdbc != null && !dryRun) {
            try {
                jdbc.update(
                        "INSERT INTO dq_report (plan_id, total_score, total_rows, error_rows, details_json, status, trigger_type, duration_ms) " +
                        "VALUES (?, ?, ?, ?, CAST(? AS JSONB), ?, 'ETL_GATE', ?)",
                        planId, totalScore, totalRows, totalErrors, objectMapper.writeValueAsString(details),
                        gatePassed ? "SUCCESS" : "PARTIAL", System.currentTimeMillis() - t0);
            } catch (Exception ignored) {
            }
        }

        if ("QUARANTINE".equals(failAction)) {
            List<String> badPreds = new ArrayList<>();
            for (SqlPushdownEngine.CheckItemSpec s : specs) {
                if (DqRuleCompiler.isSinglePassRowRule(s.ruleType())) {
                    badPreds.add("(" + DqRuleCompiler.buildViolationPredicate(DqSqlDialect.DUCKDB, s.ruleType(), s.columnName(), s.config()) + ")");
                }
            }
            if (badPreds.isEmpty()) {
                execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * FROM " + in0);
            } else {
                String anyBad = String.join(" OR ", badPreds);
                execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * FROM " + in0 + " WHERE NOT (" + anyBad + ")");
                String qTable = outTable + "_quarantine";
                execSql(duck, "CREATE TABLE " + qTable + " AS SELECT * FROM " + in0 + " WHERE " + anyBad);
                long badCount = countRows(duck, qTable);
                long goodCount = countRows(duck, outTable);
                log.append(String.format("隔离模式分流完成：合规放行 %d 行，隔离异常 %d 行\n", goodCount, badCount));
                Long qDsId = p.get("quarantineDatasourceId") != null && !p.get("quarantineDatasourceId").toString().isBlank()
                        ? asLong(p.get("quarantineDatasourceId")) : null;
                String qTarget = asStr(p.get("quarantineTable"));
                if (!dryRun && badCount > 0 && qDsId != null && !qTarget.isBlank()) {
                    List<Map<String, Object>> badRows = readRows(duck, qTable, 5000);
                    writeToTargetDataSource(qDsId, qTarget, "APPEND", badRows);
                    log.append("已将 ").append(badRows.size()).append(" 行异常数据写入隔离表 ").append(qTarget).append("\n");
                }
            }
            return;
        }

        if (!gatePassed) {
            if (messageService != null && !dryRun) {
                messageService.send(1L, "QUALITY_ALERT", "WARN",
                        "ETL 质量门禁触发 (" + failAction + "): 评分 " + totalScore,
                        "综合评分 " + totalScore + " 低于阈值 " + scoreThreshold + "，共检出 " + totalErrors + " 条异常",
                        "ETL_GATE", planId != null ? planId : 0L);
            }
            if ("BLOCK".equals(failAction)) {
                throw new BusinessException(String.format("质量门禁阻断：综合评分 %.2f 低于阈值 %.2f（或存在严重规则违规）", totalScore, scoreThreshold));
            }
        }
        execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * FROM " + in0);
    }

    private void writeToTargetDataSource(Long dsId, String targetTable, String writeMode, List<Map<String, Object>> rows) {
        if (rows.isEmpty()) return;
        List<String> cols = new ArrayList<>(rows.get(0).keySet());
        String colDefs = cols.stream().map(c -> c + " TEXT").collect(Collectors.joining(", "));
        if ("OVERWRITE".equalsIgnoreCase(writeMode)) {
            dataSourceService.executeSql(dsId, "DROP TABLE IF EXISTS " + targetTable);
        }
        dataSourceService.executeSql(dsId, "CREATE TABLE IF NOT EXISTS " + targetTable + " (" + colDefs + ")");
        String colNames = String.join(", ", cols);
        for (Map<String, Object> row : rows) {
            String vals = cols.stream().map(c -> {
                Object v = row.get(c);
                return v == null ? "NULL" : "'" + esc(v.toString()) + "'";
            }).collect(Collectors.joining(", "));
            dataSourceService.executeSql(dsId, "INSERT INTO " + targetTable + " (" + colNames + ") VALUES (" + vals + ")");
        }
    }

    private void loadRowsToDuckDb(Connection duck, String tableName, List<Map<String, Object>> rows) throws SQLException {
        if (rows.isEmpty()) {
            execSql(duck, "CREATE TABLE " + tableName + " (empty_col VARCHAR)");
            return;
        }
        List<String> cols = new ArrayList<>(rows.get(0).keySet());
        StringBuilder ddl = new StringBuilder("CREATE TABLE ").append(tableName).append(" (");
        for (int i = 0; i < cols.size(); i++) {
            String col = cols.get(i);
            Object sample = rows.stream().map(r -> r.get(col)).filter(Objects::nonNull).findFirst().orElse(null);
            String type = inferDuckType(sample);
            if (i > 0) ddl.append(", ");
            ddl.append("\"").append(col).append("\" ").append(type);
        }
        ddl.append(")");
        execSql(duck, ddl.toString());

        String placeholders = cols.stream().map(c -> "?").collect(Collectors.joining(", "));
        String colList = cols.stream().map(c -> "\"" + c + "\"").collect(Collectors.joining(", "));
        try (PreparedStatement ps = duck.prepareStatement("INSERT INTO " + tableName + " (" + colList + ") VALUES (" + placeholders + ")")) {
            for (Map<String, Object> r : rows) {
                for (int i = 0; i < cols.size(); i++) {
                    Object v = r.get(cols.get(i));
                    if (v instanceof java.math.BigDecimal bd) ps.setDouble(i + 1, bd.doubleValue());
                    else if (v instanceof Number n) ps.setObject(i + 1, n);
                    else if (v instanceof Boolean b) ps.setBoolean(i + 1, b);
                    else ps.setObject(i + 1, v == null ? null : v.toString());
                }
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private String inferDuckType(Object sample) {
        if (sample instanceof Integer || sample instanceof Long) return "BIGINT";
        if (sample instanceof Double || sample instanceof Float || sample instanceof java.math.BigDecimal) return "DOUBLE";
        if (sample instanceof Boolean) return "BOOLEAN";
        return "VARCHAR";
    }

    private void execSql(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    private boolean tableExists(Connection conn, String tbl) {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT 1 FROM " + tbl + " LIMIT 0")) {
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private long countRows(Connection conn, String tbl) {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + tbl)) {
            return rs.next() ? rs.getLong(1) : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    private List<String> listColumns(Connection conn, String tbl) throws SQLException {
        List<String> cols = new ArrayList<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT * FROM " + tbl + " LIMIT 0")) {
            ResultSetMetaData md = rs.getMetaData();
            for (int i = 1; i <= md.getColumnCount(); i++) cols.add(md.getColumnLabel(i));
        }
        return cols;
    }

    private List<Map<String, Object>> readRows(Connection conn, String tbl, int limit) throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT * FROM " + tbl + " LIMIT " + limit)) {
            ResultSetMetaData md = rs.getMetaData();
            int c = md.getColumnCount();
            while (rs.next()) {
                Map<String, Object> r = new LinkedHashMap<>();
                for (int i = 1; i <= c; i++) r.put(md.getColumnLabel(i), rs.getObject(i));
                rows.add(r);
            }
        }
        return rows;
    }

    private String safeTable(String nodeId) {
        return "t_" + nodeId.replaceAll("[^a-zA-Z0-9_]", "_");
    }

    private String asStr(Object o) { return o == null ? "" : o.toString().trim(); }
    private String asStr(Object o, String def) { String s = asStr(o); return s.isBlank() ? def : s; }
    private Long asLong(Object o) { return o == null ? null : Long.parseLong(o.toString()); }
    private int asInt(Object o, int def) { try { return o == null ? def : Integer.parseInt(o.toString()); } catch (Exception e) { return def; } }
    private double asDouble(Object o, double def) { try { return o == null ? def : Double.parseDouble(o.toString()); } catch (Exception e) { return def; } }
    private Double tryParseDouble(Object o) { if (o == null) return null; try { return Double.parseDouble(o.toString().trim()); } catch (Exception e) { return null; } }
    private String toHex(byte[] b) { StringBuilder sb = new StringBuilder(b.length * 2); for (byte x : b) sb.append(String.format("%02x", x)); return sb.toString(); }
    private byte[] fromHex(Object o) {
        if (o instanceof byte[] b) return b;
        if (o == null) return null;
        String s = o.toString().trim();
        if (s.isEmpty() || (s.length() & 1) != 0) return null;
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < s.length(); i += 2) {
            int hi = Character.digit(s.charAt(i), 16);
            int lo = Character.digit(s.charAt(i + 1), 16);
            if (hi < 0 || lo < 0) return null;
            out[i / 2] = (byte) ((hi << 4) + lo);
        }
        return out;
    }
    private String esc(String s) { return s.replace("'", "''"); }
}
