package com.datacollect.flink;

import com.datacollect.flink.io.EsStreamingBulkSink;
import com.datacollect.flink.io.GenericCsvArchiveSource;
import com.datacollect.flink.io.PostgresCopyUpsertSink;
import com.datacollect.flink.io.PostgresTableSource;
import com.datacollect.flink.io.SpatialFileSource;
import com.datacollect.flink.place.PlaceDwdPipelineJob;
import com.datacollect.flink.place.PlaceDwsBlueGreenPublishJob;
import com.datacollect.flink.quality.FlinkQualityGateFunction;
import com.datacollect.flink.spatial.DistributedSpatialJoinExecutor;
import com.datacollect.flink.spatial.JtsSpatialFunctions;
import com.datacollect.flink.sql.FlinkSqlOperator;
import com.datacollect.flink.sql.BatchSchemas;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.api.common.RuntimeExecutionMode;
import org.apache.flink.api.common.accumulators.LongCounter;
import org.apache.flink.api.common.functions.RichMapFunction;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.datastream.SingleOutputStreamOperator;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.table.api.bridge.java.StreamTableEnvironment;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * 2026/1 平台通用 Flink Batch 作业执行入口（支持 IO / 第 9 大类 SPATIAL / 质量门禁旁路隔离）。
 */
public class DcFlinkBatchJobMain {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        if (args.length == 0 || args[0].isBlank()) {
            throw new IllegalArgumentException("Missing JobSpec argument (base64 JSON)");
        }
        String specJson = new String(Base64.getDecoder().decode(args[0]), StandardCharsets.UTF_8);
        JsonNode spec = MAPPER.readTree(specJson);
        String jobName = spec.path("jobName").asText("dc-flink-batch-job");
        int parallelism = spec.path("parallelism").asInt(4);
        long runInstanceId = spec.path("instanceId").asLong(0L);
        String jobMode = spec.path("jobMode").asText("GENERIC_DAG");

        if ("PLACE_DWS_FUSE_AND_PUBLISH".equalsIgnoreCase(jobMode)) {
            PlaceDwsBlueGreenPublishJob.execute(spec);
            return;
        }

        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.setRuntimeMode(RuntimeExecutionMode.BATCH);
        env.setParallelism(parallelism);

        if ("PLACE_DWD_STANDARDIZE".equalsIgnoreCase(jobMode)) {
            PlaceDwdPipelineJob.build(env, spec);
            env.execute(jobName);
            return;
        }
        if ("PLACE_DWS_SPATIAL_JOIN".equalsIgnoreCase(jobMode)) {
            PlaceDwsBlueGreenPublishJob.buildSpatialJoinOnly(env, spec);
            env.execute(jobName);
            return;
        }
        if ("PLACE_DWS_ES_INDEX".equalsIgnoreCase(jobMode)) {
            PlaceDwsBlueGreenPublishJob.buildEsIndexOnly(env, spec);
            env.execute(jobName);
            return;
        }

        Map<String, DataStream<GenericRow>> streams = new LinkedHashMap<>();
        StreamTableEnvironment tableEnv = null;
        FlinkSqlOperator sqlOperator = new FlinkSqlOperator();
        BatchSchemas schemas = new BatchSchemas(spec.path("nodes"), sqlOperator);
        boolean hasStreamSink = false;
        for (JsonNode node : spec.path("nodes")) {
            String id = node.path("id").asText();
            String op = node.path("operatorKey").asText();
            JsonNode p = node.path("params");
            List<String> upstreams = new ArrayList<>();
            for (JsonNode u : node.path("upstreams")) upstreams.add(u.asText());

            switch (op) {
                case "table_input", "sql_input" -> {
                    String querySql = BatchSchemas.query(op, p);
                    DataStream<GenericRow> s = env.fromData(1).setParallelism(1)
                            .flatMap(new PostgresTableSource(
                                    id,
                                    p.path("jdbcUrl").asText(),
                                    p.path("username").asText(),
                                    p.path("password").asText(),
                                    querySql,
                                    p.path("fetchSize").asInt(5000)
                            )).name(id + ":" + op).setParallelism(1);
                    streams.put(id, s);
                }
                case "flink_sql" -> {
                    if (tableEnv == null) {
                        tableEnv = StreamTableEnvironment.create(env);
                    }
                    String mode = p.path("mode").asText("TRANSFORM").trim().toUpperCase(Locale.ROOT);
                    String sql = p.path("sql").asText("");
                    if ("STANDALONE".equals(mode)) {
                        DataStream<GenericRow> out = sqlOperator.executeStandalone(
                                tableEnv, id, sql, p.path("resultViewName").asText(""));
                        if (out != null) streams.put(id, out);
                    } else {
                        List<DataStream<GenericRow>> inStreams = new ArrayList<>();
                        for (String u : upstreams) {
                            if (streams.containsKey(u)) inStreams.add(streams.get(u));
                        }
                        DataStream<GenericRow> out = sqlOperator.executeTransform(
                                tableEnv, id, inStreams, sql, p.path("inputSchema").asText(""));
                        streams.put(id, out);
                    }
                }
                case "csv_input" -> {
                    GenericCsvArchiveSource source = new GenericCsvArchiveSource(
                                    id,
                                    p.path("uri").asText(),
                                    p.path("fileName").asText(""),
                                    p.path("delimiter").asText(","),
                                    p.path("hasHeader").asBoolean(true),
                                    p.path("columnNames").asText(""),
                                    p.path("zipEntry").asText(""),
                                    p.path("quoteChar").asText("\""),
                                    p.path("maxRows").asLong(0L)
                            );
                    schemas.register(id, source);
                    DataStream<GenericRow> s = env.fromData(1).setParallelism(1)
                            .flatMap(source).name(id + ":csv_input").setParallelism(1);
                    streams.put(id, s);
                }
                case "spatial_file_input" -> {
                    DataStream<GenericRow> s = env.fromData(1).setParallelism(1)
                            .flatMap(new SpatialFileSource(
                                    id,
                                    p.path("uri").asText(),
                                    p.path("fileName").asText(""),
                                    p.path("format").asText("AUTO"),
                                    p.path("layer").asText("ALL"),
                                    p.path("requiredTagKeys").asText(""),
                                    p.path("maxRows").asLong(0L)
                            )).name(id + ":spatial_file_input").setParallelism(1);
                    streams.put(id, s);
                }
                case "spatial_make_point" -> {
                    String lonF = p.path("lonField").asText("longitude");
                    String latF = p.path("latField").asText("latitude");
                    String targetF = p.path("targetGeomField").asText("geom");
                    DataStream<GenericRow> out = streams.get(upstreams.get(0)).map(new RichMapFunction<GenericRow, GenericRow>() {
                        private transient LongCounter inCnt, outCnt;
                        @Override public void open(Configuration parameters) {
                            inCnt = getRuntimeContext().getLongCounter("node." + id + ".in");
                            outCnt = getRuntimeContext().getLongCounter("node." + id + ".out");
                        }
                        @Override public GenericRow map(GenericRow row) {
                            inCnt.add(1L);
                            Double lon = parseDouble(row.get(lonF));
                            Double lat = parseDouble(row.get(latF));
                            byte[] wkb = JtsSpatialFunctions.makePointWkb(lon, lat);
                            row.put(targetF, wkb);
                            outCnt.add(1L);
                            return row;
                        }
                    }).name(id + ":spatial_make_point");
                    streams.put(id, out);
                }
                case "spatial_validate_fix" -> {
                    String geomF = p.path("geomField").asText("geom_wkb");
                    boolean autoFix = p.path("autoFix").asBoolean(true);
                    String flagF = p.path("validFlagField").asText("is_geom_valid");
                    DataStream<GenericRow> out = streams.get(upstreams.get(0)).map(new RichMapFunction<GenericRow, GenericRow>() {
                        private transient LongCounter inCnt, outCnt;
                        @Override public void open(Configuration parameters) {
                            inCnt = getRuntimeContext().getLongCounter("node." + id + ".in");
                            outCnt = getRuntimeContext().getLongCounter("node." + id + ".out");
                        }
                        @Override public GenericRow map(GenericRow row) {
                            inCnt.add(1L);
                            Object raw = row.get(geomF);
                            byte[] wkb = raw instanceof byte[] b ? b : (raw instanceof String s ? JtsSpatialFunctions.hexToBytes(s) : null);
                            var outcome = JtsSpatialFunctions.validateAndFix(wkb, autoFix);
                            row.put(geomF, outcome.wkb());
                            row.put(flagF, outcome.valid());
                            outCnt.add(1L);
                            return row;
                        }
                    }).name(id + ":spatial_validate_fix");
                    streams.put(id, out);
                }
                case "spatial_simplify" -> {
                    String geomF = p.path("geomField").asText("geom_wkb");
                    String targetF = p.path("targetGeomField").asText("geom_simplified");
                    double tol = p.path("tolerance").asDouble(0.0008);
                    DataStream<GenericRow> out = streams.get(upstreams.get(0)).map(new RichMapFunction<GenericRow, GenericRow>() {
                        private transient LongCounter inCnt, outCnt;
                        @Override public void open(Configuration parameters) {
                            inCnt = getRuntimeContext().getLongCounter("node." + id + ".in");
                            outCnt = getRuntimeContext().getLongCounter("node." + id + ".out");
                        }
                        @Override public GenericRow map(GenericRow row) {
                            inCnt.add(1L);
                            Object raw = row.get(geomF);
                            byte[] wkb = raw instanceof byte[] b ? b : (raw instanceof String s ? JtsSpatialFunctions.hexToBytes(s) : null);
                            row.put(targetF, JtsSpatialFunctions.simplifyTopologyPreserving(wkb, tol));
                            outCnt.add(1L);
                            return row;
                        }
                    }).name(id + ":spatial_simplify");
                    streams.put(id, out);
                }
                case "spatial_join" -> {
                    DataStream<GenericRow> left = streams.get(upstreams.get(0));
                    DataStream<GenericRow> right = streams.get(upstreams.get(1));
                    var jSpec = new com.datacollect.flink.spatial.SpatialMatch.JoinSpec(
                            id,
                            p.path("leftIdField").asText("id"),
                            p.path("rightIdField").asText("id"),
                            p.path("leftGeomField").asText("geom_simplified"),
                            p.path("rightGeomField").asText("geom_simplified"),
                            p.path("distanceExpr").asText("500"),
                            p.path("gridPrecision").asInt(5),
                            p.path("equalKeys").asText(""),
                            p.path("extraMatchMode").asText("NONE"),
                            p.path("oneToOne").asBoolean(true), p.path("joinType").asText("INNER"));
                    for (var col : schemas.resolve(id)) jSpec.columns.add(col.name());
                    streams.put(id, DistributedSpatialJoinExecutor.execute(left, right, jSpec));
                }
                case "quality_gate" -> {
                    SingleOutputStreamOperator<GenericRow> gated = streams.get(upstreams.get(0))
                            .transform(id + ":quality_gate", org.apache.flink.api.common.typeinfo.TypeInformation.of(GenericRow.class),
                                    new FlinkQualityGateFunction(id,p)).setParallelism(1);
                    streams.put(id, gated);
                    String qJdbc = p.path("quarantineJdbcUrl").asText("");
                    String qTable = p.path("quarantineTable").asText("");
                    if (!qJdbc.isBlank() && !qTable.isBlank()) {
                        gated.getSideOutput(FlinkQualityGateFunction.QUARANTINE_TAG)
                                .addSink(new PostgresCopyUpsertSink(
                                        id + "_quarantine",
                                        qJdbc,
                                        p.path("quarantineUsername").asText(""),
                                        p.path("quarantinePassword").asText(""),
                                        qTable,
                                        "APPEND",
                                        "",
                                        "",
                                        "",
                                        2000
                                )).name(id + ":quarantine_sink");
                    }
                }
                case "sec_mask", "sec_md5", "sec_base64", "sec_hex", "sec_sm2", "sec_sm4" ->
                        streams.put(id, streams.get(upstreams.get(0)).map(new SecurityFieldMap(id, op, p)).name(id + ":" + op));
                case "filter", "join", "sort", "union", "intersect", "except", "row_number", "clean_filter",
                     "expression", "type_cast", "case_convert", "regex_replace", "cond_expr", "str_length",
                     "regex_count", "json_query", "pivot", "unpivot", "clean_fill", "clean_dedup", "clean_split",
                     "clean_extract", "clean_merge", "clean_replace", "clean_compare", "clean_add_col",
                     "clean_drop_col", "clean_transform", "clean_sample",
                     "agg_group", "agg_sum", "agg_count", "agg_count_distinct", "agg_avg", "agg_max", "agg_min",
                     "agg_median", "agg_stddev", "agg_variance", "agg_arg_max", "agg_arg_min",
                     "dt_calc", "dt_diff", "dt_extract", "dt_stage", "dt_timestamp", "num_normalize", "num_expr",
                     "num_log", "num_pow", "num_sqrt", "num_cbrt", "num_round", "num_ceil", "num_floor",
                     "num_radix_encode", "num_radix_decode", "num_random" -> {
                    if (tableEnv == null) tableEnv = StreamTableEnvironment.create(env);
                    for (String source : upstreams) schemas.resolve(source);
                    streams.put(id, sqlOperator.executeNode(tableEnv, id, op, p, upstreams, streams));
                }
                case "table_output" -> {
                    DataStream<GenericRow> in = streams.get(upstreams.get(0));
                    boolean sorted = sqlOperator.sorted(upstreams.get(0));
                    if (sorted) in = in.forward();
                    var sink = in.addSink(new PostgresCopyUpsertSink(
                            id,
                            p.path("jdbcUrl").asText(),
                            p.path("username").asText(),
                            p.path("password").asText(),
                            p.path("tableName").asText(),
                            p.path("writeMode").asText("APPEND"),
                            p.path("upsertKeys").asText(""),
                            p.path("geomColumns").asText(""),
                            p.path("jsonbColumns").asText(""),
                            p.path("batchSize").asInt(5000)
                    )).name(id + ":table_output");
                    if (sorted || "OVERWRITE".equals(p.path("writeMode").asText())) sink.setParallelism(1);
                    hasStreamSink = true;
                }
                case "es_output" -> {
                    DataStream<GenericRow> in = streams.get(upstreams.get(0));
                    in.addSink(new EsStreamingBulkSink(
                            id,
                            p.path("baseUrl").asText(),
                            p.path("username").asText(""),
                            p.path("password").asText(""),
                            p.path("indexName").asText(),
                            p.path("docIdField").asText(""),
                            p.path("batchSize").asInt(5000),
                            p.path("indexSettingsJson").asText("")
                    )).name(id + ":es_output");
                    hasStreamSink = true;
                }
                default -> throw new UnsupportedOperationException("Unsupported Flink operator: " + op);
            }
        }

        if (hasStreamSink) {
            env.execute(jobName);
        }
    }

    private static Double parseDouble(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.doubleValue();
        try {
            return Double.parseDouble(v.toString().trim());
        } catch (Exception e) {
            return null;
        }
    }
}
