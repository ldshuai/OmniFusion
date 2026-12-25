package com.datacollect.governance.mcp.tools;

import com.datacollect.ai.interaction.DraftService;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.datasource.FileResourceService;
import com.datacollect.governance.mcp.ToolRegistry;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * P07：数据源与非结构化文件管理 MCP 工具适配（M022-M039）。
 * 注：datasource_list 已在 ProbeGovernanceTools 中注册；此处补齐其余只读与受控操作。
 */
@Component
public class SourceAndFileTools {

    private final ToolRegistry registry;
    private final DataSourceService dataSourceService;
    private final FileResourceService fileResourceService;
    private final DraftService draftService;

    public SourceAndFileTools(
            ToolRegistry registry,
            DataSourceService dataSourceService,
            FileResourceService fileResourceService,
            DraftService draftService
    ) {
        this.registry = registry;
        this.dataSourceService = dataSourceService;
        this.fileResourceService = fileResourceService;
        this.draftService = draftService;
    }

    @PostConstruct
    public void register() {
        registry.registerHandler("datasource_test", (ctx, args) ->
                dataSourceService.testConnection(reqLong(args, "id")));

        registry.registerHandler("datasource_list_tables", (ctx, args) -> {
            int page = ((Number) args.getOrDefault("page", 1)).intValue();
            int size = ((Number) args.getOrDefault("size", args.getOrDefault("limit", 50))).intValue();
            List<String> tables = dataSourceService.listTables(reqLong(args, "id")).stream().sorted().toList();
            int total = tables.size();
            int start = (int) Math.min(total, (long) (page - 1) * size);
            int end = start + Math.min(size, total - start);
            return Map.of("tables", tables.subList(start, end), "page", page, "size", size,
                    "total", total, "hasMore", end < total);
        });

        registry.registerHandler("datasource_get_table_schema", (ctx, args) ->
                Map.of("columns", dataSourceService.getTableSchema(reqLong(args, "id"), reqStr(args, "tableName"))));

        registry.registerHandler("datasource_stats", (ctx, args) -> {
            long id = reqLong(args, "id");
            String tableName = reqStr(args, "tableName");
            List<String> columns = optStrList(args, "columns");
            List<String> groupBy = optStrList(args, "groupBy");
            if (!columns.isEmpty() || !groupBy.isEmpty()) {
                int topN = args.get("topN") instanceof Number n ? n.intValue() : 20;
                return dataSourceService.statsColumnDistribution(id, tableName, columns, groupBy, topN);
            }
            return dataSourceService.statsTable(id, tableName);
        });

        registry.registerHandler("datasource_query", (ctx, args) -> {
            long id = reqLong(args, "id");
            String tableName = reqStr(args, "tableName");
            int page = args.get("page") instanceof Number n ? n.intValue() : 1;
            int size = args.get("size") instanceof Number n ? Math.min(200, n.intValue()) : 50;
            DataSourceConfigDto.QueryRequest req = new DataSourceConfigDto.QueryRequest(
                    tableName, optStr(args, "filterColumn"), optStr(args, "filterOp"), optStr(args, "filterValue"), page, size
            );
            return dataSourceService.queryTable(id, req);
        });

        registry.registerHandler("datasource_delete", (ctx, args) -> {
            long id = reqLong(args, "id");
            dataSourceService.delete(id);
            return Map.of("id", id, "deleted", true);
        });

        registry.registerHandler("file_list", (ctx, args) -> {
            String type = optStr(args, "fileType");
            String kw = optStr(args, "keyword");
            String folder = optStr(args, "folderPath");
            List<Map<String, Object>> items = folder == null
                    ? fileResourceService.list(type, kw)
                    : fileResourceService.list(type, kw, folder);
            return Map.of("items", items, "count", items.size());
        });

        registry.registerHandler("file_folders", (ctx, args) -> {
            String folder = optStr(args, "folderPath");
            List<String> folders = fileResourceService.folders(folder == null ? "/" : folder);
            return Map.of("folders", folders);
        });

        registry.registerHandler("file_extract", (ctx, args) -> {
            Map<String, Object> body = draftService.resolvePayload(ctx.ownerId(), reqStr(args, "payloadRef"));
            return fileResourceService.extract(
                    reqLong(args, "id"),
                    optStr(body, "destination"),
                    optStr(body, "folderName"),
                    ctx.ownerId()
            );
        });

        registry.registerHandler("file_delete", (ctx, args) -> {
            long id = reqLong(args, "id");
            fileResourceService.delete(id);
            return Map.of("id", id, "deleted", true);
        });

        registry.registerHandler("file_delete_folder", (ctx, args) -> {
            String folder = reqStr(args, "folderPath");
            fileResourceService.deleteFolder(folder);
            return Map.of("folderPath", folder, "deleted", true);
        });
    }

    private static long reqLong(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null) throw new IllegalArgumentException("缺少必填参数: " + key);
        return v instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(v));
    }

    private static String reqStr(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null || String.valueOf(v).isBlank()) throw new IllegalArgumentException("缺少必填参数: " + key);
        return String.valueOf(v).trim();
    }

    private static String optStr(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null || String.valueOf(v).isBlank()) return null;
        return String.valueOf(v).trim();
    }

    private static List<String> optStrList(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (!(v instanceof List<?> list) || list.isEmpty()) return List.of();
        return list.stream()
                .filter(item -> item != null && !String.valueOf(item).isBlank())
                .map(item -> String.valueOf(item).trim())
                .toList();
    }
}
