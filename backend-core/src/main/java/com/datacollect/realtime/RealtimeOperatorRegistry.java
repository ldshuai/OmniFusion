package com.datacollect.realtime;

import com.datacollect.etl.EtlOperatorMeta.OperatorDef;
import com.datacollect.etl.EtlOperatorMeta.ParamField;
import org.springframework.stereotype.Component;

import java.util.*;

@Component
public class RealtimeOperatorRegistry {
    private final List<OperatorDef> operators = new ArrayList<>();

    public RealtimeOperatorRegistry() {
        // 1. 实时数据源
        operators.add(new OperatorDef("rt_kafka_source", "RT_SOURCE", "实时数据源", "Kafka 接入", 0, 1, "从 Kafka Topic 实时消费 JSON 消息", List.of(
                f("bootstrapServers", "Kafka 地址", "string", true, "kafka:9092", null, "kafka:9092"),
                f("topic", "Topic 名称", "string", true, "dc-sensor-stream", null, "dc-sensor-stream"),
                f("groupId", "消费组 ID", "string", true, "dc-rt-group", null, "dc-rt-group")
        )));
        operators.add(new OperatorDef("rt_rabbitmq_source", "RT_SOURCE", "实时数据源", "RabbitMQ 接入", 0, 1, "从 RabbitMQ 队列实时消费消息", List.of(
                f("host", "主机地址", "string", true, "rabbitmq", null, "rabbitmq"),
                f("port", "端口", "number", true, 5672, null, "5672"),
                f("username", "用户名", "string", false, "dcmq", null, "dcmq"),
                f("password", "密码", "string", false, "DcMq@2026", null, ""),
                f("queue", "队列名", "string", true, "dc-queue", null, "dc-queue")
        )));
        operators.add(new OperatorDef("rt_ws_source", "RT_SOURCE", "实时数据源", "WebSocket 接入", 0, 1, "连接 WebSocket 端点实时接收 JSON 帧", List.of(
                f("url", "WebSocket URL", "string", true, "ws://localhost:8080/ws/feed", null, "ws://...")
        )));

        // 2. 流式处理算子
        operators.add(new OperatorDef("rt_filter", "RT_PROCESS", "流式清洗转换", "数据过滤", 1, 1, "按字段比较表达式过滤实时记录", List.of(
                f("field", "过滤字段", "string", true, "status", null, "支持嵌套如 metrics.temp"),
                f("op", "操作符", "select", true, "NE", List.of("EQ", "NE", "GT", "LT", "CONTAINS", "NOT_NULL"), ""),
                f("value", "比较值", "string", false, "ERROR", null, "比较值")
        )));
        operators.add(new OperatorDef("rt_json_split", "RT_PROCESS", "流式清洗转换", "JSON 拆分", 1, 1, "将 JSON 中的数组字段拆分为多条独立消息", List.of(
                f("arrayField", "数组字段路径", "string", true, "items", null, "例如: items 或 data.list"),
                f("keepParent", "保留父级字段", "boolean", false, true, null, "")
        )));
        operators.add(new OperatorDef("rt_json_extract", "RT_PROCESS", "流式清洗转换", "JSON 提取", 1, 1, "使用 JsonPath 提取指定字段映射", List.of(
                f("mappings", "提取映射(JSON)", "code", true, "{\"device\":\"$.device\",\"temp\":\"$.metrics.temp\"}", null, "{\"新字段\":\"$.路径\"}")
        )));
        operators.add(new OperatorDef("rt_json_flatten", "RT_PROCESS", "流式清洗转换", "JSON 扁平化", 1, 1, "将多层嵌套 JSON 拍平为单层键值对", List.of(
                f("separator", "层级连接符", "string", false, "_", null, "_")
        )));

        // 3. 实时分发输出
        operators.add(new OperatorDef("rt_dynamic_table_sink", "RT_SINK", "实时分发输出", "动态表输出", 1, 0, "自动根据 JSON 字段在目标表动态新增列并写入", List.of(
                f("datasourceId", "目标数据源", "datasource", true, 1, null, "选择数据源"),
                f("tableName", "目标表名", "string", true, "rt_sensor_dynamic", null, "rt_sensor_dynamic")
        )));
        operators.add(new OperatorDef("rt_table_sink", "RT_SINK", "实时分发输出", "固定表输出", 1, 0, "将清洗后记录写入指定表", List.of(
                f("datasourceId", "目标数据源", "datasource", true, 1, null, "选择数据源"),
                f("tableName", "目标表名", "string", true, "rt_sensor_fixed", null, "rt_sensor_fixed")
        )));
        operators.add(new OperatorDef("rt_kafka_sink", "RT_SINK", "实时分发输出", "Kafka 输出", 1, 0, "将处理结果转发至目标 Kafka Topic", List.of(
                f("bootstrapServers", "Kafka 地址", "string", true, "kafka:9092", null, "kafka:9092"),
                f("topic", "目标 Topic", "string", true, "dc-sensor-cleaned", null, "dc-sensor-cleaned")
        )));
    }

    private ParamField f(String name, String label, String type, boolean req, Object defVal, List<String> opts, String ph) {
        return new ParamField(name, label, type, req, defVal, opts, ph);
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
