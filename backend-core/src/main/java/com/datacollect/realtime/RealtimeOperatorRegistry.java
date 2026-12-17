package com.datacollect.realtime;

import com.datacollect.etl.EtlOperatorMeta.OperatorDef;
import com.datacollect.etl.EtlOperatorMeta.ParamField;
import org.springframework.stereotype.Component;

import java.util.*;

@Component
public class RealtimeOperatorRegistry {
    private final List<OperatorDef> operators = new ArrayList<>();
    private final Map<String, OperatorDef> index = new LinkedHashMap<>();

    public RealtimeOperatorRegistry() {
        // 1. 实时数据源（支持直接引用已纳管的实时数据源，或手工覆盖地址）
        add(new OperatorDef("rt_kafka_source", "RT_SOURCE", "实时数据源", "Kafka 接入", 0, 1, "从 Kafka Topic 实时消费 JSON 消息", List.of(
                f("datasourceId", "Kafka 数据源(可选)", "datasource_kafka", false, null, null, "选择已纳管 Kafka 数据源，留空则使用下方地址"),
                f("bootstrapServers", "Kafka 地址", "string", false, "kafka:9092", null, "kafka:9092"),
                f("topic", "Topic 名称", "string", true, "dc-sensor-stream", null, "dc-sensor-stream"),
                f("groupId", "消费组 ID", "string", true, "dc-rt-group", null, "dc-rt-group")
        )));
        add(new OperatorDef("rt_rabbitmq_source", "RT_SOURCE", "实时数据源", "RabbitMQ 接入", 0, 1, "从 RabbitMQ 队列实时消费消息", List.of(
                f("datasourceId", "RabbitMQ 数据源(可选)", "datasource_rabbitmq", false, null, null, "选择已纳管 RabbitMQ 数据源"),
                f("host", "主机地址", "string", false, "rabbitmq", null, "rabbitmq"),
                f("port", "端口", "number", false, 5672, null, "5672"),
                f("username", "用户名", "string", false, "dcmq", null, "dcmq"),
                f("password", "密码", "string", false, "DcMq@2026", null, ""),
                f("queue", "队列名", "string", true, "dc-queue", null, "dc-queue")
        )));
        add(new OperatorDef("rt_ws_source", "RT_SOURCE", "实时数据源", "WebSocket 接入", 0, 1, "连接 WebSocket 端点实时接收 JSON 帧", List.of(
                f("datasourceId", "WebSocket 数据源(可选)", "datasource_ws", false, null, null, "选择已纳管 WebSocket 数据源"),
                f("url", "WebSocket URL", "string", false, "ws://localhost:8080/ws/feed", null, "ws://...")
        )));

        // 2. 流式 JSON 与过滤算子
        add(new OperatorDef("rt_filter", "RT_PROCESS", "流式清洗转换", "数据过滤", 1, 1, "按字段比较表达式过滤实时记录", List.of(
                f("field", "过滤字段", "string", true, "status", null, "支持嵌套如 metrics.temp"),
                f("op", "操作符", "select", true, "NE", List.of("EQ", "NE", "GT", "LT", "CONTAINS", "NOT_NULL"), ""),
                f("value", "比较值", "string", false, "ERROR", null, "比较值")
        )));
        add(new OperatorDef("rt_json_split", "RT_PROCESS", "流式清洗转换", "JSON 拆分", 1, 1, "将 JSON 中的数组字段拆分为多条独立消息", List.of(
                f("arrayField", "数组字段路径", "string", true, "items", null, "例如: items 或 data.list"),
                f("keepParent", "保留父级字段", "boolean", false, true, null, "")
        )));
        add(new OperatorDef("rt_json_extract", "RT_PROCESS", "流式清洗转换", "JSON 提取", 1, 1, "使用 JsonPath 提取指定字段映射", List.of(
                f("mappings", "提取映射(JSON)", "code", true, "{\"device\":\"$.device\",\"temp\":\"$.metrics.temp\"}", null, "{\"新字段\":\"$.路径\"}")
        )));
        add(new OperatorDef("rt_json_flatten", "RT_PROCESS", "流式清洗转换", "JSON 扁平化", 1, 1, "将多层嵌套 JSON 拍平为单层键值对", List.of(
                f("separator", "层级连接符", "string", false, "_", null, "_")
        )));

        // 3. 批流共享无状态算子（清洗与数据安全）
        add(new OperatorDef("sec_mask", "RT_SHARED", "清洗与安全 (批流共享)", "数据脱敏", 1, 1, "对手机号/身份证/邮箱/文本实时脱敏", List.of(
                f("field", "目标字段", "string", true, "phone", null, "phone"),
                f("strategy", "脱敏策略", "select", true, "PHONE", List.of("PHONE", "ID_CARD", "EMAIL", "DEFAULT"), "")
        )));
        add(new OperatorDef("sec_sm4", "RT_SHARED", "清洗与安全 (批流共享)", "SM4国密加密", 1, 1, "使用国密 SM4 实时对称加解密字段", List.of(
                f("field", "目标字段", "string", true, "phone", null, "phone"),
                f("mode", "模式", "select", false, "ENCRYPT", List.of("ENCRYPT", "DECRYPT"), "")
        )));
        add(new OperatorDef("sec_md5", "RT_SHARED", "清洗与安全 (批流共享)", "MD5加密", 1, 1, "计算字段 MD5 摘要", List.of(
                f("field", "目标字段", "string", true, "device", null, "device")
        )));
        add(new OperatorDef("sec_base64", "RT_SHARED", "清洗与安全 (批流共享)", "Base64编码", 1, 1, "字段 Base64 编码/解码", List.of(
                f("field", "目标字段", "string", true, "device", null, "device"),
                f("mode", "模式", "select", false, "ENCODE", List.of("ENCODE", "DECODE"), "")
        )));
        add(new OperatorDef("sec_hex", "RT_SHARED", "清洗与安全 (批流共享)", "HEX编码", 1, 1, "字段十六进制编码/解码", List.of(
                f("field", "目标字段", "string", true, "device", null, "device"),
                f("mode", "模式", "select", false, "ENCODE", List.of("ENCODE", "DECODE"), "")
        )));
        add(new OperatorDef("clean_fill", "RT_SHARED", "清洗与安全 (批流共享)", "空值填充", 1, 1, "字段为空或缺失时填充默认值", List.of(
                f("field", "字段名", "string", true, "status", null, "status"),
                f("fillValue", "填充默认值", "string", true, "UNKNOWN", null, "默认值")
        )));
        add(new OperatorDef("clean_replace", "RT_SHARED", "清洗与安全 (批流共享)", "文本替换", 1, 1, "固定字符串替换", List.of(
                f("field", "字段名", "string", true, "status", null, "status"),
                f("search", "查找内容", "string", true, "OK", null, "查找文本"),
                f("replacement", "替换为", "string", true, "NORMAL", null, "替换文本")
        )));
        add(new OperatorDef("regex_replace", "RT_SHARED", "清洗与安全 (批流共享)", "正则替换", 1, 1, "按正则表达式替换字段文本", List.of(
                f("field", "字段名", "string", true, "device", null, "device"),
                f("pattern", "正则表达式", "string", true, "[^a-zA-Z0-9_-]", null, "正则表达式"),
                f("replacement", "替换为", "string", false, "", null, "")
        )));
        add(new OperatorDef("clean_transform", "RT_SHARED", "清洗与安全 (批流共享)", "去除首尾空格", 1, 1, "清理文本字段首尾空白字符", List.of(
                f("field", "字段名", "string", true, "device", null, "device")
        )));
        add(new OperatorDef("case_convert", "RT_SHARED", "清洗与安全 (批流共享)", "大小写转换", 1, 1, "转换文本字段大小写", List.of(
                f("field", "字段名", "string", true, "status", null, "status"),
                f("mode", "模式", "select", true, "UPPER", List.of("UPPER", "LOWER"), "")
        )));
        add(new OperatorDef("clean_add_col", "RT_SHARED", "清洗与安全 (批流共享)", "新增列", 1, 1, "写入固定值或按当前记录的数值字段计算", List.of(
                f("targetField", "新增字段名", "string", true, "source_tag", null, "source_tag"),
                f("valueMode", "取值方式", "select", false, "CONSTANT", List.of("CONSTANT","EXPRESSION"), ""),
                f("expr", "常量值", "string", true, "REALTIME_STREAM", null, "常量值")
        )));
        add(new OperatorDef("clean_drop_col", "RT_SHARED", "清洗与安全 (批流共享)", "删除字段", 1, 1, "移除不需要输出的字段", List.of(
                f("fields", "删除字段(逗号分隔)", "string", true, "debug_info", null, "col1,col2")
        )));

        // 4. 实时分发输出（算子库展示通用输出：动态表输出 / 固定表输出 / Kafka 输出 / RabbitMQ 输出 / WebSocket 输出）
        add(new OperatorDef("rt_dynamic_table_sink", "RT_SINK", "实时分发输出", "动态表输出", 1, 0, "自动根据数据内的 JSON 字段在输出表中创建字段并写入", List.of(
                f("datasourceId", "目标数据源", "datasource", true, 1, null, "选择数据源"),
                f("tableName", "目标表名", "string", true, "rt_sensor_dynamic", null, "rt_sensor_dynamic")
        )));
        add(new OperatorDef("rt_table_sink", "RT_SINK", "实时分发输出", "固定表输出", 1, 0, "将清洗后记录写入指定表", List.of(
                f("datasourceId", "目标数据源", "datasource", true, 1, null, "选择数据源"),
                f("tableName", "目标表名", "string", true, "rt_sensor_fixed", null, "rt_sensor_fixed")
        )));
        add(new OperatorDef("rt_kafka_sink", "RT_SINK", "实时分发输出", "Kafka 输出", 1, 0, "将处理结果转发至目标 Kafka Topic", List.of(
                f("datasourceId", "Kafka 数据源(可选)", "datasource_kafka", false, null, null, "选择已纳管 Kafka 数据源"),
                f("bootstrapServers", "Kafka 地址", "string", false, "kafka:9092", null, "kafka:9092"),
                f("topic", "目标 Topic", "string", true, "dc-sensor-cleaned", null, "dc-sensor-cleaned")
        )));
        add(new OperatorDef("rt_rabbitmq_sink", "RT_SINK", "实时分发输出", "RabbitMQ 输出", 1, 0, "将处理结果实时推送至目标 RabbitMQ 队列", List.of(
                f("datasourceId", "RabbitMQ 数据源(可选)", "datasource_rabbitmq", false, null, null, "选择已纳管 RabbitMQ 数据源"),
                f("host", "主机地址", "string", false, "rabbitmq", null, "rabbitmq"),
                f("port", "端口", "number", false, 5672, null, "5672"),
                f("username", "用户名", "string", false, "dcmq", null, "dcmq"),
                f("password", "密码", "string", false, "DcMq@2026", null, ""),
                f("queue", "目标队列名", "string", true, "dc-out-queue", null, "dc-out-queue")
        )));
        add(new OperatorDef("rt_ws_sink", "RT_SINK", "实时分发输出", "WebSocket 输出", 1, 0, "将处理结果以 JSON 帧推送至目标 WebSocket 端点", List.of(
                f("datasourceId", "WebSocket 数据源(可选)", "datasource_ws", false, null, null, "选择已纳管 WebSocket 数据源"),
                f("url", "WebSocket URL", "string", false, "ws://localhost:8080/ws/output", null, "ws://...")
        )));

        // 历史业务算子兼容定义（仅保留后端校验/运行解析，不在算子库中展示）
        addLegacy(new OperatorDef("rt_ontology_track_sink", "RT_SINK", "实时分发输出", "本体时空轨迹输出", 1, 0, "按业务主键 (pkValue/mmsi/icao) 与经纬度直写三期三维态势轨迹表", List.of(
                f("ontologyCode", "本体编码", "string", true, "maritime_air_kg", null, "例如: maritime_air_kg")
        )));
    }

    private void add(OperatorDef def) {
        operators.add(def);
        index.put(def.operatorKey(), def);
    }

    private void addLegacy(OperatorDef def) {
        index.put(def.operatorKey(), def);
    }

    private ParamField f(String name, String label, String type, boolean req, Object defVal, List<String> opts, String ph) {
        return new ParamField(name, label, type, req, defVal, opts, ph);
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
