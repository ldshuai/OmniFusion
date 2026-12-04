package com.datacollect.etl;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;
import java.util.Map;

public class DagModels {
    public record Position(double x, double y) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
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

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DagEdge(
            String id,
            String source,
            String target,
            String sourcePort,
            String targetPort
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DagDefinition(
            String version,
            List<DagNode> nodes,
            List<DagEdge> edges,
            String engineMode,
            String jobMode,
            Map<String, Object> blueGreenContext
    ) {
        public DagDefinition(String version, List<DagNode> nodes, List<DagEdge> edges) {
            this(version, nodes, edges, "AUTO", null, null);
        }
        public DagDefinition(String version, List<DagNode> nodes, List<DagEdge> edges, String engineMode) {
            this(version, nodes, edges, engineMode, null, null);
        }
        public DagDefinition(String version, List<DagNode> nodes, List<DagEdge> edges, String engineMode, String jobMode) {
            this(version, nodes, edges, engineMode, jobMode, null);
        }
        public List<DagNode> safeNodes() { return nodes != null ? nodes : List.of(); }
        public List<DagEdge> safeEdges() { return edges != null ? edges : List.of(); }
        public String safeEngineMode() { return engineMode == null || engineMode.isBlank() ? "AUTO" : engineMode.toUpperCase(); }
        public String safeJobMode() { return jobMode == null || jobMode.isBlank() ? null : jobMode.trim().toUpperCase(); }
        public Map<String, Object> safeBlueGreenContext() { return blueGreenContext != null ? blueGreenContext : Map.of(); }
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
            List<NodeExecutionResult> nodes,
            String status,
            String flinkJobId
    ) {
        public RunResult(Long instanceId, boolean success, long totalDurationMs, String errorMessage, List<NodeExecutionResult> nodes) {
            this(instanceId, success, totalDurationMs, errorMessage, nodes, success ? "SUCCESS" : "FAILED", null);
        }
    }
}
