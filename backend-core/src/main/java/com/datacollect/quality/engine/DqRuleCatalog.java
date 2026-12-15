package com.datacollect.quality.engine;

import java.util.*;

/**
 * 23 类内置关系型数据质量规则与高级断言目录（20 类阶段一原生/高级断言 + 3 类阶段二历史漂移断言）
 */
public final class DqRuleCatalog {

    public record ParamSpec(
            String key,
            String label,
            String type,       // string / number / boolean / select / tags / sql
            boolean required,
            Object defaultValue,
            List<String> options,
            String placeholder
    ) {}

    public record RuleTypeMeta(
            String ruleType,
            String name,
            String category,      // BASIC / CROSS_COLUMN / SCHEMA / STAT / DRIFT
            String categoryLabel,
            String ruleLevel,     // COLUMN / CROSS_COLUMN / TABLE / SCHEMA / STAT / DRIFT
            boolean needsColumn,
            boolean supportsRowSample,
            String description,
            List<ParamSpec> params
    ) {}

    private static final List<RuleTypeMeta> CATALOG = List.of(
            // 一、基础行级（8类）
            new RuleTypeMeta("NOT_NULL", "空值检查", "BASIC", "基础行级", "COLUMN", true, true,
                    "检查字段值是否为空（可选校验纯空白字符串）",
                    List.of(new ParamSpec("allowWhitespace", "允许纯空白字符串", "boolean", false, false, List.of(), ""))),
            new RuleTypeMeta("RANGE", "数值区间检查", "BASIC", "基础行级", "COLUMN", true, true,
                    "校验数值字段落在指定上下限区间内",
                    List.of(
                            new ParamSpec("min", "最小值", "number", false, 0, List.of(), "不填表示不限制下限"),
                            new ParamSpec("max", "最大值", "number", false, 100000, List.of(), "不填表示不限制上限"),
                            new ParamSpec("inclusive", "包含边界值", "boolean", false, true, List.of(), "")
                    )),
            new RuleTypeMeta("REGEX", "正则格式检查", "BASIC", "基础行级", "COLUMN", true, true,
                    "校验文本字段符合正则表达式格式",
                    List.of(
                            new ParamSpec("pattern", "正则表达式", "string", true, "^REC-\\d{4}-\\d{4}$", List.of(), "如 ^1[3-9]\\d{9}$"),
                            new ParamSpec("ignoreNull", "忽略空值", "boolean", false, false, List.of(), "")
                    )),
            new RuleTypeMeta("EMAIL", "邮箱格式校验", "BASIC", "基础行级", "COLUMN", true, true,
                    "校验字段是否符合标准电子邮箱格式",
                    List.of(new ParamSpec("ignoreNull", "忽略空值", "boolean", false, false, List.of(), ""))),
            new RuleTypeMeta("UNIQUE", "单列全局唯一", "BASIC", "基础行级", "COLUMN", true, true,
                    "全表 SQL 下推校验字段值全局无重复",
                    List.of(new ParamSpec("ignoreNull", "忽略空值", "boolean", false, false, List.of(), ""))),
            new RuleTypeMeta("ENUM_SET", "枚举值域检查", "BASIC", "基础行级", "COLUMN", true, true,
                    "校验字段值必须属于指定合法枚举集合",
                    List.of(
                            new ParamSpec("values", "合法枚举列表", "tags", true, List.of("ACTIVE", "INACTIVE", "ARCHIVED"), List.of(), "输入枚举值后回车添加"),
                            new ParamSpec("ignoreNull", "忽略空值", "boolean", false, false, List.of(), "")
                    )),
            new RuleTypeMeta("LENGTH_RANGE", "字符串长度区间", "BASIC", "基础行级", "COLUMN", true, true,
                    "校验文本字段字符长度在指定范围内",
                    List.of(
                            new ParamSpec("minLen", "最小长度", "number", false, 1, List.of(), "如 11"),
                            new ParamSpec("maxLen", "最大长度", "number", false, 64, List.of(), "如 11"),
                            new ParamSpec("ignoreNull", "忽略空值", "boolean", false, false, List.of(), "")
                    )),
            new RuleTypeMeta("DATE_FORMAT", "日期时间区间检查", "BASIC", "基础行级", "COLUMN", true, true,
                    "校验日期/时间字段处于合理时间边界内",
                    List.of(
                            new ParamSpec("minDate", "最早日期", "string", false, "2020-01-01", List.of(), "yyyy-MM-dd"),
                            new ParamSpec("maxDate", "最晚日期", "string", false, "NOW", List.of(), "yyyy-MM-dd 或 NOW"),
                            new ParamSpec("ignoreNull", "忽略空值", "boolean", false, false, List.of(), "")
                    )),

            // 二、跨列与表级（5类）
            new RuleTypeMeta("COMPOUND_UNIQUE", "多列联合唯一", "CROSS_COLUMN", "跨列与表级", "CROSS_COLUMN", false, true,
                    "校验多个字段组合在全表范围内唯一",
                    List.of(new ParamSpec("columns", "联合唯一字段列表", "tags", true, List.of("record_no", "source_name"), List.of(), "输入字段名后回车添加"))),
            new RuleTypeMeta("COLUMN_COMPARE", "跨列大小比较", "CROSS_COLUMN", "跨列与表级", "CROSS_COLUMN", false, true,
                    "校验同一行内两列满足指定比较关系（如 end_time >= start_time）",
                    List.of(
                            new ParamSpec("leftCol", "左字段名", "string", true, "", List.of(), "如 updated_at"),
                            new ParamSpec("op", "比较运算符", "select", true, ">=", List.of(">=", ">", "<=", "<", "=", "!="), ""),
                            new ParamSpec("rightCol", "右字段名", "string", true, "", List.of(), "如 created_at")
                    )),
            new RuleTypeMeta("MULTICOLUMN_SUM", "多列求和恒等", "CROSS_COLUMN", "跨列与表级", "CROSS_COLUMN", false, true,
                    "校验多个数值列之和等于目标列（支持浮点容差）",
                    List.of(
                            new ParamSpec("sumCols", "求和分项字段", "tags", true, List.of(), List.of(), "输入分项字段名后回车"),
                            new ParamSpec("targetCol", "汇总目标字段", "string", true, "", List.of(), "如 total_amount"),
                            new ParamSpec("tolerance", "允许误差", "number", false, 0.01, List.of(), "默认 0.01")
                    )),
            new RuleTypeMeta("REFERENTIAL", "外键参照完整性", "CROSS_COLUMN", "跨列与表级", "TABLE", true, true,
                    "校验当前列的值在同库参照表指定列中存在",
                    List.of(
                            new ParamSpec("refTable", "参照表名", "string", true, "", List.of(), "如 dim_source_name"),
                            new ParamSpec("refColumn", "参照字段名", "string", true, "id", List.of(), "如 id"),
                            new ParamSpec("ignoreNull", "忽略空值", "boolean", false, false, List.of(), "")
                    )),
            new RuleTypeMeta("CUSTOM_SQL", "自定义 SQL 断言", "CROSS_COLUMN", "跨列与表级", "TABLE", false, true,
                    "编写只读 SELECT 语句返回异常行或单个指标值进行范围校验（支持 ${table} 占位符）",
                    List.of(
                            new ParamSpec("mode", "评估模式", "select", true, "ERROR_ROWS", List.of("ERROR_ROWS", "METRIC_RANGE"), ""),
                            new ParamSpec("sql", "只读 SQL 查询", "sql", true, "SELECT * FROM ${table} WHERE amount < 0", List.of(), "仅允许 SELECT / WITH"),
                            new ParamSpec("min", "指标下限 (METRIC_RANGE)", "number", false, 0, List.of(), ""),
                            new ParamSpec("max", "指标上限 (METRIC_RANGE)", "number", false, 0, List.of(), "")
                    )),

            // 三、Schema 防漂移（2类）
            new RuleTypeMeta("SCHEMA_COLUMNS", "表字段防漂移", "SCHEMA", "Schema 结构", "SCHEMA", false, false,
                    "通过 JDBC 元数据校验表必需字段是否存在或字段集合完全一致",
                    List.of(
                            new ParamSpec("mode", "匹配模式", "select", true, "CONTAINS", List.of("CONTAINS", "EXACT"), ""),
                            new ParamSpec("columns", "期望字段集合", "tags", true, List.of("id", "record_no", "amount"), List.of(), "输入字段名后回车")
                    )),
            new RuleTypeMeta("SCHEMA_COL_TYPE", "字段物理类型校验", "SCHEMA", "Schema 结构", "SCHEMA", true, false,
                    "校验指定字段在数据库中的物理数据类型是否符合预期类别",
                    List.of(
                            new ParamSpec("expectedType", "期望类型族", "select", true, "NUMERIC", List.of("NUMERIC", "INT", "VARCHAR", "TIMESTAMP", "BOOLEAN"), "")
                    )),

            // 四、统计与时效（6类，含行数上下限）
            new RuleTypeMeta("ROW_COUNT", "表行数上下限", "STAT", "统计与时效", "STAT", false, false,
                    "校验目标表（或增量窗口内）记录总数在预期范围内",
                    List.of(
                            new ParamSpec("minRows", "最小行数", "number", false, 1, List.of(), ""),
                            new ParamSpec("maxRows", "最大行数", "number", false, 10000000, List.of(), "")
                    )),
            new RuleTypeMeta("STAT_MEAN_RANGE", "字段均值区间", "STAT", "统计与时效", "STAT", true, false,
                    "下推 AVG(col) 校验数值字段均值位于合理业务区间",
                    List.of(
                            new ParamSpec("min", "均值下限", "number", false, 0, List.of(), ""),
                            new ParamSpec("max", "均值上限", "number", false, 50000, List.of(), "")
                    )),
            new RuleTypeMeta("STAT_STDDEV_RANGE", "字段标准差区间", "STAT", "统计与时效", "STAT", true, false,
                    "下推 STDDEV_POP(col) 检测数值离散度异常",
                    List.of(
                            new ParamSpec("min", "标准差下限", "number", false, 0, List.of(), ""),
                            new ParamSpec("max", "标准差上限", "number", false, 20000, List.of(), "")
                    )),
            new RuleTypeMeta("STAT_QUANTILE_RANGE", "分位数/中位数区间", "STAT", "统计与时效", "STAT", true, false,
                    "下推分位数（默认 0.5 中位数）校验核心分布位置",
                    List.of(
                            new ParamSpec("quantile", "分位点 (0~1)", "number", true, 0.5, List.of(), "如 0.5 表示中位数，0.95 表示 P95"),
                            new ParamSpec("min", "分位值下限", "number", false, 0, List.of(), ""),
                            new ParamSpec("max", "分位值上限", "number", false, 50000, List.of(), "")
                    )),
            new RuleTypeMeta("STAT_DISTINCT_RATIO", "唯一值占比(基数)", "STAT", "统计与时效", "STAT", true, false,
                    "校验 COUNT(DISTINCT col) / COUNT(*) 比例处于合理范围",
                    List.of(
                            new ParamSpec("minRatio", "最小占比 (0~1)", "number", false, 0.0, List.of(), ""),
                            new ParamSpec("maxRatio", "最大占比 (0~1)", "number", false, 1.0, List.of(), "")
                    )),
            new RuleTypeMeta("FRESHNESS", "数据新鲜度(时效)", "STAT", "统计与时效", "STAT", true, false,
                    "校验最新记录时间 MAX(col) 距今延迟不超过最大允许分钟数",
                    List.of(
                            new ParamSpec("maxLagMinutes", "最大允许延迟(分钟)", "number", true, 1440, List.of(), "1440 = 24小时")
                    )),

            // 五、历史漂移基线（阶段二 3类）
            new RuleTypeMeta("DRIFT_ROW_COUNT", "行数波动漂移", "DRIFT", "历史漂移", "DRIFT", false, false,
                    "对比历史基线行数，检测数据断流骤降或重复暴涨",
                    List.of(
                            new ParamSpec("baselineMode", "基线策略", "select", true, "AVG_7", List.of("PREV", "AVG_7"), ""),
                            new ParamSpec("maxDropPct", "最大允许跌幅 (0~1)", "number", true, 0.30, List.of(), "0.30 表示允许下跌 30%"),
                            new ParamSpec("maxSurgePct", "最大允许涨幅", "number", true, 1.0, List.of(), "1.0 表示允许上涨 100%")
                    )),
            new RuleTypeMeta("DRIFT_STAT_3SIGMA", "历史指标 3σ 偏移", "DRIFT", "历史漂移", "DRIFT", true, false,
                    "基于历史窗口滑动均值与标准差，自动发现字段均值/空值率异常偏移",
                    List.of(
                            new ParamSpec("targetMetric", "监控指标", "select", true, "MEAN", List.of("MEAN", "NULL_RATIO", "STDDEV", "DISTINCT_RATIO"), ""),
                            new ParamSpec("windowSize", "历史窗口次数", "number", true, 14, List.of(), ""),
                            new ParamSpec("sigmaK", "Sigma 倍数", "number", true, 3.0, List.of(), "默认 3.0"),
                            new ParamSpec("minHistory", "最小基线学习次数", "number", true, 5, List.of(), "不足时进入学习期不误报")
                    )),
            new RuleTypeMeta("DRIFT_CATEGORY_PSI", "分类分布 PSI 偏移", "DRIFT", "历史漂移", "DRIFT", true, false,
                    "计算枚举字段占比与历史基准的群体稳定性指标 (PSI)，捕获分布结构突变",
                    List.of(
                            new ParamSpec("baselineRuns", "历史基准次数", "number", true, 7, List.of(), ""),
                            new ParamSpec("warnPsi", "轻度偏移阈值", "number", true, 0.10, List.of(), "默认 0.10"),
                            new ParamSpec("criticalPsi", "严重偏移阈值", "number", true, 0.25, List.of(), "默认 0.25"),
                            new ParamSpec("topK", "监控 Top-K 分类", "number", false, 20, List.of(), "")
                    ))
    );

    private static final Map<String, RuleTypeMeta> BY_TYPE = new LinkedHashMap<>();
    static {
        for (RuleTypeMeta m : CATALOG) BY_TYPE.put(m.ruleType(), m);
    }

    private DqRuleCatalog() {}

    public static List<RuleTypeMeta> listAll() {
        return CATALOG;
    }

    public static RuleTypeMeta get(String ruleType) {
        if (ruleType == null) return null;
        return BY_TYPE.get(ruleType.trim().toUpperCase(Locale.ROOT));
    }

    public static String inferRuleLevel(String ruleType) {
        RuleTypeMeta meta = get(ruleType);
        return meta != null ? meta.ruleLevel() : "COLUMN";
    }
}
