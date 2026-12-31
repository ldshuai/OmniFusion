package com.datacollect.governance.mcp.tools;

import com.datacollect.ai.AiProperties;
import com.datacollect.ai.sql.ReadOnlySqlService;
import com.datacollect.common.BusinessException;
import com.datacollect.governance.mcp.ToolRegistry;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 只读 SQL 数据分析治理 MCP 工具注册器（阶段 1：元数据发现与只读 SQL 查询）。
 * 受 {@code SQL_ANALYST_ENABLED} 开关控制；开关关闭时不注册处理器，工具不对外发现与调用。
 */
@Component
public class SqlAnalysisTools {

    public SqlAnalysisTools(ToolRegistry registry, AiProperties properties, ReadOnlySqlService sqlService) {
        if (!properties.isSqlAnalystEnabled()) {
            return;
        }
        registry.registerHandler("sql_list_datasources", (ctx, args) -> sqlService.listDatasources(ctx));
        registry.registerHandler("sql_describe_schema", (ctx, args) -> sqlService.describeSchema(
                ctx,
                optionalLong(args, "datasourceId"),
                optionalString(args, "schema"),
                optionalString(args, "tablePattern"),
                optionalStringList(args, "tableNames"),
                optionalInt(args, "limit"),
                optionalBoolean(args, "includeColumns"),
                optionalString(args, "keyword")
        ));
        registry.registerHandler("sql_query_readonly", (ctx, args) -> sqlService.queryReadOnly(
                ctx,
                optionalLong(args, "datasourceId"),
                requiredString(args, "sql"),
                optionalInt(args, "maxRows")
        ));
        registry.registerHandler("sql_export_to_workspace", (ctx, args) -> sqlService.exportToWorkspace(
                ctx,
                optionalLong(args, "datasourceId"),
                requiredString(args, "sql"),
                optionalString(args, "format"),
                optionalString(args, "fileName"),
                optionalInt(args, "maxRows")
        ));
        registry.registerHandler("sql_publish_outputs", (ctx, args) -> sqlService.publishOutputs(
                ctx,
                optionalStringList(args, "paths")
        ));
    }

    private static String requiredString(Map<String, Object> args, String key) {
        String value = optionalString(args, key);
        if (value == null || value.isBlank()) {
            throw new BusinessException(400, "缺少必填参数: " + key);
        }
        return value;
    }

    private static String optionalString(Map<String, Object> args, String key) {
        if (args == null) return null;
        Object raw = args.get(key);
        if (raw == null) return null;
        String s = String.valueOf(raw).trim();
        return s.isEmpty() ? null : s;
    }

    private static Long optionalLong(Map<String, Object> args, String key) {
        if (args == null || args.get(key) == null) return null;
        Object raw = args.get(key);
        if (raw instanceof Number n) return n.longValue();
        try {
            String s = String.valueOf(raw).trim();
            return s.isEmpty() ? null : Long.parseLong(s);
        } catch (NumberFormatException e) {
            throw new BusinessException(400, "参数格式错误（应为整数）: " + key);
        }
    }

    private static Integer optionalInt(Map<String, Object> args, String key) {
        if (args == null || args.get(key) == null) return null;
        Object raw = args.get(key);
        if (raw instanceof Number n) return n.intValue();
        try {
            String s = String.valueOf(raw).trim();
            return s.isEmpty() ? null : Integer.parseInt(s);
        } catch (NumberFormatException e) {
            throw new BusinessException(400, "参数格式错误（应为整数）: " + key);
        }
    }

    private static Boolean optionalBoolean(Map<String, Object> args, String key) {
        if (args == null || args.get(key) == null) return null;
        Object raw = args.get(key);
        if (raw instanceof Boolean b) return b;
        String s = String.valueOf(raw).trim().toLowerCase();
        if ("true".equals(s)) return Boolean.TRUE;
        if ("false".equals(s)) return Boolean.FALSE;
        throw new BusinessException(400, "参数格式错误（应为布尔值）: " + key);
    }

    private static List<String> optionalStringList(Map<String, Object> args, String key) {
        if (args == null || args.get(key) == null) return null;
        Object raw = args.get(key);
        if (!(raw instanceof List<?> list)) {
            throw new BusinessException(400, "参数格式错误（应为字符串数组）: " + key);
        }
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            if (item != null) {
                String s = String.valueOf(item).trim();
                if (!s.isEmpty()) out.add(s);
            }
        }
        return out.isEmpty() ? null : out;
    }
}
