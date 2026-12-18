package com.datacollect.ai;

import com.datacollect.common.Result;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * S3 授权产品检索接口（浏览器同源只读）及内部运维策略管理接口（仅 X-Internal-Token 可访问）。
 */
@RestController
public class AiCatalogController {

    private final AiProperties properties;
    private final AiSessionService sessionService;
    private final AiCatalogPolicyService policyService;
    private final AiCatalogService catalogService;
    private final String internalToken;

    public AiCatalogController(
            AiProperties properties,
            AiSessionService sessionService,
            AiCatalogPolicyService policyService,
            AiCatalogService catalogService,
            @Value("${dc.internal.token:dc-internal-secret-2026}") String internalToken
    ) {
        this.properties = properties;
        this.sessionService = sessionService;
        this.policyService = policyService;
        this.catalogService = catalogService;
        this.internalToken = internalToken;
    }

    @GetMapping("/api/ai/catalog/products")
    public ResponseEntity<Result<Map<String, Object>>> searchAuthorizedProducts(
            @RequestHeader(value = "X-AI-Session", required = false) String sessionToken,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) List<String> tags,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        if (!properties.isEnabled() || !properties.isCatalogEnabled()) {
            return ResponseEntity.status(403).body(Result.fail(403, "找数与问数 AI 能力已关闭"));
        }
        if (sessionService.getValidSession(sessionToken) == null) {
            return ResponseEntity.status(401).body(Result.fail(401, "会话不存在或已过期"));
        }
        return ResponseEntity.ok(Result.ok(catalogService.searchProducts(keyword, tags, page, size)));
    }

    @PostMapping("/internal/ai/catalog/policies")
    public ResponseEntity<Result<Map<String, Object>>> grantPolicy(
            @RequestHeader(value = "X-Internal-Token", required = false) String token,
            @RequestBody AiCatalogPolicyService.ProductAiPolicy policy
    ) {
        if (token == null || !token.equals(internalToken)) {
            return ResponseEntity.status(401).body(Result.fail(401, "无效的内部运维令牌"));
        }
        policyService.grantProduct(policy);
        return ResponseEntity.ok(Result.ok(Map.of("granted", true, "productId", policy.productId())));
    }

    @DeleteMapping("/internal/ai/catalog/policies/{productId}")
    public ResponseEntity<Result<Map<String, Object>>> revokePolicy(
            @RequestHeader(value = "X-Internal-Token", required = false) String token,
            @PathVariable long productId
    ) {
        if (token == null || !token.equals(internalToken)) {
            return ResponseEntity.status(401).body(Result.fail(401, "无效的内部运维令牌"));
        }
        boolean removed = policyService.revokeProduct(productId);
        return ResponseEntity.ok(Result.ok(Map.of("revoked", removed, "productId", productId)));
    }
}
