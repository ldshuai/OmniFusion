package com.datacollect.ai;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * S3-B1 / S3-B2 / S3-B4 助手产品授权白名单与单产品指标字典管理器。
 * - 默认拒绝未显式授权的数据产品
 * - 每次检索、详情、统计和会话恢复都实时校验最新授权状态
 * - 撤权立即生效，不保留过期授权缓存
 */
@Service
public class AiCatalogPolicyService {

    public record DimensionSpec(
            String key,
            String column,
            String label,
            String dataType,
            String nullPolicy   // EXCLUDE | INCLUDE_AS_UNKNOWN
    ) {}

    public record MetricSpec(
            String key,
            String label,
            String unit,
            String aggFn,       // COUNT | COUNT_DISTINCT | SUM | AVG | MIN | MAX
            String column,
            String dedupKey
    ) {}

    public record FilterFieldSpec(
            String key,
            String column,
            String label,
            String dataType,
            List<String> allowedOps,
            List<String> allowedValues
    ) {}

    public record ProductAiPolicy(
            long productId,
            long serviceId,
            int serviceVersion,
            List<DimensionSpec> dimensions,
            List<MetricSpec> metrics,
            List<FilterFieldSpec> filterableFields,
            int maxGroups,
            int minGroupThreshold
    ) {
        public MetricSpec findMetric(String key) {
            if (key == null || key.isBlank() || metrics == null) return null;
            for (MetricSpec m : metrics) {
                if (m.key().equalsIgnoreCase(key.trim())) return m;
            }
            return null;
        }

        public DimensionSpec findDimension(String key) {
            if (key == null || key.isBlank() || dimensions == null) return null;
            for (DimensionSpec d : dimensions) {
                if (d.key().equalsIgnoreCase(key.trim())) return d;
            }
            return null;
        }

        public FilterFieldSpec findFilterField(String key) {
            if (key == null || key.isBlank() || filterableFields == null) return null;
            for (FilterFieldSpec f : filterableFields) {
                if (f.key().equalsIgnoreCase(key.trim())) return f;
            }
            return null;
        }
    }

    private final ConcurrentHashMap<Long, ProductAiPolicy> policies = new ConcurrentHashMap<>();

    public void grantProduct(ProductAiPolicy policy) {
        if (policy == null || policy.productId() <= 0 || policy.serviceId() <= 0) {
            throw new IllegalArgumentException("无效的产品授权策略");
        }
        policies.put(policy.productId(), policy);
    }

    public boolean revokeProduct(long productId) {
        return policies.remove(productId) != null;
    }

    public ProductAiPolicy getPolicy(long productId) {
        return policies.get(productId);
    }

    public boolean isAuthorizedInWhitelist(long productId) {
        return policies.containsKey(productId);
    }

    public Set<Long> authorizedProductIds() {
        return Set.copyOf(policies.keySet());
    }

    public Map<String, Object> describePolicyPublicMeta(ProductAiPolicy policy) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("serviceVersion", policy.serviceVersion());
        m.put("maxGroups", policy.maxGroups());
        m.put("minGroupThreshold", policy.minGroupThreshold());

        List<Map<String, Object>> dims = new ArrayList<>();
        for (DimensionSpec d : policy.dimensions()) {
            dims.add(Map.of(
                    "key", d.key(),
                    "label", d.label(),
                    "dataType", d.dataType(),
                    "nullPolicy", d.nullPolicy()
            ));
        }
        List<Map<String, Object>> mets = new ArrayList<>();
        for (MetricSpec ms : policy.metrics()) {
            mets.add(Map.of(
                    "key", ms.key(),
                    "label", ms.label(),
                    "unit", ms.unit(),
                    "aggFn", ms.aggFn(),
                    "dedupKey", ms.dedupKey() == null ? "" : ms.dedupKey()
            ));
        }
        List<Map<String, Object>> filters = new ArrayList<>();
        for (FilterFieldSpec fs : policy.filterableFields()) {
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("key", fs.key());
            fm.put("label", fs.label());
            fm.put("dataType", fs.dataType());
            fm.put("allowedOps", fs.allowedOps());
            if (fs.allowedValues() != null && !fs.allowedValues().isEmpty()) {
                fm.put("allowedValues", fs.allowedValues());
            }
            filters.add(fm);
        }
        m.put("dimensions", dims);
        m.put("metrics", mets);
        m.put("filterableFields", filters);
        return m;
    }
}
