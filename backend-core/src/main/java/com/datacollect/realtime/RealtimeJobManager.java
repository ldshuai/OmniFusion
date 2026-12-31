package com.datacollect.realtime;

import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.datasource.StreamDataSourceAdapter;
import com.datacollect.etl.DagModels.DagDefinition;
import com.datacollect.etl.DagModels.DagNode;
import com.datacollect.etl.DagModels.ValidationResult;
import com.datacollect.etl.DagModels.NodeError;
import com.datacollect.realtime.StreamTransformProcessor.Plan;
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
    private final StreamExecutions executions;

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
            StreamExecutions executions,
            @Value("${KAFKA_BOOTSTRAP_SERVERS:kafka:9092}") String defaultKafkaBootstrap) {
        this.executions = executions;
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

    private static final class NodeStats {
        long in, out, errors;
        String error = "";

        synchronized void add(int received, int sent, int failed, String message) {
            in += received;
            out += sent;
            errors += failed;
            if (message != null) error = message;
        }

        synchronized Map<String,Object> snapshot() {
            return Map.of("inRows",in,"outRows",out,"errorCount",errors,"error",error);
        }
    }

    static class RunningJobContext {
        final UUID execution = UUID.randomUUID();
        int activeSources;
        int activeMessages;
        String outcome;
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicLong inCount = new AtomicLong(0);
        final AtomicLong outCount = new AtomicLong(0);
        final AtomicLong errCount = new AtomicLong(0);
        final Deque<String> recentLogs = new ConcurrentLinkedDeque<>();
        volatile String lastMessageAt = "";
        final Plan plan;
        final Map<String,NodeStats> stats = new LinkedHashMap<>();
        final List<Runnable> stoppers = new CopyOnWriteArrayList<>();

        RunningJobContext(Plan plan) {
            this.plan = plan;
            this.activeSources = plan.sources.size();
            for (var n : plan.ordered) stats.put(n.id(),new NodeStats());
        }

        void shutdown() {
            running.set(false);
            for (var stop : stoppers) {
                try { stop.run(); } catch (Exception ignored) {}
            }
        }

        void sourceError(DagNode source, Exception ex) {
            String error = Objects.toString(ex.getMessage(),ex.getClass().getSimpleName());
            stats.get(source.id()).add(1,0,1,error);
            errCount.incrementAndGet();
            log("[" + source.label() + "] " + error);
        }

        void log(String msg) {
            String line = "[" + Instant.now().toString().substring(11, 19) + "] " + msg;
            recentLogs.addFirst(line);
            while (recentLogs.size() > 50) recentLogs.pollLast();
        }

        Map<String, Object> metrics() {
            Map<String,Object> nodes = new LinkedHashMap<>();
            stats.forEach((id,stats) -> nodes.put(id,stats.snapshot()));
            return Map.of(
                    "nodes", nodes,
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
        return validate(dag,new HashMap<>());
    }

    private ValidationResult validate(DagDefinition dag, Map<String,StreamExpression.Formula> formulas) {
        ValidationResult result = dagValidator.validateRealtime(dag, operatorRegistry::find);
        if (!result.valid()) return result;
        List<NodeError> errors = new ArrayList<>();
        for (var n : dag.safeNodes()) {
            if (!"clean_add_col".equals(n.operatorKey())) continue;
            String mode = str(n.safeParams().get("valueMode"), "CONSTANT");
            if ("EXPRESSION".equals(mode)) {
                try { formulas.put(n.id(),StreamExpression.compile(n.safeParams().get("expr").toString())); }
                catch (BusinessException e) { errors.add(new NodeError(n.id(), n.label(), "expr", e.getMessage())); }
            } else if (!"CONSTANT".equals(mode)) {
                errors.add(new NodeError(n.id(), n.label(), "valueMode", "请选择常量或表达式"));
            }
        }
        return errors.isEmpty() ? result : new ValidationResult(false,errors,List.of());
    }

    private Plan plan(DagDefinition dag) {
        var formulas = new HashMap<String,StreamExpression.Formula>();
        var vr = validate(dag,formulas);
        if (!vr.valid()) {
            String err = !vr.graphErrors().isEmpty() ? vr.graphErrors().get(0)
                    : vr.nodeErrors().get(0).nodeLabel() + ": " + vr.nodeErrors().get(0).message();
            throw new BusinessException("参数校验失败: " + err);
        }
        return new Plan(dagValidator.topologicalOrder(dag),dag.safeEdges(),formulas);
    }

    public Map<String,Object> previewDag(DagDefinition dag, String jsonMessage, String sourceNodeId) {
        var plan = plan(dag);
        return preview(plan,plan.source(sourceNodeId),jsonMessage);
    }

    private Map<String,Object> preview(Plan plan, DagNode source, String jsonMessage) {
        try {
            Map<String,Object> input = objectMapper.readValue(jsonMessage,new TypeReference<>() {});
            if (input == null) throw new BusinessException("测试消息需要 JSON 对象");
            return processor.tracePipeline(input,plan,source);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("测试消息解析或试跑失败: " + e.getMessage());
        }
    }

    private static final String CURRENT = """
            , e.execution_id AS "executionId", e.stop_requested_at AS "stopRequestedAt",
              e.state AS "executionState" FROM rt_stream_job j
              LEFT JOIN ai_stream_execution e ON j.id=e.job_id AND e.ended_at IS NULL
            """;

    private void projectStatus(Map<String,Object> row) {
        if ("unknown".equals(row.get("executionState")) ||
                ("RUNNING".equals(row.get("status")) && row.get("executionId")==null)) row.put("status","UNKNOWN");
        else if (row.get("stopRequestedAt")!=null) row.put("status","STOPPING");
    }

    public List<Map<String, Object>> list() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT j.id,name,status,metrics_json,created_at,updated_at " + CURRENT + " ORDER BY j.id DESC");
        for (Map<String, Object> r : rows) {
            Long id = ((Number) r.get("id")).longValue();
            RunningJobContext ctx = runningJobs.get(id);
            projectStatus(r);
            if (ctx != null && ctx.execution.equals(r.get("executionId"))) r.put("liveMetrics", ctx.metrics());
        }
        return rows;
    }

    public Map<String, Object> getById(Long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT j.* " + CURRENT + " WHERE j.id = ?", id);
        if (rows.isEmpty()) throw new BusinessException(404, "实时流任务不存在: " + id);
        Map<String, Object> rec = rows.get(0);
        try {
            rec.put("dag", objectMapper.readValue(rec.get("dag_json").toString(), DagDefinition.class));
        } catch (Exception e) {
            rec.put("dag", new DagDefinition("1.0", List.of(), List.of()));
        }
        RunningJobContext ctx = runningJobs.get(id);
        projectStatus(rec);
        if (ctx != null && ctx.execution.equals(rec.get("executionId"))) rec.put("liveMetrics",ctx.metrics());
        else {
            try { rec.put("liveMetrics",objectMapper.readTree(Objects.toString(rec.get("metrics_json"),"{}"))); }
            catch (Exception ignored) { rec.put("liveMetrics",Map.of()); }
        }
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

    public record StreamDeleting(Long jobId) {}

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.context.ApplicationEventPublisher events;

    @org.springframework.transaction.annotation.Transactional
    public void delete(Long id) {
        if (jdbc.queryForList("SELECT id FROM rt_stream_job WHERE id=? AND status='STOPPED' FOR UPDATE",id).isEmpty())
            throw new BusinessException(409,"请确认实时作业已停止后再删除");
        // Keep the terminal row available to synchronous listeners before physical removal.
        events.publishEvent(new StreamDeleting(id));
        jdbc.update("DELETE FROM rt_stream_job WHERE id = ?", id);
    }

    public synchronized Map<String,Object> startJob(Long id, Long owner, UUID operation) {
        Plan plan = plan((DagDefinition)getById(id).get("dag"));
        RunningJobContext ctx = new RunningJobContext(plan);
        executions.reserve(id,owner,operation,ctx.execution);
        ctx.log("启动 " + plan.sources.size() + " 个实时来源");
        runningJobs.put(id, ctx);
        for (DagNode source : plan.sources) executor.submit(() -> {
            Exception failure = null;
            try {
                switch (source.operatorKey()) {
                    case "rt_kafka_source" -> runKafkaLoop(ctx, source);
                    case "rt_rabbitmq_source" -> runRabbitLoop(ctx, source);
                    case "rt_ws_source" -> runWebSocketLoop(ctx, source);
                    default -> throw new BusinessException("未知实时源 " + source.operatorKey());
                }
            } catch (Exception e) {
                failure = e;
            } finally {
                sourceEnded(id,ctx,source,failure);
            }
        });
        return Map.of("status","RUNNING","executionId",ctx.execution.toString(),"message","实时流作业已启动");
    }

    private synchronized void sourceEnded(Long id, RunningJobContext ctx, DagNode source, Exception failure) {
        ctx.activeSources--;
        if (ctx.running.get() && failure!=null) {
            ctx.sourceError(source,failure);
            ctx.outcome="failed";
            ctx.shutdown();
        } else if (ctx.running.get() && ctx.activeSources==0) {
            ctx.outcome="succeeded";
            ctx.shutdown();
        }
        finishIfDrained(id,ctx);
    }

    private void finishIfDrained(Long id, RunningJobContext ctx) {
        if (ctx.activeSources!=0 || ctx.outcome==null) return;
        synchronized (ctx) {
            if (ctx.activeMessages!=0) return;
        }
        executions.finish(id,ctx.execution,ctx.outcome,toJson(ctx.metrics()));
        runningJobs.remove(id,ctx);
    }

    public Map<String,Object> stopJob(Long id, Long owner, UUID execution) {
        return stopJob(id,owner,execution,null);
    }

    public synchronized Map<String,Object> stopJob(Long id, Long owner, UUID execution, UUID operation) {
        executions.requestStop(id,owner,execution,operation);
        return Map.of("status","STOPPING","executionId",execution,"stopState","requested");
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=1000)
    public synchronized void pollStops() {
        var requests = executions.heartbeat(runningJobs.values().stream().map(c -> c.execution).toList());
        runningJobs.forEach((id,ctx) -> {
            if (ctx.running.get() && requests.contains(ctx.execution) && executions.claim(ctx.execution)) {
                ctx.outcome="cancelled";
                ctx.shutdown();
            }
            // 来源退出和已进入的写入都完成后才发布终态，数据库短暂故障也在此重试。
            finishIfDrained(id,ctx);
        });
    }

    public Map<String,Object> simulateMessage(Long id, String jsonMessage, boolean sendViaKafka, String sourceNodeId) {
        var plan = plan((DagDefinition)getById(id).get("dag"));
        var source = plan.source(sourceNodeId);
        if (sendViaKafka) {
            if (!"rt_kafka_source".equals(source.operatorKey())) throw new BusinessException("请选择 Kafka 来源");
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

        var trace = preview(plan,source,jsonMessage);
        trace.put("sentToKafka",false);
        return trace;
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

    private void runKafkaLoop(RunningJobContext ctx, DagNode source) {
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
            ctx.stoppers.add(consumer::wakeup);
            ctx.log("已订阅 Kafka Topic: " + topic + " (" + bs + ")");
            while (ctx.running.get()) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
                for (ConsumerRecord<String, String> cr : records) {
                    handleRawMessage(ctx, cr.value(), source);
                }
            }
        } catch (org.apache.kafka.common.errors.WakeupException ignored) {
            ctx.log("Kafka 消费者已正常唤醒退出");
        }
    }

    private void runRabbitLoop(RunningJobContext ctx, DagNode source) throws Exception {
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
                handleRawMessage(ctx, body, source);
            };
            ch.basicConsume(queue, true, cb, tag -> {});

            while (ctx.running.get()) {
                if (!ch.isOpen()) throw new BusinessException("RabbitMQ 来源已关闭");
                Thread.sleep(500);
            }
        }
    }

    private void runWebSocketLoop(RunningJobContext ctx, DagNode source) throws Exception {
        Map<String, Object> p = source.safeParams();
        String url = str(p.get("url"), "");
        Long dsId = parseLong(p.get("datasourceId"));
        if (dsId != null) {
            DataSourceConfigDto.ConnInfo info = dataSourceService.getConnInfo(dsId);
            url = StreamDataSourceAdapter.resolveWebSocketUrl(info);
        }
        HttpClient client = HttpClient.newHttpClient();
        StringBuilder frameBuf = new StringBuilder();
        CompletableFuture<Integer> closure = new CompletableFuture<>();
        WebSocket ws = client.newWebSocketBuilder()
                .buildAsync(URI.create(url), new WebSocket.Listener() {
                    @Override
                    public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
                        closure.complete(code);
                        return null;
                    }
                    @Override
                    public void onError(WebSocket ws, Throwable error) {
                        closure.completeExceptionally(error);
                    }
                    @Override
                    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                        frameBuf.append(data);
                        if (last) {
                            handleRawMessage(ctx, frameBuf.toString(), source);
                            frameBuf.setLength(0);
                        }
                        webSocket.request(1);
                        return null;
                    }
                }).get(10, TimeUnit.SECONDS);
        ctx.log("已连接 WebSocket 实时源: " + source.label());
        try {
            while (ctx.running.get()) {
                try {
                    if (closure.get(500,TimeUnit.MILLISECONDS)==WebSocket.NORMAL_CLOSURE) return;
                    throw new BusinessException("WebSocket 来源异常关闭");
                } catch (TimeoutException waiting) {
                    // Continue only while the same execution is active.
                }
            }
        } finally {
            if (!closure.isDone() && !ws.isOutputClosed()) {
                try { ws.sendClose(WebSocket.NORMAL_CLOSURE,"stop").get(2,TimeUnit.SECONDS); }
                finally { if (!ws.isOutputClosed()) ws.abort(); }
            }
        }
    }

    private void handleRawMessage(RunningJobContext ctx, String rawJson, DagNode source) {
        synchronized (ctx) {
            if (!ctx.running.get()) return;
            ctx.activeMessages++;
        }
        try {
            processMessage(ctx,rawJson,source);
        } finally {
            synchronized (ctx) { ctx.activeMessages--; }
        }
    }

    private void processMessage(RunningJobContext ctx, String rawJson, DagNode source) {
        ctx.inCount.incrementAndGet();
        ctx.lastMessageAt = Instant.now().toString();
        try {
            Map<String,Object> rec = objectMapper.readValue(rawJson,new TypeReference<>() {});
            if (rec == null) throw new BusinessException("消息需要 JSON 对象");
            processor.route(ctx.plan,source,rec,this::writeSink,step -> {
                var node = step.node();
                if (step.inRows() == 0) return;
                ctx.stats.get(node.id()).add(step.inRows(),step.output().size(),step.errors(),step.error());
                if (node.operatorKey().endsWith("_sink")) ctx.outCount.addAndGet(step.output().size());
                if (step.errors() > 0) {
                    ctx.errCount.addAndGet(step.errors());
                    ctx.log("[" + node.label() + "] " + step.error());
                }
            });
            ctx.log("[" + source.label() + "] 消息处理结束");
        } catch (Exception e) {
            ctx.sourceError(source,e);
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
            default -> throw new BusinessException("未知实时目标 " + sink.operatorKey());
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
