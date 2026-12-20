package com.datacollect.etl;

import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class GraphPatchServiceTest {

    private final GraphPatchService service = new GraphPatchService(mock(DagValidator.class), new ObjectMapper());

    @Test
    void snapshotsKeepEngineAndReuseOnlyIdenticalOwnerContent() {
        var dag = new DagModels.DagDefinition("1.0", List.of(), List.of(), "LOCAL");
        String ref = service.snapshot(1L, dag);
        assertEquals(ref, service.snapshot(1L, dag));
        assertEquals("LOCAL", service.resolveDag(1L, ref).engineMode());
        assertNotEquals(ref, service.snapshot(2L, dag));
        assertThrows(BusinessException.class, () -> service.resolveDag(2L, ref));
        assertNotEquals(ref, service.snapshot(1L, new DagModels.DagDefinition("1.0", List.of(), List.of(), "AUTO")));
    }

    @Test
    void createApplyCopyOnWriteAndResolveDag() {
        Map<String, Object> created = service.create(
                1L,
                List.of(Map.of(
                        "id", "n1",
                        "operatorKey", "source_db",
                        "label", "来源表",
                        "position", Map.of("x", 10, "y", 20),
                        "params", Map.of("datasourceId", 1, "tableName", "tmp_src")
                )),
                List.of()
        );
        String ref1 = String.valueOf(created.get("dagRef"));
        assertTrue(ref1.startsWith("dag:"));
        assertEquals(1, created.get("nodeCount"));
        assertEquals(false, created.get("persisted"));

        Map<String, Object> patched = service.apply(
                1L,
                ref1,
                List.of(
                        Map.of("op", "add_node", "node", Map.of(
                                "id", "n2",
                                "operatorKey", "dedup",
                                "label", "去重",
                                "position", Map.of("x", 220, "y", 20),
                                "params", Map.of("keys", List.of("station_id", "obs_time"))
                        )),
                        Map.of("action", "add_edge", "edge", Map.of("id", "e1", "source", "n1", "target", "n2"))
                )
        );
        String ref2 = String.valueOf(patched.get("dagRef"));
        assertNotEquals(ref1, ref2);
        assertEquals(ref1, patched.get("previousDagRef"));
        assertEquals(2, patched.get("appliedOps"));

        // 原引用未被原地污染
        assertEquals(1, service.resolveDag(1L, ref1).safeNodes().size());
        DagModels.DagDefinition dag2 = service.resolveDag(1L, ref2);
        assertEquals(2, dag2.safeNodes().size());
        assertEquals(1, dag2.safeEdges().size());
        assertEquals("dedup", dag2.safeNodes().get(1).operatorKey());

        // 跨用户访问必须拒绝
        BusinessException denied = assertThrows(BusinessException.class, () -> service.resolveDag(2L, ref2));
        assertEquals(403, denied.getCode());

        // 不存在引用返回 404
        BusinessException missing = assertThrows(BusinessException.class, () -> service.resolveDag(1L, "dag:missing"));
        assertEquals(404, missing.getCode());
    }
}
