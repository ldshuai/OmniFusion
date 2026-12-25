package com.datacollect.etl.flink;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FlinkRestClientTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void extractsDeepestCausedByAndTaskNameFromNoRestartStack() throws Exception {
        String paddedFrames = "\tat org.apache.flink.runtime.scheduler.DefaultScheduler.handleTaskFailure(DefaultScheduler.java:272)\n".repeat(25);
        String stack = "org.apache.flink.runtime.JobException: Recovery is suppressed by NoRestartBackoffTimeStrategy\n"
                + paddedFrames
                + "Caused by: java.sql.BatchUpdateException: Batch entry 0 INSERT INTO ods_osm_columbia failed\n"
                + "\tat org.postgresql.jdbc.BatchResultHandler.handleError(BatchResultHandler.java:165)\n"
                + "Caused by: org.postgresql.util.PSQLException: ERROR: current transaction is aborted\n"
                + "Caused by: org.postgresql.util.PSQLException: ERROR: column \"geom_wkb\" of relation \"ods_osm_columbia\" does not exist\n"
                + "\tat org.postgresql.core.v3.QueryExecutorImpl.receiveErrorResponse(QueryExecutorImpl.java:2733)\n";

        JsonNode root = mapper.createObjectNode()
                .put("root-exception", stack)
                .set("all-exceptions", mapper.createArrayNode().add(
                        mapper.createObjectNode()
                                .put("task", "Sink: 全量写入 ods_osm_columbia (1/1)")
                                .put("exception", stack)
                ));

        String summary = FlinkRestClient.extractFailureSummary(root);
        assertTrue(summary.contains("[Task: Sink: 全量写入 ods_osm_columbia (1/1)]"), summary);
        assertTrue(summary.contains("column \"geom_wkb\" of relation \"ods_osm_columbia\" does not exist"), summary);
        assertTrue(summary.indexOf("geom_wkb") < 240, "Deepest root cause must appear at the very front: " + summary);
        assertTrue(summary.length() <= 1520, "Summary should stay bounded");
    }

    @Test
    void preservesQualityGateBlockMessage() throws Exception {
        JsonNode root = mapper.createObjectNode()
                .put("root-exception", "java.lang.RuntimeException: 质量门禁阻断 [gate_1] 空值率超标\n\tat foo.Bar(Bar.java:1)");
        assertEquals("质量门禁阻断 [gate_1] 空值率超标", FlinkRestClient.extractFailureSummary(root));
    }
}
