package com.datacollect.ontology;

import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@Order(95)
public class OntologyManageService implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(OntologyManageService.class);
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([a-zA-Z0-9_.-]+)\\s*\\}\\}");

    private final JdbcTemplate jdbc;
    private final OntologyObjectService objectService;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    @Value("${dc.internal.python-service-url:http://localhost:18000}")
    private String pythonServiceUrl;

    @Value("${dc.internal.token:dc-internal-secret-2026}")
    private String internalToken;

    public OntologyManageService(JdbcTemplate jdbc, OntologyObjectService objectService, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectService = objectService;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    @Override
    public void run(ApplicationArguments args) {
        seedSampleManagementAssets();
    }

    public void seedSampleManagementAssets() {
        try {
            List<Map<String, Object>> onts = jdbc.queryForList("SELECT id FROM ont_ontology WHERE code = 'trade_kg'");
            if (onts.isEmpty()) return;
            Long ontId = ((Number) onts.get(0).get("id")).longValue();

            List<Map<String, Object>> orderTypes = jdbc.queryForList(
                    "SELECT id FROM ont_object_type WHERE ontology_id = ? AND api_name = 'Order'", ontId);
            if (orderTypes.isEmpty()) return;
            Long orderTypeId = ((Number) orderTypes.get(0).get("id")).longValue();

            // 1. 条件格式化图标示例
            jdbc.update(
                    "UPDATE ont_object_type SET cond_icons_json = CAST(? AS JSONB) " +
                    "WHERE id = ? AND (cond_icons_json IS NULL OR cond_icons_json = '[]'::jsonb)",
                    toJson(List.of(
                            Map.of("field", "amount", "op", ">=", "value", 10000, "icon", "warning", "color", "#DC2626", "label", "高额预警"),
                            Map.of("field", "status", "op", "==", "value", "PAID", "icon", "check-circle", "color", "#0D9488", "label", "已支付")
                    )), orderTypeId);

            // 2. 示例状态模型
            Integer smCnt = jdbc.queryForObject("SELECT COUNT(*) FROM ont_state_model WHERE ontology_id = ?", Integer.class, ontId);
            if (smCnt == null || smCnt == 0) {
                List<Map<String, Object>> states = List.of(
                        Map.of("code", "PENDING", "label", "待支付", "color", "#D97706"),
                        Map.of("code", "PAID", "label", "已支付", "color", "#0F4C81"),
                        Map.of("code", "SHIPPED", "label", "已发货", "color", "#7C3AED"),
                        Map.of("code", "COMPLETED", "label", "已完成", "color", "#0D9488"),
                        Map.of("code", "CANCELLED", "label", "已取消", "color", "#64748B")
                );
                List<Map<String, Object>> transitions = List.of(
                        Map.of("from", "PENDING", "to", "PAID", "label", "支付确认"),
                        Map.of("from", "PENDING", "to", "CANCELLED", "label", "取消订单"),
                        Map.of("from", "PAID", "to", "SHIPPED", "label", "安排发货"),
                        Map.of("from", "PAID", "to", "CANCELLED", "label", "退款取消"),
                        Map.of("from", "SHIPPED", "to", "COMPLETED", "label", "签收完成")
                );
                jdbc.update(
                        "INSERT INTO ont_state_model (ontology_id, object_type_id, name, state_property, states_json, transitions_json) " +
                        "VALUES (?, ?, '订单生命周期状态机', 'status', CAST(? AS JSONB), CAST(? AS JSONB))",
                        ontId, orderTypeId, toJson(states), toJson(transitions));
            }

            // 3. 示例动作类型
            Integer actCnt = jdbc.queryForObject("SELECT COUNT(*) FROM ont_action_type WHERE ontology_id = ?", Integer.class, ontId);
            if (actCnt == null || actCnt == 0) {
                List<Map<String, Object>> params = List.of(
                        Map.of("name", "order_no", "type", "STRING", "description", "订单号", "required", true),
                        Map.of("name", "new_status", "type", "STRING", "description", "目标状态(PAID/SHIPPED/COMPLETED)", "required", true),
                        Map.of("name", "remark", "type", "STRING", "description", "审批备注", "required", false)
                );
                List<Map<String, Object>> rules = List.of(
                        Map.of(
                                "op", "UPDATE_OBJECT",
                                "objectTypeId", orderTypeId,
                                "pkExpr", "{{order_no}}",
                                "props", Map.of("status", "{{new_status}}", "audit_remark", "{{remark}}")
                        )
                );
                jdbc.update(
                        "INSERT INTO ont_action_type (ontology_id, code, name, description, params_json, rules_json, mcp_enabled) " +
                        "VALUES (?, 'update_order_status', '流转订单状态', '按状态机校验并更新订单对象状态', CAST(? AS JSONB), CAST(? AS JSONB), true)",
                        ontId, toJson(params), toJson(rules));
            }

            // 4. 示例 Python 本体函数
            Integer fnCnt = jdbc.queryForObject("SELECT COUNT(*) FROM ont_function WHERE ontology_id = ?", Integer.class, ontId);
            if (fnCnt == null || fnCnt == 0) {
                String sampleCode = """
                        def calc_order_risk_score(amount: float, vip_level: str = "NORMAL", history_count: int = 1) -> dict:
                            \"\"\"计算订单实时风控评分与风险等级

                            Args:
                                amount: 订单金额（元）
                                vip_level: 客户等级（NORMAL/GOLD/PLATINUM）
                                history_count: 历史成交笔数
                            \"\"\"
                            base = min(amount / 500.0, 60.0)
                            discount = {"PLATINUM": 20.0, "GOLD": 10.0}.get(vip_level.upper(), 0.0)
                            loyalty = min(history_count * 2.0, 15.0)
                            score = round(max(0.0, min(100.0, base - discount - loyalty + 15.0)), 2)
                            level = "HIGH" if score >= 65 else ("MEDIUM" if score >= 35 else "LOW")
                            return {"risk_score": score, "risk_level": level, "vip_level": vip_level}
                        """;
                List<Map<String, Object>> fnParams = List.of(
                        Map.of("name", "amount", "type", "float", "description", "订单金额（元）", "required", true),
                        Map.of("name", "vip_level", "type", "str", "description", "客户等级（NORMAL/GOLD/PLATINUM）", "required", false, "default", "NORMAL"),
                        Map.of("name", "history_count", "type", "int", "description", "历史成交笔数", "required", false, "default", 1)
                );
                jdbc.update(
                        "INSERT INTO ont_function (ontology_id, code, name, description, code_body, params_json, return_type, published, mcp_enabled, created_by) " +
                        "VALUES (?, 'calc_order_risk_score', '订单风控评分函数', '计算订单实时风控评分与风险等级', ?, CAST(? AS JSONB), 'dict', true, true, 1)",
                        ontId, sampleCode, toJson(fnParams));
            }
        } catch (Exception e) {
            log.warn("初始化示例本体管理资产跳过: {}", e.getMessage());
        }
    }

    // ==================== 1. 动态本体总览 ====================
    public Map<String, Object> getOverview(Long ontologyId) {
        List<Map<String, Object>> onts = jdbc.queryForList("SELECT * FROM ont_ontology WHERE id = ?", ontologyId);
        if (onts.isEmpty()) throw new BusinessException(404, "本体不存在: " + ontologyId);

        List<Map<String, Object>> objectStats = jdbc.queryForList(
                "SELECT ot.id, ot.api_name, ot.display_name, ot.category, ot.color, ot.icon, COUNT(oi.id) AS instance_count " +
                "FROM ont_object_type ot LEFT JOIN ont_object_instance oi ON ot.id = oi.object_type_id " +
                "WHERE ot.ontology_id = ? GROUP BY ot.id ORDER BY instance_count DESC, ot.id ASC", ontologyId);

        List<Map<String, Object>> linkStats = jdbc.queryForList(
                "SELECT lt.id, lt.api_name, lt.display_name, lt.direction, COUNT(li.id) AS instance_count " +
                "FROM ont_link_type lt LEFT JOIN ont_link_instance li ON lt.id = li.link_type_id " +
                "WHERE lt.ontology_id = ? GROUP BY lt.id ORDER BY instance_count DESC, lt.id ASC", ontologyId);

        List<Map<String, Object>> tagStats = jdbc.queryForList(
                "SELECT tag, COUNT(*) AS cnt FROM ont_object_instance, jsonb_array_elements_text(tags_json) AS tag " +
                "WHERE ontology_id = ? GROUP BY tag ORDER BY cnt DESC LIMIT 20", ontologyId);

        long totalObjects = objectStats.stream().mapToLong(r -> ((Number) r.get("instance_count")).longValue()).sum();
        long totalLinks = linkStats.stream().mapToLong(r -> ((Number) r.get("instance_count")).longValue()).sum();
        Long funcCount = jdbc.queryForObject("SELECT COUNT(*) FROM ont_function WHERE ontology_id = ?", Long.class, ontologyId);
        Long actionCount = jdbc.queryForObject("SELECT COUNT(*) FROM ont_action_type WHERE ontology_id = ?", Long.class, ontologyId);
        Long stateModelCount = jdbc.queryForObject("SELECT COUNT(*) FROM ont_state_model WHERE ontology_id = ?", Long.class, ontologyId);
        Long mappingCount = jdbc.queryForObject("SELECT COUNT(*) FROM ont_mapping_task WHERE ontology_id = ?", Long.class, ontologyId);
        Long sharedPropCount = jdbc.queryForObject("SELECT COUNT(*) FROM ont_shared_property WHERE ontology_id = ?", Long.class, ontologyId);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("objectTypeCount", objectStats.size());
        summary.put("linkTypeCount", linkStats.size());
        summary.put("objectInstanceCount", totalObjects);
        summary.put("linkInstanceCount", totalLinks);
        summary.put("tagCount", tagStats.size());
        summary.put("functionCount", funcCount == null ? 0 : funcCount);
        summary.put("actionCount", actionCount == null ? 0 : actionCount);
        summary.put("stateModelCount", stateModelCount == null ? 0 : stateModelCount);
        summary.put("mappingCount", mappingCount == null ? 0 : mappingCount);
        summary.put("sharedPropertyCount", sharedPropCount == null ? 0 : sharedPropCount);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ontology", onts.get(0));
        result.put("summary", summary);
        result.put("objectStats", objectStats);
        result.put("linkStats", linkStats);
        result.put("tagStats", tagStats);
        return result;
    }

    // ==================== 2. 对象类型档案 ====================
    public Map<String, Object> getObjectTypeArchive(Long objectTypeId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT ot.*, g.name AS group_name FROM ont_object_type ot LEFT JOIN ont_group g ON ot.group_id = g.id WHERE ot.id = ?",
                objectTypeId);
        if (rows.isEmpty()) throw new BusinessException(404, "对象类型不存在: " + objectTypeId);
        Map<String, Object> ot = new LinkedHashMap<>(rows.get(0));
        Long ontId = ((Number) ot.get("ontology_id")).longValue();
        ot.put("properties", parseList(ot.get("properties_json")));
        ot.put("condIcons", parseList(ot.get("cond_icons_json")));

        Long instanceCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ont_object_instance WHERE object_type_id = ?", Long.class, objectTypeId);
        ot.put("instanceCount", instanceCount == null ? 0 : instanceCount);

        List<Map<String, Object>> stateModels = jdbc.queryForList(
                "SELECT * FROM ont_state_model WHERE object_type_id = ? ORDER BY id DESC", objectTypeId);
        stateModels.forEach(sm -> {
            sm.put("states", parseList(sm.get("states_json")));
            sm.put("transitions", parseList(sm.get("transitions_json")));
        });

        List<Map<String, Object>> allActions = listActions(ontId);
        List<Map<String, Object>> relatedActions = allActions.stream().filter(a -> {
            Object rulesObj = a.get("rules");
            if (rulesObj instanceof List<?> rules) {
                return rules.stream().anyMatch(r -> r instanceof Map<?, ?> rm
                        && rm.get("objectTypeId") != null
                        && Long.parseLong(rm.get("objectTypeId").toString()) == objectTypeId);
            }
            return false;
        }).toList();

        List<Map<String, Object>> linkTypes = jdbc.queryForList(
                "SELECT lt.*, s.display_name AS source_name, t.display_name AS target_name " +
                "FROM ont_link_type lt JOIN ont_object_type s ON lt.source_type_id = s.id " +
                "JOIN ont_object_type t ON lt.target_type_id = t.id " +
                "WHERE lt.source_type_id = ? OR lt.target_type_id = ? ORDER BY lt.id ASC",
                objectTypeId, objectTypeId);

        List<Map<String, Object>> dataSources = jdbc.queryForList(
                "SELECT m.id AS mapping_id, m.name AS mapping_name, m.source_table, m.import_policy, m.schedule_type, " +
                "d.id AS datasource_id, d.name AS datasource_name, d.ds_type " +
                "FROM ont_mapping_task m LEFT JOIN ds_datasource d ON m.datasource_id = d.id " +
                "WHERE m.ontology_id = ? AND (m.target_id = ? OR CAST(m.mapping_json AS TEXT) LIKE ?) ORDER BY m.id DESC",
                ontId, objectTypeId, "%\"targetId\":" + objectTypeId + "%");

        List<Map<String, Object>> syncLogs = jdbc.queryForList(
                "SELECT * FROM ont_sync_log WHERE ontology_id = ? AND target_kind = 'OBJECT' AND target_id = ? ORDER BY started_at DESC LIMIT 50",
                ontId, objectTypeId);

        Map<String, Object> archive = new LinkedHashMap<>();
        archive.put("basic", ot);
        archive.put("stateModels", stateModels);
        archive.put("actionTypes", relatedActions);
        archive.put("linkTypes", linkTypes);
        archive.put("dataSources", dataSources);
        archive.put("syncLogs", syncLogs);
        return archive;
    }

    // ==================== 3. 关系类型档案 ====================
    public Map<String, Object> getLinkTypeArchive(Long linkTypeId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT lt.*, s.api_name AS source_api_name, s.display_name AS source_name, " +
                "t.api_name AS target_api_name, t.display_name AS target_name " +
                "FROM ont_link_type lt JOIN ont_object_type s ON lt.source_type_id = s.id " +
                "JOIN ont_object_type t ON lt.target_type_id = t.id WHERE lt.id = ?", linkTypeId);
        if (rows.isEmpty()) throw new BusinessException(404, "关系类型不存在: " + linkTypeId);
        Map<String, Object> lt = new LinkedHashMap<>(rows.get(0));
        Long ontId = ((Number) lt.get("ontology_id")).longValue();
        lt.put("properties", parseList(lt.get("properties_json")));

        Long instanceCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ont_link_instance WHERE link_type_id = ?", Long.class, linkTypeId);
        lt.put("instanceCount", instanceCount == null ? 0 : instanceCount);

        List<Map<String, Object>> dataSources = jdbc.queryForList(
                "SELECT m.id AS mapping_id, m.name AS mapping_name, m.source_table, m.import_policy, " +
                "d.id AS datasource_id, d.name AS datasource_name, d.ds_type " +
                "FROM ont_mapping_task m LEFT JOIN ds_datasource d ON m.datasource_id = d.id " +
                "WHERE m.ontology_id = ? AND ((m.target_kind = 'LINK' AND m.target_id = ?) OR CAST(m.mapping_json AS TEXT) LIKE ?)",
                ontId, linkTypeId, "%\"targetId\":" + linkTypeId + "%");

        List<Map<String, Object>> syncLogs = jdbc.queryForList(
                "SELECT * FROM ont_sync_log WHERE ontology_id = ? AND target_kind = 'LINK' AND target_id = ? ORDER BY started_at DESC LIMIT 50",
                ontId, linkTypeId);

        Map<String, Object> archive = new LinkedHashMap<>();
        archive.put("basic", lt);
        archive.put("dataSources", dataSources);
        archive.put("syncLogs", syncLogs);
        return archive;
    }

    // ==================== 4. 条件格式化图标配置 ====================
    public void updateCondIcons(Long objectTypeId, List<Map<String, Object>> condIcons) {
        jdbc.update("UPDATE ont_object_type SET cond_icons_json = CAST(? AS JSONB), updated_at = NOW() WHERE id = ?",
                toJson(condIcons == null ? List.of() : condIcons), objectTypeId);
    }

    // ==================== 5. 全量属性检索 ====================
    public List<Map<String, Object>> searchAllProperties(Long ontologyId, String keyword) {
        List<Map<String, Object>> objTypes = jdbc.queryForList(
                "SELECT id, api_name, display_name, category, pk_property, title_property, properties_json FROM ont_object_type WHERE ontology_id = ? ORDER BY id ASC",
                ontologyId);
        Map<Long, String> sharedMap = new HashMap<>();
        jdbc.queryForList("SELECT id, display_name, api_name FROM ont_shared_property WHERE ontology_id = ?", ontologyId)
                .forEach(sp -> sharedMap.put(((Number) sp.get("id")).longValue(), sp.get("display_name") + " (" + sp.get("api_name") + ")"));

        String kw = keyword == null ? "" : keyword.trim().toLowerCase();
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> ot : objTypes) {
            Long otId = ((Number) ot.get("id")).longValue();
            String otApi = String.valueOf(ot.get("api_name"));
            String otName = String.valueOf(ot.get("display_name"));
            String pkProp = String.valueOf(ot.get("pk_property"));
            String titleProp = String.valueOf(ot.get("title_property"));

            for (Map<String, Object> p : parseList(ot.get("properties_json"))) {
                String apiName = String.valueOf(p.getOrDefault("apiName", ""));
                String displayName = String.valueOf(p.getOrDefault("displayName", apiName));
                String dataType = String.valueOf(p.getOrDefault("dataType", "STRING"));
                Long spId = p.get("sharedPropertyId") != null ? Long.parseLong(p.get("sharedPropertyId").toString()) : null;
                String spLabel = spId != null ? sharedMap.getOrDefault(spId, "") : "";

                if (!kw.isEmpty()) {
                    String hay = (apiName + " " + displayName + " " + dataType + " " + otApi + " " + otName + " " + spLabel).toLowerCase();
                    if (!hay.contains(kw)) continue;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("objectTypeId", otId);
                row.put("objectTypeApiName", otApi);
                row.put("objectTypeName", otName);
                row.put("category", ot.get("category"));
                row.put("apiName", apiName);
                row.put("displayName", displayName);
                row.put("dataType", dataType);
                row.put("isPrimaryKey", apiName.equals(pkProp));
                row.put("isTitle", apiName.equals(titleProp));
                row.put("sharedPropertyId", spId);
                row.put("sharedPropertyLabel", spLabel);
                result.add(row);
            }
        }
        return result;
    }

    // ==================== 6. 公共属性列表及引用统计 ====================
    public List<Map<String, Object>> listSharedPropertiesWithStats(Long ontologyId, String keyword) {
        List<Map<String, Object>> sps = jdbc.queryForList(
                "SELECT * FROM ont_shared_property WHERE ontology_id = ? ORDER BY id ASC", ontologyId);
        List<Map<String, Object>> objTypes = jdbc.queryForList(
                "SELECT id, api_name, display_name, properties_json FROM ont_object_type WHERE ontology_id = ?", ontologyId);

        Map<Long, List<String>> refs = new HashMap<>();
        for (Map<String, Object> ot : objTypes) {
            String otName = String.valueOf(ot.get("display_name"));
            for (Map<String, Object> p : parseList(ot.get("properties_json"))) {
                if (p.get("sharedPropertyId") != null) {
                    Long spId = Long.parseLong(p.get("sharedPropertyId").toString());
                    refs.computeIfAbsent(spId, k -> new ArrayList<>()).add(otName + "." + p.get("apiName"));
                }
            }
        }

        String kw = keyword == null ? "" : keyword.trim().toLowerCase();
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> sp : sps) {
            if (!kw.isEmpty()) {
                String hay = (sp.get("api_name") + " " + sp.get("display_name") + " " + sp.get("description")).toLowerCase();
                if (!hay.contains(kw)) continue;
            }
            Long spId = ((Number) sp.get("id")).longValue();
            List<String> boundList = refs.getOrDefault(spId, List.of());
            Map<String, Object> item = new LinkedHashMap<>(sp);
            item.put("refCount", boundList.size());
            item.put("boundProperties", boundList);
            result.add(item);
        }
        return result;
    }

    // ==================== 7. Python 本体函数 ====================
    public List<Map<String, Object>> listFunctions(Long ontologyId, String keyword) {
        List<Map<String, Object>> rows;
        if (keyword != null && !keyword.isBlank()) {
            String kw = "%" + keyword.trim() + "%";
            rows = jdbc.queryForList(
                    "SELECT * FROM ont_function WHERE ontology_id = ? AND (code ILIKE ? OR name ILIKE ? OR description ILIKE ?) ORDER BY id DESC",
                    ontologyId, kw, kw, kw);
        } else {
            rows = jdbc.queryForList("SELECT * FROM ont_function WHERE ontology_id = ? ORDER BY id DESC", ontologyId);
        }
        rows.forEach(r -> r.put("params", parseList(r.get("params_json"))));
        return rows;
    }

    public Map<String, Object> parsePythonFunction(String code) {
        return callPythonPost("/internal/ontology/func/parse", Map.of("code", code == null ? "" : code));
    }

    public Map<String, Object> saveFunction(Long ontologyId, Map<String, Object> body, Long userId) {
        String codeBody = reqStr(body, "codeBody");
        Map<String, Object> parsed = parsePythonFunction(codeBody);
        if (!Boolean.TRUE.equals(parsed.get("valid"))) {
            throw new BusinessException("函数合规性校验未通过: " + parsed.get("errors"));
        }
        String fnName = String.valueOf(parsed.get("function_name"));
        String code = strOr(body, "code", fnName);
        String name = strOr(body, "name", fnName);
        String desc = strOr(body, "description", String.valueOf(parsed.getOrDefault("description", "")));
        String returnType = String.valueOf(parsed.getOrDefault("return_type", "Any"));
        String paramsJson = toJson(parsed.getOrDefault("params", List.of()));
        boolean published = Boolean.parseBoolean(String.valueOf(body.getOrDefault("published", false)));
        boolean mcpEnabled = Boolean.parseBoolean(String.valueOf(body.getOrDefault("mcpEnabled", true)));

        Long id = body.get("id") != null && !body.get("id").toString().isBlank()
                ? Long.parseLong(body.get("id").toString()) : null;
        if (id == null) {
            id = jdbc.queryForObject(
                    "INSERT INTO ont_function (ontology_id, code, name, description, code_body, params_json, return_type, published, mcp_enabled, created_by) " +
                    "VALUES (?, ?, ?, ?, ?, CAST(? AS JSONB), ?, ?, ?, ?) RETURNING id",
                    Long.class, ontologyId, code, name, desc, codeBody, paramsJson, returnType, published, mcpEnabled, userId);
        } else {
            jdbc.update(
                    "UPDATE ont_function SET code=?, name=?, description=?, code_body=?, params_json=CAST(? AS JSONB), return_type=?, published=?, mcp_enabled=?, updated_at=NOW() WHERE id=? AND ontology_id=?",
                    code, name, desc, codeBody, paramsJson, returnType, published, mcpEnabled, id, ontologyId);
        }
        return Map.of("id", id, "parsed", parsed);
    }

    public void setFunctionPublished(Long functionId, boolean published) {
        jdbc.update("UPDATE ont_function SET published = ?, updated_at = NOW() WHERE id = ?", published, functionId);
    }

    public void deleteFunction(Long functionId) {
        jdbc.update("DELETE FROM ont_function WHERE id = ?", functionId);
    }

    public Map<String, Object> executeFunction(Long functionId, Map<String, Object> args) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM ont_function WHERE id = ?", functionId);
        if (rows.isEmpty()) throw new BusinessException(404, "本体函数不存在: " + functionId);
        String codeBody = String.valueOf(rows.get(0).get("code_body"));
        return callPythonPost("/internal/ontology/func/exec", Map.of("code", codeBody, "args", args == null ? Map.of() : args));
    }

    // ==================== 8. 动作类型与规则执行 ====================
    public List<Map<String, Object>> listActions(Long ontologyId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM ont_action_type WHERE ontology_id = ? ORDER BY id DESC", ontologyId);
        rows.forEach(r -> {
            r.put("params", parseList(r.get("params_json")));
            r.put("rules", parseList(r.get("rules_json")));
        });
        return rows;
    }

    public Long saveAction(Long ontologyId, Map<String, Object> body) {
        String code = reqStr(body, "code");
        String name = reqStr(body, "name");
        String desc = strOr(body, "description", "");
        String paramsJson = toJson(body.getOrDefault("params", List.of()));
        String rulesJson = toJson(body.getOrDefault("rules", List.of()));
        boolean mcpEnabled = Boolean.parseBoolean(String.valueOf(body.getOrDefault("mcpEnabled", true)));
        Long id = body.get("id") != null && !body.get("id").toString().isBlank()
                ? Long.parseLong(body.get("id").toString()) : null;

        if (id == null) {
            return jdbc.queryForObject(
                    "INSERT INTO ont_action_type (ontology_id, code, name, description, params_json, rules_json, mcp_enabled) " +
                    "VALUES (?, ?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB), ?) RETURNING id",
                    Long.class, ontologyId, code, name, desc, paramsJson, rulesJson, mcpEnabled);
        } else {
            jdbc.update(
                    "UPDATE ont_action_type SET code=?, name=?, description=?, params_json=CAST(? AS JSONB), rules_json=CAST(? AS JSONB), mcp_enabled=? WHERE id=? AND ontology_id=?",
                    code, name, desc, paramsJson, rulesJson, mcpEnabled, id, ontologyId);
            return id;
        }
    }

    public void deleteAction(Long actionId) {
        jdbc.update("DELETE FROM ont_action_type WHERE id = ?", actionId);
    }

    public Map<String, Object> executeAction(Long actionId, Map<String, Object> params) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM ont_action_type WHERE id = ?", actionId);
        if (rows.isEmpty()) throw new BusinessException(404, "动作类型不存在: " + actionId);
        Map<String, Object> act = rows.get(0);
        Long ontId = ((Number) act.get("ontology_id")).longValue();
        List<Map<String, Object>> rules = parseList(act.get("rules_json"));
        Map<String, Object> ctx = params == null ? Map.of() : params;

        List<Map<String, Object>> results = new ArrayList<>();
        for (Map<String, Object> rule : rules) {
            String op = String.valueOf(rule.getOrDefault("op", "")).toUpperCase();
            switch (op) {
                case "CREATE_OBJECT" -> {
                    Long otId = Long.parseLong(rule.get("objectTypeId").toString());
                    String pk = renderTemplate(String.valueOf(rule.getOrDefault("pkExpr", "")), ctx);
                    String title = renderTemplate(String.valueOf(rule.getOrDefault("titleExpr", pk)), ctx);
                    Map<String, Object> props = renderPropsMap(rule.get("props"), ctx);
                    List<String> tags = renderTagsList(rule.get("tags"), ctx);
                    results.add(Map.of("op", op, "result", objectService.createObject(ontId, otId, pk, title, props, tags, "ACTION")));
                }
                case "UPDATE_OBJECT" -> {
                    Long otId = Long.parseLong(rule.get("objectTypeId").toString());
                    String pk = renderTemplate(String.valueOf(rule.getOrDefault("pkExpr", "")), ctx);
                    String title = rule.get("titleExpr") != null ? renderTemplate(rule.get("titleExpr").toString(), ctx) : null;
                    Map<String, Object> props = renderPropsMap(rule.get("props"), ctx);
                    List<String> tags = renderTagsList(rule.get("tags"), ctx);
                    results.add(Map.of("op", op, "result", objectService.updateObject(ontId, otId, pk, title, props, tags, "ACTION")));
                }
                case "UPSERT_OBJECT" -> {
                    Long otId = Long.parseLong(rule.get("objectTypeId").toString());
                    String pk = renderTemplate(String.valueOf(rule.getOrDefault("pkExpr", "")), ctx);
                    String title = renderTemplate(String.valueOf(rule.getOrDefault("titleExpr", pk)), ctx);
                    Map<String, Object> props = renderPropsMap(rule.get("props"), ctx);
                    List<String> tags = renderTagsList(rule.get("tags"), ctx);
                    Map<String, Object> res = objectService.upsertObjectWithPolicy(ontId, otId, pk, title, props, tags, null, null, "MERGE_NON_NULL", "ACTION", true);
                    objectService.recordSyncLog(null, ontId, "OBJECT", otId, "ACTION", "SUCCESS", 1,
                            "CREATED".equals(res.get("action")) ? 1 : 0, "UPDATED".equals(res.get("action")) ? 1 : 0, 0, null);
                    results.add(Map.of("op", op, "result", res));
                }
                case "DELETE_OBJECT" -> {
                    Long otId = Long.parseLong(rule.get("objectTypeId").toString());
                    String pk = renderTemplate(String.valueOf(rule.getOrDefault("pkExpr", "")), ctx);
                    objectService.deleteObject(ontId, otId, pk, "ACTION");
                    results.add(Map.of("op", op, "deletedPk", pk));
                }
                case "CREATE_LINK" -> {
                    Long ltId = Long.parseLong(rule.get("linkTypeId").toString());
                    String pk = renderTemplate(String.valueOf(rule.getOrDefault("pkExpr", "")), ctx);
                    String srcPk = renderTemplate(String.valueOf(rule.getOrDefault("sourcePkExpr", "")), ctx);
                    String tgtPk = renderTemplate(String.valueOf(rule.getOrDefault("targetPkExpr", "")), ctx);
                    Map<String, Object> props = renderPropsMap(rule.get("props"), ctx);
                    Long lid = objectService.createOrUpdateLink(ontId, ltId, pk, srcPk, tgtPk, props, "ACTION");
                    results.add(Map.of("op", op, "linkId", lid));
                }
                case "DELETE_LINK" -> {
                    Long ltId = Long.parseLong(rule.get("linkTypeId").toString());
                    String pk = renderTemplate(String.valueOf(rule.getOrDefault("pkExpr", "")), ctx);
                    objectService.deleteLink(ontId, ltId, pk, "ACTION");
                    results.add(Map.of("op", op, "deletedLinkPk", pk));
                }
                default -> throw new BusinessException("不支持的动作规则类型: " + op);
            }
        }
        return Map.of("actionId", actionId, "actionCode", act.get("code"), "executedRules", results.size(), "results", results);
    }

    // ==================== 9. 状态模型管理 ====================
    public List<Map<String, Object>> listStateModels(Long ontologyId, String keyword) {
        List<Map<String, Object>> rows;
        if (keyword != null && !keyword.isBlank()) {
            String kw = "%" + keyword.trim() + "%";
            rows = jdbc.queryForList(
                    "SELECT sm.*, ot.display_name AS object_type_name, ot.api_name AS object_type_api " +
                    "FROM ont_state_model sm JOIN ont_object_type ot ON sm.object_type_id = ot.id " +
                    "WHERE sm.ontology_id = ? AND (sm.name ILIKE ? OR sm.state_property ILIKE ? OR ot.display_name ILIKE ?) ORDER BY sm.id DESC",
                    ontologyId, kw, kw, kw);
        } else {
            rows = jdbc.queryForList(
                    "SELECT sm.*, ot.display_name AS object_type_name, ot.api_name AS object_type_api " +
                    "FROM ont_state_model sm JOIN ont_object_type ot ON sm.object_type_id = ot.id " +
                    "WHERE sm.ontology_id = ? ORDER BY sm.id DESC", ontologyId);
        }
        rows.forEach(r -> {
            r.put("states", parseList(r.get("states_json")));
            r.put("transitions", parseList(r.get("transitions_json")));
        });
        return rows;
    }

    public Long saveStateModel(Long ontologyId, Map<String, Object> body) {
        Long objectTypeId = Long.parseLong(reqStr(body, "objectTypeId"));
        String name = reqStr(body, "name");
        String stateProp = reqStr(body, "stateProperty");
        String statesJson = toJson(body.getOrDefault("states", List.of()));
        String transJson = toJson(body.getOrDefault("transitions", List.of()));
        Long id = body.get("id") != null && !body.get("id").toString().isBlank()
                ? Long.parseLong(body.get("id").toString()) : null;

        if (id == null) {
            return jdbc.queryForObject(
                    "INSERT INTO ont_state_model (ontology_id, object_type_id, name, state_property, states_json, transitions_json) " +
                    "VALUES (?, ?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB)) RETURNING id",
                    Long.class, ontologyId, objectTypeId, name, stateProp, statesJson, transJson);
        } else {
            jdbc.update(
                    "UPDATE ont_state_model SET object_type_id=?, name=?, state_property=?, states_json=CAST(? AS JSONB), transitions_json=CAST(? AS JSONB) WHERE id=? AND ontology_id=?",
                    objectTypeId, name, stateProp, statesJson, transJson, id, ontologyId);
            return id;
        }
    }

    public void deleteStateModel(Long id) {
        jdbc.update("DELETE FROM ont_state_model WHERE id = ?", id);
    }

    // ==================== Helpers ====================
    private Map<String, Object> callPythonPost(String path, Map<String, Object> payload) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(pythonServiceUrl + path))
                    .header("Content-Type", "application/json")
                    .header("X-Internal-Token", internalToken)
                    .timeout(Duration.ofSeconds(20))
                    .POST(HttpRequest.BodyPublishers.ofString(toJson(payload)))
                    .build();
            HttpResponse<String> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 400) {
                throw new BusinessException("Python 函数引擎执行失败: " + resp.body());
            }
            return objectMapper.readValue(resp.body(), new TypeReference<>() {});
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("调用 Python 函数引擎失败: " + e.getMessage());
        }
    }

    private String renderTemplate(String tpl, Map<String, Object> ctx) {
        if (tpl == null) return "";
        Matcher m = PLACEHOLDER.matcher(tpl);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String key = m.group(1);
            Object val = resolvePath(ctx, key);
            m.appendReplacement(sb, Matcher.quoteReplacement(val == null ? "" : val.toString()));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private Object resolvePath(Map<String, Object> ctx, String key) {
        if (ctx.containsKey(key)) return ctx.get(key);
        String[] parts = key.split("\\.");
        Object cur = ctx;
        for (String p : parts) {
            if (cur instanceof Map<?, ?> m) cur = m.get(p);
            else return null;
        }
        return cur;
    }

    private Map<String, Object> renderPropsMap(Object rawProps, Map<String, Object> ctx) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (rawProps instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                String k = String.valueOf(e.getKey());
                Object v = e.getValue();
                if (v instanceof String s) {
                    // 若整个字符串为单一模板占位符且上下文中是数字/布尔，保留原类型
                    Matcher full = PLACEHOLDER.matcher(s.trim());
                    if (full.matches()) {
                        out.put(k, resolvePath(ctx, full.group(1)));
                    } else {
                        out.put(k, renderTemplate(s, ctx));
                    }
                } else {
                    out.put(k, v);
                }
            }
        }
        return out;
    }

    private List<String> renderTagsList(Object rawTags, Map<String, Object> ctx) {
        List<String> out = new ArrayList<>();
        if (rawTags instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    String rendered = renderTemplate(item.toString(), ctx).trim();
                    if (!rendered.isBlank()) out.add(rendered);
                }
            }
        }
        return out;
    }

    private String reqStr(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (v == null || v.toString().isBlank()) throw new BusinessException("缺少必填字段: " + k);
        return v.toString().trim();
    }

    private String strOr(Map<String, Object> m, String k, String def) {
        Object v = m.get(k);
        return (v == null || v.toString().isBlank()) ? def : v.toString().trim();
    }

    private String toJson(Object o) {
        try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "[]"; }
    }

    private List<Map<String, Object>> parseList(Object o) {
        if (o == null) return List.of();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); }
    }
}
