package com.datacollect.ai;

import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.service.engine.ControlledAggregateEngine;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * S3-B4 单元测试：覆盖授权交集、撤权即时生效、跨产品拒绝、小组抑制防反推、复杂模板拒绝与非法字段/函数拦截。
 */
class AiCatalogAssistantTest {

    @Test
    void smallGroupSuppressionHidesSmallBucketAndSuppressesTotal() {
        DataSourceService dsService = mock(DataSourceService.class);
        when(dsService.executeParameterizedQuery(eq(1L), anyString(), anyList(), anyInt()))
                .thenReturn(Map.of("rows", List.of(
                        Map.of("grp_label", "西区", "agg_val", 3L),
                        Map.of("grp_label", "东区", "agg_val", 2L)
                )));

        ControlledAggregateEngine engine = new ControlledAggregateEngine(dsService);

        // Threshold = 2 -> both visible, total = 5.0
        var r2 = engine.execute(new ControlledAggregateEngine.AggregateSpec(
                1L, "weather_stations", "WIZARD", 30,
                "COUNT_DISTINCT", "station_code", "region", "EXCLUDE",
                List.of(), 20, 2
        ));
        assertEquals(2, r2.groups().size());
        assertEquals(0, r2.suppressedGroupCount());
        assertFalse(r2.totalSuppressed());
        assertEquals(5.0, r2.total());

        // Threshold = 3 -> East(2) suppressed AND total suppressed (null) to prevent inference!
        var r3 = engine.execute(new ControlledAggregateEngine.AggregateSpec(
                1L, "weather_stations", "WIZARD", 30,
                "COUNT_DISTINCT", "station_code", "region", "EXCLUDE",
                List.of(), 20, 3
        ));
        assertEquals(1, r3.groups().size());
        assertEquals("西区", r3.groups().get(0).label());
        assertEquals(1, r3.suppressedGroupCount());
        assertTrue(r3.totalSuppressed());
        assertNull(r3.total());
    }

    @Test
    void complexTemplateModeAndInvalidFunctionAreRejected() {
        ControlledAggregateEngine engine = new ControlledAggregateEngine(mock(DataSourceService.class));

        // ES_TEMPLATE / SQL mode rejected (422)
        BusinessException exMode = assertThrows(BusinessException.class, () -> engine.execute(
                new ControlledAggregateEngine.AggregateSpec(
                        1L, "t1", "SQL", 30, "COUNT", "*", "region", "EXCLUDE", List.of(), 10, 1
                )
        ));
        assertEquals(422, exMode.getCode());

        // Unknown agg function rejected (400)
        BusinessException exFn = assertThrows(BusinessException.class, () -> engine.execute(
                new ControlledAggregateEngine.AggregateSpec(
                        1L, "t1", "WIZARD", 30, "EXEC_SQL", "*", "region", "EXCLUDE", List.of(), 10, 1
                )
        ));
        assertEquals(400, exFn.getCode());
    }

    @Test
    void unauthorizedAndCrossProductAndRevokedAccessAreBlockedWithoutNameLeak() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AiCatalogPolicyService policyService = new AiCatalogPolicyService();
        ControlledAggregateEngine engine = new ControlledAggregateEngine(mock(DataSourceService.class));
        AiCatalogService catalogService = new AiCatalogService(jdbc, new ObjectMapper(), policyService, engine);

        // Product B (id=202) not in whitelist -> UnauthorizedProductException with generic message
        var unauthEx = assertThrows(AiCatalogService.UnauthorizedProductException.class, () ->
                catalogService.aggregateProduct(202L, List.of(), "station_count", "region", List.of()));
        assertFalse(unauthEx.getMessage().contains("SecretProductName"));

        // Cross-product -> 400 BusinessException
        BusinessException crossEx = assertThrows(BusinessException.class, () ->
                catalogService.aggregateProduct(201L, List.of(202L), "station_count", "region", List.of()));
        assertEquals(400, crossEx.getCode());

        // Grant then immediately revoke
        policyService.grantProduct(new AiCatalogPolicyService.ProductAiPolicy(
                201L, 10L, 1,
                List.of(new AiCatalogPolicyService.DimensionSpec("region", "region", "地区", "STRING", "EXCLUDE")),
                List.of(new AiCatalogPolicyService.MetricSpec("station_count", "气象站数量", "个", "COUNT_DISTINCT", "station_code", "station_code")),
                List.of(new AiCatalogPolicyService.FilterFieldSpec("region", "region", "地区", "STRING", List.of("EQ"), List.of())),
                20, 2
        ));
        assertTrue(policyService.isAuthorizedInWhitelist(201L));
        assertTrue(policyService.revokeProduct(201L));
        assertFalse(policyService.isAuthorizedInWhitelist(201L));
        assertThrows(AiCatalogService.UnauthorizedProductException.class, () ->
                catalogService.aggregateProduct(201L, List.of(), "station_count", "region", List.of()));
    }
}
