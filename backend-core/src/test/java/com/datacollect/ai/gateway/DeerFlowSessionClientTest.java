package com.datacollect.ai.gateway;

import com.datacollect.ai.AiAuditLogger;
import com.datacollect.ai.AiProperties;
import com.datacollect.ai.AiServiceTokenManager;
import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class DeerFlowSessionClientTest {

    private DeerFlowSessionClient createClient(AiProperties props) {
        ObjectMapper mapper = new ObjectMapper();
        AiServiceTokenManager tokenManager = new AiServiceTokenManager(props, mapper);
        AiAuditLogger auditLogger = new AiAuditLogger();
        return new DeerFlowSessionClient(props, tokenManager, auditLogger, mapper);
    }

    @Test
    void checksLocationAgainstAdmissionBeforeExposingIdOrEvents() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var original = new AtomicBoolean(false);
        String path = "/api/threads/t/runs/";
        server.createContext(path+"stream", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Content-Location",path+"up");
                var stream = "event: metadata\ndata: {\"run_id\":\"up\"}\n\nevent: end\ndata: {}\n\n"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200,stream.length);
                exchange.getResponseBody().write(stream);
            }
        });
        server.createContext(path+"up", exchange -> {
            try (exchange) {
                var body = """
                    {"thread_id":"t","run_id":"up","status":"running","metadata":{
                      "omni_run_id":"%s","omni_admission_key":"key","omni_request_digest":"digest"}}
                    """.formatted(original.get() ? "local" : "older").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200,body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var props = new AiProperties();
            props.setEnabled(true);
            props.setGatewayUrl("http://127.0.0.1:"+server.getAddress().getPort());
            var client = createClient(props);
            var observed = new ArrayList<String>();
            Runnable stream = () -> client.streamRun("t","local","user:3","omnifusion","hello",
                    Map.of(),List.of(),List.of("file_list"),observed::add,e -> observed.add(e.eventType()),
                    new DeerFlowSessionClient.DispatchIdentity("key","local","digest"));
            assertThrows(BusinessException.class,stream::run);
            assertTrue(observed.isEmpty());
            original.set(true);
            stream.run();
            assertEquals(List.of("up","metadata","end"),observed);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void incompleteCheckpointAndUnfinishedToolsCannotClearAnInteraction() {
        var mapper = new ObjectMapper();
        var state = mapper.createObjectNode();
        state.putArray("tasks");
        var message = state.putObject("values").putArray("messages").addObject().put("type","ai");
        assertEquals("unknown",DeerFlowSessionClient.interactionState(state));
        state.put("next",false);
        assertEquals("unknown",DeerFlowSessionClient.interactionState(state));
        state.putArray("next");
        assertEquals("clear",DeerFlowSessionClient.interactionState(state));
        state.put("interrupts","invalid");
        assertEquals("unknown",DeerFlowSessionClient.interactionState(state));
        state.putArray("interrupts");
        state.putArray("tasks").addObject().put("name","tools");
        assertEquals("unknown",DeerFlowSessionClient.interactionState(state));
        state.putArray("tasks");
        for (var type : List.of("unknown_role","tool","ToolMessage")) {
            message.put("type",type);
            assertEquals("unknown",DeerFlowSessionClient.interactionState(state));
        }
        message.put("type","ai").putArray("tool_calls").addObject();
        assertEquals("unknown",DeerFlowSessionClient.interactionState(state));
    }

    @Test
    void rejectsDisallowedModelExplicitly() {
        AiProperties props = new AiProperties();
        props.setEnabled(true);
        props.setAllowedModel("omnifusion");
        props.setAllowedModels(List.of("omnifusion", "omnifusion-fast"));
        DeerFlowSessionClient client = createClient(props);

        assertEquals("omnifusion", client.resolveAndValidateModel(null));
        assertEquals("omnifusion-fast", client.resolveAndValidateModel("omnifusion-fast"));
        BusinessException ex = assertThrows(BusinessException.class,
                () -> client.resolveAndValidateModel("unauthorized-model"));
        assertEquals(403, ex.getCode());
    }

    @Test
    void keepsToolTokenOutOfPromptAndUsesUnifiedKey() {
        AiProperties props = new AiProperties();
        props.setEnabled(true);
        props.setAssistantId("data-governance");
        DeerFlowSessionClient client = createClient(props);

        String secretMarker = "tok-test-marker-12345";
        Map<String, Object> payload = client.buildStreamPayload(
                "req-1", "omnifusion", "有哪些可用算子",
                Map.of("routeKey", "etl.canvas", "targetRef", "etl:12"),
                List.of("file:1"), secretMarker
        );

        assertEquals("data-governance", payload.get("assistant_id"));
        String inputJson = payload.get("input").toString();
        assertFalse(inputJson.contains(secretMarker), "Prompt must never contain omni_tool_token");

        @SuppressWarnings("unchecked")
        Map<String, Object> config = (Map<String, Object>) payload.get("config");
        @SuppressWarnings("unchecked")
        Map<String, Object> configContext = (Map<String, Object>) config.get("context");
        @SuppressWarnings("unchecked")
        Map<String, Object> secrets = (Map<String, Object>) configContext.get("secrets");
        assertEquals(secretMarker, secrets.get("omni_tool_token"));
        assertEquals("req-1", secrets.get("omni_request_id"));

        @SuppressWarnings("unchecked")
        Map<String, Object> context = (Map<String, Object>) payload.get("context");
        assertFalse(context.containsKey("secrets"), "Secrets belong in config.context.secrets");

        @SuppressWarnings("unchecked")
        Map<String, Object> configurable = (Map<String, Object>) config.get("configurable");
        assertFalse(configurable.containsKey("omni_service_token"), "Must not use legacy omni_service_token key");
        assertFalse(configurable.containsKey("omni_tool_token"), "DeerFlow reads secrets from config.context.secrets");
    }

    @Test
    void failsExplicitlyWhenDisabled() {
        AiProperties props = new AiProperties();
        props.setEnabled(false);
        DeerFlowSessionClient client = createClient(props);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> client.createThread("t-1", Map.of()));
        assertEquals(503, ex.getCode());
    }

    @Test void gisDiscoveryFollowsTheIssuedTurnAndNotPageFields() {
        AiProperties props = new AiProperties();
        props.setAssistantId("data-governance");
        var client=createClient(props);
        var mapper=new ObjectMapper();
        for (boolean privateMode:List.of(false,true)) {
            var payload=mapper.valueToTree(client.buildStreamPayload("run","model","转换道路目录",
                Map.of("withoutMemory",privateMode,"gisEvent","forged","omni_gis_scope","sandbox_execute"),
                List.of(),"fixture",List.of("file_list","sandbox_job_status")));
            assertEquals(privateMode?"data-governance-private":"data-governance",payload.get("assistant_id").asText());
            assertEquals("sandbox_job_status",payload.at("/config/context/secrets/omni_gis_scope").asText());
            assertTrue(payload.at("/config/context/secrets/omni_gis_resume").isMissingNode());
            assertFalse(payload.get("input").toString().contains("sandbox_"));
            assertEquals("user",payload.at("/input/messages/0/role").asText());
        }
        var resume=mapper.valueToTree(client.buildStreamPayload("resume","model","交付",
                Map.of("gisEvent",java.util.UUID.randomUUID()),List.of(),"fixture2",List.of("sandbox_job_status","sandbox_publish_outputs")));
        assertEquals("true",resume.at("/config/context/secrets/omni_gis_resume").asText());
        assertEquals("system",resume.at("/input/messages/0/role").asText());
    }

    @Test void recoveryRequiresTextInTheLastModelAnswer() throws Exception {
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var complete=new AtomicBoolean();
        server.createContext("/api/threads/t/runs/up/messages", exchange -> {
            try (exchange) {
                byte[] body="""
                    {"has_more":false,"data":[
                      {"thread_id":"t","seq":2,"event_type":"llm.ai.response",
                       "content":{"id":"a","content":"正在查询","tool_calls":[{}]}},
                      {"thread_id":"t","seq":3,"event_type":"llm.ai.response",
                       "content":{"id":"b","content":"%s","tool_calls":[]}}]}
                    """.formatted(complete.get()?"已完成":"  ").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200,body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var props=new AiProperties();
            props.setEnabled(true);
            props.setGatewayUrl("http://127.0.0.1:"+server.getAddress().getPort());
            var client=createClient(props);
            assertThrows(BusinessException.class,()->client.recoverAnswer("t","up",3));
            complete.set(true);
            assertTrue(client.recoverAnswer("t","up",3).endsWith("已完成"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void attachesHumanInputResponseOnlyOnUserTurnsAndInspectsClarificationPayload() throws Exception {
        AiProperties props = new AiProperties();
        props.setEnabled(true);
        props.setAssistantId("data-governance");
        DeerFlowSessionClient client = createClient(props);
        ObjectMapper mapper = new ObjectMapper();

        Map<String, Object> hiResp = Map.of(
                "version", 1,
                "kind", "human_input_response",
                "source", "ask_clarification",
                "request_id", "req-9",
                "response_kind", "option",
                "option_id", "option-1",
                "value", "覆盖写入"
        );
        var userPayload = mapper.valueToTree(client.buildStreamPayload(
                "run-1", "omnifusion", "覆盖写入", Map.of(), List.of(), "tok", List.of("etl_create_pipeline"), hiResp
        ));
        assertEquals("req-9", userPayload.at("/input/messages/0/additional_kwargs/human_input_response/request_id").asText());
        assertEquals("option-1", userPayload.at("/input/messages/0/additional_kwargs/human_input_response/option_id").asText());

        var internalPayload = mapper.valueToTree(client.buildStreamPayload(
                "run-2", "omnifusion", "GIS 完成通知",
                Map.of("gisEvent", java.util.UUID.randomUUID()), List.of(), "tok", List.of("sandbox_job_status"), hiResp
        ));
        assertTrue(internalPayload.at("/input/messages/0/additional_kwargs").isMissingNode());

        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/threads/t/runs/up", exchange -> {
            try (exchange) {
                byte[] body = """
                    {"thread_id":"t","run_id":"up","status":"success","metadata":{
                      "omni_run_id":"local","omni_admission_key":"key","omni_request_digest":"digest"}}
                    """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.createContext("/api/threads/t/state", exchange -> {
            try (exchange) {
                byte[] body = """
                    {"checkpoint_id":"cp-1","next":[],"tasks":[],"values":{"messages":[
                      {"type":"tool","tool_call_id":"tc-1","content":"❓ 请选择目标表",
                       "artifact":{"human_input":{
                         "version":1,"kind":"human_input_request","source":"ask_clarification",
                         "request_id":"req-99","clarification_type":"missing_info",
                         "question":"请选择目标表","input_mode":"choice_with_other",
                         "options":[{"id":"option-1","label":"dwd_a","value":"dwd_a"}]
                       }}}
                    ]}}
                    """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            props.setGatewayUrl("http://127.0.0.1:" + server.getAddress().getPort());
            DeerFlowSessionClient liveClient = createClient(props);
            var evidence = liveClient.inspectRun("t", 3L,
                    new DeerFlowSessionClient.DispatchIdentity("key", "local", "digest"), "up");
            assertEquals("pending", evidence.interaction());
            assertEquals("❓ 请选择目标表", evidence.question());
            assertNotNull(evidence.clarification());
            assertEquals("req-99", evidence.clarification().get("requestId"));
            assertEquals("choice_with_other", evidence.clarification().get("inputMode"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void buildsSnakeCaseResumePayloadAndInspectsWaitingApprovalRun() throws Exception {
        AiProperties props = new AiProperties();
        props.setEnabled(true);
        props.setAssistantId("data-governance");
        DeerFlowSessionClient client = createClient(props);
        ObjectMapper mapper = new ObjectMapper();

        var resumePayload = mapper.valueToTree(client.buildResumePayload(
                "run-1", "omnifusion", Map.of("approvalMode", "ask", "routeKey", "etl.canvas"),
                List.of(), "fresh-tok", List.of("datasource_delete"),
                List.of(Map.of("requestId", "tool_approval:1", "toolCallId", "tc-1", "optionId", "approve"))
        ));
        assertTrue(resumePayload.path("input").isMissingNode(), "resume payload must not send input");
        assertEquals("tool_approval:1", resumePayload.at("/command/resume/responses/0/request_id").asText());
        assertEquals("tc-1", resumePayload.at("/command/resume/responses/0/tool_call_id").asText());
        assertEquals("approve", resumePayload.at("/command/resume/responses/0/option_id").asText());
        assertEquals("fresh-tok", resumePayload.at("/config/context/secrets/omni_tool_token").asText());
        assertEquals("ask", resumePayload.at("/context/tool_approval_mode").asText());

        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/threads/t/runs/up", exchange -> {
            try (exchange) {
                byte[] body = """
                    {"thread_id":"t","run_id":"up","status":"waiting_for_input","metadata":{
                      "omni_run_id":"local","omni_admission_key":"key","omni_request_digest":"digest",
                      "hitl_approval":{
                        "version":2,"kind":"hitl_approval","request_id":"tool_approval:42",
                        "allowed_decisions":["approve","reject","edit"],
                        "pending_tool_call_ids":["tc-42"],
                        "actions":[{"request_id":"tool_approval:42","tool_call_id":"tc-42",
                          "tool_name":"omni_platform_datasource_delete","args":{"id":7},"reason":"High risk","grant_allowed":false}]
                      }}}
                    """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            props.setGatewayUrl("http://127.0.0.1:" + server.getAddress().getPort());
            DeerFlowSessionClient liveClient = createClient(props);
            var evidence = liveClient.inspectRun("t", 3L,
                    new DeerFlowSessionClient.DispatchIdentity("key", "local", "digest"), "up");
            assertEquals("waiting_for_input", evidence.status());
            assertEquals("pending_approval", evidence.interaction());
            assertNotNull(evidence.approval());
            assertEquals("tool_approval:42", evidence.approval().get("request_id"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void listsAndRevokesThreadGrantsAndCancelsPendingApprovalViaAllReject() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var revoked = new AtomicBoolean(false);
        var sawAllReject = new AtomicBoolean(false);
        server.createContext("/api/threads/t/tool-approvals/grants", exchange -> {
            try (exchange) {
                if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                    revoked.set(true);
                    byte[] body = "{\"revoked\":true}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                } else {
                    exchange.sendResponseHeaders(405, -1);
                }
            }
        });
        server.createContext("/api/threads/t/tool-approvals", exchange -> {
            try (exchange) {
                byte[] body = "{\"requests\":[],\"grants\":[{\"request_id\":\"g1\",\"operation\":{\"tool_name\":\"omni_platform_etl_run_pipeline\"}}]}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.createContext("/api/threads/t/runs/stream", exchange -> {
            try (exchange) {
                String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (reqBody.contains("\"option_id\":\"reject\"") && reqBody.contains("\"command\"")) {
                    sawAllReject.set(true);
                }
                byte[] sse = "event: end\ndata: {}\n\n".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, sse.length);
                exchange.getResponseBody().write(sse);
            }
        });
        server.start();
        try {
            AiProperties props = new AiProperties();
            props.setEnabled(true);
            props.setAssistantId("data-governance");
            props.setGatewayUrl("http://127.0.0.1:" + server.getAddress().getPort());
            DeerFlowSessionClient client = createClient(props);

            var listed = client.listToolApprovals("t", 3L);
            assertEquals(1, ((List<?>) listed.get("grants")).size());
            assertTrue(client.revokeApprovalGrants("t", 3L));
            assertTrue(revoked.get());

            boolean cleared = client.rejectPendingApprovalBestEffort(
                    "t", "run-cancel-1", "user:3", "omnifusion",
                    List.of(Map.of("request_id", "tool_approval:9", "tool_call_id", "tc-9", "option_id", "reject", "value", "用户取消"))
            );
            assertTrue(cleared);
            assertTrue(sawAllReject.get());
        } finally {
            server.stop(0);
        }
    }
}
