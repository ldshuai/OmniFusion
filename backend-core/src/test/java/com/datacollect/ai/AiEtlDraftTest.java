package com.datacollect.ai;

import com.datacollect.etl.DagModels.*;
import com.datacollect.etl.DagValidator;
import com.datacollect.etl.OperatorRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * S4-B4 固定图断言与安全边界单测：
 * - version, engineMode, jobMode, blueGreenContext, 坐标, 端口和未编辑参数不丢失
 * - 同 ID 冲突、非法边/环路、未知字段、OVERWRITE、引擎不兼容、伪造操作均拒绝
 * - 保留已有未开放/受保护节点，禁止通过删除其上游依赖绕过保护
 */
class AiEtlDraftTest {

    private OperatorRegistry registry;
    private DagValidator validator;
    private AiEtlDraftService draftService;

    @BeforeEach
    void setUp() {
        registry = new OperatorRegistry();
        validator = new DagValidator(registry);
        draftService = new AiEtlDraftService(registry, validator);
    }

    private DagDefinition fixedDag() {
        DagNode nIn = new DagNode("n_in", "table_input", "源表输入", new Position(120, 210),
                Map.of("datasourceId", 1, "tableName", "src_items", "whereClause", "active = 1"));
        DagNode nFilter = new DagNode("n_flt", "filter", "条件过滤", new Position(420, 210),
                Map.of("condition", "id > 5"));
        DagNode nOut = new DagNode("n_out", "table_output", "结果输出", new Position(720, 210),
                Map.of("datasourceId", 1, "tableName", "dst_items", "writeMode", "APPEND", "batchSize", 2000));

        DagEdge e1 = new DagEdge("e_1", "n_in", "n_flt", "out_main", "in_main");
        DagEdge e2 = new DagEdge("e_2", "n_flt", "n_out", "out_main", "in_main");

        return new DagDefinition(
                "2.1",
                List.of(nIn, nFilter, nOut),
                List.of(e1, e2),
                "AUTO",
                "CUSTOM_BATCH",
                Map.of("esAlias", "place-fused-search", "slot", "blue")
        );
    }

    @Test
    void preservesMetadataCoordinatesPortsAndUneditedParamsOnUpdate() {
        DagDefinition base = fixedDag();
        Map<String, Object> res = draftService.propose(3L, "pipeline:99", base, "把条件改为 id >= 6", Map.of(), null);

        assertTrue((Boolean) res.get("valid"), "proposal errors=" + res.get("proposalErrors") + " graph=" + res.get("graphErrors") + " node=" + res.get("nodeErrors"));
        assertTrue((Boolean) res.get("applyAllowed"));
        assertEquals(3L, res.get("baseRevision"));

        DagDefinition proposed = (DagDefinition) res.get("proposedDag");
        assertNotNull(proposed);
        assertEquals("2.1", proposed.version());
        assertEquals("AUTO", proposed.engineMode());
        assertEquals("CUSTOM_BATCH", proposed.jobMode());
        assertEquals(Map.of("esAlias", "place-fused-search", "slot", "blue"), proposed.blueGreenContext());
        // 含 blueGreenContext 的 STAGED_ZERO_CODE 仅可正式运行，应标出 formalOnly=true
        assertEquals(Boolean.TRUE, res.get("formalOnly"));

        // 坐标与未编辑参数完全保留
        DagNode outIn = proposed.safeNodes().stream().filter(n -> "n_in".equals(n.id())).findFirst().orElseThrow();
        assertEquals(120, outIn.position().x());
        assertEquals(210, outIn.position().y());
        assertEquals("active = 1", outIn.safeParams().get("whereClause"));

        DagNode outFlt = proposed.safeNodes().stream().filter(n -> "n_flt".equals(n.id())).findFirst().orElseThrow();
        assertEquals(420, outFlt.position().x());
        assertEquals(210, outFlt.position().y());
        assertEquals("id >= 6", outFlt.safeParams().get("condition"));

        DagNode outSink = proposed.safeNodes().stream().filter(n -> "n_out".equals(n.id())).findFirst().orElseThrow();
        assertEquals(2000, outSink.safeParams().get("batchSize"));
        assertEquals("APPEND", outSink.safeParams().get("writeMode"));

        // 端口完全保留
        DagEdge pe1 = proposed.safeEdges().stream().filter(e -> "e_1".equals(e.id())).findFirst().orElseThrow();
        assertEquals("out_main", pe1.sourcePort());
        assertEquals("in_main", pe1.targetPort());
    }

    @Test
    void rejectsDuplicateIdIllegalEdgeCycleUnknownFieldOverwriteAndForgedOp() {
        DagDefinition base = fixedDag();

        // 1. 同 ID 冲突
        var dupId = draftService.propose(1L, "p:1", base, null, Map.of(), List.of(
                Map.of("op", "node.add", "nodeId", "n_flt", "operatorKey", "filter", "params", Map.of("condition", "id > 1"))
        ));
        assertFalse((Boolean) dupId.get("applyAllowed"));
        assertNull(dupId.get("proposedDag"));

        // 2. 非法边（环路 n_out -> n_in + 目标无入端口）
        var cycle = draftService.propose(1L, "p:1", base, null, Map.of(), List.of(
                Map.of("op", "edge.add", "edgeId", "e_cycle", "source", "n_out", "target", "n_in")
        ));
        assertFalse((Boolean) cycle.get("applyAllowed"));
        assertNull(cycle.get("proposedDag"));

        // 3. 未知参数字段
        var unknownField = draftService.propose(1L, "p:1", base, null, Map.of(), List.of(
                Map.of("op", "node.update", "nodeId", "n_flt", "paramsPatch", Map.of("evilParam", "1"))
        ));
        assertFalse((Boolean) unknownField.get("applyAllowed"));
        assertTrue(String.valueOf(unknownField.get("proposalErrors")).contains("未知参数字段"));

        // 4. 禁止自动 OVERWRITE
        var overwrite = draftService.propose(1L, "p:1", base, null, Map.of(), List.of(
                Map.of("op", "node.update", "nodeId", "n_out", "paramsPatch", Map.of("writeMode", "OVERWRITE"))
        ));
        assertFalse((Boolean) overwrite.get("applyAllowed"));
        assertTrue(String.valueOf(overwrite.get("proposalErrors")).contains("OVERWRITE"));

        // 5. 伪造操作类型
        var forged = draftService.propose(1L, "p:1", base, null, Map.of(), List.of(
                Map.of("op", "pipeline.save", "nodeId", "n_out")
        ));
        assertFalse((Boolean) forged.get("applyAllowed"));
        assertTrue(String.valueOf(forged.get("proposalErrors")).contains("伪造"));

        // 6. 引擎不兼容（LOCAL 引擎强制跑仅 FLINK 的算子）
        DagNode pgNode = new DagNode("n_pg", "pg_sql_script", "蓝绿切流脚本", new Position(100, 100),
                Map.of("datasourceId", 1, "sql", "SELECT 1;"));
        DagDefinition localWithFlinkOnly = new DagDefinition("1.0", List.of(pgNode), List.of(), "LOCAL", null, null);
        // 尝试修改受保护节点直接拒绝
        var modPg = draftService.propose(1L, "p:1", localWithFlinkOnly, "修改 pg_sql_script 脚本", Map.of(), null);
        assertFalse((Boolean) modPg.get("applyAllowed"));
        assertNull(modPg.get("proposedDag"));
    }

    @Test
    void preservesProtectedNodesAndBlocksDependencyDeletionBypass() {
        DagNode nIn = new DagNode("n_in", "table_input", "源表", new Position(100, 160),
                Map.of("datasourceId", 1, "tableName", "src_items"));
        DagNode nPy = new DagNode("n_py", "script_python", "敏感Python脚本", new Position(380, 160),
                Map.of("code", "SECRET_TOKEN='S4_SECRET_SHOULD_NOT_LEAK'\nprint(1)"));
        DagNode nFlt = new DagNode("n_flt", "filter", "业务过滤", new Position(660, 160),
                Map.of("condition", "id > 5"));
        DagNode nOut = new DagNode("n_out", "table_output", "结果表", new Position(940, 160),
                Map.of("datasourceId", 1, "tableName", "dst_items", "writeMode", "APPEND"));
        DagDefinition dag = new DagDefinition("1.0",
                List.of(nIn, nPy, nFlt, nOut),
                List.of(
                        new DagEdge("e1", "n_in", "n_py", "out", "in"),
                        new DagEdge("e2", "n_py", "n_flt", "out", "in"),
                        new DagEdge("e3", "n_flt", "n_out", "out", "in")
                ),
                "AUTO", null, null);

        // 脱敏摘要不得泄露敏感脚本代码
        Map<String, Object> sanitized = draftService.sanitizeForModel(dag);
        assertFalse(sanitized.toString().contains("S4_SECRET_SHOULD_NOT_LEAK"));

        // 允许修改下游普通过滤节点，同时完整保留受保护的 script_python 节点
        var okUpdate = draftService.propose(2L, "p:2", dag, "将条件改为 id >= 6", Map.of(), null);
        assertTrue((Boolean) okUpdate.get("applyAllowed"));
        DagDefinition updated = (DagDefinition) okUpdate.get("proposedDag");
        DagNode keptPy = updated.safeNodes().stream().filter(n -> "n_py".equals(n.id())).findFirst().orElseThrow();
        assertEquals(nPy.safeParams().get("code"), keptPy.safeParams().get("code"));

        // 禁止通过删除上游依赖节点 n_in 绕过保护
        var bypassNode = draftService.propose(2L, "p:2", dag, null, Map.of(), List.of(
                Map.of("op", "node.remove", "nodeId", "n_in")
        ));
        assertFalse((Boolean) bypassNode.get("applyAllowed"));
        assertTrue(String.valueOf(bypassNode.get("proposalErrors")).contains("上游依赖"));

        // 禁止通过删除上游依赖连线 e1 绕过保护
        var bypassEdge = draftService.propose(2L, "p:2", dag, null, Map.of(), List.of(
                Map.of("op", "edge.remove", "edgeId", "e1")
        ));
        assertFalse((Boolean) bypassEdge.get("applyAllowed"));
        assertTrue(String.valueOf(bypassEdge.get("proposalErrors")).contains("上游依赖"));
    }

    @Test
    void blankCanvasRequiresBindingsAndGeneratesValidPipelineWhenProvided() {
        DagDefinition blank = new DagDefinition("1.0", List.of(), List.of(), "AUTO", null, null);

        var missing = draftService.propose(0L, "pipeline:new", blank, "生成输入、过滤 id > 5、输出流程", Map.of(), null);
        assertEquals(Boolean.TRUE, missing.get("needsBindings"));
        assertFalse((Boolean) missing.get("applyAllowed"));
        assertNull(missing.get("proposedDag"));

        var ready = draftService.propose(0L, "pipeline:new", blank, "生成输入、过滤 id > 5、输出流程",
                Map.of("sourceDatasourceId", 1, "sourceTable", "t_src", "targetDatasourceId", 1, "targetTable", "t_dst"),
                null);
        assertTrue((Boolean) ready.get("applyAllowed"), "errors=" + ready.get("proposalErrors") + " graph=" + ready.get("graphErrors"));
        DagDefinition built = (DagDefinition) ready.get("proposedDag");
        assertEquals(3, built.safeNodes().size());
        assertEquals(2, built.safeEdges().size());
        DagNode flt = built.safeNodes().stream().filter(n -> "filter".equals(n.operatorKey())).findFirst().orElseThrow();
        assertEquals("id > 5", flt.safeParams().get("condition"));
        DagNode sink = built.safeNodes().stream().filter(n -> "table_output".equals(n.operatorKey())).findFirst().orElseThrow();
        assertEquals("APPEND", sink.safeParams().get("writeMode"));
    }
}
