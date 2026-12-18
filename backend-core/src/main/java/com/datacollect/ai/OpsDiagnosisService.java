package com.datacollect.ai;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 运维诊断本地查询与脱敏分析服务（S1-B2 / S1-B3）。
 * - 仅本地读取 task_instance 与 task_node_log
 * - 时间按 created_at、Asia/Shanghai 输入、半开区间 [from, to) 转换为数据库 UTC/timestamptz
 * - 服务端先过滤与分组再分页，严禁从 LIMIT 100 推算
 * - 原始 log_text / error_detail 仅用于本地错误分类，绝不原文外发至模型或接口返回
 */
@Service
public class OpsDiagnosisService {

    public static final ZoneId INPUT_ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DISPLAY_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Set<String> ALLOWED_TASK_TYPES = Set.of("ETL", "SPIDER", "QUALITY");
    private static final Set<String> FAILED_STATUSES = Set.of("FAILED", "ERROR", "TIMEOUT");
    private static final Set<String> UNEXECUTED_STATUSES = Set.of("PENDING", "SKIPPED", "CANCELLED", "NOT_RUN", "WAITING");
    private static final int MAX_PAGE_SIZE = 50;

    private final JdbcTemplate jdbc;

    public OpsDiagnosisService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Map<String, Object> failureSummary(
            String fromRaw,
            String toRaw,
            String taskTypeRaw,
            Long taskId,
            int pageRaw,
            int sizeRaw
    ) {
        Instant fromInstant = parseShanghaiTime(fromRaw, "from");
        Instant toInstant = parseShanghaiTime(toRaw, "to");
        if (!fromInstant.isBefore(toInstant)) {
            throw new IllegalArgumentException("时间范围无效：from 必须早于 to（半开区间 [from, to)）");
        }

        String taskType = normalizeTaskType(taskTypeRaw);
        int page = Math.max(1, pageRaw);
        int size = Math.min(MAX_PAGE_SIZE, Math.max(1, sizeRaw));
        int offset = (page - 1) * size;

        StringBuilder where = new StringBuilder(" WHERE ti.status IN ('FAILED', 'ERROR', 'TIMEOUT') AND ti.created_at >= ? AND ti.created_at < ? ");
        List<Object> baseArgs = new ArrayList<>();
        baseArgs.add(Timestamp.from(fromInstant));
        baseArgs.add(Timestamp.from(toInstant));
        if (taskType != null) {
            where.append(" AND UPPER(ti.task_type) = ? ");
            baseArgs.add(taskType);
        }
        if (taskId != null) {
            where.append(" AND ti.task_id = ? ");
            baseArgs.add(taskId);
        }

        // 1. 失败实例总数（每条 task_instance 计 1 次，不受多节点失败重复计数影响）
        Long totalInstancesObj = jdbc.queryForObject(
                "SELECT COUNT(*) FROM task_instance ti" + where,
                Long.class,
                baseArgs.toArray()
        );
        long totalFailedInstances = totalInstancesObj == null ? 0L : totalInstancesObj;

        // 2. 失败节点总数（明确与实例数区分）
        Long totalNodesObj = jdbc.queryForObject(
                "SELECT COUNT(*) FROM task_node_log nl JOIN task_instance ti ON nl.instance_id = ti.id"
                        + where + " AND nl.status IN ('FAILED', 'ERROR', 'TIMEOUT')",
                Long.class,
                baseArgs.toArray()
        );
        long totalFailedNodes = totalNodesObj == null ? 0L : totalNodesObj;

        // 3. 按任务分组（先过滤分组，不截断）
        List<Map<String, Object>> taskGroupRows = jdbc.queryForList(
                "SELECT UPPER(ti.task_type) AS task_type, ti.task_id, "
                        + "COUNT(*) AS failed_instance_count, "
                        + "MAX(ti.created_at) AS latest_failed_at, "
                        + "COALESCE(SUM((SELECT COUNT(*) FROM task_node_log nl WHERE nl.instance_id = ti.id AND nl.status IN ('FAILED', 'ERROR', 'TIMEOUT'))), 0) AS failed_node_count "
                        + "FROM task_instance ti" + where
                        + " GROUP BY UPPER(ti.task_type), ti.task_id "
                        + " ORDER BY failed_instance_count DESC, ti.task_id ASC",
                baseArgs.toArray()
        );
        List<Map<String, Object>> byTask = new ArrayList<>();
        for (Map<String, Object> row : taskGroupRows) {
            String tType = String.valueOf(row.get("task_type"));
            long tId = ((Number) row.get("task_id")).longValue();
            Map<String, Object> grp = new LinkedHashMap<>();
            grp.put("taskType", tType);
            grp.put("taskId", tId);
            grp.put("taskName", resolveTaskName(tType, tId));
            grp.put("failedInstanceCount", ((Number) row.get("failed_instance_count")).longValue());
            grp.put("failedNodeCount", ((Number) row.get("failed_node_count")).longValue());
            grp.put("latestFailedAt", formatShanghai(row.get("latest_failed_at")));
            byTask.add(grp);
        }

        // 4. 按脱敏错误类别分组（仅在本地分类，不外发原文）
        List<Map<String, Object>> errRows = jdbc.queryForList(
                "SELECT ti.id, ti.error_message, "
                        + "(SELECT nl.error_detail FROM task_node_log nl WHERE nl.instance_id = ti.id AND nl.status IN ('FAILED', 'ERROR', 'TIMEOUT') ORDER BY nl.id ASC LIMIT 1) AS first_node_err "
                        + "FROM task_instance ti" + where,
                baseArgs.toArray()
        );
        Map<String, Long> categoryCounts = new LinkedHashMap<>();
        for (Map<String, Object> row : errRows) {
            String errText = firstNonBlank(asString(row.get("first_node_err")), asString(row.get("error_message")));
            String cat = classifyErrorCategory(errText);
            categoryCounts.merge(cat, 1L, Long::sum);
        }
        List<Map<String, Object>> byErrorCategory = new ArrayList<>();
        categoryCounts.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                .forEach(e -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("errorCategory", e.getKey());
                    item.put("label", errorCategoryLabel(e.getKey()));
                    item.put("failedInstanceCount", e.getValue());
                    byErrorCategory.add(item);
                });

        // 5. 分页明细引用（白名单字段，无原始日志正文）
        List<Object> pageArgs = new ArrayList<>(baseArgs);
        pageArgs.add(size);
        pageArgs.add(offset);
        List<Map<String, Object>> pageRows = jdbc.queryForList(
                "SELECT ti.id, UPPER(ti.task_type) AS task_type, ti.task_id, ti.status, ti.engine_used, "
                        + "ti.created_at, ti.input_rows, ti.output_rows, ti.error_message, "
                        + "(SELECT COUNT(*) FROM task_node_log nl WHERE nl.instance_id = ti.id AND nl.status IN ('FAILED', 'ERROR', 'TIMEOUT')) AS failed_node_count, "
                        + "(SELECT nl.node_id FROM task_node_log nl WHERE nl.instance_id = ti.id AND nl.status IN ('FAILED', 'ERROR', 'TIMEOUT') ORDER BY nl.id ASC LIMIT 1) AS first_failed_node_id, "
                        + "(SELECT nl.node_name FROM task_node_log nl WHERE nl.instance_id = ti.id AND nl.status IN ('FAILED', 'ERROR', 'TIMEOUT') ORDER BY nl.id ASC LIMIT 1) AS first_failed_node_name, "
                        + "(SELECT nl.error_detail FROM task_node_log nl WHERE nl.instance_id = ti.id AND nl.status IN ('FAILED', 'ERROR', 'TIMEOUT') ORDER BY nl.id ASC LIMIT 1) AS first_node_err "
                        + "FROM task_instance ti" + where
                        + " ORDER BY ti.created_at DESC, ti.id DESC LIMIT ? OFFSET ?",
                pageArgs.toArray()
        );

        List<Map<String, Object>> items = new ArrayList<>();
        List<Map<String, Object>> sources = new ArrayList<>();
        for (Map<String, Object> row : pageRows) {
            long instId = ((Number) row.get("id")).longValue();
            String tType = String.valueOf(row.get("task_type"));
            long tId = ((Number) row.get("task_id")).longValue();
            String errCat = classifyErrorCategory(firstNonBlank(asString(row.get("first_node_err")), asString(row.get("error_message"))));
            long failedNodes = ((Number) row.get("failed_node_count")).longValue();

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("instanceId", instId);
            item.put("taskType", tType);
            item.put("taskId", tId);
            item.put("taskName", resolveTaskName(tType, tId));
            item.put("status", String.valueOf(row.get("status")));
            item.put("engineUsed", asString(row.get("engine_used")));
            item.put("createdAt", formatShanghai(row.get("created_at")));
            item.put("inputRows", row.get("input_rows"));
            item.put("outputRows", row.get("output_rows"));
            item.put("failedNodeCount", failedNodes);
            item.put("firstFailedNodeId", asString(row.get("first_failed_node_id")));
            item.put("firstFailedNodeName", asString(row.get("first_failed_node_name")));
            item.put("errorCategory", errCat);
            item.put("errorCategoryLabel", errorCategoryLabel(errCat));
            items.add(item);

            Map<String, Object> src = new LinkedHashMap<>();
            src.put("kind", "task_instance");
            src.put("instanceId", instId);
            src.put("taskId", tId);
            src.put("taskType", tType);
            src.put("nodeId", asString(row.get("first_failed_node_id")));
            src.put("label", String.format("实例 #%d (%s #%d · %s)", instId, tType, tId, errorCategoryLabel(errCat)));
            sources.add(src);
        }

        List<String> warnings = new ArrayList<>();
        if (totalFailedInstances == 0) {
            warnings.add("所选时间窗口内未查询到失败任务实例，无异常记录。");
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tool", "ops.failureSummary");
        out.put("timeField", "task_instance.created_at");
        out.put("timezone", INPUT_ZONE.getId());
        out.put("intervalSemantics", "HALF_OPEN_[from,to)");
        out.put("from", formatShanghaiInstant(fromInstant));
        out.put("to", formatShanghaiInstant(toInstant));
        if (taskType != null) {
            out.put("taskType", taskType);
        }
        if (taskId != null) {
            out.put("taskId", taskId);
        }
        out.put("totalFailedInstances", totalFailedInstances);
        out.put("totalFailedNodes", totalFailedNodes);
        out.put("empty", totalFailedInstances == 0);
        out.put("byTask", byTask);
        out.put("byErrorCategory", byErrorCategory);
        out.put("page", page);
        out.put("size", size);
        out.put("totalPages", totalFailedInstances == 0 ? 0 : (long) Math.ceil((double) totalFailedInstances / size));
        out.put("items", items);
        out.put("sources", sources);
        out.put("warnings", warnings);
        return out;
    }

    public Map<String, Object> diagnoseInstance(Long instanceId) {
        if (instanceId == null || instanceId <= 0) {
            throw new IllegalArgumentException("无效的任务实例 ID");
        }
        List<Map<String, Object>> instRows = jdbc.queryForList(
                "SELECT id, UPPER(task_type) AS task_type, task_id, trigger_type, status, engine_used, "
                        + "input_rows, output_rows, error_message, started_at, finished_at, created_at "
                        + "FROM task_instance WHERE id = ?",
                instanceId
        );
        if (instRows.isEmpty()) {
            throw new InstanceNotFoundException("任务实例不存在: " + instanceId);
        }
        Map<String, Object> inst = instRows.get(0);
        String taskType = String.valueOf(inst.get("task_type"));
        long taskId = ((Number) inst.get("task_id")).longValue();
        String instStatus = String.valueOf(inst.get("status"));

        List<Map<String, Object>> nodeRows = jdbc.queryForList(
                "SELECT id, node_id, node_name, operator_key, status, in_rows, out_rows, quarantined_rows, "
                        + "log_text, error_detail, started_at, finished_at "
                        + "FROM task_node_log WHERE instance_id = ? ORDER BY id ASC",
                instanceId
        );

        Map<String, Object> rootFailedNode = null;
        List<Map<String, Object>> secondaryFailedNodes = new ArrayList<>();
        List<Map<String, Object>> downstreamUnexecutedNodes = new ArrayList<>();
        int succeededNodeCount = 0;
        boolean seenFirstFailure = false;
        String rootErrorCategory = null;

        for (Map<String, Object> row : nodeRows) {
            String nStatus = String.valueOf(row.get("status")).toUpperCase(Locale.ROOT);
            if ("SUCCESS".equals(nStatus)) {
                succeededNodeCount++;
                continue;
            }
            if (FAILED_STATUSES.contains(nStatus)) {
                String rawErr = firstNonBlank(asString(row.get("error_detail")), asString(row.get("log_text")));
                String cat = classifyErrorCategory(rawErr);
                Map<String, Object> nodeSummary = projectNode(row, cat);
                if (!seenFirstFailure) {
                    seenFirstFailure = true;
                    rootFailedNode = nodeSummary;
                    rootErrorCategory = cat;
                } else {
                    secondaryFailedNodes.add(nodeSummary);
                }
            } else if (UNEXECUTED_STATUSES.contains(nStatus) || seenFirstFailure) {
                downstreamUnexecutedNodes.add(projectNode(row, "NOT_EXECUTED"));
            }
        }

        if (rootErrorCategory == null) {
            String instErr = asString(inst.get("error_message"));
            if (!instErr.isBlank()) {
                rootErrorCategory = classifyErrorCategory(instErr);
            } else {
                rootErrorCategory = "UNKNOWN";
            }
        }

        List<String> facts = new ArrayList<>();
        facts.add(String.format("实例 #%d（%s #%d · %s）状态为 %s，引擎 %s，创建时间 %s，输入 %s 行 / 输出 %s 行。",
                instanceId, taskType, taskId, resolveTaskName(taskType, taskId), instStatus,
                firstNonBlank(asString(inst.get("engine_used")), "LOCAL"),
                formatShanghai(inst.get("created_at")),
                String.valueOf(inst.getOrDefault("input_rows", 0)),
                String.valueOf(inst.getOrDefault("output_rows", 0))));

        List<String> warnings = new ArrayList<>();
        List<Map<String, Object>> evidence = new ArrayList<>();
        if (rootFailedNode != null) {
            facts.add(String.format("首个失败节点：%s（nodeId=%s，算子=%s），错误类别：%s，输入 %s 行 / 输出 %s 行。",
                    rootFailedNode.get("nodeName"),
                    rootFailedNode.get("nodeId"),
                    rootFailedNode.get("operatorKey"),
                    errorCategoryLabel(rootErrorCategory),
                    rootFailedNode.get("inRows"),
                    rootFailedNode.get("outRows")));
            evidence.add(rootFailedNode);
            if (!secondaryFailedNodes.isEmpty()) {
                facts.add(String.format("另有 %d 个后续失败节点。", secondaryFailedNodes.size()));
            }
            if (!downstreamUnexecutedNodes.isEmpty()) {
                facts.add(String.format("受上游失败影响，下游共有 %d 个节点未运行或被跳过。", downstreamUnexecutedNodes.size()));
            }
        } else {
            facts.add(String.format("节点日志共 %d 条（成功 %d 条），未定位到明确的失败节点。", nodeRows.size(), succeededNodeCount));
            warnings.add("未在节点日志中定位到明确失败节点，具体根因保留未知，请在原日志弹窗核对完整节点记录。");
        }

        List<String> possibleCauses = possibleCausesFor(rootErrorCategory, rootFailedNode != null);
        List<String> troubleshootingSteps = troubleshootingStepsFor(rootErrorCategory, rootFailedNode);

        Map<String, Object> source = new LinkedHashMap<>();
        source.put("kind", "task_instance");
        source.put("instanceId", instanceId);
        source.put("taskId", taskId);
        source.put("taskType", taskType);
        source.put("nodeId", rootFailedNode != null ? rootFailedNode.get("nodeId") : "");
        source.put("label", String.format("实例 #%d 节点日志 (%s #%d)", instanceId, taskType, taskId));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tool", "ops.instance");
        out.put("instanceId", instanceId);
        out.put("taskType", taskType);
        out.put("taskId", taskId);
        out.put("taskName", resolveTaskName(taskType, taskId));
        out.put("status", instStatus);
        out.put("engineUsed", firstNonBlank(asString(inst.get("engine_used")), "LOCAL"));
        out.put("createdAt", formatShanghai(inst.get("created_at")));
        out.put("startedAt", formatShanghai(inst.get("started_at")));
        out.put("finishedAt", formatShanghai(inst.get("finished_at")));
        out.put("inputRows", inst.get("input_rows"));
        out.put("outputRows", inst.get("output_rows"));
        out.put("totalNodeCount", nodeRows.size());
        out.put("succeededNodeCount", succeededNodeCount);
        out.put("failedNodeCount", (rootFailedNode == null ? 0 : 1) + secondaryFailedNodes.size());
        out.put("downstreamUnexecutedCount", downstreamUnexecutedNodes.size());
        out.put("errorCategory", rootErrorCategory);
        out.put("errorCategoryLabel", errorCategoryLabel(rootErrorCategory));
        out.put("rootFailedNode", rootFailedNode);
        out.put("secondaryFailedNodes", secondaryFailedNodes);
        out.put("downstreamUnexecutedNodes", downstreamUnexecutedNodes);
        out.put("facts", facts);
        out.put("possibleCauses", possibleCauses);
        out.put("evidence", evidence);
        out.put("troubleshootingSteps", troubleshootingSteps);
        out.put("sources", List.of(source));
        out.put("warnings", warnings);
        return out;
    }

    private Map<String, Object> projectNode(Map<String, Object> row, String errorCategory) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("logId", row.get("id"));
        m.put("nodeId", asString(row.get("node_id")));
        m.put("nodeName", firstNonBlank(asString(row.get("node_name")), asString(row.get("node_id"))));
        m.put("operatorKey", asString(row.get("operator_key")));
        m.put("status", String.valueOf(row.get("status")));
        m.put("inRows", row.get("in_rows"));
        m.put("outRows", row.get("out_rows"));
        m.put("quarantinedRows", row.get("quarantined_rows"));
        m.put("startedAt", formatShanghai(row.get("started_at")));
        m.put("finishedAt", formatShanghai(row.get("finished_at")));
        m.put("errorCategory", errorCategory);
        m.put("errorCategoryLabel", errorCategoryLabel(errorCategory));
        return m;
    }

    private String resolveTaskName(String taskType, long taskId) {
        try {
            String sql = switch (taskType) {
                case "ETL" -> "SELECT name FROM etl_pipeline WHERE id = ?";
                case "SPIDER" -> "SELECT name FROM spider_flow WHERE id = ?";
                case "QUALITY" -> "SELECT name FROM quality_scheme WHERE id = ?";
                default -> null;
            };
            if (sql != null) {
                List<String> names = jdbc.queryForList(sql, String.class, taskId);
                if (!names.isEmpty() && names.get(0) != null && !names.get(0).isBlank()) {
                    return names.get(0);
                }
            }
        } catch (Exception ignored) {
            // fallback to taskType#taskId
        }
        return taskType + "#" + taskId;
    }

    public static Instant parseShanghaiTime(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("缺少时间参数: " + fieldName);
        }
        String s = raw.trim();
        try {
            return OffsetDateTime.parse(s).toInstant();
        } catch (Exception ignored) {
        }
        try {
            return Instant.parse(s);
        } catch (Exception ignored) {
        }
        String normalized = s.replace(' ', 'T');
        try {
            LocalDateTime ldt = LocalDateTime.parse(normalized);
            return ZonedDateTime.of(ldt, INPUT_ZONE).toInstant();
        } catch (Exception e) {
            throw new IllegalArgumentException("时间格式无效(" + fieldName + ")，请使用 ISO-8601 或 yyyy-MM-dd HH:mm:ss");
        }
    }

    public static String normalizeTaskType(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_TASK_TYPES.contains(upper)) {
            throw new IllegalArgumentException("不支持的任务类型: " + raw + "（允许值：ETL / SPIDER / QUALITY）");
        }
        return upper;
    }

    public static String classifyErrorCategory(String rawErrorText) {
        if (rawErrorText == null || rawErrorText.isBlank()) {
            return "UNKNOWN";
        }
        String lower = rawErrorText.toLowerCase(Locale.ROOT);
        if (lower.contains("timeout") || lower.contains("timed out") || lower.contains("超时")) {
            return "TIMEOUT";
        }
        if (lower.contains("connection refused") || lower.contains("connect") || lower.contains("unknownhost")
                || lower.contains("socket") || lower.contains("network") || lower.contains("连接失败")) {
            return "CONNECTION_ERROR";
        }
        if (lower.contains("authentication") || lower.contains("permission denied") || lower.contains("access denied")
                || lower.contains("401") || lower.contains("403") || lower.contains("鉴权")) {
            return "AUTH_ERROR";
        }
        if (lower.contains("outofmemory") || lower.contains("heap space") || lower.contains("oom") || lower.contains("内存不足")) {
            return "RESOURCE_OOM";
        }
        if (lower.contains("column") || lower.contains("syntax error") || lower.contains("relation")
                || lower.contains("does not exist") || lower.contains("schema") || lower.contains("字段不存在")
                || lower.contains("表不存在")) {
            return "SQL_SCHEMA_OR_SYNTAX";
        }
        if (lower.contains("cast") || lower.contains("conversion") || lower.contains("invalid input syntax")
                || lower.contains("null value") || lower.contains("duplicate key") || lower.contains("类型转换")) {
            return "DATA_QUALITY_OR_CAST";
        }
        if (lower.contains("file not found") || lower.contains("nosuchkey") || lower.contains("minio")
                || lower.contains("no such file") || lower.contains("文件不存在")) {
            return "FILE_OR_STORAGE_ERROR";
        }
        return "EXECUTION_ERROR";
    }

    public static String errorCategoryLabel(String category) {
        if (category == null) {
            return "未知错误";
        }
        return switch (category) {
            case "TIMEOUT" -> "执行或连接超时";
            case "CONNECTION_ERROR" -> "网络或数据源连接异常";
            case "AUTH_ERROR" -> "认证或权限不足";
            case "RESOURCE_OOM" -> "内存或计算资源不足";
            case "SQL_SCHEMA_OR_SYNTAX" -> "表结构、字段或 SQL 语法错误";
            case "DATA_QUALITY_OR_CAST" -> "数据类型转换或约束冲突";
            case "FILE_OR_STORAGE_ERROR" -> "文件或对象存储读取失败";
            case "EXECUTION_ERROR" -> "算子或任务执行异常";
            case "NOT_EXECUTED" -> "上游失败导致未执行";
            default -> "未知错误";
        };
    }

    private static List<String> possibleCausesFor(String category, boolean hasRootNode) {
        if (!hasRootNode && "UNKNOWN".equals(category)) {
            return List.of("缺少失败节点日志或异常归类证据，无法确认具体原因。");
        }
        return switch (category) {
            case "CONNECTION_ERROR" -> List.of("目标数据源/外部服务网络不可达或端口未放行。", "数据源连接配置变更或服务短暂重启。");
            case "AUTH_ERROR" -> List.of("数据源账号凭据已失效或缺少目标库/表读写权限。");
            case "TIMEOUT" -> List.of("上游查询或写入耗时超过超时阈值。", "单批数据量过大或并发竞争导致响应变慢。");
            case "SQL_SCHEMA_OR_SYNTAX" -> List.of("上游表结构变更导致引用字段或表名不存在。", "过滤条件或表达式语法与当前执行引擎不兼容。");
            case "DATA_QUALITY_OR_CAST" -> List.of("源数据存在空值、脏格式或主键冲突，触发类型转换或约束失败。");
            case "RESOURCE_OOM" -> List.of("单次处理数据量超过当前节点内存上限或关联倾斜。");
            case "FILE_OR_STORAGE_ERROR" -> List.of("MinIO/本地文件路径不存在、已被清理或格式不匹配。");
            default -> List.of("算子在运行期间抛出业务或引擎异常，建议对照原节点日志核查具体报错位置。");
        };
    }

    private static List<String> troubleshootingStepsFor(String category, Map<String, Object> rootNode) {
        List<String> steps = new ArrayList<>();
        if (rootNode != null) {
            steps.add(String.format("点击下方证据来源打开原节点日志弹窗，优先核对首个失败节点「%s」(%s) 的详细报错。",
                    rootNode.get("nodeName"), rootNode.get("operatorKey")));
        } else {
            steps.add("点击下方证据来源打开原实例日志，核对任务实例状态与节点执行记录。");
        }
        switch (category) {
            case "CONNECTION_ERROR", "AUTH_ERROR" ->
                    steps.add("在「数据源管理」页面测试对应数据源连通性与账号权限，确认无误后再由人工在原页面触发重跑。");
            case "SQL_SCHEMA_OR_SYNTAX", "DATA_QUALITY_OR_CAST" ->
                    steps.add("在离线画布核对失败算子的字段映射、类型转换与过滤表达式，先使用本地预览验证后再保存执行。");
            case "TIMEOUT", "RESOURCE_OOM" ->
                    steps.add("检查输入数据量与分批大小配置，必要时收窄输入范围或切换至 Flink 批引擎。");
            case "FILE_OR_STORAGE_ERROR" ->
                    steps.add("在「非结构化文件」确认目标文件存在且可读，重新核对文件引用。");
            default ->
                    steps.add("结合上下游输入/输出行数核对数据是否在失败节点前已发生异常，排查完成后由人工在原页面决定是否重跑。");
        }
        return steps;
    }

    private static String formatShanghai(Object tsObj) {
        if (tsObj == null) {
            return "";
        }
        if (tsObj instanceof Timestamp ts) {
            return formatShanghaiInstant(ts.toInstant());
        }
        if (tsObj instanceof OffsetDateTime odt) {
            return formatShanghaiInstant(odt.toInstant());
        }
        if (tsObj instanceof Instant inst) {
            return formatShanghaiInstant(inst);
        }
        return String.valueOf(tsObj);
    }

    private static String formatShanghaiInstant(Instant instant) {
        return DISPLAY_FMT.format(instant.atZone(INPUT_ZONE)) + " +08:00";
    }

    private static String asString(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        return b == null ? "" : b;
    }

    public static class InstanceNotFoundException extends RuntimeException {
        public InstanceNotFoundException(String message) {
            super(message);
        }
    }
}
