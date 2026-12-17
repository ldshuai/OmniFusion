package com.datacollect.flink.quality;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.datacollect.flink.quality.FlinkQualityGateFunction.Rule;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class FlinkQualityGateFunctionTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test void roundedWeightedScoreAndCriticalOverride() throws Exception {
        Rule check = new Rule(mapper.readTree("""
                {"columnName":"label","ruleType":"NOT_NULL","weight":1,"mostly":0.95,"severity":"CRITICAL"}
                """));
        Rule range = new Rule(mapper.readTree("""
                {"columnName":"id","ruleType":"RANGE","weight":3,"config":{"min":1,"max":100}}
                """));
        assertFalse(check.accept("  "));
        assertTrue(range.accept(100));
        assertFalse(range.accept(101));
        check.errors = 5;
        assertTrue(FlinkQualityGateFunction.evaluate(List.of(check),100,95).passed());
        check.errors = 6;
        var result = FlinkQualityGateFunction.evaluate(List.of(check,range),100,95);
        assertEquals(98.5,result.score());
        assertTrue(result.critical());
        assertFalse(result.passed());
    }

    @Test void geometricAndTextRulesFailClosed() throws Exception {
        var geometry = new Rule(mapper.readTree("{\"ruleType\":\"GEOM_VALID\"}"));
        assertTrue(geometry.accept("010100000000000000000000000000000000000000"));
        assertFalse(geometry.accept("0000"));
        var regex = new Rule(mapper.readTree("""
                {"ruleType":"REGEX","config":{"pattern":"[0-9]+","ignoreNull":true}}
                """));
        assertTrue(regex.accept("a12b"));
        assertTrue(regex.accept(null));
        assertFalse(regex.accept("abc"));
        assertThrows(IllegalArgumentException.class, () -> new Rule(mapper.readTree("{\"ruleType\":\"UNKNOWN\"}")));
    }
}
