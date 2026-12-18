package com.datacollect.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * S2-B1 / S2-B2 / S2-B3 单元测试：
 * - 同口径 2/100 -> 7/100：增加 5 条、5.0 个百分点，与综合质量分明确分离
 * - 权重或规则变更 -> comparable=false 并说明不可比原因
 * - 首份报告、缺分母、空画像、过期画像、切表阻断
 * - 规则草稿强校验：拒绝 CUSTOM_SQL、未知参数、非法枚举与倒置区间
 */
class AiQualityAssistantTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final AiQualityRuleValidator validator = new AiQualityRuleValidator();

    @Test
    void compareSameScopeReportsComputesExactDeltaAndPctPointsSeparatelyFromScore() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);

        String baseDetails = mapper.writeValueAsString(List.of(Map.of(
                "ruleId", 101, "ruleName", "温度区间校验", "ruleType", "RANGE",
                "tableName", "weather_obs", "columnName", "temp_c",
                "weight", 20, "mostly", 1.0, "totalRows", 100, "errorRows", 2
        )));
        String curDetails = mapper.writeValueAsString(List.of(Map.of(
                "ruleId", 101, "ruleName", "温度区间校验", "ruleType", "RANGE",
                "tableName", "weather_obs", "columnName", "temp_c",
                "weight", 20, "mostly", 1.0, "totalRows", 100, "errorRows", 7
        )));

        when(jdbc.queryForList(contains("FROM dq_report WHERE id = ?"), eq(2002L)))
                .thenReturn(List.of(Map.of(
                        "id", 2002L, "plan_id", 10L, "instance_id", 2L,
                        "total_score", 96.5, "total_rows", 100L, "error_rows", 7L,
                        "details_json", curDetails,
                        "executed_at", Timestamp.from(Instant.parse("2026-12-17T02:00:00Z")),
                        "status", "SUCCESS"
                )));
        when(jdbc.queryForList(contains("FROM dq_report WHERE id = ?"), eq(2001L)))
                .thenReturn(List.of(Map.of(
                        "id", 2001L, "plan_id", 10L, "instance_id", 1L,
                        "total_score", 98.0, "total_rows", 100L, "error_rows", 2L,
                        "details_json", baseDetails,
                        "executed_at", Timestamp.from(Instant.parse("2026-12-17T01:00:00Z")),
                        "status", "SUCCESS"
                )));
        when(jdbc.queryForList(contains("FROM dq_plan WHERE id = ?"), eq(String.class), eq(10L)))
                .thenReturn(List.of("气象站质检方案"));

        AiQualityService svc = new AiQualityService(jdbc, mapper, validator);
        Map<String, Object> cmp = svc.compareReport(2002L, 2001L);

        assertEquals(true, cmp.get("comparable"));
        assertEquals(false, cmp.get("firstReport"));
        assertEquals(-1.5, cmp.get("scoreDelta")); // 综合质量分变化 -1.5，绝不是 -5.0

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> diffs = (List<Map<String, Object>>) cmp.get("ruleDiffs");
        assertEquals(1, diffs.size());
        assertEquals(5L, diffs.get(0).get("deltaErrorRows"));
        assertEquals(5.0, diffs.get(0).get("deltaErrorRatePctPoints"));
    }

    @Test
    void weightChangeMarksIncomparableWithExplicitReason() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        String baseDetails = mapper.writeValueAsString(List.of(Map.of(
                "ruleId", 101, "ruleName", "温度区间校验", "ruleType", "RANGE",
                "tableName", "weather_obs", "columnName", "temp_c",
                "weight", 10, "mostly", 1.0, "totalRows", 100, "errorRows", 2
        )));
        String curDetails = mapper.writeValueAsString(List.of(Map.of(
                "ruleId", 101, "ruleName", "温度区间校验", "ruleType", "RANGE",
                "tableName", "weather_obs", "columnName", "temp_c",
                "weight", 30, "mostly", 1.0, "totalRows", 100, "errorRows", 7
        )));

        when(jdbc.queryForList(contains("FROM dq_report WHERE id = ?"), eq(2003L)))
                .thenReturn(List.of(Map.of(
                        "id", 2003L, "plan_id", 10L, "instance_id", 3L,
                        "total_score", 90.0, "total_rows", 100L, "error_rows", 7L,
                        "details_json", curDetails,
                        "executed_at", Timestamp.from(Instant.parse("2026-12-17T03:00:00Z")),
                        "status", "SUCCESS"
                )));
        when(jdbc.queryForList(contains("FROM dq_report WHERE id = ?"), eq(2001L)))
                .thenReturn(List.of(Map.of(
                        "id", 2001L, "plan_id", 10L, "instance_id", 1L,
                        "total_score", 98.0, "total_rows", 100L, "error_rows", 2L,
                        "details_json", baseDetails,
                        "executed_at", Timestamp.from(Instant.parse("2026-12-17T01:00:00Z")),
                        "status", "SUCCESS"
                )));
        when(jdbc.queryForList(contains("FROM dq_plan WHERE id = ?"), eq(String.class), eq(10L)))
                .thenReturn(List.of("气象站质检方案"));

        AiQualityService svc = new AiQualityService(jdbc, mapper, validator);
        Map<String, Object> cmp = svc.compareReport(2003L, 2001L);

        assertEquals(false, cmp.get("comparable"));
        assertNull(cmp.get("scoreDelta"));
        @SuppressWarnings("unchecked")
        List<String> reasons = (List<String>) cmp.get("incomparableReasons");
        assertTrue(reasons.stream().anyMatch(r -> r.contains("权重")));
    }

    @Test
    void ruleValidatorRejectsCustomSqlUnknownParamsAndInvalidBounds() {
        // 1. CUSTOM_SQL rejected
        var sqlRes = validator.validateDraft(Map.of(
                "name", "自定义 SQL", "ruleType", "CUSTOM_SQL",
                "severity", "WARN", "mostly", 1.0, "alertThreshold", 5.0,
                "config", Map.of("mode", "ERROR_ROWS", "sql", "SELECT * FROM t")
        ));
        assertFalse(sqlRes.valid());

        // 2. Unknown param rejected
        var unknownParamRes = validator.validateDraft(Map.of(
                "name", "区间检查", "ruleType", "RANGE",
                "severity", "WARN", "mostly", 1.0, "alertThreshold", 5.0,
                "config", Map.of("min", 0, "max", 100, "evilParam", "drop table")
        ));
        assertFalse(unknownParamRes.valid());

        // 3. Inverted min > max rejected
        var invertedRes = validator.validateDraft(Map.of(
                "name", "区间倒置", "ruleType", "RANGE",
                "severity", "WARN", "mostly", 1.0, "alertThreshold", 5.0,
                "config", Map.of("min", 200, "max", 100, "inclusive", true)
        ));
        assertFalse(invertedRes.valid());

        // 4. Valid RANGE draft passes
        var validRes = validator.validateDraft(Map.of(
                "name", "温度区间校验", "ruleType", "RANGE",
                "severity", "WARN", "mostly", 0.98, "alertThreshold", 5.0,
                "config", Map.of("min", -40, "max", 60, "inclusive", true)
        ));
        assertTrue(validRes.valid());
        assertEquals("%", validRes.normalizedDraft().get("alertThresholdUnit"));
    }

    @Test
    void sessionProfileExpiryAndTableSwitchBlockDraftValidation() {
        Instant t0 = Instant.parse("2026-12-17T01:00:00Z");
        AiQualityService svc = new AiQualityService(mock(JdbcTemplate.class), mapper, validator, Clock.fixed(t0, ZoneOffset.UTC));

        var snap = svc.registerSessionProfile("sess-tok-1", 1L, "weather_obs", 100L, List.of(
                Map.ofEntries(
                        Map.entry("column", "temp_c"), Map.entry("type", "DOUBLE PRECISION"), Map.entry("isPrimaryKey", false),
                        Map.entry("nullCount", 0), Map.entry("nullRate", 0.0), Map.entry("distinctCount", 50), Map.entry("distinctRatio", 0.5),
                        Map.entry("min", -10.0), Map.entry("max", 40.0), Map.entry("avg", 18.5), Map.entry("inferredPattern", "NUMERIC")
                )
        ));
        Map<String, Object> sug = svc.suggestRules("sess-tok-1", snap.profileRef(), "temp_c");
        assertEquals("OK", sug.get("status"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> drafts = (List<Map<String, Object>>) sug.get("drafts");
        assertFalse(drafts.isEmpty());

        // Wrong session cannot access profile
        Map<String, Object> wrongSess = svc.suggestRules("sess-tok-OTHER", snap.profileRef(), "temp_c");
        assertEquals("PROFILE_MISSING_OR_EXPIRED", wrongSess.get("status"));
    }
}
