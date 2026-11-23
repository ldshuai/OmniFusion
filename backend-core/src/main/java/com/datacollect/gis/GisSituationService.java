package com.datacollect.gis;

import com.datacollect.common.BusinessException;
import com.datacollect.message.MessageWebSocketHandler;
import com.datacollect.ontology.OntologyGraphStore;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

@Service
@Order(110)
public class GisSituationService implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(GisSituationService.class);

    private final JdbcTemplate jdbc;
    private final OntologyGraphStore graphStore;
    private final MessageWebSocketHandler wsHandler;
    private final ApplicationEventPublisher eventPublisher;
    private final ObjectMapper objectMapper;

    public GisSituationService(JdbcTemplate jdbc, OntologyGraphStore graphStore,
                               MessageWebSocketHandler wsHandler,
                               ApplicationEventPublisher eventPublisher,
                               ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.graphStore = graphStore;
        this.wsHandler = wsHandler;
        this.eventPublisher = eventPublisher;
        this.objectMapper = objectMapper;
    }

    /**
     * 幂等初始化「海空联合作战与交通态势本体 (maritime_air_kg)」，
     * 含 6 类对象、4 类关系、12 个时空实例、210 个轨迹点、3 级树形标签与 2 个电子围栏。
     */
    @Override
    public void run(ApplicationArguments args) {
        seedMaritimeAirOntology();
    }

    public void seedMaritimeAirOntology() {
        try {
            Integer cnt = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM ont_ontology WHERE code = 'maritime_air_kg'", Integer.class);
            if (cnt != null && cnt > 0) return;

            Long ontId = jdbc.queryForObject(
                    "INSERT INTO ont_ontology (code, name, description, created_by) " +
                    "VALUES ('maritime_air_kg', '海空联合作战与交通态势本体', '覆盖海上舰船、空中飞行器、港口基地、巡航事件与侦察影像的三维时空态势本体空间', 1) RETURNING id",
                    Long.class);

            Long g1 = jdbc.queryForObject("INSERT INTO ont_group (ontology_id, name, sort_order) VALUES (?, '动目标实体', 1) RETURNING id", Long.class, ontId);
            Long g2 = jdbc.queryForObject("INSERT INTO ont_group (ontology_id, name, sort_order) VALUES (?, '设施与事件情报', 2) RETURNING id", Long.class, ontId);

            String stdGeoCfg = toJson(Map.of(
                    "enabled", true, "lngField", "longitude", "latField", "latitude",
                    "altField", "altitude", "speedField", "speed", "headingField", "heading"));

            Long vesselType = insertObjType(ontId, g1, "Vessel", "海上舰船", "ENTITY", "ship", "#0F4C81", "mmsi", "name", "updated_time",
                    List.of(
                            prop("mmsi", "舰船编号", "STRING"), prop("name", "船名", "STRING"),
                            prop("flag", "船籍", "STRING"), prop("vessel_class", "舰型分类", "STRING"),
                            prop("longitude", "经度", "DOUBLE"), prop("latitude", "纬度", "DOUBLE"),
                            prop("altitude", "海拔(m)", "DOUBLE"), prop("speed", "航速(节)", "DOUBLE"),
                            prop("heading", "航向(°)", "DOUBLE"), prop("status", "状态", "STRING")
                    ), stdGeoCfg);

            Long airType = insertObjType(ontId, g1, "Aircraft", "空中飞行器", "ENTITY", "plane", "#0D9488", "icao", "callsign", "updated_time",
                    List.of(
                            prop("icao", "飞行器编号", "STRING"), prop("callsign", "呼号", "STRING"),
                            prop("model", "机型", "STRING"), prop("longitude", "经度", "DOUBLE"),
                            prop("latitude", "纬度", "DOUBLE"), prop("altitude", "高度(m)", "DOUBLE"),
                            prop("speed", "速度(km/h)", "DOUBLE"), prop("heading", "航向(°)", "DOUBLE"),
                            prop("mission", "任务类型", "STRING")
                    ), stdGeoCfg);

            Long portType = insertObjType(ontId, g2, "PortBase", "港口与基地", "ENTITY", "anchor", "#7C3AED", "port_code", "name", null,
                    List.of(
                            prop("port_code", "编码", "STRING"), prop("name", "名称", "STRING"),
                            prop("region", "所属区域", "STRING"), prop("longitude", "经度", "DOUBLE"),
                            prop("latitude", "纬度", "DOUBLE"), prop("altitude", "海拔(m)", "DOUBLE")
                    ), stdGeoCfg);

            Long eventType = insertObjType(ontId, g2, "PatrolEvent", "巡航异常事件", "EVENT", "alert", "#DC2626", "event_id", "title", "event_time",
                    List.of(
                            prop("event_id", "事件编号", "STRING"), prop("title", "事件名称", "STRING"),
                            prop("event_type", "事件类型", "STRING"), prop("severity", "等级", "STRING"),
                            prop("longitude", "经度", "DOUBLE"), prop("latitude", "纬度", "DOUBLE")
                    ), stdGeoCfg);

            Long docType = insertObjType(ontId, g2, "IntelDoc", "情报简报文档", "DOCUMENT", "file", "#D97706", "doc_no", "title", null,
                    List.of(prop("doc_no", "文档号", "STRING"), prop("title", "标题", "STRING"), prop("summary", "摘要", "STRING")), "{}");

            Long mediaType = insertObjType(ontId, g2, "ReconMedia", "侦察影像资料", "MULTIMEDIA", "camera", "#2563EB", "media_id", "title", null,
                    List.of(prop("media_id", "影像号", "STRING"), prop("title", "名称", "STRING"), prop("media_type", "格式", "STRING"), prop("url", "预览地址", "STRING")), "{}");

            Long lDep = insertLinkType(ontId, "DEPARTED_FROM", "起降/出发自", vesselType, portType);
            Long lEvt = insertLinkType(ontId, "TRIGGERED_EVENT", "关联巡航事件", vesselType, eventType);
            Long lDoc = insertLinkType(ontId, "HAS_INTEL", "关联情报文档", vesselType, docType);
            Long lMed = insertLinkType(ontId, "CAPTURED_MEDIA", "关联侦察影像", airType, mediaType);

            // 预置港口基地
            Long p1 = graphStore.upsertObject(ontId, portType, "PORT-NB", "宁波舟山港",
                    Map.of("port_code", "PORT-NB", "name", "宁波舟山港", "region", "东海", "longitude", 121.85, "latitude", 29.88, "altitude", 10),
                    List.of("业务域/海域/东海"), null, null);
            Long p2 = graphStore.upsertObject(ontId, portType, "PORT-XM", "厦门深水港",
                    Map.of("port_code", "PORT-XM", "name", "厦门深水港", "region", "台海", "longitude", 118.08, "latitude", 24.46, "altitude", 12),
                    List.of("业务域/海域/台海"), null, null);

            // 预置 3 艘舰船与 3 架飞行器 + 各自 35 个连续轨迹点
            Instant baseTime = Instant.now().minus(3, ChronoUnit.HOURS);

            Long v1 = seedMovingTarget(ontId, vesselType, "MMSI-413001", "海巡-01 旗舰",
                    Map.of("mmsi", "MMSI-413001", "name", "海巡-01 旗舰", "flag", "CN", "vessel_class", "巡逻舰", "status", "PATROL"),
                    List.of("目标等级/重点级别/一级重点", "业务域/海域/东海"),
                    121.95, 29.50, 0.04, -0.05, 0, 0, 18.5, 145, baseTime, 35);
            Long v2 = seedMovingTarget(ontId, vesselType, "MMSI-413002", "远望-08 测控船",
                    Map.of("mmsi", "MMSI-413002", "name", "远望-08 测控船", "flag", "CN", "vessel_class", "科考船", "status", "CRUISE"),
                    List.of("目标等级/重点级别/二级重点", "业务域/海域/东海"),
                    122.40, 28.10, 0.03, -0.02, 0, 0, 14.2, 120, baseTime, 35);
            Long v3 = seedMovingTarget(ontId, vesselType, "MMSI-413003", "东海渔政-305",
                    Map.of("mmsi", "MMSI-413003", "name", "东海渔政-305", "flag", "CN", "vessel_class", "执法船", "status", "PATROL"),
                    List.of("目标等级/重点级别/一级重点", "业务域/海域/东海"),
                    122.65, 27.60, 0.025, 0.015, 0, 0, 21.0, 62, baseTime, 35);

            Long a1 = seedMovingTarget(ontId, airType, "ICAO-780A01", "巡航-A01 固定翼",
                    Map.of("icao", "ICAO-780A01", "callsign", "巡航-A01 固定翼", "model", "Y-9Q", "mission", "海上巡逻"),
                    List.of("目标等级/重点级别/一级重点", "业务域/空域/东海防空区"),
                    120.80, 29.20, 0.09, -0.07, 1500, 6800, 480.0, 132, baseTime, 35);
            Long a2 = seedMovingTarget(ontId, airType, "ICAO-780A02", "长航时无人机-B02",
                    Map.of("icao", "ICAO-780A02", "callsign", "长航时无人机-B02", "model", "WZ-7", "mission", "广域侦察"),
                    List.of("目标等级/重点级别/一级重点", "业务域/空域/台海空域"),
                    119.20, 25.80, 0.08, -0.03, 4000, 11500, 620.0, 110, baseTime, 35);
            Long a3 = seedMovingTarget(ontId, airType, "ICAO-780A03", "海监直升机-C03",
                    Map.of("icao", "ICAO-780A03", "callsign", "海监直升机-C03", "model", "Z-9", "mission", "近海搜救"),
                    List.of("目标等级/重点级别/常规目标", "业务域/海域/东海"),
                    121.60, 28.40, 0.05, -0.02, 300, 1200, 230.0, 112, baseTime, 35);

            // 关联事件、文档、多媒体
            Long ev1 = graphStore.upsertObject(ontId, eventType, "EVT-2026-01", "东海敏感区编队会合事件",
                    Map.of("event_id", "EVT-2026-01", "title", "东海敏感区编队会合事件", "event_type", "编队聚集", "severity", "HIGH", "longitude", 123.35, "latitude", 27.75),
                    List.of("事件类型/异常行为/聚集"), baseTime.plus(90, ChronoUnit.MINUTES).toString(), null);
            Long doc1 = graphStore.upsertObject(ontId, docType, "DOC-INT-01", "东海联合作业态势简报 #2026-11",
                    Map.of("doc_no", "DOC-INT-01", "title", "东海联合作业态势简报 #2026-11", "summary", "记录海巡-01 与远望-08 在东海海域协同巡航任务详情。"),
                    List.of("情报分类/态势简报"), null, null);
            Long med1 = graphStore.upsertObject(ontId, mediaType, "MED-REC-01", "高空光学侦察影像帧-01",
                    Map.of("media_id", "MED-REC-01", "title", "高空光学侦察影像帧-01", "media_type", "IMAGE", "url", ""),
                    List.of("情报分类/光学影像"), null, null);

            graphStore.upsertLink(ontId, lDep, "DEP-1", v1, p1, Map.of("berth", "A-03"));
            graphStore.upsertLink(ontId, lDep, "DEP-2", v3, p2, Map.of("berth", "B-01"));
            graphStore.upsertLink(ontId, lEvt, "EVT-L1", v1, ev1, Map.of("role", "主目标"));
            graphStore.upsertLink(ontId, lDoc, "DOC-L1", v1, doc1, Map.of("ref", "主报"));
            graphStore.upsertLink(ontId, lMed, "MED-L1", a1, med1, Map.of("sensor", "EO/IR"));

            // 预置 3 级树形标签库
            seedTagTree(ontId);

            // 预置 2 个电子围栏标绘（gis_drawing）
            String zone1GeoJson = toJson(Map.of(
                    "type", "Polygon",
                    "coordinates", List.of(List.of(
                            List.of(122.4, 27.0), List.of(124.2, 27.0),
                            List.of(124.2, 28.6), List.of(122.4, 28.6), List.of(122.4, 27.0)
                    ))
            ));
            jdbc.update(
                    "INSERT INTO gis_drawing (ontology_id, name, drawing_kind, shape_type, geojson, geom, style_json, description, created_by) " +
                    "VALUES (?, '东海敏感监测区', 'ZONE', 'POLYGON', CAST(? AS JSONB), ST_SetSRID(ST_GeomFromGeoJSON(?), 4326), CAST(? AS JSONB), '重点监测海域电子围栏', 1)",
                    ontId, zone1GeoJson, zone1GeoJson, toJson(Map.of("color", "#DC2626", "fillOpacity", 0.18, "width", 2)));

            String zone2GeoJson = toJson(Map.of(
                    "type", "Polygon",
                    "coordinates", List.of(List.of(
                            List.of(119.5, 24.0), List.of(121.8, 24.0),
                            List.of(121.8, 26.0), List.of(119.5, 26.0), List.of(119.5, 24.0)
                    ))
            ));
            jdbc.update(
                    "INSERT INTO gis_drawing (ontology_id, name, drawing_kind, shape_type, geojson, geom, style_json, description, created_by) " +
                    "VALUES (?, '台海核心航道管控区', 'ZONE', 'POLYGON', CAST(? AS JSONB), ST_SetSRID(ST_GeomFromGeoJSON(?), 4326), CAST(? AS JSONB), '核心航道目标管控区域', 1)",
                    ontId, zone2GeoJson, zone2GeoJson, toJson(Map.of("color", "#D97706", "fillOpacity", 0.18, "width", 2)));

            log.info("已初始化海空态势三维演示本体 maritime_air_kg（id={}，含 210 个轨迹点与 2 个电子围栏）", ontId);
        } catch (Exception e) {
            log.warn("海空态势三维本体初始化跳过: {}", e.getMessage());
        }
    }

    private Long seedMovingTarget(Long ontId, Long typeId, String pk, String title, Map<String, Object> baseProps,
                                  List<String> tags, double startLng, double startLat, double dLng, double dLat,
                                  double altStart, double altPeak, double baseSpeed, double heading,
                                  Instant startTime, int steps) {
        double lastLng = startLng + dLng * (steps - 1);
        double lastLat = startLat + dLat * (steps - 1);
        double lastAlt = altStart;
        Map<String, Object> props = new LinkedHashMap<>(baseProps);
        props.put("longitude", round4(lastLng));
        props.put("latitude", round4(lastLat));
        props.put("altitude", round2(lastAlt));
        props.put("speed", round2(baseSpeed));
        props.put("heading", heading);
        Long instId = graphStore.upsertObject(ontId, typeId, pk, title, props, tags,
                startTime.plus((steps - 1) * 5L, ChronoUnit.MINUTES).toString(), null);

        for (int i = 0; i < steps; i++) {
            double progress = (double) i / Math.max(1, steps - 1);
            double lng = round4(startLng + dLng * i + Math.sin(progress * Math.PI * 2) * 0.06);
            double lat = round4(startLat + dLat * i + Math.cos(progress * Math.PI) * 0.04);
            double alt = altPeak > 0 ? round2(altStart + Math.sin(progress * Math.PI) * (altPeak - altStart)) : 0.0;
            double spd = round2(baseSpeed * (0.85 + 0.3 * Math.sin(progress * Math.PI * 1.5)));
            double hdg = round2((heading + Math.sin(progress * Math.PI) * 18 + 360) % 360);
            Instant ts = startTime.plus(i * 5L, ChronoUnit.MINUTES);
            jdbc.update(
                    "INSERT INTO ont_object_track (ontology_id, instance_id, object_type_id, pk_value, lng, lat, altitude, speed, heading, geom, recorded_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ST_SetSRID(ST_MakePoint(?, ?, ?), 4326), CAST(? AS TIMESTAMPTZ))",
                    ontId, instId, typeId, pk, lng, lat, alt, spd, hdg, lng, lat, alt, ts.toString());
        }
        return instId;
    }

    private void seedTagTree(Long ontId) {
        Long r1 = jdbc.queryForObject("INSERT INTO ont_tag_tree (ontology_id, parent_id, name, full_path, color, sort_order) VALUES (?, NULL, '目标等级', '目标等级', '#DC2626', 1) RETURNING id", Long.class, ontId);
        Long r1c = jdbc.queryForObject("INSERT INTO ont_tag_tree (ontology_id, parent_id, name, full_path, color, sort_order) VALUES (?, ?, '重点级别', '目标等级/重点级别', '#DC2626', 1) RETURNING id", Long.class, ontId, r1);
        jdbc.update("INSERT INTO ont_tag_tree (ontology_id, parent_id, name, full_path, color, sort_order) VALUES (?, ?, '一级重点', '目标等级/重点级别/一级重点', '#DC2626', 1)", ontId, r1c);
        jdbc.update("INSERT INTO ont_tag_tree (ontology_id, parent_id, name, full_path, color, sort_order) VALUES (?, ?, '二级重点', '目标等级/重点级别/二级重点', '#D97706', 2)", ontId, r1c);
        jdbc.update("INSERT INTO ont_tag_tree (ontology_id, parent_id, name, full_path, color, sort_order) VALUES (?, ?, '常规目标', '目标等级/重点级别/常规目标', '#0F4C81', 3)", ontId, r1c);

        Long r2 = jdbc.queryForObject("INSERT INTO ont_tag_tree (ontology_id, parent_id, name, full_path, color, sort_order) VALUES (?, NULL, '业务域', '业务域', '#0D9488', 2) RETURNING id", Long.class, ontId);
        Long r2s = jdbc.queryForObject("INSERT INTO ont_tag_tree (ontology_id, parent_id, name, full_path, color, sort_order) VALUES (?, ?, '海域', '业务域/海域', '#0F4C81', 1) RETURNING id", Long.class, ontId, r2);
        jdbc.update("INSERT INTO ont_tag_tree (ontology_id, parent_id, name, full_path, color, sort_order) VALUES (?, ?, '东海', '业务域/海域/东海', '#0F4C81', 1)", ontId, r2s);
        jdbc.update("INSERT INTO ont_tag_tree (ontology_id, parent_id, name, full_path, color, sort_order) VALUES (?, ?, '台海', '业务域/海域/台海', '#0D9488', 2)", ontId, r2s);
        Long r2a = jdbc.queryForObject("INSERT INTO ont_tag_tree (ontology_id, parent_id, name, full_path, color, sort_order) VALUES (?, ?, '空域', '业务域/空域', '#7C3AED', 2) RETURNING id", Long.class, ontId, r2);
        jdbc.update("INSERT INTO ont_tag_tree (ontology_id, parent_id, name, full_path, color, sort_order) VALUES (?, ?, '东海防空区', '业务域/空域/东海防空区', '#7C3AED', 1)", ontId, r2a);
        jdbc.update("INSERT INTO ont_tag_tree (ontology_id, parent_id, name, full_path, color, sort_order) VALUES (?, ?, '台海空域', '业务域/空域/台海空域', '#7C3AED', 2)", ontId, r2a);
    }

    // ==================== 3.2 动态本体自动生成 GIS 情势分布图 ====================
    public Map<String, Object> getSituation(Long ontologyId) {
        List<Map<String, Object>> onts = jdbc.queryForList("SELECT * FROM ont_ontology WHERE id = ?", ontologyId);
        if (onts.isEmpty()) throw new BusinessException(404, "本体不存在: " + ontologyId);

        List<Map<String, Object>> objectTypes = jdbc.queryForList(
                "SELECT id, api_name, display_name, category, icon, color, geo_config_json, properties_json " +
                "FROM ont_object_type WHERE ontology_id = ? ORDER BY id ASC", ontologyId);
        objectTypes.forEach(ot -> {
            ot.put("geoConfig", parseMap(ot.get("geo_config_json")));
            ot.put("properties", parseList(ot.get("properties_json")));
        });

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT oi.id, oi.object_type_id, oi.pk_value, oi.title, oi.props_json, oi.tags_json, oi.event_time, " +
                "ST_X(oi.geom) AS lng, ST_Y(oi.geom) AS lat, COALESCE(ST_Z(oi.geom), 0) AS altitude, " +
                "ot.api_name AS type_api, ot.display_name AS type_name, ot.category, ot.icon, ot.color " +
                "FROM ont_object_instance oi JOIN ont_object_type ot ON oi.object_type_id = ot.id " +
                "WHERE oi.ontology_id = ? AND oi.geom IS NOT NULL ORDER BY oi.id ASC", ontologyId);

        List<Map<String, Object>> entities = new ArrayList<>();
        Map<Long, Long> typeCounts = new HashMap<>();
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
            Long otId = ((Number) r.get("object_type_id")).longValue();
            typeCounts.merge(otId, 1L, Long::sum);
        }

        // 统计每个本体对象类型的实体数
        objectTypes.forEach(ot -> {
            Long otId = ((Number) ot.get("id")).longValue();
            ot.put("geoCount", typeCounts.getOrDefault(otId, 0L));
        });

        Long totalObjects = jdbc.queryForObject("SELECT COUNT(*) FROM ont_object_instance WHERE ontology_id = ?", Long.class, ontologyId);
        Long openAlerts = jdbc.queryForObject("SELECT COUNT(*) FROM gis_alert_event WHERE ontology_id = ? AND status = 'OPEN'", Long.class, ontologyId);

        return Map.of(
                "ontology", onts.get(0),
                "objectTypes", objectTypes,
                "entities", entities,
                "stats", Map.of(
                        "totalObjects", totalObjects == null ? 0 : totalObjects,
                        "geoObjects", entities.size(),
                        "openAlerts", openAlerts == null ? 0 : openAlerts
                )
        );
    }

    /**
     * 写入实时轨迹点（供 HTTP / 实时流接入 Kafka/WS / 模拟推进统一调用）。
     */
    public Map<String, Object> ingestTrackPoint(Long ontologyId, Long instanceId, double lng, double lat,
                                                double altitude, double speed, double heading, String recordedAtIso) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, object_type_id, pk_value, props_json, ST_X(geom) AS prev_lng, ST_Y(geom) AS prev_lat " +
                "FROM ont_object_instance WHERE id = ? AND ontology_id = ?", instanceId, ontologyId);
        if (rows.isEmpty()) throw new BusinessException(404, "目标实例不存在: " + instanceId);
        Map<String, Object> inst = rows.get(0);
        Long otId = ((Number) inst.get("object_type_id")).longValue();
        String pk = String.valueOf(inst.get("pk_value"));
        Double prevLng = inst.get("prev_lng") != null ? ((Number) inst.get("prev_lng")).doubleValue() : null;
        Double prevLat = inst.get("prev_lat") != null ? ((Number) inst.get("prev_lat")).doubleValue() : null;
        Instant ts = (recordedAtIso != null && !recordedAtIso.isBlank()) ? Instant.parse(recordedAtIso) : Instant.now();

        jdbc.update(
                "INSERT INTO ont_object_track (ontology_id, instance_id, object_type_id, pk_value, lng, lat, altitude, speed, heading, geom, recorded_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ST_SetSRID(ST_MakePoint(?, ?, ?), 4326), CAST(? AS TIMESTAMPTZ))",
                ontologyId, instanceId, otId, pk, lng, lat, altitude, speed, heading, lng, lat, altitude, ts.toString());

        Map<String, Object> props = parseMap(inst.get("props_json"));
        props.put("longitude", round4(lng));
        props.put("latitude", round4(lat));
        props.put("altitude", round2(altitude));
        props.put("speed", round2(speed));
        props.put("heading", round2(heading));
        jdbc.update(
                "UPDATE ont_object_instance SET props_json = CAST(? AS JSONB), geom = ST_SetSRID(ST_MakePoint(?, ?, ?), 4326), updated_at = NOW() WHERE id = ?",
                toJson(props), lng, lat, altitude, instanceId);

        Map<String, Object> payload = Map.of(
                "type", "GIS_TRACK",
                "ontologyId", ontologyId,
                "instanceId", instanceId,
                "pkValue", pk,
                "lng", round4(lng),
                "lat", round4(lat),
                "altitude", round2(altitude),
                "speed", round2(speed),
                "heading", round2(heading),
                "recordedAt", ts.toString()
        );
        wsHandler.broadcast(payload);
        eventPublisher.publishEvent(new TrackPointIngestedEvent(
                ontologyId, instanceId, otId, pk, prevLng, prevLat, lng, lat, altitude, speed, heading, ts, props));
        return payload;
    }

    /**
     * 供一期实时数据接入（Kafka/WS RealtimeJobManager）按本体编码与业务主键流式写入时空轨迹。
     */
    public Map<String, Object> ingestTrackByPk(String ontologyCode, String pkValue, double lng, double lat,
                                               double altitude, double speed, double heading) {
        List<Map<String, Object>> onts = jdbc.queryForList("SELECT id FROM ont_ontology WHERE code = ?", ontologyCode);
        if (onts.isEmpty()) throw new BusinessException(404, "实时流目标本体不存在: " + ontologyCode);
        Long ontId = ((Number) onts.get(0).get("id")).longValue();
        List<Long> instIds = jdbc.queryForList(
                "SELECT id FROM ont_object_instance WHERE ontology_id = ? AND pk_value = ? LIMIT 1",
                Long.class, ontId, pkValue);
        if (instIds.isEmpty()) throw new BusinessException(404, "实时流目标实例不存在: " + pkValue);
        return ingestTrackPoint(ontId, instIds.get(0), lng, lat, altitude, speed, heading, Instant.now().toString());
    }

    /**
     * 一键模拟实时轨迹推进（推进本体下所有带轨迹的移动目标一步）。
     */
    public List<Map<String, Object>> simulateTrackStep(Long ontologyId) {
        List<Map<String, Object>> movers = jdbc.queryForList(
                "SELECT DISTINCT ON (t.instance_id) t.instance_id, t.lng, t.lat, t.altitude, t.speed, t.heading " +
                "FROM ont_object_track t WHERE t.ontology_id = ? ORDER BY t.instance_id, t.recorded_at DESC", ontologyId);
        List<Map<String, Object>> pushed = new ArrayList<>();
        for (Map<String, Object> m : movers) {
            Long instId = ((Number) m.get("instance_id")).longValue();
            double lng = ((Number) m.get("lng")).doubleValue();
            double lat = ((Number) m.get("lat")).doubleValue();
            double alt = ((Number) m.get("altitude")).doubleValue();
            double spd = ((Number) m.get("speed")).doubleValue();
            double hdg = ((Number) m.get("heading")).doubleValue();
            double rad = Math.toRadians(hdg);
            double stepDeg = alt > 100 ? 0.08 : 0.03;
            double nLng = round4(lng + Math.sin(rad) * stepDeg);
            double nLat = round4(lat + Math.cos(rad) * stepDeg);
            double nHdg = round2((hdg + (Math.random() - 0.5) * 14 + 360) % 360);
            double nSpd = round2(Math.max(5, spd + (Math.random() - 0.5) * 4));
            double nAlt = alt > 0 ? round2(Math.max(200, alt + (Math.random() - 0.5) * 180)) : 0;
            pushed.add(ingestTrackPoint(ontologyId, instId, nLng, nLat, nAlt, nSpd, nHdg, Instant.now().toString()));
        }
        return pushed;
    }

    private Long insertObjType(Long ontId, Long groupId, String api, String disp, String cat, String icon, String color,
                               String pk, String title, String timeProp, List<Map<String, Object>> props, String geoCfg) {
        return jdbc.queryForObject(
                "INSERT INTO ont_object_type (ontology_id, group_id, api_name, display_name, category, icon, color, pk_property, title_property, time_property, properties_json, geo_config_json) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB)) RETURNING id",
                Long.class, ontId, groupId, api, disp, cat, icon, color, pk, title, timeProp, toJson(props), geoCfg);
    }

    private Long insertLinkType(Long ontId, String api, String disp, Long srcId, Long tgtId) {
        return jdbc.queryForObject(
                "INSERT INTO ont_link_type (ontology_id, api_name, display_name, source_type_id, target_type_id, direction) VALUES (?, ?, ?, ?, ?, 'DIRECTED') RETURNING id",
                Long.class, ontId, api, disp, srcId, tgtId);
    }

    private Map<String, Object> prop(String api, String disp, String type) {
        return Map.of("apiName", api, "displayName", disp, "dataType", type);
    }

    private double round4(double v) { return Math.round(v * 10000.0) / 10000.0; }
    private double round2(double v) { return Math.round(v * 100.0) / 100.0; }
    private double parseDoubleOr(Object o, double def) {
        if (o == null) return def;
        try { return Double.parseDouble(o.toString()); } catch (Exception e) { return def; }
    }
    private String toJson(Object o) { try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "{}"; } }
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
}
