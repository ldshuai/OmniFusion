package com.datacollect.datasource;

import com.datacollect.common.BusinessException;
import com.datacollect.common.CryptoService;
import com.datacollect.common.PageResult;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

@Service
public class DataSourceService {
    private final JdbcTemplate jdbc;
    private final CryptoService cryptoService;
    private final List<DataSourceAdapter> adapters;
    private final ObjectMapper objectMapper;

    public DataSourceService(JdbcTemplate jdbc, CryptoService cryptoService, List<DataSourceAdapter> adapters, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.cryptoService = cryptoService;
        this.adapters = adapters;
        this.objectMapper = objectMapper;
    }

    private DataSourceAdapter resolveAdapter(String dsType) {
        return adapters.stream()
                .filter(a -> a.supports(dsType))
                .findFirst()
                .orElseThrow(() -> new BusinessException("暂不支持的数据源类型: " + dsType));
    }

    public List<Map<String, Object>> list() {
        return list(null);
    }

    public List<Map<String, Object>> list(String category) {
        String base = "SELECT id, name, ds_type, host, port, database_name, username, extra_props, status, created_at, updated_at FROM ds_datasource ";
        if ("DB".equalsIgnoreCase(category)) {
            return jdbc.queryForList(base + "WHERE UPPER(ds_type) NOT IN ('KAFKA', 'RABBITMQ', 'WEBSOCKET') ORDER BY id DESC");
        }
        if ("STREAM".equalsIgnoreCase(category)) {
            return jdbc.queryForList(base + "WHERE UPPER(ds_type) IN ('KAFKA', 'RABBITMQ', 'WEBSOCKET') ORDER BY id DESC");
        }
        return jdbc.queryForList(base + "ORDER BY id DESC");
    }

    public Long create(DataSourceConfigDto.SaveRequest req, Long userId) {
        resolveAdapter(req.dsType());
        String propsJson = toJson(req.extraProps());
        String pwdEnc = cryptoService.encryptSm4(req.password());
        return jdbc.queryForObject(
                "INSERT INTO ds_datasource (name, ds_type, host, port, database_name, username, password_enc, extra_props, created_by) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS JSONB), ?) RETURNING id",
                Long.class, req.name(), req.dsType().toUpperCase(), req.host(), req.port(),
                req.databaseName(), req.username(), pwdEnc, propsJson, userId);
    }

    public void update(Long id, DataSourceConfigDto.SaveRequest req) {
        resolveAdapter(req.dsType());
        String propsJson = toJson(req.extraProps());
        if (req.password() != null && !req.password().isBlank()) {
            jdbc.update(
                    "UPDATE ds_datasource SET name=?, ds_type=?, host=?, port=?, database_name=?, username=?, password_enc=?, extra_props=CAST(? AS JSONB), updated_at=NOW() WHERE id=?",
                    req.name(), req.dsType().toUpperCase(), req.host(), req.port(), req.databaseName(),
                    req.username(), cryptoService.encryptSm4(req.password()), propsJson, id);
        } else {
            jdbc.update(
                    "UPDATE ds_datasource SET name=?, ds_type=?, host=?, port=?, database_name=?, username=?, extra_props=CAST(? AS JSONB), updated_at=NOW() WHERE id=?",
                    req.name(), req.dsType().toUpperCase(), req.host(), req.port(), req.databaseName(),
                    req.username(), propsJson, id);
        }
    }

    public void delete(Long id) {
        List<String> blockers = new java.util.ArrayList<>();
        List<String> formTemplates = jdbc.queryForList(
                "SELECT name FROM form_template WHERE datasource_id = ? ORDER BY id", String.class, id);
        if (!formTemplates.isEmpty()) {
            blockers.add("填报模板（" + String.join("、", formTemplates) + "）");
        }
        List<String> dqModels = jdbc.queryForList(
                "SELECT name FROM dq_model WHERE output_datasource_id = ? ORDER BY id", String.class, id);
        if (!dqModels.isEmpty()) {
            blockers.add("数据质量模型（" + String.join("、", dqModels) + "）");
        }
        List<String> ontTasks = jdbc.queryForList(
                "SELECT name FROM ont_mapping_task WHERE datasource_id = ? ORDER BY id", String.class, id);
        if (!ontTasks.isEmpty()) {
            blockers.add("本体映射任务（" + String.join("、", ontTasks) + "）");
        }
        if (!blockers.isEmpty()) {
            throw new BusinessException(409, "该数据源正在被以下资源引用，无法删除，请先解除引用或删除关联项：" + String.join("；", blockers));
        }
        try {
            jdbc.update("DELETE FROM ds_datasource WHERE id = ?", id);
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            throw new BusinessException(409, "该数据源仍被其他业务资源引用，无法删除，请先清理关联项");
        }
    }

    public DataSourceConfigDto.ConnInfo getConnInfo(Long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM ds_datasource WHERE id = ?", id);
        if (rows.isEmpty()) {
            throw new BusinessException(404, "数据源不存在: " + id);
        }
        Map<String, Object> row = rows.get(0);
        String pwdEnc = (String) row.get("password_enc");
        Map<String, Object> extra = parseJson(row.get("extra_props"));
        return new DataSourceConfigDto.ConnInfo(
                ((Number) row.get("id")).longValue(),
                (String) row.get("name"),
                (String) row.get("ds_type"),
                (String) row.get("host"),
                row.get("port") != null ? ((Number) row.get("port")).intValue() : null,
                (String) row.get("database_name"),
                (String) row.get("username"),
                cryptoService.decryptSm4(pwdEnc),
                extra
        );
    }

    public Map<String, Object> testConnection(Long id) {
        DataSourceConfigDto.ConnInfo info = getConnInfo(id);
        return resolveAdapter(info.dsType()).testConnection(info);
    }

    public Map<String, Object> testAdhoc(DataSourceConfigDto.SaveRequest req) {
        DataSourceConfigDto.ConnInfo info = new DataSourceConfigDto.ConnInfo(
                null, req.name(), req.dsType().toUpperCase(), req.host(), req.port(),
                req.databaseName(), req.username(), req.password(), req.extraProps());
        return resolveAdapter(info.dsType()).testConnection(info);
    }

    public List<String> listTables(Long id) {
        DataSourceConfigDto.ConnInfo info = getConnInfo(id);
        return resolveAdapter(info.dsType()).listTables(info);
    }

    public List<Map<String, Object>> getTableSchema(Long id, String tableName) {
        DataSourceConfigDto.ConnInfo info = getConnInfo(id);
        return resolveAdapter(info.dsType()).getTableSchema(info, tableName);
    }

    public PageResult<Map<String, Object>> queryTable(Long id, DataSourceConfigDto.QueryRequest req) {
        DataSourceConfigDto.ConnInfo info = getConnInfo(id);
        return resolveAdapter(info.dsType()).queryTable(info, req);
    }

    public Map<String, Object> statsTable(Long id, String tableName) {
        DataSourceConfigDto.ConnInfo info = getConnInfo(id);
        return resolveAdapter(info.dsType()).statsTable(info, tableName);
    }

    public Map<String, Object> statsColumnDistribution(
            Long id,
            String tableName,
            List<String> columns,
            List<String> groupBy,
            int topN
    ) {
        DataSourceConfigDto.ConnInfo info = getConnInfo(id);
        return resolveAdapter(info.dsType()).statsColumnDistribution(info, tableName, columns, groupBy, topN);
    }

    public java.sql.Connection openJdbcConnection(DataSourceConfigDto.ConnInfo info) throws java.sql.SQLException {
        if (resolveAdapter(info.dsType()) instanceof JdbcDataSourceAdapter adapter) {
            return adapter.openConnection(info);
        }
        throw new BusinessException("本地表读写需要 JDBC 数据源，当前为 " + info.dsType());
    }

    public java.net.http.HttpRequest.Builder bulkRequest(DataSourceConfigDto.ConnInfo info) {
        if (resolveAdapter(info.dsType()) instanceof ElasticsearchAdapter adapter) {
            return adapter.reqBuilder(info, "/_bulk").header("Content-Type", "application/x-ndjson");
        }
        throw new BusinessException("ES 输出需要 Elasticsearch 数据源");
    }

    public Map<String, Object> executeSql(Long id, String sql) {
        DataSourceConfigDto.ConnInfo info = getConnInfo(id);
        return resolveAdapter(info.dsType()).executeSql(info, sql);
    }

    public Map<String, Object> executeQueryWithTimeout(Long id, String sql, int timeoutSec) {
        DataSourceConfigDto.ConnInfo info = getConnInfo(id);
        return resolveAdapter(info.dsType()).executeQueryWithTimeout(info, sql, timeoutSec);
    }

    public Map<String, Object> executeParameterizedQuery(Long id, String sql, List<Object> params, int timeoutSec) {
        DataSourceConfigDto.ConnInfo info = getConnInfo(id);
        return resolveAdapter(info.dsType()).executeParameterizedQuery(info, sql, params, timeoutSec);
    }

    public int executeParameterizedUpdate(Long id, String sql, List<Object> params) {
        DataSourceConfigDto.ConnInfo info = getConnInfo(id);
        return resolveAdapter(info.dsType()).executeParameterizedUpdate(info, sql, params);
    }

    public List<String> getPrimaryKeyColumns(Long id, String tableName) {
        DataSourceConfigDto.ConnInfo info = getConnInfo(id);
        return resolveAdapter(info.dsType()).getPrimaryKeyColumns(info, tableName);
    }

    private String toJson(Map<String, Object> map) {
        try {
            return objectMapper.writeValueAsString(map == null ? Map.of() : map);
        } catch (Exception e) {
            return "{}";
        }
    }

    private Map<String, Object> parseJson(Object val) {
        if (val == null) return Map.of();
        try {
            return objectMapper.readValue(val.toString(), new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }
}
