package com.datacollect.governance.mcp.tools;

import com.datacollect.datasource.DataSourceService;
import com.datacollect.etl.EtlOperatorMeta;
import com.datacollect.etl.OperatorRegistry;
import com.datacollect.governance.mcp.ToolRegistry;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * P03 探针工具：
 * - etl_list_operators 返回按类别分组的紧凑摘要（避免大 JSON 触发模型落盘二次读取）
 * - datasource_list 返回已登记数据源列表
 */
@Component
public class ProbeGovernanceTools {

    private final ToolRegistry registry;
    private final OperatorRegistry operatorRegistry;
    private final DataSourceService dataSourceService;

    public ProbeGovernanceTools(
            ToolRegistry registry,
            OperatorRegistry operatorRegistry,
            DataSourceService dataSourceService
    ) {
        this.registry = registry;
        this.operatorRegistry = operatorRegistry;
        this.dataSourceService = dataSourceService;
    }

    @PostConstruct
    public void register() {
        registry.registerHandler("etl_list_operators", (ctx, args) -> {
            String filterCat = optStr(args, "category");
            String filterKw = optStr(args, "keyword");
            String filterEngine = optStr(args, "engine");
            String kwLower = filterKw == null ? null : filterKw.toLowerCase(Locale.ROOT);

            List<EtlOperatorMeta.OperatorDef> all = operatorRegistry.listAll();
            Map<String, List<Map<String, Object>>> byCat = new LinkedHashMap<>();
            Map<String, String> catLabels = new LinkedHashMap<>();
            int matchedCount = 0;
            for (EtlOperatorMeta.OperatorDef def : all) {
                if (filterCat != null && !filterCat.equalsIgnoreCase(def.category())
                        && !filterCat.equalsIgnoreCase(def.categoryLabel())) {
                    continue;
                }
                if (filterEngine != null && def.supportedEngines().stream().noneMatch(e -> e.equalsIgnoreCase(filterEngine))) {
                    continue;
                }
                if (kwLower != null) {
                    String haystack = (def.operatorKey() + " " + def.name() + " " + def.category() + " " + def.categoryLabel())
                            .toLowerCase(Locale.ROOT);
                    if (!haystack.contains(kwLower)) continue;
                }
                catLabels.putIfAbsent(def.category(), def.categoryLabel());
                Map<String, Object> brief = new LinkedHashMap<>();
                brief.put("key", def.operatorKey());
                brief.put("name", def.name());
                brief.put("engines", def.supportedEngines());
                byCat.computeIfAbsent(def.category(), k -> new ArrayList<>()).add(brief);
                matchedCount++;
            }
            List<Map<String, Object>> categories = new ArrayList<>();
            for (Map.Entry<String, List<Map<String, Object>>> e : byCat.entrySet()) {
                Map<String, Object> cat = new LinkedHashMap<>();
                cat.put("category", e.getKey());
                cat.put("label", catLabels.get(e.getKey()));
                cat.put("count", e.getValue().size());
                cat.put("operators", e.getValue());
                categories.add(cat);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("totalCount", matchedCount);
            out.put("categoryCount", categories.size());
            out.put("categories", categories);
            return out;
        });

        registry.registerHandler("datasource_list", (ctx, args) -> {
            String category = optStr(args, "category");
            List<?> rows = dataSourceService.list(category);
            List<Map<String, Object>> slim = new ArrayList<>(rows.size());
            for (Object row : rows) {
                if (row instanceof Map<?, ?> m) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    for (String k : List.of("id", "name", "ds_type", "host", "port", "database_name", "status")) {
                        if (m.containsKey(k) && m.get(k) != null) {
                            item.put(k, m.get(k));
                        }
                    }
                    slim.add(item);
                }
            }
            return Map.of("items", slim, "count", slim.size());
        });
    }

    private static String optStr(Map<String, Object> args, String key) {
        if (args == null) return null;
        Object v = args.get(key);
        if (v == null) return null;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : s;
    }
}
