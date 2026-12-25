package com.datacollect.governance.mcp.tools;

import com.datacollect.etl.DagModels.NodeExecutionResult;
import com.datacollect.etl.DagModels.RunResult;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Compact MCP response only. Execution, persisted logs and canvas previews stay intact. */
final class EtlReceipt {
    private EtlReceipt() {}

    static Object project(RunResult result, Map<String, Object> args) {
        if (!Boolean.TRUE.equals(args.get("compact"))) return result;
        List<NodeExecutionResult> nodes = result.nodes() == null ? List.of() : result.nodes();
        var steps = nodes.stream().map(n -> Map.of(
                "nodeId", n.nodeId(), "status", n.status(), "inRows", n.inRows(), "outRows", n.outRows(),
                "error", Objects.toString(n.error(), ""))).toList();
        var sample = nodes.stream().filter(n -> n.previewRows() != null && !n.previewRows().isEmpty())
                .reduce((a, b) -> b).map(n -> Map.of("nodeId", n.nodeId(),
                        "rows", n.previewRows().stream().limit(2).toList())).orElse(Map.of());
        return Map.of("compact", true, "success", result.success(), "status", Objects.toString(result.status(), ""),
                "errorMessage", Objects.toString(result.errorMessage(), ""), "nodes", steps,
                "totalDurationMs", result.totalDurationMs(), "sample", sample,
                "instanceId", Objects.toString(result.instanceId(), ""), "flinkJobId", Objects.toString(result.flinkJobId(), ""));
    }
}
