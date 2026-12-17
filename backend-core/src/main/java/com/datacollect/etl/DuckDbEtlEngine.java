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

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
        return execute(validator.plan(dag, null), dryRun, previewLimit, instanceId);
    }

    RunResult execute(ExecutionPlan plan, boolean dryRun, int previewLimit, Long instanceId) {
        long totalStart = System.currentTimeMillis();
        var vr = plan.validation();
        if (!vr.valid() || (dryRun && !vr.previewErrors().isEmpty())) return plan.rejected(instanceId);
        boolean flink = "FLINK".equals(vr.effectiveEngine());
        if (flink && !dryRun) return new RunResult(instanceId, false, 0, "Flink 流程需通过任务服务提交", List.of());
        DagDefinition dag = plan.original();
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
                long inRows = 0;
                WriteProgress progress = new WriteProgress();
                StringBuilder logBuf = new StringBuilder();
                logBuf.append("[").append(node.operatorKey()).append("] 开始执行节点: ").append(node.label()).append("\n");

                try {
                    for (String table : inTables) inRows += countRows(duck, table);
                    executeOperator(duck, plan.inputs().getOrDefault(node.id(), node), inTables, outTable, dryRun, flink, logBuf, progress, plan.gateRules().get(node.id()));
                    long outRows = progress.sink ? progress.written : countRows(duck, outTable);
                    List<String> cols = listColumns(duck, outTable);
                    List<Map<String, Object>> preview = readRows(duck, outTable, previewLimit);
                    long dur = System.currentTimeMillis() - nStart;
                    logBuf.append("执行完成，输入 ").append(inRows).append(" 行，输出 ").append(outRows)
                            .append(" 行，耗时 ").append(dur).append(" ms");
                    results.add(new NodeExecutionResult(
                            node.id(), node.label(), node.operatorKey(), "SUCCESS",
                            inRows, outRows, dur, logBuf.toString(), null, cols, preview, progress.metrics));
                } catch (Exception ex) {
                    long dur = System.currentTimeMillis() - nStart;
                    String err = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                    logBuf.append("执行失败: ").append(err);
                    results.add(new NodeExecutionResult(
                            node.id(), node.label(), node.operatorKey(), "FAILED",
                            inRows, progress.written, dur, logBuf.toString(), err, List.of(), List.of(), progress.metrics));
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
                                 boolean dryRun, boolean flinkPreview, StringBuilder log, WriteProgress progress,
                                 List<SqlPushdownEngine.CheckItemSpec> rules) throws Exception {
        String key = node.operatorKey();
        Map<String, Object> p = node.safeParams();
        String in0 = inTables.isEmpty() ? null : inTables.get(0);
        String in1 = inTables.size() > 1 ? inTables.get(1) : null;

        switch (key) {
            // ==================== 1. 输入输出 ====================
            case "table_input", "sql_input" -> {
                Long dsId = asLong(p.get("datasourceId"));
                String where = asStr(p.get("whereClause"));
                String sql = key.equals("sql_input") ? asStr(p.get("sql"))
                        : "SELECT * FROM " + asStr(p.get("tableName")) + (where.isBlank() ? "" : " WHERE " + where);
                if (dryRun && key.equals("table_input")) {
                    var res = dataSourceService.executeSql(dsId, sql + " LIMIT 500");
                    @SuppressWarnings("unchecked")
                    var rows = (List<Map<String, Object>>) res.get("rows");
                    loadRowsToDuckDb(duck, outTable, rows);
                } else {
                    var info = dataSourceService.getConnInfo(dsId);
                    try (Connection source = dataSourceService.openJdbcConnection(info)) {
                        if ("POSTGRESQL".equalsIgnoreCase(info.dsType())) source.setAutoCommit(false);
                        try (Statement st = source.createStatement()) {
                            st.setFetchSize("MYSQL".equalsIgnoreCase(info.dsType()) ? Integer.MIN_VALUE : 1000);
                            st.setQueryTimeout(120);
                            if (dryRun) st.setMaxRows(500);
                            try (ResultSet rs = st.executeQuery(sql); DuckRows dest = new DuckRows(duck, outTable)) {
                                var md = rs.getMetaData();
                                dest.create(DuckRows.schema(md));
                                while (rs.next()) dest.accept(DuckRows.row(rs, md));
                            }
                        }
                    }
                }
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
                try (InputStream is = fileResourceService.openStream(rec); DuckRows dest = new DuckRows(duck, outTable)) {
                    SpatialPreviewReader.readCsvStream(is, fileName, delim, hasHeader, columnNames, zipEntry, quoteChar, flinkPreview, dryRun ? 500 : 0, dest);
                }
            }
            case "spatial_file_input" -> {
                Long fileId = asLong(p.get("fileId"));
                String format = asStr(p.get("format"), "AUTO");
                String layer = asStr(p.get("layer"), "ALL");
                String requiredTagKeys = asStr(p.get("requiredTagKeys"));
                Map<String, Object> rec = fileResourceService.getById(fileId);
                String fileName = String.valueOf(rec.getOrDefault("name", ""));
                try (InputStream is = fileResourceService.openStream(rec); DuckRows dest = new DuckRows(duck, outTable)) {
                    SpatialPreviewReader.readSpatialStream(is, fileName, format, layer, requiredTagKeys, dryRun ? 500 : 0, dest);
                }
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
                        for (int r = 1; r < raw.size() && (!dryRun || r <= 500); r++) {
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
            case "json_file_input" -> {
                var file = fileResourceService.getById(asLong(p.get("fileId")));
                try (InputStream stream = fileResourceService.openStream(file);
                     var records = objectMapper.readerFor(new TypeReference<Map<String,Object>>() {}).<Map<String,Object>>readValues(stream);
                     DuckRows dest = new DuckRows(duck, outTable)) {
                    List<Map<String,Object>> batch = new ArrayList<>();
                    while (records.hasNextValue()) {
                        var row = records.nextValue();
                        if (row == null) throw new BusinessException("JSON 文件必须包含对象记录");
                        batch.add(row);
                        if (dryRun && batch.size() == 500) break;
                        if (batch.size() == 1000) {
                            dest.appendBatch(batch);
                            batch.clear();
                        }
                    }
                    dest.appendBatch(batch);
                }
            }
            case "api_input" -> {
                String url = asStr(p.get("url"));
                HttpResponse<String> resp = httpClient.send(
                        HttpRequest.newBuilder(URI.create(url)).method((String) p.get("method"), HttpRequest.BodyPublishers.noBody())
                                .timeout(Duration.ofSeconds(15)).build(),
                        HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() / 100 != 2) throw new BusinessException("API 请求失败：HTTP " + resp.statusCode());
                JsonNode root = objectMapper.readTree(resp.body());
                String dataPath = asStr(p.get("dataPath"));
                if (!dataPath.isBlank()) {
                    for (String seg : dataPath.split("\\.", -1)) {
                        if (seg.isBlank()) throw new BusinessException("无效数据路径：" + dataPath);
                        root = root.path(seg);
                    }
                }
                if (!root.isArray()) throw new BusinessException("数据路径 " + (dataPath.isBlank() ? "$" : dataPath) + " 未指向数组");
                List<Map<String, Object>> rows = new ArrayList<>();
                for (JsonNode n : root) {
                    if (!n.isObject()) throw new BusinessException("API 数组第 " + (rows.size() + 1) + " 条不是对象");
                    rows.add(objectMapper.convertValue(n, new TypeReference<>() {}));
                    if (dryRun && rows.size() == 500) break;
                }
                loadRowsToDuckDb(duck, outTable, rows);
            }
            case "table_output", "es_output" -> {
                execSql(duck, "CREATE VIEW " + outTable + " AS SELECT * FROM " + in0);
                int batch = batchSize(p);
                progress.sink = true;
                if (dryRun) log.append("预运行仅展示待写样本，未写入目标端\n");
                long dsId = asLong(p.get("datasourceId"));
                if (key.equals("table_output")) {
                    var writer = new LocalTableWriter(asStr(p.get("tableName")), p, batch);
                    if (!dryRun) progress.written = writer.write(dataSourceService, dsId, duck, in0);
                } else if (!dryRun) {
                    writeBulk(duck, in0, dataSourceService.getConnInfo(dsId), p, batch, progress);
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
                boolean all = Boolean.parseBoolean(Objects.toString(p.get("all"), "true"));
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
            case "pivot" -> {
                String values = asStr(p.get("pivotValues"));
                String domain = values.isBlank() ? "" : Arrays.stream(values.split(","))
                        .map(v -> "'" + esc(v.trim()) + "'").collect(Collectors.joining(", ", " IN (", ")"));
                execSql(duck, "CREATE TABLE " + outTable + " AS PIVOT " + in0 + " ON " + asStr(p.get("pivotColumn"))
                        + domain + " USING " + asStr(p.get("valueExpr")) + " GROUP BY " + asStr(p.get("groupBy")));
            }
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
                SM2 sm2 = "sec_sm2".equals(key) ? cryptoService.createSm2() : null;
                transform(duck, in0, outTable, dryRun, field, "VARCHAR", row -> {
                    Object raw = row.get(field);
                    if (raw == null) return;
                    String s = raw.toString();
                    String out = switch (key) {
                        case "sec_mask" -> cryptoService.mask(s, strategy);
                        case "sec_md5" -> cryptoService.md5(s);
                        case "sec_base64" -> "DECODE".equalsIgnoreCase(mode) ? cryptoService.base64Decode(s) : cryptoService.base64Encode(s);
                        case "sec_hex" -> "DECODE".equalsIgnoreCase(mode) ? cryptoService.hexDecode(s) : cryptoService.hexEncode(s);
                        case "sec_sm2" -> s.isEmpty() ? s : cryptoService.encryptSm2(sm2, s);
                        case "sec_sm4" -> "DECRYPT".equalsIgnoreCase(mode) ? cryptoService.decryptSm4(s) : cryptoService.encryptSm4(s);
                        default -> s;
                    };
                    row.put(field, out);
                });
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
                transform(duck, in0, outTable, dryRun, tf, "num_radix_encode".equals(key) ? "VARCHAR" : "BIGINT", r -> {
                    Object v = r.get(f);
                    if (v == null) { r.put(tf, null); return; }
                    if ("num_radix_encode".equals(key)) {
                        long num = Long.parseLong(v.toString().split("\\.")[0]);
                        r.put(tf, Long.toString(num, radix).toUpperCase());
                    } else {
                        r.put(tf, Long.parseLong(v.toString().trim(), radix));
                    }
                });
            }
            case "num_random" -> execSql(duck, "CREATE TABLE " + outTable + " AS SELECT *, RANDOM() AS " + asStr(p.get("targetField"), "rand_val") + " FROM " + in0);

            // ==================== 8. 脚本执行 ====================
            case "script_sql" -> {
                String sql = asStr(p.get("sql")).replace("${input}", in0);
                execSql(duck, "CREATE TABLE " + outTable + " AS " + sql);
            }
            case "script_python", "script_shell" -> {
                String lang = "script_python".equals(key) ? "python" : "shell";
                String code = asStr(p.get("code"));
                try (DuckRows dest = new DuckRows(duck, outTable)) {
                    forBatches(duck, in0, 1000, true, rows -> dest.appendBatch(runScript(lang, code, rows, log)));
                    dest.useInputSchemaIfEmpty(in0);
                }
            }
            case "quality_gate" -> executeQualityGate(duck, in0, outTable, p, dryRun, log, progress, rules);

            // ==================== 9. 空间计算（预运行采样 500 行） ====================
            case "spatial_join" -> {
                if (!dryRun) throw new BusinessException("空间关联正式运行需要 Flink");
                SpatialJoinPreview.run(duck, in0, in1, outTable, p, log, progress.metrics);
            }
            case "spatial_make_point" -> {
                String lonF = asStr(p.get("lonField"), "longitude");
                String latF = asStr(p.get("latField"), "latitude");
                String targetF = asStr(p.get("targetGeomField"), "geom");
                var gf = new org.locationtech.jts.geom.GeometryFactory(new org.locationtech.jts.geom.PrecisionModel(), 4326);
                var writer = new org.locationtech.jts.io.WKBWriter(2, false);
                transform(duck, in0, outTable, dryRun, targetF, "VARCHAR", r -> {
                    Double lon = tryParseDouble(r.get(lonF));
                    Double lat = tryParseDouble(r.get(latF));
                    if (lon != null && lat != null && lon >= -180 && lon <= 180 && lat >= -90 && lat <= 90) {
                        byte[] wkb = writer.write(gf.createPoint(new org.locationtech.jts.geom.Coordinate(lon, lat)));
                        r.put(targetF, toHex(wkb));
                    } else {
                        r.put(targetF, null);
                    }
                });
                log.append("本地构建点几何完成\n");
            }
            case "spatial_validate_fix" -> {
                String geomF = asStr(p.get("geomField"), "geom_wkb");
                boolean autoFix = p.get("autoFix") == null || Boolean.TRUE.equals(p.get("autoFix")) || "true".equalsIgnoreCase(String.valueOf(p.get("autoFix")));
                String flagF = asStr(p.get("validFlagField"), "is_geom_valid");
                var reader = new org.locationtech.jts.io.WKBReader();
                var writer = new org.locationtech.jts.io.WKBWriter(2, false);
                transform(duck, in0, outTable, dryRun, flagF, "BOOLEAN", r -> {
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
                });
                log.append("本地空间几何校验/修复完成\n");
            }
            case "spatial_simplify" -> {
                String geomF = asStr(p.get("geomField"), "geom_wkb");
                String targetF = asStr(p.get("targetGeomField"), "geom_simplified");
                double tol = asDouble(p.get("tolerance"), 0.0008);
                var reader = new org.locationtech.jts.io.WKBReader();
                var writer = new org.locationtech.jts.io.WKBWriter(2, false);
                transform(duck, in0, outTable, dryRun, targetF, "VARCHAR", r -> {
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
                });
                log.append("本地保拓扑抽稀完成\n");
            }
            default -> throw new BusinessException("未实现的算子执行器: " + key);
        }
    }

    @SuppressWarnings("unchecked")
    private void executeQualityGate(Connection duck, String in0, String outTable,
                                    Map<String, Object> p, boolean dryRun, StringBuilder log, WriteProgress progress,
                                    List<SqlPushdownEngine.CheckItemSpec> specs) throws Exception {
        long t0 = System.currentTimeMillis();
        Long planId = p.get("planId") != null && !p.get("planId").toString().isBlank() ? asLong(p.get("planId")) : null;
        double scoreThreshold = asDouble(p.get("scoreThreshold"), 95.0);
        String failAction = asStr(p.get("failAction"), "BLOCK").toUpperCase(Locale.ROOT);

        SqlPushdownEngine engine = this.sqlPushdownEngine != null ? this.sqlPushdownEngine : new SqlPushdownEngine(dataSourceService);
        List<SqlPushdownEngine.CheckItemOutcome> outcomes = engine.executeInDuckDb(duck, in0, specs, 200);

        double weightedPass = 0.0, totalWeight = 0.0;
        long totalRows = 0, totalErrors = 0;
        boolean hasCriticalFail = false;
        List<Map<String, Object>> details = new ArrayList<>();
        for (SqlPushdownEngine.CheckItemOutcome o : outcomes) {
            if (o.message().startsWith("执行异常") || o.message().startsWith("未识别"))
                throw new BusinessException(o.message());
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
        progress.metrics.put("score", totalScore);
        progress.metrics.put("threshold", scoreThreshold);
        progress.metrics.put("action", failAction);
        progress.metrics.put("passed", gatePassed);
        progress.metrics.put("critical", hasCriticalFail);
        progress.metrics.put("quarantined", 0L);
        log.append(String.format(Locale.ROOT, "质量门禁综合评分: %.2f（阈值 %.2f，策略 %s，结果: %s）\n",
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
                execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * FROM " + in0 + " WHERE NOT COALESCE((" + anyBad + "), FALSE)");
                String qTable = outTable + "_quarantine";
                execSql(duck, "CREATE TABLE " + qTable + " AS SELECT * FROM " + in0 + " WHERE " + anyBad);
                long badCount = countRows(duck, qTable);
                long goodCount = countRows(duck, outTable);
                progress.metrics.put("quarantined", badCount);
                log.append(gateSummary(totalScore, scoreThreshold, failAction, gatePassed, goodCount,badCount));
                Long qDsId = p.get("quarantineDatasourceId") != null && !p.get("quarantineDatasourceId").toString().isBlank()
                        ? asLong(p.get("quarantineDatasourceId")) : null;
                String qTarget = asStr(p.get("quarantineTable"));
                if (badCount + goodCount != totalRows) throw new BusinessException("质量隔离行数对账失败");
                if (!dryRun && badCount > 0 && qDsId != null && !qTarget.isBlank()) {
                    long written = new LocalTableWriter(qTarget, Map.of(), 5000).write(dataSourceService, qDsId, duck, qTable);
                    if (written != badCount) throw new BusinessException("隔离写入行数不符");
                    log.append("已将 ").append(written).append(" 行异常数据写入隔离表 ").append(qTarget).append("\n");
                }
            }
            return;
        }

        log.append(gateSummary(totalScore, scoreThreshold, failAction, gatePassed,
                !gatePassed && "BLOCK".equals(failAction) ? 0 : totalRows, 0));
        if (!gatePassed) {
            String reason = String.format(Locale.ROOT, "综合评分 %.2f，阈值 %.2f，%s", totalScore, scoreThreshold,
                    hasCriticalFail ? "严重规则未通过" : "评分低于阈值");
            if (messageService != null && !dryRun) {
                messageService.send(1L, "QUALITY_ALERT", "WARN",
                        "ETL 质量门禁触发 (" + failAction + "): 评分 " + totalScore,
                        reason + "，共检出 " + totalErrors + " 条异常",
                        "ETL_GATE", planId != null ? planId : 0L);
            }
            if ("BLOCK".equals(failAction)) {
                throw new BusinessException("质量门禁阻断：" + reason);
            }
        }
        execSql(duck, "CREATE TABLE " + outTable + " AS SELECT * FROM " + in0);
    }

    private String gateSummary(double score, double threshold, String action, boolean passed, long out, long bad) {
        return String.format(Locale.ROOT, "门禁评分 %.2f / 阈值 %.2f，%s %s，放行 %d 行，隔离 %d 行%n",
                score,threshold,action,passed ? "通过" : "WARN".equals(action) ? "告警" :
                        "BLOCK".equals(action) ? "阻断" : "未达标",out,bad);
    }

    private static final class WriteProgress {
        final Map<String,Object> metrics = new LinkedHashMap<>();
        boolean sink;
        long written;
    }

    private int batchSize(Map<String, Object> params) {
        try {
            int size = Integer.parseInt(asStr(params.get("batchSize"), "5000"));
            if (size > 0) return size;
        } catch (NumberFormatException ignored) {
        }
        throw new BusinessException("批次大小必须为正整数");
    }

    private void transform(Connection duck, String input, String output, boolean preview,
                           String field, String type, java.util.function.Consumer<Map<String,Object>> change) throws SQLException {
        try (Statement st = duck.createStatement();
             ResultSet rs = st.executeQuery("SELECT * FROM " + input + (preview ? " LIMIT 500" : ""));
             DuckRows dest = new DuckRows(duck, output)) {
            var md = rs.getMetaData();
            var types = DuckRows.schema(md);
            types.put(field, type);
            dest.create(types);
            while (rs.next()) {
                var row = DuckRows.row(rs, md);
                change.accept(row);
                dest.accept(row);
            }
        }
    }

    private interface BatchConsumer {
        void accept(List<Map<String,Object>> rows) throws Exception;
    }

    private void forBatches(Connection duck, String input, int size, boolean runOnEmpty, BatchConsumer consumer) throws Exception {
        try (Statement st = duck.createStatement(); ResultSet rs = st.executeQuery("SELECT * FROM " + input)) {
            var md = rs.getMetaData();
            List<Map<String,Object>> rows = new ArrayList<>();
            while (rs.next()) {
                rows.add(DuckRows.row(rs, md));
                if (rows.size() == size) {
                    consumer.accept(rows);
                    runOnEmpty = false;
                    rows.clear();
                }
            }
            if (runOnEmpty || !rows.isEmpty()) consumer.accept(rows);
        }
    }

    private List<Map<String,Object>> runScript(String lang, String code, List<Map<String,Object>> rows, StringBuilder log) throws Exception {
        var body = Map.of("language", lang, "code", code, "input_rows", rows, "timeout_sec", 15);
        var request = HttpRequest.newBuilder(URI.create(pythonServiceUrl + "/internal/sandbox/exec"))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .header("X-Internal-Token", internalToken)
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body))).build();
        var resp = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() == 408) throw new BusinessException(lang + " 脚本执行超时");
        if (resp.statusCode() / 100 != 2) throw new BusinessException("沙箱 HTTP " + resp.statusCode() + " " + resp.body());
        JsonNode result = objectMapper.readTree(resp.body());
        if (!result.path("exit_code").isIntegralNumber()) throw new BusinessException("沙箱响应缺少有效退出码");
        long exit = result.get("exit_code").longValue();
        String error = result.path("stderr").asText("").strip();
        if (exit != 0) throw new BusinessException(lang + " 退出码 " + exit + (error.isEmpty() ? "" : "，" + error));
        if (!error.isEmpty()) log.append(error).append("\n");

        String hint = lang + " 标准输出必须是 JSON 对象数组，请改写脚本，将日志写入标准错误，全部过滤时输出 []";
        JsonNode output;
        try {
            output = objectMapper.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(result.path("stdout").asText(""));
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new BusinessException(hint + (error.isEmpty() ? "" : "，" + error));
        }
        if (output == null || !output.isArray()) throw new BusinessException(hint + (error.isEmpty() ? "" : "，" + error));
        List<Map<String,Object>> records = new ArrayList<>();
        for (JsonNode record : output) {
            if (!record.isObject()) throw new BusinessException(hint + "，第 " + (records.size() + 1) + " 条不是对象");
            records.add(objectMapper.convertValue(record, new TypeReference<>() {}));
        }
        log.append(lang).append(" 本批输入 ").append(rows.size()).append(" 行，输出 ").append(records.size()).append(" 行\n");
        return records;
    }

    private void writeBulk(Connection duck, String input, DataSourceConfigDto.ConnInfo info, Map<String,Object> params,
                           int batch, WriteProgress progress) throws Exception {
        String index = asStr(params.get("indexName"));
        String idField = asStr(params.get("docIdField"));
        if (!idField.isEmpty() && !listColumns(duck, input).contains(idField))
            throw new BusinessException("缺少文档 ID 字段：" + idField);
        var builder = dataSourceService.bulkRequest(info);
        forBatches(duck, input, batch, false, rows -> {
            StringBuilder bulk = new StringBuilder();
            for (var row : rows) {
                Map<String,String> action = new LinkedHashMap<>();
                action.put("_index", index);
                if (!idField.isEmpty()) {
                    String id = asStr(row.get(idField));
                    if (id.isEmpty()) throw new BusinessException("文档 ID 不能为空：" + idField);
                    action.put("_id", id);
                }
                bulk.append(objectMapper.writeValueAsString(Map.of("index", action))).append("\n");
                bulk.append(objectMapper.writeValueAsString(row)).append("\n");
            }
            var resp = httpClient.send(builder.POST(HttpRequest.BodyPublishers.ofString(bulk.toString())).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) throw new BusinessException("ES Bulk HTTP " + resp.statusCode() + " " + resp.body());
            var result = objectMapper.readTree(resp.body());
            var items = result.path("items");
            if (!items.isArray() || items.size() != rows.size()) throw new BusinessException("ES Bulk 返回条数与请求不符");
            int failed = 0;
            String reason = "";
            for (var item : items) {
                var entry = item.path("index");
                if (entry.path("status").asInt() / 100 == 2 && !entry.hasNonNull("error")) progress.written++;
                else if (++failed == 1) reason = entry.path("error").path("reason").asText(entry.toString());
            }
            if (failed > 0) throw new BusinessException("ES 本批失败 " + failed + " 条，累计写入 " + progress.written + " 条：" + reason);
            if (result.path("errors").asBoolean()) throw new BusinessException("ES Bulk 返回错误，未提供单条失败原因");
        });
    }

    private void loadRowsToDuckDb(Connection duck, String table, List<Map<String,Object>> rows) throws SQLException {
        try (DuckRows dest = new DuckRows(duck, table)) {
            dest.appendBatch(rows);
        }
    }

    private void execSql(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    private long countRows(Connection conn, String tbl) {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + tbl)) {
            return rs.next() ? rs.getLong(1) : 0;
        } catch (SQLException e) {
            throw new BusinessException("统计行数失败：" + e.getMessage());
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
            while (rs.next()) rows.add(DuckRows.row(rs, md));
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
