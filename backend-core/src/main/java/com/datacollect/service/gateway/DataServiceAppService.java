package com.datacollect.service.gateway;

import com.datacollect.common.BusinessException;
import com.datacollect.common.CryptoService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.util.*;

/**
 * 消费者应用与密钥管理（AppKey + SM4 加密 AppSecret + IP 黑白名单）
 */
@Service
@Order(65)
public class DataServiceAppService implements ApplicationRunner {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final JdbcTemplate jdbc;
    private final CryptoService cryptoService;
    private final ObjectMapper objectMapper;

    public DataServiceAppService(JdbcTemplate jdbc, CryptoService cryptoService, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.cryptoService = cryptoService;
        this.objectMapper = objectMapper;
    }

    @Override
    public void run(ApplicationArguments args) {
        Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM data_service_app", Integer.class);
        if (cnt == null || cnt == 0) {
            String demoKey = "ak_demo_portal_2026";
            String demoSecret = "sk_demo_secret_2026_omnifusion_3d";
            Long appId = jdbc.queryForObject(
                    "INSERT INTO data_service_app (name, app_key, app_secret_enc, owner_user_id, description, default_qps_limit, default_daily_quota, status) " +
                    "VALUES ('门户演示消费应用', ?, ?, 1, '系统初始化示例应用，可用于测试 APP_KEY 与 HMAC 签名调用', 50, 50000, 'ACTIVE') RETURNING id",
                    Long.class, demoKey, cryptoService.encryptSm4(demoSecret));
            if (appId != null) {
                List<Long> apiIds = jdbc.queryForList("SELECT id FROM data_service_api", Long.class);
                for (Long apiId : apiIds) {
                    jdbc.update(
                            "INSERT INTO data_app_api_grant (app_id, service_id, qps_limit, daily_quota, enabled) VALUES (?, ?, 50, 50000, TRUE) ON CONFLICT DO NOTHING",
                            appId, apiId);
                }
            }
        }
    }

    public List<Map<String, Object>> listApps(Long ownerUserId, boolean isAdmin) {
        List<Map<String, Object>> rows = isAdmin
                ? jdbc.queryForList("SELECT id, name, app_key, owner_user_id, description, ip_whitelist_json, ip_blacklist_json, default_qps_limit, default_daily_quota, status, created_at, updated_at FROM data_service_app ORDER BY id DESC")
                : jdbc.queryForList("SELECT id, name, app_key, owner_user_id, description, ip_whitelist_json, ip_blacklist_json, default_qps_limit, default_daily_quota, status, created_at, updated_at FROM data_service_app WHERE owner_user_id = ? ORDER BY id DESC", ownerUserId);
        for (Map<String, Object> r : rows) {
            r.put("ipWhitelist", parseStringList(r.get("ip_whitelist_json")));
            r.put("ipBlacklist", parseStringList(r.get("ip_blacklist_json")));
        }
        return rows;
    }

    public Map<String, Object> createApp(Map<String, Object> body, Long ownerUserId) {
        String name = str(body.get("name"));
        if (name.isBlank()) throw new BusinessException("应用名称不能为空");
        String appKey = "ak_" + randomHex(12);
        String appSecret = "sk_" + randomHex(20);
        String secretEnc = cryptoService.encryptSm4(appSecret);
        int qps = intOrDefault(body.get("defaultQpsLimit"), 20);
        int dailyQuota = intOrDefault(body.get("defaultDailyQuota"), 10000);
        String desc = str(body.get("description"));
        String wl = toJson(body.getOrDefault("ipWhitelist", List.of()));
        String bl = toJson(body.getOrDefault("ipBlacklist", List.of()));

        Long id = jdbc.queryForObject(
                "INSERT INTO data_service_app (name, app_key, app_secret_enc, owner_user_id, description, ip_whitelist_json, ip_blacklist_json, default_qps_limit, default_daily_quota, status) " +
                "VALUES (?, ?, ?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB), ?, ?, 'ACTIVE') RETURNING id",
                Long.class, name, appKey, secretEnc, ownerUserId, desc, wl, bl, qps, dailyQuota);
        return Map.of("id", id, "name", name, "appKey", appKey, "appSecret", appSecret);
    }

    public void updateApp(Long appId, Map<String, Object> body, Long userId, boolean isAdmin) {
        Map<String, Object> app = getAppById(appId);
        checkOwnership(app, userId, isAdmin);
        String name = body.containsKey("name") ? str(body.get("name")) : str(app.get("name"));
        String desc = body.containsKey("description") ? str(body.get("description")) : str(app.get("description"));
        String status = body.containsKey("status") ? str(body.get("status")).toUpperCase(Locale.ROOT) : str(app.get("status"));
        int qps = body.containsKey("defaultQpsLimit") ? intOrDefault(body.get("defaultQpsLimit"), 20) : intOrDefault(app.get("default_qps_limit"), 20);
        int quota = body.containsKey("defaultDailyQuota") ? intOrDefault(body.get("defaultDailyQuota"), 10000) : intOrDefault(app.get("default_daily_quota"), 10000);
        String wl = body.containsKey("ipWhitelist") ? toJson(body.get("ipWhitelist")) : String.valueOf(app.getOrDefault("ip_whitelist_json", "[]"));
        String bl = body.containsKey("ipBlacklist") ? toJson(body.get("ipBlacklist")) : String.valueOf(app.getOrDefault("ip_blacklist_json", "[]"));

        jdbc.update(
                "UPDATE data_service_app SET name=?, description=?, status=?, default_qps_limit=?, default_daily_quota=?, " +
                "ip_whitelist_json=CAST(? AS JSONB), ip_blacklist_json=CAST(? AS JSONB), updated_at=NOW() WHERE id=?",
                name, desc, status, qps, quota, wl, bl, appId);
    }

    public void deleteApp(Long appId, Long userId, boolean isAdmin) {
        Map<String, Object> app = getAppById(appId);
        checkOwnership(app, userId, isAdmin);
        jdbc.update("DELETE FROM data_service_app WHERE id = ?", appId);
    }

    public Map<String, Object> rotateSecret(Long appId, Long userId, boolean isAdmin) {
        Map<String, Object> app = getAppById(appId);
        checkOwnership(app, userId, isAdmin);
        String newSecret = "sk_" + randomHex(20);
        jdbc.update("UPDATE data_service_app SET app_secret_enc=?, updated_at=NOW() WHERE id=?",
                cryptoService.encryptSm4(newSecret), appId);
        return Map.of("id", appId, "appKey", app.get("app_key"), "appSecret", newSecret);
    }

    public Map<String, Object> revealSecret(Long appId, Long userId, boolean isAdmin) {
        Map<String, Object> app = getAppById(appId);
        checkOwnership(app, userId, isAdmin);
        String plain = cryptoService.decryptSm4(str(app.get("app_secret_enc")));
        return Map.of("id", appId, "appKey", app.get("app_key"), "appSecret", plain);
    }

    public Optional<Map<String, Object>> findByAppKey(String appKey) {
        if (appKey == null || appKey.isBlank()) return Optional.empty();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM data_service_app WHERE app_key = ?", appKey.trim());
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public String decryptAppSecret(Map<String, Object> appRow) {
        return cryptoService.decryptSm4(str(appRow.get("app_secret_enc")));
    }

    public boolean isIpAllowed(Map<String, Object> appRow, String clientIp) {
        if (clientIp == null || clientIp.isBlank()) return true;
        List<String> blacklist = parseStringList(appRow.get("ip_blacklist_json"));
        if (!blacklist.isEmpty() && blacklist.contains(clientIp)) {
            return false;
        }
        List<String> whitelist = parseStringList(appRow.get("ip_whitelist_json"));
        return whitelist.isEmpty() || whitelist.contains("*") || whitelist.contains(clientIp);
    }

    public Map<String, Object> getAppById(Long appId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM data_service_app WHERE id = ?", appId);
        if (rows.isEmpty()) throw new BusinessException(404, "应用不存在: " + appId);
        return rows.get(0);
    }

    private void checkOwnership(Map<String, Object> app, Long userId, boolean isAdmin) {
        if (isAdmin) return;
        Long owner = app.get("owner_user_id") != null ? ((Number) app.get("owner_user_id")).longValue() : -1L;
        if (!owner.equals(userId)) {
            throw new BusinessException(403, "无权操作他人创建的应用");
        }
    }

    private String randomHex(int bytes) {
        byte[] buf = new byte[bytes];
        RANDOM.nextBytes(buf);
        StringBuilder sb = new StringBuilder(bytes * 2);
        for (byte b : buf) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private List<String> parseStringList(Object o) {
        if (o == null) return List.of();
        try {
            return objectMapper.readValue(o.toString(), new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private String toJson(Object o) {
        try {
            return objectMapper.writeValueAsString(o);
        } catch (Exception e) {
            return "[]";
        }
    }

    private String str(Object o) { return o == null ? "" : o.toString().trim(); }
    private int intOrDefault(Object o, int def) { return o instanceof Number n ? n.intValue() : def; }
}
