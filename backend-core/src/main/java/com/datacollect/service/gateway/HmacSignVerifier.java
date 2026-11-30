package com.datacollect.service.gateway;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * 纯本地 HMAC-SHA256 签名与防重放时间戳校验器（零外网依赖）
 */
public final class HmacSignVerifier {
    public static final long ALLOWED_SKEW_SECONDS = 300L;

    private HmacSignVerifier() {}

    public static boolean isTimestampValid(String timestampStr) {
        if (timestampStr == null || timestampStr.isBlank()) return false;
        try {
            long ts = Long.parseLong(timestampStr.trim());
            long now = Instant.now().getEpochSecond();
            return Math.abs(now - ts) <= ALLOWED_SKEW_SECONDS;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    public static String canonicalizeParams(Map<String, String> params) {
        if (params == null || params.isEmpty()) return "";
        TreeMap<String, String> sorted = new TreeMap<>(params);
        return sorted.entrySet().stream()
                .map(e -> e.getKey() + "=" + (e.getValue() == null ? "" : e.getValue()))
                .collect(Collectors.joining("&"));
    }

    public static String computeSignature(String appSecret, String httpMethod, String serviceCode,
                                          Map<String, String> params, String timestamp, String nonce) {
        String canonical = canonicalizeParams(params);
        String payload = (httpMethod == null ? "GET" : httpMethod.toUpperCase()) + "\n"
                + serviceCode + "\n"
                + canonical + "\n"
                + (timestamp == null ? "" : timestamp) + "\n"
                + (nonce == null ? "" : nonce);
        return hmacSha256Hex(appSecret, payload);
    }

    public static boolean verify(String appSecret, String httpMethod, String serviceCode,
                                 Map<String, String> params, String timestamp, String nonce, String providedSig) {
        if (appSecret == null || providedSig == null || providedSig.isBlank()) return false;
        String expected = computeSignature(appSecret, httpMethod, serviceCode, params, timestamp, nonce);
        return MessageDigest.isEqual(
                expected.toLowerCase().getBytes(StandardCharsets.UTF_8),
                providedSig.trim().toLowerCase().getBytes(StandardCharsets.UTF_8)
        );
    }

    public static String hmacSha256Hex(String secret, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] raw = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(raw.length * 2);
            for (byte b : raw) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 计算失败", e);
        }
    }
}
