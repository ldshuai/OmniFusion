package com.datacollect.governance.mcp.tools;

import com.datacollect.etl.DagModels.NodeExecutionResult;
import com.datacollect.etl.DagModels.RunResult;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class EtlReceiptTest {
    @Test
    void limitsOnlyTheSampleAndKeepsFailuresVisible() {
        var input = new NodeExecutionResult("a","a","filter","SUCCESS", 10, 9, 1, "", null,
                List.of("x"), List.of(Map.of("x",1), Map.of("x",2), Map.of("x",3)));
        var failed = new NodeExecutionResult("b","b","table_output","FAILED",9,0,1,"","write failed",null,null);
        var result = new RunResult(7L,false,2,"failed",List.of(input,failed));
        assertSame(result, EtlReceipt.project(result, Map.of()));
        var receipt = (Map<?,?>) EtlReceipt.project(result, Map.of("compact",true));
        assertEquals(false, receipt.get("success"));
        assertEquals(List.of(Map.of("x",1), Map.of("x",2)), ((Map<?,?>) receipt.get("sample")).get("rows"));
        assertTrue(receipt.get("nodes").toString().contains("write failed"));
        assertEquals(3, input.previewRows().size());
    }
}
