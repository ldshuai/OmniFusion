package com.datacollect.realtime;

import com.datacollect.etl.DagModels.DagNode;
import com.datacollect.etl.DagModels.Position;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class StreamTransformProcessorTest {
    private final StreamTransformProcessor processor = new StreamTransformProcessor(new ObjectMapper());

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
}
