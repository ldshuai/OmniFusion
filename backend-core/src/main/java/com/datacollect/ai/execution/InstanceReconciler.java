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
 * 定时巡检运行中/待核对的 ai_step 与 ai_operation，按 task_instance / rt_stream_job / data_export_job 真实终态回填，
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
            int marked = operationLedger.markStalePendingAsUnknown(120);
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
        String ref = "stream:" + event.jobId();
        ReconcileOutcome outcome = probeStreamJob(event.jobId());
        if (outcome == null || "running".equals(outcome.state())) return;
        reconcileSteps(jdbc.queryForList(
                "SELECT id, plan_id, state, instance_ref FROM ai_step WHERE instance_ref=? AND state IN ('accepted','running','unknown')", ref));
        reconcileOperations(jdbc.queryForList(
                "SELECT id, step_id, receipt FROM ai_operation WHERE state IN ('unknown','accepted') AND step_id IS NULL " +
                "AND COALESCE(receipt->>'instanceRef',receipt#>>'{data,instanceRef}')=?", ref));
    }

    public int reconcileRunningSteps() {
        List<Map<String, Object>> steps = jdbc.queryForList(
                "SELECT id, plan_id, step_key, state, instance_ref FROM ai_step " +
                "WHERE state IN ('accepted', 'running', 'unknown') AND instance_ref IS NOT NULL LIMIT 100"
        );
        return reconcileSteps(steps);
    }

    private int reconcileSteps(List<Map<String, Object>> steps) {
        Set<UUID> touchedPlans = new LinkedHashSet<>();
        int updated = 0;
        for (Map<String, Object> step : steps) {
            String ref = String.valueOf(step.get("instance_ref")).trim();
            ReconcileOutcome outcome = safeProbe(ref);
            if (outcome == null) continue;
            UUID stepId = (UUID) step.get("id");
            String prevState = String.valueOf(step.get("state"));
            if (!outcome.state().equals(prevState) || outcome.error() != null) {
                operationLedger.bindStepOutcome(stepId, outcome.state(), ref, outcome.error());
                syncStepOperations(stepId, ref, outcome);
                updated++;
                if (step.get("plan_id") instanceof UUID pid) {
                    touchedPlans.add(pid);
                }
            }
        }
        for (UUID planId : touchedPlans) {
            refreshPlanState(planId);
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
            ReconcileOutcome outcome = safeProbe(instanceRef);
            if (outcome == null || "running".equals(outcome.state())) continue;
            Map<String, Object> receipt = new LinkedHashMap<>();
            receipt.put("instanceRef", instanceRef);
            receipt.put("status", outcome.state());
            receipt.put("reconciled", true);
            if (outcome.metrics() != null) receipt.put("metrics", outcome.metrics());
            if (outcome.error() != null) receipt.put("error", outcome.error());
            operationLedger.markOutcome(opId, outcome.state(), receipt);
            if (op.get("step_id") instanceof UUID stepId) {
                operationLedger.bindStepOutcome(stepId, outcome.state(), instanceRef, outcome.error());
            }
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
            case "stream" -> probeStreamJob(id);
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

    private ReconcileOutcome probeStreamJob(long jobId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT status FROM rt_stream_job WHERE id = ?", jobId
        );
        if (rows.isEmpty()) return null;
        String status = String.valueOf(rows.get(0).getOrDefault("status", "")).toUpperCase(Locale.ROOT);
        String nextState = switch (status) {
            case "RUNNING" -> "running";
            case "STOPPED", "CANCELLED" -> "succeeded";
            case "FAILED", "ERROR" -> "failed";
            default -> "running";
        };
        return new ReconcileOutcome(nextState, Map.of("jobStatus", status),
                "failed".equals(nextState) ? Map.of("code", "STREAM_FAILED", "safeMessage", "实时流作业异常停止") : null);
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

    private void syncStepOperations(UUID stepId, String ref, ReconcileOutcome outcome) {
        if ("running".equals(outcome.state())) return;
        List<UUID> opIds = jdbc.queryForList(
                "SELECT id FROM ai_operation WHERE step_id = ? AND state IN ('accepted', 'pending', 'unknown')",
                UUID.class, stepId
        );
        for (UUID opId : opIds) {
            Map<String, Object> receipt = new LinkedHashMap<>();
            receipt.put("status", outcome.state());
            receipt.put("instanceRef",ref);
            receipt.put("reconciled", true);
            if (outcome.metrics() != null) receipt.put("metrics", outcome.metrics());
            if (outcome.error() != null) receipt.put("error", outcome.error());
            operationLedger.markOutcome(opId, outcome.state(), receipt);
        }
    }

    private void refreshPlanState(UUID planId) {
        List<String> states = jdbc.queryForList("SELECT state FROM ai_step WHERE plan_id = ?", String.class, planId);
        if (states.isEmpty()) return;
        String nextPlanState;
        if (states.stream().anyMatch("failed"::equals)) {
            nextPlanState = "failed";
        } else if (states.stream().allMatch(s -> "succeeded".equals(s) || "cancelled".equals(s))) {
            nextPlanState = states.stream().allMatch("cancelled"::equals) ? "cancelled" : "succeeded";
        } else {
            nextPlanState = "running";
        }
        jdbc.update("UPDATE ai_plan SET state = ?, updated_at = NOW() WHERE id = ? AND state <> 'cancelled'", nextPlanState, planId);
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
