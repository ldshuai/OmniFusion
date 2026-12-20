package com.datacollect.gis;

import com.datacollect.common.BusinessException;
import com.datacollect.message.MessageWebSocketHandler;
import com.datacollect.workspace.WorkspaceService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

@Service
@Order(115)
public class GisAlertService implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(GisAlertService.class);

    private final JdbcTemplate jdbc;
    private final MessageWebSocketHandler wsHandler;
    private final ObjectMapper objectMapper;

    public GisAlertService(JdbcTemplate jdbc, MessageWebSocketHandler wsHandler, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.wsHandler = wsHandler;
        this.objectMapper = objectMapper;
    }

    @Override
    public void run(ApplicationArguments args) {
        seedSampleAlertModels();
    }

    public void seedSampleAlertModels() {
        try {
            List<Map<String, Object>> onts = jdbc.queryForList("SELECT id FROM ws_workspace WHERE code = 'maritime_air_kg'");
            if (onts.isEmpty()) return;
            Long ontId = ((Number) onts.get(0).get("id")).longValue();

            Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM gis_alert_model WHERE workspace_id = ?", Integer.class, ontId);
            if (cnt != null && cnt > 0) return;

            List<Map<String, Object>> vessels = jdbc.queryForList("SELECT id FROM ws_object_type WHERE workspace_id = ? AND api_name = 'Vessel'", ontId);
            List<Map<String, Object>> airs = jdbc.queryForList("SELECT id FROM ws_object_type WHERE workspace_id = ? AND api_name = 'Aircraft'", ontId);
            List<Map<String, Object>> zones = jdbc.queryForList("SELECT id FROM gis_drawing WHERE workspace_id = ? ORDER BY id ASC", ontId);
            if (vessels.isEmpty() || zones.isEmpty()) return;

            Long vesselTypeId = ((Number) vessels.get(0).get("id")).longValue();
            Long airTypeId = airs.isEmpty() ? vesselTypeId : ((Number) airs.get(0).get("id")).longValue();
            Long zone1Id = ((Number) zones.get(0).get("id")).longValue();
            Long zone2Id = zones.size() > 1 ? ((Number) zones.get(1).get("id")).longValue() : zone1Id;

            // 模型 1：聚集群体行为 (CLUSTER)
            Long m1 = jdbc.queryForObject(
                    "INSERT INTO gis_alert_model (workspace_id, name, category, severity, ws_object_type_id, drawing_id, flow_json, filter_json, rule_cfg_json, enabled, created_by) " +
                    "VALUES (?, '东海舰船异常聚集告警模型', 'CLUSTER', 'HIGH', ?, ?, CAST(? AS JSONB), CAST('{}' AS JSONB), CAST(? AS JSONB), true, 1) RETURNING id",
                    Long.class, ontId, vesselTypeId, zone1Id,
                    toJson(defaultFlow("海上舰船", "全量目标", "聚集检测(>=2艘/180km)", "高危聚集告警")),
                    toJson(Map.of("minCount", 2, "radiusMeters", 180000, "windowMinutes", 60, "deviationMeters", 10000)));

            // 模型 2：驶入驶出行为 (GEOFENCE_CROSS)
            Long m2 = jdbc.queryForObject(
                    "INSERT INTO gis_alert_model (workspace_id, name, category, severity, ws_object_type_id, drawing_id, flow_json, filter_json, rule_cfg_json, enabled, created_by) " +
                    "VALUES (?, '敏感监测区驶入驶出告警模型', 'GEOFENCE_CROSS', 'HIGH', ?, ?, CAST(? AS JSONB), CAST('{}' AS JSONB), CAST(? AS JSONB), true, 1) RETURNING id",
                    Long.class, ontId, vesselTypeId, zone1Id,
                    toJson(defaultFlow("海上舰船", "speed >= 5", "驶入/驶出围栏判定", "高危越界告警")),
                    toJson(Map.of("behaviorType", "ENTER_OR_EXIT", "drawingId", zone1Id)));

            // 模型 3：区域目标行为 (ZONE_BEHAVIOR)
            Long m3 = jdbc.queryForObject(
                    "INSERT INTO gis_alert_model (workspace_id, name, category, severity, ws_object_type_id, drawing_id, flow_json, filter_json, rule_cfg_json, enabled, created_by) " +
                    "VALUES (?, '管控空域超速滞留告警模型', 'ZONE_BEHAVIOR', 'MEDIUM', ?, ?, CAST(? AS JSONB), CAST('{}' AS JSONB), CAST(? AS JSONB), true, 1) RETURNING id",
                    Long.class, ontId, airTypeId, zone2Id,
                    toJson(defaultFlow("空中飞行器", "altitude > 500", "区域内超速/进入检测", "中危区域告警")),
                    toJson(Map.of("zoneRule", "PRESENT", "maxSpeed", 400, "drawingId", zone2Id)));

            // 初始执行一次聚集和区域评估，生成首批演示告警事件
            evaluateModel(m1);
            evaluateModel(m3);
            log.info("已初始化 3 类时空告警模型 (CLUSTER/GEOFENCE_CROSS/ZONE_BEHAVIOR)");
        } catch (Exception e) {
            log.warn("初始化示例时空告警模型跳过: {}", e.getMessage());
        }
    }

    private Map<String, Object> defaultFlow(String src, String flt, String rule, String out) {
        return Map.of(
                "nodes", List.of(
                        Map.of("id", "n1", "type", "TARGET_SOURCE", "label", "目标源: " + src, "x", 40, "y", 90),
                        Map.of("id", "n2", "type", "ATTR_FILTER", "label", "属性过滤: " + flt, "x", 240, "y", 90),
                        Map.of("id", "n3", "type", "BEHAVIOR_RULE", "label", "行为算子: " + rule, "x", 450, "y", 90),
                        Map.of("id", "n4", "type", "ALERT_OUTPUT", "label", "告警输出: " + out, "x", 680, "y", 90)
                ),
                "edges", List.of(
                        Map.of("source", "n1", "target", "n2"),
                        Map.of("source", "n2", "target", "n3"),
                        Map.of("source", "n3", "target", "n4")
                )
        );
    }

    // ==================== 告警模型 CRUD ====================
    public List<Map<String, Object>> listModels(Long ontologyId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT m.*, ot.display_name AS object_type_name, d.name AS drawing_name " +
                "FROM gis_alert_model m " +
                "LEFT JOIN ws_object_type ot ON m.ws_object_type_id = ot.id " +
                "LEFT JOIN gis_drawing d ON m.drawing_id = d.id " +
                "WHERE m.workspace_id = ? ORDER BY m.id DESC", ontologyId);
        rows.forEach(r -> {
            r.put("object_type_id", r.get("ws_object_type_id"));
            r.put("flow", parseMap(r.get("flow_json")));
            r.put("filter", parseMap(r.get("filter_json")));
            r.put("ruleCfg", parseMap(r.get("rule_cfg_json")));
        });
        return rows;
    }

    public Long saveModel(Long ontologyId, Map<String, Object> body, Long userId) {
        Long id = parseLong(body.get("id"));
        String name = reqStr(body, "name");
        String category = strOr(body, "category", "ZONE_BEHAVIOR").toUpperCase();
        String severity = strOr(body, "severity", "HIGH").toUpperCase();
        Long otId = parseLong(body.get("objectTypeId"));
        Long drawingId = parseLong(body.get("drawingId"));
        String flowJson = toJson(body.getOrDefault("flow", Map.of()));
        String filterJson = toJson(body.getOrDefault("filter", Map.of()));
        String ruleCfgJson = toJson(body.getOrDefault("ruleCfg", Map.of()));
        boolean enabled = Boolean.parseBoolean(String.valueOf(body.getOrDefault("enabled", true)));

        if (id == null) {
            return jdbc.queryForObject(
                    "INSERT INTO gis_alert_model (workspace_id, name, category, severity, ws_object_type_id, drawing_id, flow_json, filter_json, rule_cfg_json, enabled, created_by) " +
                    "VALUES (?, ?, ?, ?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB), CAST(? AS JSONB), ?, ?) RETURNING id",
                    Long.class, ontologyId, name, category, severity, otId, drawingId, flowJson, filterJson, ruleCfgJson, enabled, userId);
        } else {
            jdbc.update(
                    "UPDATE gis_alert_model SET name=?, category=?, severity=?, ws_object_type_id=?, drawing_id=?, flow_json=CAST(? AS JSONB), " +
                    "filter_json=CAST(? AS JSONB), rule_cfg_json=CAST(? AS JSONB), enabled=?, updated_at=NOW() WHERE id=? AND workspace_id=?",
                    name, category, severity, otId, drawingId, flowJson, filterJson, ruleCfgJson, enabled, id, ontologyId);
            return id;
        }
    }

    public void toggleModel(Long id, boolean enabled) {
        jdbc.update("UPDATE gis_alert_model SET enabled = ?, updated_at = NOW() WHERE id = ?", enabled, id);
    }

    public void deleteModel(Long id) {
        jdbc.update("DELETE FROM gis_alert_model WHERE id = ?", id);
    }

    // ==================== 实时轨迹事件驱动时空告警 ====================
    @EventListener
    public void onTrackIngested(TrackPointIngestedEvent ev) {
        try {
            List<Map<String, Object>> models = jdbc.queryForList(
                    "SELECT * FROM gis_alert_model WHERE workspace_id = ? AND enabled = true AND (ws_object_type_id IS NULL OR ws_object_type_id = ?)",
                    ev.ontologyId(), ev.objectTypeId());
            for (Map<String, Object> m : models) {
                String cat = String.valueOf(m.get("category")).toUpperCase();
                Long drawingId = parseLong(m.get("drawing_id"));
                Map<String, Object> filter = parseMap(m.get("filter_json"));
                Map<String, Object> cfg = parseMap(m.get("rule_cfg_json"));

                if (!filter.isEmpty() && !matchesFilter(filter, ev.props())) continue;

                if ("GEOFENCE_CROSS".equals(cat) && drawingId != null && ev.prevLng() != null && ev.prevLat() != null) {
                    boolean prevIn = isPointInDrawing(drawingId, ev.prevLng(), ev.prevLat());
                    boolean curIn = isPointInDrawing(drawingId, ev.lng(), ev.lat());
                    String behavior = strOr(cfg, "behaviorType", "ENTER_OR_EXIT").toUpperCase();
                    if (!prevIn && curIn && ("ENTER".equals(behavior) || "ENTER_OR_EXIT".equals(behavior))) {
                        recordAlert(m, "目标 " + ev.pkValue() + " 驶入电子围栏区域",
                                "坐标(" + ev.lng() + ", " + ev.lat() + ") 航速 " + ev.speed(),
                                List.of(ev.instanceId()), List.of(ev.pkValue()), ev.lng(), ev.lat(), ev.altitude());
                    } else if (prevIn && !curIn && ("EXIT".equals(behavior) || "ENTER_OR_EXIT".equals(behavior))) {
                        recordAlert(m, "目标 " + ev.pkValue() + " 驶出电子围栏区域",
                                "坐标(" + ev.lng() + ", " + ev.lat() + ") 航速 " + ev.speed(),
                                List.of(ev.instanceId()), List.of(ev.pkValue()), ev.lng(), ev.lat(), ev.altitude());
                    }
                } else if ("ZONE_BEHAVIOR".equals(cat) && drawingId != null) {
                    if (isPointInDrawing(drawingId, ev.lng(), ev.lat())) {
                        String zRule = strOr(cfg, "zoneRule", "PRESENT").toUpperCase();
                        double maxSpd = parseDouble(cfg.get("maxSpeed"), 0);
                        if ("PRESENT".equals(zRule) || ("OVERSPEED".equals(zRule) && ev.speed() > maxSpd)) {
                            recordAlert(m, "目标 " + ev.pkValue() + " 触发区域行为告警 (" + zRule + ")",
                                    "当前位置(" + ev.lng() + ", " + ev.lat() + "), 航速=" + ev.speed(),
                                    List.of(ev.instanceId()), List.of(ev.pkValue()), ev.lng(), ev.lat(), ev.altitude());
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("实时时空告警评估异常: {}", e.getMessage());
        }
    }

    // ==================== 手动/定时批量评估 (支持 CLUSTER / GEOFENCE_CROSS / ZONE_BEHAVIOR) ====================
    public Map<String, Object> evaluateModel(Long modelId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM gis_alert_model WHERE id = ?", modelId);
        if (rows.isEmpty()) throw new BusinessException(404, "告警模型不存在: " + modelId);
        Map<String, Object> m = rows.get(0);
        Long ontId = ((Number) m.get("workspace_id")).longValue();
        Long otId = parseLong(m.get("ws_object_type_id"));
        Long drawingId = parseLong(m.get("drawing_id"));
        String cat = String.valueOf(m.get("category")).toUpperCase();
        Map<String, Object> cfg = parseMap(m.get("rule_cfg_json"));

        int created = 0;
        if ("CLUSTER".equals(cat)) {
            int minCount = (int) parseDouble(cfg.get("minCount"), 2);
            double radiusMeters = parseDouble(cfg.get("radiusMeters"), 150000);
            StringBuilder sql = new StringBuilder(
                    "WITH pts AS (" +
                    "  SELECT oi.id, oi.pk_value, oi.title, ST_X(oi.geom) AS lng, ST_Y(oi.geom) AS lat, COALESCE(ST_Z(oi.geom),0) AS alt, " +
                    "  ST_ClusterDBSCAN(ST_Transform(ST_Force2D(oi.geom), 3857), ?, ?) OVER () AS cid " +
                    "  FROM ws_object_instance oi WHERE oi.workspace_id = ? AND oi.geom IS NOT NULL ");
            List<Object> params = new ArrayList<>();
            params.add(radiusMeters);
            params.add(minCount);
            params.add(ontId);
            if (otId != null) { sql.append(" AND oi.object_type_id = ? "); params.add(otId); }
            if (drawingId != null) {
                sql.append(" AND EXISTS (SELECT 1 FROM gis_drawing d WHERE d.id = ? AND ST_Contains(d.geom, ST_Force2D(oi.geom))) ");
                params.add(drawingId);
            }
            sql.append(") SELECT cid, id, pk_value, title, lng, lat, alt FROM pts WHERE cid IS NOT NULL ORDER BY cid");
            List<Map<String, Object>> clustered = jdbc.queryForList(sql.toString(), params.toArray());

            Map<Integer, List<Map<String, Object>>> groups = new LinkedHashMap<>();
            for (Map<String, Object> r : clustered) {
                groups.computeIfAbsent(((Number) r.get("cid")).intValue(), k -> new ArrayList<>()).add(r);
            }
            for (List<Map<String, Object>> grp : groups.values()) {
                List<Long> tids = grp.stream().map(x -> ((Number) x.get("id")).longValue()).toList();
                List<String> tpks = grp.stream().map(x -> String.valueOf(x.get("pk_value"))).toList();
                double avgLng = grp.stream().mapToDouble(x -> ((Number) x.get("lng")).doubleValue()).average().orElse(0);
                double avgLat = grp.stream().mapToDouble(x -> ((Number) x.get("lat")).doubleValue()).average().orElse(0);
                recordAlert(m, "发现 " + grp.size() + " 个目标异常聚集 (" + String.join(", ", tpks) + ")",
                        "聚集半径阈值 " + Math.round(radiusMeters / 1000) + "km，中心(" + Math.round(avgLng * 1000.0) / 1000.0 + ", " + Math.round(avgLat * 1000.0) / 1000.0 + ")",
                        tids, tpks, avgLng, avgLat, 0);
                created++;
            }
        } else if (drawingId != null) {
            StringBuilder sql = new StringBuilder(
                    "SELECT oi.id, oi.pk_value, oi.title, oi.props_json, ST_X(oi.geom) AS lng, ST_Y(oi.geom) AS lat, COALESCE(ST_Z(oi.geom),0) AS alt " +
                    "FROM ws_object_instance oi JOIN gis_drawing d ON d.id = ? " +
                    "WHERE oi.workspace_id = ? AND oi.geom IS NOT NULL AND ST_Contains(d.geom, ST_Force2D(oi.geom)) ");
            List<Object> params = new ArrayList<>();
            params.add(drawingId);
            params.add(ontId);
            if (otId != null) { sql.append(" AND oi.object_type_id = ? "); params.add(otId); }
            List<Map<String, Object>> inside = jdbc.queryForList(sql.toString(), params.toArray());
            for (Map<String, Object> r : inside) {
                Long tid = ((Number) r.get("id")).longValue();
                String pk = String.valueOf(r.get("pk_value"));
                recordAlert(m, "目标 " + r.get("title") + " (" + pk + ") 位于管控区域内",
                        "触发模型: " + m.get("name") + " (" + cat + ")",
                        List.of(tid), List.of(pk),
                        ((Number) r.get("lng")).doubleValue(),
                        ((Number) r.get("lat")).doubleValue(),
                        ((Number) r.get("alt")).doubleValue());
                created++;
            }
        }
        return Map.of("modelId", modelId, "category", cat, "alertsGenerated", created);
    }

    // ==================== 告警事件查询、处置与统计排名 ====================
    public List<Map<String, Object>> listEvents(Long ontologyId, String severity, String status, String keyword) {
        StringBuilder sql = new StringBuilder("SELECT * FROM gis_alert_event WHERE workspace_id = ? ");
        List<Object> params = new ArrayList<>();
        params.add(ontologyId);
        if (severity != null && !severity.isBlank()) { sql.append(" AND severity = ? "); params.add(severity.toUpperCase()); }
        if (status != null && !status.isBlank()) { sql.append(" AND status = ? "); params.add(status.toUpperCase()); }
        if (keyword != null && !keyword.isBlank()) {
            String kw = "%" + keyword.trim() + "%";
            sql.append(" AND (title ILIKE ? OR model_name ILIKE ? OR detail ILIKE ?) ");
            params.add(kw); params.add(kw); params.add(kw);
        }
        sql.append(" ORDER BY occurred_at DESC, id DESC LIMIT 100");
        List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), params.toArray());
        rows.forEach(r -> {
            r.put("targetIds", parseLongList(r.get("target_ids_json")));
            r.put("targetPks", parseStringList(r.get("target_pks_json")));
        });
        return rows;
    }

    public void updateEventStatus(Long id, String status) {
        jdbc.update("UPDATE gis_alert_event SET status = ? WHERE id = ?", status.toUpperCase(), id);
    }

    public Map<String, Object> getAlertStats(Long ontologyId) {
        List<Map<String, Object>> bySeverity = jdbc.queryForList(
                "SELECT severity, COUNT(*) AS cnt FROM gis_alert_event WHERE workspace_id = ? GROUP BY severity ORDER BY cnt DESC",
                ontologyId);
        List<Map<String, Object>> byCategory = jdbc.queryForList(
                "SELECT category, COUNT(*) AS cnt FROM gis_alert_event WHERE workspace_id = ? GROUP BY category ORDER BY cnt DESC",
                ontologyId);
        List<Map<String, Object>> modelRanking = jdbc.queryForList(
                "SELECT model_name, category, COUNT(*) AS cnt FROM gis_alert_event WHERE workspace_id = ? GROUP BY model_name, category ORDER BY cnt DESC LIMIT 10",
                ontologyId);
        List<Map<String, Object>> targetRanking = jdbc.queryForList(
                "SELECT pk, COUNT(*) AS cnt FROM gis_alert_event, jsonb_array_elements_text(target_pks_json) AS pk " +
                "WHERE workspace_id = ? GROUP BY pk ORDER BY cnt DESC LIMIT 10", ontologyId);
        return Map.of(
                "bySeverity", bySeverity,
                "byCategory", byCategory,
                "modelRanking", modelRanking,
                "targetRanking", targetRanking
        );
    }

    private boolean isPointInDrawing(Long drawingId, double lng, double lat) {
        Boolean res = jdbc.queryForObject(
                "SELECT ST_Contains(geom, ST_SetSRID(ST_MakePoint(?, ?), 4326)) FROM gis_drawing WHERE id = ?",
                Boolean.class, lng, lat, drawingId);
        return Boolean.TRUE.equals(res);
    }

    private void recordAlert(Map<String, Object> model, String title, String detail,
                             List<Long> targetIds, List<String> targetPks, double lng, double lat, double alt) {
        Long ontId = ((Number) model.get("workspace_id")).longValue();
        Long modelId = ((Number) model.get("id")).longValue();
        String modelName = String.valueOf(model.get("name"));
        String cat = String.valueOf(model.get("category"));
        String sev = String.valueOf(model.get("severity"));

        Long alertId = jdbc.queryForObject(
                "INSERT INTO gis_alert_event (workspace_id, model_id, model_name, category, severity, title, detail, target_ids_json, target_pks_json, lng, lat, altitude, status, occurred_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB), ?, ?, ?, 'OPEN', NOW()) RETURNING id",
                Long.class, ontId, modelId, modelName, cat, sev, title, detail, toJson(targetIds), toJson(targetPks), lng, lat, alt);

        Map<String, Object> wsMsg = new LinkedHashMap<>();
        wsMsg.put("type", "GIS_ALERT");
        wsMsg.put("id", alertId == null ? 0 : alertId);
        wsMsg.put("ontologyId", ontId);
        wsMsg.put("modelName", modelName);
        wsMsg.put("category", cat);
        wsMsg.put("severity", sev);
        wsMsg.put("title", title);
        wsMsg.put("targetIds", targetIds);
        wsMsg.put("lng", lng);
        wsMsg.put("lat", lat);
        wsMsg.put("occurredAt", Instant.now().toString());
        wsHandler.broadcast(wsMsg);
    }

    private boolean matchesFilter(Map<String, Object> node, Map<String, Object> props) {
        if (node.containsKey("conditions") && node.get("conditions") instanceof List<?> list) {
            if (list.isEmpty()) return true;
            String logic = String.valueOf(node.getOrDefault("logic", "AND")).toUpperCase();
            if ("OR".equals(logic)) {
                return list.stream().filter(Map.class::isInstance).anyMatch(c -> matchesFilter(castMap((Map<?, ?>) c), props));
            }
            return list.stream().filter(Map.class::isInstance).allMatch(c -> matchesFilter(castMap((Map<?, ?>) c), props));
        }
        if (!node.containsKey("field")) return true;
        return WorkspaceService.matchesCondition(props.get(String.valueOf(node.get("field"))),
                String.valueOf(node.getOrDefault("op", "eq")).toLowerCase(), node.get("value"));
    }

    private Long parseLong(Object o) { return (o == null || o.toString().isBlank()) ? null : Long.parseLong(o.toString()); }
    private double parseDouble(Object o, double def) {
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
    private List<Long> parseLongList(Object o) {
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
