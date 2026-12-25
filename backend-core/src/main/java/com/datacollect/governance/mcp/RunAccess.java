package com.datacollect.governance.mcp;

import com.datacollect.auth.AuthPrincipal;
import com.datacollect.auth.AuthService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import com.datacollect.ai.conversation.AiV2Controller;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import java.util.UUID;

@Component
public class RunAccess {
    private final JdbcTemplate jdbc;
    private final AuthService auth;
    private boolean sharedWorkspace;

    @Autowired
    void configureWorkspace(Environment environment) {
        sharedWorkspace = environment.matchesProfiles("shared-workspace");
    }

    // V11 reserves this non-login identity for the shared workspace security chain.
    boolean isWorkspaceOwner(Long ownerId) {
        return sharedWorkspace && AuthPrincipal.SHARED_WORKSPACE.userId().equals(ownerId);
    }

    public RunAccess(JdbcTemplate jdbc, AuthService auth) {
        this.jdbc = jdbc;
        this.auth = auth;
    }

    @org.springframework.beans.factory.annotation.Value("${OMNI_AI_DISCOVERY_USER:admin}")
    private String discoveryUser;

    public java.util.Set<String> discoveryScope(ToolRegistry registry) {
        var ids=jdbc.queryForList("SELECT id FROM sys_user WHERE username=? AND status=1",Long.class,discoveryUser);
        if (ids.size()!=1) return java.util.Set.of();
        var user=auth.loadPrincipal(ids.get(0));
        return registry.allDefinitions().stream()
                .filter(tool -> !"gis".equals(tool.kind()) || registry.hasHandler(tool.name()))
                .filter(tool -> !tool.name().startsWith("sql_") || registry.hasHandler(tool.name()))
                .filter(tool -> AiV2Controller.isToolAllowedForUser(user,tool))
                .map(ToolRegistry.ToolDefinition::name).collect(java.util.stream.Collectors.toSet());
    }

    public boolean permits(ToolRegistry.ToolCallContext ctx, ToolRegistry.ToolDefinition tool) {
        try {
            UUID id = UUID.fromString(ctx.requestId());
            Boolean active = jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM ai_run r JOIN ai_conversation c ON c.id=r.conversation_id
                    WHERE r.id=? AND r.state='running' AND c.owner_id=? AND c.id=? AND c.deleted_at IS NULL
                    AND NOT EXISTS (SELECT 1 FROM ai_gis_job j WHERE j.origin_run_id=r.id AND j.delivery_state='pending_resume')
                    AND (r.client_message_id NOT LIKE 'gis-completed:%' OR ? IN ('sandbox_job_status','sandbox_publish_outputs')))
                """, Boolean.class, id, ctx.ownerId(), UUID.fromString(ctx.scopeRef()),tool.name());
            if (!Boolean.TRUE.equals(active)) return false;
            if ("gis".equals(tool.kind()) && !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM ai_conversation WHERE id=? AND agent IN ('data-governance','data-governance-private'))
                """, Boolean.class,UUID.fromString(ctx.scopeRef())))) return false;
            AuthPrincipal actor = isWorkspaceOwner(ctx.ownerId())
                    ? AuthPrincipal.SHARED_WORKSPACE : auth.loadPrincipal(ctx.ownerId());
            return AiV2Controller.isToolAllowedForUser(actor, tool);
        } catch (RuntimeException invalid) {
            return false;
        }
    }
}
