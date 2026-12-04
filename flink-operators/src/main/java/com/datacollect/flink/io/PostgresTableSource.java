package com.datacollect.flink.io;

import com.datacollect.flink.GenericRow;
import org.apache.flink.api.common.accumulators.LongCounter;
import org.apache.flink.api.common.functions.RichFlatMapFunction;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.util.Collector;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;

/**
 * 通用 PostgreSQL 服务端游标流式输入源（fetchSize=5000，恒定低堆内存读取千万级表）。
 */
public class PostgresTableSource extends RichFlatMapFunction<Integer, GenericRow> {
    private static final long serialVersionUID = 1L;

    private final String nodeId;
    private final String jdbcUrl;
    private final String username;
    private final String password;
    private final String querySql;
    private final int fetchSize;

    private transient LongCounter readCounter;

    public PostgresTableSource(String nodeId, String jdbcUrl, String username, String password, String querySql, int fetchSize) {
        this.nodeId = nodeId;
        this.jdbcUrl = jdbcUrl;
        this.username = username;
        this.password = password;
        this.querySql = querySql;
        this.fetchSize = Math.max(fetchSize, 500);
    }

    @Override
    public void open(Configuration parameters) {
        this.readCounter = getRuntimeContext().getLongCounter("node." + nodeId + ".out");
    }

    @Override
    public void flatMap(Integer trigger, Collector<GenericRow> out) throws Exception {
        Class.forName("org.postgresql.Driver");
        try (Connection conn = DriverManager.getConnection(jdbcUrl, username, password)) {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(querySql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                ps.setFetchSize(fetchSize);
                try (ResultSet rs = ps.executeQuery()) {
                    ResultSetMetaData md = rs.getMetaData();
                    int cols = md.getColumnCount();
                    String[] colNames = new String[cols];
                    for (int i = 0; i < cols; i++) {
                        colNames[i] = md.getColumnLabel(i + 1);
                    }
                    while (rs.next()) {
                        GenericRow row = new GenericRow();
                        for (int i = 0; i < cols; i++) {
                            row.put(colNames[i], rs.getObject(i + 1));
                        }
                        out.collect(row);
                        readCounter.add(1L);
                    }
                }
            }
        }
    }
}
