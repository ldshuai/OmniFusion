package com.datacollect.governance.mcp.tools;

import com.datacollect.ai.OpsDiagnosisService;
import com.datacollect.governance.mcp.ToolRegistry;
import com.datacollect.message.MessageService;
import com.datacollect.scheduler.TaskReadService;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 运维与消息 MCP 工具适配。
 */
@Component
public class OpsAndMessageTools {

    private final ToolRegistry registry;
    private final MessageService messageService;
    private final TaskReadService taskReadService;
    private final OpsDiagnosisService opsDiagnosisService;

    public OpsAndMessageTools(
            ToolRegistry registry,
            MessageService messageService,
            TaskReadService taskReadService,
            OpsDiagnosisService opsDiagnosisService
    ) {
        this.registry = registry;
        this.messageService = messageService;
        this.taskReadService = taskReadService;
        this.opsDiagnosisService = opsDiagnosisService;
    }

    @PostConstruct
    public void register() {
        // ---- P12 消息与运维 ----
        registry.registerHandler("message_list", (ctx, args) -> {
            String category = optStr(args, "category");
            List<Map<String, Object>> items = messageService.listByUser(ctx.ownerId(), category);
            long unread = messageService.unreadCount(ctx.ownerId());
            return Map.of("items", items, "unreadCount", unread);
        });
        registry.registerHandler("message_mark_read", (ctx, args) -> {
            long msgId = reqLong(args, "id");
            messageService.markRead(ctx.ownerId(), msgId);
            return Map.of("id", msgId, "read", true);
        });
        registry.registerHandler("message_mark_all_read", (ctx, args) -> {
            messageService.markRead(ctx.ownerId(), null);
            return Map.of("markedAllRead", true);
        });
        registry.registerHandler("ops_list_instances", (ctx, args) -> {
            String type = optStr(args, "taskType");
            Long taskId = optLong(args, "taskId");
            List<Map<String, Object>> items = taskReadService.listInstances(null, type, taskId, 50);
            return Map.of("items", items, "count", items.size());
        });
        registry.registerHandler("ops_node_logs", (ctx, args) -> {
            long instanceId = reqLong(args, "id");
            List<Map<String, Object>> logs = taskReadService.getNodeLogs(instanceId);
            return Map.of("instanceId", instanceId, "logs", logs);
        });
        registry.registerHandler("ops_failure_summary", (ctx, args) ->
                {
                    try {
                        return opsDiagnosisService.failureSummary(optStr(args, "from"), optStr(args, "to"),
                                optStr(args, "taskType"), null, 1, 20);
                    } catch (IllegalArgumentException e) {
                        throw new com.datacollect.common.BusinessException(400, e.getMessage());
                    }
                });
        registry.registerHandler("ops_diagnose", (ctx, args) ->
                opsDiagnosisService.diagnoseInstance(reqLong(args, "instanceId")));
    }

    private static long reqLong(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null) throw new IllegalArgumentException("缺少必填参数: " + key);
        return v instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(v));
    }

    private static Long optLong(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null || String.valueOf(v).isBlank()) return null;
        return v instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(v));
    }

    private static String optStr(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null || String.valueOf(v).isBlank()) return null;
        return String.valueOf(v).trim();
    }
}
