package com.datacollect.ai.conversation;

import com.datacollect.common.BusinessException;

import java.util.*;

/**
 * DeerFlow 结构化澄清（ask_clarification / human_input_request v1 & v2）
 * 与用户答复（human_input_response v1）的统一协议校验与转换工具。
 */
public final class HumanInputSupport {
    private static final int MAX_FIELDS = 16;
    private static final int MAX_OPTIONS = 24;
    private static final int MAX_VALUE_CHARS = 8000;
    private static final Set<String> VALID_FIELD_TYPES = Set.of(
            "text", "textarea", "number", "select", "multi_select", "checkbox", "date"
    );
    private static final Set<String> VALID_INPUT_MODES = Set.of(
            "free_text", "choice_with_other", "form"
    );

    private HumanInputSupport() {}

    /**
     * 校验前端传入的 humanInputResponse，并规范化为 DeerFlow human_input.py 要求的 snake_case 结构。
     * 若 raw 为 null，返回 null；若格式非法，抛出 400 BusinessException。
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> normalizeResponse(Object raw) {
        if (raw == null) return null;
        if (!(raw instanceof Map<?, ?> rawMap)) {
            throw new BusinessException(400, "humanInputResponse 必须为对象");
        }
        Map<String, Object> map = (Map<String, Object>) rawMap;

        Object verObj = map.get("version");
        if (!(verObj instanceof Number n) || n.intValue() != 1) {
            throw new BusinessException(400, "humanInputResponse.version 必须为 1");
        }
        String kind = str(map.get("kind"));
        if (!"human_input_response".equals(kind)) {
            throw new BusinessException(400, "humanInputResponse.kind 必须为 human_input_response");
        }
        String source = str(map.get("source"));
        if (source == null || source.length() > 64) {
            throw new BusinessException(400, "humanInputResponse.source 缺失或超长");
        }
        String requestId = firstNonBlank(map.get("request_id"), map.get("requestId"));
        if (requestId == null || requestId.length() > 200) {
            throw new BusinessException(400, "humanInputResponse.requestId 缺失或超长");
        }
        String responseKind = firstNonBlank(map.get("response_kind"), map.get("responseKind"));
        if (!"text".equals(responseKind) && !"option".equals(responseKind)) {
            throw new BusinessException(400, "humanInputResponse.responseKind 仅支持 text 或 option");
        }
        String value = str(map.get("value"));
        if (value == null || value.length() > MAX_VALUE_CHARS) {
            throw new BusinessException(400, "humanInputResponse.value 不能为空且不超过 8000 字符");
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("version", 1);
        out.put("kind", "human_input_response");
        out.put("source", source);
        out.put("request_id", requestId);
        out.put("response_kind", responseKind);
        if ("option".equals(responseKind)) {
            String optionId = firstNonBlank(map.get("option_id"), map.get("optionId"));
            if (optionId == null || optionId.length() > 128) {
                throw new BusinessException(400, "option 类型答复必须提供有效 optionId");
            }
            out.put("option_id", optionId);
        }
        out.put("value", value);
        return Collections.unmodifiableMap(out);
    }

    /**
     * 从 DeerFlow ToolMessage.artifact 提取结构化 human_input_request。
     * 未命中时返回 null。
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> extractRequest(Object artifactObj, Object toolCallIdObj) {
        if (!(artifactObj instanceof Map<?, ?> artifact)) return null;
        Object rawHi = artifact.get("human_input");
        if (!(rawHi instanceof Map<?, ?> hiMap)) return null;
        return normalizeRequest((Map<String, Object>) hiMap, str(toolCallIdObj));
    }

    /**
     * 规范化 DeerFlow human_input_request 载荷，供 SSE clarification.required 与快照恢复使用。
     */
    public static Map<String, Object> normalizeRequest(Map<String, Object> hi, String fallbackToolCallId) {
        if (hi == null) return null;
        if (!"human_input_request".equals(str(hi.get("kind")))) return null;

        String question = str(hi.get("question"));
        if (question == null) question = "";
        String requestId = firstNonBlank(hi.get("request_id"), hi.get("requestId"), fallbackToolCallId);
        if (requestId == null) requestId = "human_input_request";
        String source = firstNonBlank(hi.get("source"), "ask_clarification");
        String clarificationType = firstNonBlank(hi.get("clarification_type"), hi.get("clarificationType"), "missing_info");
        String toolCallId = firstNonBlank(hi.get("tool_call_id"), hi.get("toolCallId"), fallbackToolCallId);

        List<Map<String, Object>> fields = normalizeFields(hi.get("fields"));
        List<Map<String, Object>> options = normalizeOptions(hi.get("options"));

        String rawMode = firstNonBlank(hi.get("input_mode"), hi.get("inputMode"));
        String inputMode;
        if (rawMode != null && VALID_INPUT_MODES.contains(rawMode)) {
            inputMode = rawMode;
        } else if (!fields.isEmpty()) {
            inputMode = "form";
        } else if (!options.isEmpty()) {
            inputMode = "choice_with_other";
        } else {
            inputMode = "free_text";
        }
        // form 模式若无有效字段则降级，避免前端渲染空表单
        if ("form".equals(inputMode) && fields.isEmpty()) {
            inputMode = options.isEmpty() ? "free_text" : "choice_with_other";
        }

        int version = "form".equals(inputMode) ? 2 : 1;
        if (hi.get("version") instanceof Number vn && (vn.intValue() == 1 || vn.intValue() == 2)) {
            version = "form".equals(inputMode) ? 2 : vn.intValue();
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("version", version);
        out.put("kind", "human_input_request");
        out.put("source", source);
        out.put("requestId", requestId);
        out.put("clarificationType", clarificationType);
        out.put("question", question);
        out.put("inputMode", inputMode);
        if (toolCallId != null) out.put("toolCallId", toolCallId);
        String context = str(hi.get("context"));
        if (context != null) out.put("context", context);
        if ("form".equals(inputMode)) {
            out.put("fields", fields);
        } else if (!options.isEmpty()) {
            out.put("options", options);
        }
        return out;
    }

    private static List<Map<String, Object>> normalizeOptions(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        int idx = 1;
        for (Object item : list) {
            if (out.size() >= MAX_OPTIONS) break;
            if (item instanceof Map<?, ?> m) {
                String label = firstNonBlank(m.get("label"), m.get("value"));
                String value = firstNonBlank(m.get("value"), m.get("label"));
                if (label == null || value == null) continue;
                String id = firstNonBlank(m.get("id"), "option-" + idx);
                Map<String, Object> opt = new LinkedHashMap<>();
                opt.put("id", id);
                opt.put("label", label);
                opt.put("value", value);
                out.add(opt);
                idx++;
            } else if (item instanceof String s && !s.isBlank()) {
                String trimmed = s.trim();
                Map<String, Object> opt = new LinkedHashMap<>();
                opt.put("id", "option-" + idx);
                opt.put("label", trimmed);
                opt.put("value", trimmed);
                out.add(opt);
                idx++;
            }
        }
        return out;
    }

    private static List<Map<String, Object>> normalizeFields(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Object item : list) {
            if (out.size() >= MAX_FIELDS) break;
            if (!(item instanceof Map<?, ?> m)) continue;
            String name = str(m.get("name"));
            String label = firstNonBlank(m.get("label"), name);
            if (name == null || label == null || !seen.add(name)) continue;
            String rawType = str(m.get("type"));
            String type = rawType != null && VALID_FIELD_TYPES.contains(rawType) ? rawType : "text";
            List<Map<String, Object>> opts = normalizeOptions(m.get("options"));
            if (("select".equals(type) || "multi_select".equals(type)) && opts.isEmpty()) {
                type = "text";
            }
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("name", name);
            f.put("label", label);
            f.put("type", type);
            f.put("required", Boolean.TRUE.equals(m.get("required")));
            String placeholder = str(m.get("placeholder"));
            if (placeholder != null) f.put("placeholder", placeholder);
            String description = str(m.get("description"));
            if (description != null) f.put("description", description);
            if (m.get("default") != null) f.put("default", m.get("default"));
            if (!opts.isEmpty() && ("select".equals(type) || "multi_select".equals(type))) {
                f.put("options", opts);
            }
            out.add(f);
        }
        return out;
    }

    private static String firstNonBlank(Object... candidates) {
        for (Object c : candidates) {
            String s = str(c);
            if (s != null) return s;
        }
        return null;
    }

    private static String str(Object raw) {
        if (raw == null) return null;
        String s = String.valueOf(raw).trim();
        return s.isEmpty() ? null : s;
    }
}
