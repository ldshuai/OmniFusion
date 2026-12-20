package com.datacollect.gis;

import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

@Service
@Order(112)
public class GisWorkspaceService implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(GisWorkspaceService.class);

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public GisWorkspaceService(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    @Override
    public void run(ApplicationArguments args) {
        seedSampleScenarioAndGroup();
    }

    public void seedSampleScenarioAndGroup() {
        try {
            List<Map<String, Object>> onts = jdbc.queryForList("SELECT id FROM ws_workspace WHERE code = 'maritime_air_kg'");
            if (onts.isEmpty()) return;
            Long ontId = ((Number) onts.get(0).get("id")).longValue();

            Integer wgCnt = jdbc.queryForObject("SELECT COUNT(*) FROM gis_watch_group WHERE workspace_id = ?", Integer.class, ontId);
            if (wgCnt == null || wgCnt == 0) {
                List<Long> topIds = jdbc.queryForList(
                        "SELECT id FROM ws_object_instance WHERE workspace_id = ? AND geom IS NOT NULL ORDER BY id ASC LIMIT 3",
                        Long.class, ontId);
                jdbc.update(
                        "INSERT INTO gis_watch_group (workspace_id, name, color, instance_ids_json, created_by) VALUES (?, '重点巡航编队', '#DC2626', CAST(? AS JSONB), 1)",
                        ontId, toJson(topIds));
            }

            Integer scCnt = jdbc.queryForObject("SELECT COUNT(*) FROM gis_scenario WHERE workspace_id = ?", Integer.class, ontId);
            if (scCnt == null || scCnt == 0) {
                List<Long> drawIds = jdbc.queryForList("SELECT id FROM gis_drawing WHERE workspace_id = ? ORDER BY id ASC", Long.class, ontId);
                Map<String, Object> camera = Map.of(
                        "lng", 122.4, "lat", 27.6, "height", 1200000,
                        "heading", 0, "pitch", -65, "roll", 0, "sceneMode", "3D");
                Map<String, Object> styles = Map.of("baseMap", "satellite", "globalIconsVisible", true);
                jdbc.update(
                        "INSERT INTO gis_scenario (workspace_id, name, description, keywords, camera_json, filter_json, entity_styles_json, drawing_ids_json, created_by) " +
                        "VALUES (?, '东海联合作业态势专题', '保存东海海域舰船与空中飞行器实时态势视角与敏感监测区围栏', '东海,舰船,巡航', CAST(? AS JSONB), CAST('{}' AS JSONB), CAST(? AS JSONB), CAST(? AS JSONB), 1)",
                        ontId, toJson(camera), toJson(styles), toJson(drawIds));
            }
        } catch (Exception e) {
            log.warn("初始化示例关注分组/专题情势跳过: {}", e.getMessage());
        }
    }

    // ==================== 3.3 轨迹查询与热力图 ====================
    public Map<String, Object> queryTracks(Long ontologyId, List<Long> instanceIds, String startTime, String endTime) {
        StringBuilder where = new StringBuilder(" WHERE t.workspace_id = ? ");
        List<Object> params = new ArrayList<>();
        params.add(ontologyId);
        if (instanceIds != null && !instanceIds.isEmpty()) {
            String ph = instanceIds.stream().map(x -> "?").collect(Collectors.joining(","));
            where.append(" AND t.instance_id IN (").append(ph).append(") ");
            params.addAll(instanceIds);
        }
        if (startTime != null && !startTime.isBlank()) {
            where.append(" AND t.recorded_at >= CAST(? AS TIMESTAMPTZ) ");
            params.add(startTime);
        }
        if (endTime != null && !endTime.isBlank()) {
            where.append(" AND t.recorded_at <= CAST(? AS TIMESTAMPTZ) ");
            params.add(endTime);
        }

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT t.id, t.instance_id, t.pk_value, t.lng, t.lat, t.altitude, t.speed, t.heading, t.recorded_at, " +
                "oi.title, ot.display_name AS type_name, ot.color " +
                "FROM ws_object_track t " +
                "JOIN ws_object_instance oi ON t.instance_id = oi.id " +
                "JOIN ws_object_type ot ON t.object_type_id = ot.id " +
                where + " ORDER BY t.recorded_at ASC LIMIT 3000", params.toArray());

        Map<Long, Map<String, Object>> grouped = new LinkedHashMap<>();
        String minTime = null;
        String maxTime = null;
        for (Map<String, Object> r : rows) {
            Long instId = ((Number) r.get("instance_id")).longValue();
            String ts = r.get("recorded_at").toString();
            if (minTime == null) minTime = ts;
            maxTime = ts;

            Map<String, Object> target = grouped.computeIfAbsent(instId, k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("instanceId", instId);
                m.put("pkValue", r.get("pk_value"));
                m.put("title", r.get("title"));
                m.put("typeName", r.get("type_name"));
                m.put("color", r.get("color"));
                m.put("points", new ArrayList<Map<String, Object>>());
                return m;
            });
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> pts = (List<Map<String, Object>>) target.get("points");
            pts.add(Map.of(
                    "lng", r.get("lng"),
                    "lat", r.get("lat"),
                    "altitude", r.get("altitude"),
                    "speed", r.get("speed"),
                    "heading", r.get("heading"),
                    "time", ts
            ));
        }

        return Map.of(
                "tracks", new ArrayList<>(grouped.values()),
                "totalPoints", rows.size(),
                "minTime", minTime == null ? "" : minTime,
                "maxTime", maxTime == null ? "" : maxTime
        );
    }

    public Map<String, Object> getTrackHeatmap(Long ontologyId, String startTime, String endTime) {
        StringBuilder where = new StringBuilder(" WHERE workspace_id = ? ");
        List<Object> params = new ArrayList<>();
        params.add(ontologyId);
        if (startTime != null && !startTime.isBlank()) {
            where.append(" AND recorded_at >= CAST(? AS TIMESTAMPTZ) ");
            params.add(startTime);
        }
        if (endTime != null && !endTime.isBlank()) {
            where.append(" AND recorded_at <= CAST(? AS TIMESTAMPTZ) ");
            params.add(endTime);
        }
        List<Map<String, Object>> pts = jdbc.queryForList(
                "SELECT ROUND(lng::numeric, 2)::DOUBLE PRECISION AS lng, ROUND(lat::numeric, 2)::DOUBLE PRECISION AS lat, COUNT(*) AS weight " +
                "FROM ws_object_track" + where + " GROUP BY 1, 2 ORDER BY weight DESC LIMIT 1000", params.toArray());
        if (pts.isEmpty()) {
            return Map.of("points", List.of(), "bounds", Map.of("minLng", 118, "maxLng", 125, "minLat", 23, "maxLat", 31));
        }
        double minLng = pts.stream().mapToDouble(p -> ((Number) p.get("lng")).doubleValue()).min().orElse(118);
        double maxLng = pts.stream().mapToDouble(p -> ((Number) p.get("lng")).doubleValue()).max().orElse(125);
        double minLat = pts.stream().mapToDouble(p -> ((Number) p.get("lat")).doubleValue()).min().orElse(23);
        double maxLat = pts.stream().mapToDouble(p -> ((Number) p.get("lat")).doubleValue()).max().orElse(31);
        return Map.of(
                "points", pts,
                "bounds", Map.of("minLng", minLng - 0.5, "maxLng", maxLng + 0.5, "minLat", minLat - 0.5, "maxLat", maxLat + 0.5)
        );
    }

    // ==================== 3.4 多级嵌套布尔查询 + 空间围栏过滤 + 态势统计 ====================
    public Map<String, Object> multiDimQuery(Long ontologyId, Map<String, Object> body) {
        StringBuilder where = new StringBuilder(" WHERE oi.workspace_id = ? AND oi.geom IS NOT NULL ");
        List<Object> params = new ArrayList<>();
        params.add(ontologyId);

        if (body != null && body.get("keyword") != null && !body.get("keyword").toString().isBlank()) {
            where.append(" AND oi.search_text ILIKE ? ");
            params.add("%" + body.get("keyword").toString().trim() + "%");
        }
        if (body != null && body.get("filter") instanceof Map<?, ?> fm && !fm.isEmpty()) {
            String clause = buildNestedClause(castMap(fm), params);
            if (!clause.isBlank()) {
                where.append(" AND (").append(clause).append(") ");
            }
        }
        if (body != null && body.get("spatialGeoJson") != null) {
            String gj = body.get("spatialGeoJson") instanceof String s ? s : toJson(body.get("spatialGeoJson"));
            if (!gj.isBlank() && !"{}".equals(gj)) {
                where.append(" AND ST_Contains(ST_SetSRID(ST_GeomFromGeoJSON(?), 4326), ST_Force2D(oi.geom)) ");
                params.add(gj);
            }
        }

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT oi.id, oi.object_type_id, oi.pk_value, oi.title, oi.props_json, oi.tags_json, oi.event_time, " +
                "ST_X(oi.geom) AS lng, ST_Y(oi.geom) AS lat, COALESCE(ST_Z(oi.geom), 0) AS altitude, " +
                "ot.api_name AS type_api, ot.display_name AS type_name, ot.category, ot.icon, ot.color " +
                "FROM ws_object_instance oi JOIN ws_object_type ot ON oi.object_type_id = ot.id " +
                where + " ORDER BY oi.id ASC LIMIT 500", params.toArray());

        List<Map<String, Object>> entities = new ArrayList<>();
        Map<String, Long> byType = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> item = new LinkedHashMap<>(r);
            Map<String, Object> props = parseMap(r.get("props_json"));
            item.put("props", props);
            item.put("tags", parseStringList(r.get("tags_json")));
            item.put("speed", parseDoubleOr(props.get("speed"), 0));
            item.put("heading", parseDoubleOr(props.get("heading"), 0));
            item.remove("props_json");
            item.remove("tags_json");
            entities.add(item);
            byType.merge(String.valueOf(r.get("type_name")), 1L, Long::sum);
        }

        Long totalObjects = jdbc.queryForObject("SELECT COUNT(*) FROM ws_object_instance WHERE workspace_id = ?", Long.class, ontologyId);
        List<Map<String, Object>> alertSev = jdbc.queryForList(
                "SELECT severity, COUNT(*) AS cnt FROM gis_alert_event WHERE workspace_id = ? GROUP BY severity", ontologyId);
        long totalAlerts = alertSev.stream().mapToLong(r -> ((Number) r.get("cnt")).longValue()).sum();

        return Map.of(
                "entities", entities,
                "stats", Map.of(
                        "totalObjects", totalObjects == null ? 0 : totalObjects,
                        "matchedObjects", entities.size(),
                        "totalAlerts", totalAlerts,
                        "byType", byType,
                        "alertsBySeverity", alertSev
                )
        );
    }

    private String buildNestedClause(Map<String, Object> node, List<Object> params) {
        if (node.containsKey("conditions") && node.get("conditions") instanceof List<?> list) {
            String logic = "OR".equalsIgnoreCase(String.valueOf(node.getOrDefault("logic", "AND"))) ? " OR " : " AND ";
            List<String> parts = new ArrayList<>();
            for (Object c : list) {
                if (c instanceof Map<?, ?> cm) {
                    String sub = buildNestedClause(castMap(cm), params);
                    if (!sub.isBlank()) parts.add("(" + sub + ")");
                }
            }
            return String.join(logic, parts);
        }
        String field = node.get("field") == null ? "" : safeIdent(node.get("field").toString());
        if (field.isBlank()) return "";
        String op = String.valueOf(node.getOrDefault("op", "eq")).toLowerCase();
        Object val = node.get("value");

        String expr;
        if ("_type_api".equals(field)) expr = "ot.api_name";
        else if ("_type_name".equals(field)) expr = "ot.display_name";
        else if ("title".equals(field)) expr = "oi.title";
        else if ("pk_value".equals(field)) expr = "oi.pk_value";
        else expr = "oi.props_json ->> '" + field + "'";

        return switch (op) {
            case "eq", "==" -> { params.add(val == null ? "" : val.toString()); yield expr + " = ?"; }
            case "ne", "!=" -> { params.add(val == null ? "" : val.toString()); yield "(" + expr + " IS NULL OR " + expr + " <> ?)"; }
            case "contains", "like" -> { params.add("%" + (val == null ? "" : val.toString()) + "%"); yield expr + " ILIKE ?"; }
            case "gt", ">" -> { params.add(Double.parseDouble(String.valueOf(val))); yield "NULLIF(" + expr + ", '')::DOUBLE PRECISION > ?"; }
            case "gte", ">=" -> { params.add(Double.parseDouble(String.valueOf(val))); yield "NULLIF(" + expr + ", '')::DOUBLE PRECISION >= ?"; }
            case "lt", "<" -> { params.add(Double.parseDouble(String.valueOf(val))); yield "NULLIF(" + expr + ", '')::DOUBLE PRECISION < ?"; }
            case "lte", "<=" -> { params.add(Double.parseDouble(String.valueOf(val))); yield "NULLIF(" + expr + ", '')::DOUBLE PRECISION <= ?"; }
            case "is_null" -> "(" + expr + " IS NULL OR " + expr + " = '')";
            case "not_null" -> "(" + expr + " IS NOT NULL AND " + expr + " <> '')";
            default -> "";
        };
    }

    // ==================== 3.7 自定义标绘与关注目标分组 ====================
    public List<Map<String, Object>> listDrawings(Long ontologyId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, workspace_id, name, drawing_kind, shape_type, geojson, style_json, description, created_at " +
                "FROM gis_drawing WHERE workspace_id = ? ORDER BY id DESC", ontologyId);
        rows.forEach(r -> {
            r.put("geojsonObj", parseMap(r.get("geojson")));
            r.put("style", parseMap(r.get("style_json")));
        });
        return rows;
    }

    public Long saveDrawing(Long ontologyId, Map<String, Object> body, Long userId) {
        String name = reqStr(body, "name");
        String kind = strOr(body, "drawingKind", "ZONE").toUpperCase();
        String shape = strOr(body, "shapeType", "POLYGON").toUpperCase();
        String gj = body.get("geojson") instanceof String s ? s : toJson(body.getOrDefault("geojson", Map.of()));
        String style = toJson(body.getOrDefault("style", Map.of("color", "#0F4C81", "fillOpacity", 0.22, "width", 2)));
        String desc = strOr(body, "description", "");
        return jdbc.queryForObject(
                "INSERT INTO gis_drawing (workspace_id, name, drawing_kind, shape_type, geojson, geom, style_json, description, created_by) " +
                "VALUES (?, ?, ?, ?, CAST(? AS JSONB), ST_SetSRID(ST_GeomFromGeoJSON(?), 4326), CAST(? AS JSONB), ?, ?) RETURNING id",
                Long.class, ontologyId, name, kind, shape, gj, gj, style, desc, userId);
    }

    public void deleteDrawing(Long id) {
        jdbc.update("DELETE FROM gis_drawing WHERE id = ?", id);
    }

    public List<Map<String, Object>> listWatchGroups(Long ontologyId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM gis_watch_group WHERE workspace_id = ? ORDER BY id DESC", ontologyId);
        rows.forEach(r -> r.put("instanceIds", parseLongList(r.get("instance_ids_json"))));
        return rows;
    }

    public Long saveWatchGroup(Long ontologyId, Map<String, Object> body, Long userId) {
        Long id = parseLong(body.get("id"));
        String name = reqStr(body, "name");
        String color = strOr(body, "color", "#0D9488");
        String idsJson = toJson(body.getOrDefault("instanceIds", List.of()));
        if (id == null) {
            return jdbc.queryForObject(
                    "INSERT INTO gis_watch_group (workspace_id, name, color, instance_ids_json, created_by) VALUES (?, ?, ?, CAST(? AS JSONB), ?) RETURNING id",
                    Long.class, ontologyId, name, color, idsJson, userId);
        } else {
            jdbc.update("UPDATE gis_watch_group SET name=?, color=?, instance_ids_json=CAST(? AS JSONB) WHERE id=? AND workspace_id=?",
                    name, color, idsJson, id, ontologyId);
            return id;
        }
    }

    public void deleteWatchGroup(Long id) {
        jdbc.update("DELETE FROM gis_watch_group WHERE id = ?", id);
    }

    // ==================== 3.8 自定义专题情势 ====================
    public List<Map<String, Object>> listScenarios(Long ontologyId, String keyword, String startTime, String endTime) {
        StringBuilder sql = new StringBuilder("SELECT s.*, o.name AS ontology_name, o.code AS ontology_code FROM gis_scenario s JOIN ws_workspace o ON s.workspace_id = o.id WHERE 1=1 ");
        List<Object> params = new ArrayList<>();
        if (ontologyId != null) {
            sql.append(" AND s.workspace_id = ? ");
            params.add(ontologyId);
        }
        if (keyword != null && !keyword.isBlank()) {
            String kw = "%" + keyword.trim() + "%";
            sql.append(" AND (s.name ILIKE ? OR s.description ILIKE ? OR s.keywords ILIKE ?) ");
            params.add(kw);
            params.add(kw);
            params.add(kw);
        }
        if (startTime != null && !startTime.isBlank()) {
            sql.append(" AND s.created_at >= CAST(? AS TIMESTAMPTZ) ");
            params.add(startTime);
        }
        if (endTime != null && !endTime.isBlank()) {
            sql.append(" AND s.created_at <= CAST(? AS TIMESTAMPTZ) ");
            params.add(endTime);
        }
        sql.append(" ORDER BY s.updated_at DESC, s.id DESC");
        List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), params.toArray());
        rows.forEach(r -> {
            r.put("camera", parseMap(r.get("camera_json")));
            r.put("filter", parseMap(r.get("filter_json")));
            r.put("entityStyles", parseMap(r.get("entity_styles_json")));
            r.put("drawingIds", parseLongList(r.get("drawing_ids_json")));
        });
        return rows;
    }

    public Long saveScenario(Long ontologyId, Map<String, Object> body, Long userId) {
        Long id = parseLong(body.get("id"));
        String name = reqStr(body, "name");
        String desc = strOr(body, "description", "");
        String keywords = strOr(body, "keywords", "");
        String tStart = body.get("timeStart") != null && !body.get("timeStart").toString().isBlank() ? body.get("timeStart").toString() : null;
        String tEnd = body.get("timeEnd") != null && !body.get("timeEnd").toString().isBlank() ? body.get("timeEnd").toString() : null;
        String camera = toJson(body.getOrDefault("camera", Map.of()));
        String filter = toJson(body.getOrDefault("filter", Map.of()));
        String styles = toJson(body.getOrDefault("entityStyles", Map.of()));
        String drawings = toJson(body.getOrDefault("drawingIds", List.of()));

        if (id == null) {
            return jdbc.queryForObject(
                    "INSERT INTO gis_scenario (workspace_id, name, description, keywords, time_start, time_end, camera_json, filter_json, entity_styles_json, drawing_ids_json, created_by) " +
                    "VALUES (?, ?, ?, ?, CAST(? AS TIMESTAMPTZ), CAST(? AS TIMESTAMPTZ), CAST(? AS JSONB), CAST(? AS JSONB), CAST(? AS JSONB), CAST(? AS JSONB), ?) RETURNING id",
                    Long.class, ontologyId, name, desc, keywords, tStart, tEnd, camera, filter, styles, drawings, userId);
        } else {
            jdbc.update(
                    "UPDATE gis_scenario SET name=?, description=?, keywords=?, time_start=CAST(? AS TIMESTAMPTZ), time_end=CAST(? AS TIMESTAMPTZ), " +
                    "camera_json=CAST(? AS JSONB), filter_json=CAST(? AS JSONB), entity_styles_json=CAST(? AS JSONB), drawing_ids_json=CAST(? AS JSONB), updated_at=NOW() WHERE id=?",
                    name, desc, keywords, tStart, tEnd, camera, filter, styles, drawings, id);
            return id;
        }
    }

    public void deleteScenario(Long id) {
        jdbc.update("DELETE FROM gis_scenario WHERE id = ?", id);
    }

    // ==================== Helpers ====================
    private String safeIdent(String s) { return s == null ? "" : s.replaceAll("[^a-zA-Z0-9_]", ""); }
    private Long parseLong(Object o) { return (o == null || o.toString().isBlank()) ? null : Long.parseLong(o.toString()); }
    private double parseDoubleOr(Object o, double def) {
        if (o == null) return def;
        try { return Double.parseDouble(o.toString()); } catch (Exception e) { return def; }
    }
    private String reqStr(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (v == null || v.toString().isBlank()) throw new BusinessException("缺少必填字段: " + k);
        return v.toString().trim();
    }
    private String strOr(Map<String, Object> m, String k, String def) {
        Object v = m.get(k);
        return (v == null || v.toString().isBlank()) ? def : v.toString().trim();
    }
    private String toJson(Object o) { try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "{}"; } }
    private Map<String, Object> parseMap(Object o) {
        if (o == null) return new LinkedHashMap<>();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return new LinkedHashMap<>(); }
    }
    private List<String> parseStringList(Object o) {
        if (o == null) return List.of();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); }
    }
    private List<Long> parseLongList(Object o) {
        if (o == null) return List.of();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); }
    }
    private Map<String, Object> castMap(Map<?, ?> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }
}
