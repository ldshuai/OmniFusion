package com.datacollect.bi;

import com.datacollect.common.BusinessException;
import com.datacollect.common.PageResult;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.ontology.OntologyObjectService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@Order(105)
public class BiService implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(BiService.class);

    private final JdbcTemplate jdbc;
    private final DataSourceService dataSourceService;
    private final ObjectMapper objectMapper;

    public BiService(JdbcTemplate jdbc, DataSourceService dataSourceService, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.dataSourceService = dataSourceService;
        this.objectMapper = objectMapper;
    }

    @Override
    public void run(ApplicationArguments args) {
        seedSampleBiAssets();
    }

    public void seedSampleBiAssets() {
        try {
            Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM bi_dataset", Integer.class);
            if (cnt != null && cnt > 0) return;

            Long f1 = jdbc.queryForObject("INSERT INTO bi_folder (name) VALUES ('交易主题数据集') RETURNING id", Long.class);
            Long f2 = jdbc.queryForObject("INSERT INTO bi_folder (name) VALUES ('本体融合数据集') RETURNING id", Long.class);

            List<Map<String, Object>> dsList = jdbc.queryForList("SELECT id FROM ds_datasource ORDER BY id ASC LIMIT 1");
            Long dsId = dsList.isEmpty() ? null : ((Number) dsList.get(0).get("id")).longValue();

            Long ds1Id = null;
            if (dsId != null) {
                ds1Id = jdbc.queryForObject(
                        "INSERT INTO bi_dataset (folder_id, name, source_kind, datasource_id, table_name, fields_json, created_by) " +
                        "VALUES (?, '一期演示订单表 (demo_orders)', 'DATASOURCE', ?, 'demo_orders', CAST(? AS JSONB), 1) RETURNING id",
                        Long.class, f1, dsId,
                        toJson(List.of("order_no", "customer_name", "region", "amount", "status", "created_at")));
            }

            List<Map<String, Object>> onts = jdbc.queryForList("SELECT id FROM ont_ontology WHERE code = 'trade_kg'");
            Long ds2Id = null;
            if (!onts.isEmpty()) {
                Long ontId = ((Number) onts.get(0).get("id")).longValue();
                List<Map<String, Object>> ots = jdbc.queryForList(
                        "SELECT id FROM ont_object_type WHERE ontology_id = ? AND api_name = 'Order'", ontId);
                if (!ots.isEmpty()) {
                    Long otId = ((Number) ots.get(0).get("id")).longValue();
                    ds2Id = jdbc.queryForObject(
                            "INSERT INTO bi_dataset (folder_id, name, source_kind, ontology_id, object_type_id, fields_json, created_by) " +
                            "VALUES (?, '二期本体交易订单集 (trade_kg.Order)', 'ONTOLOGY', ?, ?, CAST(? AS JSONB), 1) RETURNING id",
                            Long.class, f2, ontId, otId,
                            toJson(List.of("order_no", "amount", "status", "ship_region", "order_time")));
                }
            }

            Long primaryDs = ds1Id != null ? ds1Id : ds2Id;
            Long ontDs = ds2Id != null ? ds2Id : primaryDs;
            if (primaryDs != null) {
                List<Map<String, Object>> widgets = List.of(
                        Map.of("id", "w1", "title", "交易总金额 (SUM)", "chartType", "kpi", "datasetId", primaryDs, "dimField", "region", "metricField", "amount", "aggOp", "SUM", "colSpan", 3, "height", 170),
                        Map.of("id", "w2", "title", "订单均价完成度 (水波图)", "chartType", "liquid", "datasetId", primaryDs, "dimField", "region", "metricField", "amount", "aggOp", "AVG", "colSpan", 3, "height", 170),
                        Map.of("id", "w3", "title", "单笔峰值监控 (仪表盘)", "chartType", "gauge", "datasetId", primaryDs, "dimField", "region", "metricField", "amount", "aggOp", "MAX", "colSpan", 3, "height", 170),
                        Map.of("id", "w4", "title", "金额离散度 (标准差)", "chartType", "kpi", "datasetId", primaryDs, "dimField", "region", "metricField", "amount", "aggOp", "STDDEV", "colSpan", 3, "height", 170),
                        Map.of("id", "w5", "title", "各区域订单金额分布 (分组柱状图)", "chartType", "grouped_bar", "datasetId", primaryDs, "dimField", "region", "seriesField", "status", "metricField", "amount", "aggOp", "SUM", "colSpan", 6, "height", 280),
                        Map.of("id", "w6", "title", "本体订单状态构成 (瀑布图)", "chartType", "waterfall", "datasetId", ontDs, "dimField", "status", "metricField", "amount", "aggOp", "SUM", "colSpan", 6, "height", 280),
                        Map.of("id", "w7", "title", "区域订单趋势 (面积图)", "chartType", "area", "datasetId", primaryDs, "dimField", "region", "metricField", "amount", "aggOp", "AVG", "colSpan", 6, "height", 260),
                        Map.of("id", "w8", "title", "订单汇总分析表", "chartType", "summary_table", "datasetId", primaryDs, "dimField", "region", "metricField", "amount", "aggOp", "SUM", "colSpan", 6, "height", 260)
                );
                jdbc.update(
                        "INSERT INTO bi_dashboard (name, description, layout_json, filters_json, created_by) " +
                        "VALUES ('数据采集与融合运营分析大屏', '多源关系库与动态本体联合可视化大屏，支持点击联动下钻', CAST(? AS JSONB), CAST('[]' AS JSONB), 1)",
                        toJson(widgets));
            }
            log.info("已初始化示例 BI 目录、数据集与可视化大屏");
        } catch (Exception e) {
            log.warn("示例 BI 资产初始化跳过: {}", e.getMessage());
        }
    }

    // ==================== 目录管理 ====================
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
        Long datasourceId = parseLong(body.get("datasourceId"));
        String tableName = strOr(body, "tableName", "");
        String sqlText = strOr(body, "sqlText", "");
        Long ontologyId = parseLong(body.get("ontologyId"));
        Long objectTypeId = parseLong(body.get("objectTypeId"));

        // 自动探测字段列表
        List<String> fields = new ArrayList<>();
        if (body.get("fields") instanceof List<?> fl && !fl.isEmpty()) {
            fl.forEach(x -> fields.add(String.valueOf(x)));
        } else {
            fields.addAll(detectFields(sourceKind, datasourceId, tableName, ontologyId, objectTypeId));
        }

        if (id == null) {
            return jdbc.queryForObject(
                    "INSERT INTO bi_dataset (folder_id, name, source_kind, datasource_id, table_name, sql_text, ontology_id, object_type_id, fields_json, created_by) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS JSONB), ?) RETURNING id",
                    Long.class, folderId, name, sourceKind, datasourceId, tableName, sqlText, ontologyId, objectTypeId, toJson(fields), userId);
        } else {
            jdbc.update(
                    "UPDATE bi_dataset SET folder_id=?, name=?, source_kind=?, datasource_id=?, table_name=?, sql_text=?, ontology_id=?, object_type_id=?, fields_json=CAST(? AS JSONB), updated_at=NOW() WHERE id=?",
                    folderId, name, sourceKind, datasourceId, tableName, sqlText, ontologyId, objectTypeId, toJson(fields), id);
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
                "INSERT INTO bi_dataset (folder_id, name, source_kind, datasource_id, table_name, sql_text, ontology_id, object_type_id, fields_json, created_by) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS JSONB), ?) RETURNING id",
                Long.class,
                src.get("folder_id"), src.get("name") + " - 副本", src.get("source_kind"),
                src.get("datasource_id"), src.get("table_name"), src.get("sql_text"),
                src.get("ontology_id"), src.get("object_type_id"),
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

        if ("ONTOLOGY".equals(kind)) {
            Long ontId = parseLong(ds.get("ontology_id"));
            Long otId = parseLong(ds.get("object_type_id"));
            List<Map<String, Object>> insts = jdbc.queryForList(
                    "SELECT pk_value, title, props_json, event_time FROM ont_object_instance WHERE ontology_id = ? AND object_type_id = ? LIMIT ?",
                    ontId, otId, limit);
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
            if ("ONTOLOGY".equals(kind) && otId != null) {
                List<Map<String, Object>> rows = jdbc.queryForList("SELECT properties_json FROM ont_object_type WHERE id = ?", otId);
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
            if (!OntologyObjectService.matchesCondition(row.get(field), op, val)) return false;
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
