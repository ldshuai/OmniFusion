package com.datacollect.bi;

import com.datacollect.common.BusinessException;
import com.datacollect.common.PageResult;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.workspace.WorkspaceService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
public class BiService {

    private final JdbcTemplate jdbc;
    private final DataSourceService dataSourceService;
    private final ObjectMapper objectMapper;

    public BiService(JdbcTemplate jdbc, DataSourceService dataSourceService, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.dataSourceService = dataSourceService;
        this.objectMapper = objectMapper;
    }

    public List<Map<String, Object>> listFolders() {
        return jdbc.queryForList("SELECT * FROM bi_folder ORDER BY id ASC");
    }

    public Long createFolder(String name, Long parentId) {
        if (name == null || name.isBlank()) throw new BusinessException("目录名称不能为空");
        return jdbc.queryForObject("INSERT INTO bi_folder (name, parent_id) VALUES (?, ?) RETURNING id", Long.class, name.trim(), parentId);
    }

    public void deleteFolder(Long id) {
        jdbc.update("DELETE FROM bi_folder WHERE id = ?", id);
    }

    // ==================== 数据集全生命周期管理 ====================
    public List<Map<String, Object>> listDatasets(Long folderId) {
        List<Map<String, Object>> rows;
        if (folderId != null) {
            rows = jdbc.queryForList(
                    "SELECT b.*, f.name AS folder_name, d.name AS datasource_name, d.ds_type " +
                    "FROM bi_dataset b LEFT JOIN bi_folder f ON b.folder_id = f.id " +
                    "LEFT JOIN ds_datasource d ON b.datasource_id = d.id WHERE b.folder_id = ? ORDER BY b.id DESC", folderId);
        } else {
            rows = jdbc.queryForList(
                    "SELECT b.*, f.name AS folder_name, d.name AS datasource_name, d.ds_type " +
                    "FROM bi_dataset b LEFT JOIN bi_folder f ON b.folder_id = f.id " +
                    "LEFT JOIN ds_datasource d ON b.datasource_id = d.id ORDER BY b.id DESC");
        }
        rows.forEach(r -> r.put("fields", parseStringList(r.get("fields_json"))));
        return rows;
    }

    public Long saveDataset(Map<String, Object> body, Long userId) {
        Long id = parseLong(body.get("id"));
        Long folderId = parseLong(body.get("folderId"));
        String name = reqStr(body, "name");
        String sourceKind = strOr(body, "sourceKind", "DATASOURCE").toUpperCase();
        if ("ONTOLOGY".equals(sourceKind)) sourceKind = "WORKSPACE";
        Long datasourceId = parseLong(body.get("datasourceId"));
        String tableName = strOr(body, "tableName", "");
        String sqlText = strOr(body, "sqlText", "");
        Long workspaceId = parseLong(body.get("workspaceId"));
        if (workspaceId == null) workspaceId = parseLong(body.get("ontologyId"));
        Long wsObjectTypeId = parseLong(body.get("wsObjectTypeId"));
        if (wsObjectTypeId == null) wsObjectTypeId = parseLong(body.get("objectTypeId"));

        // 自动探测字段列表
        List<String> fields = new ArrayList<>();
        if (body.get("fields") instanceof List<?> fl && !fl.isEmpty()) {
            fl.forEach(x -> fields.add(String.valueOf(x)));
        } else {
            fields.addAll(detectFields(sourceKind, datasourceId, tableName, workspaceId, wsObjectTypeId));
        }

        if (id == null) {
            return jdbc.queryForObject(
                    "INSERT INTO bi_dataset (folder_id, name, source_kind, datasource_id, table_name, sql_text, workspace_id, ws_object_type_id, fields_json, created_by) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS JSONB), ?) RETURNING id",
                    Long.class, folderId, name, sourceKind, datasourceId, tableName, sqlText, workspaceId, wsObjectTypeId, toJson(fields), userId);
        } else {
            jdbc.update(
                    "UPDATE bi_dataset SET folder_id=?, name=?, source_kind=?, datasource_id=?, table_name=?, sql_text=?, workspace_id=?, ws_object_type_id=?, fields_json=CAST(? AS JSONB), updated_at=NOW() WHERE id=?",
                    folderId, name, sourceKind, datasourceId, tableName, sqlText, workspaceId, wsObjectTypeId, toJson(fields), id);
            return id;
        }
    }

    public void renameDataset(Long id, String name) {
        if (name == null || name.isBlank()) throw new BusinessException("新名称不能为空");
        jdbc.update("UPDATE bi_dataset SET name = ?, updated_at = NOW() WHERE id = ?", name.trim(), id);
    }

    public void moveDataset(Long id, Long folderId) {
        jdbc.update("UPDATE bi_dataset SET folder_id = ?, updated_at = NOW() WHERE id = ?", folderId, id);
    }

    public Long copyDataset(Long id, Long userId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM bi_dataset WHERE id = ?", id);
        if (rows.isEmpty()) throw new BusinessException(404, "数据集不存在: " + id);
        Map<String, Object> src = rows.get(0);
        return jdbc.queryForObject(
                "INSERT INTO bi_dataset (folder_id, name, source_kind, datasource_id, table_name, sql_text, workspace_id, ws_object_type_id, fields_json, created_by) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS JSONB), ?) RETURNING id",
                Long.class,
                src.get("folder_id"), src.get("name") + " - 副本",
                "ONTOLOGY".equals(src.get("source_kind")) ? "WORKSPACE" : src.get("source_kind"),
                src.get("datasource_id"), src.get("table_name"), src.get("sql_text"),
                src.get("workspace_id") != null ? src.get("workspace_id") : src.get("ontology_id"),
                src.get("ws_object_type_id") != null ? src.get("ws_object_type_id") : src.get("object_type_id"),
                src.get("fields_json") == null ? "[]" : src.get("fields_json").toString(), userId);
    }

    public void deleteDataset(Long id) {
        jdbc.update("DELETE FROM bi_dataset WHERE id = ?", id);
    }

    public Map<String, Object> previewDataset(Long id, int limit) {
        List<Map<String, Object>> rows = loadDatasetRows(id, Math.min(200, Math.max(10, limit)));
        List<String> cols = rows.isEmpty() ? List.of() : new ArrayList<>(rows.get(0).keySet());
        return Map.of("columns", cols, "rows", rows, "total", rows.size());
    }

    // ==================== 8 种指标聚合与多维下钻查询引擎 ====================
    @SuppressWarnings("unchecked")
    public Map<String, Object> queryWidgetData(Map<String, Object> spec) {
        Long datasetId = parseLong(spec.get("datasetId"));
        if (datasetId == null) throw new BusinessException("缺少 datasetId");
        String dimField = strOr(spec, "dimField", "");
        String seriesField = strOr(spec, "seriesField", "");
        String metricField = strOr(spec, "metricField", "");
        String aggOp = strOr(spec, "aggOp", "COUNT").toUpperCase();
        List<Map<String, Object>> filters = spec.get("filters") instanceof List<?> fl
                ? fl.stream().filter(Map.class::isInstance).map(m -> castMap((Map<?, ?>) m)).toList()
                : List.of();

        List<Map<String, Object>> rawRows = loadDatasetRows(datasetId, 1000);
        List<Map<String, Object>> filtered = rawRows.stream().filter(r -> matchesAllFilters(r, filters)).toList();

        // 计算全局 KPI 值（支持全部 8 种指标）
        double kpiValue = round2(computeAgg(filtered, metricField, aggOp));

        // 维度分组聚合
        String effectiveDim = dimField.isBlank() && !filtered.isEmpty() ? filtered.get(0).keySet().iterator().next() : dimField;
        Set<String> catSet = new LinkedHashSet<>();
        Set<String> seriesSet = new LinkedHashSet<>();
        Map<String, List<Map<String, Object>>> groupBucket = new LinkedHashMap<>();

        for (Map<String, Object> r : filtered) {
            String cat = r.get(effectiveDim) == null ? "(空)" : r.get(effectiveDim).toString();
            String ser = seriesField.isBlank() ? aggOp : (r.get(seriesField) == null ? "(空)" : r.get(seriesField).toString());
            catSet.add(cat);
            seriesSet.add(ser);
            groupBucket.computeIfAbsent(ser + "\u0000" + cat, k -> new ArrayList<>()).add(r);
        }

        List<String> categories = new ArrayList<>(catSet);
        List<String> seriesNames = new ArrayList<>(seriesSet);
        List<Map<String, Object>> seriesList = new ArrayList<>();
        for (String ser : seriesNames) {
            List<Double> vals = new ArrayList<>();
            for (String cat : categories) {
                List<Map<String, Object>> bucket = groupBucket.getOrDefault(ser + "\u0000" + cat, List.of());
                vals.add(bucket.isEmpty() ? 0.0 : round2(computeAgg(bucket, metricField, aggOp)));
            }
            seriesList.add(Map.of("name", ser, "data", vals));
        }

        // 汇总表行
        List<Map<String, Object>> summaryRows = new ArrayList<>();
        for (String cat : categories) {
            List<Map<String, Object>> catRows = filtered.stream()
                    .filter(r -> Objects.equals(r.get(effectiveDim) == null ? "(空)" : r.get(effectiveDim).toString(), cat))
                    .toList();
            summaryRows.add(Map.of(
                    "dimension", cat,
                    "count", catRows.size(),
                    "sum", round2(computeAgg(catRows, metricField, "SUM")),
                    "avg", round2(computeAgg(catRows, metricField, "AVG")),
                    "max", round2(computeAgg(catRows, metricField, "MAX")),
                    "min", round2(computeAgg(catRows, metricField, "MIN")),
                    "value", round2(computeAgg(catRows, metricField, aggOp))
            ));
        }

        return Map.of(
                "totalRows", filtered.size(),
                "kpiValue", kpiValue,
                "aggOp", aggOp,
                "categories", categories,
                "seriesNames", seriesNames,
                "series", seriesList,
                "summaryRows", summaryRows,
                "detailRows", filtered.stream().limit(50).toList()
        );
    }

    /**
     * 8 种指标计算方式：SUM / AVG / MAX / MIN / STDDEV / VARIANCE / COUNT / COUNT_DISTINCT
     */
    private double computeAgg(List<Map<String, Object>> rows, String metricField, String op) {
        if (rows.isEmpty()) return 0.0;
        if ("COUNT".equals(op)) return rows.size();
        if ("COUNT_DISTINCT".equals(op)) {
            if (metricField == null || metricField.isBlank()) return rows.size();
            return rows.stream().map(r -> r.get(metricField)).filter(Objects::nonNull).map(Object::toString).distinct().count();
        }
        List<Double> nums = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Object v = (metricField == null || metricField.isBlank()) ? 1.0 : r.get(metricField);
            if (v != null) {
                try { nums.add(Double.parseDouble(v.toString())); } catch (Exception ignored) {}
            }
        }
        if (nums.isEmpty()) return 0.0;
        double sum = nums.stream().mapToDouble(Double::doubleValue).sum();
        double avg = sum / nums.size();
        return switch (op) {
            case "SUM" -> sum;
            case "AVG" -> avg;
            case "MAX" -> nums.stream().mapToDouble(Double::doubleValue).max().orElse(0.0);
            case "MIN" -> nums.stream().mapToDouble(Double::doubleValue).min().orElse(0.0);
            case "VARIANCE" -> nums.stream().mapToDouble(x -> (x - avg) * (x - avg)).sum() / nums.size();
            case "STDDEV" -> Math.sqrt(nums.stream().mapToDouble(x -> (x - avg) * (x - avg)).sum() / nums.size());
            default -> nums.size();
        };
    }

    // ==================== 可视化大屏管理 ====================
    public List<Map<String, Object>> listDashboards() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM bi_dashboard ORDER BY id DESC");
        rows.forEach(r -> {
            r.put("layout", parseList(r.get("layout_json")));
            r.put("filters", parseList(r.get("filters_json")));
        });
        return rows;
    }

    public Long saveDashboard(Map<String, Object> body, Long userId) {
        Long id = parseLong(body.get("id"));
        String name = reqStr(body, "name");
        String desc = strOr(body, "description", "");
        String layoutJson = toJson(body.getOrDefault("layout", List.of()));
        String filtersJson = toJson(body.getOrDefault("filters", List.of()));
        if (id == null) {
            return jdbc.queryForObject(
                    "INSERT INTO bi_dashboard (name, description, layout_json, filters_json, created_by) " +
                    "VALUES (?, ?, CAST(? AS JSONB), CAST(? AS JSONB), ?) RETURNING id",
                    Long.class, name, desc, layoutJson, filtersJson, userId);
        } else {
            jdbc.update(
                    "UPDATE bi_dashboard SET name=?, description=?, layout_json=CAST(? AS JSONB), filters_json=CAST(? AS JSONB), updated_at=NOW() WHERE id=?",
                    name, desc, layoutJson, filtersJson, id);
            return id;
        }
    }

    public void deleteDashboard(Long id) {
        jdbc.update("DELETE FROM bi_dashboard WHERE id = ?", id);
    }

    // ==================== Helpers ====================
    private List<Map<String, Object>> loadDatasetRows(Long datasetId, int limit) {
        List<Map<String, Object>> dsRows = jdbc.queryForList("SELECT * FROM bi_dataset WHERE id = ?", datasetId);
        if (dsRows.isEmpty()) throw new BusinessException(404, "数据集不存在: " + datasetId);
        Map<String, Object> ds = dsRows.get(0);
        String kind = String.valueOf(ds.get("source_kind")).toUpperCase();

        if ("ONTOLOGY".equals(kind) || "WORKSPACE".equals(kind)) {
            Long wsId = parseLong(ds.get("workspace_id") != null ? ds.get("workspace_id") : ds.get("ontology_id"));
            Long otId = parseLong(ds.get("ws_object_type_id") != null ? ds.get("ws_object_type_id") : ds.get("object_type_id"));
            List<Map<String, Object>> insts = jdbc.queryForList(
                    "SELECT pk_value, title, props_json, event_time FROM ws_object_instance WHERE workspace_id = ? AND object_type_id = ? LIMIT ?",
                    wsId, otId, limit);
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> r : insts) {
                Map<String, Object> flat = new LinkedHashMap<>();
                flat.put("pk_value", r.get("pk_value"));
                flat.put("title", r.get("title"));
                flat.putAll(parseMap(r.get("props_json")));
                if (r.get("event_time") != null) flat.put("event_time", r.get("event_time").toString());
                out.add(flat);
            }
            return out;
        } else {
            Long datasourceId = parseLong(ds.get("datasource_id"));
            String tableName = String.valueOf(ds.get("table_name"));
            PageResult<Map<String, Object>> page = dataSourceService.queryTable(
                    datasourceId, new DataSourceConfigDto.QueryRequest(tableName, null, null, null, 1, Math.min(500, limit)));
            return page.records() == null ? List.of() : page.records();
        }
    }

    private List<String> detectFields(String kind, Long datasourceId, String tableName, Long ontId, Long otId) {
        try {
            if (("ONTOLOGY".equals(kind) || "WORKSPACE".equals(kind)) && otId != null) {
                List<Map<String, Object>> rows = jdbc.queryForList("SELECT properties_json FROM ws_object_type WHERE id = ?", otId);
                if (!rows.isEmpty()) {
                    return parseList(rows.get(0).get("properties_json")).stream()
                            .map(m -> String.valueOf(m.get("apiName"))).toList();
                }
            } else if (datasourceId != null && tableName != null && !tableName.isBlank()) {
                return dataSourceService.getTableSchema(datasourceId, tableName).stream()
                        .map(m -> String.valueOf(m.getOrDefault("columnName", m.getOrDefault("column_name", m.get("name")))))
                        .toList();
            }
        } catch (Exception ignored) {}
        return List.of();
    }

    private boolean matchesAllFilters(Map<String, Object> row, List<Map<String, Object>> filters) {
        for (Map<String, Object> f : filters) {
            String field = strOr(f, "field", "");
            String op = strOr(f, "op", "eq").toLowerCase();
            Object val = f.get("value");
            if (field.isBlank() || val == null || val.toString().isBlank()) continue;
            // 若当前数据集不包含该筛选字段则平滑忽略（支持多数据源大屏跨源联动）
            if (!row.containsKey(field)) continue;
            if (!WorkspaceService.matchesCondition(row.get(field), op, val)) return false;
        }
        return true;
    }

    private double round2(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return 0.0;
        return Math.round(v * 100.0) / 100.0;
    }

    private Long parseLong(Object o) {
        if (o == null || o.toString().isBlank()) return null;
        return Long.parseLong(o.toString());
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

    private String toJson(Object o) {
        try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "[]"; }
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
