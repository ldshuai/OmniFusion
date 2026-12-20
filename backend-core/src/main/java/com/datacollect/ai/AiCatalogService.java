package com.datacollect.ai;

import com.datacollect.common.BusinessException;
import com.datacollect.service.engine.ControlledAggregateEngine;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * S3 授权找数与单产品受控问数服务。
 * - catalog.search(keyword, tags, page, size): 计数与分页前取“已发布 ∩ 助手白名单 ∩ 有效已发布服务”交集
 * - catalog.aggregate(productRef, metric, groupBy, filters): 每次重验授权、拒绝跨产品、执行服务端受控聚合与小组抑制
 */
@Service
public class AiCatalogService {

    private static final ZoneId DISPLAY_ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DISPLAY_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int MAX_PAGE_SIZE = 50;

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final AiCatalogPolicyService policyService;
    private final ControlledAggregateEngine aggregateEngine;

    public AiCatalogService(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            AiCatalogPolicyService policyService,
            ControlledAggregateEngine aggregateEngine
    ) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.policyService = policyService;
        this.aggregateEngine = aggregateEngine;
    }

    /**
     * 实时判断产品是否同时满足：已发布 + 助手白名单 + 绑定有效已发布服务。
     */
    public boolean isProductCurrentlyAccessible(long productId) {
        AiCatalogPolicyService.ProductAiPolicy policy = policyService.getPolicy(productId);
        if (policy == null) {
            return false;
        }
        Map<String, Object> prod = loadPublishedProduct(productId);
        if (prod == null) {
            return false;
        }
        return loadActiveBoundService(prod, policy.serviceId()) != null;
    }

    /**
     * S3-B1: 授权产品检索（在计数和分页前取交集，绝不泄露未授权或未发布产品名称）。
     */
    public Map<String, Object> searchProducts(String keyword, List<String> tags, int pageRaw, int sizeRaw) {
        int page = Math.max(1, pageRaw);
        int size = Math.min(MAX_PAGE_SIZE, Math.max(1, sizeRaw));
        String kw = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);

        Set<Long> whitelistedIds = policyService.authorizedProductIds();
        List<Map<String, Object>> eligible = new ArrayList<>();

        for (Long pid : whitelistedIds) {
            AiCatalogPolicyService.ProductAiPolicy policy = policyService.getPolicy(pid);
            if (policy == null) continue;
            Map<String, Object> prod = loadPublishedProduct(pid);
            if (prod == null) continue;
            Map<String, Object> svc = loadActiveBoundService(prod, policy.serviceId());
            if (svc == null) continue;

            String name = String.valueOf(prod.getOrDefault("name", ""));
            String code = String.valueOf(prod.getOrDefault("product_code", ""));
            String desc = String.valueOf(prod.getOrDefault("description", ""));
            if (!kw.isEmpty()) {
                boolean match = name.toLowerCase(Locale.ROOT).contains(kw)
                        || code.toLowerCase(Locale.ROOT).contains(kw)
                        || desc.toLowerCase(Locale.ROOT).contains(kw);
                if (!match) continue;
            }
            if (tags != null && !tags.isEmpty()) {
                String tagJson = String.valueOf(prod.getOrDefault("tag_ids", "[]")).toLowerCase(Locale.ROOT);
                boolean tagMatch = tags.stream().anyMatch(t -> t != null && !t.isBlank() && tagJson.contains(t.trim().toLowerCase(Locale.ROOT)));
                if (!tagMatch) continue;
            }

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("productRef", "product:" + pid);
            item.put("productId", pid);
            item.put("productCode", code);
            item.put("name", name);
            item.put("description", desc);
            item.putAll(policyService.describePolicyPublicMeta(policy));
            eligible.add(item);
        }

        eligible.sort((a, b) -> Long.compare(((Number) a.get("productId")).longValue(), ((Number) b.get("productId")).longValue()));
        int total = eligible.size();
        int fromIdx = Math.min((page - 1) * size, total);
        int toIdx = Math.min(fromIdx + size, total);
        List<Map<String, Object>> pageItems = eligible.subList(fromIdx, toIdx);

        List<Map<String, Object>> sources = new ArrayList<>();
        for (Map<String, Object> item : pageItems) {
            sources.add(Map.of(
                    "kind", "data_product",
                    "productId", item.get("productId"),
                    "productCode", item.get("productCode"),
                    "label", String.format("数据产品：%s (#%s)", item.get("name"), item.get("productId"))
            ));
        }

        List<String> warnings = new ArrayList<>();
        if (total == 0) {
            warnings.add("当前授权范围内未检索到匹配的数据产品（仅展示已发布且已对助手授权的产品）。");
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tool", "catalog.search");
        out.put("total", total);
        out.put("page", page);
        out.put("size", size);
        out.put("items", pageItems);
        out.put("facts", List.of(String.format("共检索到 %d 个已发布且已授权的数据产品。", total)));
        out.put("sources", sources);
        out.put("warnings", warnings);
        return out;
    }

    /**
     * S3-B2 / S3-B3 / S3-B4: 单产品受控统计与图表数据生成。
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> aggregateProduct(
            Long productId,
            List<Long> extraProductIds,
            String metricKey,
            String groupByKey,
            List<Map<String, Object>> rawFilters
    ) {
        if (extraProductIds != null && !extraProductIds.isEmpty()) {
            throw new BusinessException(400, "首期仅支持单产品统计，不支持跨产品关联查询");
        }
        if (productId == null || productId <= 0) {
            throw new BusinessException(400, "缺少有效的数据产品引用");
        }

        // 1. 每次统计都重新鉴权，未授权或未发布统一返回无名称泄露的安全拒绝
        AiCatalogPolicyService.ProductAiPolicy policy = policyService.getPolicy(productId);
        if (policy == null) {
            throw new UnauthorizedProductException("无权访问该数据产品或产品未授权给 AI 助手");
        }
        Map<String, Object> prod = loadPublishedProduct(productId);
        if (prod == null) {
            throw new UnauthorizedProductException("无权访问该数据产品或产品已下架/未发布");
        }
        Map<String, Object> svc = loadActiveBoundService(prod, policy.serviceId());
        if (svc == null) {
            throw new UnauthorizedProductException("该产品绑定的数据服务不可用或未发布");
        }

        String prodName = String.valueOf(prod.getOrDefault("name", ""));
        String prodCode = String.valueOf(prod.getOrDefault("product_code", ""));

        // 2. 指标校验与歧义提示
        if (policy.metrics() == null || policy.metrics().isEmpty()) {
            throw new BusinessException(422, "该产品未配置可统计指标，无法执行聚合查询");
        }
        AiCatalogPolicyService.MetricSpec metric;
        if (metricKey == null || metricKey.isBlank()) {
            if (policy.metrics().size() == 1) {
                metric = policy.metrics().get(0);
            } else {
                Map<String, Object> ambig = new LinkedHashMap<>();
                ambig.put("tool", "catalog.aggregate");
                ambig.put("status", "METRIC_AMBIGUOUS");
                ambig.put("productId", productId);
                ambig.put("productName", prodName);
                ambig.put("candidateMetrics", policyService.describePolicyPublicMeta(policy).get("metrics"));
                ambig.put("facts", List.of("该产品包含多个可选指标，请先明确要统计的指标。"));
                ambig.put("warnings", List.of("请在候选指标中选择一项后再发起统计。"));
                ambig.put("sources", List.of(Map.of("kind", "data_product", "productId", productId, "productCode", prodCode, "label", "数据产品：" + prodName)));
                return ambig;
            }
        } else {
            metric = policy.findMetric(metricKey);
            if (metric == null) {
                throw new BusinessException(400, "未授权或不存在的指标: " + metricKey);
            }
        }

        // 3. 分组维度校验
        AiCatalogPolicyService.DimensionSpec dim = null;
        if (groupByKey != null && !groupByKey.isBlank()) {
            dim = policy.findDimension(groupByKey);
            if (dim == null) {
                throw new BusinessException(400, "未授权或不支持的分组维度: " + groupByKey);
            }
        }

        // 4. 过滤字段与操作符校验
        List<ControlledAggregateEngine.FilterClause> clauses = new ArrayList<>();
        List<Map<String, Object>> appliedFilters = new ArrayList<>();
        if (rawFilters != null) {
            for (Map<String, Object> f : rawFilters) {
                if (f == null) continue;
                String fieldKey = f.get("field") != null ? String.valueOf(f.get("field")).trim() : "";
                String op = f.get("op") != null ? String.valueOf(f.get("op")).trim().toUpperCase(Locale.ROOT) : "EQ";
                Object val = f.get("value");
                AiCatalogPolicyService.FilterFieldSpec spec = policy.findFilterField(fieldKey);
                if (spec == null) {
                    throw new BusinessException(400, "未授权的筛选字段: " + fieldKey);
                }
                if (spec.allowedOps() != null && !spec.allowedOps().isEmpty() && !spec.allowedOps().contains(op)) {
                    throw new BusinessException(400, "字段 " + fieldKey + " 不支持操作符: " + op);
                }
                if (spec.allowedValues() != null && !spec.allowedValues().isEmpty()) {
                    if (val instanceof List<?> vals) {
                        for (Object v : vals) {
                            if (!spec.allowedValues().contains(String.valueOf(v))) {
                                throw new BusinessException(400, "字段 " + fieldKey + " 存在不允许的枚举值");
                            }
                        }
                    } else if (!spec.allowedValues().contains(String.valueOf(val))) {
                        throw new BusinessException(400, "字段 " + fieldKey + " 存在不允许的枚举值");
                    }
                }
                clauses.add(new ControlledAggregateEngine.FilterClause(spec.column(), op, val));
                appliedFilters.add(Map.of("field", spec.key(), "label", spec.label(), "op", op, "value", val == null ? "" : val));
            }
        }

        Long dsId = ((Number) svc.get("datasource_id")).longValue();
        String tableName = String.valueOf(svc.get("table_name"));
        String apiMode = String.valueOf(svc.getOrDefault("api_mode", "WIZARD"));
        int timeoutSec = svc.get("timeout_sec") instanceof Number n ? n.intValue() : 30;

        ControlledAggregateEngine.AggregateResult agg = aggregateEngine.execute(new ControlledAggregateEngine.AggregateSpec(
                dsId,
                tableName,
                apiMode,
                timeoutSec,
                metric.aggFn(),
                metric.column(),
                dim != null ? dim.column() : null,
                dim != null ? dim.nullPolicy() : "EXCLUDE",
                clauses,
                policy.maxGroups(),
                policy.minGroupThreshold()
        ));

        List<Map<String, Object>> groupRows = new ArrayList<>();
        List<String> categories = new ArrayList<>();
        List<Double> values = new ArrayList<>();
        for (ControlledAggregateEngine.GroupBucket b : agg.groups()) {
            groupRows.add(Map.of("label", b.label(), "value", b.value()));
            categories.add(b.label());
            values.add(b.value());
        }

        List<String> warnings = new ArrayList<>();
        if (agg.suppressedGroupCount() > 0) {
            warnings.add(String.format("有 %d 个分组数值小于最小展示阈值(%d)已受抑制隐藏，为防止通过总计反推隐藏分组，已隐藏总计。",
                    agg.suppressedGroupCount(), policy.minGroupThreshold()));
        }
        if (agg.truncated()) {
            warnings.add(String.format("结果共 %d 个分组，超过上限 %d，已按数值降序截断展示前 %d 组。",
                    agg.totalGroupsBeforeTruncation(), policy.maxGroups(), policy.maxGroups()));
        }
        if (groupRows.isEmpty()) {
            warnings.add("当前筛选与抑制条件下无满足展示条件的分组结果。");
        }

        String nullPolicyText = dim == null ? "全局汇总"
                : ("EXCLUDE".equalsIgnoreCase(dim.nullPolicy()) ? "已排除空值分组" : "空值归类为未知");
        String statTime = DISPLAY_FMT.format(Instant.now().atZone(DISPLAY_ZONE)) + " +08:00";

        List<String> facts = new ArrayList<>();
        facts.add(String.format("产品「%s」(#%d)，指标：%s（%s，去重键：%s，单位：%s），分组：%s（%s）。",
                prodName, productId, metric.label(), metric.aggFn(),
                metric.dedupKey() == null || metric.dedupKey().isBlank() ? "无" : metric.dedupKey(),
                metric.unit(),
                dim != null ? dim.label() : "全量",
                nullPolicyText));
        if (!agg.totalSuppressed() && agg.total() != null) {
            facts.add(String.format("可见分组共 %d 组，合计 %.2f %s。", groupRows.size(), agg.total(), metric.unit()));
        } else {
            facts.add(String.format("可见分组共 %d 组（总计因小组抑制或截断已隐藏）。", groupRows.size()));
        }

        Map<String, Object> chart = new LinkedHashMap<>();
        chart.put("type", "bar");
        chart.put("title", prodName + " · " + metric.label());
        chart.put("xAxisLabel", dim != null ? dim.label() : "汇总");
        chart.put("yAxisLabel", metric.label() + " (" + metric.unit() + ")");
        chart.put("unit", metric.unit());
        chart.put("categories", categories);
        chart.put("values", values);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tool", "catalog.aggregate");
        out.put("status", "OK");
        out.put("catalogProductId", productId);
        out.put("productId", productId);
        out.put("productCode", prodCode);
        out.put("productName", prodName);
        out.put("serviceId", policy.serviceId());
        out.put("serviceVersion", policy.serviceVersion());
        out.put("metricKey", metric.key());
        out.put("metricLabel", metric.label());
        out.put("aggFn", metric.aggFn());
        out.put("dedupKey", metric.dedupKey());
        out.put("unit", metric.unit());
        out.put("groupByKey", dim != null ? dim.key() : "");
        out.put("groupByLabel", dim != null ? dim.label() : "全量");
        out.put("nullPolicy", dim != null ? dim.nullPolicy() : "EXCLUDE");
        out.put("nullPolicyText", nullPolicyText);
        out.put("filtersApplied", appliedFilters);
        out.put("minGroupThreshold", policy.minGroupThreshold());
        out.put("maxGroups", policy.maxGroups());
        out.put("suppressedGroupCount", agg.suppressedGroupCount());
        out.put("totalSuppressed", agg.totalSuppressed());
        out.put("total", agg.total());
        out.put("truncated", agg.truncated());
        out.put("statTime", statTime);
        out.put("groups", groupRows);
        out.put("chart", chart);
        out.put("facts", facts);
        out.put("sources", List.of(Map.of(
                "kind", "data_product",
                "productId", productId,
                "productCode", prodCode,
                "label", String.format("数据门户产品：%s (#%d)", prodName, productId)
        )));
        out.put("warnings", warnings);
        return out;
    }

    private Map<String, Object> loadPublishedProduct(long productId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, product_code, name, description, service_ids, tag_ids, published, status "
                        + "FROM data_product WHERE id = ? AND published = true AND UPPER(status) = 'PUBLISHED'",
                productId
        );
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<String, Object> loadActiveBoundService(Map<String, Object> prod, long serviceId) {
        if (!productContainsService(prod.get("service_ids"), serviceId)) {
            return null;
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT a.id, a.service_code, a.name, a.api_mode, a.status, a.enabled, a.timeout_sec, a.current_version, "
                        + "r.datasource_id, r.table_name "
                        + "FROM data_service_api a JOIN data_resource r ON a.resource_id = r.id "
                        + "WHERE a.id = ? AND a.enabled = true AND UPPER(a.status) = 'PUBLISHED'",
                serviceId
        );
        return rows.isEmpty() ? null : rows.get(0);
    }

    private boolean productContainsService(Object serviceIdsObj, long targetServiceId) {
        if (serviceIdsObj == null) return false;
        try {
            JsonNode node = objectMapper.readTree(serviceIdsObj.toString());
            if (!node.isArray()) return false;
            for (JsonNode item : node) {
                if (item.asLong(-1L) == targetServiceId) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    public static class UnauthorizedProductException extends BusinessException {
        public UnauthorizedProductException(String message) {
            super(403, message);
        }
    }
}
