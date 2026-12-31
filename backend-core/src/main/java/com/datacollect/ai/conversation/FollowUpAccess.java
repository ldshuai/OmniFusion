package com.datacollect.ai.conversation;

import com.datacollect.auth.AuthPrincipal;
import com.datacollect.auth.AuthService;
import com.datacollect.common.BusinessException;
import com.datacollect.governance.mcp.ToolRegistry;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import java.util.List;

@Service
public class FollowUpAccess {
    private final AuthService auth;
    private final Environment env;
    private final ToolRegistry tools;

    public FollowUpAccess(AuthService auth, Environment env, ToolRegistry tools) {
        this.auth = auth;
        this.env = env;
        this.tools = tools;
    }

    public List<String> currentScopes(long ownerId) {
        AuthPrincipal actor = ownerId == -1 && env.matchesProfiles("shared-workspace")
                ? AuthPrincipal.SHARED_WORKSPACE : auth.loadPrincipal(ownerId);
        if (actor == null || actor.userId() != ownerId) throw new BusinessException(403, "用户权限已失效");
        return tools.allDefinitions().stream().filter(d -> tools.hasHandler(d.name()))
                .filter(d -> AiV2Controller.isToolAllowedForUser(actor, d))
                .map(ToolRegistry.ToolDefinition::name).toList();
    }
}
