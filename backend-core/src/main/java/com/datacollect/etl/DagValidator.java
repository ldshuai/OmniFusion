package com.datacollect.etl;

import org.springframework.stereotype.Component;

import java.util.*;

import static com.datacollect.etl.DagModels.*;
import static com.datacollect.etl.EtlOperatorMeta.*;

@Component
public class DagValidator {
    private final OperatorRegistry registry;

    public DagValidator(OperatorRegistry registry) {
        this.registry = registry;
    }

    public ValidationResult validate(DagDefinition dag) {
        List<NodeError> nodeErrors = new ArrayList<>();
        List<String> graphErrors = new ArrayList<>();

        if (dag == null || dag.safeNodes().isEmpty()) {
            graphErrors.add("画布为空，请至少添加一个算子节点");
            return new ValidationResult(false, nodeErrors, graphErrors);
        }

        Map<String, DagNode> nodeMap = new LinkedHashMap<>();
        Map<String, Integer> inDegree = new HashMap<>();
        Map<String, List<String>> adj = new HashMap<>();

        for (DagNode node : dag.safeNodes()) {
            if (node.id() == null || node.id().isBlank()) {
                graphErrors.add("存在缺少 ID 的节点");
                continue;
            }
            if (nodeMap.containsKey(node.id())) {
                graphErrors.add("存在重复节点 ID: " + node.id());
                continue;
            }
            nodeMap.put(node.id(), node);
            inDegree.put(node.id(), 0);
            adj.put(node.id(), new ArrayList<>());

            Optional<OperatorDef> defOpt = registry.find(node.operatorKey());
            if (defOpt.isEmpty()) {
                nodeErrors.add(new NodeError(node.id(), node.label(), "operatorKey", "未知算子类型: " + node.operatorKey()));
                continue;
            }
            OperatorDef def = defOpt.get();
            Map<String, Object> params = node.safeParams();
            for (ParamField field : def.paramSchema()) {
                if (field.required()) {
                    Object v = params.get(field.name());
                    if (v == null || v.toString().isBlank()) {
                        nodeErrors.add(new NodeError(node.id(), node.label(), field.name(),
                                "必填参数 [" + field.label() + "] 不能为空"));
                    }
                }
            }
        }

        for (DagEdge edge : dag.safeEdges()) {
            if (!nodeMap.containsKey(edge.source()) || !nodeMap.containsKey(edge.target())) {
                graphErrors.add("连线引用了不存在的节点: " + edge.source() + " -> " + edge.target());
                continue;
            }
            if (edge.source().equals(edge.target())) {
                graphErrors.add("节点不能自环连线: " + edge.source());
                continue;
            }
            adj.get(edge.source()).add(edge.target());
            inDegree.put(edge.target(), inDegree.get(edge.target()) + 1);
        }

        // 检查非输入节点的上游连接数
        for (DagNode node : nodeMap.values()) {
            Optional<OperatorDef> defOpt = registry.find(node.operatorKey());
            if (defOpt.isPresent()) {
                int requiredIn = defOpt.get().inPorts();
                int actualIn = inDegree.getOrDefault(node.id(), 0);
                if (requiredIn > 0 && actualIn < requiredIn) {
                    nodeErrors.add(new NodeError(node.id(), node.label(), "_input",
                            "需要至少 " + requiredIn + " 个上游输入连线，当前为 " + actualIn));
                }
            }
        }

        // Kahn 拓扑排序检测环路
        Queue<String> q = new LinkedList<>();
        Map<String, Integer> degCopy = new HashMap<>(inDegree);
        for (var e : degCopy.entrySet()) {
            if (e.getValue() == 0) q.add(e.getKey());
        }
        int visited = 0;
        while (!q.isEmpty()) {
            String cur = q.poll();
            visited++;
            for (String nxt : adj.getOrDefault(cur, List.of())) {
                int nd = degCopy.get(nxt) - 1;
                degCopy.put(nxt, nd);
                if (nd == 0) q.add(nxt);
            }
        }
        if (visited < nodeMap.size()) {
            graphErrors.add("流程图中存在循环依赖（环路），请检查连线方向");
        }

        boolean valid = nodeErrors.isEmpty() && graphErrors.isEmpty();
        return new ValidationResult(valid, nodeErrors, graphErrors);
    }

    public List<DagNode> topologicalOrder(DagDefinition dag) {
        Map<String, DagNode> nodeMap = new LinkedHashMap<>();
        Map<String, Integer> inDegree = new HashMap<>();
        Map<String, List<String>> adj = new HashMap<>();
        for (DagNode n : dag.safeNodes()) {
            nodeMap.put(n.id(), n);
            inDegree.put(n.id(), 0);
            adj.put(n.id(), new ArrayList<>());
        }
        for (DagEdge e : dag.safeEdges()) {
            if (nodeMap.containsKey(e.source()) && nodeMap.containsKey(e.target())) {
                adj.get(e.source()).add(e.target());
                inDegree.put(e.target(), inDegree.get(e.target()) + 1);
            }
        }
        Queue<String> q = new LinkedList<>();
        for (var e : inDegree.entrySet()) {
            if (e.getValue() == 0) q.add(e.getKey());
        }
        List<DagNode> order = new ArrayList<>();
        while (!q.isEmpty()) {
            String cur = q.poll();
            order.add(nodeMap.get(cur));
            for (String nxt : adj.get(cur)) {
                int nd = inDegree.get(nxt) - 1;
                inDegree.put(nxt, nd);
                if (nd == 0) q.add(nxt);
            }
        }
        return order;
    }
}
