package com.datacollect.ai.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class FollowUpInteractionTest {
    @Test void interruptedFirstModelMustNotHideAnApprovalOrTool() throws Exception {
        var mapper=new ObjectMapper();
        String checkpoint="""
            {"checkpoint_id":"cp","tasks":[{"name":"model","interrupts":[]}],
             "next":["model"],"values":{"messages":[{"type":"system"},{"type":"human"}]}}
            """;
        assertEquals(true,DeerFlowSessionClient.cancelledBeforeModel(mapper.readTree(checkpoint)));
        for(String bad:new String[]{checkpoint.replace("human","tool"),checkpoint.replace("model","tools"),
                checkpoint.replace("[]","[{}]"),checkpoint.replace("checkpoint_id","missing")})
            assertEquals(false,DeerFlowSessionClient.cancelledBeforeModel(mapper.readTree(bad)));
    }

    @Test void successfulRunMayStillRequireUserInput() throws Exception {
        var state = new ObjectMapper().readTree("""
            {"next":[],"tasks":[],"values":{"messages":[
              {"type":"tool","artifact":{"human_input":{"kind":"human_input_request"}}},
              {"type":"tool","name":"another_tool"}
            ]}}
            """);
        assertEquals("pending", DeerFlowSessionClient.interactionState(state));
        ((com.fasterxml.jackson.databind.node.ArrayNode)state.at("/values/messages")).addObject().put("type","human");
        assertEquals("clear", DeerFlowSessionClient.interactionState(state));
    }

    @Test void neverTreatApprovalsAndMissingEvidenceAsNormalQuestions() throws Exception {
        var mapper=new ObjectMapper();
        for(String raw : new String[]{"{}", "{\"tasks\":[],\"values\":{\"messages\":[]}}",
                "{\"tasks\":[{\"interrupts\":[{}]}],\"values\":{\"messages\":[{\"type\":\"ai\"}]}}",
                "{\"next\":[\"tools\"],\"tasks\":[],\"values\":{\"messages\":[{\"type\":\"ai\"}]}}"}){
            assertEquals("unknown",DeerFlowSessionClient.interactionState(mapper.readTree(raw)));
        }
    }
}
