package com.datacollect.ai.conversation;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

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
}
