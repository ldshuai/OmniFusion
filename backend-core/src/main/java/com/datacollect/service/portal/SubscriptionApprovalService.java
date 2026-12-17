package com.datacollect.service.portal;

import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.BusinessException;
import com.datacollect.message.MessageService;
import com.datacollect.service.gateway.DataServiceAppService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * 数据门户订阅申请、审批流、授权生效与收藏服务
 */
@Service
public class SubscriptionApprovalService {
    private final JdbcTemplate jdbc;
    private final DataServiceAppService appService;
    private final MessageService messageService;
    private final ObjectMapper objectMapper;

    public SubscriptionApprovalService(
            JdbcTemplate jdbc,
            DataServiceAppService appService,
            MessageService messageService,
            ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.appService = appService;
        this.messageService = messageService;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public Map<String, Object> applySubscription(Map<String, Object> body, Long applicantId, boolean isAdmin) {
        Long productId = parseLong(body.get("productId"));
        Long appId = parseLong(body.get("appId"));
        if (productId == null || appId == null) {
            throw new BusinessException(400, "请选择要订阅的数据产品与消费应用");
        }

        Map<String, Object> product = getProduct(productId);
        Map<String, Object> app = appService.getAppById(appId);
        if (!isAdmin && !applicantId.equals(((Number) app.get("owner_user_id")).longValue())) {
            throw new BusinessException(403, "只能使用本人名下的应用申请订阅");
        }

        String accessPolicy = str(product.getOrDefault("access_policy", "PUBLIC")).toUpperCase(Locale.ROOT);
        String reason = str(body.get("applyReason"));
        int qps = intOrDefault(body.get("qpsLimit"), intOrDefault(app.get("default_qps_limit"), 20));
        int dailyQuota = intOrDefault(body.get("dailyQuota"), intOrDefault(app.get("default_daily_quota"), 10000));
        int validDays = intOrDefault(body.get("validDays"), 90);
        Timestamp expiresAt = validDays > 0 ? Timestamp.from(Instant.now().plus(validDays, ChronoUnit.DAYS)) : null;

        boolean autoApprove = "PUBLIC".equals(accessPolicy);
        String initStatus = autoApprove ? "APPROVED" : "PENDING";

        Long subId = jdbc.queryForObject(
                "INSERT INTO data_product_subscription (product_id, app_id, applicant_id, apply_reason, status, qps_limit, daily_quota, expires_at, reviewer_id, review_comment, reviewed_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id",
                Long.class,
                productId, appId, applicantId, reason, initStatus, qps, dailyQuota, expiresAt,
                autoApprove ? applicantId : null,
                autoApprove ? "公开产品自动授权生效" : null,
                autoApprove ? Timestamp.from(Instant.now()) : null);

        if (autoApprove && subId != null) {
            grantProductApis(product, appId, subId, qps, dailyQuota, expiresAt);
            jdbc.update("UPDATE data_product SET subscribe_count = subscribe_count + 1, updated_at = NOW() WHERE id = ?", productId);
        } else if (subId != null) {
            notifyReviewers(
                    "新的数据产品订阅待审批",
                    "应用「" + app.get("name") + "」申请订阅数据产品「" + product.get("name") + "」，请前往数据服务开发 → 订阅审批中心处理。",
                    subId);
        }

        return Map.of(
                "id", subId != null ? subId : 0L,
                "status", initStatus,
                "autoApproved", autoApprove,
                "productName", product.get("name"),
                "appName", app.get("name")
        );
    }

    public List<Map<String, Object>> listMySubscriptions(Long userId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT s.*, p.name AS product_name, p.delivery_type, p.access_policy, a.name AS app_name, a.app_key " +
                "FROM data_product_subscription s " +
                "JOIN data_product p ON s.product_id = p.id " +
                "JOIN data_service_app a ON s.app_id = a.id " +
                "WHERE s.applicant_id = ? ORDER BY s.created_at DESC", userId);
        enrichTodayUsage(rows);
        return rows;
    }

    public List<Map<String, Object>> listSubscriptions(String status) {
        String base = "SELECT s.*, p.name AS product_name, p.delivery_type, p.access_policy, a.name AS app_name, a.app_key, u.username AS applicant_name " +
                "FROM data_product_subscription s " +
                "JOIN data_product p ON s.product_id = p.id " +
                "JOIN data_service_app a ON s.app_id = a.id " +
                "LEFT JOIN sys_user u ON s.applicant_id = u.id ";
        List<Map<String, Object>> rows = (status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status))
                ? jdbc.queryForList(base + "WHERE s.status = ? ORDER BY s.created_at DESC", status.toUpperCase(Locale.ROOT))
                : jdbc.queryForList(base + "ORDER BY s.created_at DESC LIMIT 200");
        enrichTodayUsage(rows);
        return rows;
    }

    @Transactional
    public Map<String, Object> reviewSubscription(Long subId, Map<String, Object> body, AuthPrincipal actor) {
        Long reviewerId = AuthPrincipal.requireReviewer(actor, null);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM data_product_subscription WHERE id = ?", subId);
        if (rows.isEmpty()) throw new BusinessException(404, "订阅申请不存在: " + subId);
        Map<String, Object> sub = rows.get(0);

        String action = str(body.getOrDefault("action", "APPROVE")).toUpperCase(Locale.ROOT);
        String comment = str(body.get("comment"));
        Long productId = ((Number) sub.get("product_id")).longValue();
        Long appId = ((Number) sub.get("app_id")).longValue();
        Long applicantId = ((Number) sub.get("applicant_id")).longValue();
        Map<String, Object> product = getProduct(productId);

        switch (action) {
            case "APPROVE" -> {
                int qps = intOrDefault(body.get("qpsLimit"), intOrDefault(sub.get("qps_limit"), 20));
                int quota = intOrDefault(body.get("dailyQuota"), intOrDefault(sub.get("daily_quota"), 10000));
                Timestamp exp = sub.get("expires_at") instanceof Timestamp ts ? ts : null;
                if (body.get("validDays") instanceof Number n && n.intValue() > 0) {
                    exp = Timestamp.from(Instant.now().plus(n.intValue(), ChronoUnit.DAYS));
                }
                jdbc.update(
                        "UPDATE data_product_subscription SET status='APPROVED', qps_limit=?, daily_quota=?, expires_at=?, reviewer_id=?, review_comment=?, reviewed_at=NOW(), updated_at=NOW() WHERE id=?",
                        qps, quota, exp, reviewerId, comment, subId);
                grantProductApis(product, appId, subId, qps, quota, exp);
                jdbc.update("UPDATE data_product SET subscribe_count = subscribe_count + 1, updated_at = NOW() WHERE id = ?", productId);
                safeNotifyUser(applicantId, "INFO", "数据产品订阅已通过",
                        "您申请的数据产品「" + product.get("name") + "」已审批通过（QPS上限 " + qps + "，日配额 " + quota + "）。", subId);
                return Map.of("id", subId, "status", "APPROVED");
            }
            case "REJECT" -> {
                jdbc.update(
                        "UPDATE data_product_subscription SET status='REJECTED', reviewer_id=?, review_comment=?, reviewed_at=NOW(), updated_at=NOW() WHERE id=?",
                        reviewerId, comment, subId);
                safeNotifyUser(applicantId, "WARN", "数据产品订阅被驳回",
                        "您申请的数据产品「" + product.get("name") + "」未通过审批，原因：" + (comment.isBlank() ? "未说明" : comment), subId);
                return Map.of("id", subId, "status", "REJECTED");
            }
            case "REVOKE" -> {
                jdbc.update(
                        "UPDATE data_product_subscription SET status='REVOKED', reviewer_id=?, review_comment=?, reviewed_at=NOW(), updated_at=NOW() WHERE id=?",
                        reviewerId, comment, subId);
                jdbc.update("UPDATE data_app_api_grant SET enabled = FALSE WHERE subscription_id = ?", subId);
                safeNotifyUser(applicantId, "WARN", "数据产品授权已吊销",
                        "您对数据产品「" + product.get("name") + "」的订阅授权已被管理员吊销。", subId);
                return Map.of("id", subId, "status", "REVOKED");
            }
            default -> throw new BusinessException(400, "不支持的审批动作: " + action);
        }
    }

    public Map<String, Object> toggleFavorite(Long userId, Long productId) {
        Integer cnt = jdbc.queryForObject(
                "SELECT COUNT(*) FROM data_product_favorite WHERE user_id = ? AND product_id = ?",
                Integer.class, userId, productId);
        if (cnt != null && cnt > 0) {
            jdbc.update("DELETE FROM data_product_favorite WHERE user_id = ? AND product_id = ?", userId, productId);
            return Map.of("favorited", false);
        } else {
            jdbc.update("INSERT INTO data_product_favorite (user_id, product_id) VALUES (?, ?) ON CONFLICT DO NOTHING", userId, productId);
            return Map.of("favorited", true);
        }
    }

    public List<Map<String, Object>> listMyFavorites(Long userId) {
        return jdbc.queryForList(
                "SELECT p.*, f.created_at AS favorited_at FROM data_product_favorite f " +
                "JOIN data_product p ON f.product_id = p.id WHERE f.user_id = ? ORDER BY f.created_at DESC", userId);
    }

    private void grantProductApis(Map<String, Object> product, Long appId, Long subId, int qps, int dailyQuota, Timestamp expiresAt) {
        List<Long> svcIds = parseLongList(product.get("service_ids"));
        for (Long svcId : svcIds) {
            jdbc.update(
                    "INSERT INTO data_app_api_grant (app_id, service_id, subscription_id, qps_limit, daily_quota, expires_at, enabled) " +
                    "VALUES (?, ?, ?, ?, ?, ?, TRUE) " +
                    "ON CONFLICT (app_id, service_id) DO UPDATE SET subscription_id=EXCLUDED.subscription_id, qps_limit=EXCLUDED.qps_limit, " +
                    "daily_quota=EXCLUDED.daily_quota, expires_at=EXCLUDED.expires_at, enabled=TRUE",
                    appId, svcId, subId, qps, dailyQuota, expiresAt);
        }
    }

    private void enrichTodayUsage(List<Map<String, Object>> rows) {
        LocalDate today = LocalDate.now();
        for (Map<String, Object> r : rows) {
            Long appId = ((Number) r.get("app_id")).longValue();
            Long used = jdbc.queryForObject(
                    "SELECT COALESCE(SUM(call_count), 0) FROM data_service_quota_usage WHERE usage_date = ? AND app_id = ?",
                    Long.class, today, appId);
            r.put("todayUsed", used != null ? used : 0L);
        }
    }

    private void notifyReviewers(String title, String content, Long subId) {
        try {
            List<Long> reviewerIds = jdbc.queryForList(
                    "SELECT DISTINCT ur.user_id FROM sys_user_role ur JOIN sys_role r ON ur.role_id = r.id WHERE r.code IN ('ADMIN', 'AUDITOR')",
                    Long.class);
            if (reviewerIds.isEmpty()) reviewerIds = List.of(1L);
            for (Long uid : reviewerIds) {
                messageService.send(uid, "SERVICE", "INFO", title, content, "SUBSCRIPTION", subId);
            }
        } catch (Exception ignored) {
        }
    }

    private void safeNotifyUser(Long userId, String level, String title, String content, Long subId) {
        try {
            messageService.send(userId, "SERVICE", level, title, content, "SUBSCRIPTION", subId);
        } catch (Exception ignored) {
        }
    }

    private Map<String, Object> getProduct(Long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM data_product WHERE id = ?", id);
        if (rows.isEmpty()) throw new BusinessException(404, "数据产品不存在: " + id);
        return rows.get(0);
    }

    private List<Long> parseLongList(Object o) {
        if (o == null) return List.of();
        try {
            return objectMapper.readValue(o.toString(), new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private Long parseLong(Object o) {
        if (o == null) return null;
        if (o instanceof Number n) return n.longValue();
        try { return Long.parseLong(o.toString().trim()); } catch (Exception e) { return null; }
    }

    private int intOrDefault(Object o, int def) {
        if (o instanceof Number n) return n.intValue();
        try { return o == null ? def : Integer.parseInt(o.toString().trim()); } catch (Exception e) { return def; }
    }

    private String str(Object o) { return o == null ? "" : o.toString().trim(); }
}
