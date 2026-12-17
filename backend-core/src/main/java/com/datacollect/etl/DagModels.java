package com.datacollect.etl;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.datacollect.quality.engine.SqlPushdownEngine.CheckItemSpec;

import java.util.*;
import java.util.stream.Collectors;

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
        DagDefinition withSettings(String mode, String job, Map<String,Object> context) {
            return new DagDefinition(version, nodes, edges, mode, job, context);
        }
        DagDefinition resolveInputs(Map<String, DagNode> inputs) {
            if (inputs.isEmpty()) return this;
            return new DagDefinition(version(),
                    safeNodes().stream().map(n -> inputs.getOrDefault(n.id(), n)).toList(),
                    edges(), engineMode(), jobMode(), blueGreenContext());
        }

        public List<DagNode> safeNodes() { return nodes != null ? nodes : List.of(); }
        public List<DagEdge> safeEdges() { return edges != null ? edges : List.of(); }
        public String safeEngineMode() { return engineMode == null || engineMode.isBlank() ? "AUTO" : engineMode.toUpperCase(); }
        public String safeJobMode() { return jobMode == null || jobMode.isBlank() ? null : jobMode.trim().toUpperCase(); }
        public Map<String, Object> safeBlueGreenContext() { return blueGreenContext != null ? blueGreenContext : Map.of(); }
    }

    public record NodeError(String nodeId, String nodeLabel, String field, String message) {}

    public record ValidationResult(boolean valid, List<NodeError> nodeErrors, List<String> graphErrors,
                                   String effectiveEngine, String routeReason, List<NodeError> previewErrors) {
        public ValidationResult(boolean valid, List<NodeError> nodeErrors, List<String> graphErrors) {
            this(valid, nodeErrors, graphErrors, null, null, List.of());
        }
    }

    public record ExecutionPlan(DagDefinition original, Map<String, DagNode> inputs, String jobMode,
                                ValidationResult validation, Map<String,List<CheckItemSpec>> gateRules) {
        public DagDefinition resolvedDag() {
            return original.resolveInputs(inputs);
        }

        public RunResult rejected(Long instanceId) {
            boolean previewOnly = validation.valid();
            var errors = previewOnly ? validation.previewErrors() : validation.nodeErrors();
            var messages = new ArrayList<>(validation.graphErrors());
            var failed = new ArrayList<NodeExecutionResult>();
            for (var node : original == null ? List.<DagNode>of() : original.safeNodes()) {
                String reason = errors.stream().filter(e -> Objects.equals(e.nodeId(), node.id()))
                        .map(NodeError::message).collect(Collectors.joining("；"));
                if (reason.isBlank()) continue;
                messages.add(node.label() + " (" + node.id() + ") " + reason);
                failed.add(new NodeExecutionResult(node.id(), node.label(), node.operatorKey(), "FAILED",
                        0, 0, 0, previewOnly ? "无法预运行" : "参数检查未通过", reason, List.of(), List.of()));
            }
            return new RunResult(instanceId, false, 0, String.join("；", messages), failed);
        }
    }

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
            List<Map<String, Object>> previewRows,
            Map<String, Object> metrics
    ) {
        public NodeExecutionResult(String nodeId, String nodeLabel, String operatorKey, String status, long inRows,
                                   long outRows, long durationMs, String log, String error, List<String> columns,
                                   List<Map<String,Object>> previewRows) {
            this(nodeId,nodeLabel,operatorKey,status,inRows,outRows,durationMs,log,error,columns,previewRows,Map.of());
        }
    }

    public record RunResult(
            Long instanceId,
            boolean success,
            long totalDurationMs,
            String errorMessage,
            List<NodeExecutionResult> nodes,
            String status,
            String flinkJobId,
            ValidationResult validation
    ) {
        public RunResult(Long instanceId, boolean success, long totalDurationMs, String errorMessage,
                         List<NodeExecutionResult> nodes, String status, String flinkJobId) {
            this(instanceId, success, totalDurationMs, errorMessage, nodes, status, flinkJobId, null);
        }
        public RunResult withValidation(ValidationResult checks) {
            return new RunResult(instanceId, success, totalDurationMs, errorMessage, nodes, status, flinkJobId, checks);
        }
        public RunResult(Long instanceId, boolean success, long totalDurationMs, String errorMessage, List<NodeExecutionResult> nodes) {
            this(instanceId, success, totalDurationMs, errorMessage, nodes, success ? "SUCCESS" : "FAILED", null);
        }
    }
}
