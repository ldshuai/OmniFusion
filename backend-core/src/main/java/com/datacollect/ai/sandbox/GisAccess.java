package com.datacollect.ai.sandbox;

import com.datacollect.ai.AiProperties;
import com.datacollect.auth.AuthPrincipal;
import com.datacollect.auth.AuthService;
import com.datacollect.common.BusinessException;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import java.util.*;

@Component
public class GisAccess {
    private final AuthService auth;
    private final Environment env;
    private final AiProperties ai;

    public GisAccess(AuthService auth, Environment env, AiProperties ai) {
        this.auth = auth;
        this.env = env;
        this.ai = ai;
    }

    public boolean enabled() {
        return env.getProperty("GIS_ENABLED", Boolean.class, false)
                && ai.isEnabled() && "data-governance".equals(ai.getAssistantId());
    }

    public boolean accepting() {
        return enabled() && env.getProperty("GIS_ACCEPT_NEW_JOBS",Boolean.class,true);
    }

    public String userId() {
        return id(ai.getGatewayOwnerUserId().trim()).toString();
    }

    public AuthPrincipal actor(long owner) {
        var user = owner == -1 && env.matchesProfiles("shared-workspace")
                ? AuthPrincipal.SHARED_WORKSPACE : auth.loadPrincipal(owner);
        if (!user.isAdmin() && !user.hasPermission("governance.gis.execute"))
            throw new BusinessException(403, "未授予 GIS 计算权限");
        return user;
    }

    public static UUID id(Object raw) {
        try {
            UUID value = UUID.fromString(String.valueOf(raw));
            if (value.toString().equals(String.valueOf(raw))) return value;
        } catch (IllegalArgumentException ignored) { }
        throw new BusinessException("无效的 GIS 标识");
    }
}
