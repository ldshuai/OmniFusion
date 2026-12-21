package com.datacollect.ai.conversation;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ConversationStreamParserTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void parsesMessagesTupleForAiTextToolCallsAndResults() {
        String aiChunk = """
                [{"type":"AIMessageChunk","content":"正在查询可用算子","tool_calls":[{"name":"etl_list_operators"}]},{"langgraph_node":"model"}]
                """;
        List<ConversationService.ParsedStreamItem> items = ConversationService.parseGatewayEvent("messages", aiChunk, mapper);
        assertEquals(2, items.size());
        assertEquals("tool.started", items.get(0).kind());
        assertEquals("etl_list_operators", items.get(0).payload().get("tool"));
        assertEquals("text.delta", items.get(1).kind());
        assertEquals("正在查询可用算子", items.get(1).payload().get("delta"));

        String toolChunk = """
                [{"type":"tool","name":"etl_list_operators","status":"success","content":"{\\"count\\":83}"},{}]
                """;
        List<ConversationService.ParsedStreamItem> toolItems = ConversationService.parseGatewayEvent("messages", toolChunk, mapper);
        assertEquals(1, toolItems.size());
        assertEquals("tool.result", toolItems.get(0).kind());
        assertEquals("ok", toolItems.get(0).payload().get("status"));
    }

    @Test
    void filtersHumanEchoAndDetectsDeerFlowErrorFallback() {
        String human = """
                [{"type":"human","content":"hello"},{}]
                """;
        assertTrue(ConversationService.parseGatewayEvent("messages", human, mapper).isEmpty());

        String hidden = """
                [{"type":"ai","content":"<system-reminder/>","additional_kwargs":{"hide_from_ui":true}},{}]
                """;
        assertTrue(ConversationService.parseGatewayEvent("messages", hidden, mapper).isEmpty());

        String errFallback = """
                [{"type":"ai","content":"The configured LLM provider rejected the request","additional_kwargs":{"deerflow_error_fallback":true}},{}]
                """;
        List<ConversationService.ParsedStreamItem> errs = ConversationService.parseGatewayEvent("messages", errFallback, mapper);
        assertEquals(1, errs.size());
        assertEquals("error", errs.get(0).kind());
    }

    @Test
    void projectsStructuredResultsAndRejectsIncompleteStreams() throws Exception {
        var result = java.util.Map.of("status","ok","operationId","receipt",
                "data",java.util.Map.of("totalCount",83,"password","hidden-value"));
        var event = java.util.Map.of("type","tool","name","omni_platform_etl_list_operators",
                "content",mapper.writeValueAsString(result));
        var items=ConversationService.parseGatewayEvent("messages",mapper.writeValueAsString(event),mapper);
        assertEquals("receipt",items.get(0).payload().get("operationId"));
        assertTrue(items.get(0).payload().toString().contains("83"));
        assertFalse(items.toString().contains("hidden-value"));
        assertEquals("error",ConversationService.parseGatewayEvent("gap","{}",mapper).get(0).kind());
    }

    private Map<String, Object> parseTool(String name, Object content, String status) throws Exception {
        var event = Map.of("type", "tool", "name", name, "status", status, "content", content);
        return ConversationService.parseGatewayEvent("messages", mapper.writeValueAsString(event), mapper)
                .get(0).payload();
    }

    @Test
    void keepsRealNativeToolDetailsAndMasksNestedCredentials() throws Exception {
        var result = Map.of("tools", List.of(Map.of("name", "datasource_list", "api_key", "hidden-value")),
                "headers", Map.of("Authorization", "Basic hidden-value"), "count", 1);
        var data = parseTool("tool_search", mapper.writeValueAsString(result), "success").get("data");
        assertTrue(data.toString().contains("datasource_list"));
        assertFalse(data.toString().contains("hidden-value"));
        String text = "读取技能说明\n" + "abc".repeat(1000);
        assertEquals(text, parseTool("read_file", List.of(Map.of("text", text)), "success").get("data"));
    }

    @Test
    void retainsFailureDetailsWithoutSecretsInTextOrDirectEvents() throws Exception {
        String error = "连接失败\n密码: 'hidden value'\nAuthorization: Bearer hidden-value\n"
                + "jdbc:mysql://guest:hidden-value@db/test?token=hidden-value&mode=read\n"
                + "-----BEGIN PRIVATE KEY-----\nhidden-value\n-----END PRIVATE KEY-----";
        var result = parseTool("read_file", error, "error");
        assertEquals("failed", result.get("status"));
        assertTrue(result.toString().contains("连接失败"));
        assertFalse(result.toString().contains("hidden"));
        var direct = Map.of("tool", "read_file", "error", Map.of("safeMessage", error, "accessToken", "hidden"));
        var payload = ConversationService.parseGatewayEvent("tool.result", mapper.writeValueAsString(direct), mapper)
                .get(0).payload();
        assertFalse(payload.toString().contains("hidden"));
        assertTrue(payload.get("data").toString().contains("连接失败"));
    }

    @Test
    void keepsPlatformErrorAndBoundsLongPreviews() throws Exception {
        var failure = Map.of("status", "failed", "error", Map.of("safeMessage", "无权限", "cookie", "hidden"));
        var result = parseTool("omni_platform_datasource_list", failure, "error");
        assertTrue(result.toString().contains("无权限"));
        assertFalse(result.toString().contains("hidden"));
        String preview = (String) parseTool("read_file", "a".repeat(270000), "success").get("data");
        assertTrue(preview.startsWith("aaa"));
        assertTrue(preview.endsWith("已截断）"));
    }
}
