package com.datacollect.message;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

@Service
public class MessageService {
    private final JdbcTemplate jdbc;
    private final MessageWebSocketHandler wsHandler;

    public MessageService(JdbcTemplate jdbc, MessageWebSocketHandler wsHandler) {
        this.jdbc = jdbc;
        this.wsHandler = wsHandler;
    }

    public Long send(Long userId, String category, String level, String title, String content, String refType, Long refId) {
        Long id = jdbc.queryForObject(
                "INSERT INTO sys_message (user_id, category, level, title, content, ref_type, ref_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id",
                Long.class, userId, category, level, title, content, refType, refId);
        wsHandler.broadcast(Map.of(
                "type", "MESSAGE",
                "id", id != null ? id : 0,
                "userId", userId,
                "category", category,
                "level", level,
                "title", title,
                "content", content != null ? content : ""
        ));
        return id;
    }

    public List<Map<String, Object>> listByUser(Long userId, String category) {
        if (category != null && !category.isBlank()) {
            return jdbc.queryForList(
                    "SELECT * FROM sys_message WHERE user_id = ? AND category = ? ORDER BY created_at DESC LIMIT 100",
                    userId, category);
        }
        return jdbc.queryForList(
                "SELECT * FROM sys_message WHERE user_id = ? ORDER BY created_at DESC LIMIT 100", userId);
    }

    public long unreadCount(Long userId) {
        Long cnt = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sys_message WHERE user_id = ? AND is_read = FALSE", Long.class, userId);
        return cnt != null ? cnt : 0;
    }

    public void markRead(Long userId, Long messageId) {
        if (messageId == null) {
            jdbc.update("UPDATE sys_message SET is_read = TRUE WHERE user_id = ?", userId);
        } else {
            jdbc.update("UPDATE sys_message SET is_read = TRUE WHERE user_id = ? AND id = ?", userId, messageId);
        }
    }
}
