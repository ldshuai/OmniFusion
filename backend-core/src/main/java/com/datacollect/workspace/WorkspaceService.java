package com.datacollect.workspace;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

/**
 * 独立工作空间服务（替代已退役的本体存储依赖）。
 * 承载工作空间、空间对象类型、实例、轨迹与共享条件求值逻辑。
 */
@Service
public class WorkspaceService {

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final ApplicationEventPublisher eventPublisher;

    public WorkspaceService(JdbcTemplate jdbc, ObjectMapper objectMapper, ApplicationEventPublisher eventPublisher) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.eventPublisher = eventPublisher;
    }

    public List<Map<String, Object>> listWorkspaces() {
        return jdbc.queryForList(
                "SELECT id, code, name, description, version, created_at, updated_at " +
                "FROM ws_workspace ORDER BY id ASC");
    }

    public Map<String, Object> getWorkspaceModel(Long workspaceId) {
        List<Map<String, Object>> ws = jdbc.queryForList(
                "SELECT id, code, name, description, version, created_at, updated_at " +
                "FROM ws_workspace WHERE id = ?", workspaceId);
        List<Map<String, Object>> types = jdbc.queryForList(
                "SELECT id, api_name, display_name, category, icon, color, pk_property, title_property, " +
                "time_property, properties_json, geo_config_json " +
                "FROM ws_object_type WHERE workspace_id = ? ORDER BY id ASC", workspaceId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("workspace", ws.isEmpty() ? Map.of() : ws.get(0));
        out.put("objectTypes", types);
        out.put("linkTypes", List.of());
        return out;
    }

    public Optional<Long> findWorkspaceIdByCode(String code) {
        List<Long> ids = jdbc.queryForList(
                "SELECT id FROM ws_workspace WHERE code = ?", Long.class, code);
        return ids.isEmpty() ? Optional.empty() : Optional.of(ids.get(0));
    }

    public Long ensureWorkspace(String code, String name, String description, Long createdBy) {
        return jdbc.queryForObject(
                "INSERT INTO ws_workspace (code, name, description, created_by) " +
                "VALUES (?, ?, ?, ?) " +
                "ON CONFLICT (code) DO UPDATE SET name = EXCLUDED.name " +
                "RETURNING id",
                Long.class, code, name, description, createdBy);
    }

    public Long upsertObject(Long workspaceId, Long objectTypeId, String pkValue, String title,
                             Map<String, Object> props, List<String> tags, Instant eventTime, Long fileId) {
        Map<String, Object> safeProps = props == null ? Map.of() : props;
        List<String> safeTags = tags == null ? List.of() : tags;
        String propsJson = toJson(safeProps);
        String tagsJson = toJson(safeTags);
        String searchText = ((title == null ? "" : title) + " " + pkValue + " " + propsJson).toLowerCase();

        Double lng = toNullableDouble(safeProps.get("longitude"));
        Double lat = toNullableDouble(safeProps.get("latitude"));
        Double alt = toNullableDouble(safeProps.get("altitude"));
        boolean hasGeom = lng != null && lat != null;

        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT id, props_json FROM ws_object_instance WHERE workspace_id = ? AND object_type_id = ? AND pk_value = ?",
                workspaceId, objectTypeId, pkValue);

        Map<String, Object> beforeProps = existing.isEmpty() ? Map.of() : parseMap(existing.get(0).get("props_json"));
        String changeType = existing.isEmpty() ? "CREATED" : "UPDATED";
        Long id;
        if (existing.isEmpty()) {
            if (hasGeom) {
                id = jdbc.queryForObject(
                        "INSERT INTO ws_object_instance (workspace_id, object_type_id, pk_value, title, props_json, tags_json, event_time, file_id, geom, search_text) " +
                        "VALUES (?, ?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB), ?, ?, ST_SetSRID(ST_MakePoint(?, ?, ?), 4326), ?) RETURNING id",
                        Long.class, workspaceId, objectTypeId, pkValue, title, propsJson, tagsJson,
                        eventTime == null ? null : Timestamp.from(eventTime), fileId,
                        lng, lat, alt == null ? 0.0 : alt, searchText);
            } else {
                id = jdbc.queryForObject(
                        "INSERT INTO ws_object_instance (workspace_id, object_type_id, pk_value, title, props_json, tags_json, event_time, file_id, search_text) " +
                        "VALUES (?, ?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB), ?, ?, ?) RETURNING id",
                        Long.class, workspaceId, objectTypeId, pkValue, title, propsJson, tagsJson,
                        eventTime == null ? null : Timestamp.from(eventTime), fileId, searchText);
            }
        } else {
            id = ((Number) existing.get(0).get("id")).longValue();
            if (hasGeom) {
                jdbc.update(
                        "UPDATE ws_object_instance SET title=?, props_json=CAST(? AS JSONB), tags_json=CAST(? AS JSONB), " +
                        "event_time=?, file_id=?, geom=ST_SetSRID(ST_MakePoint(?, ?, ?), 4326), search_text=?, updated_at=NOW() WHERE id=?",
                        title, propsJson, tagsJson, eventTime == null ? null : Timestamp.from(eventTime),
                        fileId, lng, lat, alt == null ? 0.0 : alt, searchText, id);
            } else {
                jdbc.update(
                        "UPDATE ws_object_instance SET title=?, props_json=CAST(? AS JSONB), tags_json=CAST(? AS JSONB), " +
                        "event_time=?, file_id=?, search_text=?, updated_at=NOW() WHERE id=?",
                        title, propsJson, tagsJson, eventTime == null ? null : Timestamp.from(eventTime),
                        fileId, searchText, id);
            }
        }

        eventPublisher.publishEvent(new WorkspaceObjectChangedEvent(
                workspaceId, objectTypeId, id, pkValue, changeType, beforeProps, safeProps, safeTags));
        return id;
    }

    /**
     * 通用属性条件匹配（供 BI 筛选、自动化触发与告警评估复用）。
     */
    public static boolean matchesCondition(Object actual, String op, Object expected) {
        String normOp = op == null ? "eq" : op.trim().toLowerCase(Locale.ROOT);
        if ("isnull".equals(normOp) || "is_null".equals(normOp)) {
            return actual == null || actual.toString().isBlank();
        }
        if ("notnull".equals(normOp) || "is_not_null".equals(normOp)) {
            return actual != null && !actual.toString().isBlank();
        }
        if (actual == null) {
            return "ne".equals(normOp) || "!=".equals(normOp);
        }
        String actualStr = actual.toString();
        String expectedStr = expected == null ? "" : expected.toString();

        BigDecimal aNum = tryDecimal(actual);
        BigDecimal eNum = tryDecimal(expected);
        if (aNum != null && eNum != null) {
            int cmp = aNum.compareTo(eNum);
            return switch (normOp) {
                case "eq", "=", "==" -> cmp == 0;
                case "ne", "!=", "<>" -> cmp != 0;
                case "gt", ">" -> cmp > 0;
                case "gte", "ge", ">=" -> cmp >= 0;
                case "lt", "<" -> cmp < 0;
                case "lte", "le", "<=" -> cmp <= 0;
                case "contains" -> actualStr.contains(expectedStr);
                case "in" -> matchesIn(actualStr, expected);
                default -> cmp == 0;
            };
        }

        return switch (normOp) {
            case "eq", "=", "==" -> actualStr.equalsIgnoreCase(expectedStr);
            case "ne", "!=", "<>" -> !actualStr.equalsIgnoreCase(expectedStr);
            case "gt", ">" -> actualStr.compareToIgnoreCase(expectedStr) > 0;
            case "gte", "ge", ">=" -> actualStr.compareToIgnoreCase(expectedStr) >= 0;
            case "lt", "<" -> actualStr.compareToIgnoreCase(expectedStr) < 0;
            case "lte", "le", "<=" -> actualStr.compareToIgnoreCase(expectedStr) <= 0;
            case "contains", "like" -> actualStr.toLowerCase(Locale.ROOT).contains(expectedStr.toLowerCase(Locale.ROOT));
            case "startswith" -> actualStr.toLowerCase(Locale.ROOT).startsWith(expectedStr.toLowerCase(Locale.ROOT));
            case "endswith" -> actualStr.toLowerCase(Locale.ROOT).endsWith(expectedStr.toLowerCase(Locale.ROOT));
            case "in" -> matchesIn(actualStr, expected);
            default -> actualStr.equalsIgnoreCase(expectedStr);
        };
    }

    private static boolean matchesIn(String actualStr, Object expected) {
        if (expected instanceof Collection<?> col) {
            return col.stream().anyMatch(v -> actualStr.equalsIgnoreCase(String.valueOf(v)));
        }
        if (expected == null) return false;
        for (String part : expected.toString().split(",")) {
            if (actualStr.equalsIgnoreCase(part.trim())) return true;
        }
        return false;
    }

    private static BigDecimal tryDecimal(Object val) {
        if (val == null) return null;
        if (val instanceof BigDecimal bd) return bd;
        if (val instanceof Number n) return new BigDecimal(n.toString());
        try {
            return new BigDecimal(val.toString().trim());
        } catch (Exception e) {
            return null;
        }
    }

    private static Double toNullableDouble(Object val) {
        if (val == null) return null;
        if (val instanceof Number n) return n.doubleValue();
        try {
            String s = val.toString().trim();
            return s.isEmpty() ? null : Double.parseDouble(s);
        } catch (Exception e) {
            return null;
        }
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }

    private Map<String, Object> parseMap(Object raw) {
        if (raw == null) return Map.of();
        try {
            return objectMapper.readValue(raw.toString(), new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }
}
