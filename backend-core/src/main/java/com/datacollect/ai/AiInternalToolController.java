package com.datacollect.ai;

import com.datacollect.common.Result;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 内部受限 AI 工具入口（仅 DeerFlow Gateway 内网调用）。
 * 独立校验短期服务凭据、请求作用域、工具白名单和对象授权，不信任共享工作区匿名 ADMIN。
 */
@RestController
@RequestMapping("/internal/ai/tools")
public class AiInternalToolController {

    public record ToolContext(String kind, String ref) {}

    public record ToolInvokeRequest(
            String tool,
            Map<String, Object> params,
            ToolContext context
    ) {}

    private final AiServiceTokenManager tokenManager;
    private final AiToolAuthorizationService authzService;
    private final AiToolService toolService;
    private final AiEgressGuard egressGuard;
    private final AiAuditLogger auditLogger;

    public AiInternalToolController(
            AiServiceTokenManager tokenManager,
            AiToolAuthorizationService authzService,
            AiToolService toolService,
            AiEgressGuard egressGuard,
            AiAuditLogger auditLogger
    ) {
        this.tokenManager = tokenManager;
        this.authzService = authzService;
        this.toolService = toolService;
        this.egressGuard = egressGuard;
        this.auditLogger = auditLogger;
    }

    @PostMapping("/invoke")
    public ResponseEntity<Result<Map<String, Object>>> invoke(
            @RequestHeader(value = "X-AI-Service-Token", required = false) String serviceToken,
            @RequestHeader(value = "X-AI-Request-Id", required = false) String requestId,
            @RequestBody(required = false) ToolInvokeRequest body
    ) {
        long startNs = System.nanoTime();
        String toolName = body != null ? body.tool() : null;
        String ctxKind = (body != null && body.context() != null) ? body.context().kind() : "";
        String ctxRef = (body != null && body.context() != null) ? body.context().ref() : "";
        String resourceRef = (ctxRef != null && !ctxRef.isBlank()) ? ctxKind + ":" + ctxRef : (ctxKind != null && !ctxKind.isBlank() ? ctxKind : "global");

        AiServiceTokenManager.VerificationResult verification = tokenManager.verify(serviceToken, requestId);
        if (!verification.valid()) {
            auditLogger.record(requestId, "-", "tool.invoke", toolName, resourceRef, "DENY", elapsedMs(startNs), verification.errorCode());
            return ResponseEntity.status(401)
                    .body(Result.fail(401, "未授权的工具调用凭据 (" + verification.errorCode() + ")"));
        }

        AiServiceTokenManager.ServiceTokenClaims claims = verification.claims();
        AiToolAuthorizationService.AuthzDecision decision = authzService.authorize(claims, toolName, ctxKind, ctxRef);
        if (!decision.allowed()) {
            auditLogger.record(claims.requestId(), claims.sessionDigest(), "tool.invoke", toolName, resourceRef, "DENY", elapsedMs(startNs), decision.errorCode());
            return ResponseEntity.status(decision.httpStatus())
                    .body(Result.fail(decision.httpStatus(), decision.safeMessage()));
        }

        try {
            Map<String, Object> data = toolService.executeTool(toolName.trim(), body.params());
            auditLogger.record(claims.requestId(), claims.sessionDigest(), "tool.invoke", toolName, resourceRef, "ALLOW", elapsedMs(startNs), "OK");
            return ResponseEntity.ok(Result.ok(data));
        } catch (IllegalStateException blocked) {
            auditLogger.record(claims.requestId(), claims.sessionDigest(), "tool.invoke", toolName, resourceRef, "DENY", elapsedMs(startNs), "OUTPUT_BLOCKED");
            return ResponseEntity.status(422)
                    .body(Result.fail(422, String.valueOf(egressGuard.sanitizeToolError("OUTPUT_BLOCKED").get("message"))));
        } catch (Exception e) {
            auditLogger.record(claims.requestId(), claims.sessionDigest(), "tool.invoke", toolName, resourceRef, "ALLOW", elapsedMs(startNs), "TOOL_EXEC_ERROR");
            return ResponseEntity.status(500)
                    .body(Result.fail(500, String.valueOf(egressGuard.sanitizeToolError("TOOL_EXEC_ERROR").get("message"))));
        }
    }

    private static long elapsedMs(long startNs) {
        return (System.nanoTime() - startNs) / 1_000_000L;
    }
}
