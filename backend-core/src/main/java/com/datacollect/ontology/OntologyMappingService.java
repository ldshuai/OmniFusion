package com.datacollect.ontology;

import com.datacollect.common.BusinessException;
import com.datacollect.common.PageResult;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.scheduler.TaskSchedulerService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.*;
import java.util.*;

@Service
@Order(90)
public class OntologyMappingService implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(OntologyMappingService.class);

    private final JdbcTemplate jdbc;
    private final DataSourceService dataSourceService;
    private final OntologyObjectService objectService;
    private final TaskSchedulerService schedulerService;
    private final ObjectMapper objectMapper;

    public OntologyMappingService(JdbcTemplate jdbc, DataSourceService dataSourceService,
                                  OntologyObjectService objectService, TaskSchedulerService schedulerService,
                                  ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.dataSourceService = dataSourceService;
        this.objectService = objectService;
        this.schedulerService = schedulerService;
        this.objectMapper = objectMapper;
    }

    @Override
    public void run(ApplicationArguments args) {
        seedSampleMapping();
    }

    public void seedSampleMapping() {
        try {
            Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM ont_mapping_task", Integer.class);
            if (cnt != null && cnt > 0) return;

            List<Map<String, Object>> onts = jdbc.queryForList("SELECT id FROM ont_ontology WHERE code = 'trade_kg'");
            List<Map<String, Object>> dsList = jdbc.queryForList("SELECT id FROM ds_datasource ORDER BY id ASC LIMIT 1");
            if (onts.isEmpty() || dsList.isEmpty()) return;

            Long ontId = ((Number) onts.get(0).get("id")).longValue();
            Long dsId = ((Number) dsList.get(0).get("id")).longValue();
            List<Map<String, Object>> orderTypes = jdbc.queryForList(
                    "SELECT id FROM ont_object_type WHERE ontology_id = ? AND api_name = 'Order'", ontId);
            if (orderTypes.isEmpty()) return;
            Long orderTypeId = ((Number) orderTypes.get(0).get("id")).longValue();

            Map<String, Object> mappingJson = Map.of(
                    "targets", List.of(Map.of(
                            "kind", "OBJECT",
                            "targetId", orderTypeId,
                            "pkSourceField", "order_no",
                            "titleSourceField", "order_no",
                            "timeSourceField", "created_at",
                            "fieldMappings", List.of(
                                    Map.of("sourceField", "order_no", "targetProp", "order_no"),
                                    Map.of("sourceField", "amount", "targetProp", "amount"),
                                    Map.of("sourceField", "status", "targetProp", "status"),
                                    Map.of("sourceField", "region", "targetProp", "ship_region"),
                                    Map.of("sourceField", "created_at", "targetProp", "order_time")
                            )
                    ))
            );
            List<Map<String, Object>> tagRules = List.of(
                    Map.of("field", "amount", "op", ">=", "value", 5000, "tag", "大额订单"),
                    Map.of("field", "status", "op", "==", "value", "PAID", "tag", "已支付")
            );
            jdbc.update(
                    "INSERT INTO ont_mapping_task (ontology_id, name, target_kind, target_id, datasource_id, source_table, filter_expr, tag_rules_json, mapping_json, import_policy, schedule_type, enabled, created_by) " +
                    "VALUES (?, '演示订单表 -> 订单对象融合', 'OBJECT', ?, ?, 'demo_orders', 'amount > 0', CAST(? AS JSONB), CAST(? AS JSONB), 'MERGE_NON_NULL', 'MANUAL', false, 1)",
                    ontId, orderTypeId, dsId, toJson(tagRules), toJson(mappingJson));
            log.info("已初始化示例本体映射任务: demo_orders -> trade_kg.Order");
        } catch (Exception e) {
            log.warn("示例本体映射初始化跳过: {}", e.getMessage());
        }
    }

    public List<Map<String, Object>> listMappings(Long ontologyId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT m.*, d.name AS datasource_name, d.ds_type " +
                "FROM ont_mapping_task m LEFT JOIN ds_datasource d ON m.datasource_id = d.id " +
                "WHERE m.ontology_id = ? ORDER BY m.id DESC", ontologyId);
        for (Map<String, Object> r : rows) {
            r.put("tagRules", parseList(r.get("tag_rules_json")));
            r.put("mapping", parseMap(r.get("mapping_json")));
        }
        return rows;
    }

    public Long saveMapping(Long ontologyId, Map<String, Object> body, Long userId) {
        Long id = body.get("id") != null && !body.get("id").toString().isBlank()
                ? Long.parseLong(body.get("id").toString()) : null;
        String name = reqStr(body, "name");
        Long datasourceId = Long.parseLong(reqStr(body, "datasourceId"));
        String sourceTable = reqStr(body, "sourceTable");
        String filterExpr = strOr(body, "filterExpr", "");
        String importPolicy = strOr(body, "importPolicy", "MERGE_NON_NULL").toUpperCase();
        String tagRulesJson = toJson(body.getOrDefault("tagRules", List.of()));
        Map<String, Object> mappingObj = body.get("mapping") instanceof Map<?, ?> m
                ? castMap(m) : Map.of("targets", List.of());

        // 提取首个目标写入 target_kind / target_id 以便索引
        String firstKind = "OBJECT";
        Long firstTargetId = null;
        Object targetsObj = mappingObj.get("targets");
        if (targetsObj instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> first) {
            firstKind = first.get("kind") != null ? first.get("kind").toString().toUpperCase() : "OBJECT";
            if (first.get("targetId") != null) {
                firstTargetId = Long.parseLong(first.get("targetId").toString());
            }
        }

        if (id == null) {
            return jdbc.queryForObject(
                    "INSERT INTO ont_mapping_task (ontology_id, name, target_kind, target_id, datasource_id, source_table, filter_expr, tag_rules_json, mapping_json, import_policy, created_by) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB), ?, ?) RETURNING id",
                    Long.class, ontologyId, name, firstKind, firstTargetId, datasourceId, sourceTable,
                    filterExpr, tagRulesJson, toJson(mappingObj), importPolicy, userId);
        } else {
            jdbc.update(
                    "UPDATE ont_mapping_task SET name=?, target_kind=?, target_id=?, datasource_id=?, source_table=?, filter_expr=?, " +
                    "tag_rules_json=CAST(? AS JSONB), mapping_json=CAST(? AS JSONB), import_policy=?, updated_at=NOW() WHERE id=? AND ontology_id=?",
                    name, firstKind, firstTargetId, datasourceId, sourceTable, filterExpr,
                    tagRulesJson, toJson(mappingObj), importPolicy, id, ontologyId);
            return id;
        }
    }

    public void deleteMapping(Long mappingId) {
        schedulerService.scheduleMappingJob(mappingId, "MANUAL", null, false);
        jdbc.update("DELETE FROM ont_mapping_task WHERE id = ?", mappingId);
    }

    public void configureSchedule(Long mappingId, String scheduleType, String scheduleExpr, boolean enabled) {
        String st = (scheduleType == null || scheduleType.isBlank()) ? "MANUAL" : scheduleType.toUpperCase();
        schedulerService.scheduleMappingJob(mappingId, st, scheduleExpr, enabled);
        jdbc.update("UPDATE ont_mapping_task SET schedule_type=?, schedule_expr=?, enabled=?, updated_at=NOW() WHERE id=?",
                st, scheduleExpr, enabled, mappingId);
    }

    public List<Map<String, Object>> listSyncLogs(Long mappingId) {
        return jdbc.queryForList(
                "SELECT * FROM ont_sync_log WHERE mapping_id = ? ORDER BY started_at DESC, id DESC LIMIT 100",
                mappingId);
    }

    /**
     * 执行本体映射任务：读取多源表 -> DuckDB SQL 过滤 -> 自动打标 -> 多目标对象/关系知识融合落库 -> 写入更新日志。
     */
    public Map<String, Object> runMapping(Long mappingId) {
        List<Map<String, Object>> tasks = jdbc.queryForList("SELECT * FROM ont_mapping_task WHERE id = ?", mappingId);
        if (tasks.isEmpty()) {
            throw new BusinessException(404, "映射任务不存在: " + mappingId);
        }
        Map<String, Object> task = tasks.get(0);
        Long ontologyId = ((Number) task.get("ontology_id")).longValue();
        Long datasourceId = ((Number) task.get("datasource_id")).longValue();
        String sourceTable = String.valueOf(task.get("source_table"));
        String filterExpr = task.get("filter_expr") == null ? "" : task.get("filter_expr").toString().trim();
        String policy = task.get("import_policy") == null ? "MERGE_NON_NULL" : task.get("import_policy").toString();
        List<Map<String, Object>> tagRules = parseList(task.get("tag_rules_json"));
        Map<String, Object> mapping = parseMap(task.get("mapping_json"));
        List<Map<String, Object>> targets = mapping.get("targets") instanceof List<?> l
                ? l.stream().filter(Map.class::isInstance).map(m -> castMap((Map<?, ?>) m)).toList()
                : List.of();

        if (targets.isEmpty()) {
            throw new BusinessException("映射任务未配置任何目标对象或关系映射");
        }

        // 1. 读取一期数据源表数据（最多 500 行演示批处理，支持分页扩展）
        PageResult<Map<String, Object>> page = dataSourceService.queryTable(
                datasourceId, new DataSourceConfigDto.QueryRequest(sourceTable, null, null, null, 1, 500));
        List<Map<String, Object>> rawRows = page.records() == null ? List.of() : page.records();

        // 2. 使用 DuckDB 内存过滤（如果配置了 filter_expr）
        List<Map<String, Object>> rows = filterExpr.isBlank() ? rawRows : filterRowsWithDuckDb(rawRows, filterExpr);

        long totalCreated = 0, totalUpdated = 0, totalSkipped = 0;
        List<Map<String, Object>> targetSummaries = new ArrayList<>();

        // 3. 按 targets 顺序执行知识融合（先 OBJECT 后 LINK，确保关系两端对象已存在）
        List<Map<String, Object>> orderedTargets = new ArrayList<>(targets);
        orderedTargets.sort(Comparator.comparingInt(t -> "LINK".equalsIgnoreCase(String.valueOf(t.get("kind"))) ? 1 : 0));

        for (Map<String, Object> tgt : orderedTargets) {
            String kind = String.valueOf(tgt.getOrDefault("kind", "OBJECT")).toUpperCase();
            Long targetId = Long.parseLong(tgt.get("targetId").toString());
            long created = 0, updated = 0, skipped = 0;
            String errMsg = null;
            String status = "SUCCESS";

            try {
                List<Map<String, Object>> fieldMappings = tgt.get("fieldMappings") instanceof List<?> fl
                        ? fl.stream().filter(Map.class::isInstance).map(m -> castMap((Map<?, ?>) m)).toList()
                        : List.of();

                if ("OBJECT".equals(kind)) {
                    String pkSrc = String.valueOf(tgt.getOrDefault("pkSourceField", ""));
                    String titleSrc = String.valueOf(tgt.getOrDefault("titleSourceField", pkSrc));
                    String timeSrc = tgt.get("timeSourceField") != null ? tgt.get("timeSourceField").toString() : "";

                    for (Map<String, Object> row : rows) {
                        Object pkObj = row.get(pkSrc);
                        if (pkObj == null || pkObj.toString().isBlank()) {
                            skipped++;
                            continue;
                        }
                        String pkVal = pkObj.toString().trim();
                        String titleVal = row.get(titleSrc) != null ? row.get(titleSrc).toString() : pkVal;
                        String eventTime = (!timeSrc.isBlank() && row.get(timeSrc) != null) ? normalizeIsoTime(row.get(timeSrc).toString()) : null;

                        Map<String, Object> props = new LinkedHashMap<>();
                        for (Map<String, Object> fm : fieldMappings) {
                            String sf = String.valueOf(fm.get("sourceField"));
                            String tp = String.valueOf(fm.get("targetProp"));
                            if (row.containsKey(sf)) {
                                props.put(tp, row.get(sf));
                            }
                        }
                        List<String> tags = evaluateTagRules(row, tagRules);
                        Map<String, Object> res = objectService.upsertObjectWithPolicy(
                                ontologyId, targetId, pkVal, titleVal, props, tags, eventTime, null, policy, "MAPPING", false);
                        String act = String.valueOf(res.get("action"));
                        if ("CREATED".equals(act)) created++;
                        else if ("UPDATED".equals(act)) updated++;
                        else skipped++;
                    }
                } else if ("LINK".equals(kind)) {
                    String linkPkSrc = String.valueOf(tgt.getOrDefault("linkPkSourceField", ""));
                    String srcPkField = String.valueOf(tgt.getOrDefault("sourcePkField", ""));
                    String tgtPkField = String.valueOf(tgt.getOrDefault("targetPkField", ""));

                    for (Map<String, Object> row : rows) {
                        Object sPk = row.get(srcPkField);
                        Object tPk = row.get(tgtPkField);
                        if (sPk == null || tPk == null) {
                            skipped++;
                            continue;
                        }
                        String lPk = (!linkPkSrc.isBlank() && row.get(linkPkSrc) != null)
                                ? row.get(linkPkSrc).toString()
                                : (sPk + "->" + tPk);
                        Map<String, Object> props = new LinkedHashMap<>();
                        for (Map<String, Object> fm : fieldMappings) {
                            String sf = String.valueOf(fm.get("sourceField"));
                            String tp = String.valueOf(fm.get("targetProp"));
                            if (row.containsKey(sf)) props.put(tp, row.get(sf));
                        }
                        try {
                            objectService.createOrUpdateLink(ontologyId, targetId, lPk, sPk.toString(), tPk.toString(), props, "MAPPING");
                            created++;
                        } catch (Exception ex) {
                            skipped++;
                        }
                    }
                }
            } catch (Exception e) {
                status = "FAILED";
                errMsg = e.getMessage();
            }

            objectService.recordSyncLog(mappingId, ontologyId, kind, targetId, "MAPPING", status,
                    rows.size(), created, updated, skipped, errMsg);
            totalCreated += created;
            totalUpdated += updated;
            totalSkipped += skipped;
            targetSummaries.add(Map.of(
                    "kind", kind, "targetId", targetId, "status", status,
                    "created", created, "updated", updated, "skipped", skipped,
                    "error", errMsg == null ? "" : errMsg
            ));
        }

        return Map.of(
                "mappingId", mappingId,
                "rawRows", rawRows.size(),
                "filteredRows", rows.size(),
                "created", totalCreated,
                "updated", totalUpdated,
                "skipped", totalSkipped,
                "targets", targetSummaries
        );
    }

    private List<Map<String, Object>> filterRowsWithDuckDb(List<Map<String, Object>> rows, String filterExpr) {
        if (rows.isEmpty()) return rows;
        // 简单防止 SQL 注入（禁止分号/DDL关键字）
        String upper = filterExpr.toUpperCase();
        if (upper.contains(";") || upper.contains("DROP ") || upper.contains("DELETE ") || upper.contains("ATTACH ")) {
            throw new BusinessException("过滤表达式包含非法关键字: " + filterExpr);
        }
        try (Connection conn = DriverManager.getConnection("jdbc:duckdb:")) {
            List<String> cols = new ArrayList<>(rows.get(0).keySet());
            StringBuilder ddl = new StringBuilder("CREATE TABLE src_data (");
            for (int i = 0; i < cols.size(); i++) {
                if (i > 0) ddl.append(", ");
                String col = cols.get(i);
                Object sample = rows.stream().map(r -> r.get(col)).filter(Objects::nonNull).findFirst().orElse(null);
                String type = (sample instanceof Number) ? "DOUBLE" : "VARCHAR";
                ddl.append("\"").append(col).append("\" ").append(type);
            }
            ddl.append(")");
            try (Statement st = conn.createStatement()) {
                st.execute(ddl.toString());
            }

            String placeholders = String.join(", ", Collections.nCopies(cols.size(), "?"));
            String insertSql = "INSERT INTO src_data VALUES (" + placeholders + ")";
            try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                for (Map<String, Object> r : rows) {
                    for (int i = 0; i < cols.size(); i++) {
                        Object v = r.get(cols.get(i));
                        if (v instanceof Number n) ps.setDouble(i + 1, n.doubleValue());
                        else ps.setString(i + 1, v == null ? null : v.toString());
                    }
                    ps.addBatch();
                }
                ps.executeBatch();
            }

            List<Map<String, Object>> result = new ArrayList<>();
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT * FROM src_data WHERE " + filterExpr)) {
                ResultSetMetaData meta = rs.getMetaData();
                int colCount = meta.getColumnCount();
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    for (int i = 1; i <= colCount; i++) {
                        m.put(meta.getColumnName(i), rs.getObject(i));
                    }
                    result.add(m);
                }
            }
            return result;
        } catch (Exception e) {
            throw new BusinessException("DuckDB 数据过滤表达式执行失败: " + e.getMessage());
        }
    }

    private List<String> evaluateTagRules(Map<String, Object> row, List<Map<String, Object>> rules) {
        Set<String> tags = new LinkedHashSet<>();
        for (Map<String, Object> r : rules) {
            String field = String.valueOf(r.getOrDefault("field", ""));
            String op = String.valueOf(r.getOrDefault("op", "==")).toLowerCase();
            Object expected = r.get("value");
            String tag = String.valueOf(r.getOrDefault("tag", "")).trim();
            if (!tag.isBlank() && OntologyObjectService.matchesCondition(row.get(field), op, expected)) {
                tags.add(tag);
            }
        }
        return new ArrayList<>(tags);
    }

    private String normalizeIsoTime(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim();
        if (s.length() == 10 && s.matches("\\d{4}-\\d{2}-\\d{2}")) return s + "T00:00:00Z";
        if (s.contains(" ") && !s.contains("T")) return s.replace(" ", "T") + (s.endsWith("Z") ? "" : "Z");
        return s;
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
        try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "{}"; }
    }

    private Map<String, Object> parseMap(Object o) {
        if (o == null) return new LinkedHashMap<>();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return new LinkedHashMap<>(); }
    }

    private List<Map<String, Object>> parseList(Object o) {
        if (o == null) return List.of();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> castMap(Map<?, ?> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }
}
