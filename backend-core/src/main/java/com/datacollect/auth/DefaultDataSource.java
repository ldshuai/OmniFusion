package com.datacollect.auth;

import com.datacollect.common.CryptoService;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.callback.Callback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.stereotype.Component;

import java.net.URI;

/** V7 的模板外键需要平台主库，首次迁移早于管理员和示例流程初始化。 */
@Component
public class DefaultDataSource implements Callback {
    private final CryptoService crypto;
    private final String url;
    private final String user;
    private final String password;

    public DefaultDataSource(CryptoService crypto,
                             @Value("${spring.datasource.url}") String url,
                             @Value("${spring.datasource.username}") String user,
                             @Value("${spring.datasource.password}") String password) {
        this.crypto = crypto;
        this.url = url;
        this.user = user;
        this.password = password;
    }

    @Override
    public boolean supports(Event event, Context context) {
        return event == Event.BEFORE_EACH_MIGRATE && context.getMigrationInfo() != null
                && MigrationVersion.fromVersion("7").equals(context.getMigrationInfo().getVersion());
    }

    @Override
    public boolean canHandleInTransaction(Event event, Context context) { return true; }

    @Override
    public String getCallbackName() { return "platformDataSource"; }

    @Override
    public void handle(Event event, Context context) {
        ensureRegistered(new JdbcTemplate(new SingleConnectionDataSource(context.getConnection(), true)), null);
    }

    void ensureRegistered(JdbcTemplate jdbc, Long adminId) {
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM ds_datasource)", Boolean.class))) return;
        URI uri = URI.create(url.substring("jdbc:".length()));
        String host = uri.getHost() != null ? uri.getHost() : "postgres";
        int port = uri.getPort() > 0 ? uri.getPort() : 5432;
        String db = uri.getPath() != null && uri.getPath().length() > 1 ? uri.getPath().substring(1) : "datacollect";
        jdbc.update("INSERT INTO ds_datasource (name, ds_type, host, port, database_name, username, password_enc, created_by) " +
                        "VALUES (?, 'POSTGRESQL', ?, ?, ?, ?, ?, ?)",
                "平台主库 (PostgreSQL 示例)", host, port, db, user, crypto.encryptSm4(password), adminId);
    }
}
