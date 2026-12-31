package com.datacollect.ai.execution;

import com.datacollect.message.MessageService;
import com.datacollect.scheduler.TaskInstanceTerminalEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * 异步实例对账器（P06）。
 * 定时巡检运行中/待核对的 ai_step 与 ai_operation，按 task_instance / ai_stream_execution / data_export_job 真实终态回填，
 * 并同步更新父计划状态。严禁把超时直接视作失败或盲目重跑。
 */
@Service
public class InstanceReconciler {
    private static final Logger log = LoggerFactory.getLogger(InstanceReconciler.class);

    private final JdbcTemplate jdbc;
    private final OperationLedger operationLedger;
    private final ObjectMapper objectMapper;
    private final MessageService messageService;

    public InstanceReconciler(JdbcTemplate jdbc, OperationLedger operationLedger, ObjectMapper objectMapper) {
        this(jdbc, operationLedger, objectMapper, null);
    }

    @Autowired
    public InstanceReconciler(
            JdbcTemplate jdbc,
            OperationLedger operationLedger,
            ObjectMapper objectMapper,
            @Autowired(required = false) MessageService messageService
    ) {
        this.jdbc = jdbc;
        this.operationLedger = operationLedger;
        this.objectMapper = objectMapper;
        this.messageService = messageService;
    }

    @Scheduled(fixedDelayString = "${dc.ai.reconcile-interval-ms:15000}")
    public void scheduledReconcile() {
        try {
            long marked = jdbc.queryForList("""
                    SELECT id FROM ai_operation WHERE state='pending' AND updated_at<now()-interval '2 minutes'
                    ORDER BY updated_at LIMIT 100
                    """,UUID.class).stream().filter(operationLedger::expirePending).count();
            int stepsUpdated = reconcileRunningSteps();
            int opsUpdated = reconcileUnknownOperations();
            if (marked > 0 || stepsUpdated > 0 || opsUpdated > 0) {
                log.info("InstanceReconciler cycle: stalePending={}, stepsUpdated={}, opsUpdated={}", marked, stepsUpdated, opsUpdated);
            }
        } catch (Exception e) {
            log.debug("InstanceReconciler skipped cycle: {}", e.getMessage());
        }
    }

    private ReconcileOutcome safeProbe(String ref) {
        try { return probeInstance(ref); }
        catch (RuntimeException ex) {
            log.warn("Instance reconciliation failed for {} ({})",ref,ex.getClass().getSimpleName());
            return null;
        }
    }

    @org.springframework.context.event.EventListener
    public void onTaskInstanceTerminal(TaskInstanceTerminalEvent event) {
        if (event == null || event.instanceId() == null) return;
        String ref = "task:" + event.instanceId();
        try {
            reconcileSteps(jdbc.queryForList(
                    "SELECT id, plan_id, state, instance_ref FROM ai_step WHERE instance_ref=? AND state IN ('accepted','running','unknown')",
                    ref));
            reconcileOperations(jdbc.queryForList(
                    "SELECT id, step_id, receipt FROM ai_operation WHERE state IN ('unknown','accepted','pending') " +
                    "AND COALESCE(receipt->>'instanceRef',receipt#>>'{data,instanceRef}')=?",
                    ref));
        } catch (Exception ex) {
            log.warn("Immediate event reconciliation failed for {}: {}", ref, ex.getMessage());
        }
        if (messageService != null && event.ownerId() != null) {
            try {
                boolean ok = event.isSuccess();
                String level = ok ? "INFO" : "ERROR";
                String title = (ok ? "离线整编完成: " : "离线整编失败: ")
                        + (event.taskName() != null && !event.taskName().isBlank() ? event.taskName() : ref);
                String content = ok
                        ? String.format("实例 #%d 已成功完成（读取 %d 行，写入 %d 行）。",
                            event.instanceId(), event.inputRows(), event.outputRows())
                        : String.format("实例 #%d 执行失败（读取 %d 行，写入 %d 行）：%s",
                            event.instanceId(), event.inputRows(), event.outputRows(),
                            event.errorMessage() != null ? event.errorMessage() : "请查看节点日志详情");
                messageService.send(event.ownerId(), "TASK_EVENT", level, title, content, event.taskType(), event.taskId());
            } catch (Exception ex) {
                log.debug("Failed to push WebSocket task completion notice for {}: {}", ref, ex.getMessage());
            }
        }
    }

    @org.springframework.context.event.EventListener
    public void reconcileBeforeDelete(com.datacollect.realtime.RealtimeJobManager.StreamDeleting event) {
        reconcileStreamExecutions(event.jobId());
    }

    public int reconcileRunningSteps() {
        int streams = reconcileStreamExecutions(null);
        List<Map<String, Object>> steps = jdbc.queryForList(
                """
                SELECT id, plan_id, step_key, state, instance_ref FROM ai_step s
                WHERE state IN ('accepted', 'running', 'unknown') AND instance_ref IS NOT NULL
                  AND (instance_ref NOT LIKE 'stream:%' OR (state<>'unknown' AND NOT EXISTS (
                    SELECT 1 FROM ai_operation o WHERE o.step_id=s.id AND o.receipt#>>'{data,executionId}' IS NOT NULL)))
                ORDER BY updated_at LIMIT 100
                """
        );
        return streams + reconcileSteps(steps);
    }

    private int reconcileSteps(List<Map<String, Object>> steps) {
        int updated = 0;
        for (Map<String, Object> step : steps) {
            String ref = String.valueOf(step.get("instance_ref")).trim();
            ReconcileOutcome outcome = safeProbe(ref);
            if (outcome == null) continue;
            UUID stepId = (UUID) step.get("id");
            String prevState = String.valueOf(step.get("state"));
            if (!outcome.state().equals(prevState) || outcome.error() != null) {
                if (!syncStepOperations(stepId, ref, outcome)) {
                    operationLedger.bindStepOutcome(stepId, outcome.state(), ref, outcome.error());
                }
                updated++;
            }
        }
        return updated;
    }

    public int reconcileUnknownOperations() {
        return reconcileOperations(operationLedger.listUnknownOperations(50));
    }

    private int reconcileOperations(List<Map<String, Object>> unknowns) {
        int updated = 0;
        for (Map<String, Object> op : unknowns) {
            UUID opId = (UUID) op.get("id");
            String instanceRef = extractInstanceRefFromReceipt(op.get("receipt"));
            if (instanceRef == null) continue;
            if (instanceRef.startsWith("stream:")) continue;
            ReconcileOutcome outcome = safeProbe(instanceRef);
            if (outcome == null || "running".equals(outcome.state())) continue;
            Map<String, Object> receipt = new LinkedHashMap<>();
            receipt.put("instanceRef", instanceRef);
            receipt.put("status", outcome.state());
            receipt.put("reconciled", true);
            if (outcome.metrics() != null) receipt.put("metrics", outcome.metrics());
            if (outcome.error() != null) receipt.put("error", outcome.error());
            operationLedger.complete(opId, outcome.state(), receipt, instanceRef, outcome.error(), true);
            updated++;
        }
        return updated;
    }

    public record ReconcileOutcome(String state, Map<String, Object> metrics, Map<String, Object> error) {}

    ReconcileOutcome probeInstance(String ref) {
        if (ref == null || !ref.contains(":")) return null;
        int sep = ref.indexOf(':');
        String prefix = ref.substring(0, sep).toLowerCase(Locale.ROOT);
        long id;
        try {
            id = Long.parseLong(ref.substring(sep + 1).trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
        return switch (prefix) {
            case "task", "crawl" -> probeTaskInstance(id);
            // 旧数据只有作业 ID，无法证明当前作业对应哪一次执行。
            case "stream" -> new ReconcileOutcome("unknown",Map.of(),null);
            case "export" -> probeExportJob(id);
            default -> null;
        };
    }

    private ReconcileOutcome probeTaskInstance(long instanceId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT status, input_rows, output_rows, error_message FROM task_instance WHERE id = ?",
                instanceId
        );
        if (rows.isEmpty()) return null;
        Map<String, Object> r = rows.get(0);
        String status = String.valueOf(r.getOrDefault("status", "")).toUpperCase(Locale.ROOT);
        String nextState = switch (status) {
            case "SUCCESS", "COMPLETED" -> "succeeded";
            case "FAILED", "ERROR" -> "failed";
            case "CANCELLED", "STOPPED" -> "cancelled";
            default -> "running";
        };
        Map<String, Object> metrics = new LinkedHashMap<>();
        if (r.get("input_rows") != null) metrics.put("inputRows", r.get("input_rows"));
        if (r.get("output_rows") != null) metrics.put("outputRows", r.get("output_rows"));
        Map<String, Object> err = null;
        if ("failed".equals(nextState)) {
            err = Map.of("code", "INSTANCE_FAILED", "safeMessage", String.valueOf(r.getOrDefault("error_message", "任务执行失败")));
        }
        return new ReconcileOutcome(nextState, metrics, err);
    }

    /** 执行记录在启动时写入。即便启动响应丢失，也能按原操作找回该批次。 */
    private int reconcileStreamExecutions(Long jobId) {
        var rows = jdbc.queryForList("""
                SELECT e.execution_id,e.job_id,o.id AS operation_id,e.state,e.end_reason,o.tool
                FROM ai_stream_execution e JOIN ai_operation o ON o.owner_id=e.owner_id AND (
                       (o.tool='realtime_start' AND o.id=e.operation_id AND o.step_id IS NOT DISTINCT FROM e.step_id)
                    OR (o.tool='realtime_stop' AND o.receipt#>>'{data,executionId}'=e.execution_id::text
                        AND o.receipt#>>'{data,instanceRef}'='stream:'||e.job_id))
                WHERE o.state IN ('accepted','unknown','pending')
                  AND (o.receipt#>>'{data,executionId}' IS NULL OR o.receipt#>>'{data,executionId}'=e.execution_id::text)
                  AND (o.receipt#>>'{data,instanceRef}' IS NULL OR o.receipt#>>'{data,instanceRef}'='stream:'||e.job_id)
                  AND (e.state IN ('cancelled','succeeded','failed') OR
                       (e.state='unknown' AND o.state<>'unknown') OR (e.state='running' AND o.state='unknown'))
                  AND (?::bigint IS NULL OR e.job_id=?)
                ORDER BY e.started_at LIMIT 100
                """, jobId, jobId);
        for (var row: rows) {
            String ref = "stream:" + row.get("job_id");
            String state = (String) row.get("state");
            Map<String,Object> receipt = new LinkedHashMap<>();
            receipt.put("instanceRef",ref);
            receipt.put("executionId",row.get("execution_id"));
            receipt.put("reconciled",true);
            receipt.put("executionState",state);
            receipt.put("endReason",row.get("end_reason"));
            if ("realtime_stop".equals(row.get("tool"))) {
                receipt.put("stopState", switch(state) {
                    case "cancelled" -> "stopped";
                    case "succeeded" -> "already_finished";
                    case "running" -> "requested";
                    default -> state;
                });
                if ("cancelled".equals(state)) state = "succeeded";
            } else {
                // Fill the identity when the start call was interrupted before storing its envelope.
                receipt.put("data",Map.of("jobId",row.get("job_id"),"instanceRef",ref,"executionId",row.get("execution_id")));
            }
            if ("running".equals(state)) state = "accepted";
            Map<String,Object> error = switch (state) {
                case "cancelled" -> Map.of("code","STREAM_CANCELLED","safeMessage","实时作业已提前终止");
                case "failed" -> Map.of("code","STREAM_FAILED","safeMessage","实时作业执行失败");
                case "unknown" -> Map.of("code","STREAM_UNKNOWN","safeMessage","执行节点状态待核实");
                default -> null;
            };
            operationLedger.complete((UUID)row.get("operation_id"),state,receipt,ref,error,true);
        }
        return rows.size();
    }

    private ReconcileOutcome probeExportJob(long jobId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT status, total_rows, error_message FROM data_export_job WHERE id = ?", jobId
        );
        if (rows.isEmpty()) return null;
        Map<String, Object> r = rows.get(0);
        String status = String.valueOf(r.getOrDefault("status", "")).toUpperCase(Locale.ROOT);
        String nextState = switch (status) {
            case "SUCCESS", "COMPLETED", "DONE" -> "succeeded";
            case "FAILED", "ERROR" -> "failed";
            case "CANCELLED" -> "cancelled";
            default -> "running";
        };
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("jobId",jobId);
        if (r.get("total_rows") != null) metrics.put("totalRows",r.get("total_rows"));
        Map<String, Object> err = "failed".equals(nextState)
                ? Map.of("code", "EXPORT_FAILED", "safeMessage", String.valueOf(r.getOrDefault("error_message", "异步导出失败")))
                : null;
        return new ReconcileOutcome(nextState, metrics, err);
    }

    private boolean syncStepOperations(UUID stepId, String ref, ReconcileOutcome outcome) {
        if ("running".equals(outcome.state())) return false;
        List<UUID> opIds = jdbc.queryForList(
                """
                SELECT id FROM ai_operation WHERE step_id = ? AND state IN ('accepted', 'pending', 'unknown')
                    AND COALESCE(receipt->>'instanceRef',receipt#>>'{data,instanceRef}')=?
                """, UUID.class, stepId, ref
        );
        for (UUID opId : opIds) {
            Map<String, Object> receipt = new LinkedHashMap<>();
            receipt.put("status", outcome.state());
            receipt.put("instanceRef",ref);
            receipt.put("reconciled", true);
            if (outcome.metrics() != null) receipt.put("metrics", outcome.metrics());
            if (outcome.error() != null) receipt.put("error", outcome.error());
            operationLedger.complete(opId, outcome.state(), receipt, ref, outcome.error(), true);
        }
        return !opIds.isEmpty();
    }

    @SuppressWarnings("unchecked")
    private String extractInstanceRefFromReceipt(Object rawReceipt) {
        if (rawReceipt == null) return null;
        try {
            Map<String, Object> map = objectMapper.readValue(String.valueOf(rawReceipt), Map.class);
            if (map.get("instanceRef") instanceof String s && !s.isBlank()) return s.trim();
            if (map.get("data") instanceof Map<?, ?> data && data.get("instanceRef") instanceof String s && !s.isBlank()) {
                return s.trim();
            }
        } catch (Exception ignored) {
        }
        return null;
    }
}
