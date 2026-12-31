package com.datacollect.realtime;

import com.datacollect.common.BusinessException;
import com.datacollect.common.CryptoService;
import com.datacollect.etl.DagModels.*;
import com.datacollect.etl.DagValidator;
import com.datacollect.etl.OperatorRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class RealtimeRoutingTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final StreamTransformProcessor processor = new StreamTransformProcessor(mapper,
            new CryptoService("0123456789abcdeffedcba9876543210"));
    private final DagValidator validator = new DagValidator(new OperatorRegistry());
    private final RealtimeJobManager manager = new RealtimeJobManager(null,mapper,processor,null,null,null,
            validator,new RealtimeOperatorRegistry(),null,"kafka:9092");

    private DagNode node(String id, String op, Map<String,Object> params) {
        return new DagNode(id,op,id,new Position(0,0),params);
    }

    private DagNode source(String id) {
        return node(id,"rt_kafka_source",Map.of("bootstrapServers","kafka:9092","groupId","tests","topic",id));
    }

    private DagNode sink(String id) {
        return node(id,"rt_kafka_sink",Map.of("bootstrapServers","kafka:9092","topic",id));
    }

    private DagEdge edge(String from, String to) {
        return new DagEdge(from+"-"+to,from,to,"out","in");
    }

    @SuppressWarnings("unchecked")
    private Map<String,Object> step(Map<String,Object> trace,String id) {
        return ((List<Map<String,Object>>)trace.get("nodes")).stream().filter(n -> id.equals(n.get("nodeId"))).findFirst().orElseThrow();
    }

    @Test void independentSourcesAndOppositeFilters() {
        var hi = node("hi","rt_filter",Map.of("field","v","op","GT","value","8"));
        var lo = node("lo","rt_filter",Map.of("field","v","op","LT","value","8"));
        var dag = new DagDefinition("1",List.of(hi,sink("x"),lo,source("a"),sink("y"),source("b"),sink("z")),
                List.of(edge("a","hi"),edge("a","lo"),edge("hi","x"),edge("lo","y"),edge("b","z")));
        var trace = manager.previewDag(dag,"{\"v\":7}","a");
        assertEquals(0,step(trace,"hi").get("outRows"));
        assertEquals(1,step(trace,"lo").get("outRows"));
        assertEquals(1,step(trace,"y").get("inRows"));
        assertEquals("SKIPPED",step(trace,"z").get("status"));
        var other = manager.previewDag(dag,"{\"v\":9}","b");
        assertEquals(0,step(other,"x").get("inRows"));
        assertEquals(1,step(other,"z").get("inRows"));
        assertThrows(BusinessException.class,() -> manager.previewDag(dag,"{}",null));
        assertThrows(BusinessException.class,() -> manager.previewDag(dag,"{}","lo"));
    }

    @Test void mergedBranchesKeepIdenticalRowsAndIsolateChanges() {
        var a = node("a","clean_add_col",Map.of("targetField","v","expr","(sensor.t + 2) * 3","valueMode","EXPRESSION"));
        var b = node("b","clean_add_col",Map.of("targetField","tag","expr","v * 2"));
        var c = node("c","clean_add_col",Map.of("targetField","tag","expr","'v * 2'","valueMode","CONSTANT"));
        var dag = new DagDefinition("1",List.of(source("s"),a,b,c,sink("out")),List.of(
                edge("s","a"),edge("s","b"),edge("s","c"),edge("a","out"),edge("b","out"),edge("c","out")));
        var trace = manager.previewDag(dag,"{\"v\":7,\"sensor\":{\"t\":3}}",null);
        assertEquals(3,step(trace,"out").get("inRows"));
        var rows = (List<?>)trace.get("outputRecords");
        assertEquals(2,Collections.frequency(rows,Map.of("v",7,"sensor",Map.of("t",3),"tag","v * 2")));
        assertTrue(rows.contains(Map.of("v",new BigDecimal("15"),"sensor",Map.of("t",3))));
    }

    @Test void failureDoesNotDiscardOtherRecordsOrBranches() {
        var split = node("split","rt_json_split",Map.of("arrayField","items"));
        var calc = node("calc","clean_add_col",Map.of("targetField","x","valueMode","EXPRESSION","expr","10 / item"));
        var dag = new DagDefinition("1",List.of(source("s"),split,calc,sink("good"),sink("all")),
                List.of(edge("s","split"),edge("split","calc"),edge("calc","good"),edge("split","all")));
        var trace = manager.previewDag(dag,"{\"items\":[0,2]}",null);
        assertEquals(false,trace.get("success"));
        assertEquals(1,step(trace,"calc").get("errorCount"));
        assertEquals(1,step(trace,"good").get("outRows"));
        assertEquals(2,step(trace,"all").get("outRows"));
        assertTrue(step(trace,"calc").get("error").toString().contains("除数"));
    }

    @Test void invalidNodesNeverPassThrough() {
        var bad = node("bad","unknown",Map.of());
        assertThrows(BusinessException.class,() -> processor.applyOperators(Map.of("v",7),List.of(bad)));
        var malformed = node("bad","clean_add_col",Map.of("targetField","v","valueMode","EXPRESSION","expr","v +"));
        for (var n : List.of(bad,malformed)) {
            var dag = new DagDefinition("1",List.of(source("s"),n),List.of(edge("s","bad")));
            assertEquals("bad",manager.validate(dag).nodeErrors().get(0).nodeId());
            assertThrows(BusinessException.class,() -> manager.previewDag(dag,"{}",null));
        }
        var reversed = new DagDefinition("1",List.of(source("a"),sink("b"),source("c")),List.of(edge("a","b"),edge("b","c")));
        assertFalse(manager.validate(reversed).valid());
    }
}
