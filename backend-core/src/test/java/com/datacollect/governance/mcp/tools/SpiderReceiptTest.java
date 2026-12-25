package com.datacollect.governance.mcp.tools;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class SpiderReceiptTest {
    @Test void compactKeepsEdgesCountAndLogsWithoutChangingFullOutput() {
        var rows = List.of(1, 2, 3, 4, 5, 6);
        Map<String, Object> result = Map.of("outputs", rows, "logs", List.of("ok"), "variables", Map.of("all", rows));
        var receipt = RealtimeAndSpiderTools.debugReceipt(result, true);
        assertEquals(6, receipt.get("outputCount"));
        assertFalse(receipt.containsKey("variables"));
        assertTrue(result.containsKey("variables"));
        assertEquals(List.of(1, 2, 5, 6), receipt.get("outputs"));
        assertEquals(result.get("logs"), receipt.get("logs"));
        assertSame(result, RealtimeAndSpiderTools.debugReceipt(result, false));
        assertEquals(rows, result.get("outputs"));
    }

    @Test void compactDoesNotDuplicateShortResultsOrHideErrors() {
        for (var rows : List.of(List.of(), List.of(1), List.of(1, 2, 3, 4))) {
            var receipt = RealtimeAndSpiderTools.debugReceipt(Map.of("outputs", rows), true);
            assertEquals(rows, receipt.get("outputs"));
            assertEquals(rows.size(), receipt.get("outputCount"));
        }
        Map<String, Object> error = Map.of("success", false, "error", "timeout");
        assertSame(error, RealtimeAndSpiderTools.debugReceipt(error, true));
    }
}
