package com.datacollect.service;

import com.datacollect.common.BusinessException;
import com.datacollect.common.CryptoService;
import com.datacollect.quality.engine.DqSqlDialect;
import com.datacollect.service.engine.ApiQueryEngine;
import com.datacollect.service.engine.DataMaskingEngine;
import com.datacollect.service.engine.OpenApiDocGenerator;
import com.datacollect.service.gateway.HmacSignVerifier;
import com.datacollect.service.gateway.InMemoryGatewayRateLimiter;
import com.datacollect.service.gateway.InMemoryGatewayResultCache;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class DataServiceStage1Test {
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final CryptoService cryptoService = new CryptoService("0123456789abcdeffedcba9876543210");
    private final ApiQueryEngine queryEngine = new ApiQueryEngine(null, objectMapper);
    private final DataMaskingEngine maskingEngine = new DataMaskingEngine(cryptoService, objectMapper);
    private final OpenApiDocGenerator docGenerator = new OpenApiDocGenerator(objectMapper);

    @Test
    void wizardModeShouldBuildParameterizedSqlWithPaginationAndSorting() {
        Map<String, Object> svc = new HashMap<>();
        svc.put("api_mode", "WIZARD");
        svc.put("table_name", "sample_records");
        svc.put("max_page_size", 500);
        svc.put("resp_fields_json", "[{\"field\":\"id\"},{\"field\":\"record_no\",\"alias\":\"recordNo\"},{\"field\":\"amount\"}]");
        svc.put("req_params_json", """
                [
                  {"name":"region","field":"region","op":"IN","dataType":"STRING","multiValue":true},
                  {"name":"min_amount","field":"amount","op":"GTE","dataType":"DECIMAL"},
                  {"name":"keyword","field":"source_name","op":"LIKE","dataType":"STRING"}
                ]
                """);
        svc.put("order_by_json", "[{\"field\":\"amount\",\"direction\":\"DESC\"}]");

        Map<String, String> params = Map.of(
                "region", "华东,华北",
                "min_amount", "100.5",
                "keyword", "测试' OR '1'='1",
                "page", "2",
                "pageSize", "20",
                "sortBy", "amount",
                "sortOrder", "ASC"
        );

        ApiQueryEngine.CompiledQuery pg = queryEngine.compile(svc, params, DqSqlDialect.POSTGRESQL);
        assertTrue(pg.countSql().startsWith("SELECT COUNT(*) AS cnt FROM \"sample_records\" WHERE "));
        assertTrue(pg.dataSql().contains("\"record_no\" AS \"recordNo\""));
        assertTrue(pg.dataSql().contains("ORDER BY \"amount\" ASC"));
        assertTrue(pg.dataSql().endsWith("LIMIT 20 OFFSET 20"));
        // SQL injection string must stay inside bound params, never interpolated into SQL
        assertFalse(pg.dataSql().contains("OR '1'='1"));
        assertEquals(4, pg.dataParams().size());
        assertEquals("华东", pg.dataParams().get(0));
        assertEquals("华北", pg.dataParams().get(1));

        ApiQueryEngine.CompiledQuery oracle = queryEngine.compile(svc, params, DqSqlDialect.ORACLE);
        assertTrue(oracle.dataSql().endsWith("OFFSET 20 ROWS FETCH NEXT 20 ROWS ONLY"));
    }

    @Test
    void sqlTemplateModeShouldSupportOptionalBlocksAndRejectDangerousSql() {
        Map<String, Object> svc = new HashMap<>();
        svc.put("api_mode", "SQL");
        svc.put("sql_template", """
                SELECT o.id, o.region, o.amount
                FROM sample_records o
                WHERE o.status = #{status}
                /*[ AND o.region = #{region} ]*/
                /*[ AND o.amount >= #{minAmount} ]*/
                """);
        svc.put("req_params_json", """
                [
                  {"name":"status","dataType":"STRING","required":true},
                  {"name":"region","dataType":"STRING","required":false},
                  {"name":"minAmount","dataType":"DECIMAL","required":false}
                ]
                """);

        // Only status and minAmount provided -> region optional block omitted
        ApiQueryEngine.CompiledQuery compiled = queryEngine.compile(
                svc, Map.of("status", "ACTIVE", "minAmount", "500"), DqSqlDialect.POSTGRESQL);
        assertFalse(compiled.dataSql().contains("o.region ="));
        assertTrue(compiled.dataSql().contains("o.amount >= ?"));
        assertEquals(2, compiled.dataParams().size());

        // Missing required param -> 400
        assertThrows(BusinessException.class, () ->
                queryEngine.compile(svc, Map.of("region", "华东"), DqSqlDialect.POSTGRESQL));

        // Dangerous DML SQL -> rejected by SqlSafetyChecker
        svc.put("sql_template", "DELETE FROM sample_records WHERE status = #{status}");
        assertThrows(BusinessException.class, () ->
                queryEngine.compile(svc, Map.of("status", "ACTIVE"), DqSqlDialect.POSTGRESQL));
    }

    @Test
    void maskingEngineShouldApplyAll8StrategiesAndHonorApiOverride() {
        Map<String, String> resourceDefaults = Map.of(
                "phone", "PHONE",
                "email", "EMAIL",
                "id_card", "ID_CARD"
        );
        List<DataMaskingEngine.MaskRule> apiRules = List.of(
                new DataMaskingEngine.MaskRule("email", "FIXED", "[REDACTED]"),
                new DataMaskingEngine.MaskRule("name", "NAME", "***"),
                new DataMaskingEngine.MaskRule("bank_card", "BANK_CARD", "***"),
                new DataMaskingEngine.MaskRule("uid", "HASH_SHA256", "***"),
                new DataMaskingEngine.MaskRule("secret_note", "NULLIFY", "***")
        );
        Map<String, DataMaskingEngine.MaskRule> merged = maskingEngine.mergeRules(resourceDefaults, apiRules);

        Map<String, Object> row = new LinkedHashMap<>();
        row.put("phone", "13812345678");
        row.put("email", "alice@example.com");
        row.put("id_card", "110101199001011234");
        row.put("name", "张三丰");
        row.put("bank_card", "6222021234567890123");
        row.put("uid", "user-42");
        row.put("secret_note", "top-secret");

        List<Map<String, Object>> masked = maskingEngine.maskRecords(List.of(row), merged);
        Map<String, Object> r = masked.get(0);
        assertEquals("138****5678", r.get("phone"));
        assertEquals("[REDACTED]", r.get("email"));
        assertEquals("110101********1234", r.get("id_card"));
        assertEquals("张*丰", r.get("name"));
        assertTrue(r.get("bank_card").toString().startsWith("6222") && r.get("bank_card").toString().endsWith("0123"));
        assertEquals(64, r.get("uid").toString().length());
        assertNull(r.get("secret_note"));
    }

    @Test
    void hmacSignAndRateLimiterAndCacheShouldWorkCorrectly() {
        String secret = "sk_test_secret_12345";
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String nonce = "nonce-001";
        Map<String, String> params = Map.of("region", "华东", "page", "1");

        String sig = HmacSignVerifier.computeSignature(secret, "GET", "records_query", params, ts, nonce);
        assertTrue(HmacSignVerifier.isTimestampValid(ts));
        assertTrue(HmacSignVerifier.verify(secret, "GET", "records_query", params, ts, nonce, sig));
        assertFalse(HmacSignVerifier.verify(secret, "GET", "records_query", Map.of("region", "华南", "page", "1"), ts, nonce, sig));
        assertFalse(HmacSignVerifier.isTimestampValid(String.valueOf(Instant.now().getEpochSecond() - 600)));

        InMemoryGatewayRateLimiter limiter = new InMemoryGatewayRateLimiter();
        assertTrue(limiter.tryAcquireQps("app:1:svc:1", 2));
        assertTrue(limiter.tryAcquireQps("app:1:svc:1", 2));
        assertFalse(limiter.tryAcquireQps("app:1:svc:1", 2));

        assertTrue(limiter.checkAndRecordNonce("ak_1", "n1"));
        assertFalse(limiter.checkAndRecordNonce("ak_1", "n1"));

        InMemoryGatewayResultCache cache = new InMemoryGatewayResultCache();
        String key = cache.buildKey(1L, 1, params);
        cache.put(key, 1L, Map.of("count", 5), 60);
        assertTrue(cache.get(key).isPresent());
        assertEquals(1, cache.invalidateByService(1L));
        assertTrue(cache.get(key).isEmpty());
    }

    @Test
    void openApiGeneratorShouldIncludeSignHeadersAndCodeSnippets() {
        Map<String, Object> svc = Map.of(
                "service_code", "records_query",
                "name", "记录查询API",
                "http_method", "GET",
                "auth_mode", "APP_SIGN",
                "current_version", 2,
                "req_params_json", "[{\"name\":\"region\",\"field\":\"region\",\"op\":\"EQ\",\"dataType\":\"STRING\",\"example\":\"华东\"}]",
                "resp_fields_json", "[\"id\",\"record_no\",\"amount\"]"
        );
        Map<String, Object> doc = docGenerator.generate(svc, "http://127.0.0.1:8080");
        assertEquals("/open-api/records_query", doc.get("endpoint"));
        @SuppressWarnings("unchecked")
        Map<String, String> snippets = (Map<String, String>) doc.get("snippets");
        assertTrue(snippets.get("curl").contains("X-Signature"));
        assertTrue(snippets.get("python").contains("hmac.new"));
        assertTrue(snippets.get("java").contains("X-App-Key"));
    }
}
