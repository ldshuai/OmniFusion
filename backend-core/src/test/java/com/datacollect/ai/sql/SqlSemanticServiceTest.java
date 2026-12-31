package com.datacollect.ai.sql;

import com.datacollect.common.CryptoService;
import com.datacollect.service.engine.DataMaskingEngine;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SqlSemanticServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final ReadOnlySqlGuard guard = new ReadOnlySqlGuard();
    private final DataMaskingEngine maskingEngine = new DataMaskingEngine(new CryptoService("0123456789abcdef0123456789abcdef"), mapper);

    @Test
    void extractsReferencedTablesFromJoinCteAndSchemaQualifiedSql() {
        String sql = """
                WITH recent AS (
                    SELECT category_code, owner_phone FROM public.dwd_place_standard WHERE id > 10
                )
                SELECT r.category_code, c.name
                FROM recent r
                LEFT JOIN "public"."dim_place_category" c ON r.category_code = c.code
                """;
        Set<String> tables = guard.extractReferencedTables(sql);
        assertTrue(tables.contains("dwd_place_standard"));
        assertTrue(tables.contains("dim_place_category"));
    }

    @Test
    void appliesTieredGovernanceMaskingAndPreventsBlankSourceTableBypass() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(contains("FROM data_resource r"), any(Object[].class))).thenReturn(List.of(
                Map.of("table_name", "dwd_customer", "column_name", "phone", "sensitivity", "L3", "default_mask_rule", "PHONE"),
                Map.of("table_name", "dwd_customer", "column_name", "customer_name", "sensitivity", "L2", "default_mask_rule", "NAME")
        ));

        SqlSemanticService service = new SqlSemanticService(jdbc, mapper, guard, maskingEngine);
        SqlSemanticService.GovernanceMaskPolicy policy = service.loadMaskingPolicyForSql(
                1L, "SELECT COALESCE(phone, '') AS phone, customer_name, password_enc FROM dwd_customer");

        assertFalse(policy.isEmpty());

        // phone has blank sourceTable (simulating COALESCE expression); customer_name has explicit table; password_enc already REDACTED
        var cols = List.of(
                new ReadOnlySqlExecutor.ResultColumn("phone", "phone", "varchar", ""),
                new ReadOnlySqlExecutor.ResultColumn("customer_name", "customer_name", "varchar", "dwd_customer"),
                new ReadOnlySqlExecutor.ResultColumn("password_enc", "password_enc", "varchar", "dwd_customer")
        );
        List<Map<String, Object>> rows = List.of(
                new LinkedHashMap<>(Map.of(
                        "phone", "13812345678",
                        "customer_name", "张三丰",
                        "password_enc", ReadOnlySqlGuard.REDACTED_VALUE
                ))
        );

        Set<String> maskedCols = new LinkedHashSet<>();
        List<Map<String, Object>> masked = service.applyGovernanceMasking(cols, rows, policy, maskedCols);

        assertEquals(Set.of("phone", "customer_name"), maskedCols);
        assertNotEquals("13812345678", masked.get(0).get("phone"));
        assertTrue(String.valueOf(masked.get(0).get("phone")).contains("*"));
        assertEquals("张*丰", masked.get(0).get("customer_name"));
        assertEquals(ReadOnlySqlGuard.REDACTED_VALUE, masked.get(0).get("password_enc"));
    }

    @Test
    void enrichesTablesWithSemanticsRelationsMetricsAndSafeProfileSamples() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);

        String profileJson = """
                {
                  "columns": [
                    {"column": "category_code", "topValues": [{"val": "A01", "cnt": 100}, {"val": "B02", "cnt": 50}]},
                    {"column": "phone", "topValues": [{"val": "13800138000", "cnt": 1}]}
                  ]
                }
                """;
        when(jdbc.queryForList(contains("FROM data_resource WHERE datasource_id = ?"), any(Object[].class)))
                .thenReturn(List.of(Map.of(
                        "id", 10L,
                        "table_name", "dwd_place_standard",
                        "schema_name", "public",
                        "display_name", "标准地名库",
                        "description", "融合后的标准地名主表",
                        "domain_category", "地名治理",
                        "default_filter", "status = 'PUBLISHED'",
                        "profile_json", profileJson
                )));

        when(jdbc.queryForList(contains("FROM data_resource_column WHERE resource_id IN"), any(Object[].class)))
                .thenReturn(List.of(
                        Map.of(
                                "resource_id", 10L,
                                "column_name", "category_code",
                                "cn_name", "地名分类编码",
                                "description", "关联地名分类维表",
                                "synonyms", List.of("大类", "分类"),
                                "value_source_type", "FOREIGN_KEY",
                                "enum_values", "[]",
                                "sensitivity", "L1",
                                "default_mask_rule", "NONE"
                        ),
                        Map.of(
                                "resource_id", 10L,
                                "column_name", "phone",
                                "cn_name", "联系电话",
                                "description", "",
                                "synonyms", List.of(),
                                "value_source_type", "NONE",
                                "enum_values", "[]",
                                "sensitivity", "L3",
                                "default_mask_rule", "PHONE"
                        )
                ));

        when(jdbc.queryForList(contains("FROM data_resource_relation rel"), any(Object[].class)))
                .thenReturn(List.of(Map.of(
                        "src_table", "dwd_place_standard",
                        "source_column", "category_code",
                        "tgt_table", "dim_place_category",
                        "target_column", "code",
                        "target_label_column", "name",
                        "join_type", "LEFT",
                        "cardinality", "N:1",
                        "source_type", "MANUAL",
                        "description", "关联地名分类名称"
                )));

        when(jdbc.queryForList(contains("FROM data_semantic_metric"), eq(1L)))
                .thenReturn(List.of(Map.of(
                        "id", 1L,
                        "metric_name", "标准地名总量",
                        "aliases", List.of("地名数"),
                        "domain_category", "地名治理",
                        "formula_sql", "COUNT(*)",
                        "filter_condition", "status = 'PUBLISHED'",
                        "related_resource_ids", List.of(10L),
                        "unit", "条",
                        "description", "仅统计已发布标准地名"
                )));

        SqlSemanticService service = new SqlSemanticService(jdbc, mapper, guard, maskingEngine);
        SqlSemanticService.SemanticBundle bundle = service.loadForTables(1L, "public", List.of("dwd_place_standard"));

        SqlSemanticService.TableSemantics ts = bundle.tablesByLowerName().get("dwd_place_standard");
        assertNotNull(ts);
        assertEquals("标准地名库", ts.displayName());
        assertEquals("status = 'PUBLISHED'", ts.defaultFilter());

        SqlSemanticService.ColumnSemantics catCol = ts.columnsByLowerName().get("category_code");
        assertEquals(List.of("A01", "B02"), catCol.sampleValues());
        assertEquals(List.of("大类", "分类"), catCol.synonyms());

        // Sensitive column phone must NOT leak profile sample values
        SqlSemanticService.ColumnSemantics phoneCol = ts.columnsByLowerName().get("phone");
        assertTrue(phoneCol.sampleValues().isEmpty());

        assertEquals(1, bundle.logicalRelations().size());
        assertEquals("name", bundle.logicalRelations().get(0).targetLabelColumn());
        assertEquals(1, bundle.semanticMetrics().size());
        assertEquals("标准地名总量", bundle.semanticMetrics().get(0).metricName());
    }
}
