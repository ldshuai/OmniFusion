package com.datacollect.service.catalog;

import com.datacollect.ai.sql.ReadOnlySqlGuard;
import com.datacollect.ai.sql.SqlSemanticService;
import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.quality.QualityService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 资产目录元数据治理与自动表级血缘引擎（一键扫描建档 + 字段业务字典/敏感分级 + ETL/流/填报/API/产品血缘）
 */
@Service
public class AssetCatalogLineageService {
    private static final Pattern SQL_TABLE_REF = Pattern.compile("\\b(?:FROM|JOIN)\\s+\"?([a-zA-Z_][a-zA-Z0-9_]*)\"?", Pattern.CASE_INSENSITIVE);
    private static final Pattern SAFE_SQL_IDENT = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_$]*$");
    private static final List<String> SENSITIVITY_ORDER = List.of("L1", "L2", "L3", "L4");

    private final JdbcTemplate jdbc;
    private final DataSourceService dataSourceService;
    private final ObjectMapper objectMapper;
    private final ReadOnlySqlGuard sqlGuard = new ReadOnlySqlGuard();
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
        DataSourceConfigDto.ConnInfo dsInfo = dataSourceService.getConnInfo(datasourceId);
        String defaultSchema = resolveScanSchema(dsInfo);
        List<String> tables = dataSourceService.listTables(datasourceId);
        String prefix = tablePrefix != null ? tablePrefix.trim().toLowerCase(Locale.ROOT) : "";
        int scannedTables = 0;
        int syncedColumns = 0;
        Map<String, Long> tableToResId = new LinkedHashMap<>();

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
                        "INSERT INTO data_resource (name, display_name, resource_type, datasource_id, schema_name, table_name, column_count, last_synced_at, created_by, owner_id) " +
                        "VALUES (?, ?, 'DB_TABLE', ?, ?, ?, ?, NOW(), ?, ?) RETURNING id",
                        Long.class, table, table, datasourceId, defaultSchema, table, schema.size(), userId, userId);
            } else {
                resId = ((Number) existingRes.get(0).get("id")).longValue();
                jdbc.update("UPDATE data_resource SET schema_name=CASE WHEN COALESCE(schema_name,'')='' THEN ? ELSE schema_name END, column_count=?, last_synced_at=NOW(), updated_at=NOW() WHERE id=?",
                        defaultSchema, schema.size(), resId);
            }

            if (resId != null) {
                tableToResId.put(table.toLowerCase(Locale.ROOT), resId);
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
        int importedFks = importPhysicalForeignKeys(dsInfo, defaultSchema, tableToResId);
        return Map.of(
                "datasourceId", datasourceId,
                "scannedTables", scannedTables,
                "syncedColumns", syncedColumns,
                "importedForeignKeys", importedFks
        );
    }

    private String resolveScanSchema(DataSourceConfigDto.ConnInfo info) {
        if (info == null) return "";
        if (info.extraProps() != null && info.extraProps().get("schema") != null) {
            String s = String.valueOf(info.extraProps().get("schema")).trim();
            if (!s.isEmpty()) return s;
        }
        String type = info.dsType() == null ? "" : info.dsType().trim().toUpperCase(Locale.ROOT);
        if ("POSTGRESQL".equals(type) || "POSTGIS".equals(type)) return "public";
        if ("MYSQL".equals(type) || "MARIADB".equals(type)) return info.databaseName() == null ? "" : info.databaseName().trim();
        if ("ORACLE".equals(type) || "DAMENG".equals(type)) return info.username() == null ? "" : info.username().trim().toUpperCase(Locale.ROOT);
        return "";
    }

    private int importPhysicalForeignKeys(DataSourceConfigDto.ConnInfo info, String defaultSchema, Map<String, Long> tableToResId) {
        if (info == null || tableToResId.isEmpty()) return 0;
        int imported = 0;
        try (Connection conn = dataSourceService.openJdbcConnection(info)) {
            DatabaseMetaData md = conn.getMetaData();
            String catalog = conn.getCatalog();
            String schemaArg = defaultSchema.isEmpty() ? null : defaultSchema;
            for (Map.Entry<String, Long> e : tableToResId.entrySet()) {
                String srcTableLower = e.getKey();
                Long srcResId = e.getValue();
                try (ResultSet rs = md.getImportedKeys(catalog, schemaArg, srcTableLower)) {
                    while (rs != null && rs.next()) {
                        String fkCol = rs.getString("FKCOLUMN_NAME");
                        String pkTable = rs.getString("PKTABLE_NAME");
                        String pkCol = rs.getString("PKCOLUMN_NAME");
                        if (fkCol == null || pkTable == null || pkCol == null) continue;
                        Long tgtResId = tableToResId.get(pkTable.trim().toLowerCase(Locale.ROOT));
                        if (tgtResId == null) continue;
                        int changed = jdbc.update("""
                                INSERT INTO data_resource_relation (
                                    datasource_id, source_resource_id, source_column,
                                    target_resource_id, target_column, join_type, cardinality, source_type, description, enabled
                                ) VALUES (?, ?, ?, ?, ?, 'LEFT', 'N:1', 'PHYSICAL', '物理外键自动扫描', TRUE)
                                ON CONFLICT (source_resource_id, source_column, target_resource_id, target_column) DO NOTHING
                                """, info.id(), srcResId, fkCol.trim(), tgtResId, pkCol.trim());
                        if (changed > 0) imported++;
                        jdbc.update("""
                                UPDATE data_resource_column
                                SET value_source_type = 'FOREIGN_KEY', updated_at = NOW()
                                WHERE resource_id = ? AND column_name = ? AND COALESCE(value_source_type, 'NONE') = 'NONE'
                                """, srcResId, fkCol.trim());
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
        return imported;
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

    // ==================== 2. 字段业务字典、值域枚举与外键关联维护 ====================
    public List<Map<String, Object>> listResourceColumns(Long resourceId) {
        List<Map<String, Object>> cols = jdbc.queryForList(
                "SELECT * FROM data_resource_column WHERE resource_id = ? ORDER BY ordinal_position, id", resourceId);
        if (cols.isEmpty()) {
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
                    cols = jdbc.queryForList(
                            "SELECT * FROM data_resource_column WHERE resource_id = ? ORDER BY ordinal_position, id", resourceId);
                } catch (Exception ignored) {
                }
            }
        }
        return enrichColumnsWithSemantics(resourceId, cols);
    }

    private List<Map<String, Object>> enrichColumnsWithSemantics(Long resourceId, List<Map<String, Object>> cols) {
        if (cols == null || cols.isEmpty()) return List.of();
        Map<String, Map<String, Object>> fkByCol = new HashMap<>();
        try {
            List<Map<String, Object>> rels = jdbc.queryForList("""
                    SELECT rel.source_column, rel.target_resource_id, tr.table_name AS target_table,
                           tr.display_name AS target_display_name, rel.target_column,
                           rel.target_label_column, rel.join_type, rel.cardinality,
                           rel.source_type, rel.description
                    FROM data_resource_relation rel
                    JOIN data_resource tr ON tr.id = rel.target_resource_id
                    WHERE rel.source_resource_id = ? AND rel.enabled = TRUE
                    ORDER BY (rel.source_type = 'MANUAL') DESC, rel.id ASC
                    """, resourceId);
            for (Map<String, Object> r : rels) {
                String col = String.valueOf(r.get("source_column"));
                fkByCol.putIfAbsent(col.toLowerCase(Locale.ROOT), Map.of(
                        "targetResourceId", r.get("target_resource_id"),
                        "targetTable", r.get("target_table") == null ? "" : r.get("target_table").toString(),
                        "targetDisplayName", r.get("target_display_name") == null ? "" : r.get("target_display_name").toString(),
                        "targetColumn", r.get("target_column") == null ? "" : r.get("target_column").toString(),
                        "targetLabelColumn", r.get("target_label_column") == null ? "" : r.get("target_label_column").toString(),
                        "joinType", r.get("join_type") == null ? "LEFT" : r.get("join_type").toString(),
                        "cardinality", r.get("cardinality") == null ? "N:1" : r.get("cardinality").toString(),
                        "sourceType", r.get("source_type") == null ? "MANUAL" : r.get("source_type").toString(),
                        "description", r.get("description") == null ? "" : r.get("description").toString()
                ));
            }
        } catch (Exception ignored) {
        }

        List<Map<String, Object>> out = new ArrayList<>(cols.size());
        for (Map<String, Object> row : cols) {
            Map<String, Object> copy = new LinkedHashMap<>(row);
            String colName = String.valueOf(row.get("column_name"));
            copy.put("synonyms", SqlSemanticService.parseSqlTextArray(row.get("synonyms")));
            copy.put("value_source_type", row.get("value_source_type") == null ? "NONE" : row.get("value_source_type").toString());
            copy.put("enum_values", parseEnumValues(row.get("enum_values")));
            Map<String, Object> fk = fkByCol.get(colName.toLowerCase(Locale.ROOT));
            if (fk != null) {
                copy.put("foreign_key", fk);
            }
            out.add(copy);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    public void saveResourceColumns(Long resourceId, List<Map<String, Object>> columns) {
        Long dsId = jdbc.queryForObject("SELECT datasource_id FROM data_resource WHERE id = ?", Long.class, resourceId);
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

            boolean hasSemanticFields = col.containsKey("synonyms") || col.containsKey("value_source_type")
                    || col.containsKey("enum_values") || col.containsKey("foreign_key");
            if (!hasSemanticFields) {
                jdbc.update(
                        "UPDATE data_resource_column SET cn_name=?, description=?, sensitivity=?, default_mask_rule=?, updated_at=NOW() " +
                        "WHERE resource_id=? AND column_name=?",
                        cnName, desc, sens, mask, resourceId, colName);
                continue;
            }

            String[] synonyms = normalizeSynonyms(col.get("synonyms"));
            String mode = col.get("value_source_type") != null
                    ? col.get("value_source_type").toString().trim().toUpperCase(Locale.ROOT)
                    : "NONE";
            if (!Set.of("NONE", "MANUAL", "FOREIGN_KEY").contains(mode)) {
                mode = "NONE";
            }
            String enumJson = "MANUAL".equals(mode) ? serializeEnumValues(col.get("enum_values")) : null;

            jdbc.update("""
                    UPDATE data_resource_column
                    SET cn_name=?, description=?, sensitivity=?, default_mask_rule=?,
                        synonyms=?, value_source_type=?, enum_values=CAST(? AS JSONB), updated_at=NOW()
                    WHERE resource_id=? AND column_name=?
                    """,
                    cnName, desc, sens, mask,
                    synonyms, mode, enumJson, resourceId, colName);

            // 同步单列外键至 data_resource_relation（保留物理外键，原子维护人工外键）
            if ("FOREIGN_KEY".equals(mode) && col.get("foreign_key") instanceof Map<?, ?> fkRaw) {
                Map<String, Object> fk = (Map<String, Object>) fkRaw;
                Long targetResId = parseLong(fk.get("targetResourceId"));
                String targetCol = fk.get("targetColumn") == null ? "" : fk.get("targetColumn").toString().trim();
                if (targetResId != null && !targetCol.isEmpty()) {
                    String targetLabelCol = fk.get("targetLabelColumn") == null ? "" : fk.get("targetLabelColumn").toString().trim();
                    String joinType = fk.get("joinType") == null || fk.get("joinType").toString().isBlank()
                            ? "LEFT" : fk.get("joinType").toString().trim().toUpperCase(Locale.ROOT);
                    String cardinality = fk.get("cardinality") == null || fk.get("cardinality").toString().isBlank()
                            ? "N:1" : fk.get("cardinality").toString().trim().toUpperCase(Locale.ROOT);
                    String fkDesc = fk.get("description") == null ? "" : fk.get("description").toString().trim();

                    jdbc.update(
                            "DELETE FROM data_resource_relation WHERE source_resource_id = ? AND source_column = ? AND source_type = 'MANUAL'",
                            resourceId, colName);
                    jdbc.update("""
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
                            """,
                            dsId, resourceId, colName, targetResId, targetCol,
                            targetLabelCol.isEmpty() ? null : targetLabelCol,
                            joinType, cardinality, fkDesc);
                }
            } else {
                jdbc.update(
                        "DELETE FROM data_resource_relation WHERE source_resource_id = ? AND source_column = ? AND source_type = 'MANUAL'",
                        resourceId, colName);
            }
        }
        jdbc.update("UPDATE data_resource SET sensitivity=?, updated_at=NOW() WHERE id=?", maxSensitivity, resourceId);
    }

    /**
     * 安全采样列枚举值（供前端「读取库中枚举值」一键填充编码）：
     * - 阻断 L3/L4、配置脱敏规则或命中 ReadOnlySqlGuard 敏感列；
     * - 强制只读 + 5s 超时 + 有界子查询（最多扫描 5000 行，返回最多 30 个去重值）。
     */
    public List<String> sampleColumnValues(Long resourceId, String columnName) {
        if (columnName == null || !SAFE_SQL_IDENT.matcher(columnName.trim()).matches()) {
            throw new BusinessException(400, "非法列名: " + columnName);
        }
        String cleanCol = columnName.trim();
        List<Map<String, Object>> resRows = jdbc.queryForList(
                "SELECT id, datasource_id, schema_name, table_name FROM data_resource WHERE id = ?", resourceId);
        if (resRows.isEmpty()) {
            throw new BusinessException(404, "数据资源不存在: " + resourceId);
        }
        Map<String, Object> res = resRows.get(0);
        Long dsId = parseLong(res.get("datasource_id"));
        String tableName = res.get("table_name") == null ? "" : res.get("table_name").toString().trim();
        if (dsId == null || tableName.isEmpty() || !SAFE_SQL_IDENT.matcher(tableName).matches()) {
            throw new BusinessException(400, "该资源未绑定有效的数据库表");
        }

        if (sqlGuard.isSensitiveColumn(tableName, cleanCol, cleanCol)) {
            throw new BusinessException(403, "敏感列禁止枚举值采样: " + cleanCol);
        }
        List<Map<String, Object>> colMeta = jdbc.queryForList(
                "SELECT sensitivity, default_mask_rule FROM data_resource_column WHERE resource_id = ? AND column_name = ?",
                resourceId, cleanCol);
        if (!colMeta.isEmpty()) {
            String sens = String.valueOf(colMeta.get(0).getOrDefault("sensitivity", "L1")).toUpperCase(Locale.ROOT);
            String mask = String.valueOf(colMeta.get(0).getOrDefault("default_mask_rule", "NONE")).toUpperCase(Locale.ROOT);
            if ("L3".equals(sens) || "L4".equals(sens) || !"NONE".equals(mask)) {
                throw new BusinessException(403, "高敏感或已配置脱敏规则的列禁止明文采样: " + cleanCol);
            }
        }

        DataSourceConfigDto.ConnInfo info = dataSourceService.getConnInfo(dsId);
        String dsType = info.dsType() == null ? "" : info.dsType().trim().toUpperCase(Locale.ROOT);
        String sql = buildBoundedSampleSql(dsType, tableName, cleanCol);

        List<String> values = new ArrayList<>();
        try (Connection conn = dataSourceService.openJdbcConnection(info)) {
            boolean transactional = !"TRINO".equals(dsType) && !"ICEBERG".equals(dsType) && !"HIVE".equals(dsType);
            if (transactional) {
                try {
                    conn.setAutoCommit(false);
                    conn.setReadOnly(true);
                } catch (Exception ignored) {
                }
            }
            try (Statement st = conn.createStatement()) {
                try {
                    st.setQueryTimeout(5);
                } catch (Exception ignored) {
                }
                st.setMaxRows(30);
                try (ResultSet rs = st.executeQuery(sql)) {
                    while (rs != null && rs.next() && values.size() < 30) {
                        Object v = rs.getObject(1);
                        if (v != null) {
                            String s = String.valueOf(v).trim();
                            if (!s.isEmpty() && s.length() <= 120) {
                                values.add(s);
                            }
                        }
                    }
                }
            } finally {
                if (transactional) {
                    try {
                        conn.rollback();
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(400, "读取列枚举值失败: " + e.getMessage());
        }
        return values;
    }

    private String buildBoundedSampleSql(String dsType, String tableName, String colName) {
        if ("ORACLE".equals(dsType) || "DAMENG".equals(dsType) || "DM".equals(dsType)) {
            return "SELECT DISTINCT val FROM (SELECT " + colName + " AS val FROM " + tableName
                    + " WHERE " + colName + " IS NOT NULL AND ROWNUM <= 5000) t WHERE ROWNUM <= 30";
        }
        if ("MYSQL".equals(dsType) || "MARIADB".equals(dsType)) {
            return "SELECT DISTINCT val FROM (SELECT `" + colName + "` AS val FROM `" + tableName
                    + "` WHERE `" + colName + "` IS NOT NULL LIMIT 5000) t ORDER BY val LIMIT 30";
        }
        return "SELECT DISTINCT val FROM (SELECT \"" + colName + "\" AS val FROM \"" + tableName
                + "\" WHERE \"" + colName + "\" IS NOT NULL LIMIT 5000) t ORDER BY val LIMIT 30";
    }

    private List<Map<String, Object>> parseEnumValues(Object raw) {
        if (raw == null) return List.of();
        try {
            return objectMapper.readValue(String.valueOf(raw), new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private String serializeEnumValues(Object raw) {
        if (raw == null) return null;
        try {
            if (raw instanceof Collection<?> col) {
                List<Map<String, String>> clean = new ArrayList<>();
                for (Object item : col) {
                    if (item instanceof Map<?, ?> m) {
                        String code = m.get("code") == null ? "" : m.get("code").toString().trim();
                        String label = m.get("label") == null ? "" : m.get("label").toString().trim();
                        if (!code.isEmpty()) {
                            clean.add(Map.of("code", code, "label", label));
                        }
                    }
                }
                return clean.isEmpty() ? null : objectMapper.writeValueAsString(clean);
            }
            return objectMapper.writeValueAsString(raw);
        } catch (Exception e) {
            return null;
        }
    }

    private static String[] normalizeSynonyms(Object raw) {
        if (raw instanceof Collection<?> col) {
            return col.stream().filter(Objects::nonNull).map(o -> o.toString().trim()).filter(s -> !s.isEmpty()).distinct().toArray(String[]::new);
        }
        if (raw instanceof String s && !s.isBlank()) {
            return Arrays.stream(s.split("[,，]")).map(String::trim).filter(t -> !t.isEmpty()).distinct().toArray(String[]::new);
        }
        return new String[0];
    }

    private static Long parseLong(Object v) {
        if (v instanceof Number n) return n.longValue();
        if (v instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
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
