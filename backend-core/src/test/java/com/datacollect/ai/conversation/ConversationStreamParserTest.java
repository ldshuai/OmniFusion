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

    @Test
    @SuppressWarnings("unchecked")
    void parsesAskClarificationV1OptionsAndV2FormPayloads() throws Exception {
        String v1Chunk = """
                [{"type":"tool","name":"ask_clarification","tool_call_id":"call_1","status":"success",
                  "content":"❓ 请选择目标写入方式\\n\\n  1. 覆盖写入\\n  2. 追加写入",
                  "artifact":{"human_input":{
                    "version":1,"kind":"human_input_request","source":"ask_clarification",
                    "request_id":"req-1","clarification_type":"approach_choice",
                    "question":"请选择目标写入方式","context":"目标表已存在历史记录",
                    "input_mode":"choice_with_other",
                    "options":[
                      {"id":"option-1","label":"覆盖写入","value":"覆盖写入"},
                      {"id":"option-2","label":"追加写入","value":"追加写入"}
                    ]
                  }}},{}]
                """;
        List<ConversationService.ParsedStreamItem> v1Items =
                ConversationService.parseGatewayEvent("messages", v1Chunk, mapper);
        assertEquals(2, v1Items.size());
        assertEquals("tool.result", v1Items.get(0).kind());
        assertEquals("clarification.required", v1Items.get(1).kind());
        Map<String, Object> card = v1Items.get(1).payload();
        assertEquals(1, card.get("version"));
        assertEquals("req-1", card.get("requestId"));
        assertEquals("choice_with_other", card.get("inputMode"));
        assertEquals("approach_choice", card.get("clarificationType"));
        assertEquals("目标表已存在历史记录", card.get("context"));
        List<Map<String, Object>> opts = (List<Map<String, Object>>) card.get("options");
        assertEquals(2, opts.size());
        assertEquals("option-1", opts.get(0).get("id"));
        assertTrue(String.valueOf(card.get("_fallbackText")).contains("请选择目标写入方式"));

        String v2Chunk = """
                [{"type":"tool","name":"ask_clarification","tool_call_id":"call_2","status":"success",
                  "content":"❓ 请补充 ETL 参数",
                  "artifact":{"human_input":{
                    "version":2,"kind":"human_input_request","source":"ask_clarification",
                    "request_id":"req-2","clarification_type":"missing_info",
                    "question":"请补充 ETL 参数","input_mode":"form",
                    "fields":[
                      {"name":"target_table","label":"目标表","type":"text","required":true},
                      {"name":"engine","label":"执行引擎","type":"select","required":true,
                       "options":[{"id":"o1","label":"AUTO","value":"AUTO"},{"id":"o2","label":"FLINK","value":"FLINK"}]},
                      {"name":"bad_select","label":"空下拉降级","type":"select","required":false,"options":[]},
                      {"name":"unknown_type","label":"未知类型降级","type":"custom_widget","required":false}
                    ]
                  }}},{}]
                """;
        List<ConversationService.ParsedStreamItem> v2Items =
                ConversationService.parseGatewayEvent("messages", v2Chunk, mapper);
        assertEquals(2, v2Items.size());
        Map<String, Object> formCard = v2Items.get(1).payload();
        assertEquals(2, formCard.get("version"));
        assertEquals("form", formCard.get("inputMode"));
        List<Map<String, Object>> fields = (List<Map<String, Object>>) formCard.get("fields");
        assertEquals(4, fields.size());
        assertEquals("select", fields.get(1).get("type"));
        assertEquals("text", fields.get(2).get("type"));
        assertEquals("text", fields.get(3).get("type"));
    }

    @Test
    void validatesAndNormalizesHumanInputResponseToSnakeCase() {
        assertNull(HumanInputSupport.normalizeResponse(null));

        Map<String, Object> opt = HumanInputSupport.normalizeResponse(Map.of(
                "version", 1,
                "kind", "human_input_response",
                "source", "ask_clarification",
                "requestId", "req-1",
                "responseKind", "option",
                "optionId", "option-1",
                "value", "覆盖写入"
        ));
        assertEquals("req-1", opt.get("request_id"));
        assertEquals("option", opt.get("response_kind"));
        assertEquals("option-1", opt.get("option_id"));
        assertEquals("覆盖写入", opt.get("value"));

        Map<String, Object> text = HumanInputSupport.normalizeResponse(Map.of(
                "version", 1,
                "kind", "human_input_response",
                "source", "ask_clarification",
                "requestId", "req-2",
                "responseKind", "text",
                "value", "目标表：dwd_weather"
        ));
        assertEquals("text", text.get("response_kind"));
        assertFalse(text.containsKey("option_id"));

        assertThrows(com.datacollect.common.BusinessException.class, () -> HumanInputSupport.normalizeResponse(Map.of(
                "version", 2, "kind", "human_input_response", "source", "ask_clarification",
                "requestId", "req-1", "responseKind", "text", "value", "x"
        )));
        assertThrows(com.datacollect.common.BusinessException.class, () -> HumanInputSupport.normalizeResponse(Map.of(
                "version", 1, "kind", "human_input_response", "source", "ask_clarification",
                "requestId", "req-1", "responseKind", "option", "value", "x"
        )));
        assertThrows(com.datacollect.common.BusinessException.class, () -> HumanInputSupport.normalizeResponse(Map.of(
                "version", 1, "kind", "human_input_response", "source", "ask_clarification",
                "requestId", "req-1", "responseKind", "text", "value", "   "
        )));
    }

    @Test
    @SuppressWarnings("unchecked")
    void parsesValuesEventHitlApprovalInterruptAndCombinesParallelActions() throws Exception {
        String valuesFrame = """
                {
                  "messages": [],
                  "__interrupt__": [
                    {
                      "id": "int-1",
                      "value": {
                        "version": 2,
                        "kind": "hitl_approval",
                        "request_id": "tool_approval:a1",
                        "allowed_decisions": ["approve", "reject", "edit"],
                        "pending_tool_call_ids": ["call_1"],
                        "actions": [{
                          "request_id": "tool_approval:a1",
                          "tool_call_id": "call_1",
                          "tool_name": "omni_platform_datasource_delete",
                          "args": {"id": 9, "password": "secret-val"},
                          "reason": "Deleting datasource requires approval",
                          "grant_allowed": false
                        }]
                      }
                    },
                    {
                      "id": "int-2",
                      "value": {
                        "version": 2,
                        "kind": "hitl_approval",
                        "request_id": "tool_approval:a2",
                        "allowed_decisions": ["approve", "reject", "edit", "approve_thread"],
                        "pending_tool_call_ids": ["call_2"],
                        "actions": [{
                          "request_id": "tool_approval:a2",
                          "tool_call_id": "call_2",
                          "tool_name": "omni_platform_etl_run_pipeline",
                          "args": {"id": 12},
                          "reason": "Running pipeline",
                          "grant_allowed": true
                        }]
                      }
                    }
                  ]
                }
                """;
        List<ConversationService.ParsedStreamItem> items =
                ConversationService.parseGatewayEvent("values", valuesFrame, mapper);
        assertEquals(1, items.size());
        assertEquals("approval.required", items.get(0).kind());
        Map<String, Object> combined = items.get(0).payload();
        assertEquals(2, ((List<?>) combined.get("actions")).size());
        assertEquals(List.of("call_1", "call_2"), combined.get("pending_tool_call_ids"));
        assertEquals(List.of("approve", "reject", "edit"), combined.get("allowed_decisions"));

        // Decorate & mask sensitive arguments via ApprovalService
        com.datacollect.governance.mcp.ToolRegistry registry = new com.datacollect.governance.mcp.ToolRegistry(mapper);
        registry.loadCatalog();
        ApprovalService svc = new ApprovalService(null, mapper, registry, null, null, null, null, null);
        Map<String, Object> decorated = svc.normalizeAndDecoratePayload(combined);
        assertNotNull(decorated);
        List<Map<String, Object>> actions = (List<Map<String, Object>>) decorated.get("actions");
        assertEquals("datasource_delete", actions.get(0).get("shortToolName"));
        assertEquals("high", actions.get(0).get("riskLevel"));
        assertEquals("***", ((Map<?, ?>) actions.get(0).get("args")).get("password"));
        assertTrue(((List<?>) actions.get(0).get("sensitiveFields")).contains("password"));
        assertEquals("medium", actions.get(1).get("riskLevel"));

        // Validate decisions: incomplete batch rejected; approve_thread on grantAllowed=false rejected; valid batch mapped to snake_case
        assertThrows(com.datacollect.common.BusinessException.class, () -> svc.validateDecisionResponses(
                decorated, List.of(Map.of("requestId", "tool_approval:a1", "toolCallId", "call_1", "optionId", "approve"))
        ));
        assertThrows(com.datacollect.common.BusinessException.class, () -> svc.validateDecisionResponses(
                decorated, List.of(
                        Map.of("requestId", "tool_approval:a1", "toolCallId", "call_1", "optionId", "approve_thread"),
                        Map.of("requestId", "tool_approval:a2", "toolCallId", "call_2", "optionId", "approve")
                )
        ));
        List<Map<String, Object>> validated = svc.validateDecisionResponses(
                decorated, List.of(
                        Map.of("requestId", "tool_approval:a1", "toolCallId", "call_1", "optionId", "reject", "value", "保留该数据源"),
                        Map.of("requestId", "tool_approval:a2", "toolCallId", "call_2", "optionId", "approve")
                )
        );
        assertEquals(2, validated.size());
        assertEquals("tool_approval:a1", validated.get(0).get("request_id"));
        assertEquals("reject", validated.get(0).get("option_id"));
        assertEquals("保留该数据源", validated.get(0).get("value"));
        assertEquals("approve", validated.get(1).get("option_id"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void validatesEditedApprovalArgsAgainstSchemaTypesRequiredEnumAndMaskedSecrets() {
        com.datacollect.governance.mcp.ToolRegistry registry = new com.datacollect.governance.mcp.ToolRegistry(mapper);
        registry.loadCatalog();
        ApprovalService svc = new ApprovalService(null, mapper, registry, null, null, null, null, null);

        Map<String, Object> raw = Map.of(
                "version", 2,
                "kind", "hitl_approval",
                "request_id", "tool_approval:edit1",
                "allowed_decisions", List.of("approve", "reject", "edit"),
                "pending_tool_call_ids", List.of("tc_edit1"),
                "actions", List.of(Map.of(
                        "request_id", "tool_approval:edit1",
                        "tool_call_id", "tc_edit1",
                        "tool_name", "omni_platform_datasource_update",
                        "args", Map.of("id", 5, "name", "old_db", "password", "top-secret", "engine", "AUTO"),
                        "args_schema", Map.of(
                                "type", "object",
                                "required", List.of("id", "name"),
                                "properties", Map.of(
                                        "id", Map.of("type", "integer"),
                                        "name", Map.of("type", "string"),
                                        "password", Map.of("type", "string"),
                                        "engine", Map.of("type", "string", "enum", List.of("AUTO", "LOCAL", "FLINK"))
                                )
                        ),
                        "reason", "Updating datasource",
                        "grant_allowed", false
                ))
        );
        Map<String, Object> decorated = svc.normalizeAndDecoratePayload(raw);
        assertNotNull(decorated);

        // Valid edit with explicit new secret passes
        List<Map<String, Object>> valid = svc.validateDecisionResponses(decorated, List.of(Map.of(
                "requestId", "tool_approval:edit1",
                "toolCallId", "tc_edit1",
                "optionId", "edit",
                "args", Map.of("id", 5, "name", "new_db", "password", "real-new-pwd", "engine", "FLINK")
        )));
        assertEquals("edit", valid.get(0).get("option_id"));
        assertEquals("new_db", ((Map<?, ?>) valid.get(0).get("args")).get("name"));

        // Rejects masked placeholder "***" on sensitive field
        assertThrows(com.datacollect.common.BusinessException.class, () -> svc.validateDecisionResponses(decorated, List.of(Map.of(
                "requestId", "tool_approval:edit1", "toolCallId", "tc_edit1", "optionId", "edit",
                "args", Map.of("id", 5, "name", "new_db", "password", "***")
        ))));

        // Rejects unknown/injected field
        assertThrows(com.datacollect.common.BusinessException.class, () -> svc.validateDecisionResponses(decorated, List.of(Map.of(
                "requestId", "tool_approval:edit1", "toolCallId", "tc_edit1", "optionId", "edit",
                "args", Map.of("id", 5, "name", "new_db", "injected", true)
        ))));

        // Rejects missing required field
        assertThrows(com.datacollect.common.BusinessException.class, () -> svc.validateDecisionResponses(decorated, List.of(Map.of(
                "requestId", "tool_approval:edit1", "toolCallId", "tc_edit1", "optionId", "edit",
                "args", Map.of("id", 5)
        ))));

        // Rejects wrong type (integer expected, string supplied)
        assertThrows(com.datacollect.common.BusinessException.class, () -> svc.validateDecisionResponses(decorated, List.of(Map.of(
                "requestId", "tool_approval:edit1", "toolCallId", "tc_edit1", "optionId", "edit",
                "args", Map.of("id", "not-int", "name", "new_db")
        ))));

        // Rejects invalid enum value
        assertThrows(com.datacollect.common.BusinessException.class, () -> svc.validateDecisionResponses(decorated, List.of(Map.of(
                "requestId", "tool_approval:edit1", "toolCallId", "tc_edit1", "optionId", "edit",
                "args", Map.of("id", 5, "name", "new_db", "engine", "SPARK")
        ))));
    }
}
