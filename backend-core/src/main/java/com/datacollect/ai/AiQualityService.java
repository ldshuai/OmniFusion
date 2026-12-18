package com.datacollect.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * S2-B1 / S2-B2 / S2-B3 质量诊断与规则草稿服务。
 * - quality.compare(reportRef, baselineRef?): 本地对比报告聚合指标、分子分母、百分点变化与不可比原因，严禁读取/输出异常行明细
 * - quality.suggest(profileRef, fieldRef): 基于会话内短期画像引用生成经 DqRuleCatalog 强校验的规则草稿，严禁自动保存/试跑/整改
 */
@Service
public class AiQualityService {

    private static final ZoneId DISPLAY_ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DISPLAY_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final long PROFILE_TTL_SECONDS = 1800L;

    public record SanitizedColumnProfile(
            String column,
            String type,
            boolean isPrimaryKey,
            long nullCount,
            double nullRate,
            long distinctCount,
            double distinctRatio,
            Object min,
            Object max,
            Object avg,
            String inferredPattern
    ) {}

    public record SessionProfileSnapshot(
            String profileRef,
            String sessionToken,
            Long datasourceId,
            String tableName,
            long rowCount,
            List<SanitizedColumnProfile> columns,
            String catalogVersion,
            Instant createdAt,
            Instant expiresAt
    ) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final AiQualityRuleValidator ruleValidator;
    private final Clock clock;
    private final ConcurrentHashMap<String, SessionProfileSnapshot> profileCache = new ConcurrentHashMap<>();

    @Autowired
    public AiQualityService(JdbcTemplate jdbc, ObjectMapper objectMapper, AiQualityRuleValidator ruleValidator) {
        this(jdbc, objectMapper, ruleValidator, Clock.systemUTC());
    }

    AiQualityService(JdbcTemplate jdbc, ObjectMapper objectMapper, AiQualityRuleValidator ruleValidator, Clock clock) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.ruleValidator = ruleValidator;
        this.clock = clock;
    }

    /**
     * 登记会话内短期脱敏字段画像引用（不持久化，过期失效）。
     */
    public SessionProfileSnapshot registerSessionProfile(
            String sessionToken,
            Long datasourceId,
            String tableName,
            long rowCount,
            List<Map<String, Object>> rawColumns
    ) {
        if (sessionToken == null || sessionToken.isBlank()) {
            throw new IllegalArgumentException("缺少有效会话");
        }
        if (datasourceId == null || datasourceId <= 0 || tableName == null || tableName.isBlank()) {
            throw new IllegalArgumentException("缺少有效数据源或表名");
        }
        List<SanitizedColumnProfile> sanitized = new ArrayList<>();
        if (rawColumns != null) {
            for (Map<String, Object> c : rawColumns) {
                if (c == null || c.get("column") == null) continue;
                sanitized.add(new SanitizedColumnProfile(
                        String.valueOf(c.get("column")).trim(),
                        String.valueOf(c.getOrDefault("type", "")).trim(),
                        Boolean.TRUE.equals(c.get("isPrimaryKey")),
                        asLong(c.get("nullCount"), 0L),
                        asDouble(c.get("nullRate"), 0.0),
                        asLong(c.get("distinctCount"), 0L),
                        asDouble(c.get("distinctRatio"), 0.0),
                        sanitizeScalar(c.get("min")),
                        sanitizeScalar(c.get("max")),
                        sanitizeScalar(c.get("avg")),
                        sanitizePattern(c.get("inferredPattern"))
                ));
            }
        }
        Instant now = clock.instant();
        String ref = "prof-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        SessionProfileSnapshot snap = new SessionProfileSnapshot(
                ref,
                sessionToken.trim(),
                datasourceId,
                tableName.trim(),
                Math.max(0L, rowCount),
                List.copyOf(sanitized),
                AiQualityRuleValidator.CATALOG_VERSION,
                now,
                now.plusSeconds(PROFILE_TTL_SECONDS)
        );
        profileCache.put(ref, snap);
        return snap;
    }

    public SessionProfileSnapshot getValidProfile(String sessionToken, String profileRef) {
        if (profileRef == null || profileRef.isBlank()) {
            return null;
        }
        SessionProfileSnapshot snap = profileCache.get(profileRef.trim());
        if (snap == null) {
            return null;
        }
        if (clock.instant().isAfter(snap.expiresAt())) {
            profileCache.remove(profileRef.trim());
            return null;
        }
        if (sessionToken != null && !sessionToken.isBlank() && !snap.sessionToken().equals(sessionToken.trim())) {
            return null;
        }
        return snap;
    }

    /**
     * S2-B1: 质量报告对比（仅读取聚合结果，严禁返回异常行明细）。
     */
    public Map<String, Object> compareReport(Long reportId, Long baselineReportId) {
        if (reportId == null || reportId <= 0) {
            throw new IllegalArgumentException("无效的质量报告 ID");
        }
        Map<String, Object> current = loadReportRow(reportId);
        if (current == null) {
            throw new ResourceNotFoundException("质量报告不存在: " + reportId);
        }
        long planId = ((Number) current.get("plan_id")).longValue();
        String planName = resolvePlanName(planId);
        List<Map<String, Object>> currentDetails = parseDetails(current.get("details_json"));

        Map<String, Object> baseline;
        if (baselineReportId != null && baselineReportId > 0) {
            baseline = loadReportRow(baselineReportId);
            if (baseline == null) {
                throw new ResourceNotFoundException("基线质量报告不存在: " + baselineReportId);
            }
        } else {
            baseline = findPreviousReport(planId, reportId, current.get("executed_at"));
        }

        List<String> incomparableReasons = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        List<Map<String, Object>> ruleDiffs = new ArrayList<>();
        boolean comparable = true;
        boolean firstReport = (baseline == null);

        if (firstReport) {
            comparable = false;
            incomparableReasons.add("当前报告为该方案的首份质量报告，暂无历史基线可供横向对比。");
            warnings.add("首份报告仅展示当期聚合命中数与分母，待下次运行后再对比变化趋势。");
            for (Map<String, Object> curRule : currentDetails) {
                ruleDiffs.add(buildSingleRuleSummary(curRule, null, incomparableReasons, warnings));
            }
        } else {
            long basePlanId = ((Number) baseline.get("plan_id")).longValue();
            if (basePlanId != planId) {
                comparable = false;
                incomparableReasons.add(String.format("报告方案不一致（当前方案 #%d，基线方案 #%d），不可直接对比。", planId, basePlanId));
            }
            List<Map<String, Object>> baseDetails = parseDetails(baseline.get("details_json"));

            Map<String, Map<String, Object>> baseByKey = new LinkedHashMap<>();
            for (Map<String, Object> b : baseDetails) {
                baseByKey.put(ruleMatchKey(b), b);
            }
            Set<String> matchedBaseKeys = new LinkedHashSet<>();

            for (Map<String, Object> curRule : currentDetails) {
                String key = ruleMatchKey(curRule);
                Map<String, Object> baseRule = baseByKey.get(key);
                if (baseRule != null) {
                    matchedBaseKeys.add(key);
                    // Check weight / ruleType / config drift
                    Object curWeight = curRule.get("weight");
                    Object baseWeight = baseRule.get("weight");
                    if (curWeight != null && baseWeight != null && !Objects.equals(asDouble(curWeight, 0), asDouble(baseWeight, 0))) {
                        comparable = false;
                        incomparableReasons.add(String.format("规则「%s」权重发生变化（%s -> %s），综合质量分不可直接比较。",
                                curRule.getOrDefault("ruleName", key), baseWeight, curWeight));
                    }
                    Object curMostly = curRule.get("mostly");
                    Object baseMostly = baseRule.get("mostly");
                    if (curMostly != null && baseMostly != null && !Objects.equals(asDouble(curMostly, 1), asDouble(baseMostly, 1))) {
                        comparable = false;
                        incomparableReasons.add(String.format("规则「%s」通过率口径(mostly)变化（%s -> %s），不可同口径比较。",
                                curRule.getOrDefault("ruleName", key), baseMostly, curMostly));
                    }
                } else {
                    comparable = false;
                    incomparableReasons.add(String.format("当期新增或变更了规则「%s」(%s)，与基线规则集合不一致，综合得分不可直接比较。",
                            curRule.getOrDefault("ruleName", key), curRule.getOrDefault("ruleType", "")));
                }
                Map<String, Object> diff = buildSingleRuleSummary(curRule, baseRule, incomparableReasons, warnings);
                if (Boolean.FALSE.equals(diff.get("comparable"))) {
                    comparable = false;
                }
                ruleDiffs.add(diff);
            }

            if (matchedBaseKeys.size() < baseByKey.size()) {
                comparable = false;
                incomparableReasons.add("基线报告中的部分规则在当期已移除或修改，规则集合不一致，综合得分不可直接比较。");
            }
        }

        double curScore = asDouble(current.get("total_score"), 0.0);
        Double baseScore = baseline != null ? asDouble(baseline.get("total_score"), 0.0) : null;
        Double scoreDelta = (comparable && baseScore != null) ? round2(curScore - baseScore) : null;

        List<String> facts = new ArrayList<>();
        facts.add(String.format("当期报告 #%d（方案「%s」#%d，执行时间 %s）综合质量分 %.2f，总检查 %d 行 / 异常 %d 行。",
                reportId, planName, planId, formatShanghai(current.get("executed_at")),
                curScore, asLong(current.get("total_rows"), 0L), asLong(current.get("error_rows"), 0L)));
        if (baseline != null) {
            facts.add(String.format("基线报告 #%d（执行时间 %s）综合质量分 %.2f，总检查 %d 行 / 异常 %d 行。",
                    ((Number) baseline.get("id")).longValue(), formatShanghai(baseline.get("executed_at")),
                    baseScore, asLong(baseline.get("total_rows"), 0L), asLong(baseline.get("error_rows"), 0L)));
        }
        for (Map<String, Object> rd : ruleDiffs) {
            if (Boolean.TRUE.equals(rd.get("comparable")) && rd.get("deltaErrorRows") != null) {
                facts.add(String.format("规则「%s」(%s.%s)：异常 %d/%d → %d/%d（变化 %+d 条，异常率变化 %+.2f 个百分点）。",
                        rd.get("ruleName"), rd.get("tableName"), rd.get("columnName"),
                        rd.get("baselineErrorRows"), rd.get("baselineTotalRows"),
                        rd.get("currentErrorRows"), rd.get("currentTotalRows"),
                        ((Number) rd.get("deltaErrorRows")).longValue(),
                        ((Number) rd.get("deltaErrorRatePctPoints")).doubleValue()));
            }
        }

        List<Map<String, Object>> sources = new ArrayList<>();
        sources.add(Map.of(
                "kind", "quality_report",
                "reportId", reportId,
                "planId", planId,
                "label", String.format("报告 #%d 详情（%s）", reportId, planName)
        ));
        sources.add(Map.of(
                "kind", "quality_errors",
                "reportId", reportId,
                "planId", planId,
                "label", String.format("在原页面查看报告 #%d 异常明细", reportId)
        ));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tool", "quality.compare");
        out.put("reportId", reportId);
        out.put("baselineReportId", baseline != null ? ((Number) baseline.get("id")).longValue() : null);
        out.put("planId", planId);
        out.put("planName", planName);
        out.put("currentExecutedAt", formatShanghai(current.get("executed_at")));
        out.put("baselineExecutedAt", baseline != null ? formatShanghai(baseline.get("executed_at")) : null);
        out.put("firstReport", firstReport);
        out.put("comparable", comparable);
        out.put("incomparableReasons", incomparableReasons);
        out.put("currentTotalScore", curScore);
        out.put("baselineTotalScore", baseScore);
        out.put("scoreDelta", scoreDelta);
        out.put("ruleDiffs", ruleDiffs);
        out.put("facts", facts);
        out.put("sources", sources);
        out.put("warnings", warnings);
        return out;
    }

    /**
     * S2-B2 / S2-B3: 基于会话内短期画像生成经强校验的规则草稿（绝不自动保存、试跑或调用 profiler/apply）。
     */
    public Map<String, Object> suggestRules(String sessionToken, String profileRef, String fieldRef) {
        SessionProfileSnapshot profile = getValidProfile(sessionToken, profileRef);
        if (profile == null) {
            Map<String, Object> emptyOut = new LinkedHashMap<>();
            emptyOut.put("tool", "quality.suggest");
            emptyOut.put("status", "PROFILE_MISSING_OR_EXPIRED");
            emptyOut.put("drafts", List.of());
            emptyOut.put("facts", List.of("未找到当前会话有效的字段画像（可能尚未运行画像分析或引用已过期）。"));
            emptyOut.put("warnings", List.of("请先在质量工作台「智能画像与推荐」选择目标表并执行画像分析，再发起规则建议。"));
            emptyOut.put("sources", List.of());
            return emptyOut;
        }

        if (profile.columns().isEmpty()) {
            Map<String, Object> emptyOut = new LinkedHashMap<>();
            emptyOut.put("tool", "quality.suggest");
            emptyOut.put("status", "EMPTY_PROFILE");
            emptyOut.put("profileRef", profile.profileRef());
            emptyOut.put("drafts", List.of());
            emptyOut.put("facts", List.of("当前画像未包含可用字段统计信息。"));
            emptyOut.put("warnings", List.of("请刷新画像分析或检查目标表是否存在有效字段。"));
            emptyOut.put("sources", List.of());
            return emptyOut;
        }

        String targetField = fieldRef == null ? "" : fieldRef.trim();
        List<SanitizedColumnProfile> matchedCols = new ArrayList<>();
        for (SanitizedColumnProfile col : profile.columns()) {
            if (targetField.isEmpty() || col.column().equalsIgnoreCase(targetField)) {
                matchedCols.add(col);
            }
        }
        if (matchedCols.isEmpty()) {
            throw new IllegalArgumentException("字段 " + targetField + " 不在当前画像结果中，请刷新画像后重试");
        }

        List<Map<String, Object>> drafts = new ArrayList<>();
        List<String> facts = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        for (SanitizedColumnProfile col : matchedCols) {
            facts.add(String.format("字段 %s（类型 %s，空值率 %.2f%%，唯一率 %.2f%%，总行数 %d）",
                    col.column(), col.type(), col.nullRate() * 100.0, col.distinctRatio() * 100.0, profile.rowCount()));

            // 1. NOT_NULL draft
            if (col.isPrimaryKey() || col.nullRate() <= 0.05) {
                double mostly = col.nullRate() == 0.0 ? 1.0 : round2(Math.max(0.9, 1.0 - col.nullRate() - 0.02));
                String kind = col.isPrimaryKey() ? "BUSINESS_STANDARD_HINT" : "PROFILE_INFERRED";
                String basis = col.isPrimaryKey()
                        ? "主键字段按数据规范应满足非空约束（强制业务标准提示）。"
                        : String.format("基于当前画像（共 %d 行，空值率 %.2f%%）推断建议阈值，不等同于强制业务标准，请结合业务口径确认。", profile.rowCount(), col.nullRate() * 100.0);
                addValidatedDraft(drafts, profile, col.column(), Map.of(
                        "name", col.column() + " 非空校验草稿",
                        "ruleType", "NOT_NULL",
                        "severity", col.isPrimaryKey() ? "CRITICAL" : "WARN",
                        "mostly", mostly,
                        "alertThreshold", col.nullRate() == 0.0 ? 0.0 : round2(Math.min(100.0, (col.nullRate() + 0.05) * 100.0)),
                        "description", "由 AI 助手基于字段画像生成的非空校验草稿",
                        "config", Map.of("allowWhitespace", false),
                        "basis", basis,
                        "suggestionKind", kind,
                        "warnings", List.of("阈值基于当前表画像推断，确认前请在新建抽屉中手动试跑验证。")
                ));
            }

            // 2. UNIQUE draft for PK or high-distinct non-numeric
            if (col.isPrimaryKey() || (profile.rowCount() >= 5 && col.distinctRatio() >= 0.999 && col.nullRate() == 0.0 && !isNumericType(col.type()))) {
                addValidatedDraft(drafts, profile, col.column(), Map.of(
                        "name", col.column() + " 唯一性校验草稿",
                        "ruleType", "UNIQUE",
                        "severity", col.isPrimaryKey() ? "CRITICAL" : "WARN",
                        "mostly", 1.0,
                        "alertThreshold", 0.0,
                        "description", "由 AI 助手基于字段画像生成的唯一性校验草稿",
                        "config", Map.of("ignoreNull", !col.isPrimaryKey()),
                        "basis", col.isPrimaryKey() ? "主键列必须保持全局唯一（业务标准）。" : "画像显示当前唯一率接近 100%，疑似业务唯一编码（画像推断，需业务确认）。",
                        "suggestionKind", col.isPrimaryKey() ? "BUSINESS_STANDARD_HINT" : "PROFILE_INFERRED",
                        "warnings", List.of("若该字段在业务上允许重复，请勿应用此规则。")
                ));
            }

            // 3. RANGE draft for numeric columns with min/max
            if (isNumericType(col.type()) && !col.isPrimaryKey() && col.min() != null && col.max() != null) {
                Double minV = asDoubleObj(col.min());
                Double maxV = asDoubleObj(col.max());
                if (minV != null && maxV != null && minV <= maxV) {
                    double span = Math.max(1.0, maxV - minV);
                    double recMin = minV >= 0 ? Math.max(0.0, round2(minV - span * 0.1)) : round2(minV - span * 0.1);
                    double recMax = round2(maxV + span * 0.1);
                    addValidatedDraft(drafts, profile, col.column(), Map.of(
                            "name", col.column() + " 数值区间校验草稿",
                            "ruleType", "RANGE",
                            "severity", "WARN",
                            "mostly", 1.0,
                            "alertThreshold", 5.0,
                            "description", "由 AI 助手基于字段画像极值放宽 10% 生成的区间校验草稿",
                            "config", Map.of("min", recMin, "max", recMax, "inclusive", true),
                            "basis", String.format("画像实测极值 [%.2f, %.2f]（均值 %s），向外放宽 10%% 作为参考区间；属于画像统计建议而非强制业务上限。", minV, maxV, col.avg()),
                            "suggestionKind", "PROFILE_INFERRED",
                            "warnings", List.of("若业务存在明确物理/法规上下限，请以业务标准覆盖此处建议值。")
                    ));
                }
            }

            // 4. EMAIL draft if inferredPattern == EMAIL
            if ("EMAIL".equalsIgnoreCase(col.inferredPattern())) {
                addValidatedDraft(drafts, profile, col.column(), Map.of(
                        "name", col.column() + " 邮箱格式校验草稿",
                        "ruleType", "EMAIL",
                        "severity", "WARN",
                        "mostly", 0.98,
                        "alertThreshold", 2.0,
                        "description", "由 AI 助手基于字段格式模式推断生成的邮箱校验草稿",
                        "config", Map.of("ignoreNull", col.nullRate() > 0),
                        "basis", "画像识别该列符合电子邮箱格式特征（画像推断）。",
                        "suggestionKind", "PROFILE_INFERRED",
                        "warnings", List.of("请通过抽屉试跑验证是否存在特殊格式。")
                ));
            }

            if (drafts.size() >= 6) {
                break;
            }
        }

        if (drafts.isEmpty()) {
            warnings.add("当前字段特征不足以生成高置信度规则草稿，请结合业务口径在规则抽屉手工配置。");
        } else {
            warnings.add("所有草稿均绑定当前画像引用与目录版本，确认后仅填入「新建规则」抽屉，不会覆盖已有规则或自动试跑/保存。");
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tool", "quality.suggest");
        out.put("status", "OK");
        out.put("profileRef", profile.profileRef());
        out.put("datasourceId", profile.datasourceId());
        out.put("tableName", profile.tableName());
        out.put("fieldName", targetField);
        out.put("catalogVersion", profile.catalogVersion());
        out.put("expiresAt", profile.expiresAt().toString());
        out.put("drafts", drafts);
        out.put("facts", facts);
        out.put("warnings", warnings);
        out.put("sources", List.of(Map.of(
                "kind", "quality_profile",
                "datasourceId", profile.datasourceId(),
                "tableName", profile.tableName(),
                "profileRef", profile.profileRef(),
                "label", String.format("字段画像：%s (%d 行)", profile.tableName(), profile.rowCount())
        )));
        return out;
    }

    private void addValidatedDraft(
            List<Map<String, Object>> drafts,
            SessionProfileSnapshot profile,
            String fieldName,
            Map<String, Object> candidate
    ) {
        AiQualityRuleValidator.ValidationOutcome outcome = ruleValidator.validateDraft(candidate);
        if (!outcome.valid()) {
            return;
        }
        Map<String, Object> normalized = new LinkedHashMap<>(outcome.normalizedDraft());
        normalized.put("draftId", "qdraft-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        normalized.put("profileRef", profile.profileRef());
        normalized.put("datasourceId", profile.datasourceId());
        normalized.put("tableName", profile.tableName());
        normalized.put("fieldName", fieldName);
        drafts.add(normalized);
    }

    private Map<String, Object> buildSingleRuleSummary(
            Map<String, Object> curRule,
            Map<String, Object> baseRule,
            List<String> incomparableReasons,
            List<String> warnings
    ) {
        long curTotal = asLong(curRule.get("totalRows"), 0L);
        long curErr = asLong(curRule.get("errorRows"), 0L);
        Double curErrRatePct = curTotal > 0 ? round2((curErr * 100.0) / curTotal) : null;

        Map<String, Object> item = new LinkedHashMap<>();
        item.put("ruleId", curRule.get("ruleId"));
        item.put("ruleName", curRule.getOrDefault("ruleName", ""));
        item.put("ruleType", curRule.getOrDefault("ruleType", ""));
        item.put("tableName", curRule.getOrDefault("tableName", ""));
        item.put("columnName", curRule.getOrDefault("columnName", ""));
        item.put("currentErrorRows", curErr);
        item.put("currentTotalRows", curTotal);
        item.put("currentErrorRatePct", curErrRatePct);

        boolean ruleComparable = (baseRule != null);
        if (curTotal <= 0) {
            ruleComparable = false;
            incomparableReasons.add(String.format("规则「%s」当期缺少有效检查分母(totalRows=%d)，无法计算异常率变化。",
                    curRule.getOrDefault("ruleName", ""), curTotal));
        }

        if (baseRule != null) {
            long baseTotal = asLong(baseRule.get("totalRows"), 0L);
            long baseErr = asLong(baseRule.get("errorRows"), 0L);
            Double baseErrRatePct = baseTotal > 0 ? round2((baseErr * 100.0) / baseTotal) : null;
            item.put("baselineErrorRows", baseErr);
            item.put("baselineTotalRows", baseTotal);
            item.put("baselineErrorRatePct", baseErrRatePct);

            if (baseTotal <= 0) {
                ruleComparable = false;
                incomparableReasons.add(String.format("规则「%s」基线缺少有效检查分母(totalRows=%d)，无法计算异常率变化。",
                        curRule.getOrDefault("ruleName", ""), baseTotal));
            } else if (curTotal > 0) {
                item.put("deltaErrorRows", curErr - baseErr);
                item.put("deltaErrorRatePctPoints", round2(curErrRatePct - baseErrRatePct));
                if (Math.abs(curTotal - baseTotal) > Math.max(10L, baseTotal * 0.2)) {
                    warnings.add(String.format("规则「%s」样本量口径变化显著（基线 %d 行 → 当期 %d 行），解读变化时请注意样本基数。",
                            curRule.getOrDefault("ruleName", ""), baseTotal, curTotal));
                }
            }
        }
        item.put("comparable", ruleComparable);
        return item;
    }

    private Map<String, Object> loadReportRow(Long reportId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, plan_id, instance_id, total_score, total_rows, error_rows, details_json, executed_at, status "
                        + "FROM dq_report WHERE id = ?",
                reportId
        );
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<String, Object> findPreviousReport(long planId, long currentReportId, Object currentExecutedAt) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, plan_id, instance_id, total_score, total_rows, error_rows, details_json, executed_at, status "
                        + "FROM dq_report WHERE plan_id = ? AND id <> ? AND executed_at <= ? "
                        + "ORDER BY executed_at DESC, id DESC LIMIT 1",
                planId, currentReportId, currentExecutedAt
        );
        return rows.isEmpty() ? null : rows.get(0);
    }

    private String resolvePlanName(long planId) {
        try {
            List<String> names = jdbc.queryForList("SELECT name FROM dq_plan WHERE id = ?", String.class, planId);
            if (!names.isEmpty() && names.get(0) != null) return names.get(0);
        } catch (Exception ignored) {
        }
        return "质检方案#" + planId;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> parseDetails(Object detailsObj) {
        if (detailsObj == null) return List.of();
        try {
            String raw = detailsObj.toString();
            JsonNode node = objectMapper.readTree(raw);
            if (!node.isArray()) return List.of();
            List<Map<String, Object>> list = new ArrayList<>();
            for (JsonNode item : node) {
                Map<String, Object> m = objectMapper.convertValue(item, Map.class);
                // Strip any potential raw message that could leak data samples; keep only aggregate metadata
                m.remove("sampleRows");
                m.remove("badValues");
                m.remove("rowSnapshot");
                list.add(m);
            }
            return list;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String ruleMatchKey(Map<String, Object> rule) {
        return String.valueOf(rule.getOrDefault("ruleId", "")) + "|"
                + String.valueOf(rule.getOrDefault("tableName", "")) + "|"
                + String.valueOf(rule.getOrDefault("columnName", "")) + "|"
                + String.valueOf(rule.getOrDefault("ruleType", ""));
    }

    private static boolean isNumericType(String type) {
        if (type == null) return false;
        String u = type.toUpperCase(Locale.ROOT);
        return u.contains("INT") || u.contains("NUMERIC") || u.contains("DECIMAL")
                || u.contains("FLOAT") || u.contains("DOUBLE") || u.contains("REAL") || u.contains("NUMBER");
    }

    private static Object sanitizeScalar(Object val) {
        if (val == null) return null;
        if (val instanceof Number || val instanceof Boolean) return val;
        String s = String.valueOf(val).trim();
        return s.length() > 48 ? s.substring(0, 48) : s;
    }

    private static String sanitizePattern(Object val) {
        if (val == null) return "";
        String s = String.valueOf(val).trim().toUpperCase(Locale.ROOT);
        return Set.of("EMAIL", "PHONE", "UUID", "DATE", "URL", "NUMERIC", "CODE", "NONE", "").contains(s) ? s : "OTHER";
    }

    private static long asLong(Object val, long def) {
        if (val == null) return def;
        if (val instanceof Number n) return n.longValue();
        try { return Long.parseLong(String.valueOf(val).trim()); } catch (Exception e) { return def; }
    }

    private static double asDouble(Object val, double def) {
        Double d = asDoubleObj(val);
        return d == null ? def : d;
    }

    private static Double asDoubleObj(Object val) {
        if (val == null) return null;
        if (val instanceof Number n) return n.doubleValue();
        try { return Double.parseDouble(String.valueOf(val).trim()); } catch (Exception e) { return null; }
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static String formatShanghai(Object tsObj) {
        if (tsObj == null) return "";
        if (tsObj instanceof Timestamp ts) {
            return DISPLAY_FMT.format(ts.toInstant().atZone(DISPLAY_ZONE)) + " +08:00";
        }
        return String.valueOf(tsObj);
    }

    public static class ResourceNotFoundException extends RuntimeException {
        public ResourceNotFoundException(String message) {
            super(message);
        }
    }
}
