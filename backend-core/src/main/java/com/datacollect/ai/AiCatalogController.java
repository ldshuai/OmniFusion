package com.datacollect.ai;

import com.datacollect.common.Result;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 授权产品内部运维策略管理接口（仅 X-Internal-Token 可访问）。
 */
@RestController
public class AiCatalogController {

    private final AiCatalogPolicyService policyService;
    private final String internalToken;

    public AiCatalogController(AiCatalogPolicyService policyService,
                               @Value("${dc.internal.token}") String internalToken) {
        this.policyService = policyService;
        this.internalToken = internalToken;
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
