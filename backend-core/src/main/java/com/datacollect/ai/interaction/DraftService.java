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

    private static final Map<String, Object> SPIDER_FLOW = Map.of(
            "name", "flow", "type", "object", "required", true,
            "label", "流程 {nodes,edges}。节点字段 id、type、params，边字段 source、target。CRAWL 的 params 必须有 url。",
            "example", Map.of("nodes", List.of(Map.of("id", "fetch", "type", "CRAWL", "params", Map.of(
                    "url", "https://example.org/", "extractors", List.of(Map.of(
                            "name", "title", "mode", "TABLE", "expr", "table | 1 | text", "multiple", true))))),
                    "edges", List.of()));

    private static final Map<String, List<Map<String, Object>>> SCHEMAS = Map.of(
            "spider.flow", List.of(
                    Map.of("name", "name", "type", "string", "required", true, "label", "采集任务名称"),
                    Map.of("name", "description", "type", "string", "required", false, "label", "说明"),
                    SPIDER_FLOW),
            "spider.debug", List.of(SPIDER_FLOW),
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
            "spider_create", "spider.flow",
            "spider_update", "spider.flow",
            "spider_debug", "spider.debug",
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

    public static String normalizeToolKey(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (trimmed.regionMatches(true, 0, "omni_platform_", 0, "omni_platform_".length())) {
            return trimmed.substring("omni_platform_".length());
        }
        return trimmed;
    }

    public Map<String, Object> describe(String domain) {
        String key = normalizeToolKey(domain).toLowerCase(Locale.ROOT);
        String mapped = TOOL_TO_SCHEMA.getOrDefault(key, key);
        List<Map<String, Object>> fields = SCHEMAS.get(mapped);
        if (fields == null) {
            return Map.of("domain", key, "supportedDomains", SCHEMAS.keySet(), "fields", List.of());
        }
        if (key.equals("spider_create")) {
            fields = List.of(fields.get(0), fields.get(1),
                    new LinkedHashMap<>(SPIDER_FLOW),
                    Map.of("name", "debugRef", "type", "string", "required", false,
                            "label", "填 spider_debug 草稿的 payloadRef，和 flow 二选一，复用调试配置"),
                    Map.of("name", "postgresOutput", "type", "object", "required", false,
                            "label", "仅单 CRAWL 适用。按 extractors 自动建 PostgreSQL 新表，已有表拒绝覆盖。字段名和表名用小写英文数字下划线。",
                            "example", Map.of("datasourceId", 1, "tableName", "ods_example")));
            fields.get(2).put("required", false);
        }
        return Map.of("domain", key, "fields", fields);
    }

    public Map<String, Object> prepare(Long ownerId, String domain, Map<String, Object> payload) {
        evictExpired();
        String key = normalizeToolKey(domain).toLowerCase(Locale.ROOT);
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
        String key = normalizeToolKey(tool);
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
            if (schemaKey.startsWith("spider.")) {
                if (schemaKey.equals("spider.debug") && !candidate.containsKey("flow") && candidate.containsKey("nodes")) {
                    candidate = Map.of("flow", candidate);
                }
                safePayload = new LinkedHashMap<>(candidate);
                if (safePayload.containsKey("debugRef")) {
                    if (!key.equalsIgnoreCase("spider_create") || safePayload.containsKey("flow")) {
                        throw new BusinessException(400, "仅 spider_create 可用 debugRef 代替 flow，两者不能同时提供");
                    }
                    String ref = String.valueOf(safePayload.remove("debugRef"));
                    safePayload.put("flow", resolvePayload(ownerId, ref, "spider_debug").get("flow"));
                }
                validateSpiderFlow(safePayload.get("flow"));
                if (safePayload.containsKey("postgresOutput")) {
                    if (!key.equalsIgnoreCase("spider_create")) {
                        throw new BusinessException(400, "postgresOutput 仅用于 spider_create");
                    }
                    safePayload.put("flow", SpiderTableOutput.append(safePayload.get("flow"), safePayload.remove("postgresOutput")));
                }
                candidate = safePayload;
            }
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

    private static void validateSpiderFlow(Object value) {
        if (!(value instanceof Map<?, ?> flow) || !(flow.get("nodes") instanceof List<?> nodes)
                || nodes.isEmpty() || !(flow.get("edges") instanceof List<?> edges)) {
            throw new BusinessException(400, "采集 flow 需要非空 nodes 和 edges 数组");
        }
        Set<Object> ids = new HashSet<>();
        for (Object node : nodes) {
            if (!(node instanceof Map<?, ?> n) || n.get("id") == null || n.get("id").toString().isBlank()
                    || !ids.add(n.get("id")) || !(n.get("type") instanceof String type) || type.isBlank()) {
                throw new BusinessException(400, "采集节点需要唯一 id 和 type");
            }
            if ("CRAWL".equalsIgnoreCase(type) && (!(n.get("params") instanceof Map<?, ?> params)
                    || !(params.get("url") instanceof String url) || url.isBlank())) {
                throw new BusinessException(400, "CRAWL 节点缺少 params.url");
            }
        }
        for (Object edge : edges) {
            if (!(edge instanceof Map<?, ?> e) || !ids.contains(e.get("source")) || !ids.contains(e.get("target"))) {
                throw new BusinessException(400, "采集连线必须引用现有节点");
            }
        }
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
        String normalizedExpected = normalizeToolKey(expectedTool);
        String normalizedActual = normalizeToolKey(rec.domain());
        if (!normalizedExpected.isBlank()
                && !normalizedActual.isBlank()
                && !normalizedActual.equalsIgnoreCase(normalizedExpected)) {
            String expectedSchema = TOOL_TO_SCHEMA.get(normalizedExpected.toLowerCase(Locale.ROOT));
            if (expectedSchema == null || !expectedSchema.equalsIgnoreCase(normalizedActual)) {
                throw new BusinessException(400, "草稿引用类型不匹配: 期望 " + normalizedExpected + "，实际 " + normalizedActual);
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
