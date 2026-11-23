package com.datacollect.graph;

import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class GraphAnalysisService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    @Value("${dc.internal.python-service-url:http://localhost:18000}")
    private String pythonServiceUrl;

    @Value("${dc.internal.token:dc-internal-secret-2026}")
    private String internalToken;

    public GraphAnalysisService(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    /**
     * 加载初始子图（默认加载最多 60 个对象及其全部相互关系）。
     */
    public Map<String, Object> loadInitialGraph(Long ontologyId, Long objectTypeId, String keyword, int limit) {
        StringBuilder where = new StringBuilder(" WHERE oi.ontology_id = ? ");
        List<Object> params = new ArrayList<>();
        params.add(ontologyId);
        if (objectTypeId != null) {
            where.append(" AND oi.object_type_id = ? ");
            params.add(objectTypeId);
        }
        if (keyword != null && !keyword.isBlank()) {
            where.append(" AND oi.search_text ILIKE ? ");
            params.add("%" + keyword.trim() + "%");
        }
        params.add(Math.min(120, Math.max(10, limit)));

        List<Map<String, Object>> nodeRows = jdbc.queryForList(
                "SELECT oi.id, oi.object_type_id, oi.pk_value, oi.title, oi.props_json, oi.tags_json, oi.event_time, " +
                "ot.api_name AS type_api, ot.display_name AS type_name, ot.category, ot.color, ot.icon, ot.time_property " +
                "FROM ont_object_instance oi JOIN ont_object_type ot ON oi.object_type_id = ot.id " +
                where + " ORDER BY oi.id ASC LIMIT ?", params.toArray());

        List<Map<String, Object>> nodes = nodeRows.stream().map(this::toGraphNode).toList();
        Set<Long> nodeIds = nodeRows.stream().map(r -> ((Number) r.get("id")).longValue()).collect(Collectors.toSet());
        List<Map<String, Object>> edges = fetchEdgesBetween(ontologyId, nodeIds);

        return Map.of("nodes", nodes, "edges", edges);
    }

    /**
     * 对象过滤器检索 + 相同属性值聚合统计（2.7 (1)）。
     */
    public Map<String, Object> searchObjectsWithAggregation(Long ontologyId, Long objectTypeId, String keyword,
                                                            String propKey, String propVal, int limit) {
        StringBuilder where = new StringBuilder(" WHERE oi.ontology_id = ? ");
        List<Object> params = new ArrayList<>();
        params.add(ontologyId);
        if (objectTypeId != null) {
            where.append(" AND oi.object_type_id = ? ");
            params.add(objectTypeId);
        }
        if (keyword != null && !keyword.isBlank()) {
            where.append(" AND oi.search_text ILIKE ? ");
            params.add("%" + keyword.trim() + "%");
        }
        if (propKey != null && !propKey.isBlank() && propVal != null && !propVal.isBlank()) {
            where.append(" AND oi.props_json ->> ? ILIKE ? ");
            params.add(propKey.trim());
            params.add("%" + propVal.trim() + "%");
        }
        List<Object> qParams = new ArrayList<>(params);
        qParams.add(Math.min(100, Math.max(10, limit)));

        List<Map<String, Object>> nodeRows = jdbc.queryForList(
                "SELECT oi.id, oi.object_type_id, oi.pk_value, oi.title, oi.props_json, oi.tags_json, oi.event_time, " +
                "ot.api_name AS type_api, ot.display_name AS type_name, ot.category, ot.color, ot.icon, ot.time_property " +
                "FROM ont_object_instance oi JOIN ont_object_type ot ON oi.object_type_id = ot.id " +
                where + " ORDER BY oi.id DESC LIMIT ?", qParams.toArray());

        List<Map<String, Object>> nodes = nodeRows.stream().map(this::toGraphNode).toList();

        // 对结果集进行相同属性值聚合统计
        Map<String, Long> propValCounts = new LinkedHashMap<>();
        for (Map<String, Object> n : nodes) {
            @SuppressWarnings("unchecked")
            Map<String, Object> props = (Map<String, Object>) n.get("props");
            for (Map.Entry<String, Object> e : props.entrySet()) {
                if (e.getValue() == null || e.getValue().toString().isBlank()) continue;
                String k = e.getKey() + "=" + e.getValue();
                propValCounts.merge(k, 1L, Long::sum);
            }
        }
        List<Map<String, Object>> valueAgg = propValCounts.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .limit(25)
                .map(e -> {
                    int eq = e.getKey().indexOf('=');
                    return Map.<String, Object>of(
                            "propKey", e.getKey().substring(0, eq),
                            "propValue", e.getKey().substring(eq + 1),
                            "count", e.getValue()
                    );
                }).toList();

        return Map.of("nodes", nodes, "valueAggregations", valueAgg);
    }

    /**
     * 6 种对象扩线分析：ENTITY / EVENT / DOCUMENT / MULTIMEDIA / SAME_PROPERTY / ALL（2.7 (5)(9)）。
     */
    public Map<String, Object> expandNodes(Long ontologyId, List<Long> seedNodeIds, String mode,
                                           String propKey, String propValue) {
        if (seedNodeIds == null || seedNodeIds.isEmpty()) {
            return Map.of("nodes", List.of(), "edges", List.of());
        }
        String expandMode = (mode == null || mode.isBlank()) ? "ALL" : mode.toUpperCase();

        // 1. 关联属性扩线（按相同属性值扩展出实体对象，并生成虚拟属性关联边）
        if ("SAME_PROPERTY".equals(expandMode)) {
            return expandBySameProperty(ontologyId, seedNodeIds, propKey, propValue);
        }

        // 2. 关系扩线（ALL 或按目标类别 ENTITY / EVENT / DOCUMENT / MULTIMEDIA 过滤）
        String placeholders = seedNodeIds.stream().map(x -> "?").collect(Collectors.joining(","));
        List<Object> params = new ArrayList<>();
        params.add(ontologyId);
        params.addAll(seedNodeIds);
        params.addAll(seedNodeIds);

        List<Map<String, Object>> linkRows = jdbc.queryForList(
                "SELECT li.id, li.link_type_id, li.pk_value, li.source_obj_id, li.target_obj_id, li.props_json, " +
                "lt.api_name AS link_api, lt.display_name AS link_name, lt.direction " +
                "FROM ont_link_instance li JOIN ont_link_type lt ON li.link_type_id = lt.id " +
                "WHERE li.ontology_id = ? AND (li.source_obj_id IN (" + placeholders + ") OR li.target_obj_id IN (" + placeholders + "))",
                params.toArray());

        Set<Long> neighborIds = new LinkedHashSet<>();
        for (Map<String, Object> lr : linkRows) {
            neighborIds.add(((Number) lr.get("source_obj_id")).longValue());
            neighborIds.add(((Number) lr.get("target_obj_id")).longValue());
        }
        if (neighborIds.isEmpty()) {
            return Map.of("nodes", List.of(), "edges", List.of());
        }

        List<Map<String, Object>> allNodes = fetchNodesByIds(ontologyId, neighborIds);
        Set<Long> seedSet = new HashSet<>(seedNodeIds);

        // 若不是 ALL，仅保留种子节点 + 符合目标类别的邻居节点
        Set<Long> allowedIds = new LinkedHashSet<>(seedSet);
        List<Map<String, Object>> filteredNodes = new ArrayList<>();
        for (Map<String, Object> n : allNodes) {
            Long nid = ((Number) n.get("id")).longValue();
            String cat = String.valueOf(n.get("category")).toUpperCase();
            if (seedSet.contains(nid) || "ALL".equals(expandMode) || cat.equals(expandMode)) {
                allowedIds.add(nid);
                filteredNodes.add(n);
            }
        }

        List<Map<String, Object>> filteredEdges = linkRows.stream()
                .filter(lr -> allowedIds.contains(((Number) lr.get("source_obj_id")).longValue())
                        && allowedIds.contains(((Number) lr.get("target_obj_id")).longValue()))
                .map(this::toGraphEdge)
                .toList();

        return Map.of("nodes", filteredNodes, "edges", filteredEdges);
    }

    private Map<String, Object> expandBySameProperty(Long ontologyId, List<Long> seedNodeIds,
                                                     String propKey, String propValue) {
        List<Map<String, Object>> seeds = fetchNodesByIds(ontologyId, new LinkedHashSet<>(seedNodeIds));
        Map<String, List<Long>> kvToSeedIds = new LinkedHashMap<>();

        for (Map<String, Object> s : seeds) {
            Long sid = ((Number) s.get("id")).longValue();
            @SuppressWarnings("unchecked")
            Map<String, Object> props = (Map<String, Object>) s.get("props");
            if (propKey != null && !propKey.isBlank()) {
                Object val = (propValue != null && !propValue.isBlank()) ? propValue : props.get(propKey);
                if (val != null && !val.toString().isBlank()) {
                    kvToSeedIds.computeIfAbsent(propKey + "\u0000" + val, k -> new ArrayList<>()).add(sid);
                }
            } else {
                // 未指定属性名时，自动取种子节点的非空字符串属性（排除主键/时间）进行同值扩线
                for (Map.Entry<String, Object> e : props.entrySet()) {
                    if (e.getValue() != null && !e.getValue().toString().isBlank() && !e.getKey().endsWith("_time")) {
                        kvToSeedIds.computeIfAbsent(e.getKey() + "\u0000" + e.getValue(), k -> new ArrayList<>()).add(sid);
                    }
                }
            }
        }

        Map<Long, Map<String, Object>> foundNodes = new LinkedHashMap<>();
        List<Map<String, Object>> virtualEdges = new ArrayList<>();
        Set<String> edgeKeys = new HashSet<>();

        for (Map.Entry<String, List<Long>> entry : kvToSeedIds.entrySet()) {
            String[] parts = entry.getKey().split("\u0000", 2);
            String pk = parts[0];
            String pv = parts[1];
            List<Map<String, Object>> matched = jdbc.queryForList(
                    "SELECT oi.id, oi.object_type_id, oi.pk_value, oi.title, oi.props_json, oi.tags_json, oi.event_time, " +
                    "ot.api_name AS type_api, ot.display_name AS type_name, ot.category, ot.color, ot.icon, ot.time_property " +
                    "FROM ont_object_instance oi JOIN ont_object_type ot ON oi.object_type_id = ot.id " +
                    "WHERE oi.ontology_id = ? AND oi.props_json ->> ? = ? LIMIT 30",
                    ontologyId, pk, pv);
            for (Map<String, Object> row : matched) {
                Map<String, Object> node = toGraphNode(row);
                Long mid = ((Number) node.get("id")).longValue();
                foundNodes.putIfAbsent(mid, node);
                for (Long sid : entry.getValue()) {
                    if (sid.equals(mid)) continue;
                    String ek = Math.min(sid, mid) + "-" + Math.max(sid, mid) + "-" + pk;
                    if (edgeKeys.add(ek)) {
                        virtualEdges.add(Map.of(
                                "id", "prop-" + ek,
                                "source", String.valueOf(sid),
                                "target", String.valueOf(mid),
                                "linkTypeApi", "SAME_PROP_" + pk,
                                "linkTypeName", "同属性: " + pk + "=" + pv,
                                "direction", "UNDIRECTED",
                                "virtual", true,
                                "props", Map.of("property", pk, "value", pv)
                        ));
                    }
                }
            }
        }

        return Map.of("nodes", new ArrayList<>(foundNodes.values()), "edges", virtualEdges);
    }

    /**
     * 获取单个实体的详情及分类关联信息（关联实体、关联事件、关联文档、关联多媒体，2.7 (3)）。
     */
    public Map<String, Object> getNodeNeighbors(Long ontologyId, Long nodeId) {
        List<Map<String, Object>> nodes = fetchNodesByIds(ontologyId, Set.of(nodeId));
        if (nodes.isEmpty()) throw new BusinessException(404, "节点不存在: " + nodeId);
        Map<String, Object> node = nodes.get(0);

        List<Map<String, Object>> links = jdbc.queryForList(
                "SELECT li.id AS link_id, lt.display_name AS link_name, lt.api_name AS link_api, " +
                "CASE WHEN li.source_obj_id = ? THEN li.target_obj_id ELSE li.source_obj_id END AS other_id, " +
                "CASE WHEN li.source_obj_id = ? THEN 'OUT' ELSE 'IN' END AS rel_dir " +
                "FROM ont_link_instance li JOIN ont_link_type lt ON li.link_type_id = lt.id " +
                "WHERE li.ontology_id = ? AND (li.source_obj_id = ? OR li.target_obj_id = ?)",
                nodeId, nodeId, ontologyId, nodeId, nodeId);

        Set<Long> otherIds = links.stream().map(r -> ((Number) r.get("other_id")).longValue()).collect(Collectors.toSet());
        Map<Long, Map<String, Object>> otherMap = fetchNodesByIds(ontologyId, otherIds).stream()
                .collect(Collectors.toMap(n -> ((Number) n.get("id")).longValue(), n -> n));

        List<Map<String, Object>> entities = new ArrayList<>();
        List<Map<String, Object>> events = new ArrayList<>();
        List<Map<String, Object>> documents = new ArrayList<>();
        List<Map<String, Object>> multimedia = new ArrayList<>();

        for (Map<String, Object> l : links) {
            Long oid = ((Number) l.get("other_id")).longValue();
            Map<String, Object> other = otherMap.get(oid);
            if (other == null) continue;
            Map<String, Object> item = new LinkedHashMap<>(other);
            item.put("linkName", l.get("link_name"));
            item.put("relDir", l.get("rel_dir"));
            String cat = String.valueOf(other.get("category")).toUpperCase();
            switch (cat) {
                case "EVENT" -> events.add(item);
                case "DOCUMENT" -> documents.add(item);
                case "MULTIMEDIA" -> multimedia.add(item);
                default -> entities.add(item);
            }
        }

        return Map.of(
                "node", node,
                "entities", entities,
                "events", events,
                "documents", documents,
                "multimedia", multimedia
        );
    }

    /**
     * 调用 Python 引擎执行 5 大关联分析算法模型（2.7 (15)）。
     */
    public Map<String, Object> runAlgorithm(String algorithm, List<Map<String, Object>> nodes, List<Map<String, Object>> edges) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(pythonServiceUrl + "/internal/graph/algorithm"))
                    .header("Content-Type", "application/json")
                    .header("X-Internal-Token", internalToken)
                    .timeout(Duration.ofSeconds(20))
                    .POST(HttpRequest.BodyPublishers.ofString(toJson(Map.of(
                            "algorithm", algorithm,
                            "nodes", nodes == null ? List.of() : nodes,
                            "edges", edges == null ? List.of() : edges
                    ))))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 400) {
                throw new BusinessException("图算法计算失败: " + resp.body());
            }
            return objectMapper.readValue(resp.body(), new TypeReference<>() {});
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("调用图算法服务失败: " + e.getMessage());
        }
    }

    private List<Map<String, Object>> fetchNodesByIds(Long ontologyId, Set<Long> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        String ph = ids.stream().map(x -> "?").collect(Collectors.joining(","));
        List<Object> params = new ArrayList<>();
        params.add(ontologyId);
        params.addAll(ids);
        return jdbc.queryForList(
                "SELECT oi.id, oi.object_type_id, oi.pk_value, oi.title, oi.props_json, oi.tags_json, oi.event_time, " +
                "ot.api_name AS type_api, ot.display_name AS type_name, ot.category, ot.color, ot.icon, ot.time_property " +
                "FROM ont_object_instance oi JOIN ont_object_type ot ON oi.object_type_id = ot.id " +
                "WHERE oi.ontology_id = ? AND oi.id IN (" + ph + ")", params.toArray()
        ).stream().map(this::toGraphNode).toList();
    }

    private List<Map<String, Object>> fetchEdgesBetween(Long ontologyId, Set<Long> nodeIds) {
        if (nodeIds == null || nodeIds.isEmpty()) return List.of();
        String ph = nodeIds.stream().map(x -> "?").collect(Collectors.joining(","));
        List<Object> params = new ArrayList<>();
        params.add(ontologyId);
        params.addAll(nodeIds);
        params.addAll(nodeIds);
        return jdbc.queryForList(
                "SELECT li.id, li.link_type_id, li.pk_value, li.source_obj_id, li.target_obj_id, li.props_json, " +
                "lt.api_name AS link_api, lt.display_name AS link_name, lt.direction " +
                "FROM ont_link_instance li JOIN ont_link_type lt ON li.link_type_id = lt.id " +
                "WHERE li.ontology_id = ? AND li.source_obj_id IN (" + ph + ") AND li.target_obj_id IN (" + ph + ")",
                params.toArray()
        ).stream().map(this::toGraphEdge).toList();
    }

    private Map<String, Object> toGraphNode(Map<String, Object> r) {
        Map<String, Object> props = parseMap(r.get("props_json"));
        String eventTime = r.get("event_time") != null ? r.get("event_time").toString() : null;
        if (eventTime == null && r.get("time_property") != null) {
            Object tv = props.get(r.get("time_property").toString());
            if (tv != null) eventTime = tv.toString();
        }
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", ((Number) r.get("id")).longValue());
        n.put("nodeKey", String.valueOf(r.get("id")));
        n.put("objectTypeId", ((Number) r.get("object_type_id")).longValue());
        n.put("typeApi", r.get("type_api"));
        n.put("typeName", r.get("type_name"));
        n.put("category", r.get("category"));
        n.put("pkValue", r.get("pk_value"));
        n.put("title", r.get("title"));
        n.put("color", r.get("color") != null ? r.get("color") : "#0F4C81");
        n.put("icon", r.get("icon") != null ? r.get("icon") : "cube");
        n.put("eventTime", eventTime);
        n.put("props", props);
        n.put("tags", parseStringList(r.get("tags_json")));
        return n;
    }

    private Map<String, Object> toGraphEdge(Map<String, Object> r) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("id", "e-" + r.get("id"));
        e.put("source", String.valueOf(r.get("source_obj_id")));
        e.put("target", String.valueOf(r.get("target_obj_id")));
        e.put("linkTypeId", ((Number) r.get("link_type_id")).longValue());
        e.put("linkTypeApi", r.get("link_api"));
        e.put("linkTypeName", r.get("link_name"));
        e.put("direction", r.get("direction"));
        e.put("pkValue", r.get("pk_value"));
        e.put("props", parseMap(r.get("props_json")));
        return e;
    }

    private String toJson(Object o) {
        try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "{}"; }
    }

    private Map<String, Object> parseMap(Object o) {
        if (o == null) return new LinkedHashMap<>();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return new LinkedHashMap<>(); }
    }

    private List<String> parseStringList(Object o) {
        if (o == null) return List.of();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); }
    }
}
