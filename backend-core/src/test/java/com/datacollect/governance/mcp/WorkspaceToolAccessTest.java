package com.datacollect.governance.mcp;

import com.datacollect.ai.AiAuditLogger;
import com.datacollect.ai.AiProperties;
import com.datacollect.ai.AiServiceTokenManager;
import com.datacollect.auth.AuthService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkspaceToolAccessTest {
    @Test
    void workspaceTokenRequiresSharedProfileAndMatchingLiveRun() {
        var mapper = new ObjectMapper();
        var props = new AiProperties();
        props.setEnabled(true);
        props.setServiceSecret(UUID.randomUUID().toString());
        var tokens = new AiServiceTokenManager(props, mapper);
        var registry = new ToolRegistry(mapper);
        registry.loadCatalog();
        var tool = registry.findDefinition("etl_list_operators").orElseThrow();
        var run = UUID.randomUUID();
        var conversation = UUID.randomUUID();
        String id = run.toString();
        String token = tokens.issueToken(id, "user:-1", "conversation", conversation.toString(), List.of(tool.name()));
        for (String profile : List.of("normal", "shared-workspace")) {
            try (var spring = new AnnotationConfigApplicationContext()) {
                var jdbc = mock(JdbcTemplate.class);
                var auth = mock(AuthService.class);
                spring.getEnvironment().setActiveProfiles(profile);
                spring.registerBean(JdbcTemplate.class, () -> jdbc);
                spring.registerBean(AuthService.class, () -> auth);
                spring.register(RunAccess.class);
                spring.refresh();
                var guard = new ToolGuard(spring.getBean(RunAccess.class), props, tokens, new AiAuditLogger());
                var session = guard.verifySession(token, id);
                for (String invalid : List.of("user:0", "user:-2", "user:unknown")) {
                    String bad = tokens.issueToken(id, invalid, "conversation", conversation.toString(), List.of(tool.name()));
                    assertFalse(guard.verifySession(bad, id).allowed());
                }
                if (profile.equals("normal")) {
                    assertFalse(session.allowed());
                    continue;
                }
                assertTrue(session.allowed(), session.errorCode());
                assertFalse(guard.authorizeCall(session.context(), tool).allowed());
                when(jdbc.queryForObject(anyString(), eq(Boolean.class), eq(run), eq(-1L), eq(conversation), eq(tool.name()))).thenReturn(true);
                assertTrue(guard.authorizeCall(session.context(), tool).allowed());
                verifyNoInteractions(auth);
            }
        }
    }
}
