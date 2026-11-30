package com.datacollect.service.catalog;

import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.quality.QualityService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 资产目录元数据治理与自动表级血缘引擎（一键扫描建档 + 字段业务字典/敏感分级 + ETL/流/填报/API/产品血缘）
 */
@Service
public class AssetCatalogLineageService {
    private static final Pattern SQL_TABLE_REF = Pattern.compile("\\b(?:FROM|JOIN)\\s+\"?([a-zA-Z_][a-zA-Z0-9_]*)\"?", Pattern.CASE_INSENSITIVE);
    private static final List<String> SENSITIVITY_ORDER = List.of("L1", "L2", "L3", "L4");

    private final JdbcTemplate jdbc;
    private final DataSourceService dataSourceService;
    private final ObjectMapper objectMapper;
    private QualityService qualityService;

    @Autowired(required = false)
    public void setQualityService(@Lazy QualityService qualityService) {
        this.qualityService = qualityService;
    }

    public AssetCatalogLineageService(JdbcTemplate jdbc, DataSourceService dataSourceService, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.dataSourceService = dataSourceService;
        this.objectMapper = objectMapper;
    }

    // ==================== 1. 数据源一键扫描建档与敏感列智能识别 ====================
    public Map<String, Object> scanDatasource(Long datasourceId, String tablePrefix, Long userId) {
        if (datasourceId == null) throw new BusinessException(400, "请选择要扫描的数据源");
        List<String> tables = dataSourceService.listTables(datasourceId);
        String prefix = tablePrefix != null ? tablePrefix.trim().toLowerCase(Locale.ROOT) : "";
        int scannedTables = 0;
        int syncedColumns = 0;

        for (String table : tables) {
            if (!prefix.isBlank() && !table.toLowerCase(Locale.ROOT).startsWith(prefix)) continue;
            // 跳过平台自身系统元数据表
            if (table.startsWith("flyway_") || table.startsWith("qrtz_")) continue;

            List<Map<String, Object>> schema = dataSourceService.getTableSchema(datasourceId, table);
            Set<String> pkSet = new HashSet<>(dataSourceService.getPrimaryKeyColumns(datasourceId, table));

            List<Map<String, Object>> existingRes = jdbc.queryForList(
                    "SELECT id FROM data_resource WHERE datasource_id = ? AND table_name = ? LIMIT 1",
                    datasourceId, table);
            Long resId;
            if (existingRes.isEmpty()) {
                resId = jdbc.queryForObject(
                        "INSERT INTO data_resource (name, display_name, resource_type, datasource_id, table_name, column_count, last_synced_at, created_by, owner_id) " +
                        "VALUES (?, ?, 'DB_TABLE', ?, ?, ?, NOW(), ?, ?) RETURNING id",
                        Long.class, table, table, datasourceId, table, schema.size(), userId, userId);
            } else {
                resId = ((Number) existingRes.get(0).get("id")).longValue();
                jdbc.update("UPDATE data_resource SET column_count=?, last_synced_at=NOW(), updated_at=NOW() WHERE id=?",
                        schema.size(), resId);
            }

            if (resId != null) {
                String maxSensitivity = "L1";
                int pos = 1;
                for (Map<String, Object> col : schema) {
                    String colName = String.valueOf(col.get("name"));
                    String colType = String.valueOf(col.getOrDefault("type", ""));
                    boolean nullable = !Boolean.FALSE.equals(col.get("nullable"));
                    boolean isPk = pkSet.contains(colName);
                    String remarks = col.get("remarks") != null ? col.get("remarks").toString() : "";

                    SensitivityHint hint = detectSensitivity(colName);
                    if (SENSITIVITY_ORDER.indexOf(hint.level()) > SENSITIVITY_ORDER.indexOf(maxSensitivity)) {
                        maxSensitivity = hint.level();
                    }

                    jdbc.update(
                            "INSERT INTO data_resource_column (resource_id, column_name, data_type, is_primary_key, nullable, cn_name, description, sensitivity, default_mask_rule, ordinal_position, updated_at) " +
                            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW()) " +
                            "ON CONFLICT (resource_id, column_name) DO UPDATE SET " +
                            "data_type=EXCLUDED.data_type, is_primary_key=EXCLUDED.is_primary_key, nullable=EXCLUDED.nullable, ordinal_position=EXCLUDED.ordinal_position, updated_at=NOW()",
                            resId, colName, colType, isPk, nullable,
                            remarks.isBlank() ? colName : remarks, remarks, hint.level(), hint.maskRule(), pos++);
                    syncedColumns++;
                }
                jdbc.update("UPDATE data_resource SET sensitivity = ? WHERE id = ?", maxSensitivity, resId);
            }
            scannedTables++;
        }
        return Map.of("datasourceId", datasourceId, "scannedTables", scannedTables, "syncedColumns", syncedColumns);
    }

    public record SensitivityHint(String level, String maskRule) {}

    public SensitivityHint detectSensitivity(String columnName) {
        String lower = columnName == null ? "" : columnName.toLowerCase(Locale.ROOT);
        if (lower.matches(".*(id_card|idcard|sfz|identity_no|cert_no).*")) {
            return new SensitivityHint("L4", "ID_CARD");
        }
        if (lower.matches(".*(bank_card|card_no|account_no).*")) {
            return new SensitivityHint("L4", "BANK_CARD");
        }
        if (lower.matches(".*(phone|mobile|tel|contact_no).*")) {
            return new SensitivityHint("L3", "PHONE");
        }
        if (lower.matches(".*(email|mail).*")) {
            return new SensitivityHint("L2", "EMAIL");
        }
        if (lower.matches(".*(real_name|customer_name|user_name|contact_name).*")) {
            return new SensitivityHint("L2", "NAME");
        }
        return new SensitivityHint("L1", "NONE");
    }

    // ==================== 2. 字段业务字典查询与维护 ====================
    public List<Map<String, Object>> listResourceColumns(Long resourceId) {
        List<Map<String, Object>> cols = jdbc.queryForList(
                "SELECT * FROM data_resource_column WHERE resource_id = ? ORDER BY ordinal_position, id", resourceId);
        if (!cols.isEmpty()) return cols;

        // 首次打开时若尚未同步列元数据，自动按表结构懒初始化
        List<Map<String, Object>> resRows = jdbc.queryForList("SELECT * FROM data_resource WHERE id = ?", resourceId);
        if (resRows.isEmpty()) throw new BusinessException(404, "数据资源不存在: " + resourceId);
        Map<String, Object> res = resRows.get(0);
        if (res.get("datasource_id") != null && res.get("table_name") != null) {
            try {
                Long dsId = ((Number) res.get("datasource_id")).longValue();
                String tbl = String.valueOf(res.get("table_name"));
                List<Map<String, Object>> schema = dataSourceService.getTableSchema(dsId, tbl);
                Set<String> pkSet = new HashSet<>(dataSourceService.getPrimaryKeyColumns(dsId, tbl));
                int pos = 1;
                for (Map<String, Object> c : schema) {
                    String colName = String.valueOf(c.get("name"));
                    SensitivityHint hint = detectSensitivity(colName);
                    jdbc.update(
                            "INSERT INTO data_resource_column (resource_id, column_name, data_type, is_primary_key, nullable, cn_name, description, sensitivity, default_mask_rule, ordinal_position) " +
                            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
                            resourceId, colName, String.valueOf(c.getOrDefault("type", "")),
                            pkSet.contains(colName), !Boolean.FALSE.equals(c.get("nullable")),
                            colName, c.get("remarks") != null ? c.get("remarks").toString() : "",
                            hint.level(), hint.maskRule(), pos++);
                }
                return jdbc.queryForList(
                        "SELECT * FROM data_resource_column WHERE resource_id = ? ORDER BY ordinal_position, id", resourceId);
            } catch (Exception ignored) {
            }
        }
        return List.of();
    }

    public void saveResourceColumns(Long resourceId, List<Map<String, Object>> columns) {
        String maxSensitivity = "L1";
        for (Map<String, Object> col : columns) {
            String colName = String.valueOf(col.get("column_name"));
            String cnName = col.get("cn_name") != null ? col.get("cn_name").toString() : colName;
            String desc = col.get("description") != null ? col.get("description").toString() : "";
            String sens = col.get("sensitivity") != null ? col.get("sensitivity").toString().toUpperCase(Locale.ROOT) : "L1";
            String mask = col.get("default_mask_rule") != null ? col.get("default_mask_rule").toString().toUpperCase(Locale.ROOT) : "NONE";
            if (SENSITIVITY_ORDER.indexOf(sens) > SENSITIVITY_ORDER.indexOf(maxSensitivity)) {
                maxSensitivity = sens;
            }
            jdbc.update(
                    "UPDATE data_resource_column SET cn_name=?, description=?, sensitivity=?, default_mask_rule=?, updated_at=NOW() " +
                    "WHERE resource_id=? AND column_name=?",
                    cnName, desc, sens, mask, resourceId, colName);
        }
        jdbc.update("UPDATE data_resource SET sensitivity=?, updated_at=NOW() WHERE id=?", maxSensitivity, resourceId);
    }

    // ==================== 3. 自动表级血缘图谱解析 ====================
    public Map<String, Object> buildLineageGraph(String focusType, Long focusId) {
        Map<String, Map<String, Object>> nodes = new LinkedHashMap<>();
        Map<String, Map<String, Object>> edges = new LinkedHashMap<>();
        Map<String, String> tableNameToNodeId = new HashMap<>();

        // L2: 数据资源表节点（挂载质量健康分）
        List<Map<String, Object>> resources = jdbc.queryForList("SELECT * FROM data_resource");
        for (Map<String, Object> r : resources) {
            Long rid = ((Number) r.get("id")).longValue();
            String tbl = r.get("table_name") != null ? r.get("table_name").toString() : "";
            String nid = "RESOURCE:" + rid;
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("resourceId", rid);
            meta.put("tableName", tbl);
            meta.put("sensitivity", r.getOrDefault("sensitivity", "L1"));
            if (qualityService != null && r.get("datasource_id") != null && !tbl.isBlank()) {
                try {
                    meta.put("quality", qualityService.getTableQualitySummary(
                            ((Number) r.get("datasource_id")).longValue(), tbl));
                } catch (Exception ignored) {}
            }
            addNode(nodes, nid, "RESOURCE", String.valueOf(r.get("name")), tbl, 2, meta);
            if (!tbl.isBlank()) {
                tableNameToNodeId.put(tbl.toLowerCase(Locale.ROOT), nid);
            }
        }

        // L1-a: ETL 管道血缘 (input table -> ETL -> output table)
        try {
            List<Map<String, Object>> etls = jdbc.queryForList("SELECT id, name, dag_json FROM etl_pipeline");
            for (Map<String, Object> e : etls) {
                Long eid = ((Number) e.get("id")).longValue();
                String ename = String.valueOf(e.get("name"));
                List<String> inTables = new ArrayList<>();
                List<String> outTables = new ArrayList<>();
                extractTablesFromDag(e.get("dag_json"), inTables, outTables);
                if (!inTables.isEmpty() || !outTables.isEmpty()) {
                    String nid = "ETL:" + eid;
                    addNode(nodes, nid, "ETL", ename, "离线整编任务", 1, Map.of("taskId", eid));
                    for (String t : inTables) {
                        String srcId = resolveOrCreateTableNode(nodes, tableNameToNodeId, t, 0);
                        addEdge(edges, srcId, nid, "读取");
                    }
                    for (String t : outTables) {
                        String tgtId = resolveOrCreateTableNode(nodes, tableNameToNodeId, t, 2);
                        addEdge(edges, nid, tgtId, "写入");
                    }
                }
            }
        } catch (Exception ignored) {}

        // L1-b: 实时流血缘
        try {
            List<Map<String, Object>> streams = jdbc.queryForList("SELECT id, name, dag_json FROM rt_stream_job");
            for (Map<String, Object> s : streams) {
                Long sid = ((Number) s.get("id")).longValue();
                List<String> inTables = new ArrayList<>();
                List<String> outTables = new ArrayList<>();
                extractTablesFromDag(s.get("dag_json"), inTables, outTables);
                if (!outTables.isEmpty()) {
                    String nid = "STREAM:" + sid;
                    addNode(nodes, nid, "STREAM", String.valueOf(s.get("name")), "实时流任务", 1, Map.of("jobId", sid));
                    for (String t : outTables) {
                        String tgtId = resolveOrCreateTableNode(nodes, tableNameToNodeId, t, 2);
                        addEdge(edges, nid, tgtId, "流式写入");
                    }
                }
            }
        } catch (Exception ignored) {}

        // L1-c: 数据填报模板血缘
        try {
            List<Map<String, Object>> forms = jdbc.queryForList("SELECT id, name, target_table FROM form_template WHERE target_table IS NOT NULL");
            for (Map<String, Object> f : forms) {
                String tbl = String.valueOf(f.get("target_table"));
                if (tbl.isBlank()) continue;
                String nid = "FORM:" + f.get("id");
                addNode(nodes, nid, "FORM", String.valueOf(f.get("name")), "填报采集模板", 1, Map.of("templateId", f.get("id")));
                String tgtId = resolveOrCreateTableNode(nodes, tableNameToNodeId, tbl, 2);
                addEdge(edges, nid, tgtId, "填报入库");
            }
        } catch (Exception ignored) {}

        // L3: 数据服务 API 节点
        List<Map<String, Object>> apis = jdbc.queryForList("SELECT id, service_code, name, resource_id, api_mode, sql_template, status FROM data_service_api");
        for (Map<String, Object> a : apis) {
            Long aid = ((Number) a.get("id")).longValue();
            String nid = "API:" + aid;
            addNode(nodes, nid, "API", String.valueOf(a.get("name")), "/open-api/" + a.get("service_code"), 3,
                    Map.of("apiId", aid, "status", a.getOrDefault("status", "PUBLISHED")));
            if (a.get("resource_id") != null) {
                String resNode = "RESOURCE:" + ((Number) a.get("resource_id")).longValue();
                if (nodes.containsKey(resNode)) {
                    addEdge(edges, resNode, nid, "封装服务");
                }
            }
            if ("SQL".equalsIgnoreCase(String.valueOf(a.get("api_mode"))) && a.get("sql_template") != null) {
                Matcher m = SQL_TABLE_REF.matcher(a.get("sql_template").toString());
                while (m.find()) {
                    String refTbl = m.group(1);
                    String refNode = tableNameToNodeId.get(refTbl.toLowerCase(Locale.ROOT));
                    if (refNode != null) {
                        addEdge(edges, refNode, nid, "SQL引用");
                    }
                }
            }
        }

        // L4: 数据产品节点
        List<Map<String, Object>> prods = jdbc.queryForList("SELECT id, name, delivery_type, service_ids FROM data_product");
        for (Map<String, Object> p : prods) {
            Long pid = ((Number) p.get("id")).longValue();
            String nid = "PRODUCT:" + pid;
            addNode(nodes, nid, "PRODUCT", String.valueOf(p.get("name")), String.valueOf(p.get("delivery_type")), 4, Map.of("productId", pid));
            for (Long svcId : parseLongList(p.get("service_ids"))) {
                String apiNode = "API:" + svcId;
                if (nodes.containsKey(apiNode)) {
                    addEdge(edges, apiNode, nid, "组合产品");
                }
            }
        }

        // 若指定聚焦节点，则抽取包含上下游全链路的连通子图
        if (focusType != null && !focusType.isBlank() && focusId != null) {
            String focusKey = focusType.toUpperCase(Locale.ROOT) + ":" + focusId;
            if (nodes.containsKey(focusKey)) {
                Set<String> keep = collectUpstreamAndDownstream(focusKey, edges.values());
                List<Map<String, Object>> subNodes = nodes.values().stream()
                        .filter(n -> keep.contains(n.get("id"))).toList();
                List<Map<String, Object>> subEdges = edges.values().stream()
                        .filter(e -> keep.contains(e.get("source")) && keep.contains(e.get("target"))).toList();
                return Map.of("focusNodeId", focusKey, "nodes", subNodes, "edges", subEdges);
            }
        }

        return Map.of("nodes", new ArrayList<>(nodes.values()), "edges", new ArrayList<>(edges.values()));
    }

    private Set<String> collectUpstreamAndDownstream(String startId, Collection<Map<String, Object>> allEdges) {
        Set<String> visited = new LinkedHashSet<>();
        visited.add(startId);
        // Upstream BFS
        Deque<String> up = new ArrayDeque<>(List.of(startId));
        while (!up.isEmpty()) {
            String cur = up.poll();
            for (Map<String, Object> e : allEdges) {
                if (cur.equals(e.get("target")) && visited.add(String.valueOf(e.get("source")))) {
                    up.add(String.valueOf(e.get("source")));
                }
            }
        }
        // Downstream BFS
        Deque<String> down = new ArrayDeque<>(List.of(startId));
        while (!down.isEmpty()) {
            String cur = down.poll();
            for (Map<String, Object> e : allEdges) {
                if (cur.equals(e.get("source")) && visited.add(String.valueOf(e.get("target")))) {
                    down.add(String.valueOf(e.get("target")));
                }
            }
        }
        return visited;
    }

    @SuppressWarnings("unchecked")
    private void extractTablesFromDag(Object dagObj, List<String> inTables, List<String> outTables) {
        if (dagObj == null) return;
        try {
            Map<String, Object> dag = objectMapper.readValue(dagObj.toString(), new TypeReference<>() {});
            Object nodesObj = dag.get("nodes");
            if (!(nodesObj instanceof List<?> list)) return;
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> m)) continue;
                Object opVal = m.get("operatorKey") != null ? m.get("operatorKey") : m.get("type");
                String op = opVal != null ? opVal.toString().toLowerCase(Locale.ROOT) : "";
                Map<String, Object> cfg = m.get("config") instanceof Map<?, ?> cm ? (Map<String, Object>) cm
                        : (m.get("data") instanceof Map<?, ?> dm && dm.get("config") instanceof Map<?, ?> dcm ? (Map<String, Object>) dcm : Map.of());
                String tbl = cfg.get("tableName") != null ? cfg.get("tableName").toString().trim()
                        : (cfg.get("targetTable") != null ? cfg.get("targetTable").toString().trim() : "");
                if (tbl.isBlank()) continue;
                if (op.contains("output") || op.contains("sink")) {
                    outTables.add(tbl);
                } else if (op.contains("input") || op.contains("source")) {
                    inTables.add(tbl);
                }
            }
        } catch (Exception ignored) {}
    }

    private String resolveOrCreateTableNode(Map<String, Map<String, Object>> nodes, Map<String, String> tableMap, String tableName, int layer) {
        String existing = tableMap.get(tableName.toLowerCase(Locale.ROOT));
        if (existing != null) return existing;
        String nid = "TABLE:" + tableName.toLowerCase(Locale.ROOT);
        addNode(nodes, nid, "TABLE", tableName, "业务物理表", layer, Map.of("tableName", tableName));
        tableMap.put(tableName.toLowerCase(Locale.ROOT), nid);
        return nid;
    }

    private void addNode(Map<String, Map<String, Object>> nodes, String id, String type, String label, String subtitle, int layer, Map<String, Object> meta) {
        if (nodes.containsKey(id)) return;
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", id);
        n.put("type", type);
        n.put("label", label);
        n.put("subtitle", subtitle);
        n.put("layer", layer);
        n.put("meta", meta);
        nodes.put(id, n);
    }

    private void addEdge(Map<String, Map<String, Object>> edges, String source, String target, String label) {
        if (source.equals(target)) return;
        String key = source + "->" + target;
        if (edges.containsKey(key)) return;
        edges.put(key, Map.of("id", key, "source", source, "target", target, "label", label));
    }

    private List<Long> parseLongList(Object o) {
        if (o == null) return List.of();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); }
    }
}
