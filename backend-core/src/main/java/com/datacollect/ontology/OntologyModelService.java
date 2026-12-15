package com.datacollect.ontology;

import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
public class OntologyModelService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final OntologyGraphStore graphStore;

    public OntologyModelService(JdbcTemplate jdbc, ObjectMapper objectMapper, OntologyGraphStore graphStore) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.graphStore = graphStore;
    }

    public List<Map<String, Object>> listOntologies() {
        return jdbc.queryForList(
                "SELECT o.*, " +
                "(SELECT COUNT(*) FROM ont_object_type ot WHERE ot.ontology_id = o.id) AS object_type_count, " +
                "(SELECT COUNT(*) FROM ont_link_type lt WHERE lt.ontology_id = o.id) AS link_type_count, " +
                "(SELECT COUNT(*) FROM ont_object_instance oi WHERE oi.ontology_id = o.id) AS object_count " +
                "FROM ont_ontology o ORDER BY o.id ASC");
    }

    public Long createOntology(String code, String name, String description, Long userId) {
        Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM ont_ontology WHERE code = ?", Integer.class, code);
        if (exists != null && exists > 0) throw new BusinessException("本体编码已存在: " + code);
        Long id = jdbc.queryForObject(
                "INSERT INTO ont_ontology (code, name, description, created_by) VALUES (?, ?, ?, ?) RETURNING id",
                Long.class, code.trim(), name.trim(), description, userId);
        jdbc.update("INSERT INTO ont_group (ontology_id, name, sort_order) VALUES (?, '默认分组', 1)", id);
        return id;
    }

    public void deleteOntology(Long id) {
        jdbc.update("DELETE FROM ont_ontology WHERE id = ?", id);
    }

    public void saveLayout(Long ontologyId, Map<String, Object> layout) {
        jdbc.update("UPDATE ont_ontology SET layout_json = CAST(? AS JSONB), updated_at = NOW() WHERE id = ?",
                toJson(layout), ontologyId);
    }

    public Map<String, Object> getFullModel(Long ontologyId, String keyword) {
        List<Map<String, Object>> oRows = jdbc.queryForList("SELECT * FROM ont_ontology WHERE id = ?", ontologyId);
        if (oRows.isEmpty()) throw new BusinessException(404, "本体不存在: " + ontologyId);
        Map<String, Object> ont = oRows.get(0);
        ont.put("layout", parseMap(ont.get("layout_json")));

        List<Map<String, Object>> groups = jdbc.queryForList(
                "SELECT * FROM ont_group WHERE ontology_id = ? ORDER BY sort_order, id", ontologyId);
        List<Map<String, Object>> sharedProps = jdbc.queryForList(
                "SELECT * FROM ont_shared_property WHERE ontology_id = ? ORDER BY id", ontologyId);
        List<Map<String, Object>> objectTypes = jdbc.queryForList(
                "SELECT * FROM ont_object_type WHERE ontology_id = ? ORDER BY id", ontologyId);
        List<Map<String, Object>> mirrors = jdbc.queryForList(
                "SELECT m.*, ot.api_name, ot.display_name, ot.category, ot.color FROM ont_object_mirror m " +
                "JOIN ont_object_type ot ON m.object_type_id = ot.id WHERE m.ontology_id = ? ORDER BY m.id", ontologyId);
        List<Map<String, Object>> linkTypes = jdbc.queryForList(
                "SELECT lt.*, s.api_name AS source_api_name, s.display_name AS source_name, " +
                "t.api_name AS target_api_name, t.display_name AS target_name " +
                "FROM ont_link_type lt " +
                "JOIN ont_object_type s ON lt.source_type_id = s.id " +
                "JOIN ont_object_type t ON lt.target_type_id = t.id " +
                "WHERE lt.ontology_id = ? ORDER BY lt.id", ontologyId);

        for (Map<String, Object> ot : objectTypes) {
            ot.put("properties", parseList(ot.get("properties_json")));
            ot.put("condIcons", parseList(ot.get("cond_icons_json")));
            ot.put("geoConfig", parseMap(ot.get("geo_config_json")));
        }
        for (Map<String, Object> lt : linkTypes) {
            lt.put("properties", parseList(lt.get("properties_json")));
        }

        if (keyword != null && !keyword.isBlank()) {
            String kw = keyword.trim().toLowerCase();
            objectTypes = objectTypes.stream().filter(o ->
                    str(o.get("api_name")).toLowerCase().contains(kw) ||
                    str(o.get("display_name")).toLowerCase().contains(kw)).toList();
            linkTypes = linkTypes.stream().filter(l ->
                    str(l.get("api_name")).toLowerCase().contains(kw) ||
                    str(l.get("display_name")).toLowerCase().contains(kw)).toList();
        }

        return Map.of(
                "ontology", ont,
                "groups", groups,
                "sharedProperties", sharedProps,
                "objectTypes", objectTypes,
                "mirrors", mirrors,
                "linkTypes", linkTypes
        );
    }

    // ==================== 分组 & 镜像 ====================
    public Long createGroup(Long ontologyId, String name) {
        return jdbc.queryForObject("INSERT INTO ont_group (ontology_id, name) VALUES (?, ?) RETURNING id",
                Long.class, ontologyId, name);
    }

    public void deleteGroup(Long id) {
        jdbc.update("DELETE FROM ont_group WHERE id = ?", id);
    }

    public Long createMirror(Long ontologyId, Long objectTypeId, Long targetGroupId, String aliasName) {
        return jdbc.queryForObject(
                "INSERT INTO ont_object_mirror (ontology_id, object_type_id, target_group_id, alias_name) VALUES (?, ?, ?, ?) RETURNING id",
                Long.class, ontologyId, objectTypeId, targetGroupId, aliasName);
    }

    public void deleteMirror(Long id) {
        jdbc.update("DELETE FROM ont_object_mirror WHERE id = ?", id);
    }

    // ==================== 对象类型 CRUD ====================
    public Long createObjectType(Long ontologyId, Map<String, Object> body) {
        Long groupId = body.get("groupId") != null ? Long.parseLong(body.get("groupId").toString()) : null;
        return jdbc.queryForObject(
                "INSERT INTO ont_object_type (ontology_id, group_id, api_name, display_name, category, icon, color, pk_property, title_property, time_property, properties_json, cond_icons_json, geo_config_json) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB), CAST(? AS JSONB)) RETURNING id",
                Long.class, ontologyId, groupId, body.get("apiName"), body.get("displayName"),
                str(body.get("category"), "ENTITY").toUpperCase(),
                str(body.get("icon"), "cube"), str(body.get("color"), "#0F4C81"),
                str(body.get("pkProperty"), "id"), str(body.get("titleProperty"), "name"),
                body.get("timeProperty"),
                toJson(body.getOrDefault("properties", List.of())),
                toJson(body.getOrDefault("condIcons", List.of())),
                toJson(body.getOrDefault("geoConfig", Map.of())));
    }

    public void updateObjectType(Long id, Map<String, Object> body) {
        Long groupId = body.get("groupId") != null ? Long.parseLong(body.get("groupId").toString()) : null;
        jdbc.update(
                "UPDATE ont_object_type SET group_id=?, display_name=?, category=?, icon=?, color=?, pk_property=?, title_property=?, time_property=?, " +
                "properties_json=CAST(? AS JSONB), cond_icons_json=CAST(? AS JSONB), geo_config_json=CAST(? AS JSONB), updated_at=NOW() WHERE id=?",
                groupId, body.get("displayName"), str(body.get("category"), "ENTITY").toUpperCase(),
                str(body.get("icon"), "cube"), str(body.get("color"), "#0F4C81"),
                str(body.get("pkProperty"), "id"), str(body.get("titleProperty"), "name"),
                body.get("timeProperty"),
                toJson(body.getOrDefault("properties", List.of())),
                toJson(body.getOrDefault("condIcons", List.of())),
                toJson(body.getOrDefault("geoConfig", Map.of())), id);
    }

    public void deleteObjectType(Long id) {
        jdbc.update("DELETE FROM ont_object_type WHERE id = ?", id);
    }

    // ==================== 关系类型 CRUD ====================
    public Long createLinkType(Long ontologyId, Map<String, Object> body) {
        return jdbc.queryForObject(
                "INSERT INTO ont_link_type (ontology_id, api_name, display_name, source_type_id, target_type_id, direction, pk_property, properties_json) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS JSONB)) RETURNING id",
                Long.class, ontologyId, body.get("apiName"), body.get("displayName"),
                Long.parseLong(body.get("sourceTypeId").toString()),
                Long.parseLong(body.get("targetTypeId").toString()),
                str(body.get("direction"), "DIRECTED").toUpperCase(),
                str(body.get("pkProperty"), "link_id"),
                toJson(body.getOrDefault("properties", List.of())));
    }

    public void updateLinkType(Long id, Map<String, Object> body) {
        jdbc.update(
                "UPDATE ont_link_type SET display_name=?, direction=?, pk_property=?, properties_json=CAST(? AS JSONB) WHERE id=?",
                body.get("displayName"), str(body.get("direction"), "DIRECTED").toUpperCase(),
                str(body.get("pkProperty"), "link_id"), toJson(body.getOrDefault("properties", List.of())), id);
    }

    public void deleteLinkType(Long id) {
        jdbc.update("DELETE FROM ont_link_type WHERE id = ?", id);
    }

    // ==================== 公共属性与跨对象统计分析 ====================
    public Long createSharedProperty(Long ontologyId, Map<String, Object> body) {
        return jdbc.queryForObject(
                "INSERT INTO ont_shared_property (ontology_id, api_name, display_name, data_type, description) VALUES (?, ?, ?, ?, ?) RETURNING id",
                Long.class, ontologyId, body.get("apiName"), body.get("displayName"),
                str(body.get("dataType"), "STRING").toUpperCase(), body.getOrDefault("description", ""));
    }

    public void deleteSharedProperty(Long id) {
        jdbc.update("DELETE FROM ont_shared_property WHERE id = ?", id);
    }

    public Map<String, Object> sharedPropertyStats(Long ontologyId, Long sharedPropertyId) {
        Map<String, Object> sp = jdbc.queryForMap("SELECT * FROM ont_shared_property WHERE id = ?", sharedPropertyId);
        List<Map<String, Object>> bindings = new ArrayList<>();
        List<Map<String, Object>> objTypes = jdbc.queryForList(
                "SELECT id, api_name, display_name, properties_json FROM ont_object_type WHERE ontology_id = ?", ontologyId);
        for (Map<String, Object> ot : objTypes) {
            for (Map<String, Object> p : parseList(ot.get("properties_json"))) {
                if (p.get("sharedPropertyId") != null && Long.parseLong(p.get("sharedPropertyId").toString()) == sharedPropertyId) {
                    bindings.add(Map.of("objectTypeId", ot.get("id"), "objectType", ot.get("display_name"), "propertyApiName", p.get("apiName"), "propertyLabel", p.get("displayName")));
                }
            }
        }
        List<Map<String, Object>> distribution = graphStore.aggregateSharedPropertyValues(ontologyId, sharedPropertyId);
        return Map.of("sharedProperty", sp, "refCount", bindings.size(), "bindings", bindings, "valueDistribution", distribution);
    }

    private String str(Object o) { return o == null ? "" : o.toString().trim(); }
    private String str(Object o, String def) { String s = str(o); return s.isEmpty() ? def : s; }
    private String toJson(Object o) { try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "{}"; } }
    private Map<String, Object> parseMap(Object o) { if (o == null) return Map.of(); try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return Map.of(); } }
    private List<Map<String, Object>> parseList(Object o) { if (o == null) return List.of(); try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); } }
}
