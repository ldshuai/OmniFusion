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

    Map<String, Object> executeSql(DataSourceConfigDto.ConnInfo info, String sql);
}
