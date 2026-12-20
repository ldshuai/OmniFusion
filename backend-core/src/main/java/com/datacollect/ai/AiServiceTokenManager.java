package com.datacollect.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

/**
 * 短期服务凭据签发与校验器（HMAC-SHA256）。
 * 凭据绑定 requestId、允许工具清单、作用域与过期时间，供内部工具调用独立验签，
 * 不依赖 Spring Security 共享工作区匿名 ADMIN 身份。
 */
@Component
public class AiServiceTokenManager {

    private static final String HMAC_ALG = "HmacSHA256";
    private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder URL_DECODER = Base64.getUrlDecoder();

    public record ServiceTokenClaims(
            String requestId,
            String sessionDigest,
            String scopeKind,
            String scopeRef,
            List<String> allowedTools,
            long expEpochSeconds,
            String nonce,
            String audience
    ) {}

    public record VerificationResult(boolean valid, String errorCode, ServiceTokenClaims claims) {
        public static VerificationResult ok(ServiceTokenClaims claims) {
            return new VerificationResult(true, null, claims);
        }

        public static VerificationResult fail(String errorCode) {
            return new VerificationResult(false, errorCode, null);
        }
    }

    private final AiProperties properties;
    private final ObjectMapper objectMapper;
    private final byte[] signingKey;
    private final Clock clock;

    @Autowired
    public AiServiceTokenManager(AiProperties properties, ObjectMapper objectMapper) {
        this(properties, objectMapper, Clock.systemUTC());
    }

    AiServiceTokenManager(AiProperties properties, ObjectMapper objectMapper, Clock clock) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.clock = clock;
        String configured = properties.getServiceSecret();
        if (configured != null && !configured.isBlank()) {
            this.signingKey = configured.trim().getBytes(StandardCharsets.UTF_8);
        } else {
            byte[] ephemeral = new byte[32];
            new SecureRandom().nextBytes(ephemeral);
            this.signingKey = ephemeral;
        }
    }

    public String issueToken(
            String requestId,
            String sessionDigest,
            String scopeKind,
            String scopeRef,
            List<String> allowedTools
    ) {
        return issueTokenWithTtl(requestId, sessionDigest, scopeKind, scopeRef, allowedTools, properties.getTokenTtlSeconds());
    }

    public String issueTokenWithTtl(
            String requestId,
            String sessionDigest,
            String scopeKind,
            String scopeRef,
            List<String> allowedTools,
            long ttlSeconds
    ) {
        return issueTokenWithTtl(requestId, sessionDigest, scopeKind, scopeRef, allowedTools, ttlSeconds, properties.getMcpAudience());
    }

    public String issueTokenWithTtl(
            String requestId,
            String sessionDigest,
            String scopeKind,
            String scopeRef,
            List<String> allowedTools,
            long ttlSeconds,
            String audience
    ) {
        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException("requestId must not be blank");
        }
        long exp = clock.instant().getEpochSecond() + ttlSeconds;
        ServiceTokenClaims claims = new ServiceTokenClaims(
                requestId.trim(),
                sessionDigest == null ? "" : sessionDigest.trim(),
                scopeKind == null ? "" : scopeKind.trim(),
                scopeRef == null ? "" : scopeRef.trim(),
                allowedTools == null ? List.of() : List.copyOf(allowedTools),
                exp,
                UUID.randomUUID().toString().replace("-", ""),
                audience == null || audience.isBlank() ? properties.getMcpAudience() : audience.trim()
        );
        try {
            String payloadB64 = URL_ENCODER.encodeToString(objectMapper.writeValueAsBytes(claims));
            String sigB64 = URL_ENCODER.encodeToString(sign(payloadB64));
            return payloadB64 + "." + sigB64;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to issue AI service token", e);
        }
    }

    public VerificationResult verify(String token, String expectedRequestId) {
        return verify(token, expectedRequestId, null);
    }

    public VerificationResult verify(String token, String expectedRequestId, String expectedAudience) {
        if (token == null || token.isBlank()) {
            return VerificationResult.fail("TOKEN_MISSING");
        }
        String[] parts = token.trim().split("\\.");
        if (parts.length != 2 || parts[0].isBlank() || parts[1].isBlank()) {
            return VerificationResult.fail("TOKEN_MALFORMED");
        }
        byte[] expectedSig = sign(parts[0]);
        byte[] actualSig;
        try {
            actualSig = URL_DECODER.decode(parts[1]);
        } catch (IllegalArgumentException e) {
            return VerificationResult.fail("TOKEN_MALFORMED");
        }
        if (!MessageDigest.isEqual(expectedSig, actualSig)) {
            return VerificationResult.fail("TOKEN_INVALID_SIGNATURE");
        }

        ServiceTokenClaims claims;
        try {
            byte[] payloadBytes = URL_DECODER.decode(parts[0]);
            claims = objectMapper.readValue(payloadBytes, ServiceTokenClaims.class);
        } catch (Exception e) {
            return VerificationResult.fail("TOKEN_MALFORMED");
        }

        long now = clock.instant().getEpochSecond();
        if (claims.expEpochSeconds() <= now) {
            return VerificationResult.fail("TOKEN_EXPIRED");
        }
        if (expectedRequestId == null || expectedRequestId.isBlank()
                || !expectedRequestId.trim().equals(claims.requestId())) {
            return VerificationResult.fail("TOKEN_SCOPE_MISMATCH");
        }
        if (expectedAudience != null && !expectedAudience.isBlank()
                && !expectedAudience.trim().equals(claims.audience())) {
            return VerificationResult.fail("TOKEN_AUDIENCE_MISMATCH");
        }
        return VerificationResult.ok(claims);
    }

    private byte[] sign(String payloadB64) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(signingKey, HMAC_ALG));
            return mac.doFinal(payloadB64.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC signing failed", e);
        }
    }
}
