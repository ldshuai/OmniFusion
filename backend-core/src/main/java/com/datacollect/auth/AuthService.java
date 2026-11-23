package com.datacollect.auth;

import com.datacollect.common.BusinessException;
import com.datacollect.common.CryptoService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.List;
import java.util.Map;

@Service
@Order(10)
public class AuthService implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final CryptoService cryptoService;
    private final String pgUrl;
    private final String pgUser;
    private final String pgPassword;

    public AuthService(
            JdbcTemplate jdbc,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            CryptoService cryptoService,
            @Value("${spring.datasource.url}") String pgUrl,
            @Value("${spring.datasource.username}") String pgUser,
            @Value("${spring.datasource.password}") String pgPassword) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.cryptoService = cryptoService;
        this.pgUrl = pgUrl;
        this.pgUser = pgUser;
        this.pgPassword = pgPassword;
    }

    @Override
    public void run(ApplicationArguments args) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM sys_user WHERE username = 'admin'", Integer.class);
        Long adminId;
        if (count == null || count == 0) {
            adminId = jdbc.queryForObject(
                    "INSERT INTO sys_user (username, password_hash, real_name, status) VALUES (?, ?, ?, 1) RETURNING id",
                    Long.class, "admin", passwordEncoder.encode("Admin@123"), "系统管理员");
            Long roleId = jdbc.queryForObject("SELECT id FROM sys_role WHERE code = 'ADMIN'", Long.class);
            if (adminId != null && roleId != null) {
                jdbc.update("INSERT INTO sys_user_role (user_id, role_id) VALUES (?, ?) ON CONFLICT DO NOTHING", adminId, roleId);
                jdbc.update("INSERT INTO sys_message (user_id, category, level, title, content) VALUES (?, 'SYSTEM', 'INFO', ?, ?)",
                        adminId, "欢迎使用多源数据融合与三维态势平台", "平台全栈底座已初始化完成，涵盖多源数据采治、动态本体融合分析与三维时空态势感知三大模块，默认数据源与演示资产已就绪。");
            }
        } else {
            adminId = jdbc.queryForObject("SELECT id FROM sys_user WHERE username = 'admin'", Long.class);
        }

        // 自动注册一个默认 PostgreSQL 数据源（指向平台自身库），方便开箱即用演示查询/过滤/统计
        Integer dsCount = jdbc.queryForObject("SELECT COUNT(*) FROM ds_datasource", Integer.class);
        if (dsCount == null || dsCount == 0) {
            try {
                URI uri = URI.create(pgUrl.replace("jdbc:", ""));
                String host = uri.getHost() != null ? uri.getHost() : "postgres";
                int port = uri.getPort() > 0 ? uri.getPort() : 5432;
                String db = uri.getPath() != null && uri.getPath().length() > 1 ? uri.getPath().substring(1) : "datacollect";
                jdbc.update(
                        "INSERT INTO ds_datasource (name, ds_type, host, port, database_name, username, password_enc, created_by) " +
                        "VALUES (?, 'POSTGRESQL', ?, ?, ?, ?, ?, ?)",
                        "平台主库 (PostgreSQL 示例)", host, port, db, pgUser, cryptoService.encryptSm4(pgPassword), adminId);
            } catch (Exception ignored) {
            }
        }
    }

    public Map<String, Object> login(String username, String password) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, username, password_hash, real_name, status FROM sys_user WHERE username = ?", username);
        if (rows.isEmpty()) {
            throw new BusinessException(401, "用户名或密码错误");
        }
        Map<String, Object> user = rows.get(0);
        if (((Number) user.get("status")).intValue() != 1) {
            throw new BusinessException(403, "账号已被禁用");
        }
        if (!passwordEncoder.matches(password, (String) user.get("password_hash"))) {
            throw new BusinessException(401, "用户名或密码错误");
        }
        Long uid = ((Number) user.get("id")).longValue();
        List<String> roles = jdbc.queryForList(
                "SELECT r.code FROM sys_role r JOIN sys_user_role ur ON r.id = ur.role_id WHERE ur.user_id = ?",
                String.class, uid);
        List<String> perms = jdbc.queryForList(
                "SELECT DISTINCT p.code FROM sys_permission p " +
                "JOIN sys_role_permission rp ON p.id = rp.permission_id " +
                "JOIN sys_user_role ur ON rp.role_id = ur.role_id WHERE ur.user_id = ?",
                String.class, uid);

        String token = jwtService.generateToken(uid, username, roles, perms);
        return Map.of(
                "token", token,
                "user", Map.of(
                        "id", uid,
                        "username", username,
                        "realName", user.get("real_name") != null ? user.get("real_name") : username,
                        "roles", roles,
                        "permissions", perms
                )
        );
    }

    public List<Map<String, Object>> listUsers() {
        List<Map<String, Object>> users = jdbc.queryForList(
                "SELECT id, username, real_name, status, created_at FROM sys_user ORDER BY id");
        for (Map<String, Object> u : users) {
            Long uid = ((Number) u.get("id")).longValue();
            List<String> roles = jdbc.queryForList(
                    "SELECT r.code FROM sys_role r JOIN sys_user_role ur ON r.id = ur.role_id WHERE ur.user_id = ?",
                    String.class, uid);
            u.put("roles", roles);
        }
        return users;
    }

    public Long createUser(String username, String password, String realName, String roleCode) {
        Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM sys_user WHERE username = ?", Integer.class, username);
        if (exists != null && exists > 0) {
            throw new BusinessException("用户名已存在: " + username);
        }
        Long uid = jdbc.queryForObject(
                "INSERT INTO sys_user (username, password_hash, real_name, status) VALUES (?, ?, ?, 1) RETURNING id",
                Long.class, username, passwordEncoder.encode(password), realName);
        if (roleCode != null && !roleCode.isBlank()) {
            List<Long> rids = jdbc.queryForList("SELECT id FROM sys_role WHERE code = ?", Long.class, roleCode);
            if (!rids.isEmpty()) {
                jdbc.update("INSERT INTO sys_user_role (user_id, role_id) VALUES (?, ?) ON CONFLICT DO NOTHING", uid, rids.get(0));
            }
        }
        return uid;
    }

    public List<Map<String, Object>> listRoles() {
        return jdbc.queryForList("SELECT id, code, name, description FROM sys_role ORDER BY id");
    }
}
