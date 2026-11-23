package com.datacollect.realtime;

import com.datacollect.common.BusinessException;
import com.datacollect.etl.DagModels.DagDefinition;
import com.datacollect.etl.DagModels.DagEdge;
import com.datacollect.etl.DagModels.DagNode;
import com.datacollect.gis.GisSituationService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.*;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

@Service
@Order(30)
public class RealtimeJobManager implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final StreamTransformProcessor processor;
    private final DynamicTableWriter dynamicTableWriter;
    private final GisSituationService gisSituationService;
    private final String defaultKafkaBootstrap;

    private final Map<Long, RunningJobContext> runningJobs = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newCachedThreadPool();

    public RealtimeJobManager(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            StreamTransformProcessor processor,
            DynamicTableWriter dynamicTableWriter,
            GisSituationService gisSituationService,
            @Value("${KAFKA_BOOTSTRAP_SERVERS:kafka:9092}") String defaultKafkaBootstrap) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.processor = processor;
        this.dynamicTableWriter = dynamicTableWriter;
        this.gisSituationService = gisSituationService;
        this.defaultKafkaBootstrap = defaultKafkaBootstrap;
    }

    static class RunningJobContext {
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicLong inCount = new AtomicLong(0);
        final AtomicLong outCount = new AtomicLong(0);
        final AtomicLong errCount = new AtomicLong(0);
        final Deque<String> recentLogs = new ConcurrentLinkedDeque<>();
        volatile String lastMessageAt = "";
        volatile Future<?> future;
        volatile Runnable stopper;

        void log(String msg) {
            String line = "[" + Instant.now().toString().substring(11, 19) + "] " + msg;
            recentLogs.addFirst(line);
            while (recentLogs.size() > 30) recentLogs.removeLast();
        }

        Map<String, Object> metrics() {
            return Map.of(
                    "inCount", inCount.get(),
                    "outCount", outCount.get(),
                    "errCount", errCount.get(),
                    "lastMessageAt", lastMessageAt,
                    "recentLogs", new ArrayList<>(recentLogs)
            );
        }
    }

    @Override
    public void run(ApplicationArguments args) {
        Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM rt_stream_job", Integer.class);
        if (cnt == null || cnt == 0) {
            List<Long> dsIds = jdbc.queryForList("SELECT id FROM ds_datasource ORDER BY id ASC LIMIT 1", Long.class);
            long dsId = dsIds.isEmpty() ? 1L : dsIds.get(0);
            String sampleDag = """
                    {
                      "version": "1.0",
                      "nodes": [
                        {"id": "rt_s1", "operatorKey": "rt_kafka_source", "label": "Kafka 传感器流", "position": {"x": 80, "y": 140}, "params": {"bootstrapServers": "%s", "topic": "dc-sensor-stream", "groupId": "dc-rt-demo-group"}},
                        {"id": "rt_p1", "operatorKey": "rt_filter", "label": "过滤异常状态", "position": {"x": 320, "y": 140}, "params": {"field": "status", "op": "NE", "value": "ERROR"}},
                        {"id": "rt_p2", "operatorKey": "rt_json_flatten", "label": "JSON 扁平化", "position": {"x": 560, "y": 140}, "params": {"separator": "_"}},
                        {"id": "rt_k1", "operatorKey": "rt_dynamic_table_sink", "label": "动态表输出", "position": {"x": 800, "y": 140}, "params": {"datasourceId": %d, "tableName": "rt_sensor_dynamic"}}
                      ],
                      "edges": [
                        {"id": "re1", "source": "rt_s1", "target": "rt_p1"},
                        {"id": "re2", "source": "rt_p1", "target": "rt_p2"},
                        {"id": "re3", "source": "rt_p2", "target": "rt_k1"}
                      ]
                    }
                    """.formatted(defaultKafkaBootstrap, dsId);
            jdbc.update("INSERT INTO rt_stream_job (name, dag_json, status) VALUES (?, CAST(? AS JSONB), 'STOPPED')",
                    "传感器实时流清洗与动态入库（示例）", sampleDag);
        }
    }

    public List<Map<String, Object>> list() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, name, status, metrics_json, created_at, updated_at FROM rt_stream_job ORDER BY id DESC");
        for (Map<String, Object> r : rows) {
            Long id = ((Number) r.get("id")).longValue();
            RunningJobContext ctx = runningJobs.get(id);
            if (ctx != null && ctx.running.get()) {
                r.put("status", "RUNNING");
                r.put("liveMetrics", ctx.metrics());
            } else {
                r.put("status", "STOPPED");
            }
        }
        return rows;
    }

    public Map<String, Object> getById(Long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM rt_stream_job WHERE id = ?", id);
        if (rows.isEmpty()) throw new BusinessException(404, "实时流任务不存在: " + id);
        Map<String, Object> rec = rows.get(0);
        try {
            rec.put("dag", objectMapper.readValue(rec.get("dag_json").toString(), DagDefinition.class));
        } catch (Exception e) {
            rec.put("dag", new DagDefinition("1.0", List.of(), List.of()));
        }
        RunningJobContext ctx = runningJobs.get(id);
        rec.put("status", ctx != null && ctx.running.get() ? "RUNNING" : "STOPPED");
        rec.put("liveMetrics", ctx != null ? ctx.metrics() : Map.of("inCount", 0, "outCount", 0, "errCount", 0, "recentLogs", List.of()));
        return rec;
    }

    public Long create(String name, DagDefinition dag, Long userId) {
        return jdbc.queryForObject(
                "INSERT INTO rt_stream_job (name, dag_json, status, created_by) VALUES (?, CAST(? AS JSONB), 'STOPPED', ?) RETURNING id",
                Long.class, name, toJson(dag), userId);
    }

    public void update(Long id, String name, DagDefinition dag) {
        jdbc.update("UPDATE rt_stream_job SET name=?, dag_json=CAST(? AS JSONB), updated_at=NOW() WHERE id=?",
                name, toJson(dag), id);
    }

    public void delete(Long id) {
        stopJob(id);
        jdbc.update("DELETE FROM rt_stream_job WHERE id = ?", id);
    }

    public Map<String, Object> startJob(Long id) {
        if (runningJobs.containsKey(id) && runningJobs.get(id).running.get()) {
            return Map.of("status", "RUNNING", "message", "作业已在运行中");
        }
        Map<String, Object> rec = getById(id);
        DagDefinition dag = (DagDefinition) rec.get("dag");
        List<DagNode> ordered = topoOrder(dag);
        DagNode source = ordered.stream().filter(n -> n.operatorKey().endsWith("_source")).findFirst()
                .orElseThrow(() -> new BusinessException("实时流画布缺少数据源节点 (Kafka/RabbitMQ/WebSocket)"));
        List<DagNode> processNodes = ordered.stream()
                .filter(n -> !n.operatorKey().endsWith("_source") && !n.operatorKey().endsWith("_sink")).toList();
        List<DagNode> sinkNodes = ordered.stream()
                .filter(n -> n.operatorKey().endsWith("_sink")).toList();

        RunningJobContext ctx = new RunningJobContext();
        ctx.log("实时流作业启动，数据源: " + source.label());
        runningJobs.put(id, ctx);
        jdbc.update("UPDATE rt_stream_job SET status = 'RUNNING', updated_at = NOW() WHERE id = ?", id);

        ctx.future = executor.submit(() -> {
            try {
                switch (source.operatorKey()) {
                    case "rt_kafka_source" -> runKafkaLoop(ctx, source, processNodes, sinkNodes);
                    case "rt_rabbitmq_source" -> runRabbitLoop(ctx, source, processNodes, sinkNodes);
                    case "rt_ws_source" -> runWebSocketLoop(ctx, source, processNodes, sinkNodes);
                    default -> ctx.log("未知实时源: " + source.operatorKey());
                }
            } catch (Exception e) {
                ctx.errCount.incrementAndGet();
                ctx.log("作业异常退出: " + e.getMessage());
            } finally {
                ctx.running.set(false);
                jdbc.update("UPDATE rt_stream_job SET status = 'STOPPED', metrics_json = CAST(? AS JSONB), updated_at = NOW() WHERE id = ?",
                        toJson(ctx.metrics()), id);
            }
        });
        return Map.of("status", "RUNNING", "message", "实时流作业已启动");
    }

    public Map<String, Object> stopJob(Long id) {
        RunningJobContext ctx = runningJobs.remove(id);
        if (ctx != null) {
            ctx.running.set(false);
            if (ctx.stopper != null) {
                try { ctx.stopper.run(); } catch (Exception ignored) {}
            }
            if (ctx.future != null) ctx.future.cancel(true);
            ctx.log("实时流作业已停止");
            jdbc.update("UPDATE rt_stream_job SET status = 'STOPPED', metrics_json = CAST(? AS JSONB), updated_at = NOW() WHERE id = ?",
                    toJson(ctx.metrics()), id);
        }
        return Map.of("status", "STOPPED");
    }

    public Map<String, Object> simulateMessage(Long id, String jsonMessage, boolean sendViaKafka) {
        Map<String, Object> rec = getById(id);
        DagDefinition dag = (DagDefinition) rec.get("dag");
        List<DagNode> ordered = topoOrder(dag);
        DagNode source = ordered.stream().filter(n -> n.operatorKey().endsWith("_source")).findFirst().orElse(null);

        if (sendViaKafka && source != null && "rt_kafka_source".equals(source.operatorKey())) {
            String bs = str(source.safeParams().get("bootstrapServers"), defaultKafkaBootstrap);
            String topic = str(source.safeParams().get("topic"), "dc-sensor-stream");
            Properties props = new Properties();
            props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bs);
            props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
            props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
            try (KafkaProducer<String, String> producer = new KafkaProducer<>(props)) {
                producer.send(new ProducerRecord<>(topic, jsonMessage)).get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new BusinessException("发送测试消息到 Kafka 失败: " + e.getMessage());
            }
            return Map.of("sentToKafka", true, "topic", topic);
        }

        // 本地直接试跑管线并返回结果
        List<DagNode> processNodes = ordered.stream()
                .filter(n -> !n.operatorKey().endsWith("_source") && !n.operatorKey().endsWith("_sink")).toList();
        try {
            Map<String, Object> input = objectMapper.readValue(jsonMessage, new TypeReference<>() {});
            List<Map<String, Object>> output = processor.applyOperators(input, processNodes);
            return Map.of("sentToKafka", false, "outputRecords", output);
        } catch (Exception e) {
            throw new BusinessException("测试消息解析或处理失败: " + e.getMessage());
        }
    }

    private void runKafkaLoop(RunningJobContext ctx, DagNode source, List<DagNode> processNodes, List<DagNode> sinkNodes) {
        Map<String, Object> p = source.safeParams();
        String bs = str(p.get("bootstrapServers"), defaultKafkaBootstrap);
        String topic = str(p.get("topic"), "dc-sensor-stream");
        String groupId = str(p.get("groupId"), "dc-rt-group");

        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bs);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "true");

        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of(topic));
            ctx.stopper = consumer::wakeup;
            ctx.log("已订阅 Kafka Topic: " + topic + " (" + bs + ")");
            while (ctx.running.get()) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
                for (ConsumerRecord<String, String> cr : records) {
                    handleRawMessage(ctx, cr.value(), processNodes, sinkNodes);
                }
            }
        } catch (org.apache.kafka.common.errors.WakeupException ignored) {
            ctx.log("Kafka 消费者已正常唤醒退出");
        }
    }

    private void runRabbitLoop(RunningJobContext ctx, DagNode source, List<DagNode> processNodes, List<DagNode> sinkNodes) throws Exception {
        Map<String, Object> p = source.safeParams();
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(str(p.get("host"), "rabbitmq"));
        factory.setPort(Integer.parseInt(str(p.get("port"), "5672")));
        factory.setUsername(str(p.get("username"), "dcmq"));
        factory.setPassword(str(p.get("password"), "DcMq@2026"));
        String queue = str(p.get("queue"), "dc-queue");

        try (Connection conn = factory.newConnection(); Channel ch = conn.createChannel()) {
            ch.queueDeclare(queue, true, false, false, null);
            ctx.log("已连接 RabbitMQ 队列: " + queue);
            DeliverCallback cb = (tag, delivery) -> {
                String body = new String(delivery.getBody(), StandardCharsets.UTF_8);
                handleRawMessage(ctx, body, processNodes, sinkNodes);
            };
            String consumerTag = ch.basicConsume(queue, true, cb, tag -> {});
            ctx.stopper = () -> { try { ch.basicCancel(consumerTag); } catch (Exception ignored) {} };
            while (ctx.running.get()) {
                Thread.sleep(500);
            }
        }
    }

    private void runWebSocketLoop(RunningJobContext ctx, DagNode source, List<DagNode> processNodes, List<DagNode> sinkNodes) throws Exception {
        String url = str(source.safeParams().get("url"), "");
        HttpClient client = HttpClient.newHttpClient();
        StringBuilder frameBuf = new StringBuilder();
        WebSocket ws = client.newWebSocketBuilder()
                .buildAsync(URI.create(url), new WebSocket.Listener() {
                    @Override
                    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                        frameBuf.append(data);
                        if (last) {
                            handleRawMessage(ctx, frameBuf.toString(), processNodes, sinkNodes);
                            frameBuf.setLength(0);
                        }
                        webSocket.request(1);
                        return null;
                    }
                }).get(10, TimeUnit.SECONDS);
        ctx.stopper = () -> ws.sendClose(WebSocket.NORMAL_CLOSURE, "stop");
        ctx.log("已连接 WebSocket 实时源: " + url);
        while (ctx.running.get()) {
            Thread.sleep(500);
        }
    }

    private void handleRawMessage(RunningJobContext ctx, String rawJson, List<DagNode> processNodes, List<DagNode> sinkNodes) {
        ctx.inCount.incrementAndGet();
        ctx.lastMessageAt = Instant.now().toString();
        try {
            Map<String, Object> rec = objectMapper.readValue(rawJson, new TypeReference<>() {});
            List<Map<String, Object>> outputs = processor.applyOperators(rec, processNodes);
            for (Map<String, Object> out : outputs) {
                for (DagNode sink : sinkNodes) {
                    writeSink(sink, out);
                }
                ctx.outCount.incrementAndGet();
            }
            ctx.log("处理成功 -> 输出 " + outputs.size() + " 条记录");
        } catch (Exception e) {
            ctx.errCount.incrementAndGet();
            ctx.log("处理失败: " + e.getMessage());
        }
    }

    private void writeSink(DagNode sink, Map<String, Object> record) throws Exception {
        Map<String, Object> p = sink.safeParams();
        switch (sink.operatorKey()) {
            case "rt_dynamic_table_sink" -> {
                String tbl = str(p.get("tableName"), "rt_dynamic_out");
                if (tbl.startsWith("ont_track:")) {
                    forwardTrackRecord(tbl.substring("ont_track:".length()), record);
                } else {
                    dynamicTableWriter.writeRecord(Long.parseLong(str(p.get("datasourceId"), "1")), tbl, record, true);
                }
            }
            case "rt_ontology_track_sink" -> forwardTrackRecord(str(p.get("ontologyCode"), "maritime_air_kg"), record);
            case "rt_table_sink" -> dynamicTableWriter.writeRecord(
                    Long.parseLong(str(p.get("datasourceId"), "1")),
                    str(p.get("tableName"), "rt_fixed_out"),
                    record, false);
            case "rt_kafka_sink" -> {
                Properties props = new Properties();
                props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, str(p.get("bootstrapServers"), defaultKafkaBootstrap));
                props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
                props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
                try (KafkaProducer<String, String> prod = new KafkaProducer<>(props)) {
                    prod.send(new ProducerRecord<>(str(p.get("topic"), "dc-out"), objectMapper.writeValueAsString(record))).get(5, TimeUnit.SECONDS);
                }
            }
        }
    }

    private void forwardTrackRecord(String ontologyCode, Map<String, Object> record) {
        Object pk = record.getOrDefault("pkValue", record.getOrDefault("mmsi", record.get("icao")));
        Object lng = record.getOrDefault("lng", record.get("longitude"));
        Object lat = record.getOrDefault("lat", record.get("latitude"));
        if (pk == null || lng == null || lat == null) return;
        double alt = record.get("altitude") != null ? Double.parseDouble(record.get("altitude").toString()) : 0;
        double spd = record.get("speed") != null ? Double.parseDouble(record.get("speed").toString()) : 0;
        double hdg = record.get("heading") != null ? Double.parseDouble(record.get("heading").toString()) : 0;
        gisSituationService.ingestTrackByPk(ontologyCode, pk.toString(),
                Double.parseDouble(lng.toString()), Double.parseDouble(lat.toString()), alt, spd, hdg);
    }

    private List<DagNode> topoOrder(DagDefinition dag) {
        Map<String, DagNode> map = new LinkedHashMap<>();
        Map<String, Integer> deg = new HashMap<>();
        Map<String, List<String>> adj = new HashMap<>();
        for (DagNode n : dag.safeNodes()) {
            map.put(n.id(), n);
            deg.put(n.id(), 0);
            adj.put(n.id(), new ArrayList<>());
        }
        for (DagEdge e : dag.safeEdges()) {
            if (map.containsKey(e.source()) && map.containsKey(e.target())) {
                adj.get(e.source()).add(e.target());
                deg.put(e.target(), deg.get(e.target()) + 1);
            }
        }
        Queue<String> q = new LinkedList<>();
        deg.forEach((k, v) -> { if (v == 0) q.add(k); });
        List<DagNode> res = new ArrayList<>();
        while (!q.isEmpty()) {
            String cur = q.poll();
            res.add(map.get(cur));
            for (String nxt : adj.get(cur)) {
                int nd = deg.get(nxt) - 1;
                deg.put(nxt, nd);
                if (nd == 0) q.add(nxt);
            }
        }
        return res;
    }

    private String str(Object o, String def) {
        if (o == null) return def;
        String s = o.toString().trim();
        return s.isEmpty() ? def : s;
    }

    private String toJson(Object obj) {
        try { return objectMapper.writeValueAsString(obj); } catch (Exception e) { return "{}"; }
    }
}
