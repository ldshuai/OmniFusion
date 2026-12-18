package com.datacollect.ai;

import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * 独立于共享工作区匿名 ADMIN 的工具与对象授权服务（默认拒绝）。
 */
@Component
public class AiToolAuthorizationService {

    private static final Set<String> EXPLICITLY_FORBIDDEN_TOOLS = Set.of(
            "task.rerun", "pipeline.run", "pipeline.save", "pipeline.delete",
            "etl.preview", "etl.save", "etl.run",
            "ontology.action", "shell.exec", "sql.exec", "http.fetch",
            "quality.apply", "quality.save", "quality.fix", "quality.recheck", "quality.runPlan"
    );

    private static final Set<String> ALLOWED_CONTEXT_KINDS = Set.of(
            "", "global", "etl", "etl.catalog", "ops", "task_instance",
            "quality_report", "quality_profile", "catalog", "data_product"
    );

    public record AuthzDecision(boolean allowed, int httpStatus, String errorCode, String safeMessage) {
        public static AuthzDecision allow() {
            return new AuthzDecision(true, 200, null, null);
        }

        public static AuthzDecision deny(int httpStatus, String errorCode, String safeMessage) {
            return new AuthzDecision(false, httpStatus, errorCode, safeMessage);
        }
    }

    private final AiProperties properties;

    public AiToolAuthorizationService(AiProperties properties) {
        this.properties = properties;
    }

    public AuthzDecision authorize(
            AiServiceTokenManager.ServiceTokenClaims claims,
            String toolName,
            String contextKind,
            String contextRef
    ) {
        if (!properties.isEnabled()) {
            return AuthzDecision.deny(403, "AI_DISABLED", "AI 助手功能已关闭");
        }
        if (claims == null) {
            return AuthzDecision.deny(401, "TOKEN_MISSING", "缺少有效的服务凭据");
        }
        if (toolName == null || toolName.isBlank()) {
            return AuthzDecision.deny(400, "TOOL_MISSING", "缺少工具名称");
        }
        String normalizedTool = toolName.trim();
        if (EXPLICITLY_FORBIDDEN_TOOLS.contains(normalizedTool)) {
            return AuthzDecision.deny(403, "TOOL_FORBIDDEN", "该工具属于受限写操作或重跑操作，禁止调用");
        }
        if (normalizedTool.startsWith("ops.") && !properties.isOpsEnabled()) {
            return AuthzDecision.deny(403, "OPS_DISABLED", "运维诊断能力已关闭");
        }
        if (normalizedTool.startsWith("quality.") && !properties.isQualityEnabled()) {
            return AuthzDecision.deny(403, "QUALITY_DISABLED", "质量治理 AI 能力已关闭");
        }
        if (normalizedTool.startsWith("catalog.") && !properties.isCatalogEnabled()) {
            return AuthzDecision.deny(403, "CATALOG_DISABLED", "找数与问数 AI 能力已关闭");
        }
        if ("etl.propose".equals(normalizedTool) && !properties.isEtlDraftEnabled()) {
            return AuthzDecision.deny(403, "ETL_DRAFT_DISABLED", "离线 ETL 草稿 AI 能力已关闭");
        }
        if (!properties.allowedToolSet().contains(normalizedTool)) {
            return AuthzDecision.deny(403, "TOOL_NOT_CONFIGURED", "未配置授权的业务工具");
        }
        if (claims.allowedTools() == null || !claims.allowedTools().contains(normalizedTool)) {
            return AuthzDecision.deny(403, "TOOL_OUT_OF_SCOPE", "当前请求凭据未授权调用该工具");
        }

        String reqKind = contextKind == null ? "" : contextKind.trim();
        String reqRef = contextRef == null ? "" : contextRef.trim();
        if (!ALLOWED_CONTEXT_KINDS.contains(reqKind)) {
            return AuthzDecision.deny(403, "OBJECT_KIND_UNAUTHORIZED", "未授权的对象类型");
        }

        String tokenKind = claims.scopeKind() == null ? "" : claims.scopeKind().trim();
        String tokenRef = claims.scopeRef() == null ? "" : claims.scopeRef().trim();
        if (!tokenKind.isEmpty() && !reqKind.isEmpty() && !tokenKind.equals(reqKind)) {
            return AuthzDecision.deny(403, "OBJECT_SCOPE_MISMATCH", "对象类型与请求作用域不匹配");
        }
        if (!reqRef.isEmpty()) {
            if (tokenRef.isEmpty() || !tokenRef.equals(reqRef)) {
                return AuthzDecision.deny(403, "OBJECT_REF_UNAUTHORIZED", "无权访问指定的对象引用");
            }
        }
        return AuthzDecision.allow();
    }
}
