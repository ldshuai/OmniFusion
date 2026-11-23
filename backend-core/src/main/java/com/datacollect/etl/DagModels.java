package com.datacollect.etl;

import java.util.List;
import java.util.Map;

public class DagModels {
    public record Position(double x, double y) {}

    public record DagNode(
            String id,
            String operatorKey,
            String label,
            Position position,
            Map<String, Object> params
    ) {
        public Map<String, Object> safeParams() {
            return params != null ? params : Map.of();
        }
    }

    public record DagEdge(
            String id,
            String source,
            String target,
            String sourcePort,
            String targetPort
    ) {}

    public record DagDefinition(
            String version,
            List<DagNode> nodes,
            List<DagEdge> edges
    ) {
        public List<DagNode> safeNodes() { return nodes != null ? nodes : List.of(); }
        public List<DagEdge> safeEdges() { return edges != null ? edges : List.of(); }
    }

    public record NodeError(String nodeId, String nodeLabel, String field, String message) {}

    public record ValidationResult(boolean valid, List<NodeError> nodeErrors, List<String> graphErrors) {}

    public record NodeExecutionResult(
            String nodeId,
            String nodeLabel,
            String operatorKey,
            String status,
            long inRows,
            long outRows,
            long durationMs,
            String log,
            String error,
            List<String> columns,
            List<Map<String, Object>> previewRows
    ) {}

    public record RunResult(
            Long instanceId,
            boolean success,
            long totalDurationMs,
            String errorMessage,
            List<NodeExecutionResult> nodes
    ) {}
}
