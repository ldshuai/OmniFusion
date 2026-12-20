package com.datacollect.ai.gateway;

import com.datacollect.ai.AiAuditLogger;
import com.datacollect.ai.AiProperties;
import com.datacollect.ai.AiServiceTokenManager;
import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DeerFlowSessionClientTest {

    private DeerFlowSessionClient createClient(AiProperties props) {
        ObjectMapper mapper = new ObjectMapper();
        AiServiceTokenManager tokenManager = new AiServiceTokenManager(props, mapper);
        AiAuditLogger auditLogger = new AiAuditLogger();
        return new DeerFlowSessionClient(props, tokenManager, auditLogger, mapper);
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
}
