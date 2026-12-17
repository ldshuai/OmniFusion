package com.datacollect.etl;

import org.springframework.stereotype.Component;

import java.util.*;

import static com.datacollect.etl.EtlOperatorMeta.OperatorDef;
import static com.datacollect.etl.EtlOperatorMeta.ParamField;

@Component
public class OperatorRegistry {
    private final List<OperatorDef> operators = new ArrayList<>();
    private final Map<String, OperatorDef> index = new LinkedHashMap<>();

    public OperatorRegistry() {
        registerIoOperators();
        registerTransformOperators();
        registerAggregateOperators();
        registerCleanOperators();
        registerDateTimeOperators();
        registerSecurityOperators();
        registerNumberOperators();
        registerScriptOperators();
        registerSpatialOperators();
    }

    public static final Set<String> BATCH_SQL = Set.of(
            "filter", "join", "sort", "intersect", "except", "row_number", "clean_filter",
            "expression", "type_cast", "case_convert", "regex_replace", "cond_expr", "str_length",
            "regex_count", "json_query", "pivot", "unpivot", "clean_fill", "clean_dedup", "clean_split",
            "clean_extract", "clean_merge", "clean_replace", "clean_compare", "clean_add_col",
            "clean_drop_col", "clean_transform", "clean_sample",
            "agg_group", "agg_sum", "agg_count", "agg_count_distinct", "agg_avg", "agg_max", "agg_min",
            "agg_median", "agg_stddev", "agg_variance", "agg_arg_max", "agg_arg_min",
            "dt_calc", "dt_diff", "dt_extract", "dt_stage", "dt_timestamp", "num_normalize", "num_expr",
            "num_log", "num_pow", "num_sqrt", "num_cbrt", "num_round", "num_ceil", "num_floor",
            "num_radix_encode", "num_radix_decode", "num_random", "union");

    private void add(OperatorDef def) {
        // 通用批作业的能力上限，资源绑定、参数和专用作业由执行计划进一步判定。
        List<String> engines = BATCH_SQL.contains(def.operatorKey()) ? List.of("LOCAL", "FLINK") : switch (def.operatorKey()) {
            case "pg_sql_script", "flink_sql", "spatial_join" -> List.of("FLINK");
            case "resource_input", "table_input", "sql_input", "csv_input", "spatial_file_input",
                 "spatial_make_point", "spatial_validate_fix", "spatial_simplify",
                 "quality_gate", "sec_mask", "sec_md5", "sec_base64", "sec_hex", "sec_sm2", "sec_sm4",
                 "table_output", "es_output" -> List.of("LOCAL", "FLINK");
            default -> List.of("LOCAL");
        };
        def = new OperatorDef(def.operatorKey(), def.category(), def.categoryLabel(), def.name(),
                def.inPorts(), def.outPorts(), def.description(), def.paramSchema(), engines, engines.contains("LOCAL") || "spatial_join".equals(def.operatorKey()));
        operators.add(def);
        index.put(def.operatorKey(), def);
    }

    private ParamField f(String name, String label, String type, boolean req, Object defVal, List<String> opts, String ph) {
        return new ParamField(name, label, type, req, defVal, opts, ph);
    }

    private ParamField str(String name, String label, boolean req, String ph) {
        return f(name, label, "string", req, "", null, ph);
    }

    private ParamField sel(String name, String label, boolean req, String defVal, List<String> opts) {
        return f(name, label, "select", req, defVal, opts, "");
    }

    private void registerIoOperators() {
        String cat = "IO", cl = "数据输入输出";
        add(new OperatorDef("table_input", cat, cl, "表输入", 0, 1, "从关系型/多源数据源读取表数据", List.of(
                f("datasourceId", "数据源", "datasource", true, null, null, "选择数据源"),
                str("tableName", "数据表名", true, "例如: sample_records"),
                str("whereClause", "过滤条件(可选)", false, "例如: amount > 100")
        )));
        add(new OperatorDef("resource_input", cat, cl, "数据资源输入", 0, 1, "从平台统一数据资源读取", List.of(
                f("resourceId", "已登记资源", "resource", true, null, null, "按资源名、表名或文件名搜索")
        )));
        add(new OperatorDef("csv_input", cat, cl, "CSV/文本流输入", 0, 1, "从MinIO流式读取CSV/TSV及ZIP压缩文本", List.of(
                f("fileId", "文本或ZIP文件", "file", true, null, null, "选择CSV/TSV/ZIP文件"),
                f("delimiter", "分隔符", "string", false, ",", null, ", 或 \\t"),
                f("hasHeader", "包含表头", "boolean", false, true, null, ""),
                str("columnNames", "自定义列名(无表头时逗号分隔)", false, "例如: geonameid,name,asciiname"),
                str("zipEntry", "ZIP内目标文件名(可选)", false, "例如: allCountries.txt"),
                sel("quoteChar", "引号模式", false, "\"", List.of("\"", "NONE"))
        )));
        add(new OperatorDef("spatial_file_input", cat, cl, "空间矢量文件输入", 0, 1, "通用流式读取OSM PBF/GeoJSON/GPKG等空间矢量文件，输出(fid,layer,geom_wkb,properties_json)", List.of(
                f("fileId", "空间矢量文件", "file", true, null, null, "选择.osm.pbf/.geojson/.gpkg文件"),
                sel("format", "文件格式", false, "AUTO", List.of("AUTO", "OSM_PBF", "GEOJSON", "GEOPACKAGE")),
                sel("layer", "要素图层", false, "ALL", List.of("ALL", "points", "lines", "multipolygons")),
                str("requiredTagKeys", "必含属性键过滤(逗号分隔,可选)", false, "例如: name,name:zh"),
                str("defaultCountryCode", "缺省国家/地区代码(ISO-2,可选)", false, "例如: TW / JP / US / CN")
        )));
        add(new OperatorDef("excel_input", cat, cl, "EXCEL输入", 0, 1, "从MinIO文件资源读取Excel", List.of(
                f("fileId", "Excel文件", "file", true, null, null, "选择Excel文件"),
                f("sheetIndex", "Sheet序号", "number", false, 0, null, "0")
        )));
        add(new OperatorDef("api_input", cat, cl, "API输入", 0, 1, "通过HTTP API拉取JSON数组", List.of(
                str("url", "接口URL", true, "https://api.example.com/data"),
                sel("method", "请求方式", false, "GET", List.of("GET", "POST")),
                str("dataPath", "数据路径(可选)", false, "例如: data.records")
        )));
        add(new OperatorDef("sql_input", cat, cl, "SQL输入", 0, 1, "在指定数据源执行查询SQL", List.of(
                f("datasourceId", "数据源", "datasource", true, null, null, "选择数据源"),
                f("sql", "查询SQL", "code", true, "SELECT * FROM sample_records", null, "SELECT ...")
        )));
        add(new OperatorDef("table_output", cat, cl, "表输出", 1, 0, "批量/COPY写入目标数据源表，支持UPSERT与PostGIS多几何列", List.of(
                f("datasourceId", "目标数据源", "datasource", true, null, null, "选择数据源"),
                str("tableName", "目标表名", true, "例如: dwd_place_standard"),
                sel("writeMode", "写入模式", false, "APPEND", List.of("APPEND", "OVERWRITE", "UPSERT")),
                str("upsertKeys", "UPSERT冲突键(逗号分隔,可选)", false, "例如: source_type,source_id"),
                str("geomColumns", "WKB几何列(逗号分隔,可选)", false, "例如: geom,geom_simplified"),
                str("jsonbColumns", "JSONB列(逗号分隔,可选)", false, "例如: aliases,extra_attributes"),
                f("batchSize", "批次大小", "number", false, 5000, null, "5000")
        )));
        add(new OperatorDef("es_output", cat, cl, "ES输出", 1, 0, "分批Bulk流式写入Elasticsearch索引，支持蓝绿重建与别名切换", List.of(
                f("datasourceId", "ES数据源", "datasource", true, null, null, "选择ES数据源"),
                str("indexName", "目标物理索引名", true, "例如: ${new_es_index} 或 place-fused-search-v1"),
                str("docIdField", "文档ID字段(可选)", false, "例如: id"),
                f("batchSize", "Bulk批次大小", "number", false, 5000, null, "5000"),
                f("indexSettingsJson", "索引模板JSON(可选)", "code", false, "", null, "{\"settings\":...,\"mappings\":...}"),
                str("aliasName", "蓝绿别名(可选)", false, "例如: place-fused-search"),
                f("recreateIndex", "写入前重建目标索引", "boolean", false, false, null, ""),
                str("refreshIntervalAfter", "写完恢复refresh_interval(可选)", false, "例如: 30s")
        )));
    }

    private void registerTransformOperators() {
        String cat = "TRANSFORM", cl = "数据转换";
        add(new OperatorDef("filter", cat, cl, "数据过滤", 1, 1, "按SQL条件表达式过滤行", List.of(
                str("condition", "过滤条件", true, "例如: amount >= 1000 AND status = 'ACTIVE'")
        )));
        add(new OperatorDef("join", cat, cl, "数据连接", 2, 1, "将两路输入按关联键JOIN", List.of(
                sel("joinType", "连接类型", true, "INNER", List.of("INNER", "LEFT", "RIGHT", "FULL")),
                str("leftKey", "左表关联字段", true, "id"),
                str("rightKey", "右表关联字段", true, "order_id")
        )));
        add(new OperatorDef("sort", cat, cl, "排序", 1, 1, "按指定字段升序/降序排列", List.of(
                str("orderBy", "排序表达式", true, "例如: amount DESC, id ASC")
        )));
        add(new OperatorDef("expression", cat, cl, "表达式计算", 1, 1, "通过SQL表达式新增计算列", List.of(
                str("targetField", "新字段名", true, "amount_tax"),
                str("expr", "表达式", true, "amount * 1.13")
        )));
        add(new OperatorDef("union", cat, cl, "联合(Union)", 2, 1, "合并两路结构相同的输入", List.of(
                f("all", "保留重复(UNION ALL)", "boolean", false, true, null, "")
        )));
        add(new OperatorDef("intersect", cat, cl, "交集", 2, 1, "取两路输入交集", List.of()));
        add(new OperatorDef("except", cat, cl, "差集", 2, 1, "取左输入减右输入差集", List.of()));
        add(new OperatorDef("row_number", cat, cl, "序号生成", 1, 1, "生成行序号列", List.of(
                f("targetField", "序号字段名", "string", true, "row_num", null, "row_num"),
                str("orderBy", "排序字段(可选)", false, "id ASC")
        )));
        add(new OperatorDef("type_cast", cat, cl, "类型转换", 1, 1, "转换字段数据类型", List.of(
                str("field", "源字段", true, "amount"),
                sel("targetType", "目标类型", true, "DOUBLE", List.of("VARCHAR", "BIGINT", "DOUBLE", "BOOLEAN", "DATE", "TIMESTAMP"))
        )));
        add(new OperatorDef("case_convert", cat, cl, "大小写转换", 1, 1, "转换文本字段大小写", List.of(
                str("field", "字段名", true, "status"),
                sel("mode", "模式", true, "LOWER", List.of("UPPER", "LOWER"))
        )));
        add(new OperatorDef("regex_replace", cat, cl, "正则替换", 1, 1, "使用正则表达式替换字段文本", List.of(
                str("field", "字段名", true, "record_no"),
                str("pattern", "正则表达式", true, "REC-\\d+-"),
                str("replacement", "替换为", false, "NO-")
        )));
        add(new OperatorDef("cond_expr", cat, cl, "条件表达式", 1, 1, "CASE WHEN条件映射新列", List.of(
                str("targetField", "输出字段名", true, "level"),
                str("whenExpr", "条件(WHEN)", true, "amount >= 2000"),
                str("thenVal", "满足取值", true, "'高价值'"),
                str("elseVal", "否则取值", true, "'普通'")
        )));
        add(new OperatorDef("str_length", cat, cl, "数据长度", 1, 1, "计算字符串长度", List.of(
                str("field", "源字段", true, "source_name"),
                str("targetField", "长度字段名", true, "source_name_len")
        )));
        add(new OperatorDef("regex_count", cat, cl, "正则计数", 1, 1, "统计正则匹配次数", List.of(
                str("field", "源字段", true, "record_no"),
                str("pattern", "正则表达式", true, "\\d+"),
                str("targetField", "结果字段名", true, "match_cnt")
        )));
        add(new OperatorDef("json_query", cat, cl, "JSON查询", 1, 1, "从JSON字符串按路径提取字段", List.of(
                str("field", "JSON字段", true, "payload"),
                str("jsonPath", "JSONPath", true, "$.user.name"),
                str("targetField", "提取结果字段", true, "user_name")
        )));
        add(new OperatorDef("pivot", cat, cl, "行转列", 1, 1, "按分组和透视列的取值展开指标", List.of(
                str("pivotColumn", "透视列", true, "status"),
                str("pivotValues", "透视列值", false, "例如 PAID,REFUND"),
                str("valueExpr", "聚合值表达式", true, "SUM(amount)"),
                str("groupBy", "分组列", true, "region")
        )));
        add(new OperatorDef("unpivot", cat, cl, "列转行", 1, 1, "将选定指标列展开为多行", List.of(
                str("columns", "待转列(逗号分隔)", true, "col1,col2"),
                f("nameCol", "属性列名", "string", true, "metric_name", null, "metric_name"),
                f("valueCol", "值列名", "string", true, "metric_value", null, "metric_value")
        )));
    }

    private void registerAggregateOperators() {
        String cat = "AGGREGATE", cl = "数据聚合";
        add(new OperatorDef("agg_group", cat, cl, "多维数据聚合", 1, 1, "自定义分组与多指标聚合", List.of(
                str("groupBy", "分组字段(逗号分隔,可空)", false, "region"),
                str("aggExprs", "聚合表达式", true, "COUNT(*) AS cnt, SUM(amount) AS total_amount, AVG(amount) AS avg_amount")
        )));
        Map<String, String> singleAggs = new LinkedHashMap<>();
        singleAggs.put("agg_sum", "求和");
        singleAggs.put("agg_count", "计数");
        singleAggs.put("agg_count_distinct", "去重计数");
        singleAggs.put("agg_avg", "平均值");
        singleAggs.put("agg_max", "最大值");
        singleAggs.put("agg_min", "最小值");
        singleAggs.put("agg_median", "中位数");
        singleAggs.put("agg_stddev", "标准差");
        singleAggs.put("agg_variance", "方差");
        for (var e : singleAggs.entrySet()) {
            add(new OperatorDef(e.getKey(), cat, cl, e.getValue(), 1, 1, "按分组计算字段" + e.getValue(), List.of(
                    str("groupBy", "分组字段(可空)", false, "region"),
                    str("field", "统计字段", true, "amount"),
                    str("targetField", "结果字段名", true, e.getKey().replace("agg_", "") + "_val")
            )));
        }
        add(new OperatorDef("agg_arg_max", cat, cl, "最大关联值", 1, 1, "取指标最大行对应的关联字段值", List.of(
                str("groupBy", "分组字段(可空)", false, "region"),
                str("valueField", "目标关联字段", true, "source_name"),
                str("orderField", "比较字段", true, "amount"),
                str("targetField", "结果字段名", true, "top_source_name")
        )));
        add(new OperatorDef("agg_arg_min", cat, cl, "最小关联值", 1, 1, "取指标最小行对应的关联字段值", List.of(
                str("groupBy", "分组字段(可空)", false, "region"),
                str("valueField", "目标关联字段", true, "source_name"),
                str("orderField", "比较字段", true, "amount"),
                str("targetField", "结果字段名", true, "min_source_name")
        )));
    }

    private void registerCleanOperators() {
        String cat = "CLEAN", cl = "数据清洗";
        add(new OperatorDef("clean_fill", cat, cl, "数据填充", 1, 1, "对空值(NULL)进行默认值填充", List.of(
                str("field", "字段名", true, "phone"),
                str("fillValue", "填充默认值", true, "未留存")
        )));
        add(new OperatorDef("clean_dedup", cat, cl, "数据去重", 1, 1, "按指定字段或整行去重", List.of(
                str("keys", "去重字段(空则整行去重)", false, "record_no")
        )));
        add(new OperatorDef("clean_split", cat, cl, "数据拆分", 1, 1, "按分隔符拆分文本取指定段", List.of(
                str("field", "源字段", true, "record_no"),
                f("delimiter", "分隔符", "string", true, "-", null, "-"),
                f("index", "段序号(从1开始)", "number", true, 2, null, "2"),
                str("targetField", "输出字段名", true, "order_year")
        )));
        add(new OperatorDef("clean_extract", cat, cl, "数据提取", 1, 1, "按正则提取子串", List.of(
                str("field", "源字段", true, "record_no"),
                str("pattern", "正则表达式", true, "(\\d{4})"),
                str("targetField", "输出字段名", true, "extracted")
        )));
        add(new OperatorDef("clean_merge", cat, cl, "数据合并", 1, 1, "拼接多个字段为一列", List.of(
                str("fields", "字段列表(逗号分隔)", true, "region,source_name"),
                f("separator", "连接符", "string", false, "-", null, "-"),
                str("targetField", "输出字段名", true, "merged_col")
        )));
        add(new OperatorDef("clean_replace", cat, cl, "数据替换", 1, 1, "固定字符串替换", List.of(
                str("field", "字段名", true, "status"),
                str("search", "查找内容", true, "ACTIVE"),
                str("replacement", "替换为", true, "已支付")
        )));
        add(new OperatorDef("clean_compare", cat, cl, "数据对比", 1, 1, "对比两字段是否相等生成布尔列", List.of(
                str("fieldA", "字段A", true, "col_a"),
                str("fieldB", "字段B", true, "col_b"),
                f("targetField", "结果字段名", "string", true, "is_equal", null, "is_equal")
        )));
        add(new OperatorDef("clean_add_col", cat, cl, "数据添加", 1, 1, "添加常量或表达式列", List.of(
                str("targetField", "新增字段名", true, "source_tag"),
                str("expr", "值表达式", true, "'ETL_BATCH'")
        )));
        add(new OperatorDef("clean_drop_col", cat, cl, "数据删除", 1, 1, "移除不需要的列", List.of(
                str("fields", "删除字段(逗号分隔)", true, "phone")
        )));
        add(new OperatorDef("clean_transform", cat, cl, "数据转换(去空格)", 1, 1, "去除首尾空白字符", List.of(
                str("field", "字段名", true, "source_name")
        )));
        add(new OperatorDef("clean_filter", cat, cl, "数据筛选", 1, 1, "剔除空值或不符合条件的行", List.of(
                str("condition", "保留条件", true, "phone IS NOT NULL")
        )));
        add(new OperatorDef("clean_sample", cat, cl, "数据抽样", 1, 1, "按条数随机抽样", List.of(
                f("sampleSize", "抽样条数", "number", true, 10, null, "10")
        )));
        add(new OperatorDef("quality_gate", cat, cl, "质量门禁", 1, 1, "按质量方案或内联规则校验上游数据，支持阻断(BLOCK)、告警放行(WARN)或坏数据隔离(QUARANTINE)", List.of(
                f("planId", "质量方案ID(可选)", "number", false, null, null, "关联已有质量方案 ID，或改用下方内联规则"),
                f("inlineRulesJson", "内联规则JSON(可选)", "code", false, "[]", null, "[{\"columnName\":\"phone\",\"ruleType\":\"NOT_NULL\",\"weight\":100}]"),
                f("scoreThreshold", "最低通过评分", "number", true, 95, null, "0-100，默认 95"),
                sel("failAction", "不达标处置策略", true, "BLOCK", List.of("BLOCK", "WARN", "QUARANTINE")),
                f("quarantineDatasourceId", "隔离目标数据源(隔离模式)", "datasource", false, null, null, "QUARANTINE 模式下可选写库"),
                str("quarantineTable", "隔离目标表名(隔离模式)", false, "例如: dq_quarantine_orders")
        )));
    }

    private void registerDateTimeOperators() {
        String cat = "DATETIME", cl = "日期时间";
        add(new OperatorDef("dt_calc", cat, cl, "时间计算", 1, 1, "对时间字段加减天/小时/分钟", List.of(
                str("field", "时间字段", true, "created_at"),
                f("amount", "偏移量(可负)", "number", true, 1, null, "1"),
                sel("unit", "单位", true, "DAY", List.of("DAY", "HOUR", "MINUTE", "MONTH")),
                str("targetField", "输出字段名", true, "calc_time")
        )));
        add(new OperatorDef("dt_diff", cat, cl, "时间差值", 1, 1, "计算两个时间之间的差值", List.of(
                str("startField", "开始时间字段", true, "created_at"),
                f("endExpr", "结束时间(字段或NOW())", "string", true, "CURRENT_TIMESTAMP", null, "CURRENT_TIMESTAMP"),
                sel("unit", "单位", true, "day", List.of("day", "hour", "minute", "second")),
                str("targetField", "输出字段名", true, "diff_val")
        )));
        add(new OperatorDef("dt_extract", cat, cl, "时间提取", 1, 1, "提取年/月/日/时等部分", List.of(
                str("field", "时间字段", true, "created_at"),
                sel("part", "提取部分", true, "year", List.of("year", "month", "day", "hour", "dow")),
                str("targetField", "输出字段名", true, "time_part")
        )));
        add(new OperatorDef("dt_stage", cat, cl, "时间阶段", 1, 1, "按小时划分早/中/晚/夜阶段", List.of(
                str("field", "时间字段", true, "created_at"),
                f("targetField", "输出字段名", "string", true, "time_stage", null, "time_stage")
        )));
        add(new OperatorDef("dt_timestamp", cat, cl, "时间戳转换", 1, 1, "日期转为Unix秒级时间戳", List.of(
                str("field", "时间字段", true, "created_at"),
                f("targetField", "输出字段名", "string", true, "unix_ts", null, "unix_ts")
        )));
    }

    private void registerSecurityOperators() {
        String cat = "SECURITY", cl = "数据安全";
        add(new OperatorDef("sec_mask", cat, cl, "数据脱敏", 1, 1, "对手机号/身份证/邮箱/文本脱敏", List.of(
                str("field", "目标字段", true, "phone"),
                sel("strategy", "脱敏策略", true, "PHONE", List.of("PHONE", "ID_CARD", "EMAIL", "DEFAULT"))
        )));
        add(new OperatorDef("sec_md5", cat, cl, "MD5加密", 1, 1, "计算字段MD5摘要", List.of(
                str("field", "目标字段", true, "source_name")
        )));
        add(new OperatorDef("sec_base64", cat, cl, "Base64编码", 1, 1, "字段Base64编码/解码", List.of(
                str("field", "目标字段", true, "source_name"),
                sel("mode", "模式", false, "ENCODE", List.of("ENCODE", "DECODE"))
        )));
        add(new OperatorDef("sec_hex", cat, cl, "HEX编码", 1, 1, "字段十六进制编码/解码", List.of(
                str("field", "目标字段", true, "source_name"),
                sel("mode", "模式", false, "ENCODE", List.of("ENCODE", "DECODE"))
        )));
        add(new OperatorDef("sec_sm2", cat, cl, "SM2国密加密", 1, 1, "使用国密SM2非对称加密字段", List.of(
                str("field", "目标字段", true, "phone")
        )));
        add(new OperatorDef("sec_sm4", cat, cl, "SM4国密加密", 1, 1, "使用国密SM4对称加解密字段", List.of(
                str("field", "目标字段", true, "phone"),
                sel("mode", "模式", false, "ENCRYPT", List.of("ENCRYPT", "DECRYPT"))
        )));
    }

    private void registerNumberOperators() {
        String cat = "NUMBER", cl = "数字计算";
        add(new OperatorDef("num_normalize", cat, cl, "数据标准化", 1, 1, "Z-Score或Min-Max标准化", List.of(
                str("field", "数值字段", true, "amount"),
                sel("method", "方法", true, "MIN_MAX", List.of("MIN_MAX", "Z_SCORE")),
                str("targetField", "输出字段名", true, "amount_norm")
        )));
        add(new OperatorDef("num_expr", cat, cl, "字段计算", 1, 1, "数值算术表达式计算", List.of(
                str("targetField", "输出字段名", true, "calc_val"),
                str("expr", "算术表达式", true, "amount * 0.9")
        )));
        add(new OperatorDef("num_log", cat, cl, "对数计算", 1, 1, "计算自然对数LN", List.of(
                str("field", "数值字段", true, "amount"),
                str("targetField", "输出字段名", true, "amount_log")
        )));
        add(new OperatorDef("num_pow", cat, cl, "幂计算", 1, 1, "计算指定次幂", List.of(
                str("field", "数值字段", true, "amount"),
                f("exponent", "指数", "number", true, 2, null, "2"),
                str("targetField", "输出字段名", true, "amount_pow")
        )));
        add(new OperatorDef("num_sqrt", cat, cl, "平方根", 1, 1, "计算平方根", List.of(
                str("field", "数值字段", true, "amount"),
                str("targetField", "输出字段名", true, "amount_sqrt")
        )));
        add(new OperatorDef("num_cbrt", cat, cl, "立方根", 1, 1, "计算立方根", List.of(
                str("field", "数值字段", true, "amount"),
                str("targetField", "输出字段名", true, "amount_cbrt")
        )));
        add(new OperatorDef("num_round", cat, cl, "四舍五入", 1, 1, "保留指定小数位四舍五入", List.of(
                str("field", "数值字段", true, "amount"),
                f("scale", "小数位", "number", false, 0, null, "0")
        )));
        add(new OperatorDef("num_ceil", cat, cl, "向上取整", 1, 1, "数值向上取整CEIL", List.of(
                str("field", "数值字段", true, "amount")
        )));
        add(new OperatorDef("num_floor", cat, cl, "向下取整", 1, 1, "数值向下取整FLOOR", List.of(
                str("field", "数值字段", true, "amount")
        )));
        add(new OperatorDef("num_radix_encode", cat, cl, "进制编码", 1, 1, "十进制整数转2/8/16进制", List.of(
                str("field", "整数字段", true, "id"),
                sel("radix", "目标进制", true, "16", List.of("2", "8", "16")),
                str("targetField", "输出字段名", true, "radix_val")
        )));
        add(new OperatorDef("num_radix_decode", cat, cl, "进制解码", 1, 1, "2/8/16进制字符串转十进制", List.of(
                str("field", "源字段", true, "radix_val"),
                sel("radix", "源进制", true, "16", List.of("2", "8", "16")),
                str("targetField", "输出字段名", true, "dec_val")
        )));
        add(new OperatorDef("num_random", cat, cl, "随机数生成", 1, 1, "为每行生成[0,1)随机数", List.of(
                f("targetField", "输出字段名", "string", true, "rand_val", null, "rand_val")
        )));
    }

    private void registerScriptOperators() {
        String cat = "SCRIPT", cl = "脚本执行";
        add(new OperatorDef("script_sql", cat, cl, "SQL脚本", 1, 1, "使用DuckDB SQL对上游表(${input})加工", List.of(
                f("sql", "SQL脚本", "code", true, "SELECT * FROM ${input}", null, "SELECT * FROM ${input}")
        )));
        add(new OperatorDef("script_python", cat, cl, "Python脚本", 1, 1, "在Python沙箱中执行脚本", List.of(
                f("code", "Python代码", "code", true, "import json, sys\nrows = json.load(sys.stdin)\njson.dump(rows, sys.stdout, ensure_ascii=False)", null, "Python script")
        )));
        add(new OperatorDef("script_shell", cat, cl, "Shell脚本", 1, 1, "在受限Shell沙箱中执行命令", List.of(
                f("code", "Shell命令", "code", true, "cat", null, "Shell command")
        )));
        add(new OperatorDef("flink_sql", cat, cl, "Flink SQL 脚本", 0, 1, "在 Flink 1.20 Table/SQL 引擎中执行流内 SQL 变换(TRANSFORM)或原生多语句脚本(STANDALONE)", List.of(
                sel("mode", "执行模式", true, "TRANSFORM", List.of("TRANSFORM", "STANDALONE")),
                f("sql", "Flink SQL 脚本", "code", true, "SELECT * FROM input", null, "SELECT ... FROM input"),
                str("inputSchema", "输入列 Schema（TRANSFORM 必填，列:类型逗号分隔）", false, "例如: id:STRING,display_name:STRING,population:BIGINT"),
                str("resultViewName", "STANDALONE输出视图名(可选)", false, "例如: out_view")
        )));
        add(new OperatorDef("pg_sql_script", cat, cl, "PG SQL 脚本", 0, 1, "在 PostgreSQL 执行多语句 DML/DDL/聚簇/建索引/切流，支持蓝绿变量占位符与守恒断言熔断", List.of(
                f("datasourceId", "PostgreSQL数据源", "datasource", true, null, null, "选择PG数据源"),
                f("sql", "PostgreSQL 脚本(分号分隔)", "code", true, "SELECT 1;", null, "支持 ${inactive_slot_lower} / ${next_version} 等变量"),
                f("transactional", "单事务原子执行(VACUUM需关闭)", "boolean", false, true, null, ""),
                f("assertSql", "守恒断言SQL(返回true或>0才放行,可选)", "code", false, "", null, "SELECT COUNT(*) > 0 FROM ..."),
                f("clearGatewayCache", "执行后清空网关LRU缓存", "boolean", false, false, null, ""),
                str("switchEsAlias", "执行后切换ES别名(可选)", false, "例如: place-fused-search"),
                f("esDatasourceId", "ES数据源(切别名/清旧索引时可选)", "datasource", false, null, null, "选择ES数据源"),
                f("deletePrevEsIndex", "切别名后删除旧ES物理索引", "boolean", false, false, null, "")
        )));
    }

    private void registerSpatialOperators() {
        String cat = "SPATIAL", cl = "空间计算";
        add(new OperatorDef("spatial_make_point", cat, cl, "坐标构建点几何", 1, 1, "由经纬度数值列构建标准 WKB 点几何(SRID 4326)", List.of(
                str("lonField", "经度字段", true, "longitude"),
                str("latField", "纬度字段", true, "latitude"),
                f("targetGeomField", "输出WKB几何列", "string", true, "geom", null, "geom")
        )));
        add(new OperatorDef("spatial_validate_fix", cat, cl, "空间几何校验修复", 1, 1, "检测几何有效性并可选调用 JTS GeometryFixer 保拓扑自动修复", List.of(
                f("geomField", "输入WKB几何列", "string", true, "geom_wkb", null, "geom_wkb"),
                f("autoFix", "自动保拓扑修复", "boolean", false, true, null, ""),
                f("validFlagField", "输出有效性标记列", "string", true, "is_geom_valid", null, "is_geom_valid")
        )));
        add(new OperatorDef("spatial_simplify", cat, cl, "保拓扑线面抽稀", 1, 1, "使用 TopologyPreservingSimplifier 对线/面抽稀并在同行产出轻量抽稀几何列", List.of(
                f("geomField", "源高精度几何列", "string", true, "geom_wkb", null, "geom_wkb"),
                f("targetGeomField", "输出抽稀几何列", "string", true, "geom_simplified", null, "geom_simplified"),
                f("tolerance", "抽稀容差(度)", "number", false, 0.0008, null, "0.0008")
        )));
        add(new OperatorDef("spatial_join", cat, cl, "分布式空间关联", 2, 1, "固定同级 GeoHash 分桶 + JTS 精确测距 + 连通分量二分图 1:1 最优消歧", List.of(
                sel("joinType", "连接类型", false, "INNER", List.of("INNER", "LEFT", "FULL")),
                f("leftIdField", "左流主键列", "string", true, "id", null, "id"),
                f("rightIdField", "右流主键列", "string", true, "id", null, "id"),
                f("leftGeomField", "左流几何列", "string", true, "geom_simplified", null, "geom_simplified"),
                f("rightGeomField", "右流几何列", "string", true, "geom_simplified", null, "geom_simplified"),
                f("distanceExpr", "最大距离(米或字段名)", "string", false, "500", null, "500 或 match_max_dist_m"),
                f("gridPrecision", "GeoHash网格精度(严格同级)", "number", false, 5, null, "5"),
                str("equalKeys", "附加等值分区键(可选)", false, "category_group=category_group,object_status=object_status"),
                sel("extraMatchMode", "附加语义过滤", false, "NONE", List.of("NONE", "NORMALIZED_NAME_INTERSECT")),
                f("oneToOne", "双向1:1最优消歧", "boolean", false, true, null, "")
        )));
    }

    public List<OperatorDef> listAll() {
        return Collections.unmodifiableList(operators);
    }

    public Optional<OperatorDef> find(String key) {
        return Optional.ofNullable(index.get(key));
    }

    public List<Map<String, Object>> listGrouped() {
        Map<String, Map<String, Object>> grouped = new LinkedHashMap<>();
        for (OperatorDef op : operators) {
            Map<String, Object> grp = grouped.computeIfAbsent(op.category(), k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("category", op.category());
                m.put("label", op.categoryLabel());
                m.put("operators", new ArrayList<OperatorDef>());
                return m;
            });
            @SuppressWarnings("unchecked")
            List<OperatorDef> list = (List<OperatorDef>) grp.get("operators");
            list.add(op);
        }
        return new ArrayList<>(grouped.values());
    }
}
