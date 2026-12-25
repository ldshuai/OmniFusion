package com.datacollect.datasource;

import com.datacollect.common.PageResult;

import java.util.List;
import java.util.Map;

public interface DataSourceAdapter {
    boolean supports(String dsType);

    String buildJdbcUrl(DataSourceConfigDto.ConnInfo info);

    Map<String, Object> testConnection(DataSourceConfigDto.ConnInfo info);

    List<String> listTables(DataSourceConfigDto.ConnInfo info);

    List<Map<String, Object>> getTableSchema(DataSourceConfigDto.ConnInfo info, String tableName);

    PageResult<Map<String, Object>> queryTable(DataSourceConfigDto.ConnInfo info, DataSourceConfigDto.QueryRequest req);

    Map<String, Object> statsTable(DataSourceConfigDto.ConnInfo info, String tableName);

    default Map<String, Object> statsColumnDistribution(
            DataSourceConfigDto.ConnInfo info,
            String tableName,
            List<String> columns,
            List<String> groupBy,
            int topN
    ) {
        throw new UnsupportedOperationException("当前数据源不支持按列分布统计");
    }

    Map<String, Object> executeSql(DataSourceConfigDto.ConnInfo info, String sql);

    default Map<String, Object> executeQueryWithTimeout(DataSourceConfigDto.ConnInfo info, String sql, int timeoutSec) {
        return executeSql(info, sql);
    }

    default Map<String, Object> executeParameterizedQuery(DataSourceConfigDto.ConnInfo info, String sql, List<Object> params, int timeoutSec) {
        throw new UnsupportedOperationException("当前数据源不支持参数化查询");
    }

    default int executeParameterizedUpdate(DataSourceConfigDto.ConnInfo info, String sql, List<Object> params) {
        throw new UnsupportedOperationException("当前数据源不支持参数化更新");
    }

    default List<String> getPrimaryKeyColumns(DataSourceConfigDto.ConnInfo info, String tableName) {
        return List.of();
    }
}
