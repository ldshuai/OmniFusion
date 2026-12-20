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
            List<EtlOperatorMeta.OperatorDef> all = operatorRegistry.listAll();
            Map<String, List<Map<String, Object>>> byCat = new LinkedHashMap<>();
            Map<String, String> catLabels = new LinkedHashMap<>();
            for (EtlOperatorMeta.OperatorDef def : all) {
                catLabels.putIfAbsent(def.category(), def.categoryLabel());
                Map<String, Object> brief = new LinkedHashMap<>();
                brief.put("key", def.operatorKey());
                brief.put("name", def.name());
                brief.put("engines", def.supportedEngines());
                byCat.computeIfAbsent(def.category(), k -> new ArrayList<>()).add(brief);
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
            out.put("totalCount", all.size());
            out.put("categoryCount", categories.size());
            out.put("categories", categories);
            return out;
        });

        registry.registerHandler("datasource_list", (ctx, args) -> {
            String category = args.get("category") == null ? null : String.valueOf(args.get("category"));
            List<?> rows = dataSourceService.list(category);
            return Map.of("items", rows, "count", rows.size());
        });
    }
}
