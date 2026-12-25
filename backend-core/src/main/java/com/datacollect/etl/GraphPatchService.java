package com.datacollect.etl;

import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

/**
 * 结构化 DAG 创建与局部改图服务（P08: etl_new_dag / etl_apply_patch）。
 * 维护按 owner 隔离的 dagRef 副本存储（写时复制），供校验、预览、创建与更新工具引用。
 */
@Service
public class GraphPatchService {

    private static final int MAX_DAGS = 500;

    private record DagEntry(Long ownerId, Map<String, Object> dag, long revision, Instant updatedAt) {}

    private final DagValidator dagValidator;
    private final ObjectMapper objectMapper;
    private final Map<String, DagEntry> store = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, DagEntry> eldest) {
                    return size() > MAX_DAGS;
                }
            }
    );

    public GraphPatchService(DagValidator dagValidator, ObjectMapper objectMapper) {
        this.dagValidator = dagValidator;
        this.objectMapper = objectMapper;
    }

    /**
     * 按 mcp-tools.json 契约创建 owner 隔离的 DAG 草稿并返回 dagRef。
     */
    public Map<String, Object> create(Long ownerId, List<?> nodes, List<?> edges) {
        Map<String, Object> dag = new LinkedHashMap<>();
        dag.put("version", "1.0");
        dag.put("nodes", copyList(nodes));
        dag.put("edges", copyList(edges));
        String dagRef = putEntry(ownerId, dag, 1L);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dagRef", dagRef);
        out.put("revision", 1L);
        out.put("nodeCount", ((List<?>) dag.get("nodes")).size());
        out.put("edgeCount", ((List<?>) dag.get("edges")).size());
        out.put("dag", dag);
        out.put("persisted", false);
        return out;
    }

    public Map<String, Object> create(String name, String description, Map<String, Object> initial) {
        Map<String, Object> dag = new LinkedHashMap<>();
        dag.put("version", "1.0");
        dag.put("name", name == null || name.isBlank() ? "新建流程草稿" : name.trim());
        dag.put("description", description == null ? "" : description.trim());
        dag.put("nodes", initial != null && initial.get("nodes") instanceof List<?> nl
                ? copyList(nl) : new ArrayList<>());
        dag.put("edges", initial != null && initial.get("edges") instanceof List<?> el
                ? copyList(el) : new ArrayList<>());
        return Map.of("dag", dag, "persisted", false);
    }

    /**
     * 在副本上应用结构化变更，返回新的 dagRef（不破坏旧版本引用）。
     */
    public Map<String, Object> apply(Long ownerId, String dagRef, List<Map<String, Object>> changes) {
        return apply(ownerId, dagRef, changes, null);
    }

    public Map<String, Object> apply(Long ownerId, String dagRef, List<Map<String, Object>> changes, Long expectedRevision) {
        DagEntry entry = requireEntry(ownerId, dagRef);
        if (expectedRevision != null && entry.revision() != expectedRevision) {
            throw new BusinessException(409, "DAG 草稿版本已变化（当前版本 " + entry.revision() + "），请重读最新 dagRef 后再修改");
        }
        Map<String, Object> patched = apply(entry.dag(), changes);
        @SuppressWarnings("unchecked")
        Map<String, Object> newDag = (Map<String, Object>) patched.get("dag");
        long nextRevision = entry.revision() + 1;
        String newDagRef = putEntry(ownerId, newDag, nextRevision);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dagRef", newDagRef);
        out.put("previousDagRef", dagRef);
        out.put("revision", nextRevision);
        out.put("appliedOps", patched.get("appliedOps"));
        out.put("nodeCount", newDag.get("nodes") instanceof List<?> nl ? nl.size() : 0);
        out.put("edgeCount", newDag.get("edges") instanceof List<?> el ? el.size() : 0);
        out.put("dag", newDag);
        out.put("persisted", false);
        return out;
    }

    public Map<String, Object> resolveRaw(Long ownerId, String dagRef) {
        return requireEntry(ownerId, dagRef).dag();
    }

    private DagEntry requireEntry(Long ownerId, String dagRef) {
        if (dagRef == null || dagRef.isBlank()) {
            throw new BusinessException(400, "缺少必填参数: dagRef");
        }
        DagEntry entry = store.get(dagRef.trim());
        if (entry == null) {
            throw new BusinessException(404, "DAG 引用不存在或已过期: " + dagRef);
        }
        if (ownerId != null && entry.ownerId() != null && !Objects.equals(entry.ownerId(), ownerId)) {
            throw new BusinessException(403, "无权访问该 DAG 引用: " + dagRef);
        }
        return entry;
    }

    public String snapshot(Long ownerId, DagModels.DagDefinition dag) {
        if (dag.nodes() == null || dag.edges() == null) {
            throw new BusinessException(400, "画布缺少节点或边");
        }
        Map<String, Object> snapshot = objectMapper.convertValue(dag,
                new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        synchronized (store) {
            for (var entry : store.entrySet()) {
                DagEntry previous = entry.getValue();
                if (Objects.equals(ownerId, previous.ownerId()) && previous.dag().equals(snapshot)) {
                    return entry.getKey();
                }
            }
            return putEntry(ownerId, snapshot, 1L);
        }
    }

    public DagModels.DagDefinition resolveDag(Long ownerId, String dagRef) {
        Map<String, Object> raw = normalizeDagPorts(resolveRaw(ownerId, dagRef));
        return objectMapper.convertValue(raw, DagModels.DagDefinition.class);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> normalizeDagPorts(Map<String, Object> raw) {
        if (raw == null) return Map.of();
        Object edgesObj = raw.get("edges");
        if (!(edgesObj instanceof List<?> rawEdges) || rawEdges.isEmpty()) {
            return raw;
        }
        Map<String, Object> copy = deepCopyMap(raw);
        List<Object> normalizedEdges = new ArrayList<>(rawEdges.size());
        for (Object item : rawEdges) {
            if (item instanceof Map<?, ?> m) {
                Map<String, Object> edge = deepCopyMap((Map<String, Object>) m);
                normalizeEdgePort(edge, "sourcePort");
                normalizeEdgePort(edge, "targetPort");
                normalizedEdges.add(edge);
            } else {
                normalizedEdges.add(item);
            }
        }
        copy.put("edges", normalizedEdges);
        return copy;
    }

    private static void normalizeEdgePort(Map<String, Object> edge, String key) {
        if (!edge.containsKey(key)) return;
        Object val = edge.get(key);
        if (val == null) return;
        if (val instanceof Map<?, ?> map && map.isEmpty()) {
            edge.put(key, null);
        } else if (val instanceof String s && s.isBlank()) {
            edge.put(key, null);
        } else if (!(val instanceof String)) {
            edge.put(key, null);
        }
    }

    private String putEntry(Long ownerId, Map<String, Object> dag, long revision) {
        String dagRef = "dag:" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        store.put(dagRef, new DagEntry(ownerId, deepCopyMap(dag), revision, Instant.now()));
        return dagRef;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> apply(Map<String, Object> baseDag, List<Map<String, Object>> ops) {
        if (baseDag == null) {
            throw new BusinessException(400, "缺少待修改的 dag 对象");
        }
        List<Map<String, Object>> nodes = new ArrayList<>();
        if (baseDag.get("nodes") instanceof List<?> rawNodes) {
            for (Object n : rawNodes) {
                if (n instanceof Map<?, ?> m) nodes.add(deepCopyMap((Map<String, Object>) m));
            }
        }
        List<Map<String, Object>> edges = new ArrayList<>();
        if (baseDag.get("edges") instanceof List<?> rawEdges) {
            for (Object e : rawEdges) {
                if (e instanceof Map<?, ?> m) edges.add(deepCopyMap((Map<String, Object>) m));
            }
        }

        int applied = 0;
        for (Map<String, Object> op : (ops == null ? List.<Map<String, Object>>of() : ops)) {
            Object rawKind = op.getOrDefault("op", op.getOrDefault("action", op.getOrDefault("type", "")));
            String kind = String.valueOf(rawKind).trim().toLowerCase(Locale.ROOT);
            switch (kind) {
                case "add_node" -> {
                    Map<String, Object> node = op.get("node") instanceof Map<?, ?> m
                            ? deepCopyMap((Map<String, Object>) m) : null;
                    if (node == null || node.get("id") == null) throw new BusinessException(400, "add_node 缺少 node.id");
                    String nid = String.valueOf(node.get("id"));
                    nodes.removeIf(n -> nid.equals(String.valueOf(n.get("id"))));
                    nodes.add(node);
                    applied++;
                }
                case "update_node" -> {
                    String nid = String.valueOf(op.getOrDefault("nodeId", op.getOrDefault("id", "")));
                    Map<String, Object> patch = op.get("patch") instanceof Map<?, ?> m
                            ? (Map<String, Object>) m : Map.of();
                    boolean found = false;
                    for (Map<String, Object> n : nodes) {
                        if (nid.equals(String.valueOf(n.get("id")))) {
                            n.putAll(deepCopyMap(patch));
                            found = true;
                            break;
                        }
                    }
                    if (!found) throw new BusinessException(404, "未找到待更新节点: " + nid);
                    applied++;
                }
                case "remove_node" -> {
                    String nid = String.valueOf(op.getOrDefault("nodeId", op.getOrDefault("id", "")));
                    nodes.removeIf(n -> nid.equals(String.valueOf(n.get("id"))));
                    edges.removeIf(e -> nid.equals(String.valueOf(e.get("source"))) || nid.equals(String.valueOf(e.get("target"))));
                    applied++;
                }
                case "add_edge" -> {
                    Map<String, Object> edge = op.get("edge") instanceof Map<?, ?> m
                            ? deepCopyMap((Map<String, Object>) m) : null;
                    if (edge == null || edge.get("source") == null || edge.get("target") == null) {
                        throw new BusinessException(400, "add_edge 缺少 source/target");
                    }
                    edges.add(edge);
                    applied++;
                }
                case "remove_edge" -> {
                    String src = String.valueOf(op.getOrDefault("source", ""));
                    String tgt = String.valueOf(op.getOrDefault("target", ""));
                    edges.removeIf(e -> src.equals(String.valueOf(e.get("source"))) && tgt.equals(String.valueOf(e.get("target"))));
                    applied++;
                }
                default -> throw new BusinessException(400, "不支持的补丁操作: " + kind);
            }
        }

        Map<String, Object> updated = deepCopyMap(baseDag);
        updated.put("nodes", nodes);
        updated.put("edges", edges);
        return Map.of("dag", updated, "appliedOps", applied, "persisted", false);
    }

    @SuppressWarnings("unchecked")
    private List<Object> copyList(List<?> src) {
        if (src == null) return new ArrayList<>();
        List<Object> out = new ArrayList<>(src.size());
        for (Object item : src) {
            if (item instanceof Map<?, ?> m) {
                out.add(deepCopyMap((Map<String, Object>) m));
            } else {
                out.add(item);
            }
        }
        return out;
    }

    private Map<String, Object> deepCopyMap(Map<String, Object> src) {
        return objectMapper.convertValue(src, Map.class);
    }
}
