package com.datacollect.etl;

import com.datacollect.etl.flink.GateReport;
import org.junit.jupiter.api.Test;
import java.sql.*;
import java.util.*;
import static com.datacollect.etl.LocalExecutionTest.*;
import static org.junit.jupiter.api.Assertions.*;

class StageFiveTest {
    @Test void spatialDisambiguationPrecedesOuterRows() throws Exception {
        try (var db = DriverManager.getConnection("jdbc:duckdb:"); var st = db.createStatement()) {
            String point = "010100000000000000000000000000000000000000";
            st.execute("create table l as select id, '" + point + "' geom from range(2) t(id)");
            st.execute("create table r as select id, if(id=0,'" + point + "',NULL) geom from range(2) t(id)");
            for (String type : List.of("INNER","LEFT","FULL")) {
                var p = Map.<String,Object>of("joinType",type,"leftGeomField","geom","rightGeomField","geom");
                SpatialJoinPreview.run(db,"l","r","out_" + type,p,new StringBuilder(),new HashMap<>());
                try (var rs = st.executeQuery("select count(*),count(distance_meters) from out_" + type)) {
                    assertTrue(rs.next());
                    assertEquals(Map.of("INNER",1,"LEFT",2,"FULL",3).get(type),rs.getInt(1));
                    assertEquals(1,rs.getInt(2));
                }
            }
            var error = assertThrows(RuntimeException.class, () -> SpatialJoinPreview.run(db,"l","r","bad",
                    Map.of("leftGeomField","geom","rightGeomField","missing"),new StringBuilder(),new HashMap<>()));
            assertTrue(error.getMessage().contains("右侧缺少几何字段 missing"));
        }
    }

    @Test void gateBoundariesAndUnsupportedRule() throws Exception {
        var f = new LocalExecutionTest();
        var engine = f.engine("","");
        for (int bad : List.of(5,6)) {
            f.file("rows.csv","id,label\n" + "1,ok\n".repeat(100-bad) + "2,\n".repeat(bad));
            for (String action : List.of("BLOCK","WARN","QUARANTINE")) {
                var dag = chain(node("csv_input",Map.of("fileId",1)),node("quality_gate",Map.of("failAction",action,
                        "scoreThreshold",95,"inlineRulesJson","[{\"ruleType\":\"NOT_NULL\",\"columnName\":\"label\"}]")));
                var result = engine.execute(dag,true,10,null);
                boolean blocked = action.equals("BLOCK") && bad>5;
                assertEquals(!blocked,result.success(),result.errorMessage());
                var gate = result.nodes().get(1);
                assertEquals(100.0-bad,gate.metrics().get("score"));
                int isolated = action.equals("QUARANTINE") ? bad : 0;
                assertEquals(blocked ? 0 : 100-isolated,gate.outRows());
                assertEquals((long)isolated,gate.metrics().get("quarantined"));
            }
        }
        var unknown = chain(node("csv_input",Map.of("fileId",1)),node("quality_gate",Map.of("failAction","WARN",
                "scoreThreshold",95,"inlineRulesJson","[{\"ruleType\":\"BOGUS\",\"columnName\":\"label\"}]")));
        assertTrue(engine.execute(unknown,true,10,null).errorMessage().contains("BOGUS"));
    }

    @Test void auditVerifiesQuarantineSinkIndependentlyOfGraphCardinality() {
        var gate = node("quality_gate", Map.of("failAction","QUARANTINE","quarantineTable","bad_rows"));
        var counters = new HashMap<>(Map.of("node.quality_gate.in",100L,"node.quality_gate.out",94L,
                "node.quality_gate.quarantined",6L,"node.quality_gate.score100",9400L,"node.quality_gate.failed",1L));
        assertNotNull(GateReport.read(gate,counters).error());
        counters.put("node.quality_gate_quarantine.out",6L);
        assertNull(GateReport.read(gate,counters).error());
    }
}
