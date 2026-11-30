package com.datacollect.datasource;

import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.BusinessException;
import com.datacollect.common.PageResult;
import com.datacollect.common.Result;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
public class DataSourceController {
    private final DataSourceService dataSourceService;
    private final String internalToken;

    public DataSourceController(
            DataSourceService dataSourceService,
            @Value("${dc.internal.token}") String internalToken) {
        this.dataSourceService = dataSourceService;
        this.internalToken = internalToken;
    }

    @GetMapping("/api/datasources")
    public Result<List<Map<String, Object>>> list(@RequestParam(required = false) String category) {
        return Result.ok(dataSourceService.list(category));
    }

    @PostMapping("/api/datasources")
    public Result<Map<String, Long>> create(
            @Valid @RequestBody DataSourceConfigDto.SaveRequest req,
            @AuthenticationPrincipal AuthPrincipal user) {
        Long id = dataSourceService.create(req, user != null ? user.userId() : null);
        return Result.ok(Map.of("id", id));
    }

    @PutMapping("/api/datasources/{id}")
    public Result<Void> update(@PathVariable Long id, @Valid @RequestBody DataSourceConfigDto.SaveRequest req) {
        dataSourceService.update(id, req);
        return Result.ok();
    }

    @DeleteMapping("/api/datasources/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        dataSourceService.delete(id);
        return Result.ok();
    }

    @PostMapping("/api/datasources/{id}/test")
    public Result<Map<String, Object>> test(@PathVariable Long id) {
        return Result.ok(dataSourceService.testConnection(id));
    }

    @PostMapping("/api/datasources/test-adhoc")
    public Result<Map<String, Object>> testAdhoc(@Valid @RequestBody DataSourceConfigDto.SaveRequest req) {
        return Result.ok(dataSourceService.testAdhoc(req));
    }

    @GetMapping("/api/datasources/{id}/tables")
    public Result<List<String>> listTables(@PathVariable Long id) {
        return Result.ok(dataSourceService.listTables(id));
    }

    @GetMapping("/api/datasources/{id}/tables/{tableName}/schema")
    public Result<List<Map<String, Object>>> schema(@PathVariable Long id, @PathVariable String tableName) {
        return Result.ok(dataSourceService.getTableSchema(id, tableName));
    }

    @PostMapping("/api/datasources/{id}/query")
    public Result<PageResult<Map<String, Object>>> query(
            @PathVariable Long id,
            @Valid @RequestBody DataSourceConfigDto.QueryRequest req) {
        return Result.ok(dataSourceService.queryTable(id, req));
    }

    @GetMapping("/api/datasources/{id}/tables/{tableName}/stats")
    public Result<Map<String, Object>> stats(@PathVariable Long id, @PathVariable String tableName) {
        return Result.ok(dataSourceService.statsTable(id, tableName));
    }

    @PostMapping("/internal/datasource/{id}/execute")
    public Result<Map<String, Object>> internalExecute(
            @PathVariable Long id,
            @RequestHeader(value = "X-Internal-Token", required = false) String token,
            @Valid @RequestBody DataSourceConfigDto.InternalSqlRequest req) {
        if (!internalToken.equals(token)) {
            throw new BusinessException(403, "非法的内部调用令牌");
        }
        return Result.ok(dataSourceService.executeSql(id, req.sql()));
    }
}
