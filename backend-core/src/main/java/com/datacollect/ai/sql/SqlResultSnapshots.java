package com.datacollect.ai.sql;

import com.datacollect.governance.mcp.ToolRegistry;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * 轻量只读 SQL 查询结果快照服务：
 * - 穿透 DeerFlow sql-analyst 子智能体边界，按 run_id 持久化前 200 行脱敏结果与 chartHint；
 * - 与正式 MinIO 交付产物（ai_sql_artifact）隔离，避免探查类查询污染右侧“会话产物”清单。
 */
@Service
public class SqlResultSnapshots {

    private static final Logger log = LoggerFactory.getLogger(SqlResultSnapshots.class);
    private static final int MAX_SNAPSHOT_ROWS = 200;
    private static final int MAX_SNAPSHOTS_PER_RUN = 5;

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public SqlResultSnapshots(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /**
     * 在当前有效运行上下文中自动落库只读查询快照（失败静默降级，不影响主查询返回）。
     */
    public Optional<Map<String, Object>> recordIfApplicable(
            ToolRegistry.ToolCallContext ctx,
            Long datasourceId,
            String datasourceName,
            ReadOnlySqlExecutor.SqlQueryResult qr,
            Map<String, Object> chartHint
    ) {
        if (ctx == null || ctx.ownerId() == null || qr == null || qr.rowCount() <= 0) {
            return Optional.empty();
        }
        if (isExplainQuery(qr.executedSql())) {
            return Optional.empty();
        }
        UUID runId = parseUuid(ctx.requestId());
        UUID conversationId = parseUuid(ctx.scopeRef());
        if (runId == null || conversationId == null) {
            return Optional.empty();
        }

        try {
            Boolean validRun = jdbc.queryForObject("""
                    SELECT EXISTS(
                        SELECT 1 FROM ai_run r
                        JOIN ai_conversation c ON c.id = r.conversation_id
                        WHERE r.id = ? AND c.id = ? AND c.owner_id = ? AND c.deleted_at IS NULL
                    )
                    """, Boolean.class, runId, conversationId, ctx.ownerId());
            if (!Boolean.TRUE.equals(validRun)) {
                return Optional.empty();
            }

            List<Map<String, Object>> cappedRows = qr.rows().size() > MAX_SNAPSHOT_ROWS
                    ? qr.rows().subList(0, MAX_SNAPSHOT_ROWS)
                    : qr.rows();
            boolean effectiveTruncated = qr.truncated() || qr.rows().size() > MAX_SNAPSHOT_ROWS;
            boolean exploratory = Boolean.TRUE.equals(chartHint.get("exploratory"));

            UUID snapshotId = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO ai_sql_result_snapshot (
                        snapshot_id, owner_id, conversation_id, run_id,
                        datasource_id, datasource_name, dialect, executed_sql,
                        columns_json, rows_json, chart_hint_json,
                        row_count, truncated, exploratory, elapsed_ms,
                        redacted_columns, notices_json
                    ) VALUES (
                        ?, ?, ?, ?,
                        ?, ?, ?, ?,
                        ?::jsonb, ?::jsonb, ?::jsonb,
                        ?, ?, ?, ?,
                        ?::jsonb, ?::jsonb
                    )
                    """,
                    snapshotId, ctx.ownerId(), conversationId, runId,
                    datasourceId == null ? 0L : datasourceId,
                    datasourceName == null ? "" : datasourceName,
                    qr.dialect() == null ? "" : qr.dialect(),
                    qr.executedSql(),
                    toJson(mapper, qr.columns()),
                    toJson(mapper, cappedRows),
                    toJson(mapper, chartHint),
                    cappedRows.size(),
                    effectiveTruncated,
                    exploratory,
                    qr.elapsedMs(),
                    toJson(mapper, qr.redactedColumns()),
                    toJson(mapper, qr.notices())
            );

            // 单次运行最多保留最近 MAX_SNAPSHOTS_PER_RUN 条，避免多轮探查堆积
            jdbc.update("""
                    DELETE FROM ai_sql_result_snapshot
                    WHERE run_id = ? AND snapshot_id NOT IN (
                        SELECT snapshot_id FROM ai_sql_result_snapshot
                        WHERE run_id = ?
                        ORDER BY created_at DESC, snapshot_id DESC
                        LIMIT ?
                    )
                    """, runId, runId, MAX_SNAPSHOTS_PER_RUN);

            Map<String, Object> snap = new LinkedHashMap<>();
            snap.put("snapshotId", snapshotId.toString());
            snap.put("datasourceId", datasourceId);
            snap.put("datasourceName", datasourceName == null ? "" : datasourceName);
            snap.put("dialect", qr.dialect());
            snap.put("executedSql", qr.executedSql());
            snap.put("columns", qr.columns());
            snap.put("rows", cappedRows);
            snap.put("chartHint", chartHint);
            snap.put("rowCount", cappedRows.size());
            snap.put("truncated", effectiveTruncated);
            snap.put("exploratory", exploratory);
            snap.put("elapsedMs", qr.elapsedMs());
            snap.put("redactedColumns", qr.redactedColumns());
            snap.put("notices", qr.notices());
            return Optional.of(snap);
        } catch (Exception e) {
            log.debug("Skip recording SQL result snapshot: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 在运行完成写入助手消息时，将该 run 产生的快照绑定至 answerId 并返回用于实时 SSE 推送。
     */
    public static List<Map<String, Object>> bindToMessage(
            JdbcTemplate jdbc,
            ObjectMapper mapper,
            UUID runId,
            UUID messageId
    ) {
        if (jdbc == null || runId == null || messageId == null) return List.of();
        try {
            jdbc.update(
                    "UPDATE ai_sql_result_snapshot SET message_id = ? WHERE run_id = ? AND message_id IS NULL",
                    messageId, runId
            );
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT snapshot_id, datasource_id, datasource_name, dialect, executed_sql,
                           columns_json, rows_json, chart_hint_json,
                           row_count, truncated, exploratory, elapsed_ms,
                           redacted_columns, notices_json, created_at
                    FROM ai_sql_result_snapshot
                    WHERE run_id = ?
                    ORDER BY created_at ASC, snapshot_id ASC
                    """, runId);
            List<Map<String, Object>> out = new ArrayList<>(rows.size());
            for (Map<String, Object> r : rows) {
                out.add(rowToDto(r, mapper));
            }
            return out;
        } catch (Exception e) {
            // 兼容尚未执行 V31 迁移或精简测试库
            return List.of();
        }
    }

    /**
     * 批量加载消息页关联的 SQL 结果快照（按 messageId 分组）。
     */
    public static Map<String, List<Map<String, Object>>> forMessages(
            JdbcTemplate jdbc,
            ObjectMapper mapper,
            long ownerId,
            Collection<UUID> messageIds
    ) {
        if (jdbc == null || messageIds == null || messageIds.isEmpty()) return Map.of();
        try {
            String placeholders = String.join(",", Collections.nCopies(messageIds.size(), "?"));
            List<Object> params = new ArrayList<>(messageIds.size() + 1);
            params.add(ownerId);
            params.addAll(messageIds);

            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT message_id, snapshot_id, datasource_id, datasource_name, dialect, executed_sql, " +
                    "columns_json, rows_json, chart_hint_json, " +
                    "row_count, truncated, exploratory, elapsed_ms, " +
                    "redacted_columns, notices_json, created_at " +
                    "FROM ai_sql_result_snapshot " +
                    "WHERE owner_id = ? AND message_id IN (" + placeholders + ") " +
                    "ORDER BY created_at ASC, snapshot_id ASC",
                    params.toArray()
            );

            Map<String, List<Map<String, Object>>> grouped = new HashMap<>();
            for (Map<String, Object> r : rows) {
                Object mid = r.get("message_id");
                if (mid == null) continue;
                grouped.computeIfAbsent(mid.toString(), k -> new ArrayList<>())
                        .add(rowToDto(r, mapper));
            }
            return grouped;
        } catch (Exception e) {
            return Map.of();
        }
    }

    /**
     * 按归属权鉴权查询单条 SQL 结果快照。
     */
    public Optional<Map<String, Object>> findOwned(long ownerId, UUID snapshotId) {
        if (snapshotId == null) return Optional.empty();
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT s.snapshot_id, s.datasource_id, s.datasource_name, s.dialect, s.executed_sql,
                           s.columns_json, s.rows_json, s.chart_hint_json,
                           s.row_count, s.truncated, s.exploratory, s.elapsed_ms,
                           s.redacted_columns, s.notices_json, s.created_at
                    FROM ai_sql_result_snapshot s
                    JOIN ai_conversation c ON c.id = s.conversation_id
                    WHERE s.snapshot_id = ? AND s.owner_id = ? AND c.owner_id = ? AND c.deleted_at IS NULL
                    """, snapshotId, ownerId, ownerId);
            if (rows.size() != 1) return Optional.empty();
            return Optional.of(rowToDto(rows.get(0), mapper));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private static Map<String, Object> rowToDto(Map<String, Object> r, ObjectMapper mapper) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("snapshotId", String.valueOf(r.get("snapshot_id")));
        m.put("datasourceId", r.get("datasource_id"));
        m.put("datasourceName", r.get("datasource_name") == null ? "" : String.valueOf(r.get("datasource_name")));
        m.put("dialect", r.get("dialect") == null ? "" : String.valueOf(r.get("dialect")));
        m.put("executedSql", r.get("executed_sql") == null ? "" : String.valueOf(r.get("executed_sql")));
        m.put("columns", parseJsonList(mapper, r.get("columns_json")));
        m.put("rows", parseJsonList(mapper, r.get("rows_json")));
        m.put("chartHint", parseJsonMap(mapper, r.get("chart_hint_json")));
        m.put("rowCount", r.get("row_count") instanceof Number n ? n.intValue() : 0);
        m.put("truncated", Boolean.TRUE.equals(r.get("truncated")));
        m.put("exploratory", Boolean.TRUE.equals(r.get("exploratory")));
        m.put("elapsedMs", r.get("elapsed_ms") instanceof Number n ? n.longValue() : 0L);
        m.put("redactedColumns", parseJsonStringList(mapper, r.get("redacted_columns")));
        m.put("notices", parseJsonStringList(mapper, r.get("notices_json")));
        m.put("createdAt", r.get("created_at") == null ? "" : r.get("created_at").toString());
        return m;
    }

    private static boolean isExplainQuery(String sql) {
        return sql != null && sql.trim().toUpperCase(Locale.ROOT).startsWith("EXPLAIN");
    }

    private static UUID parseUuid(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return UUID.fromString(raw.trim());
        } catch (Exception e) {
            return null;
        }
    }

    private static String toJson(ObjectMapper mapper, Object val) {
        try {
            return mapper.writeValueAsString(val == null ? List.of() : val);
        } catch (Exception e) {
            return "[]";
        }
    }

    private static List<Map<String, Object>> parseJsonList(ObjectMapper mapper, Object raw) {
        if (raw == null) return List.of();
        try {
            return mapper.readValue(String.valueOf(raw), new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private static List<String> parseJsonStringList(ObjectMapper mapper, Object raw) {
        if (raw == null) return List.of();
        try {
            return mapper.readValue(String.valueOf(raw), new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private static Map<String, Object> parseJsonMap(ObjectMapper mapper, Object raw) {
        if (raw == null) return Map.of();
        try {
            return mapper.readValue(String.valueOf(raw), new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }
}
