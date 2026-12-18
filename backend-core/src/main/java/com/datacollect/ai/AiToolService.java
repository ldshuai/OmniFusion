package com.datacollect.ai;

import com.datacollect.etl.DagModels.DagDefinition;
import com.datacollect.etl.EtlOperatorMeta.OperatorDef;
import com.datacollect.etl.OperatorRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 受限只读业务工具执行与脱敏投影服务。
 * S0 阶段仅提供 etl.catalog，只读 OperatorRegistry 并按白名单字段投影。
 */
@Service
public class AiToolService {

    private final OperatorRegistry operatorRegistry;
    private final AiProperties properties;
    private final AiInputScreener screener;
    private final OpsDiagnosisService opsDiagnosisService;
    private final AiQualityService qualityService;
    private final AiCatalogService catalogService;
    private final AiEtlDraftService etlDraftService;
    private final ObjectMapper objectMapper;

    public AiToolService(
            OperatorRegistry operatorRegistry,
            AiProperties properties,
            AiInputScreener screener,
            OpsDiagnosisService opsDiagnosisService,
            AiQualityService qualityService,
            AiCatalogService catalogService,
            AiEtlDraftService etlDraftService,
            ObjectMapper objectMapper
    ) {
        this.operatorRegistry = operatorRegistry;
        this.properties = properties;
        this.screener = screener;
        this.opsDiagnosisService = opsDiagnosisService;
        this.qualityService = qualityService;
        this.catalogService = catalogService;
        this.etlDraftService = etlDraftService;
        this.objectMapper = objectMapper;
    }

    public Map<String, Object> executeTool(String toolName, Map<String, Object> params) {
        Map<String, Object> result = switch (toolName) {
            case "etl.catalog" -> executeEtlCatalog(params);
            case "ops.failureSummary" -> executeOpsFailureSummary(params);
            case "ops.instance" -> executeOpsInstance(params);
            case "quality.compare" -> executeQualityCompare(params);
            case "quality.suggest" -> executeQualitySuggest(params);
            case "catalog.search" -> executeCatalogSearch(params);
            case "catalog.aggregate" -> executeCatalogAggregate(params);
            case "etl.propose" -> executeEtlPropose(params);
            default -> throw new IllegalArgumentException("Unsupported tool: " + toolName);
        };
        AiInputScreener.ScreeningResult screen = screener.screenStructuredValue(result);
        if (!screen.allowed()) {
            throw new IllegalStateException("TOOL_OUTPUT_BLOCKED:" + screen.reasonCode());
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> executeEtlPropose(Map<String, Object> params) {
        long baseRevision = parseOptionalLong(params != null ? params.get("baseRevision") : null) != null
                ? parseOptionalLong(params.get("baseRevision")) : 0L;
        String contextRef = params != null && params.get("contextRef") != null ? String.valueOf(params.get("contextRef")) : "";
        String question = params != null && params.get("question") != null ? String.valueOf(params.get("question")) : "";
        DagDefinition dag = params != null && params.get("dag") != null
                ? objectMapper.convertValue(params.get("dag"), DagDefinition.class) : null;
        Map<String, Object> bindings = params != null && params.get("bindings") instanceof Map<?, ?> bm
                ? (Map<String, Object>) bm : Map.of();
        List<Map<String, Object>> ops = params != null && params.get("operations") instanceof List<?> ol
                ? (List<Map<String, Object>>) ol : null;
        return etlDraftService.propose(baseRevision, contextRef, dag, question, bindings, ops);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> executeCatalogSearch(Map<String, Object> params) {
        String keyword = params != null && params.get("keyword") != null ? String.valueOf(params.get("keyword")) : "";
        List<String> tags = params != null && params.get("tags") instanceof List<?> l
                ? l.stream().map(String::valueOf).toList() : List.of();
        int page = parseOptionalInt(params != null ? params.get("page") : null, 1);
        int size = parseOptionalInt(params != null ? params.get("size") : null, 20);
        return catalogService.searchProducts(keyword, tags, page, size);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> executeCatalogAggregate(Map<String, Object> params) {
        Long productId = parseOptionalLong(params != null ? params.get("productId") : null);
        List<Long> extraIds = params != null && params.get("extraProductIds") instanceof List<?> l
                ? l.stream().map(AiToolService::parseOptionalLong).filter(java.util.Objects::nonNull).toList() : List.of();
        String metric = params != null && params.get("metric") != null ? String.valueOf(params.get("metric")) : "";
        String groupBy = params != null && params.get("groupBy") != null ? String.valueOf(params.get("groupBy")) : "";
        List<Map<String, Object>> filters = params != null && params.get("filters") instanceof List<?> fl
                ? (List<Map<String, Object>>) fl : List.of();
        return catalogService.aggregateProduct(productId, extraIds, metric, groupBy, filters);
    }

    private Map<String, Object> executeQualityCompare(Map<String, Object> params) {
        Long reportId = parseOptionalLong(params != null ? params.get("reportId") : null);
        Long baselineId = parseOptionalLong(params != null ? params.get("baselineReportId") : null);
        return qualityService.compareReport(reportId, baselineId);
    }

    private Map<String, Object> executeQualitySuggest(Map<String, Object> params) {
        String profileRef = params != null && params.get("profileRef") != null ? String.valueOf(params.get("profileRef")) : null;
        String fieldRef = params != null && params.get("fieldRef") != null ? String.valueOf(params.get("fieldRef")) : null;
        String sessionToken = params != null && params.get("_sessionToken") != null ? String.valueOf(params.get("_sessionToken")) : null;
        return qualityService.suggestRules(sessionToken, profileRef, fieldRef);
    }

    private Map<String, Object> executeOpsFailureSummary(Map<String, Object> params) {
        String from = params != null && params.get("from") != null ? String.valueOf(params.get("from")) : null;
        String to = params != null && params.get("to") != null ? String.valueOf(params.get("to")) : null;
        String taskType = params != null && params.get("taskType") != null ? String.valueOf(params.get("taskType")) : null;
        Long taskId = parseOptionalLong(params != null ? params.get("taskId") : null);
        int page = parseOptionalInt(params != null ? params.get("page") : null, 1);
        int size = parseOptionalInt(params != null ? params.get("size") : null, 20);
        return opsDiagnosisService.failureSummary(from, to, taskType, taskId, page, size);
    }

    private Map<String, Object> executeOpsInstance(Map<String, Object> params) {
        Long instanceId = parseOptionalLong(params != null ? params.get("instanceId") : null);
        return opsDiagnosisService.diagnoseInstance(instanceId);
    }

    private static Long parseOptionalLong(Object val) {
        if (val == null) return null;
        if (val instanceof Number n) return n.longValue();
        String s = String.valueOf(val).trim();
        return s.isEmpty() ? null : Long.parseLong(s);
    }

    private static int parseOptionalInt(Object val, int defaultVal) {
        if (val == null) return defaultVal;
        if (val instanceof Number n) return n.intValue();
        String s = String.valueOf(val).trim();
        return s.isEmpty() ? defaultVal : Integer.parseInt(s);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> executeEtlCatalog(Map<String, Object> params) {
        String categoryFilter = null;
        if (params != null && params.get("category") instanceof String rawCat && !rawCat.isBlank()) {
            categoryFilter = rawCat.trim().toUpperCase();
        }

        Set<String> allowedKeys = properties.allowedOperatorSet();
        List<Map<String, Object>> projectedOperators = new ArrayList<>();

        for (OperatorDef op : operatorRegistry.listAll()) {
            if (categoryFilter != null && !categoryFilter.equalsIgnoreCase(op.category())) {
                continue;
            }
            if (!allowedKeys.contains(op.operatorKey())) {
                continue;
            }
            Map<String, Object> projected = new LinkedHashMap<>();
            projected.put("operatorKey", op.operatorKey());
            projected.put("name", op.name());
            projected.put("category", op.category());
            projected.put("categoryLabel", op.categoryLabel());
            projected.put("supportedEngines", op.supportedEngines());
            projected.put("supportsPreview", op.supportsPreview());
            projectedOperators.add(projected);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tool", "etl.catalog");
        result.put("total", projectedOperators.size());
        result.put("operators", projectedOperators);

        AiInputScreener.ScreeningResult screen = screener.screenStructuredValue(result);
        if (!screen.allowed()) {
            throw new IllegalStateException("TOOL_OUTPUT_BLOCKED:" + screen.reasonCode());
        }
        return result;
    }
}
