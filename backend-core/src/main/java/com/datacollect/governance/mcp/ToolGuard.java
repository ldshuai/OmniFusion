package com.datacollect.governance.mcp;

import com.datacollect.ai.AiAuditLogger;
import com.datacollect.ai.AiProperties;
import com.datacollect.ai.AiServiceTokenManager;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 治理 MCP 端点安全守卫（P03）。
 * 强制校验受信服务令牌、requestId 绑定、过期时间、非空工具授权范围与写入门禁。
 */
@Component
public class ToolGuard {

    public record GuardDecision(
            boolean allowed,
            int httpStatus,
            String errorCode,
            String safeMessage,
            ToolRegistry.ToolCallContext context
    ) {
        public static GuardDecision allow(ToolRegistry.ToolCallContext ctx) {
            return new GuardDecision(true, 200, null, null, ctx);
        }

        public static GuardDecision deny(int status, String code, String message) {
            return new GuardDecision(false, status, code, message, null);
        }
    }

    private final AiProperties properties;
    private final AiServiceTokenManager tokenManager;
    private final AiAuditLogger auditLogger;

    private final RunAccess runAccess;

    public ToolGuard(RunAccess runAccess, AiProperties properties, AiServiceTokenManager tokenManager, AiAuditLogger auditLogger) {
        this.runAccess = runAccess;
        this.properties = properties;
        this.tokenManager = tokenManager;
        this.auditLogger = auditLogger;
    }

    /**
     * 校验静态发现凭据（仅用于 initialize / ping / tools/list 只读元数据发现，严禁用于 tools/call）。
     */
    public boolean verifyDiscovery(String discoveryToken) {
        if (!properties.isEnabled()) return false;
        String configured = properties.getDiscoveryToken();
        if (configured == null || configured.isBlank() || discoveryToken == null || discoveryToken.isBlank()) {
            return false;
        }
        // 严禁把服务签名主密钥当作发现令牌复用
        String serviceSecret = properties.getServiceSecret();
        if (serviceSecret != null && !serviceSecret.isBlank()
                && java.security.MessageDigest.isEqual(
                        configured.trim().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        serviceSecret.trim().getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
            return false;
        }
        return java.security.MessageDigest.isEqual(
                configured.trim().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                discoveryToken.trim().getBytes(java.nio.charset.StandardCharsets.UTF_8)
        );
    }

    public GuardDecision verifySession(String token, String requestId) {
        if (!properties.isEnabled()) {
            return GuardDecision.deny(403, "AI_DISABLED", "AI 助手功能已关闭");
        }
        if (requestId == null || requestId.isBlank()) {
            return GuardDecision.deny(401, "REQUEST_ID_MISSING", "缺少 X-AI-Request-Id 请求标识");
        }
        AiServiceTokenManager.VerificationResult res = tokenManager.verify(token, requestId, properties.getMcpAudience());
        if (!res.valid()) {
            auditLogger.record(requestId, "-", "mcp.auth", "-", "governance", "DENY", 0, res.errorCode());
            return GuardDecision.deny(401, res.errorCode(), "服务凭据无效或已过期");
        }
        AiServiceTokenManager.ServiceTokenClaims claims = res.claims();
        Set<String> scopes = new LinkedHashSet<>();
        if (claims.allowedTools() != null) {
            for (String t : claims.allowedTools()) {
                if (t != null && !t.isBlank()) scopes.add(t.trim());
            }
        }
        // 严禁把全局工具列表用作空授权的回退
        if (scopes.isEmpty()) {
            auditLogger.record(requestId, claims.sessionDigest(), "mcp.auth", "-", "governance", "DENY", 0, "EMPTY_TOOL_SCOPE");
            return GuardDecision.deny(403, "EMPTY_TOOL_SCOPE", "当前令牌未授予任何可用工具");
        }

        Long ownerId = parseOwnerId(claims.sessionDigest());
        if (ownerId == null || (ownerId <= 0 && !runAccess.isWorkspaceOwner(ownerId))) {
            auditLogger.record(requestId, claims.sessionDigest(), "mcp.auth", "-", "governance", "DENY", 0, "OWNER_MISSING");
            return GuardDecision.deny(401, "OWNER_MISSING", "服务凭据缺少有效业务主体");
        }
        ToolRegistry.ToolCallContext ctx = new ToolRegistry.ToolCallContext(
                claims.requestId(),
                ownerId,
                claims.sessionDigest(),
                claims.scopeKind(),
                claims.scopeRef(),
                scopes,
                properties.isEnabled()
        );
        return GuardDecision.allow(ctx);
    }

    public Set<String> discoveryScope(ToolRegistry registry) {
        return runAccess.discoveryScope(registry);
    }

    boolean visible(ToolRegistry.ToolCallContext ctx, ToolRegistry.ToolDefinition def) {
        return ctx.allowedTools().contains(def.name()) && runAccess.permits(ctx, def);
    }

    public GuardDecision authorizeCall(ToolRegistry.ToolCallContext ctx, ToolRegistry.ToolDefinition def) {
        if (ctx == null || ctx.allowedTools().isEmpty()) {
            return GuardDecision.deny(403, "EMPTY_TOOL_SCOPE", "当前运行未授予任何工具权限");
        }
        if (!visible(ctx, def)) {
            auditLogger.record(ctx.requestId(), ctx.sessionDigest(), "mcp.call", def.name(), ctx.scopeRef(), "DENY", 0, "TOOL_FORBIDDEN");
            return GuardDecision.deny(403, "TOOL_FORBIDDEN", "当前会话无权调用工具: " + def.name());
        }
        return GuardDecision.allow(ctx);
    }

    private static Long parseOwnerId(String sessionDigest) {
        if (sessionDigest != null && sessionDigest.startsWith("user:")) {
            try {
                return Long.parseLong(sessionDigest.substring(5).trim());
            } catch (NumberFormatException ignored) {}
        }
        return null;
    }
}
