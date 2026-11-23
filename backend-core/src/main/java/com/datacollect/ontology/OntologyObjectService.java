package com.datacollect.ontology;

import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

@Service
public class OntologyObjectService {
    private final JdbcTemplate jdbc;
    private final OntologyGraphStore graphStore;
    private final ObjectMapper objectMapper;
    private final ApplicationEventPublisher eventPublisher;

    public OntologyObjectService(JdbcTemplate jdbc, OntologyGraphStore graphStore,
                                 ObjectMapper objectMapper, ApplicationEventPublisher eventPublisher) {
        this.jdbc = jdbc;
        this.graphStore = graphStore;
        this.objectMapper = objectMapper;
        this.eventPublisher = eventPublisher;
    }

    public Map<String, Object> upsertObjectWithPolicy(Long ontologyId, Long objectTypeId, String pkValue,
                                                      String title, Map<String, Object> incomingProps,
                                                      List<String> incomingTags, String eventTimeIso,
                                                      Long fileId, String policy, String changeSource,
                                                      boolean enforceStateModel) {
        if (pkValue == null || pkValue.isBlank()) {
            throw new BusinessException("对象主键值不能为空");
        }
        String effectivePolicy = (policy == null || policy.isBlank()) ? "MERGE_NON_NULL" : policy.toUpperCase();
        Map<String, Object> props = incomingProps == null ? new LinkedHashMap<>() : new LinkedHashMap<>(incomingProps);
        List<String> tags = incomingTags == null ? new ArrayList<>() : new ArrayList<>(incomingTags);

        List<Map<String, Object>> existingList = jdbc.queryForList(
                "SELECT id, title, props_json, tags_json, event_time, file_id FROM ont_object_instance " +
                "WHERE ontology_id = ? AND object_type_id = ? AND pk_value = ?",
                ontologyId, objectTypeId, pkValue);

        if (existingList.isEmpty()) {
            String resolvedTitle = (title != null && !title.isBlank()) ? title : pkValue;
            Long id = graphStore.upsertObject(ontologyId, objectTypeId, pkValue, resolvedTitle, props, tags, eventTimeIso, fileId);
            eventPublisher.publishEvent(new OntologyObjectChangedEvent(
                    ontologyId, objectTypeId, id, pkValue, "CREATED", Map.of(), props, tags, changeSource));
            return Map.of("action", "CREATED", "id", id, "pkValue", pkValue);
        }

        Map<String, Object> existing = existingList.get(0);
        Long existingId = ((Number) existing.get("id")).longValue();
        if ("SKIP_EXISTING".equals(effectivePolicy)) {
            return Map.of("action", "SKIPPED", "id", existingId, "pkValue", pkValue);
        }

        Map<String, Object> beforeProps = parseMap(existing.get("props_json"));
        List<String> beforeTags = parseStringList(existing.get("tags_json"));
        Map<String, Object> mergedProps;
        List<String> mergedTags;

        if ("OVERWRITE".equals(effectivePolicy)) {
            mergedProps = new LinkedHashMap<>(props);
            mergedTags = new ArrayList<>(new LinkedHashSet<>(tags));
        } else {
            // MERGE_NON_NULL: 保留已有非空字段，仅用新数据中的非空值覆盖或补充
            mergedProps = new LinkedHashMap<>(beforeProps);
            for (Map.Entry<String, Object> e : props.entrySet()) {
                if (e.getValue() != null && !String.valueOf(e.getValue()).isBlank()) {
                    mergedProps.put(e.getKey(), e.getValue());
                }
            }
            Set<String> tagSet = new LinkedHashSet<>(beforeTags);
            tagSet.addAll(tags);
            mergedTags = new ArrayList<>(tagSet);
        }

        if (enforceStateModel) {
            validateStateTransitions(ontologyId, objectTypeId, beforeProps, mergedProps);
        }

        String resolvedTitle = (title != null && !title.isBlank()) ? title : String.valueOf(existing.get("title"));
        Long id = graphStore.upsertObject(ontologyId, objectTypeId, pkValue, resolvedTitle, mergedProps, mergedTags, eventTimeIso, fileId);
        eventPublisher.publishEvent(new OntologyObjectChangedEvent(
                ontologyId, objectTypeId, id, pkValue, "UPDATED", beforeProps, mergedProps, mergedTags, changeSource));
        return Map.of("action", "UPDATED", "id", id, "pkValue", pkValue);
    }

    public Map<String, Object> createObject(Long ontologyId, Long objectTypeId, String pkValue, String title,
                                            Map<String, Object> props, List<String> tags, String changeSource) {
        Integer cnt = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ont_object_instance WHERE ontology_id = ? AND object_type_id = ? AND pk_value = ?",
                Integer.class, ontologyId, objectTypeId, pkValue);
        if (cnt != null && cnt > 0) {
            throw new BusinessException("对象主键已存在: " + pkValue);
        }
        Map<String, Object> res = upsertObjectWithPolicy(ontologyId, objectTypeId, pkValue, title, props, tags, null, null, "OVERWRITE", changeSource, false);
        recordSyncLog(null, ontologyId, "OBJECT", objectTypeId, changeSource, "SUCCESS", 1, 1, 0, 0, null);
        return res;
    }

    public Map<String, Object> updateObject(Long ontologyId, Long objectTypeId, String pkValue, String title,
                                            Map<String, Object> props, List<String> tags, String changeSource) {
        Integer cnt = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ont_object_instance WHERE ontology_id = ? AND object_type_id = ? AND pk_value = ?",
                Integer.class, ontologyId, objectTypeId, pkValue);
        if (cnt == null || cnt == 0) {
            throw new BusinessException(404, "待修改对象不存在: " + pkValue);
        }
        Map<String, Object> res = upsertObjectWithPolicy(ontologyId, objectTypeId, pkValue, title, props, tags, null, null, "MERGE_NON_NULL", changeSource, true);
        recordSyncLog(null, ontologyId, "OBJECT", objectTypeId, changeSource, "SUCCESS", 1, 0, 1, 0, null);
        return res;
    }

    public void deleteObject(Long ontologyId, Long objectTypeId, String pkValue, String changeSource) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, props_json, tags_json FROM ont_object_instance WHERE ontology_id = ? AND object_type_id = ? AND pk_value = ?",
                ontologyId, objectTypeId, pkValue);
        if (rows.isEmpty()) {
            throw new BusinessException(404, "待删除对象不存在: " + pkValue);
        }
        Map<String, Object> row = rows.get(0);
        Long id = ((Number) row.get("id")).longValue();
        Map<String, Object> beforeProps = parseMap(row.get("props_json"));
        List<String> tags = parseStringList(row.get("tags_json"));
        jdbc.update("DELETE FROM ont_object_instance WHERE id = ?", id);
        eventPublisher.publishEvent(new OntologyObjectChangedEvent(
                ontologyId, objectTypeId, id, pkValue, "DELETED", beforeProps, Map.of(), tags, changeSource));
        recordSyncLog(null, ontologyId, "OBJECT", objectTypeId, changeSource, "SUCCESS", 1, 0, 0, 0, "Deleted pk=" + pkValue);
    }

    public Long createOrUpdateLink(Long ontologyId, Long linkTypeId, String pkValue,
                                   String sourcePk, String targetPk, Map<String, Object> props, String changeSource) {
        Map<String, Object> lt = jdbc.queryForMap(
                "SELECT source_type_id, target_type_id FROM ont_link_type WHERE id = ? AND ontology_id = ?",
                linkTypeId, ontologyId);
        Long srcTypeId = ((Number) lt.get("source_type_id")).longValue();
        Long tgtTypeId = ((Number) lt.get("target_type_id")).longValue();

        Long srcId = findObjectId(ontologyId, srcTypeId, sourcePk);
        Long tgtId = findObjectId(ontologyId, tgtTypeId, targetPk);
        if (srcId == null || tgtId == null) {
            throw new BusinessException("关系两端对象不存在: source=" + sourcePk + ", target=" + targetPk);
        }
        String linkPk = (pkValue == null || pkValue.isBlank()) ? (sourcePk + "->" + targetPk) : pkValue;
        Long id = graphStore.upsertLink(ontologyId, linkTypeId, linkPk, srcId, tgtId, props);
        recordSyncLog(null, ontologyId, "LINK", linkTypeId, changeSource, "SUCCESS", 1, 1, 0, 0, null);
        return id;
    }

    public void deleteLink(Long ontologyId, Long linkTypeId, String pkValue, String changeSource) {
        int affected = jdbc.update(
                "DELETE FROM ont_link_instance WHERE ontology_id = ? AND link_type_id = ? AND pk_value = ?",
                ontologyId, linkTypeId, pkValue);
        if (affected == 0) {
            throw new BusinessException(404, "待删除关系不存在: " + pkValue);
        }
        recordSyncLog(null, ontologyId, "LINK", linkTypeId, changeSource, "SUCCESS", 1, 0, 0, 0, "Deleted link pk=" + pkValue);
    }

    public Long findObjectId(Long ontologyId, Long objectTypeId, String pkValue) {
        List<Long> ids = jdbc.queryForList(
                "SELECT id FROM ont_object_instance WHERE ontology_id = ? AND object_type_id = ? AND pk_value = ?",
                Long.class, ontologyId, objectTypeId, pkValue);
        return ids.isEmpty() ? null : ids.get(0);
    }

    public void recordSyncLog(Long mappingId, Long ontologyId, String targetKind, Long targetId, String changeSource,
                              String status, long readRows, long createdRows, long updatedRows, long skippedRows, String errorMsg) {
        jdbc.update(
                "INSERT INTO ont_sync_log (mapping_id, ontology_id, target_kind, target_id, change_source, status, read_rows, created_rows, updated_rows, skipped_rows, error_message, started_at, finished_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW(), NOW())",
                mappingId, ontologyId, targetKind, targetId, changeSource, status, readRows, createdRows, updatedRows, skippedRows, errorMsg);
    }

    /**
     * 查询对象实例，支持按对象类型、关键词、属性过滤，并计算条件格式化图标。
     */
    public Map<String, Object> queryObjects(Long ontologyId, Long objectTypeId, String keyword,
                                            String propKey, String propVal, int page, int pageSize) {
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

        Long total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ont_object_instance oi" + where, Long.class, params.toArray());

        List<Object> qParams = new ArrayList<>(params);
        qParams.add(pageSize);
        qParams.add((Math.max(1, page) - 1) * pageSize);

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT oi.id, oi.ontology_id, oi.object_type_id, oi.pk_value, oi.title, oi.props_json, oi.tags_json, " +
                "oi.event_time, oi.created_at, oi.updated_at, " +
                "ot.api_name AS type_api_name, ot.display_name AS type_display_name, ot.category, ot.icon AS default_icon, ot.color AS default_color, ot.cond_icons_json " +
                "FROM ont_object_instance oi JOIN ont_object_type ot ON oi.object_type_id = ot.id " +
                where + " ORDER BY oi.updated_at DESC, oi.id DESC LIMIT ? OFFSET ?",
                qParams.toArray());

        List<Map<String, Object>> records = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> item = new LinkedHashMap<>(row);
            Map<String, Object> props = parseMap(row.get("props_json"));
            List<String> tags = parseStringList(row.get("tags_json"));
            List<Map<String, Object>> condRules = parseList(row.get("cond_icons_json"));

            item.put("props", props);
            item.put("tags", tags);
            Map<String, Object> resolved = evaluateConditionalIcon(
                    String.valueOf(row.get("default_icon")),
                    String.valueOf(row.get("default_color")),
                    props, condRules);
            item.put("resolvedIcon", resolved.get("icon"));
            item.put("resolvedColor", resolved.get("color"));
            item.put("resolvedLabel", resolved.get("label"));
            item.remove("cond_icons_json");
            records.add(item);
        }

        return Map.of("total", total == null ? 0L : total, "page", page, "pageSize", pageSize, "records", records);
    }

    public Map<String, Object> queryLinks(Long ontologyId, Long linkTypeId, String keyword, int page, int pageSize) {
        StringBuilder where = new StringBuilder(" WHERE li.ontology_id = ? ");
        List<Object> params = new ArrayList<>();
        params.add(ontologyId);
        if (linkTypeId != null) {
            where.append(" AND li.link_type_id = ? ");
            params.add(linkTypeId);
        }
        if (keyword != null && !keyword.isBlank()) {
            where.append(" AND (li.pk_value ILIKE ? OR src.title ILIKE ? OR tgt.title ILIKE ?) ");
            String kw = "%" + keyword.trim() + "%";
            params.add(kw);
            params.add(kw);
            params.add(kw);
        }
        Long total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ont_link_instance li " +
                "JOIN ont_object_instance src ON li.source_obj_id = src.id " +
                "JOIN ont_object_instance tgt ON li.target_obj_id = tgt.id " + where,
                Long.class, params.toArray());

        List<Object> qParams = new ArrayList<>(params);
        qParams.add(pageSize);
        qParams.add((Math.max(1, page) - 1) * pageSize);

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT li.id, li.ontology_id, li.link_type_id, li.pk_value, li.props_json, li.created_at, " +
                "lt.api_name AS link_api_name, lt.display_name AS link_display_name, lt.direction, " +
                "src.pk_value AS source_pk, src.title AS source_title, " +
                "tgt.pk_value AS target_pk, tgt.title AS target_title " +
                "FROM ont_link_instance li " +
                "JOIN ont_link_type lt ON li.link_type_id = lt.id " +
                "JOIN ont_object_instance src ON li.source_obj_id = src.id " +
                "JOIN ont_object_instance tgt ON li.target_obj_id = tgt.id " +
                where + " ORDER BY li.id DESC LIMIT ? OFFSET ?",
                qParams.toArray());

        for (Map<String, Object> row : rows) {
            row.put("props", parseMap(row.get("props_json")));
        }
        return Map.of("total", total == null ? 0L : total, "page", page, "pageSize", pageSize, "records", rows);
    }

    private void validateStateTransitions(Long ontologyId, Long objectTypeId,
                                          Map<String, Object> beforeProps, Map<String, Object> afterProps) {
        List<Map<String, Object>> models = jdbc.queryForList(
                "SELECT name, state_property, transitions_json FROM ont_state_model WHERE ontology_id = ? AND object_type_id = ?",
                ontologyId, objectTypeId);
        for (Map<String, Object> m : models) {
            String prop = String.valueOf(m.get("state_property"));
            Object oldVal = beforeProps.get(prop);
            Object newVal = afterProps.get(prop);
            if (oldVal == null || newVal == null || Objects.equals(String.valueOf(oldVal), String.valueOf(newVal))) {
                continue;
            }
            List<Map<String, Object>> transitions = parseList(m.get("transitions_json"));
            if (transitions.isEmpty()) continue;
            boolean allowed = transitions.stream().anyMatch(t ->
                    Objects.equals(String.valueOf(t.get("from")), String.valueOf(oldVal)) &&
                    Objects.equals(String.valueOf(t.get("to")), String.valueOf(newVal)));
            if (!allowed) {
                throw new BusinessException("状态模型 [" + m.get("name") + "] 禁止状态流转: " + oldVal + " -> " + newVal);
            }
        }
    }

    private Map<String, Object> evaluateConditionalIcon(String defaultIcon, String defaultColor,
                                                        Map<String, Object> props, List<Map<String, Object>> rules) {
        for (Map<String, Object> rule : rules) {
            String field = String.valueOf(rule.getOrDefault("field", ""));
            String op = String.valueOf(rule.getOrDefault("op", "==")).toLowerCase();
            Object expected = rule.get("value");
            Object actual = props.get(field);
            if (matchesCondition(actual, op, expected)) {
                return Map.of(
                        "icon", String.valueOf(rule.getOrDefault("icon", defaultIcon)),
                        "color", String.valueOf(rule.getOrDefault("color", defaultColor)),
                        "label", String.valueOf(rule.getOrDefault("label", ""))
                );
            }
        }
        return Map.of("icon", defaultIcon, "color", defaultColor, "label", "");
    }

    public static boolean matchesCondition(Object actual, String op, Object expected) {
        if ("is_null".equals(op)) return actual == null || String.valueOf(actual).isBlank();
        if ("not_null".equals(op)) return actual != null && !String.valueOf(actual).isBlank();
        if (actual == null) return false;
        String sActual = String.valueOf(actual);
        String sExp = expected == null ? "" : String.valueOf(expected);
        return switch (op) {
            case "==", "eq", "=" -> sActual.equalsIgnoreCase(sExp);
            case "!=", "ne" -> !sActual.equalsIgnoreCase(sExp);
            case "contains", "like" -> sActual.toLowerCase().contains(sExp.toLowerCase());
            case ">", "gt" -> compareNum(sActual, sExp) > 0;
            case ">=", "gte" -> compareNum(sActual, sExp) >= 0;
            case "<", "lt" -> compareNum(sActual, sExp) < 0;
            case "<=", "lte" -> compareNum(sActual, sExp) <= 0;
            default -> false;
        };
    }

    private static int compareNum(String a, String b) {
        try {
            return Double.compare(Double.parseDouble(a), Double.parseDouble(b));
        } catch (Exception e) {
            return a.compareTo(b);
        }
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
}
