package com.datacollect.explore;

import com.datacollect.common.BusinessException;
import com.datacollect.graph.GraphAnalysisService;
import com.datacollect.ontology.OntologyObjectService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

@Service
public class ObjectExploreService {
    private final JdbcTemplate jdbc;
    private final OntologyObjectService objectService;
    private final GraphAnalysisService graphService;
    private final ObjectMapper objectMapper;

    public ObjectExploreService(JdbcTemplate jdbc, OntologyObjectService objectService,
                                GraphAnalysisService graphService, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectService = objectService;
        this.graphService = graphService;
        this.objectMapper = objectMapper;
    }

    /**
     * 2.8 (1)(3)(4) 全本体自由文本搜索 + 业务域/对象类型/关系范围限定 + 动态多层级过滤 + 排序分页 + 分面统计。
     */
    public Map<String, Object> search(Long ontologyId, Map<String, Object> req) {
        StringBuilder where = new StringBuilder(" WHERE oi.ontology_id = ? ");
        List<Object> params = new ArrayList<>();
        params.add(ontologyId);

        appendCommonWhere(req, where, params);

        // 分面统计（按对象类型）
        List<Map<String, Object>> facets = jdbc.queryForList(
                "SELECT ot.id AS object_type_id, ot.api_name, ot.display_name, ot.color, COUNT(oi.id) AS cnt " +
                "FROM ont_object_instance oi JOIN ont_object_type ot ON oi.object_type_id = ot.id " +
                where + " GROUP BY ot.id ORDER BY cnt DESC", params.toArray());

        Long total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ont_object_instance oi JOIN ont_object_type ot ON oi.object_type_id = ot.id " + where,
                Long.class, params.toArray());

        int page = req != null && req.get("page") != null ? Math.max(1, Integer.parseInt(req.get("page").toString())) : 1;
        int pageSize = req != null && req.get("pageSize") != null ? Math.min(200, Math.max(1, Integer.parseInt(req.get("pageSize").toString()))) : 20;

        String orderClause = " ORDER BY oi.updated_at DESC, oi.id DESC ";
        if (req != null && req.get("sortField") != null && !req.get("sortField").toString().isBlank()) {
            String sf = safeIdent(req.get("sortField").toString());
            String dir = "ASC".equalsIgnoreCase(String.valueOf(req.get("sortDir"))) ? "ASC" : "DESC";
            if ("title".equals(sf) || "pk_value".equals(sf) || "updated_at".equals(sf)) {
                orderClause = " ORDER BY oi." + sf + " " + dir + " ";
            } else {
                orderClause = " ORDER BY oi.props_json ->> '" + sf + "' " + dir + " NULLS LAST ";
            }
        }

        List<Object> qParams = new ArrayList<>(params);
        qParams.add(pageSize);
        qParams.add((page - 1) * pageSize);

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT oi.id, oi.ontology_id, oi.object_type_id, oi.pk_value, oi.title, oi.props_json, oi.tags_json, " +
                "oi.event_time, oi.created_at, oi.updated_at, " +
                "ot.api_name AS type_api, ot.display_name AS type_name, ot.category, ot.color, ot.icon " +
                "FROM ont_object_instance oi JOIN ont_object_type ot ON oi.object_type_id = ot.id " +
                where + orderClause + " LIMIT ? OFFSET ?", qParams.toArray());

        Set<String> availableFields = new LinkedHashSet<>();
        List<Map<String, Object>> records = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> item = new LinkedHashMap<>(r);
            Map<String, Object> props = parseMap(r.get("props_json"));
            availableFields.addAll(props.keySet());
            item.put("props", props);
            item.put("tags", parseStringList(r.get("tags_json")));
            item.remove("props_json");
            item.remove("tags_json");
            records.add(item);
        }

        return Map.of(
                "total", total == null ? 0L : total,
                "page", page,
                "pageSize", pageSize,
                "facets", facets,
                "availableFields", new ArrayList<>(availableFields),
                "records", records
        );
    }

    /**
     * 2.8 (2)(3) 可配置可视化探索聚合：支持柱状图、折线图、饼图、热力图。
     */
    public Map<String, Object> aggregateChart(Long ontologyId, Map<String, Object> req) {
        String chartType = req != null && req.get("chartType") != null ? req.get("chartType").toString().toLowerCase() : "bar";
        String dimField = req != null && req.get("dimField") != null && !req.get("dimField").toString().isBlank()
                ? req.get("dimField").toString().trim() : "_type_name";
        String dimField2 = req != null && req.get("dimField2") != null ? req.get("dimField2").toString().trim() : "";
        String aggOp = req != null && req.get("aggOp") != null ? req.get("aggOp").toString().toUpperCase() : "COUNT";
        String metricField = req != null && req.get("metricField") != null ? req.get("metricField").toString().trim() : "";

        StringBuilder where = new StringBuilder(" WHERE oi.ontology_id = ? ");
        List<Object> params = new ArrayList<>();
        params.add(ontologyId);
        appendCommonWhere(req, where, params);

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT oi.id, oi.pk_value, oi.title, oi.props_json, oi.tags_json, oi.event_time, " +
                "ot.display_name AS type_name, ot.category " +
                "FROM ont_object_instance oi JOIN ont_object_type ot ON oi.object_type_id = ot.id " +
                where + " LIMIT 1000", params.toArray());

        if ("heatmap".equals(chartType)) {
            String d2 = dimField2.isBlank() ? "_category" : dimField2;
            Set<String> xSet = new LinkedHashSet<>();
            Set<String> ySet = new LinkedHashSet<>();
            Map<String, List<Double>> bucket = new LinkedHashMap<>();
            for (Map<String, Object> r : rows) {
                Map<String, Object> props = parseMap(r.get("props_json"));
                String x = extractDimValue(r, props, dimField);
                String y = extractDimValue(r, props, d2);
                xSet.add(x);
                ySet.add(y);
                bucket.computeIfAbsent(x + "\u0000" + y, k -> new ArrayList<>()).add(extractMetric(props, metricField));
            }
            List<String> xCats = new ArrayList<>(xSet);
            List<String> yCats = new ArrayList<>(ySet);
            List<List<Object>> matrix = new ArrayList<>();
            for (int xi = 0; xi < xCats.size(); xi++) {
                for (int yi = 0; yi < yCats.size(); yi++) {
                    List<Double> vals = bucket.getOrDefault(xCats.get(xi) + "\u0000" + yCats.get(yi), List.of());
                    double v = vals.isEmpty() ? 0 : computeAgg(vals, aggOp);
                    matrix.add(List.of(xi, yi, Math.round(v * 100.0) / 100.0));
                }
            }
            return Map.of("chartType", "heatmap", "xAxis", xCats, "yAxis", yCats, "matrix", matrix);
        }

        Map<String, List<Double>> groups = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> props = parseMap(r.get("props_json"));
            String key = extractDimValue(r, props, dimField);
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(extractMetric(props, metricField));
        }

        List<Map<String, Object>> items = groups.entrySet().stream()
                .map(e -> Map.<String, Object>of(
                        "name", e.getKey(),
                        "value", Math.round(computeAgg(e.getValue(), aggOp) * 100.0) / 100.0
                ))
                .sorted((a, b) -> Double.compare(((Number) b.get("value")).doubleValue(), ((Number) a.get("value")).doubleValue()))
                .limit(30)
                .toList();

        return Map.of(
                "chartType", chartType,
                "dimField", dimField,
                "aggOp", aggOp,
                "items", items
        );
    }

    /**
     * 2.8 (5) 实体全息档案查看。
     */
    public Map<String, Object> getHolographicProfile(Long ontologyId, Long instanceId) {
        Map<String, Object> nb = graphService.getNodeNeighbors(ontologyId, instanceId);
        @SuppressWarnings("unchecked")
        Map<String, Object> node = (Map<String, Object>) nb.get("node");
        Long objectTypeId = ((Number) node.get("objectTypeId")).longValue();

        List<Map<String, Object>> otRows = jdbc.queryForList(
                "SELECT id, api_name, display_name, category, pk_property, title_property, properties_json FROM ont_object_type WHERE id = ?",
                objectTypeId);
        List<Map<String, Object>> schemaProps = otRows.isEmpty() ? List.of() : parseList(otRows.get(0).get("properties_json"));

        List<Map<String, Object>> recentLogs = jdbc.queryForList(
                "SELECT * FROM ont_sync_log WHERE ontology_id = ? AND target_kind = 'OBJECT' AND target_id = ? ORDER BY started_at DESC LIMIT 20",
                ontologyId, objectTypeId);

        // 关联最新轨迹与 MinIO 影像资料（直连一期 FileResourceService）
        List<Map<String, Object>> tracks = jdbc.queryForList(
                "SELECT lng, lat, altitude, speed, heading, recorded_at FROM ont_object_track WHERE instance_id = ? ORDER BY recorded_at DESC LIMIT 1",
                instanceId);
        List<Map<String, Object>> mediaFiles = jdbc.queryForList(
                "SELECT id, name AS file_name, file_type AS category, mime_type AS content_type, size_bytes AS file_size, created_at FROM ds_file_resource ORDER BY id DESC LIMIT 8");

        Map<String, Object> profile = new LinkedHashMap<>();
        profile.put("node", node);
        profile.put("schemaProperties", schemaProps);
        profile.put("entities", nb.get("entities"));
        profile.put("events", nb.get("events"));
        profile.put("documents", nb.get("documents"));
        profile.put("multimedia", nb.get("multimedia"));
        profile.put("recentLogs", recentLogs);
        profile.put("latestTrack", tracks.isEmpty() ? null : tracks.get(0));
        profile.put("mediaFiles", mediaFiles);
        return profile;
    }

    /**
     * 2.8 (5) 实体全息档案在线编辑与补充（统一经由 OntologyObjectService 写切面落库）。
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> updateHolographicProfile(Long ontologyId, Long instanceId, Map<String, Object> body) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT object_type_id, pk_value FROM ont_object_instance WHERE id = ? AND ontology_id = ?",
                instanceId, ontologyId);
        if (rows.isEmpty()) throw new BusinessException(404, "对象实例不存在: " + instanceId);
        Long objectTypeId = ((Number) rows.get(0).get("object_type_id")).longValue();
        String pkValue = String.valueOf(rows.get(0).get("pk_value"));

        String title = body.get("title") != null ? body.get("title").toString() : null;
        Map<String, Object> props = body.get("props") instanceof Map<?, ?> m ? castMap(m) : Map.of();
        List<String> tags = body.get("tags") instanceof List<?> l ? l.stream().map(Object::toString).toList() : List.of();

        return objectService.updateObject(ontologyId, objectTypeId, pkValue, title, props, tags, "MANUAL");
    }

    private void appendCommonWhere(Map<String, Object> req, StringBuilder where, List<Object> params) {
        if (req == null) return;
        if (req.get("groupId") != null && !req.get("groupId").toString().isBlank()) {
            where.append(" AND ot.group_id = ? ");
            params.add(Long.parseLong(req.get("groupId").toString()));
        }
        if (req.get("objectTypeId") != null && !req.get("objectTypeId").toString().isBlank()) {
            where.append(" AND oi.object_type_id = ? ");
            params.add(Long.parseLong(req.get("objectTypeId").toString()));
        }
        if (req.get("linkTypeId") != null && !req.get("linkTypeId").toString().isBlank()) {
            Long ltId = Long.parseLong(req.get("linkTypeId").toString());
            where.append(" AND EXISTS (SELECT 1 FROM ont_link_instance li WHERE li.ontology_id = oi.ontology_id AND li.link_type_id = ? AND (li.source_obj_id = oi.id OR li.target_obj_id = oi.id)) ");
            params.add(ltId);
        }
        if (req.get("keyword") != null && !req.get("keyword").toString().isBlank()) {
            String kw = "%" + req.get("keyword").toString().trim() + "%";
            where.append(" AND (oi.search_text ILIKE ? OR ot.display_name ILIKE ? OR EXISTS (" +
                    "SELECT 1 FROM ont_link_instance li JOIN ont_link_type lt ON li.link_type_id = lt.id " +
                    "WHERE li.ontology_id = oi.ontology_id AND (li.source_obj_id = oi.id OR li.target_obj_id = oi.id) AND lt.display_name ILIKE ?)) ");
            params.add(kw);
            params.add(kw);
            params.add(kw);
        }
        if (req.get("filters") instanceof List<?> filters) {
            for (Object fObj : filters) {
                if (!(fObj instanceof Map<?, ?> fm)) continue;
                String field = fm.get("field") == null ? "" : fm.get("field").toString().trim();
                String op = fm.get("op") == null ? "eq" : fm.get("op").toString().toLowerCase();
                Object val = fm.get("value");
                if (field.isBlank()) continue;

                String expr;
                if ("_type_name".equals(field)) expr = "ot.display_name";
                else if ("_category".equals(field)) expr = "ot.category";
                else if ("title".equals(field)) expr = "oi.title";
                else if ("pk_value".equals(field)) expr = "oi.pk_value";
                else expr = "oi.props_json ->> '" + safeIdent(field) + "'";

                switch (op) {
                    case "eq", "==" -> { where.append(" AND ").append(expr).append(" = ? "); params.add(val == null ? "" : val.toString()); }
                    case "ne", "!=" -> { where.append(" AND (").append(expr).append(" IS NULL OR ").append(expr).append(" <> ?) "); params.add(val == null ? "" : val.toString()); }
                    case "contains", "like" -> { where.append(" AND ").append(expr).append(" ILIKE ? "); params.add("%" + (val == null ? "" : val.toString()) + "%"); }
                    case "gt", ">" -> { where.append(" AND NULLIF(").append(expr).append(", '')::DOUBLE PRECISION > ? "); params.add(Double.parseDouble(String.valueOf(val))); }
                    case "gte", ">=" -> { where.append(" AND NULLIF(").append(expr).append(", '')::DOUBLE PRECISION >= ? "); params.add(Double.parseDouble(String.valueOf(val))); }
                    case "lt", "<" -> { where.append(" AND NULLIF(").append(expr).append(", '')::DOUBLE PRECISION < ? "); params.add(Double.parseDouble(String.valueOf(val))); }
                    case "lte", "<=" -> { where.append(" AND NULLIF(").append(expr).append(", '')::DOUBLE PRECISION <= ? "); params.add(Double.parseDouble(String.valueOf(val))); }
                    default -> {}
                }
            }
        }
    }

    private String extractDimValue(Map<String, Object> r, Map<String, Object> props, String dim) {
        if ("_type_name".equals(dim)) return String.valueOf(r.get("type_name"));
        if ("_category".equals(dim)) return String.valueOf(r.get("category"));
        if ("title".equals(dim)) return String.valueOf(r.get("title"));
        Object v = props.get(dim);
        return (v == null || v.toString().isBlank()) ? "(空)" : v.toString();
    }

    private double extractMetric(Map<String, Object> props, String metricField) {
        if (metricField == null || metricField.isBlank()) return 1.0;
        Object v = props.get(metricField);
        if (v == null) return 0.0;
        try { return Double.parseDouble(v.toString()); } catch (Exception e) { return 0.0; }
    }

    private double computeAgg(List<Double> vals, String op) {
        if (vals.isEmpty()) return 0.0;
        return switch (op) {
            case "SUM" -> vals.stream().mapToDouble(Double::doubleValue).sum();
            case "AVG" -> vals.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
            case "MAX" -> vals.stream().mapToDouble(Double::doubleValue).max().orElse(0.0);
            case "MIN" -> vals.stream().mapToDouble(Double::doubleValue).min().orElse(0.0);
            default -> vals.size();
        };
    }

    private String safeIdent(String s) {
        return s == null ? "" : s.replaceAll("[^a-zA-Z0-9_]", "");
    }

    private Map<String, Object> parseMap(Object o) {
        if (o == null) return new LinkedHashMap<>();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return new LinkedHashMap<>(); }
    }

    private List<Map<String, Object>> parseList(Object o) {
        if (o == null) return List.of();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); }
    }

    private List<String> parseStringList(Object o) {
        if (o == null) return List.of();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); }
    }

    private Map<String, Object> castMap(Map<?, ?> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }
}
