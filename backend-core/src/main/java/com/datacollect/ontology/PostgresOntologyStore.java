package com.datacollect.ontology;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.stream.Collectors;

@Component
public class PostgresOntologyStore implements OntologyGraphStore {
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public PostgresOntologyStore(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    @Override
    public Long upsertObject(Long ontologyId, Long objectTypeId, String pkValue, String title,
                             Map<String, Object> props, List<String> tags, String eventTimeIso, Long fileId) {
        String propsJson = toJson(props == null ? Map.of() : props);
        String tagsJson = toJson(tags == null ? List.of() : tags);
        String searchText = buildSearchText(pkValue, title, props, tags);
        Long id = jdbc.queryForObject(
                "INSERT INTO ont_object_instance (ontology_id, object_type_id, pk_value, title, props_json, tags_json, event_time, file_id, search_text, updated_at) " +
                "VALUES (?, ?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB), CAST(? AS TIMESTAMPTZ), ?, ?, NOW()) " +
                "ON CONFLICT (ontology_id, object_type_id, pk_value) DO UPDATE SET " +
                "title = EXCLUDED.title, props_json = EXCLUDED.props_json, tags_json = EXCLUDED.tags_json, " +
                "event_time = COALESCE(EXCLUDED.event_time, ont_object_instance.event_time), " +
                "file_id = COALESCE(EXCLUDED.file_id, ont_object_instance.file_id), " +
                "search_text = EXCLUDED.search_text, updated_at = NOW() RETURNING id",
                Long.class, ontologyId, objectTypeId, pkValue, title, propsJson, tagsJson, eventTimeIso, fileId, searchText);

        // 若属性包含经纬度（或对象类型配置了 geo_config_json），自动同步更新 PostGIS PointZ 空间列
        syncGeometryIfPresent(id, objectTypeId, props);
        return id;
    }

    private void syncGeometryIfPresent(Long instanceId, Long objectTypeId, Map<String, Object> props) {
        if (instanceId == null || props == null || props.isEmpty()) return;
        try {
            String lngField = "longitude";
            String latField = "latitude";
            String altField = "altitude";
            List<Map<String, Object>> otRows = jdbc.queryForList("SELECT geo_config_json FROM ont_object_type WHERE id = ?", objectTypeId);
            if (!otRows.isEmpty() && otRows.get(0).get("geo_config_json") != null) {
                Map<String, Object> geoCfg = objectMapper.readValue(otRows.get(0).get("geo_config_json").toString(), new TypeReference<>() {});
                if (geoCfg.get("lngField") != null) lngField = geoCfg.get("lngField").toString();
                if (geoCfg.get("latField") != null) latField = geoCfg.get("latField").toString();
                if (geoCfg.get("altField") != null) altField = geoCfg.get("altField").toString();
            }
            Double lng = parseDouble(props.get(lngField), props.get("lng"));
            Double lat = parseDouble(props.get(latField), props.get("lat"));
            if (lng != null && lat != null && Math.abs(lng) <= 180 && Math.abs(lat) <= 90) {
                Double alt = parseDouble(props.get(altField), props.get("alt"));
                double z = alt == null ? 0.0 : alt;
                jdbc.update(
                        "UPDATE ont_object_instance SET geom = ST_SetSRID(ST_MakePoint(?, ?, ?), 4326) WHERE id = ?",
                        lng, lat, z, instanceId);
            }
        } catch (Exception ignored) {}
    }

    private Double parseDouble(Object primary, Object fallback) {
        Object v = primary != null ? primary : fallback;
        if (v == null || v.toString().isBlank()) return null;
        try { return Double.parseDouble(v.toString()); } catch (Exception e) { return null; }
    }

    @Override
    public Long upsertLink(Long ontologyId, Long linkTypeId, String pkValue, Long sourceObjId, Long targetObjId,
                           Map<String, Object> props) {
        return jdbc.queryForObject(
                "INSERT INTO ont_link_instance (ontology_id, link_type_id, pk_value, source_obj_id, target_obj_id, props_json) " +
                "VALUES (?, ?, ?, ?, ?, CAST(? AS JSONB)) " +
                "ON CONFLICT (ontology_id, link_type_id, pk_value) DO UPDATE SET props_json = EXCLUDED.props_json RETURNING id",
                Long.class, ontologyId, linkTypeId, pkValue, sourceObjId, targetObjId, toJson(props == null ? Map.of() : props));
    }

    @Override
    public List<Map<String, Object>> aggregateSharedPropertyValues(Long ontologyId, Long sharedPropertyId) {
        // 找出绑定了该公共属性的所有对象类型及其各自的属性名（支持不同名称属性的跨对象统一统计）
        List<Map<String, Object>> objTypes = jdbc.queryForList(
                "SELECT id, api_name, display_name, properties_json FROM ont_object_type WHERE ontology_id = ?", ontologyId);

        Map<String, Long> valueCounts = new LinkedHashMap<>();
        Map<String, Set<String>> valueSources = new LinkedHashMap<>();

        for (Map<String, Object> ot : objTypes) {
            Long otId = ((Number) ot.get("id")).longValue();
            String otName = String.valueOf(ot.get("display_name"));
            List<Map<String, Object>> props = parseList(ot.get("properties_json"));
            for (Map<String, Object> p : props) {
                Object spId = p.get("sharedPropertyId");
                if (spId != null && Long.parseLong(spId.toString()) == sharedPropertyId) {
                    String propKey = String.valueOf(p.get("apiName"));
                    List<Map<String, Object>> dist = jdbc.queryForList(
                            "SELECT props_json ->> ? AS val, COUNT(*) AS cnt FROM ont_object_instance " +
                            "WHERE ontology_id = ? AND object_type_id = ? AND props_json ->> ? IS NOT NULL GROUP BY 1",
                            propKey, ontologyId, otId, propKey);
                    for (Map<String, Object> row : dist) {
                        Object v = row.get("val");
                        if (v == null || v.toString().isBlank()) continue;
                        String sVal = v.toString();
                        long c = ((Number) row.get("cnt")).longValue();
                        valueCounts.merge(sVal, c, Long::sum);
                        valueSources.computeIfAbsent(sVal, k -> new LinkedHashSet<>()).add(otName + "." + propKey);
                    }
                }
            }
        }

        return valueCounts.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .limit(50)
                .map(e -> Map.<String, Object>of(
                        "value", e.getKey(),
                        "count", e.getValue(),
                        "sources", new ArrayList<>(valueSources.getOrDefault(e.getKey(), Set.of()))
                ))
                .toList();
    }

    private String buildSearchText(String pk, String title, Map<String, Object> props, List<String> tags) {
        StringBuilder sb = new StringBuilder();
        if (pk != null) sb.append(pk).append(' ');
        if (title != null) sb.append(title).append(' ');
        if (props != null) {
            sb.append(props.values().stream().filter(Objects::nonNull).map(Object::toString).collect(Collectors.joining(" "))).append(' ');
        }
        if (tags != null) {
            sb.append(String.join(" ", tags));
        }
        return sb.toString().trim();
    }

    private String toJson(Object o) {
        try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "{}"; }
    }

    private List<Map<String, Object>> parseList(Object o) {
        if (o == null) return List.of();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); }
    }
}
