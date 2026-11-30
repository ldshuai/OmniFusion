package com.datacollect.quality;

import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * 外部质量告警通道管理与异步分发（Webhook / 钉钉 / 飞书 / 邮件网关）
 */
@Service
public class DqAlertDispatcher {
    private static final Logger log = LoggerFactory.getLogger(DqAlertDispatcher.class);

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(8))
            .build();

    public DqAlertDispatcher(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    public List<Map<String, Object>> listChannels() {
        return jdbc.queryForList("SELECT * FROM dq_alert_channel ORDER BY id DESC");
    }

    public Long createChannel(Map<String, Object> body, Long userId) {
        String name = String.valueOf(body.getOrDefault("name", "")).trim();
        if (name.isEmpty()) throw new BusinessException("告警通道名称不能为空");
        String type = String.valueOf(body.getOrDefault("channelType", "WEBHOOK")).toUpperCase(Locale.ROOT);
        boolean enabled = body.get("enabled") == null || Boolean.parseBoolean(body.get("enabled").toString());
        return jdbc.queryForObject(
                "INSERT INTO dq_alert_channel (name, channel_type, config_json, enabled, created_by) VALUES (?, ?, CAST(? AS JSONB), ?, ?) RETURNING id",
                Long.class, name, type, toJson(body.getOrDefault("config", Map.of())), enabled, userId);
    }

    public void updateChannel(Long id, Map<String, Object> body) {
        String name = String.valueOf(body.getOrDefault("name", "")).trim();
        String type = String.valueOf(body.getOrDefault("channelType", "WEBHOOK")).toUpperCase(Locale.ROOT);
        boolean enabled = body.get("enabled") == null || Boolean.parseBoolean(body.get("enabled").toString());
        int rows = jdbc.update(
                "UPDATE dq_alert_channel SET name=?, channel_type=?, config_json=CAST(? AS JSONB), enabled=? WHERE id=?",
                name, type, toJson(body.getOrDefault("config", Map.of())), enabled, id);
        if (rows == 0) throw new BusinessException(404, "告警通道不存在: " + id);
    }

    public void deleteChannel(Long id) {
        jdbc.update("DELETE FROM dq_alert_channel WHERE id = ?", id);
    }

    public Map<String, Object> testChannel(Long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM dq_alert_channel WHERE id = ?", id);
        if (rows.isEmpty()) throw new BusinessException(404, "告警通道不存在: " + id);
        Map<String, Object> ch = rows.get(0);
        return sendToChannel(ch, "数据质量告警通道连通性测试",
                "这是一条来自数据治理平台的测试告警消息，发送时间：" + Instant.now(),
                Map.of("test", true, "channelId", id));
    }

    public void dispatchAlerts(List<Long> channelIds, String title, String content, Map<String, Object> payload) {
        if (channelIds == null || channelIds.isEmpty()) return;
        for (Long id : channelIds) {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT * FROM dq_alert_channel WHERE id = ? AND enabled = TRUE", id);
            if (!rows.isEmpty()) {
                try {
                    sendToChannel(rows.get(0), title, content, payload);
                } catch (Exception e) {
                    log.warn("外部告警通道 [id={}] 发送失败: {}", id, e.getMessage());
                }
            }
        }
    }

    private Map<String, Object> sendToChannel(Map<String, Object> channel, String title, String content, Map<String, Object> extra) {
        String type = String.valueOf(channel.get("channel_type")).toUpperCase(Locale.ROOT);
        Map<String, Object> cfg = parseMap(channel.get("config_json"));
        String url = cfg.get("url") != null ? cfg.get("url").toString().trim() : "";

        if ("EMAIL".equals(type)) {
            // 邮件告警通过配置的邮件网关 Webhook 投递，若未配置 URL 则记录日志返回降级状态
            if (url.isEmpty()) {
                log.info("[DQ-EMAIL-LOG] to={}, title={}, content={}", cfg.get("recipients"), title, content);
                return Map.of("success", true, "mode", "LOG_FALLBACK", "message", "未配置邮件 HTTP 网关 URL，已记录告警日志");
            }
        }
        if (url.isEmpty()) {
            return Map.of("success", false, "message", "通道未配置目标 URL");
        }

        Map<String, Object> bodyMap = switch (type) {
            case "DINGTALK" -> Map.of(
                    "msgtype", "markdown",
                    "markdown", Map.of("title", title, "text", "### " + title + "\n\n" + content)
            );
            case "FEISHU" -> Map.of(
                    "msg_type", "text",
                    "content", Map.of("text", "[" + title + "]\n" + content)
            );
            default -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("title", title);
                m.put("content", content);
                m.put("timestamp", Instant.now().toString());
                if (extra != null) m.putAll(extra);
                yield m;
            }
        };

        try {
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json; charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString(toJson(bodyMap), StandardCharsets.UTF_8));

            if (cfg.get("secret") != null && !cfg.get("secret").toString().isBlank()) {
                reqBuilder.header("X-DQ-Secret", cfg.get("secret").toString());
            }

            HttpResponse<String> resp = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
            boolean ok = resp.statusCode() >= 200 && resp.statusCode() < 300;
            return Map.of("success", ok, "statusCode", resp.statusCode(), "response", resp.body() != null ? resp.body().substring(0, Math.min(300, resp.body().length())) : "");
        } catch (Exception e) {
            return Map.of("success", false, "message", "HTTP 请求失败: " + e.getMessage());
        }
    }

    private String toJson(Object o) {
        try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "{}"; }
    }

    private Map<String, Object> parseMap(Object o) {
        if (o == null) return Map.of();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return Map.of(); }
    }
}
