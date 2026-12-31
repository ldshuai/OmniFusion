package com.datacollect.ai.sql;

import com.datacollect.common.BusinessException;
import com.datacollect.service.engine.DataMaskingEngine;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Array;
import java.util.*;

/**
 * 基于平台数据资产目录（data_resource / data_resource_column）的轻量语义层服务：
 * - 所有语义元数据仅存放在 OmniFusion 平台元数据库中，绝不侵入外部被分析数据源；
 * - 为 sql_describe_schema 合入表业务名、默认过滤、字段同义词/枚举/画像样例值、逻辑外键与业务指标口径；
 * - 为只读 SQL 查询提供分层脱敏（复用治理侧 DataMaskingEngine + AST 源表防绕过兜底）。
 */
@Service
public class SqlSemanticService {

    private static final Logger log = LoggerFactory.getLogger(SqlSemanticService.class);
    private static final int MAX_SAMPLE_VALUES = 5;

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final ReadOnlySqlGuard guard;
    private final DataMaskingEngine maskingEngine;

    public SqlSemanticService(
            JdbcTemplate jdbc,
            ObjectMapper mapper,
            ReadOnlySqlGuard guard,
            DataMaskingEngine maskingEngine
    ) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.guard = guard;
        this.maskingEngine = maskingEngine;
    }

    public record ColumnSemantics(
            String cnName,
            String description,
            List<String> synonyms,
            String valueSourceType,
            List<Map<String, Object>> enumValues,
            List<String> sampleValues,
            String sensitivity,
            String defaultMaskRule
    ) {}

    public record TableSemantics(
            Long resourceId,
            String displayName,
            String description,
            String domainCategory,
            String defaultFilter,
            Map<String, ColumnSemantics> columnsByLowerName
    ) {}

    public record LogicalRelationInfo(
            String sourceTable,
            String sourceColumn,
            String targetTable,
            String targetColumn,
            String targetLabelColumn,
            String joinType,
            String cardinality,
            String sourceType,
            String description
    ) {}

    public record SemanticMetricInfo(
            Long id,
            String metricName,
            List<String> aliases,
            String domainCategory,
            String formulaSql,
            String filterCondition,
            List<String> relatedTables,
            String unit,
            String description
    ) {}

    public record SemanticBundle(
            Map<String, TableSemantics> tablesByLowerName,
            List<LogicalRelationInfo> logicalRelations,
            List<SemanticMetricInfo> semanticMetrics
    ) {
        public static SemanticBundle empty() {
            return new SemanticBundle(Map.of(), List.of(), List.of());
        }
    }

    public record GovernanceMaskPolicy(
            Map<String, String> exactTableColRules,
            Map<String, String> fallbackColRules,
            Set<String> highSensitivityCols
    ) {
        public static GovernanceMaskPolicy empty() {
            return new GovernanceMaskPolicy(Map.of(), Map.of(), Set.of());
        }

        public boolean isEmpty() {
            return exactTableColRules.isEmpty() && fallbackColRules.isEmpty();
        }
    }

    /**
     * 按数据源与表名集合加载轻量语义上下文（零强制门槛，缺表或尚未执行 V32 时优雅降级）。
     */
    public SemanticBundle loadForTables(Long datasourceId, String schemaName, Collection<String> tableNames) {
        if (datasourceId == null || tableNames == null || tableNames.isEmpty()) {
            return SemanticBundle.empty();
        }
        try {
            List<String> lowerNames = tableNames.stream()
                    .filter(Objects::nonNull)
                    .map(s -> s.trim().toLowerCase(Locale.ROOT))
                    .filter(s -> !s.isEmpty())
                    .distinct()
                    .toList();
            if (lowerNames.isEmpty()) return SemanticBundle.empty();

            String placeholders = String.join(",", Collections.nCopies(lowerNames.size(), "?"));
            List<Object> params = new ArrayList<>();
            params.add(datasourceId);
            params.addAll(lowerNames);

            List<Map<String, Object>> resRows = jdbc.queryForList(
                    "SELECT id, table_name, schema_name, display_name, description, domain_category, default_filter, profile_json " +
                    "FROM data_resource " +
                    "WHERE datasource_id = ? AND LOWER(table_name) IN (" + placeholders + ")",
                    params.toArray()
            );
            if (resRows.isEmpty()) {
                return SemanticBundle.empty();
            }

            // 优先匹配精确 schema_name，其次匹配空 schema_name 存量记录
            String targetSchema = schemaName == null ? "" : schemaName.trim().toLowerCase(Locale.ROOT);
            Map<String, Map<String, Object>> selectedRes = new LinkedHashMap<>();
            for (Map<String, Object> r : resRows) {
                String tbl = str(r.get("table_name")).toLowerCase(Locale.ROOT);
                String rowSchema = str(r.get("schema_name")).toLowerCase(Locale.ROOT);
                boolean exact = !targetSchema.isEmpty() && targetSchema.equals(rowSchema);
                boolean compatible = rowSchema.isEmpty() || targetSchema.isEmpty() || exact;
                if (!compatible) continue;
                if (!selectedRes.containsKey(tbl) || exact) {
                    selectedRes.put(tbl, r);
                }
            }
            if (selectedRes.isEmpty()) return SemanticBundle.empty();

            List<Long> resourceIds = selectedRes.values().stream()
                    .map(r -> ((Number) r.get("id")).longValue())
                    .toList();
            Map<Long, String> idToTable = new HashMap<>();
            for (Map<String, Object> r : selectedRes.values()) {
                idToTable.put(((Number) r.get("id")).longValue(), str(r.get("table_name")));
            }

            // 1. 加载列语义与画像样例值
            Map<Long, Map<String, ColumnSemantics>> colsByResId = loadColumns(resourceIds, selectedRes.values());

            Map<String, TableSemantics> tablesMap = new LinkedHashMap<>();
            for (Map.Entry<String, Map<String, Object>> e : selectedRes.entrySet()) {
                Map<String, Object> r = e.getValue();
                Long rid = ((Number) r.get("id")).longValue();
                tablesMap.put(e.getKey(), new TableSemantics(
                        rid,
                        str(r.get("display_name")),
                        str(r.get("description")),
                        str(r.get("domain_category")),
                        str(r.get("default_filter")),
                        colsByResId.getOrDefault(rid, Map.of())
                ));
            }

            // 2. 加载表间逻辑关联
            List<LogicalRelationInfo> relations = loadRelations(resourceIds);

            // 3. 加载关联的业务指标口径
            List<SemanticMetricInfo> metrics = loadMetricsForResources(datasourceId, resourceIds, idToTable);

            return new SemanticBundle(tablesMap, relations, metrics);
        } catch (Exception e) {
            log.debug("Optional SQL semantic enrichment skipped: {}", e.getMessage());
            return SemanticBundle.empty();
        }
    }

    /**
     * 基于 SQL AST 引用的源表，从 data_resource_column 加载治理侧脱敏规则。
     */
    public GovernanceMaskPolicy loadMaskingPolicyForSql(Long datasourceId, String validatedSql) {
        if (datasourceId == null || validatedSql == null || validatedSql.isBlank()) {
            return GovernanceMaskPolicy.empty();
        }
        Set<String> referencedTables = guard.extractReferencedTables(validatedSql);
        if (referencedTables.isEmpty()) {
            return GovernanceMaskPolicy.empty();
        }
        try {
            String placeholders = String.join(",", Collections.nCopies(referencedTables.size(), "?"));
            List<Object> params = new ArrayList<>();
            params.add(datasourceId);
            params.addAll(referencedTables);

            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT r.table_name, c.column_name, c.sensitivity, c.default_mask_rule " +
                    "FROM data_resource r " +
                    "JOIN data_resource_column c ON c.resource_id = r.id " +
                    "WHERE r.datasource_id = ? AND LOWER(r.table_name) IN (" + placeholders + ") " +
                    "  AND (UPPER(COALESCE(c.default_mask_rule, 'NONE')) <> 'NONE' OR UPPER(COALESCE(c.sensitivity, 'L1')) IN ('L3', 'L4'))",
                    params.toArray()
            );
            if (rows.isEmpty()) {
                return GovernanceMaskPolicy.empty();
            }

            Map<String, String> exact = new HashMap<>();
            Map<String, String> fallback = new HashMap<>();
            Set<String> highSens = new HashSet<>();
            for (Map<String, Object> row : rows) {
                String tbl = str(row.get("table_name")).toLowerCase(Locale.ROOT);
                String col = str(row.get("column_name")).toLowerCase(Locale.ROOT);
                String sens = str(row.get("sensitivity")).toUpperCase(Locale.ROOT);
                String rule = str(row.get("default_mask_rule")).toUpperCase(Locale.ROOT);
                if (rule.isEmpty() || "NONE".equals(rule)) {
                    rule = "L4".equals(sens) ? "FIXED" : "NONE";
                }
                if (!"NONE".equals(rule)) {
                    exact.put(tbl + "." + col, rule);
                    fallback.putIfAbsent(col, rule);
                }
                if ("L4".equals(sens)) {
                    highSens.add(col);
                }
            }
            return new GovernanceMaskPolicy(exact, fallback, highSens);
        } catch (Exception e) {
            log.debug("Optional governance masking lookup skipped: {}", e.getMessage());
            return GovernanceMaskPolicy.empty();
        }
    }

    /**
     * 对只读 SQL 返回结果叠加治理侧掩码脱敏（保留已触发的 [REDACTED]，其余走 DataMaskingEngine 掩码）。
     */
    public List<Map<String, Object>> applyGovernanceMasking(
            List<ReadOnlySqlExecutor.ResultColumn> columns,
            List<Map<String, Object>> rows,
            GovernanceMaskPolicy policy,
            Set<String> maskedColumnsOut
    ) {
        if (policy == null || policy.isEmpty() || rows == null || rows.isEmpty() || columns == null) {
            return rows;
        }
        Map<String, String> labelToStrategy = new LinkedHashMap<>();
        for (ReadOnlySqlExecutor.ResultColumn col : columns) {
            String srcTbl = str(col.sourceTable()).toLowerCase(Locale.ROOT);
            String colName = str(col.name()).toLowerCase(Locale.ROOT);
            String label = col.label();
            String labelLower = str(label).toLowerCase(Locale.ROOT);

            String strategy = null;
            if (!srcTbl.isEmpty()) {
                strategy = policy.exactTableColRules().get(srcTbl + "." + colName);
                if (strategy == null) {
                    strategy = policy.exactTableColRules().get(srcTbl + "." + labelLower);
                }
            } else {
                // JDBC ResultSetMetaData.getTableName() 为空（如表达式/子查询/CTE）时，按引用表集合的列名/别名兜底
                strategy = policy.fallbackColRules().get(colName);
                if (strategy == null) {
                    strategy = policy.fallbackColRules().get(labelLower);
                }
            }
            if (strategy != null && !"NONE".equalsIgnoreCase(strategy)) {
                labelToStrategy.put(label, strategy);
            }
        }
        if (labelToStrategy.isEmpty()) {
            return rows;
        }

        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Map<String, Object> copy = new LinkedHashMap<>(row.size());
            for (Map.Entry<String, Object> e : row.entrySet()) {
                String key = e.getKey();
                Object val = e.getValue();
                String strategy = labelToStrategy.get(key);
                if (strategy != null && val != null && !ReadOnlySqlGuard.REDACTED_VALUE.equals(val)) {
                    copy.put(key, maskingEngine.applyMask(val, strategy, "***"));
                    if (maskedColumnsOut != null) {
                        maskedColumnsOut.add(key);
                    }
                } else {
                    copy.put(key, val);
                }
            }
            out.add(copy);
        }
        return out;
    }

    // ==================== 大库关键词反查与默认过滤辅助 ====================

    /**
     * 按业务关键词反查 data_resource 中的表名（匹配表名、中文业务名、说明、业务域）。
     */
    public List<String> findTableNamesByKeyword(Long datasourceId, String keyword) {
        if (datasourceId == null || keyword == null || keyword.isBlank()) return List.of();
        try {
            String like = "%" + keyword.trim() + "%";
            return jdbc.queryForList("""
                    SELECT DISTINCT table_name
                    FROM data_resource
                    WHERE datasource_id = ?
                      AND COALESCE(table_name, '') <> ''
                      AND (
                          table_name ILIKE ?
                          OR COALESCE(display_name, '') ILIKE ?
                          OR COALESCE(description, '') ILIKE ?
                          OR COALESCE(domain_category, '') ILIKE ?
                      )
                    ORDER BY table_name ASC
                    LIMIT 50
                    """, String.class, datasourceId, like, like, like, like);
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * 按关键词检索匹配的业务指标口径（用于 sql_describe_schema(includeColumns=false, keyword=...) 一并带回）。
     */
    public List<SemanticMetricInfo> searchMetricsByKeyword(Long datasourceId, String keyword) {
        if (keyword == null || keyword.isBlank()) return List.of();
        try {
            String kw = keyword.trim().toLowerCase(Locale.ROOT);
            List<Map<String, Object>> rows = datasourceId != null
                    ? jdbc.queryForList(
                    "SELECT * FROM data_semantic_metric WHERE enabled = TRUE AND (datasource_id IS NULL OR datasource_id = ?) ORDER BY id ASC",
                    datasourceId)
                    : jdbc.queryForList("SELECT * FROM data_semantic_metric WHERE enabled = TRUE ORDER BY id ASC");
            if (rows.isEmpty()) return List.of();

            Map<Long, String> resIdToTable = new HashMap<>();
            if (datasourceId != null) {
                for (Map<String, Object> r : jdbc.queryForList(
                        "SELECT id, table_name FROM data_resource WHERE datasource_id = ? AND COALESCE(table_name, '') <> ''",
                        datasourceId)) {
                    resIdToTable.put(((Number) r.get("id")).longValue(), str(r.get("table_name")));
                }
            }

            List<SemanticMetricInfo> matched = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                String name = str(r.get("metric_name"));
                List<String> aliases = parseSqlTextArray(r.get("aliases"));
                String domain = str(r.get("domain_category"));
                String desc = str(r.get("description"));
                boolean hit = name.toLowerCase(Locale.ROOT).contains(kw)
                        || domain.toLowerCase(Locale.ROOT).contains(kw)
                        || desc.toLowerCase(Locale.ROOT).contains(kw)
                        || aliases.stream().anyMatch(a -> a.toLowerCase(Locale.ROOT).contains(kw));
                if (!hit) continue;
                List<String> relTables = parseSqlLongArray(r.get("related_resource_ids")).stream()
                        .map(resIdToTable::get)
                        .filter(Objects::nonNull)
                        .distinct()
                        .toList();
                matched.add(new SemanticMetricInfo(
                        ((Number) r.get("id")).longValue(),
                        name, aliases, domain,
                        str(r.get("formula_sql")),
                        str(r.get("filter_condition")),
                        relTables,
                        str(r.get("unit")),
                        desc
                ));
            }
            return matched;
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * 加载指定数据源目标表的默认口径过滤条件（供内联 SQL 自检提醒）。
     */
    public Map<String, String> loadDefaultFilters(Long datasourceId, Collection<String> tableNames) {
        if (datasourceId == null || tableNames == null || tableNames.isEmpty()) return Map.of();
        try {
            List<String> lower = tableNames.stream()
                    .filter(Objects::nonNull)
                    .map(s -> s.trim().toLowerCase(Locale.ROOT))
                    .filter(s -> !s.isEmpty())
                    .distinct()
                    .toList();
            if (lower.isEmpty()) return Map.of();
            String placeholders = String.join(",", Collections.nCopies(lower.size(), "?"));
            List<Object> params = new ArrayList<>();
            params.add(datasourceId);
            params.addAll(lower);

            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT table_name, default_filter FROM data_resource " +
                    "WHERE datasource_id = ? AND LOWER(table_name) IN (" + placeholders + ") " +
                    "  AND COALESCE(TRIM(default_filter), '') <> ''",
                    params.toArray()
            );
            Map<String, String> out = new LinkedHashMap<>();
            for (Map<String, Object> r : rows) {
                out.put(str(r.get("table_name")), str(r.get("default_filter")));
            }
            return out;
        } catch (Exception e) {
            return Map.of();
        }
    }

    // ==================== 业务指标口径 CRUD ====================

    public List<Map<String, Object>> listMetrics(Long datasourceId) {
        List<Map<String, Object>> rows;
        if (datasourceId != null) {
            rows = jdbc.queryForList(
                    "SELECT * FROM data_semantic_metric WHERE datasource_id IS NULL OR datasource_id = ? ORDER BY updated_at DESC, id DESC",
                    datasourceId);
        } else {
            rows = jdbc.queryForList("SELECT * FROM data_semantic_metric ORDER BY updated_at DESC, id DESC");
        }
        return rows.stream().map(this::normalizeMetricRow).toList();
    }

    public Long saveMetric(Map<String, Object> body) {
        String metricName = str(body.get("metricName"));
        String formulaSql = str(body.get("formulaSql"));
        if (metricName.isEmpty()) throw new BusinessException(400, "指标名称不能为空");
        if (formulaSql.isEmpty()) throw new BusinessException(400, "指标计算公式不能为空");

        Long id = toLong(body.get("id"));
        Long datasourceId = toLong(body.get("datasourceId"));
        String domain = str(body.get("domainCategory"));
        String filterCondition = str(body.get("filterCondition"));
        String unit = str(body.get("unit"));
        String description = str(body.get("description"));
        boolean enabled = !Boolean.FALSE.equals(body.get("enabled"));
        String[] aliases = toStringArray(body.get("aliases"));
        Long[] relatedIds = toLongArray(body.get("relatedResourceIds"));

        if (id == null) {
            return jdbc.queryForObject("""
                    INSERT INTO data_semantic_metric (
                        datasource_id, metric_name, aliases, domain_category,
                        formula_sql, filter_condition, related_resource_ids,
                        unit, description, enabled
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                    """, Long.class,
                    datasourceId, metricName, aliases, domain,
                    formulaSql, filterCondition, relatedIds,
                    unit, description, enabled
            );
        }
        jdbc.update("""
                UPDATE data_semantic_metric
                SET datasource_id = ?, metric_name = ?, aliases = ?, domain_category = ?,
                    formula_sql = ?, filter_condition = ?, related_resource_ids = ?,
                    unit = ?, description = ?, enabled = ?, updated_at = NOW()
                WHERE id = ?
                """,
                datasourceId, metricName, aliases, domain,
                formulaSql, filterCondition, relatedIds,
                unit, description, enabled, id
        );
        return id;
    }

    public void deleteMetric(Long id) {
        jdbc.update("DELETE FROM data_semantic_metric WHERE id = ?", id);
    }

    // ==================== 表间逻辑关联 CRUD ====================

    public List<Map<String, Object>> listResourceRelations(Long resourceId) {
        return jdbc.queryForList("""
                SELECT rel.id, rel.datasource_id, rel.source_resource_id, sr.table_name AS source_table,
                       rel.source_column, rel.target_resource_id, tr.table_name AS target_table,
                       tr.display_name AS target_display_name, rel.target_column,
                       rel.target_label_column, rel.join_type, rel.cardinality,
                       rel.source_type, rel.description, rel.enabled
                FROM data_resource_relation rel
                JOIN data_resource sr ON sr.id = rel.source_resource_id
                JOIN data_resource tr ON tr.id = rel.target_resource_id
                WHERE rel.source_resource_id = ? OR rel.target_resource_id = ?
                ORDER BY rel.id ASC
                """, resourceId, resourceId);
    }

    public Long saveRelation(Long sourceResourceId, Map<String, Object> body) {
        Long targetResourceId = toLong(body.get("targetResourceId"));
        String sourceColumn = str(body.get("sourceColumn"));
        String targetColumn = str(body.get("targetColumn"));
        if (sourceResourceId == null || targetResourceId == null || sourceColumn.isEmpty() || targetColumn.isEmpty()) {
            throw new BusinessException(400, "关联关系必须指定源字段、目标表与目标关联字段");
        }
        Long dsId = jdbc.queryForObject("SELECT datasource_id FROM data_resource WHERE id = ?", Long.class, sourceResourceId);
        String targetLabelColumn = str(body.get("targetLabelColumn"));
        String joinType = str(body.get("joinType")).isEmpty() ? "LEFT" : str(body.get("joinType")).toUpperCase(Locale.ROOT);
        String cardinality = str(body.get("cardinality")).isEmpty() ? "N:1" : str(body.get("cardinality")).toUpperCase(Locale.ROOT);
        String description = str(body.get("description"));

        return jdbc.queryForObject("""
                INSERT INTO data_resource_relation (
                    datasource_id, source_resource_id, source_column,
                    target_resource_id, target_column, target_label_column,
                    join_type, cardinality, source_type, description, enabled
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'MANUAL', ?, TRUE)
                ON CONFLICT (source_resource_id, source_column, target_resource_id, target_column) DO UPDATE SET
                    target_label_column = EXCLUDED.target_label_column,
                    join_type = EXCLUDED.join_type,
                    cardinality = EXCLUDED.cardinality,
                    description = EXCLUDED.description,
                    enabled = TRUE,
                    updated_at = NOW()
                RETURNING id
                """, Long.class,
                dsId, sourceResourceId, sourceColumn,
                targetResourceId, targetColumn, targetLabelColumn.isEmpty() ? null : targetLabelColumn,
                joinType, cardinality, description
        );
    }

    public void deleteRelation(Long relationId) {
        jdbc.update("DELETE FROM data_resource_relation WHERE id = ?", relationId);
    }

    // ==================== 内部加载辅助 ====================

    private Map<Long, Map<String, ColumnSemantics>> loadColumns(
            List<Long> resourceIds,
            Collection<Map<String, Object>> resourceRows
    ) {
        Map<Long, Map<String, List<String>>> profileSamplesByRes = new HashMap<>();
        for (Map<String, Object> r : resourceRows) {
            Long rid = ((Number) r.get("id")).longValue();
            profileSamplesByRes.put(rid, extractProfileSamples(r.get("profile_json")));
        }

        String placeholders = String.join(",", Collections.nCopies(resourceIds.size(), "?"));
        List<Map<String, Object>> colRows = jdbc.queryForList(
                "SELECT resource_id, column_name, cn_name, description, synonyms, " +
                "value_source_type, enum_values, sensitivity, default_mask_rule " +
                "FROM data_resource_column WHERE resource_id IN (" + placeholders + ")",
                resourceIds.toArray()
        );

        Map<Long, Map<String, ColumnSemantics>> byRes = new HashMap<>();
        for (Map<String, Object> c : colRows) {
            Long rid = ((Number) c.get("resource_id")).longValue();
            String colName = str(c.get("column_name"));
            String lowerCol = colName.toLowerCase(Locale.ROOT);
            String sens = str(c.get("sensitivity")).toUpperCase(Locale.ROOT);
            String mask = str(c.get("default_mask_rule")).toUpperCase(Locale.ROOT);

            boolean sensitive = "L3".equals(sens) || "L4".equals(sens)
                    || (!mask.isEmpty() && !"NONE".equals(mask))
                    || guard.isSensitiveColumn("", colName, colName);
            List<String> samples = sensitive
                    ? List.of()
                    : profileSamplesByRes.getOrDefault(rid, Map.of()).getOrDefault(lowerCol, List.of());

            byRes.computeIfAbsent(rid, k -> new LinkedHashMap<>()).put(lowerCol, new ColumnSemantics(
                    str(c.get("cn_name")),
                    str(c.get("description")),
                    parseSqlTextArray(c.get("synonyms")),
                    str(c.get("value_source_type")).isEmpty() ? "NONE" : str(c.get("value_source_type")).toUpperCase(Locale.ROOT),
                    parseJsonList(c.get("enum_values")),
                    samples,
                    sens.isEmpty() ? "L1" : sens,
                    mask.isEmpty() ? "NONE" : mask
            ));
        }
        return byRes;
    }

    @SuppressWarnings("unchecked")
    private Map<String, List<String>> extractProfileSamples(Object profileJson) {
        if (profileJson == null) return Map.of();
        try {
            Map<String, Object> root = mapper.readValue(String.valueOf(profileJson), new TypeReference<>() {});
            Object colsObj = root.get("columns");
            if (!(colsObj instanceof List<?> cols)) return Map.of();
            Map<String, List<String>> out = new HashMap<>();
            for (Object item : cols) {
                if (!(item instanceof Map<?, ?> cm)) continue;
                String col = str(cm.get("column")).toLowerCase(Locale.ROOT);
                Object topObj = cm.get("topValues");
                if (col.isEmpty() || !(topObj instanceof List<?> tops) || tops.isEmpty()) continue;
                List<String> vals = new ArrayList<>();
                for (Object tv : tops) {
                    if (vals.size() >= MAX_SAMPLE_VALUES) break;
                    if (tv instanceof Map<?, ?> tm && tm.get("val") != null) {
                        String s = String.valueOf(tm.get("val")).trim();
                        if (!s.isEmpty() && s.length() <= 64) {
                            vals.add(s);
                        }
                    }
                }
                if (!vals.isEmpty()) {
                    out.put(col, vals);
                }
            }
            return out;
        } catch (Exception e) {
            return Map.of();
        }
    }

    private List<LogicalRelationInfo> loadRelations(List<Long> resourceIds) {
        String placeholders = String.join(",", Collections.nCopies(resourceIds.size(), "?"));
        List<Object> params = new ArrayList<>();
        params.addAll(resourceIds);
        params.addAll(resourceIds);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT sr.table_name AS src_table, rel.source_column, " +
                "       tr.table_name AS tgt_table, rel.target_column, rel.target_label_column, " +
                "       rel.join_type, rel.cardinality, rel.source_type, rel.description " +
                "FROM data_resource_relation rel " +
                "JOIN data_resource sr ON sr.id = rel.source_resource_id " +
                "JOIN data_resource tr ON tr.id = rel.target_resource_id " +
                "WHERE rel.enabled = TRUE AND (rel.source_resource_id IN (" + placeholders + ") OR rel.target_resource_id IN (" + placeholders + ")) " +
                "ORDER BY rel.id ASC",
                params.toArray()
        );
        List<LogicalRelationInfo> out = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            out.add(new LogicalRelationInfo(
                    str(r.get("src_table")),
                    str(r.get("source_column")),
                    str(r.get("tgt_table")),
                    str(r.get("target_column")),
                    str(r.get("target_label_column")),
                    str(r.get("join_type")),
                    str(r.get("cardinality")),
                    str(r.get("source_type")),
                    str(r.get("description"))
            ));
        }
        return out;
    }

    private List<SemanticMetricInfo> loadMetricsForResources(
            Long datasourceId,
            List<Long> resourceIds,
            Map<Long, String> idToTable
    ) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, metric_name, aliases, domain_category, formula_sql, filter_condition, " +
                "related_resource_ids, unit, description " +
                "FROM data_semantic_metric " +
                "WHERE enabled = TRUE AND (datasource_id IS NULL OR datasource_id = ?) " +
                "ORDER BY id ASC",
                datasourceId
        );
        Set<Long> targetSet = new HashSet<>(resourceIds);
        List<SemanticMetricInfo> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            List<Long> relIds = parseSqlLongArray(r.get("related_resource_ids"));
            boolean matches = relIds.isEmpty() || relIds.stream().anyMatch(targetSet::contains);
            if (!matches) continue;
            List<String> relTables = relIds.stream()
                    .map(idToTable::get)
                    .filter(Objects::nonNull)
                    .distinct()
                    .toList();
            out.add(new SemanticMetricInfo(
                    ((Number) r.get("id")).longValue(),
                    str(r.get("metric_name")),
                    parseSqlTextArray(r.get("aliases")),
                    str(r.get("domain_category")),
                    str(r.get("formula_sql")),
                    str(r.get("filter_condition")),
                    relTables,
                    str(r.get("unit")),
                    str(r.get("description"))
            ));
        }
        return out;
    }

    private Map<String, Object> normalizeMetricRow(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("datasourceId", r.get("datasource_id"));
        m.put("metricName", str(r.get("metric_name")));
        m.put("aliases", parseSqlTextArray(r.get("aliases")));
        m.put("domainCategory", str(r.get("domain_category")));
        m.put("formulaSql", str(r.get("formula_sql")));
        m.put("filterCondition", str(r.get("filter_condition")));
        m.put("relatedResourceIds", parseSqlLongArray(r.get("related_resource_ids")));
        m.put("unit", str(r.get("unit")));
        m.put("description", str(r.get("description")));
        m.put("enabled", Boolean.TRUE.equals(r.get("enabled")));
        return m;
    }

    public static List<String> parseSqlTextArray(Object raw) {
        if (raw == null) return List.of();
        if (raw instanceof List<?> list) {
            return list.stream().filter(Objects::nonNull).map(Object::toString).filter(s -> !s.isBlank()).toList();
        }
        if (raw instanceof String[] arr) {
            return Arrays.stream(arr).filter(Objects::nonNull).filter(s -> !s.isBlank()).toList();
        }
        if (raw instanceof Array sqlArr) {
            try {
                Object obj = sqlArr.getArray();
                if (obj instanceof Object[] arr) {
                    return Arrays.stream(arr).filter(Objects::nonNull).map(Object::toString).filter(s -> !s.isBlank()).toList();
                }
            } catch (Exception ignored) {
            }
        }
        return List.of();
    }

    public static List<Long> parseSqlLongArray(Object raw) {
        if (raw == null) return List.of();
        if (raw instanceof List<?> list) {
            List<Long> out = new ArrayList<>();
            for (Object o : list) {
                Long v = toLong(o);
                if (v != null) out.add(v);
            }
            return out;
        }
        if (raw instanceof Array sqlArr) {
            try {
                Object obj = sqlArr.getArray();
                if (obj instanceof Object[] arr) {
                    List<Long> out = new ArrayList<>();
                    for (Object o : arr) {
                        Long v = toLong(o);
                        if (v != null) out.add(v);
                    }
                    return out;
                }
            } catch (Exception ignored) {
            }
        }
        return List.of();
    }

    private List<Map<String, Object>> parseJsonList(Object raw) {
        if (raw == null) return List.of();
        try {
            return mapper.readValue(String.valueOf(raw), new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String[] toStringArray(Object raw) {
        if (raw instanceof Collection<?> col) {
            return col.stream().filter(Objects::nonNull).map(o -> o.toString().trim()).filter(s -> !s.isEmpty()).distinct().toArray(String[]::new);
        }
        if (raw instanceof String s && !s.isBlank()) {
            return Arrays.stream(s.split("[,，]")).map(String::trim).filter(t -> !t.isEmpty()).distinct().toArray(String[]::new);
        }
        return new String[0];
    }

    private static Long[] toLongArray(Object raw) {
        if (raw instanceof Collection<?> col) {
            List<Long> out = new ArrayList<>();
            for (Object o : col) {
                Long v = toLong(o);
                if (v != null) out.add(v);
            }
            return out.toArray(Long[]::new);
        }
        return new Long[0];
    }

    private static Long toLong(Object v) {
        if (v instanceof Number n) return n.longValue();
        if (v instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }
}
