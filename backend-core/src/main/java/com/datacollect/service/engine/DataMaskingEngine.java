package com.datacollect.service.engine;

import com.datacollect.common.CryptoService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * 全链路动态字段脱敏引擎（统一服务于 Open-API、门户预览、异步导出与定时推送）
 */
@Component
public class DataMaskingEngine {
    private final CryptoService cryptoService;
    private final ObjectMapper objectMapper;

    public DataMaskingEngine(CryptoService cryptoService, ObjectMapper objectMapper) {
        this.cryptoService = cryptoService;
        this.objectMapper = objectMapper;
    }

    public record MaskRule(String field, String strategy, String replacement) {}

    public List<MaskRule> parseRules(Object maskingJson) {
        if (maskingJson == null) return List.of();
        try {
            List<Map<String, Object>> raw = objectMapper.readValue(maskingJson.toString(), new TypeReference<>() {});
            List<MaskRule> out = new ArrayList<>();
            for (Map<String, Object> m : raw) {
                String field = m.get("field") != null ? m.get("field").toString().trim() : "";
                String strategy = m.get("strategy") != null ? m.get("strategy").toString().trim().toUpperCase(Locale.ROOT) : "NONE";
                String replacement = m.get("replacement") != null ? m.get("replacement").toString() : "***";
                if (!field.isBlank() && !"NONE".equals(strategy)) {
                    out.add(new MaskRule(field, strategy, replacement));
                }
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * 合并资产字段默认脱敏策略与 API 显式策略（API 显式配置优先级更高）
     */
    public Map<String, MaskRule> mergeRules(Map<String, String> resourceDefaults, List<MaskRule> apiRules) {
        Map<String, MaskRule> merged = new LinkedHashMap<>();
        if (resourceDefaults != null) {
            for (Map.Entry<String, String> e : resourceDefaults.entrySet()) {
                if (e.getKey() != null && e.getValue() != null && !"NONE".equalsIgnoreCase(e.getValue())) {
                    merged.put(e.getKey().toLowerCase(Locale.ROOT),
                            new MaskRule(e.getKey(), e.getValue().toUpperCase(Locale.ROOT), "***"));
                }
            }
        }
        if (apiRules != null) {
            for (MaskRule r : apiRules) {
                if ("NONE".equalsIgnoreCase(r.strategy())) {
                    merged.remove(r.field().toLowerCase(Locale.ROOT));
                } else {
                    merged.put(r.field().toLowerCase(Locale.ROOT), r);
                }
            }
        }
        return merged;
    }

    public List<Map<String, Object>> maskRecords(List<Map<String, Object>> records, Map<String, MaskRule> rulesByLowerField) {
        if (records == null || records.isEmpty() || rulesByLowerField == null || rulesByLowerField.isEmpty()) {
            return records;
        }
        List<Map<String, Object>> masked = new ArrayList<>(records.size());
        for (Map<String, Object> row : records) {
            Map<String, Object> copy = new LinkedHashMap<>(row.size());
            for (Map.Entry<String, Object> e : row.entrySet()) {
                MaskRule rule = rulesByLowerField.get(e.getKey().toLowerCase(Locale.ROOT));
                if (rule != null) {
                    copy.put(e.getKey(), applyMask(e.getValue(), rule.strategy(), rule.replacement()));
                } else {
                    copy.put(e.getKey(), e.getValue());
                }
            }
            masked.add(copy);
        }
        return masked;
    }

    public Object applyMask(Object value, String strategy, String replacement) {
        if (value == null) return null;
        String s = value.toString();
        if (s.isEmpty()) return s;
        String mode = strategy == null ? "NONE" : strategy.trim().toUpperCase(Locale.ROOT);
        return switch (mode) {
            case "NONE" -> value;
            case "NULLIFY" -> null;
            case "FIXED" -> (replacement == null || replacement.isEmpty()) ? "***" : replacement;
            case "PHONE", "ID_CARD", "EMAIL" -> cryptoService.mask(s, mode);
            case "NAME" -> maskName(s);
            case "BANK_CARD" -> maskBankCard(s);
            case "HASH_SHA256" -> sha256Hex(s);
            default -> cryptoService.mask(s, "DEFAULT");
        };
    }

    private String maskName(String s) {
        if (s.length() <= 1) return "*";
        if (s.length() == 2) return s.charAt(0) + "*";
        return s.charAt(0) + "*".repeat(s.length() - 2) + s.charAt(s.length() - 1);
    }

    private String maskBankCard(String s) {
        String clean = s.replaceAll("\\s+", "");
        if (clean.length() < 8) return "****";
        return clean.substring(0, 4) + "*".repeat(Math.max(4, clean.length() - 8)) + clean.substring(clean.length() - 4);
    }

    private String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return cryptoService.md5(input);
        }
    }
}
