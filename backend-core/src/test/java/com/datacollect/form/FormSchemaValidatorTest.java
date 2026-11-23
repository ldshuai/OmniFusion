package com.datacollect.form;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class FormSchemaValidatorTest {
    private final FormSchemaValidator validator = new FormSchemaValidator();

    @Test
    void testRequiredFormatAndCrossFieldLogic() {
        Map<String, Object> schema = Map.of(
                "fields", List.of(
                        Map.of("key", "station", "label", "站点", "widget", "INPUT", "required", true),
                        Map.of("key", "temp", "label", "温度", "widget", "NUMBER", "required", true, "min", -50, "max", 80),
                        Map.of("key", "start_date", "label", "开始日期", "widget", "DATE", "required", true),
                        Map.of("key", "end_date", "label", "结束日期", "widget", "DATE", "required", true)
                ),
                "logicRules", List.of(
                        Map.of("expr", "end_date >= start_date", "message", "结束日期不能早于开始日期")
                )
        );

        List<String> errs = validator.validate(schema, Map.of(
                "station", "",
                "temp", "120",
                "start_date", "2026-11-20",
                "end_date", "2026-11-10"
        ));
        assertEquals(3, errs.size());
        assertTrue(errs.stream().anyMatch(e -> e.contains("必填")));
        assertTrue(errs.stream().anyMatch(e -> e.contains("超过最大值")));
        assertTrue(errs.stream().anyMatch(e -> e.contains("结束日期不能早于开始日期")));

        List<String> ok = validator.validate(schema, Map.of(
                "station", "北京一号站",
                "temp", "23.5",
                "start_date", "2026-11-10",
                "end_date", "2026-11-20"
        ));
        assertTrue(ok.isEmpty());
    }
}
