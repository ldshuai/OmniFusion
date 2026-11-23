package com.datacollect.realtime;

import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceService;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
public class DynamicTableWriter {
    private static final Pattern SAFE_IDENT = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*$");
    private final DataSourceService dataSourceService;
    private final Map<String, Set<String>> schemaCache = new ConcurrentHashMap<>();

    public DynamicTableWriter(DataSourceService dataSourceService) {
        this.dataSourceService = dataSourceService;
    }

    public synchronized void writeRecord(Long datasourceId, String tableName, Map<String, Object> record, boolean dynamicSchema) {
        if (record == null || record.isEmpty()) return;
        String safeTable = sanitizeIdent(tableName);
        Map<String, Object> cleanRec = new LinkedHashMap<>();
        for (var e : record.entrySet()) {
            cleanRec.put(sanitizeIdent(e.getKey()), e.getValue());
        }

        String cacheKey = datasourceId + ":" + safeTable;
        Set<String> knownCols = schemaCache.get(cacheKey);
        if (knownCols == null) {
            knownCols = loadExistingColumns(datasourceId, safeTable);
            if (knownCols.isEmpty()) {
                // 自动建表
                String colDefs = cleanRec.entrySet().stream()
                        .map(e -> e.getKey() + " " + inferSqlType(e.getValue()))
                        .collect(Collectors.joining(", "));
                dataSourceService.executeSql(datasourceId,
                        "CREATE TABLE IF NOT EXISTS " + safeTable + " (_rt_id BIGSERIAL PRIMARY KEY, _rt_ts TIMESTAMPTZ DEFAULT NOW(), " + colDefs + ")");
                knownCols = new HashSet<>(cleanRec.keySet());
            }
            schemaCache.put(cacheKey, knownCols);
        }

        if (dynamicSchema) {
            for (var e : cleanRec.entrySet()) {
                if (!knownCols.contains(e.getKey())) {
                    String colType = inferSqlType(e.getValue());
                    dataSourceService.executeSql(datasourceId,
                            "ALTER TABLE " + safeTable + " ADD COLUMN IF NOT EXISTS " + e.getKey() + " " + colType);
                    knownCols.add(e.getKey());
                }
            }
        }

        List<String> targetCols = cleanRec.keySet().stream()
                .filter(knownCols::contains)
                .toList();
        if (targetCols.isEmpty()) return;

        String colList = String.join(", ", targetCols);
        String valList = targetCols.stream().map(c -> formatSqlValue(cleanRec.get(c))).collect(Collectors.joining(", "));
        dataSourceService.executeSql(datasourceId,
                "INSERT INTO " + safeTable + " (" + colList + ") VALUES (" + valList + ")");
    }

    private Set<String> loadExistingColumns(Long dsId, String tableName) {
        try {
            List<Map<String, Object>> schema = dataSourceService.getTableSchema(dsId, tableName);
            Set<String> set = new HashSet<>();
            for (Map<String, Object> col : schema) {
                Object name = col.get("name");
                if (name != null) set.add(name.toString().toLowerCase());
            }
            return set;
        } catch (Exception e) {
            return new HashSet<>();
        }
    }

    private String sanitizeIdent(String raw) {
        if (raw == null || raw.isBlank()) throw new BusinessException("字段或表名不能为空");
        String cleaned = raw.trim().toLowerCase().replaceAll("[^a-z0-9_]", "_");
        if (!Character.isLetter(cleaned.charAt(0)) && cleaned.charAt(0) != '_') {
            cleaned = "f_" + cleaned;
        }
        if (!SAFE_IDENT.matcher(cleaned).matches()) {
            throw new BusinessException("非法标识符: " + raw);
        }
        return cleaned;
    }

    private String inferSqlType(Object value) {
        if (value instanceof Integer || value instanceof Long) return "BIGINT";
        if (value instanceof Double || value instanceof Float || value instanceof java.math.BigDecimal) return "DOUBLE PRECISION";
        if (value instanceof Boolean) return "BOOLEAN";
        return "TEXT";
    }

    private String formatSqlValue(Object v) {
        if (v == null) return "NULL";
        if (v instanceof Number || v instanceof Boolean) return v.toString();
        return "'" + v.toString().replace("'", "''") + "'";
    }
}
