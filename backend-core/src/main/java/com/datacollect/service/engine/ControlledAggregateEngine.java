package com.datacollect.service.engine;

import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceService;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * S3-B3 受控服务端全量聚合引擎（仅支持 WIZARD 单表模式）。
 * - 列名与表名全部来自服务端白名单映射并通过 SAFE_IDENT 校验
 * - 过滤条件值全部参数化绑定，绝不执行模型拼接 SQL
 * - 严禁聚合当前分页或返回原始明细 records
 * - 执行小组抑制与防总计反推策略
 */
@Component
public class ControlledAggregateEngine {

    private static final Pattern SAFE_IDENT = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*$");
    private static final Set<String> ALLOWED_AGG_FNS = Set.of("COUNT", "COUNT_DISTINCT", "SUM", "AVG", "MIN", "MAX");
    private static final Set<String> ALLOWED_OPS = Set.of("EQ", "NEQ", "GT", "GTE", "LT", "LTE", "IN");

    public record FilterClause(String column, String op, Object value) {}

    public record AggregateSpec(
            Long datasourceId,
            String tableName,
            String apiMode,
            int timeoutSec,
            String aggFn,
            String measureColumn,
            String groupByColumn,
            String nullPolicy,        // EXCLUDE | INCLUDE_AS_UNKNOWN
            List<FilterClause> filters,
            int maxGroups,
            int minGroupThreshold
    ) {}

    public record GroupBucket(String label, double value) {}

    public record AggregateResult(
            List<GroupBucket> groups,
            Double total,
            boolean totalSuppressed,
            int suppressedGroupCount,
            boolean truncated,
            int totalGroupsBeforeTruncation,
            long latencyMs
    ) {}

    private final DataSourceService dataSourceService;

    public ControlledAggregateEngine(DataSourceService dataSourceService) {
        this.dataSourceService = dataSourceService;
    }

    @SuppressWarnings("unchecked")
    public AggregateResult execute(AggregateSpec spec) {
        long t0 = System.currentTimeMillis();
        if (spec == null) {
            throw new BusinessException(400, "聚合参数不能为空");
        }
        String mode = spec.apiMode() == null ? "" : spec.apiMode().trim().toUpperCase(Locale.ROOT);
        if (!"WIZARD".equals(mode)) {
            throw new BusinessException(422, "该数据服务为复杂模板模式(" + mode + ")，无法保持原服务过滤与脱敏约束，暂不支持受控聚合");
        }
        if (spec.datasourceId() == null || spec.datasourceId() <= 0) {
            throw new BusinessException(400, "服务未绑定有效数据源");
        }
        String table = requireSafeIdent(spec.tableName(), "tableName");
        String aggFn = spec.aggFn() == null ? "" : spec.aggFn().trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_AGG_FNS.contains(aggFn)) {
            throw new BusinessException(400, "不支持的聚合函数: " + spec.aggFn());
        }

        String aggExpr;
        if ("COUNT".equals(aggFn) && (spec.measureColumn() == null || spec.measureColumn().isBlank() || "*".equals(spec.measureColumn().trim()))) {
            aggExpr = "COUNT(*)";
        } else {
            String col = requireSafeIdent(spec.measureColumn(), "measureColumn");
            aggExpr = switch (aggFn) {
                case "COUNT" -> "COUNT(\"" + col + "\")";
                case "COUNT_DISTINCT" -> "COUNT(DISTINCT \"" + col + "\")";
                case "SUM" -> "SUM(\"" + col + "\")";
                case "AVG" -> "AVG(\"" + col + "\")";
                case "MIN" -> "MIN(\"" + col + "\")";
                case "MAX" -> "MAX(\"" + col + "\")";
                default -> throw new BusinessException(400, "不支持的聚合函数: " + aggFn);
            };
        }

        String groupCol = (spec.groupByColumn() != null && !spec.groupByColumn().isBlank())
                ? requireSafeIdent(spec.groupByColumn(), "groupByColumn")
                : null;
        String nullPolicy = (spec.nullPolicy() == null || spec.nullPolicy().isBlank())
                ? "EXCLUDE"
                : spec.nullPolicy().trim().toUpperCase(Locale.ROOT);

        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> params = new ArrayList<>();

        if (groupCol != null && "EXCLUDE".equals(nullPolicy)) {
            where.append(" AND \"").append(groupCol).append("\" IS NOT NULL")
                    .append(" AND TRIM(CAST(\"").append(groupCol).append("\" AS TEXT)) <> ''");
        }

        if (spec.filters() != null) {
            for (FilterClause f : spec.filters()) {
                if (f == null) continue;
                String fCol = requireSafeIdent(f.column(), "filter.column");
                String op = f.op() == null ? "EQ" : f.op().trim().toUpperCase(Locale.ROOT);
                if (!ALLOWED_OPS.contains(op)) {
                    throw new BusinessException(400, "不支持的过滤操作符: " + op);
                }
                if ("IN".equals(op)) {
                    if (!(f.value() instanceof List<?> list) || list.isEmpty()) {
                        throw new BusinessException(400, "IN 过滤条件必须为非空列表");
                    }
                    StringBuilder placeholders = new StringBuilder();
                    for (int i = 0; i < list.size(); i++) {
                        if (i > 0) placeholders.append(", ");
                        placeholders.append("?");
                        params.add(list.get(i));
                    }
                    where.append(" AND \"").append(fCol).append("\" IN (").append(placeholders).append(")");
                } else {
                    String sqlOp = switch (op) {
                        case "EQ" -> "=";
                        case "NEQ" -> "<>";
                        case "GT" -> ">";
                        case "GTE" -> ">=";
                        case "LT" -> "<";
                        case "LTE" -> "<=";
                        default -> throw new BusinessException(400, "不支持的过滤操作符: " + op);
                    };
                    where.append(" AND \"").append(fCol).append("\" ").append(sqlOp).append(" ?");
                    params.add(f.value());
                }
            }
        }

        String sql;
        if (groupCol != null) {
            String grpExpr = "INCLUDE_AS_UNKNOWN".equals(nullPolicy)
                    ? "COALESCE(NULLIF(TRIM(CAST(\"" + groupCol + "\" AS TEXT)), ''), '未知')"
                    : "TRIM(CAST(\"" + groupCol + "\" AS TEXT))";
            sql = "SELECT " + grpExpr + " AS grp_label, " + aggExpr + " AS agg_val FROM \"" + table + "\""
                    + where
                    + " GROUP BY " + grpExpr
                    + " ORDER BY agg_val DESC, grp_label ASC";
        } else {
            sql = "SELECT '全部' AS grp_label, " + aggExpr + " AS agg_val FROM \"" + table + "\"" + where;
        }

        int timeoutSec = Math.max(5, Math.min(spec.timeoutSec(), 60));
        Map<String, Object> queryRes = dataSourceService.executeParameterizedQuery(spec.datasourceId(), sql, params, timeoutSec);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) queryRes.getOrDefault("rows", List.of());

        int minThreshold = Math.max(1, spec.minGroupThreshold());
        int maxGroups = Math.max(1, Math.min(spec.maxGroups(), 100));

        List<GroupBucket> visible = new ArrayList<>();
        int suppressedCount = 0;
        double sumAllVisible = 0.0;

        for (Map<String, Object> row : rows) {
            String label = row.get("grp_label") == null ? "未知" : String.valueOf(row.get("grp_label"));
            double val = toDouble(row.get("agg_val"));
            if (val < minThreshold) {
                suppressedCount++;
                continue;
            }
            visible.add(new GroupBucket(label, val));
            sumAllVisible += val;
        }

        int totalBeforeTruncation = visible.size();
        boolean truncated = totalBeforeTruncation > maxGroups;
        List<GroupBucket> finalGroups = truncated ? new ArrayList<>(visible.subList(0, maxGroups)) : visible;

        // S3-B4: 当存在受抑制小组或截断时，不返回可反推隐藏分组的 total
        boolean totalSuppressed = suppressedCount > 0 || truncated;
        Double total = totalSuppressed ? null : sumAllVisible;

        return new AggregateResult(
                finalGroups,
                total,
                totalSuppressed,
                suppressedCount,
                truncated,
                totalBeforeTruncation,
                System.currentTimeMillis() - t0
        );
    }

    static String requireSafeIdent(String ident, String fieldName) {
        if (ident == null || ident.isBlank() || !SAFE_IDENT.matcher(ident.trim()).matches()) {
            throw new BusinessException(400, "非法标识符 (" + fieldName + ")");
        }
        return ident.trim();
    }

    private static double toDouble(Object v) {
        if (v == null) return 0.0;
        if (v instanceof Number n) return n.doubleValue();
        try {
            return Double.parseDouble(String.valueOf(v).trim());
        } catch (Exception e) {
            return 0.0;
        }
    }
}
