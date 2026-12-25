package com.datacollect.governance.mcp.tools;

import com.datacollect.ai.OpsDiagnosisService;
import com.datacollect.common.BusinessException;
import com.datacollect.governance.mcp.ToolRegistry;
import com.datacollect.message.MessageService;
import com.datacollect.scheduler.TaskInstanceEventBus;
import com.datacollect.scheduler.TaskInstanceTerminalEvent;
import com.datacollect.scheduler.TaskReadService;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * 运维与消息 MCP 工具适配。
 */
@Component
public class OpsAndMessageTools {

    private final ToolRegistry registry;
    private final MessageService messageService;
    private final TaskReadService taskReadService;
    private final OpsDiagnosisService opsDiagnosisService;
    private final TaskInstanceEventBus taskInstanceEventBus;

    public OpsAndMessageTools(
            ToolRegistry registry,
            MessageService messageService,
            TaskReadService taskReadService,
            OpsDiagnosisService opsDiagnosisService,
            TaskInstanceEventBus taskInstanceEventBus
    ) {
        this.registry = registry;
        this.messageService = messageService;
        this.taskReadService = taskReadService;
        this.opsDiagnosisService = opsDiagnosisService;
        this.taskInstanceEventBus = taskInstanceEventBus;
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
            List<Map<String, Object>> slim = new ArrayList<>(items.size());
            for (Map<String, Object> row : items) {
                Map<String, Object> copy = new LinkedHashMap<>(row);
                Object err = copy.get("error_message");
                if (err instanceof String s && s.length() > 140) {
                    String firstLine = s.lines().findFirst().orElse(s);
                    copy.put("error_message", firstLine.length() > 140 ? firstLine.substring(0, 140) + "…" : firstLine + "…");
                }
                slim.add(copy);
            }
            return Map.of("items", slim, "count", slim.size());
        });
        registry.registerHandler("ops_node_logs", (ctx, args) -> {
            Long rawInstanceId = optLong(args, "instanceId");
            Long rawId = optLong(args, "id");
            Long queryId = rawInstanceId != null ? rawInstanceId : rawId;
            if (queryId == null) {
                throw new IllegalArgumentException("缺少必填参数: instanceId");
            }
            List<Map<String, Object>> logs = taskReadService.getNodeLogs(queryId);
            if (logs.isEmpty()) {
                Long resolvedInstanceId = taskReadService.findInstanceIdByNodeLogId(queryId);
                if (resolvedInstanceId != null) {
                    logs = taskReadService.getNodeLogs(resolvedInstanceId);
                    return Map.of(
                            "instanceId", resolvedInstanceId,
                            "resolvedFromNodeLogId", queryId,
                            "note", "传入的 " + queryId + " 是节点日志行 ID，已自动按所属任务实例 instanceId=" + resolvedInstanceId + " 返回全部节点日志。",
                            "logs", logs
                    );
                }
            }
            return Map.of("instanceId", queryId, "logs", logs);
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

        registry.registerHandler("ops_wait_instance", (ctx, args) -> {
            Long rawInstanceId = optLong(args, "instanceId");
            Long rawId = optLong(args, "id");
            Long instanceId = rawInstanceId != null ? rawInstanceId : rawId;
            if (instanceId == null) {
                throw new IllegalArgumentException("缺少必填参数: instanceId");
            }
            Map<String, Object> existing = taskReadService.getInstance(instanceId);
            if (existing == null) {
                throw new BusinessException(404, "未找到任务实例: " + instanceId);
            }
            int timeoutSeconds = 30;
            Object rawTimeout = args.get("timeoutSeconds");
            if (rawTimeout instanceof Number n) {
                timeoutSeconds = n.intValue();
            } else if (rawTimeout != null && !String.valueOf(rawTimeout).isBlank()) {
                try {
                    timeoutSeconds = Integer.parseInt(String.valueOf(rawTimeout).trim());
                } catch (NumberFormatException ignored) {
                }
            }
            timeoutSeconds = Math.max(1, Math.min(60, timeoutSeconds));

            Optional<TaskInstanceTerminalEvent> done = taskInstanceEventBus.awaitTerminal(
                    instanceId, timeoutSeconds, () -> taskReadService.probeTerminalEvent(instanceId));

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("instanceId", instanceId);
            if (done.isPresent()) {
                TaskInstanceTerminalEvent ev = done.get();
                out.put("terminal", true);
                out.put("status", ev.status());
                out.put("success", ev.isSuccess());
                out.put("inputRows", ev.inputRows());
                out.put("outputRows", ev.outputRows());
                if (ev.errorMessage() != null && !ev.errorMessage().isBlank()) {
                    out.put("errorMessage", ev.errorMessage());
                }
                if (!ev.isSuccess()) {
                    List<Map<String, Object>> failedNodes = taskReadService.getNodeLogs(instanceId).stream()
                            .filter(n -> !"SUCCESS".equalsIgnoreCase(String.valueOf(n.getOrDefault("status", ""))))
                            .toList();
                    if (!failedNodes.isEmpty()) {
                        out.put("failedNodes", failedNodes);
                    }
                }
                return out;
            }

            Map<String, Object> latest = taskReadService.getInstance(instanceId);
            out.put("terminal", false);
            out.put("status", latest != null ? latest.getOrDefault("status", "RUNNING") : "RUNNING");
            out.put("inputRows", latest != null ? latest.getOrDefault("input_rows", 0) : 0);
            out.put("outputRows", latest != null ? latest.getOrDefault("output_rows", 0) : 0);
            out.put("waitedSeconds", timeoutSeconds);
            out.put("note", "任务仍在后台运行，到达终态时将自动对账并通过站内消息通知用户；如需继续等待可再调一次 ops_wait_instance，请勿高频轮询 ops_list_instances。");
            return out;
        });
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
