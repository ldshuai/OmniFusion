package com.datacollect.datasource;

import jakarta.validation.constraints.NotBlank;

import java.util.Map;

public class DataSourceConfigDto {
    public record SaveRequest(
            @NotBlank(message = "数据源名称不能为空") String name,
            @NotBlank(message = "数据源类型不能为空") String dsType,
            @NotBlank(message = "主机地址不能为空") String host,
            Integer port,
            String databaseName,
            String username,
            String password,
            Map<String, Object> extraProps
    ) {}

    public record QueryRequest(
            @NotBlank(message = "表名不能为空") String tableName,
            String filterColumn,
            String filterOp,
            String filterValue,
            int page,
            int size
    ) {
        public int safePage() { return Math.max(page, 1); }
        public int safeSize() { return size <= 0 ? 20 : Math.min(size, 500); }
    }

    public record InternalSqlRequest(
            @NotBlank String sql,
            Map<String, Object> params
    ) {}

    public record ConnInfo(
            Long id,
            String name,
            String dsType,
            String host,
            Integer port,
            String databaseName,
            String username,
            String plainPassword,
            Map<String, Object> extraProps
    ) {}
}
