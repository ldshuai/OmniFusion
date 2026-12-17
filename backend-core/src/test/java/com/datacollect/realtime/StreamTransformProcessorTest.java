package com.datacollect.realtime;

import com.datacollect.common.CryptoService;
import com.datacollect.etl.DagModels.*;
import com.datacollect.etl.DagValidator;
import com.datacollect.etl.OperatorRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class StreamTransformProcessorTest {
    private final CryptoService cryptoService = new CryptoService("0123456789abcdeffedcba9876543210");
    private final StreamTransformProcessor processor = new StreamTransformProcessor(new ObjectMapper(), cryptoService);

    @Test
    void testSplitFilterAndFlatten() throws Exception {
        Map<String, Object> input = Map.of(
                "batchId", "B001",
                "items", List.of(
                        Map.of("status", "OK", "metrics", Map.of("temp", 25.5, "humidity", 60)),
                        Map.of("status", "ERROR", "metrics", Map.of("temp", 99.9))
                )
        );

        List<DagNode> nodes = List.of(
                new DagNode("n1", "rt_json_split", "拆分", new Position(0, 0), Map.of("arrayField", "items", "keepParent", true)),
                new DagNode("n2", "rt_filter", "过滤", new Position(100, 0), Map.of("field", "status", "op", "NE", "value", "ERROR")),
                new DagNode("n3", "rt_json_flatten", "扁平化", new Position(200, 0), Map.of("separator", "_"))
        );

        List<Map<String, Object>> out = processor.applyOperators(input, nodes);
        assertEquals(1, out.size());
        assertEquals("B001", out.get(0).get("batchId"));
        assertEquals(25.5, out.get(0).get("metrics_temp"));
        assertEquals(60, out.get(0).get("metrics_humidity"));
    }

    @Test
    void testJsonPathExtract() throws Exception {
        Map<String, Object> input = Map.of("device", "dev-01", "metrics", Map.of("temp", 31.2));
        DagNode extract = new DagNode("e1", "rt_json_extract", "提取", new Position(0, 0),
                Map.of("mappings", "{\"dev\":\"$.device\",\"temperature\":\"$.metrics.temp\"}"));

        List<Map<String, Object>> out = processor.applyOperators(input, List.of(extract));
        assertEquals(1, out.size());
        assertEquals("dev-01", out.get(0).get("dev"));
        assertEquals(31.2, out.get(0).get("temperature"));
    }

    @Test
    void testSharedStatelessOperatorsAndNodeTrace() {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("phone", "13812345678");
        input.put("device", "  sensor-01  ");
        input.put("status", "");
        input.put("debug", "remove-me");

        List<DagNode> ordered = List.of(
                new DagNode("s1", "rt_kafka_source", "Kafka接入", new Position(0, 0), Map.of("bootstrapServers", "kafka:9092", "topic", "t", "groupId", "g")),
                new DagNode("p1", "clean_transform", "去空格", new Position(100, 0), Map.of("field", "device")),
                new DagNode("p2", "clean_fill", "空值填充", new Position(200, 0), Map.of("field", "status", "fillValue", "OK")),
                new DagNode("p3", "sec_mask", "手机号脱敏", new Position(300, 0), Map.of("field", "phone", "strategy", "PHONE")),
                new DagNode("p4", "clean_drop_col", "删除字段", new Position(400, 0), Map.of("fields", "debug")),
                new DagNode("p5", "clean_add_col", "新增标签", new Position(500, 0), Map.of("targetField", "tag", "expr", "RT"))
        );

        var edges = new java.util.ArrayList<DagEdge>();
        for (int i=1; i<ordered.size(); i++) edges.add(new DagEdge("e"+i,ordered.get(i-1).id(),ordered.get(i).id(),"out","in"));
        var plan = new StreamTransformProcessor.Plan(ordered,edges,Map.of());
        Map<String, Object> trace = processor.tracePipeline(input, plan, ordered.get(0));
        assertEquals(Boolean.TRUE, trace.get("success"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodeTraces = (List<Map<String, Object>>) trace.get("nodes");
        assertEquals(6, nodeTraces.size());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> finalOut = (List<Map<String, Object>>) trace.get("outputRecords");
        assertEquals(1, finalOut.size());
        assertEquals("sensor-01", finalOut.get(0).get("device"));
        assertEquals("OK", finalOut.get(0).get("status"));
        assertEquals("138****5678", finalOut.get(0).get("phone"));
        assertFalse(finalOut.get(0).containsKey("debug"));
        assertEquals("RT", finalOut.get(0).get("tag"));
    }

    @Test
    void testRealtimeDagValidation() {
        RealtimeOperatorRegistry rtReg = new RealtimeOperatorRegistry();
        DagValidator validator = new DagValidator(new OperatorRegistry());
        DagDefinition validDag = new DagDefinition("1.0",
                List.of(
                        new DagNode("s1", "rt_kafka_source", "Kafka", new Position(0, 0), Map.of("bootstrapServers", "kafka:9092", "topic", "t1", "groupId", "g1")),
                        new DagNode("k1", "rt_ontology_track_sink", "轨迹输出", new Position(200, 0), Map.of("ontologyCode", "maritime_air_kg"))
                ),
                List.of(new DagEdge("e1", "s1", "k1", "out", "in"))
        );
        ValidationResult res = validator.validateRealtime(validDag, rtReg::find);
        assertTrue(res.valid(), () -> "Expected valid DAG, got: " + res);
    }
}
