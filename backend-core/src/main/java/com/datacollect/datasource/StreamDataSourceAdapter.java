package com.datacollect.datasource;

import com.datacollect.common.BusinessException;
import com.datacollect.common.PageResult;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

@Component
public class StreamDataSourceAdapter implements DataSourceAdapter {
    private static final Set<String> SUPPORTED = Set.of("KAFKA", "RABBITMQ", "WEBSOCKET");

    @Override
    public boolean supports(String dsType) {
        return dsType != null && SUPPORTED.contains(dsType.toUpperCase());
    }

    @Override
    public String buildJdbcUrl(DataSourceConfigDto.ConnInfo info) {
        String type = info.dsType().toUpperCase();
        return switch (type) {
            case "KAFKA" -> resolveKafkaBootstrap(info);
            case "RABBITMQ" -> {
                int port = info.port() != null ? info.port() : 5672;
                String vhost = info.databaseName() != null && !info.databaseName().isBlank() ? info.databaseName() : "/";
                yield String.format("amqp://%s:%d%s", info.host(), port, vhost.startsWith("/") ? vhost : "/" + vhost);
            }
            case "WEBSOCKET" -> resolveWebSocketUrl(info);
            default -> info.host();
        };
    }

    public static String resolveKafkaBootstrap(DataSourceConfigDto.ConnInfo info) {
        String host = info.host() != null ? info.host().trim() : "kafka";
        if (host.contains(":")) {
            return host;
        }
        int port = info.port() != null ? info.port() : 9092;
        return host + ":" + port;
    }

    public static String resolveWebSocketUrl(DataSourceConfigDto.ConnInfo info) {
        String host = info.host() != null ? info.host().trim() : "";
        if (host.startsWith("ws://") || host.startsWith("wss://")) {
            return host;
        }
        int port = info.port() != null ? info.port() : 8080;
        String path = info.databaseName() != null ? info.databaseName().trim() : "";
        if (!path.isEmpty() && !path.startsWith("/")) {
            path = "/" + path;
        }
        return String.format("ws://%s:%d%s", host, port, path);
    }

    @Override
    public Map<String, Object> testConnection(DataSourceConfigDto.ConnInfo info) {
        long start = System.currentTimeMillis();
        String type = info.dsType().toUpperCase();
        String endpoint = buildJdbcUrl(info);
        try {
            return switch (type) {
                case "KAFKA" -> {
                    Properties props = new Properties();
                    props.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, endpoint);
                    props.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, "4000");
                    props.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, "4000");
                    try (AdminClient admin = AdminClient.create(props)) {
                        var nodes = admin.describeCluster().nodes().get(4, TimeUnit.SECONDS);
                        String clusterId = admin.describeCluster().clusterId().get(4, TimeUnit.SECONDS);
                        yield Map.of(
                                "success", true,
                                "latencyMs", System.currentTimeMillis() - start,
                                "productName", "Apache Kafka",
                                "productVersion", "Brokers: " + nodes.size() + " (" + clusterId.substring(0, Math.min(8, clusterId.length())) + ")",
                                "jdbcUrl", endpoint
                        );
                    }
                }
                case "RABBITMQ" -> {
                    ConnectionFactory factory = new ConnectionFactory();
                    factory.setHost(info.host());
                    factory.setPort(info.port() != null ? info.port() : 5672);
                    if (info.username() != null && !info.username().isBlank()) {
                        factory.setUsername(info.username());
                    }
                    if (info.plainPassword() != null && !info.plainPassword().isBlank()) {
                        factory.setPassword(info.plainPassword());
                    }
                    factory.setConnectionTimeout(4000);
                    try (Connection conn = factory.newConnection()) {
                        Object ver = conn.getServerProperties().get("version");
                        yield Map.of(
                                "success", true,
                                "latencyMs", System.currentTimeMillis() - start,
                                "productName", "RabbitMQ",
                                "productVersion", ver != null ? ver.toString() : "connected",
                                "jdbcUrl", endpoint
                        );
                    }
                }
                case "WEBSOCKET" -> {
                    HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
                    WebSocket ws = client.newWebSocketBuilder()
                            .connectTimeout(Duration.ofSeconds(4))
                            .buildAsync(URI.create(endpoint), new WebSocket.Listener() {})
                            .get(4, TimeUnit.SECONDS);
                    ws.sendClose(WebSocket.NORMAL_CLOSURE, "probe");
                    yield Map.of(
                            "success", true,
                            "latencyMs", System.currentTimeMillis() - start,
                            "productName", "WebSocket Endpoint",
                            "productVersion", "RFC 6455",
                            "jdbcUrl", endpoint
                    );
                }
                default -> Map.of("success", false, "message", "不支持的实时数据源类型: " + type, "jdbcUrl", endpoint);
            };
        } catch (Exception e) {
            return Map.of(
                    "success", false,
                    "latencyMs", System.currentTimeMillis() - start,
                    "message", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(),
                    "jdbcUrl", endpoint
            );
        }
    }

    @Override
    public List<String> listTables(DataSourceConfigDto.ConnInfo info) {
        if ("KAFKA".equalsIgnoreCase(info.dsType())) {
            Properties props = new Properties();
            props.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, resolveKafkaBootstrap(info));
            props.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, "4000");
            props.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, "4000");
            try (AdminClient admin = AdminClient.create(props)) {
                Set<String> names = admin.listTopics().names().get(4, TimeUnit.SECONDS);
                return names.stream().filter(t -> !t.startsWith("__")).sorted().toList();
            } catch (Exception e) {
                throw new BusinessException("获取 Kafka Topic 列表失败: " + e.getMessage());
            }
        }
        throw new BusinessException("当前实时通道类型 (" + info.dsType() + ") 不支持对象列表浏览");
    }

    @Override
    public List<Map<String, Object>> getTableSchema(DataSourceConfigDto.ConnInfo info, String tableName) {
        throw new BusinessException("实时流数据源（如 Kafka Topic）无固定关系表结构，请选择关系型数据库或数仓数据源");
    }

    @Override
    public PageResult<Map<String, Object>> queryTable(DataSourceConfigDto.ConnInfo info, DataSourceConfigDto.QueryRequest req) {
        throw new BusinessException("实时流数据源不支持表数据分页查询");
    }

    @Override
    public Map<String, Object> statsTable(DataSourceConfigDto.ConnInfo info, String tableName) {
        throw new BusinessException("实时流数据源不支持表统计");
    }

    @Override
    public Map<String, Object> executeSql(DataSourceConfigDto.ConnInfo info, String sql) {
        throw new BusinessException("实时流数据源不支持 SQL 执行");
    }
}
