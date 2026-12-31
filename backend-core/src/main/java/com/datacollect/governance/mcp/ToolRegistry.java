package com.datacollect.governance.mcp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 治理 MCP 工具注册表（P03）。
 * 从 classpath:mcp/mcp-tools.json 加载契约定义，严格执行 Schema 入参校验与白名单分发。
 */
@Component
public class ToolRegistry {
    private static final Logger log = LoggerFactory.getLogger(ToolRegistry.class);

    public record ToolDefinition(
            String id,
            String name,
            String description,
            Map<String, Object> inputSchema,
            Map<String, Object> outputSchema,
            Map<String, Object> meta
    ) {
        public String kind() {
            Object k = meta == null ? null : meta.get("kind");
            return k == null ? "read" : String.valueOf(k);
        }

        public int stage() {
            Object s = meta == null ? null : meta.get("stage");
            if (s instanceof Number n) return n.intValue();
            return 99;
        }

        public String permission() {
            Object p = meta == null ? null : meta.get("permission");
            return p == null ? "governance." + name : String.valueOf(p);
        }

        public Map<String, Object> toMcpDescriptor() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            m.put("description", description);
            m.put("inputSchema", inputSchema == null ? Map.of("type", "object") : inputSchema);
            return m;
        }
    }

    @FunctionalInterface
    public interface ToolHandler {
        Object handle(ToolCallContext ctx, Map<String, Object> args) throws Exception;
    }

    public record ToolCallContext(
            String requestId,
            Long ownerId,
            String sessionDigest,
            String scopeKind,
            String scopeRef,
            Set<String> allowedTools,
            boolean writeEnabled
    ) {}

    private final ObjectMapper objectMapper;
    private final Map<String, ToolDefinition> definitions = new LinkedHashMap<>();
    private final Map<String, ToolHandler> handlers = new ConcurrentHashMap<>();

    public ToolRegistry(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void loadCatalog() {
        ClassPathResource resource = new ClassPathResource("mcp/mcp-tools.json");
        if (!resource.exists()) {
            log.warn("classpath:mcp/mcp-tools.json not found; ToolRegistry starts empty");
            return;
        }
        try (InputStream in = resource.getInputStream()) {
            List<Map<String, Object>> items = objectMapper.readValue(in, new TypeReference<>() {});
            definitions.clear();
            for (Map<String, Object> item : items) {
                String name = String.valueOf(item.get("name"));
                @SuppressWarnings("unchecked")
                Map<String, Object> inputSchema = (Map<String, Object>) item.getOrDefault("inputSchema", Map.of("type", "object"));
                @SuppressWarnings("unchecked")
                Map<String, Object> outputSchema = (Map<String, Object>) item.getOrDefault("outputSchema", Map.of("type", "object"));
                @SuppressWarnings("unchecked")
                Map<String, Object> meta = (Map<String, Object>) item.getOrDefault("meta", Map.of());
                definitions.put(name, new ToolDefinition(
                        String.valueOf(item.getOrDefault("id", "")),
                        name,
                        String.valueOf(item.getOrDefault("description", "")),
                        inputSchema,
                        outputSchema,
                        meta
                ));
            }
            log.info("Loaded {} governance MCP tool definitions", definitions.size());
        } catch (Exception e) {
            throw new IllegalStateException("Failed to load mcp/mcp-tools.json", e);
        }
    }

    public void registerHandler(String toolName, ToolHandler handler) {
        if (!definitions.containsKey(toolName)) {
            log.warn("Registering handler for tool not in mcp-tools.json: {}", toolName);
        }
        handlers.put(toolName, handler);
    }

    public boolean hasHandler(String toolName) {
        return handlers.containsKey(toolName);
    }

    public Optional<ToolDefinition> findDefinition(String toolName) {
        return Optional.ofNullable(definitions.get(toolName));
    }

    public Optional<ToolHandler> findHandler(String toolName) {
        return Optional.ofNullable(handlers.get(toolName));
    }

    public Collection<ToolDefinition> allDefinitions() {
        return Collections.unmodifiableCollection(definitions.values());
    }

    /**
     * 仅返回已绑定处理器且位于当前授权范围的工具（空授权返回空集，严禁回退全局）。
     */
    public List<ToolDefinition> listAuthorizedTools(Set<String> allowedTools) {
        if (allowedTools == null || allowedTools.isEmpty()) {
            return List.of();
        }
        List<ToolDefinition> out = new ArrayList<>();
        for (ToolDefinition def : definitions.values()) {
            if (allowedTools.contains(def.name()) && handlers.containsKey(def.name())) {
                out.add(def);
            }
        }
        return out;
    }

    /**
     * 严格按 JSON Schema 校验必填项、类型、额外字段与数值区间，先于业务 Service 调用。
     */
    @SuppressWarnings("unchecked")
    public List<String> validateArguments(ToolDefinition def, Map<String, Object> args) {
        List<String> errors = new ArrayList<>();
        Map<String, Object> safeArgs = args == null ? Map.of() : args;
        Map<String, Object> schema = def.inputSchema() == null ? Map.of() : def.inputSchema();
        Map<String, Object> props = schema.get("properties") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Map.of();

        if (schema.get("required") instanceof List<?> reqList) {
            for (Object r : reqList) {
                String key = String.valueOf(r);
                if (!safeArgs.containsKey(key)) {
                    errors.add("缺少必填参数: " + key);
                }
            }
        }

        if ("sandbox_stage_inputs".equals(def.name()) && !safeArgs.containsKey("fileIds")
                && !safeArgs.containsKey("folderPaths") && !safeArgs.containsKey("datasourceIds"))
            errors.add("请选择文件、目录或数据源");
        boolean forbidExtra = Boolean.FALSE.equals(schema.get("additionalProperties"));
        if (forbidExtra) {
            for (String key : safeArgs.keySet()) {
                if (!props.containsKey(key)) {
                    errors.add("不允许的未知参数: " + key);
                }
            }
        }

        for (Map.Entry<String, Object> entry : safeArgs.entrySet()) {
            Object val = entry.getValue();
            if (val == null) {
                if (!(props.get(entry.getKey()) instanceof Map<?,?> spec
                        && spec.get("type") instanceof List<?> types && types.contains("null")))
                    errors.add("参数 " + entry.getKey() + " 不能为 null");
                continue;
            }
            Object rawSpec = props.get(entry.getKey());
            if (!(rawSpec instanceof Map<?, ?> spec)) continue;

            Object expectedType = spec.get("type");
            if (expectedType instanceof List<?> types && types.stream()
                    .noneMatch(t -> t instanceof String name && matchesType(val, name))) {
                errors.add("参数 " + entry.getKey() + " 类型应为 " + types);
                continue;
            }
            if (expectedType instanceof String t && !matchesType(val, t)) {
                errors.add("参数 " + entry.getKey() + " 类型应为 " + t);
                continue;
            }
            if (val instanceof String text && spec.get("minLength") instanceof Number limit
                    && text.codePointCount(0,text.length()) < limit.intValue()) errors.add(entry.getKey()+" 长度不足");
            if (val instanceof List<?> list) {
                if (spec.get("minItems") instanceof Number min && list.size()<min.intValue()) {
                    errors.add(entry.getKey()+" 不能为空");
                }
                if (spec.get("maxItems") instanceof Number max && list.size()>max.intValue()) {
                    errors.add(entry.getKey()+" 超出数组上限");
                    continue;
                }
                if (spec.get("items") instanceof Map<?,?> item && item.get("type") instanceof String type) {
                    for (Object elem:list) {
                        if (!matchesType(elem,type) ||
                            (elem instanceof Number n && item.get("minimum") instanceof Number min && n.doubleValue()<min.doubleValue()) ||
                            (elem instanceof String str && item.get("minLength") instanceof Number len && str.codePointCount(0,str.length())<len.intValue())) {
                            errors.add(entry.getKey()+" 数组元素不符合约束");
                            break;
                        }
                    }
                }
            }
            if (spec.get("enum") instanceof List<?> allowed && !allowed.isEmpty()) {
                boolean match = allowed.stream().anyMatch(a -> Objects.equals(String.valueOf(a), String.valueOf(val)));
                if (!match) {
                    errors.add("参数 " + entry.getKey() + " 取值不在枚举范围内");
                }
            }
            if (val instanceof Number num) {
                if (spec.get("minimum") instanceof Number min && num.doubleValue() < min.doubleValue()) {
                    errors.add("参数 " + entry.getKey() + " 不能小于 " + min);
                }
                if (spec.get("maximum") instanceof Number max && num.doubleValue() > max.doubleValue()) {
                    errors.add("参数 " + entry.getKey() + " 不能大于 " + max);
                }
            }
        }
        return errors;
    }

    private static boolean matchesType(Object val, String type) {
        return switch (type) {
            case "null" -> val == null;
            case "string" -> val instanceof String;
            case "boolean" -> val instanceof Boolean;
            case "integer" -> val instanceof Integer || val instanceof Long || val instanceof Short || val instanceof Byte;
            case "number" -> val instanceof Number;
            case "object" -> val instanceof Map<?, ?>;
            case "array" -> val instanceof List<?>;
            default -> true;
        };
    }
}
