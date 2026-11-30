package com.datacollect.realtime;

import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.datasource.StreamDataSourceAdapter;
import com.datacollect.etl.DagModels.DagDefinition;
import com.datacollect.etl.DagModels.DagNode;
import com.datacollect.etl.DagModels.ValidationResult;
import com.datacollect.etl.DagValidator;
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
    private final DataSourceService dataSourceService;
    private final DagValidator dagValidator;
    private final RealtimeOperatorRegistry operatorRegistry;
    private final String defaultKafkaBootstrap;

    private final Map<Long, RunningJobContext> runningJobs = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newCachedThreadPool();

    public RealtimeJobManager(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            StreamTransformProcessor processor,
            DynamicTableWriter dynamicTableWriter,
            GisSituationService gisSituationService,
            DataSourceService dataSourceService,
            DagValidator dagValidator,
            RealtimeOperatorRegistry operatorRegistry,
            @Value("${KAFKA_BOOTSTRAP_SERVERS:kafka:9092}") String defaultKafkaBootstrap) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.processor = processor;
        this.dynamicTableWriter = dynamicTableWriter;
        this.gisSituationService = gisSituationService;
        this.dataSourceService = dataSourceService;
        this.dagValidator = dagValidator;
        this.operatorRegistry = operatorRegistry;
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
            while (recentLogs.size() > 50) recentLogs.removeLast();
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
        // 自动注册一个默认 Kafka 实时数据源，方便在「数据源与文件」和实时流画布中开箱复用
        Integer kafkaDsCnt = jdbc.queryForObject("SELECT COUNT(*) FROM ds_datasource WHERE ds_type = 'KAFKA'", Integer.class);
        Long kafkaDsId = null;
        if (kafkaDsCnt == null || kafkaDsCnt == 0) {
            try {
                String[] parts = defaultKafkaBootstrap.split(":");
                String kHost = parts[0];
                int kPort = parts.length > 1 ? Integer.parseInt(parts[1]) : 9092;
                kafkaDsId = jdbc.queryForObject(
                        "INSERT INTO ds_datasource (name, ds_type, host, port, database_name, created_by) " +
                        "VALUES (?, 'KAFKA', ?, ?, 'dc-sensor-stream', 1) RETURNING id",
                        Long.class, "平台 Kafka 集群 (示例)", kHost, kPort);
            } catch (Exception ignored) {
            }
        } else {
            List<Long> ids = jdbc.queryForList("SELECT id FROM ds_datasource WHERE ds_type = 'KAFKA' ORDER BY id ASC LIMIT 1", Long.class);
            if (!ids.isEmpty()) kafkaDsId = ids.get(0);
        }

        Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM rt_stream_job", Integer.class);
        if (cnt == null || cnt == 0) {
            List<Long> dsIds = jdbc.queryForList("SELECT id FROM ds_datasource WHERE ds_type = 'POSTGRESQL' ORDER BY id ASC LIMIT 1", Long.class);
            long dsId = dsIds.isEmpty() ? 1L : dsIds.get(0);
            String kafkaDsField = kafkaDsId != null ? "\"datasourceId\": " + kafkaDsId + ", " : "";
            String sampleDag = """
                    {
                      "version": "1.0",
                      "nodes": [
                        {"id": "rt_s1", "operatorKey": "rt_kafka_source", "label": "Kafka 传感器流", "position": {"x": 80, "y": 140}, "params": {%s"bootstrapServers": "%s", "topic": "dc-sensor-stream", "groupId": "dc-rt-demo-group"}},
                        {"id": "rt_p1", "operatorKey": "rt_filter", "label": "过滤异常状态", "position": {"x": 390, "y": 140}, "params": {"field": "status", "op": "NE", "value": "ERROR"}},
                        {"id": "rt_p2", "operatorKey": "rt_json_flatten", "label": "JSON 扁平化", "position": {"x": 700, "y": 140}, "params": {"separator": "_"}},
                        {"id": "rt_k1", "operatorKey": "rt_dynamic_table_sink", "label": "动态表输出", "position": {"x": 1010, "y": 140}, "params": {"datasourceId": %d, "tableName": "rt_sensor_dynamic"}}
                      ],
                      "edges": [
                        {"id": "re1", "source": "rt_s1", "target": "rt_p1"},
                        {"id": "re2", "source": "rt_p1", "target": "rt_p2"},
                        {"id": "re3", "source": "rt_p2", "target": "rt_k1"}
                      ]
                    }
                    """.formatted(kafkaDsField, defaultKafkaBootstrap, dsId);
            jdbc.update("INSERT INTO rt_stream_job (name, dag_json, status) VALUES (?, CAST(? AS JSONB), 'STOPPED')",
                    "传感器实时流清洗与动态入库（示例）", sampleDag);
        }
    }

    public ValidationResult validate(DagDefinition dag) {
        return dagValidator.validateRealtime(dag, operatorRegistry::find);
    }

    public Map<String, Object> previewDag(DagDefinition dag, String jsonMessage) {
        ValidationResult vr = validate(dag);
        if (!vr.valid()) {
            String err = !vr.graphErrors().isEmpty() ? vr.graphErrors().get(0)
                    : (!vr.nodeErrors().isEmpty() ? vr.nodeErrors().get(0).nodeLabel() + ": " + vr.nodeErrors().get(0).message() : "画布校验未通过");
            throw new BusinessException("参数校验失败: " + err);
        }
        try {
            List<DagNode> ordered = dagValidator.topologicalOrder(dag);
            Map<String, Object> input = objectMapper.readValue(jsonMessage, new TypeReference<>() {});
            return processor.tracePipeline(input, ordered);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("测试消息解析或试跑失败: " + e.getMessage());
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
        List<DagNode> ordered = dagValidator.topologicalOrder(dag);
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
        List<DagNode> ordered = dagValidator.topologicalOrder(dag);
        DagNode source = ordered.stream().filter(n -> n.operatorKey().endsWith("_source")).findFirst().orElse(null);

        if (sendViaKafka && source != null && "rt_kafka_source".equals(source.operatorKey())) {
            String bs = resolveKafkaBootstrap(source.safeParams());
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
            return Map.of("sentToKafka", true, "topic", topic, "bootstrapServers", bs);
        }

        // 本地逐节点试跑并返回每节点预览结果
        try {
            Map<String, Object> input = objectMapper.readValue(jsonMessage, new TypeReference<>() {});
            Map<String, Object> trace = processor.tracePipeline(input, ordered);
            trace.put("sentToKafka", false);
            return trace;
        } catch (Exception e) {
            throw new BusinessException("测试消息解析或处理失败: " + e.getMessage());
        }
    }

    private String resolveKafkaBootstrap(Map<String, Object> p) {
        Long dsId = parseLong(p.get("datasourceId"));
        if (dsId != null) {
            try {
                DataSourceConfigDto.ConnInfo info = dataSourceService.getConnInfo(dsId);
                return StreamDataSourceAdapter.resolveKafkaBootstrap(info);
            } catch (Exception ignored) {
            }
        }
        return str(p.get("bootstrapServers"), defaultKafkaBootstrap);
    }

    private void runKafkaLoop(RunningJobContext ctx, DagNode source, List<DagNode> processNodes, List<DagNode> sinkNodes) {
        Map<String, Object> p = source.safeParams();
        String bs = resolveKafkaBootstrap(p);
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
        String host = str(p.get("host"), "rabbitmq");
        int port = Integer.parseInt(str(p.get("port"), "5672"));
        String username = str(p.get("username"), "dcmq");
        String password = str(p.get("password"), "DcMq@2026");

        Long dsId = parseLong(p.get("datasourceId"));
        if (dsId != null) {
            DataSourceConfigDto.ConnInfo info = dataSourceService.getConnInfo(dsId);
            host = info.host();
            if (info.port() != null) port = info.port();
            if (info.username() != null && !info.username().isBlank()) username = info.username();
            if (info.plainPassword() != null && !info.plainPassword().isBlank()) password = info.plainPassword();
        }

        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(host);
        factory.setPort(port);
        factory.setUsername(username);
        factory.setPassword(password);
        String queue = str(p.get("queue"), "dc-queue");

        try (Connection conn = factory.newConnection(); Channel ch = conn.createChannel()) {
            ch.queueDeclare(queue, true, false, false, null);
            ctx.log("已连接 RabbitMQ 队列: " + queue + " (" + host + ":" + port + ")");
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
        Map<String, Object> p = source.safeParams();
        String url = str(p.get("url"), "");
        Long dsId = parseLong(p.get("datasourceId"));
        if (dsId != null) {
            DataSourceConfigDto.ConnInfo info = dataSourceService.getConnInfo(dsId);
            url = StreamDataSourceAdapter.resolveWebSocketUrl(info);
        }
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
                    str(p.get("tableName"), "rt_sensor_fixed"),
                    record, false);
            case "rt_kafka_sink" -> {
                Properties props = new Properties();
                props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, resolveKafkaBootstrap(p));
                props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
                props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
                try (KafkaProducer<String, String> prod = new KafkaProducer<>(props)) {
                    prod.send(new ProducerRecord<>(str(p.get("topic"), "dc-out"), objectMapper.writeValueAsString(record))).get(5, TimeUnit.SECONDS);
                }
            }
            case "rt_rabbitmq_sink" -> {
                String host = str(p.get("host"), "rabbitmq");
                int port = Integer.parseInt(str(p.get("port"), "5672"));
                String username = str(p.get("username"), "dcmq");
                String password = str(p.get("password"), "DcMq@2026");
                Long dsId = parseLong(p.get("datasourceId"));
                if (dsId != null) {
                    DataSourceConfigDto.ConnInfo info = dataSourceService.getConnInfo(dsId);
                    host = info.host();
                    if (info.port() != null) port = info.port();
                    if (info.username() != null && !info.username().isBlank()) username = info.username();
                    if (info.plainPassword() != null && !info.plainPassword().isBlank()) password = info.plainPassword();
                }
                ConnectionFactory factory = new ConnectionFactory();
                factory.setHost(host);
                factory.setPort(port);
                factory.setUsername(username);
                factory.setPassword(password);
                String queue = str(p.get("queue"), "dc-out-queue");
                byte[] payload = objectMapper.writeValueAsString(record).getBytes(StandardCharsets.UTF_8);
                try (Connection conn = factory.newConnection(); Channel ch = conn.createChannel()) {
                    ch.queueDeclare(queue, true, false, false, null);
                    ch.basicPublish("", queue, null, payload);
                }
            }
            case "rt_ws_sink" -> {
                String url = str(p.get("url"), "");
                Long dsId = parseLong(p.get("datasourceId"));
                if (dsId != null) {
                    DataSourceConfigDto.ConnInfo info = dataSourceService.getConnInfo(dsId);
                    url = StreamDataSourceAdapter.resolveWebSocketUrl(info);
                }
                HttpClient client = HttpClient.newHttpClient();
                WebSocket ws = client.newWebSocketBuilder()
                        .buildAsync(URI.create(url), new WebSocket.Listener() {})
                        .get(5, TimeUnit.SECONDS);
                try {
                    ws.sendText(objectMapper.writeValueAsString(record), true).get(5, TimeUnit.SECONDS);
                } finally {
                    try {
                        ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(2, TimeUnit.SECONDS);
                    } catch (Exception ignored) {
                    }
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

    private Long parseLong(Object o) {
        if (o == null) return null;
        String s = o.toString().trim();
        if (s.isEmpty()) return null;
        try { return Long.parseLong(s); } catch (Exception e) { return null; }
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
