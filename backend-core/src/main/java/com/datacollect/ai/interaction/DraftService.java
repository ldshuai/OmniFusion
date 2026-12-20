package com.datacollect.ai.interaction;

import com.datacollect.common.BusinessException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 业务草稿描述与暂存服务（P05: M204 draft_describe / M205 draft_prepare）。
 * 暂存不发起真实业务保存或运行。
 */
@Service
public class DraftService {

    public record DraftRecord(
            String draftRef,
            Long ownerId,
            String domain,
            Map<String, Object> payload,
            Instant updatedAt
    ) {}

    private static final Map<String, List<Map<String, Object>>> SCHEMAS = Map.of(
            "etl.pipeline", List.of(
                    Map.of("name", "name", "type", "string", "required", true, "label", "流程名称"),
                    Map.of("name", "nodes", "type", "array", "required", true, "label", "画布节点"),
                    Map.of("name", "edges", "type", "array", "required", true, "label", "连线关系"),
                    Map.of("name", "engineMode", "type", "string", "required", false, "label", "执行引擎(AUTO/LOCAL/FLINK)")
            ),
            "quality.rule", List.of(
                    Map.of("name", "name", "type", "string", "required", true, "label", "规则名称"),
                    Map.of("name", "ruleType", "type", "string", "required", true, "label", "规则类型"),
                    Map.of("name", "expression", "type", "string", "required", true, "label", "检查表达式")
            ),
            "form.template", List.of(
                    Map.of("name", "name", "type", "string", "required", true, "label", "模板名称"),
                    Map.of("name", "fields", "type", "array", "required", true, "label", "字段清单")
            ),
            "datasource", List.of(
                    Map.of("name", "name", "type", "string", "required", true, "label", "数据源名称"),
                    Map.of("name", "dsType", "type", "string", "required", true, "label", "数据源类型"),
                    Map.of("name", "host", "type", "string", "required", true, "label", "主机地址")
            )
    );

    private static final long DRAFT_TTL_SECONDS = 1800L;
    private static final int MAX_DRAFTS = 1000;

    private static final Map<String, String> TOOL_TO_SCHEMA = Map.of(
            "etl_create_pipeline", "etl.pipeline",
            "etl_update_pipeline", "etl.pipeline",
            "quality_create_rule", "quality.rule",
            "form_create_template", "form.template",
            "datasource_create", "datasource",
            "datasource_update", "datasource",
            "datasource_test_adhoc", "datasource"
    );

    private final Map<String, DraftRecord> drafts = new ConcurrentHashMap<>();

    private void evictExpired() {
        Instant cutoff = Instant.now().minusSeconds(DRAFT_TTL_SECONDS);
        drafts.entrySet().removeIf(e -> e.getValue().updatedAt().isBefore(cutoff));
        if (drafts.size() > MAX_DRAFTS) {
            drafts.entrySet().stream()
                    .sorted(Comparator.comparing(e -> e.getValue().updatedAt()))
                    .limit(drafts.size() - MAX_DRAFTS)
                    .map(Map.Entry::getKey)
                    .toList()
                    .forEach(drafts::remove);
        }
    }

    public Map<String, Object> describe(String domain) {
        String key = domain == null ? "" : domain.trim().toLowerCase(Locale.ROOT);
        String mapped = TOOL_TO_SCHEMA.getOrDefault(key, key);
        List<Map<String, Object>> fields = SCHEMAS.get(mapped);
        if (fields == null) {
            return Map.of("domain", key, "supportedDomains", SCHEMAS.keySet(), "fields", List.of());
        }
        return Map.of("domain", key, "fields", fields);
    }

    public Map<String, Object> prepare(Long ownerId, String domain, Map<String, Object> payload) {
        evictExpired();
        String key = domain == null ? "" : domain.trim().toLowerCase(Locale.ROOT);
        String schemaKey = TOOL_TO_SCHEMA.getOrDefault(key, key);
        List<Map<String, Object>> fields = SCHEMAS.getOrDefault(schemaKey, List.of());
        Map<String, Object> safePayload = payload == null ? Map.of() : new LinkedHashMap<>(payload);
        validateAgainstSchema(fields, safePayload);
        String draftRef = "draft:" + UUID.randomUUID().toString().substring(0, 8);
        drafts.put(draftRef, new DraftRecord(draftRef, ownerId, key, safePayload, Instant.now()));
        return Map.of("draftRef", draftRef, "domain", key, "persisted", false, "summary", safePayload.keySet());
    }

    public Map<String, Object> preparePayload(Long ownerId, String tool, Map<String, Object> values, String targetRef) {
        evictExpired();
        String key = tool == null ? "" : tool.trim();
        if (key.isBlank()) {
            throw new BusinessException(400, "缺少必填参数: tool");
        }
        if (values == null || values.isEmpty()) {
            throw new BusinessException(400, "草稿参数 values 不能为空");
        }
        Map<String, Object> safePayload = new LinkedHashMap<>(values);
        String schemaKey = TOOL_TO_SCHEMA.get(key.toLowerCase(Locale.ROOT));
        if (schemaKey != null && SCHEMAS.containsKey(schemaKey)) {
            @SuppressWarnings("unchecked")
            Map<String, Object> candidate = safePayload.get("body") instanceof Map<?, ?> bm
                    ? (Map<String, Object>) bm : safePayload;
            validateAgainstSchema(SCHEMAS.get(schemaKey), candidate);
        }
        String payloadRef = "draft:" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        drafts.put(payloadRef, new DraftRecord(payloadRef, ownerId, key, safePayload, Instant.now()));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("payloadRef", payloadRef);
        out.put("draftRef", payloadRef);
        out.put("tool", key);
        if (targetRef != null && !targetRef.isBlank()) {
            out.put("targetRef", targetRef);
        }
        out.put("persisted", false);
        out.put("summary", new ArrayList<>(safePayload.keySet()));
        return out;
    }

    private static void validateAgainstSchema(List<Map<String, Object>> fields, Map<String, Object> payload) {
        List<String> missing = new ArrayList<>();
        for (Map<String, Object> f : fields) {
            String fname = String.valueOf(f.get("name"));
            Object val = payload.get(fname);
            if (Boolean.TRUE.equals(f.get("required"))) {
                if (val == null || (val instanceof String s && s.isBlank())) {
                    missing.add(fname);
                    continue;
                }
            }
            if (val != null) {
                String type = String.valueOf(f.get("type"));
                boolean ok = switch (type) {
                    case "string" -> val instanceof String;
                    case "array" -> val instanceof List<?>;
                    case "object" -> val instanceof Map<?, ?>;
                    case "boolean" -> val instanceof Boolean;
                    case "integer", "number" -> val instanceof Number;
                    default -> true;
                };
                if (!ok) {
                    throw new BusinessException(400, "草稿字段类型错误: " + fname + " 期望 " + type);
                }
            }
        }
        if (!missing.isEmpty()) {
            throw new BusinessException(400, "草稿缺少必填字段: " + String.join(", ", missing));
        }
    }

    public Map<String, Object> resolvePayload(Long ownerId, String payloadRef) {
        return resolvePayload(ownerId, payloadRef, null);
    }

    public Map<String, Object> resolvePayload(Long ownerId, String payloadRef, String expectedTool) {
        evictExpired();
        if (payloadRef == null || payloadRef.isBlank()) {
            throw new BusinessException(400, "缺少必填参数: payloadRef");
        }
        DraftRecord rec = drafts.get(payloadRef.trim());
        if (rec == null) {
            throw new BusinessException(404, "草稿引用不存在或已过期: " + payloadRef);
        }
        if (ownerId != null && rec.ownerId() != null && !Objects.equals(rec.ownerId(), ownerId)) {
            throw new BusinessException(403, "无权访问该草稿引用: " + payloadRef);
        }
        if (expectedTool != null && !expectedTool.isBlank()
                && rec.domain() != null && !rec.domain().isBlank()
                && !rec.domain().equalsIgnoreCase(expectedTool.trim())) {
            String expectedSchema = TOOL_TO_SCHEMA.get(expectedTool.trim().toLowerCase(Locale.ROOT));
            if (expectedSchema == null || !expectedSchema.equalsIgnoreCase(rec.domain())) {
                throw new BusinessException(400, "草稿引用类型不匹配: 期望 " + expectedTool + "，实际 " + rec.domain());
            }
        }
        return rec.payload();
    }

    public Map<String, Object> resolveOptionalPayload(Long ownerId, Object rawRef) {
        return resolveOptionalPayload(ownerId, rawRef, null);
    }

    public Map<String, Object> resolveOptionalPayload(Long ownerId, Object rawRef, String expectedTool) {
        if (rawRef == null || String.valueOf(rawRef).isBlank()) {
            return Map.of();
        }
        return resolvePayload(ownerId, String.valueOf(rawRef), expectedTool);
    }

    public Optional<DraftRecord> get(Long ownerId, String draftRef) {
        evictExpired();
        DraftRecord rec = drafts.get(draftRef);
        if (rec == null || !Objects.equals(rec.ownerId(), ownerId)) return Optional.empty();
        return Optional.of(rec);
    }
}
