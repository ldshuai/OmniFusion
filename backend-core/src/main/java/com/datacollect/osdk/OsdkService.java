package com.datacollect.osdk;

import com.datacollect.common.BusinessException;
import com.datacollect.ontology.OntologyManageService;
import com.datacollect.ontology.OntologyObjectService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

@Service
public class OsdkService {
    private final JdbcTemplate jdbc;
    private final OntologyObjectService objectService;
    private final OntologyManageService manageService;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    @Value("${dc.internal.python-service-url:http://localhost:18000}")
    private String pythonServiceUrl;

    @Value("${dc.internal.token:dc-internal-secret-2026}")
    private String internalToken;

    public OsdkService(JdbcTemplate jdbc, OntologyObjectService objectService,
                       OntologyManageService manageService, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectService = objectService;
        this.manageService = manageService;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public Map<String, Object> resolveOntology(String codeOrId) {
        List<Map<String, Object>> rows;
        if (codeOrId == null || codeOrId.isBlank() || "_default".equalsIgnoreCase(codeOrId)) {
            rows = jdbc.queryForList("SELECT * FROM ont_ontology ORDER BY id ASC LIMIT 1");
        } else if (codeOrId.matches("\\d+")) {
            rows = jdbc.queryForList("SELECT * FROM ont_ontology WHERE id = ?", Long.parseLong(codeOrId));
        } else {
            rows = jdbc.queryForList("SELECT * FROM ont_ontology WHERE code = ?", codeOrId.trim());
        }
        if (rows.isEmpty()) throw new BusinessException(404, "未找到本体: " + codeOrId);
        return rows.get(0);
    }

    public List<Map<String, Object>> listAllOntologiesMeta() {
        List<Map<String, Object>> onts = jdbc.queryForList("SELECT id, code FROM ont_ontology ORDER BY id ASC");
        List<Map<String, Object>> all = new ArrayList<>();
        for (Map<String, Object> o : onts) {
            all.add(getOntologyMetadata(String.valueOf(o.get("code"))));
        }
        return all;
    }

    public Map<String, Object> getOntologyMetadata(String codeOrId) {
        Map<String, Object> ont = resolveOntology(codeOrId);
        Long ontId = ((Number) ont.get("id")).longValue();

        List<Map<String, Object>> objectTypes = jdbc.queryForList(
                "SELECT id, api_name, display_name, category, pk_property, title_property, time_property, properties_json " +
                "FROM ont_object_type WHERE ontology_id = ? ORDER BY id ASC", ontId);
        objectTypes.forEach(ot -> ot.put("properties", parseList(ot.get("properties_json"))));

        List<Map<String, Object>> linkTypes = jdbc.queryForList(
                "SELECT lt.id, lt.api_name, lt.display_name, lt.direction, lt.pk_property, lt.properties_json, " +
                "s.api_name AS source_api_name, t.api_name AS target_api_name " +
                "FROM ont_link_type lt JOIN ont_object_type s ON lt.source_type_id = s.id " +
                "JOIN ont_object_type t ON lt.target_type_id = t.id WHERE lt.ontology_id = ? ORDER BY lt.id ASC", ontId);
        linkTypes.forEach(lt -> lt.put("properties", parseList(lt.get("properties_json"))));

        List<Map<String, Object>> actions = jdbc.queryForList(
                "SELECT id, code, name, description, params_json, mcp_enabled FROM ont_action_type WHERE ontology_id = ? ORDER BY id ASC", ontId);
        actions.forEach(a -> a.put("params", parseList(a.get("params_json"))));

        List<Map<String, Object>> functions = jdbc.queryForList(
                "SELECT id, code, name, description, params_json, return_type, published, mcp_enabled FROM ont_function WHERE ontology_id = ? ORDER BY id ASC", ontId);
        functions.forEach(f -> f.put("params", parseList(f.get("params_json"))));

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("ontology", ont);
        meta.put("objectTypes", objectTypes);
        meta.put("linkTypes", linkTypes);
        meta.put("actions", actions);
        meta.put("functions", functions);
        return meta;
    }

    private Map<String, Object> resolveObjectType(Long ontId, String apiName) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM ont_object_type WHERE ontology_id = ? AND LOWER(api_name) = LOWER(?)", ontId, apiName);
        if (rows.isEmpty()) throw new BusinessException(404, "对象类型不存在: " + apiName);
        return rows.get(0);
    }

    private Map<String, Object> resolveLinkType(Long ontId, String apiName) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM ont_link_type WHERE ontology_id = ? AND LOWER(api_name) = LOWER(?)", ontId, apiName);
        if (rows.isEmpty()) throw new BusinessException(404, "关系类型不存在: " + apiName);
        return rows.get(0);
    }

    public Map<String, Object> getObjectByPk(String ontCode, String objectTypeApi, String pkValue) {
        Map<String, Object> ont = resolveOntology(ontCode);
        Long ontId = ((Number) ont.get("id")).longValue();
        Map<String, Object> ot = resolveObjectType(ontId, objectTypeApi);
        Long otId = ((Number) ot.get("id")).longValue();

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, pk_value, title, props_json, tags_json, event_time, created_at, updated_at " +
                "FROM ont_object_instance WHERE ontology_id = ? AND object_type_id = ? AND pk_value = ?",
                ontId, otId, pkValue);
        if (rows.isEmpty()) throw new BusinessException(404, "对象实例不存在: " + objectTypeApi + "#" + pkValue);
        Map<String, Object> row = new LinkedHashMap<>(rows.get(0));
        row.put("props", parseMap(row.get("props_json")));
        row.put("tags", parseStringList(row.get("tags_json")));
        row.remove("props_json");
        row.remove("tags_json");
        return row;
    }

    /**
     * 高级链式查询与实时聚合：支持多级 AND/OR 嵌套布尔过滤、等值/范围/模糊/空值、Limit/Offset 深度分页及 SUM/AVG/MIN/MAX/COUNT 聚合。
     */
    public Map<String, Object> queryObjectsAdvanced(String ontCode, String objectTypeApi, Map<String, Object> spec) {
        Map<String, Object> ont = resolveOntology(ontCode);
        Long ontId = ((Number) ont.get("id")).longValue();
        Map<String, Object> ot = resolveObjectType(ontId, objectTypeApi);
        Long otId = ((Number) ot.get("id")).longValue();

        StringBuilder where = new StringBuilder(" WHERE ontology_id = ? AND object_type_id = ? ");
        List<Object> params = new ArrayList<>();
        params.add(ontId);
        params.add(otId);

        if (spec != null && spec.get("filter") instanceof Map<?, ?> filterMap && !filterMap.isEmpty()) {
            String clause = buildFilterClause(castMap(filterMap), params);
            if (!clause.isBlank()) {
                where.append(" AND (").append(clause).append(") ");
            }
        }
        if (spec != null && spec.get("keyword") != null && !spec.get("keyword").toString().isBlank()) {
            where.append(" AND search_text ILIKE ? ");
            params.add("%" + spec.get("keyword").toString().trim() + "%");
        }

        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM ont_object_instance" + where, Long.class, params.toArray());

        // 实时聚合统计
        Map<String, Object> aggResults = new LinkedHashMap<>();
        if (spec != null && spec.get("aggregations") instanceof List<?> aggList && !aggList.isEmpty()) {
            for (Object item : aggList) {
                if (!(item instanceof Map<?, ?> am)) continue;
                String field = safeIdent(String.valueOf(am.get("field")));
                List<Object> aggParams = new ArrayList<>(params);
                String numExpr = "NULLIF(props_json ->> '" + field + "', '')::DOUBLE PRECISION";
                Map<String, Object> row = jdbc.queryForMap(
                        "SELECT COUNT(*) AS cnt, SUM(" + numExpr + ") AS sum_val, AVG(" + numExpr + ") AS avg_val, " +
                        "MIN(" + numExpr + ") AS min_val, MAX(" + numExpr + ") AS max_val " +
                        "FROM ont_object_instance" + where, aggParams.toArray());
                aggResults.put(field, Map.of(
                        "count", row.get("cnt") == null ? 0 : row.get("cnt"),
                        "sum", row.get("sum_val") == null ? 0.0 : row.get("sum_val"),
                        "avg", row.get("avg_val") == null ? 0.0 : row.get("avg_val"),
                        "min", row.get("min_val") == null ? 0.0 : row.get("min_val"),
                        "max", row.get("max_val") == null ? 0.0 : row.get("max_val")
                ));
            }
        }

        int limit = 50;
        int offset = 0;
        if (spec != null && spec.get("limit") != null) {
            limit = Math.max(1, Math.min(500, Integer.parseInt(spec.get("limit").toString())));
        }
        if (spec != null && spec.get("offset") != null) {
            offset = Math.max(0, Integer.parseInt(spec.get("offset").toString()));
        }

        String orderClause = " ORDER BY id DESC ";
        if (spec != null && spec.get("orderBy") != null && !spec.get("orderBy").toString().isBlank()) {
            String ob = safeIdent(spec.get("orderBy").toString());
            String dir = "ASC".equalsIgnoreCase(String.valueOf(spec.get("orderDir"))) ? "ASC" : "DESC";
            orderClause = " ORDER BY props_json ->> '" + ob + "' " + dir + ", id DESC ";
        }

        List<Object> qParams = new ArrayList<>(params);
        qParams.add(limit);
        qParams.add(offset);

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, pk_value, title, props_json, tags_json, event_time, created_at, updated_at " +
                "FROM ont_object_instance" + where + orderClause + " LIMIT ? OFFSET ?", qParams.toArray());
        List<Map<String, Object>> records = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> rec = new LinkedHashMap<>(r);
            rec.put("props", parseMap(r.get("props_json")));
            rec.put("tags", parseStringList(r.get("tags_json")));
            rec.remove("props_json");
            rec.remove("tags_json");
            records.add(rec);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total == null ? 0L : total);
        out.put("limit", limit);
        out.put("offset", offset);
        out.put("records", records);
        if (!aggResults.isEmpty()) out.put("aggregations", aggResults);
        return out;
    }

    private String buildFilterClause(Map<String, Object> node, List<Object> params) {
        if (node.containsKey("conditions") && node.get("conditions") instanceof List<?> list) {
            String logic = "OR".equalsIgnoreCase(String.valueOf(node.getOrDefault("logic", "AND"))) ? " OR " : " AND ";
            List<String> parts = new ArrayList<>();
            for (Object c : list) {
                if (c instanceof Map<?, ?> cm) {
                    String sub = buildFilterClause(castMap(cm), params);
                    if (!sub.isBlank()) parts.add("(" + sub + ")");
                }
            }
            return String.join(logic, parts);
        }
        String field = node.get("field") == null ? "" : safeIdent(node.get("field").toString());
        if (field.isBlank()) return "";
        String op = String.valueOf(node.getOrDefault("op", "eq")).toLowerCase();
        Object val = node.get("value");

        String textExpr = "pk_value".equals(field) ? "pk_value"
                : ("title".equals(field) ? "title" : "props_json ->> '" + field + "'");

        return switch (op) {
            case "eq", "==" -> {
                params.add(val == null ? "" : val.toString());
                yield textExpr + " = ?";
            }
            case "ne", "!=" -> {
                params.add(val == null ? "" : val.toString());
                yield "(" + textExpr + " IS NULL OR " + textExpr + " <> ?)";
            }
            case "contains", "like" -> {
                params.add("%" + (val == null ? "" : val.toString()) + "%");
                yield textExpr + " ILIKE ?";
            }
            case "gt", ">" -> {
                params.add(Double.parseDouble(String.valueOf(val)));
                yield "NULLIF(" + textExpr + ", '')::DOUBLE PRECISION > ?";
            }
            case "gte", ">=" -> {
                params.add(Double.parseDouble(String.valueOf(val)));
                yield "NULLIF(" + textExpr + ", '')::DOUBLE PRECISION >= ?";
            }
            case "lt", "<" -> {
                params.add(Double.parseDouble(String.valueOf(val)));
                yield "NULLIF(" + textExpr + ", '')::DOUBLE PRECISION < ?";
            }
            case "lte", "<=" -> {
                params.add(Double.parseDouble(String.valueOf(val)));
                yield "NULLIF(" + textExpr + ", '')::DOUBLE PRECISION <= ?";
            }
            case "is_null" -> "(" + textExpr + " IS NULL OR " + textExpr + " = '')";
            case "not_null" -> "(" + textExpr + " IS NOT NULL AND " + textExpr + " <> '')";
            default -> "";
        };
    }

    public Map<String, Object> createObject(String ontCode, String objectTypeApi, Map<String, Object> body) {
        Map<String, Object> ont = resolveOntology(ontCode);
        Long ontId = ((Number) ont.get("id")).longValue();
        Map<String, Object> ot = resolveObjectType(ontId, objectTypeApi);
        Long otId = ((Number) ot.get("id")).longValue();
        String pkProp = String.valueOf(ot.get("pk_property"));
        String titleProp = String.valueOf(ot.get("title_property"));

        Map<String, Object> props = body.get("props") instanceof Map<?, ?> m ? castMap(m) : new LinkedHashMap<>(body);
        String pk = body.get("pkValue") != null ? body.get("pkValue").toString()
                : (props.get(pkProp) != null ? props.get(pkProp).toString() : null);
        String title = body.get("title") != null ? body.get("title").toString()
                : (props.get(titleProp) != null ? props.get(titleProp).toString() : pk);
        List<String> tags = body.get("tags") instanceof List<?> tl ? tl.stream().map(Object::toString).toList() : List.of();
        return objectService.createObject(ontId, otId, pk, title, props, tags, "OSDK");
    }

    public Map<String, Object> updateObject(String ontCode, String objectTypeApi, String pkValue, Map<String, Object> body) {
        Map<String, Object> ont = resolveOntology(ontCode);
        Long ontId = ((Number) ont.get("id")).longValue();
        Map<String, Object> ot = resolveObjectType(ontId, objectTypeApi);
        Long otId = ((Number) ot.get("id")).longValue();

        Map<String, Object> props = body.get("props") instanceof Map<?, ?> m ? castMap(m) : new LinkedHashMap<>(body);
        String title = body.get("title") != null ? body.get("title").toString() : null;
        List<String> tags = body.get("tags") instanceof List<?> tl ? tl.stream().map(Object::toString).toList() : List.of();
        return objectService.updateObject(ontId, otId, pkValue, title, props, tags, "OSDK");
    }

    public void deleteObject(String ontCode, String objectTypeApi, String pkValue) {
        Map<String, Object> ont = resolveOntology(ontCode);
        Long ontId = ((Number) ont.get("id")).longValue();
        Map<String, Object> ot = resolveObjectType(ontId, objectTypeApi);
        Long otId = ((Number) ot.get("id")).longValue();
        objectService.deleteObject(ontId, otId, pkValue, "OSDK");
    }

    public Map<String, Object> queryLinks(String ontCode, String linkTypeApi, int limit, int offset) {
        Map<String, Object> ont = resolveOntology(ontCode);
        Long ontId = ((Number) ont.get("id")).longValue();
        Map<String, Object> lt = resolveLinkType(ontId, linkTypeApi);
        Long ltId = ((Number) lt.get("id")).longValue();
        int page = (offset / Math.max(1, limit)) + 1;
        return objectService.queryLinks(ontId, ltId, null, page, Math.min(200, Math.max(1, limit)));
    }

    @Transactional
    public Map<String, Object> commitUnitOfWork(String ontCode, List<Map<String, Object>> operations) {
        Map<String, Object> ont = resolveOntology(ontCode);
        Long ontId = ((Number) ont.get("id")).longValue();
        if (operations == null || operations.isEmpty()) {
            return Map.of("committed", 0, "results", List.of());
        }

        List<Map<String, Object>> results = new ArrayList<>();
        for (Map<String, Object> opItem : operations) {
            String op = String.valueOf(opItem.getOrDefault("op", "")).toUpperCase();
            String typeApi = String.valueOf(opItem.getOrDefault("objectType", opItem.getOrDefault("linkType", "")));
            switch (op) {
                case "CREATE_OBJECT" -> {
                    Map<String, Object> res = createObject(ontCode, typeApi, opItem);
                    results.add(Map.of("op", op, "objectType", typeApi, "result", res));
                }
                case "UPDATE_OBJECT" -> {
                    String pk = String.valueOf(opItem.get("pkValue"));
                    Map<String, Object> res = updateObject(ontCode, typeApi, pk, opItem);
                    results.add(Map.of("op", op, "objectType", typeApi, "pkValue", pk, "result", res));
                }
                case "UPSERT_OBJECT" -> {
                    Map<String, Object> ot = resolveObjectType(ontId, typeApi);
                    Long otId = ((Number) ot.get("id")).longValue();
                    String pk = String.valueOf(opItem.get("pkValue"));
                    Map<String, Object> props = opItem.get("props") instanceof Map<?, ?> m ? castMap(m) : Map.of();
                    String title = opItem.get("title") != null ? opItem.get("title").toString() : pk;
                    List<String> tags = opItem.get("tags") instanceof List<?> tl ? tl.stream().map(Object::toString).toList() : List.of();
                    Map<String, Object> res = objectService.upsertObjectWithPolicy(ontId, otId, pk, title, props, tags, null, null, "MERGE_NON_NULL", "OSDK", true);
                    results.add(Map.of("op", op, "objectType", typeApi, "pkValue", pk, "result", res));
                }
                case "DELETE_OBJECT" -> {
                    String pk = String.valueOf(opItem.get("pkValue"));
                    deleteObject(ontCode, typeApi, pk);
                    results.add(Map.of("op", op, "objectType", typeApi, "deletedPk", pk));
                }
                case "CREATE_LINK" -> {
                    Map<String, Object> lt = resolveLinkType(ontId, typeApi);
                    Long ltId = ((Number) lt.get("id")).longValue();
                    String pk = opItem.get("pkValue") != null ? opItem.get("pkValue").toString() : "";
                    String srcPk = String.valueOf(opItem.get("sourcePk"));
                    String tgtPk = String.valueOf(opItem.get("targetPk"));
                    Map<String, Object> props = opItem.get("props") instanceof Map<?, ?> m ? castMap(m) : Map.of();
                    Long id = objectService.createOrUpdateLink(ontId, ltId, pk, srcPk, tgtPk, props, "OSDK");
                    results.add(Map.of("op", op, "linkType", typeApi, "linkId", id));
                }
                case "DELETE_LINK" -> {
                    Map<String, Object> lt = resolveLinkType(ontId, typeApi);
                    Long ltId = ((Number) lt.get("id")).longValue();
                    String pk = String.valueOf(opItem.get("pkValue"));
                    objectService.deleteLink(ontId, ltId, pk, "OSDK");
                    results.add(Map.of("op", op, "linkType", typeApi, "deletedLinkPk", pk));
                }
                default -> throw new BusinessException("UnitOfWork 不支持的操作类型: " + op);
            }
        }
        return Map.of("ontologyCode", ont.get("code"), "committed", results.size(), "results", results);
    }

    public Map<String, Object> invokeActionByCode(String ontCode, String actionCode, Map<String, Object> params) {
        Map<String, Object> ont = resolveOntology(ontCode);
        Long ontId = ((Number) ont.get("id")).longValue();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id FROM ont_action_type WHERE ontology_id = ? AND code = ?", ontId, actionCode);
        if (rows.isEmpty()) throw new BusinessException(404, "动作类型不存在: " + actionCode);
        return manageService.executeAction(((Number) rows.get(0).get("id")).longValue(), params);
    }

    public Map<String, Object> invokeFunctionByCode(String ontCode, String funcCode, Map<String, Object> args) {
        Map<String, Object> ont = resolveOntology(ontCode);
        Long ontId = ((Number) ont.get("id")).longValue();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id FROM ont_function WHERE ontology_id = ? AND code = ?", ontId, funcCode);
        if (rows.isEmpty()) throw new BusinessException(404, "本体函数不存在: " + funcCode);
        return manageService.executeFunction(((Number) rows.get(0).get("id")).longValue(), args);
    }

    // ==================== 2.4 标准 Python OSDK 包生成 ====================
    public Map<String, String> generateOsdkFiles(Long ontologyId) {
        Map<String, Object> meta = getOntologyMetadata(String.valueOf(ontologyId));
        Map<String, Object> ont = castMap((Map<?, ?>) meta.get("ontology"));
        String code = String.valueOf(ont.get("code")).replaceAll("[^a-zA-Z0-9_]", "_");
        String pkgName = "osdk_" + code;
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> objTypes = (List<Map<String, Object>>) meta.get("objectTypes");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> linkTypes = (List<Map<String, Object>>) meta.get("linkTypes");

        Map<String, String> files = new LinkedHashMap<>();

        // 1. pyproject.toml
        files.put("pyproject.toml", """
                [build-system]
                requires = ["setuptools>=68"]
                build-backend = "setuptools.build_meta"

                [project]
                name = "%s"
                version = "1.0.0"
                description = "Auto-generated Ontology SDK for %s (%s)"
                requires-python = ">=3.10"
                dependencies = ["httpx>=0.27.0"]
                """.formatted(pkgName.replace("_", "-"), ont.get("name"), code));

        // 2. objects.py
        StringBuilder objPy = new StringBuilder();
        objPy.append("from __future__ import annotations\nfrom dataclasses import dataclass, field\nfrom typing import Any, Dict, List, Optional\n\n");
        List<String> exportedClasses = new ArrayList<>();
        for (Map<String, Object> ot : objTypes) {
            String clsName = toPascalCase(String.valueOf(ot.get("api_name")));
            exportedClasses.add(clsName);
            objPy.append("@dataclass\nclass ").append(clsName).append(":\n");
            objPy.append("    \"\"\"").append(ot.get("display_name")).append(" (").append(ot.get("category")).append(")\"\"\"\n");
            objPy.append("    __object_type__ = \"").append(ot.get("api_name")).append("\"\n");
            objPy.append("    __pk_field__ = \"").append(ot.get("pk_property")).append("\"\n");
            objPy.append("    pk_value: str = \"\"\n");
            objPy.append("    title: str = \"\"\n");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> props = (List<Map<String, Object>>) ot.get("properties");
            for (Map<String, Object> p : props) {
                String pName = safeIdent(String.valueOf(p.get("apiName")));
                if ("pk_value".equals(pName) || "title".equals(pName)) continue;
                String pyType = mapToPyType(String.valueOf(p.getOrDefault("dataType", "STRING")));
                objPy.append("    ").append(pName).append(": Optional[").append(pyType).append("] = None\n");
            }
            objPy.append("    tags: List[str] = field(default_factory=list)\n\n");
            objPy.append("    def to_props(self) -> Dict[str, Any]:\n");
            objPy.append("        return {k: v for k, v in self.__dict__.items() if not k.startswith('_') and k not in ('pk_value', 'title', 'tags') and v is not None}\n\n");
        }
        files.put(pkgName + "/objects.py", objPy.toString());

        // 3. links.py
        StringBuilder linkPy = new StringBuilder();
        linkPy.append("from __future__ import annotations\nfrom dataclasses import dataclass, field\nfrom typing import Any, Dict, Optional\n\n");
        for (Map<String, Object> lt : linkTypes) {
            String clsName = toPascalCase(String.valueOf(lt.get("api_name"))) + "Link";
            exportedClasses.add(clsName);
            linkPy.append("@dataclass\nclass ").append(clsName).append(":\n");
            linkPy.append("    \"\"\"").append(lt.get("display_name")).append(": ")
                    .append(lt.get("source_api_name")).append(" -> ").append(lt.get("target_api_name")).append("\"\"\"\n");
            linkPy.append("    __link_type__ = \"").append(lt.get("api_name")).append("\"\n");
            linkPy.append("    pk_value: str = \"\"\n");
            linkPy.append("    source_pk: str = \"\"\n");
            linkPy.append("    target_pk: str = \"\"\n");
            linkPy.append("    props: Dict[str, Any] = field(default_factory=dict)\n\n");
        }
        files.put(pkgName + "/links.py", linkPy.toString());

        // 4. query.py
        files.put(pkgName + "/query.py", """
                from __future__ import annotations
                from typing import Any, Dict, List, Optional


                class Q:
                    \"\"\"多级嵌套布尔过滤表达式，支持 & (AND) 与 | (OR) 组合\"\"\"
                    def __init__(self, field: Optional[str] = None, op: str = "eq", value: Any = None,
                                 logic: Optional[str] = None, conditions: Optional[List["Q"]] = None):
                        self.field = field
                        self.op = op
                        self.value = value
                        self.logic = logic
                        self.conditions = conditions or []

                    def __and__(self, other: "Q") -> "Q":
                        return Q(logic="AND", conditions=[self, other])

                    def __or__(self, other: "Q") -> "Q":
                        return Q(logic="OR", conditions=[self, other])

                    def to_dict(self) -> Dict[str, Any]:
                        if self.logic:
                            return {"logic": self.logic, "conditions": [c.to_dict() for c in self.conditions]}
                        return {"field": self.field, "op": self.op, "value": self.value}


                class ObjectSet:
                    def __init__(self, client: Any, object_type: str, cls: type):
                        self._client = client
                        self._object_type = object_type
                        self._cls = cls
                        self._filter: Optional[Q] = None
                        self._keyword: Optional[str] = None
                        self._limit: int = 50
                        self._offset: int = 0
                        self._order_by: Optional[str] = None
                        self._order_dir: str = "DESC"

                    def _clone(self) -> "ObjectSet":
                        c = ObjectSet(self._client, self._object_type, self._cls)
                        c._filter = self._filter
                        c._keyword = self._keyword
                        c._limit = self._limit
                        c._offset = self._offset
                        c._order_by = self._order_by
                        c._order_dir = self._order_dir
                        return c

                    def where(self, condition: Q) -> "ObjectSet":
                        c = self._clone()
                        c._filter = condition if c._filter is None else (c._filter & condition)
                        return c

                    def and_(self, field: str, op: str, value: Any = None) -> "ObjectSet":
                        return self.where(Q(field, op, value))

                    def or_(self, field: str, op: str, value: Any = None) -> "ObjectSet":
                        c = self._clone()
                        q = Q(field, op, value)
                        c._filter = q if c._filter is None else (c._filter | q)
                        return c

                    def search(self, keyword: str) -> "ObjectSet":
                        c = self._clone()
                        c._keyword = keyword
                        return c

                    def limit(self, n: int) -> "ObjectSet":
                        c = self._clone()
                        c._limit = n
                        return c

                    def take(self, n: int) -> "ObjectSet":
                        return self.limit(n)

                    def offset(self, n: int) -> "ObjectSet":
                        c = self._clone()
                        c._offset = n
                        return c

                    def order_by(self, field: str, direction: str = "DESC") -> "ObjectSet":
                        c = self._clone()
                        c._order_by = field
                        c._order_dir = direction
                        return c

                    def fetch(self) -> List[Any]:
                        spec: Dict[str, Any] = {"limit": self._limit, "offset": self._offset}
                        if self._filter:
                            spec["filter"] = self._filter.to_dict()
                        if self._keyword:
                            spec["keyword"] = self._keyword
                        if self._order_by:
                            spec["orderBy"] = self._order_by
                            spec["orderDir"] = self._order_dir
                        data = self._client._post(f"/internal/osdk/{self._client.ontology_code}/objects/{self._object_type}/query", spec)
                        return [self._client._hydrate(self._cls, r) for r in data.get("records", [])]

                    def aggregate(self, field: str) -> Dict[str, Any]:
                        spec: Dict[str, Any] = {"limit": 1, "offset": 0, "aggregations": [{"field": field}]}
                        if self._filter:
                            spec["filter"] = self._filter.to_dict()
                        data = self._client._post(f"/internal/osdk/{self._client.ontology_code}/objects/{self._object_type}/query", spec)
                        return data.get("aggregations", {}).get(field, {})

                    def get(self, pk_value: str) -> Any:
                        data = self._client._get(f"/internal/osdk/{self._client.ontology_code}/objects/{self._object_type}/{pk_value}")
                        return self._client._hydrate(self._cls, data)

                    def create(self, obj: Any) -> Dict[str, Any]:
                        payload = {"pkValue": obj.pk_value or obj.to_props().get(obj.__pk_field__), "title": obj.title, "props": obj.to_props(), "tags": obj.tags}
                        return self._client._post(f"/internal/osdk/{self._client.ontology_code}/objects/{self._object_type}", payload)

                    def update(self, obj: Any) -> Dict[str, Any]:
                        pk = obj.pk_value or obj.to_props().get(obj.__pk_field__)
                        payload = {"title": obj.title, "props": obj.to_props(), "tags": obj.tags}
                        return self._client._put(f"/internal/osdk/{self._client.ontology_code}/objects/{self._object_type}/{pk}", payload)

                    def delete(self, pk_value: str) -> None:
                        self._client._delete(f"/internal/osdk/{self._client.ontology_code}/objects/{self._object_type}/{pk_value}")
                """);

        // 5. unit_of_work.py
        files.put(pkgName + "/unit_of_work.py", """
                from __future__ import annotations
                from typing import Any, Dict, List


                class UnitOfWork:
                    \"\"\"声明式本地变更容器：在显式 commit() 前变更仅暂存本地，提交后原子批量落库并返回所有回执\"\"\"
                    def __init__(self, client: Any):
                        self._client = client
                        self._ops: List[Dict[str, Any]] = []

                    def create(self, obj: Any) -> "UnitOfWork":
                        pk = obj.pk_value or obj.to_props().get(obj.__pk_field__)
                        self._ops.append({"op": "CREATE_OBJECT", "objectType": obj.__object_type__, "pkValue": pk, "title": obj.title or pk, "props": obj.to_props(), "tags": obj.tags})
                        return self

                    def update(self, obj: Any) -> "UnitOfWork":
                        pk = obj.pk_value or obj.to_props().get(obj.__pk_field__)
                        self._ops.append({"op": "UPDATE_OBJECT", "objectType": obj.__object_type__, "pkValue": pk, "title": obj.title, "props": obj.to_props(), "tags": obj.tags})
                        return self

                    def upsert(self, obj: Any) -> "UnitOfWork":
                        pk = obj.pk_value or obj.to_props().get(obj.__pk_field__)
                        self._ops.append({"op": "UPSERT_OBJECT", "objectType": obj.__object_type__, "pkValue": pk, "title": obj.title or pk, "props": obj.to_props(), "tags": obj.tags})
                        return self

                    def delete(self, cls_or_type: Any, pk_value: str) -> "UnitOfWork":
                        t_name = cls_or_type if isinstance(cls_or_type, str) else getattr(cls_or_type, "__object_type__", str(cls_or_type))
                        self._ops.append({"op": "DELETE_OBJECT", "objectType": t_name, "pkValue": pk_value})
                        return self

                    def pending_count(self) -> int:
                        return len(self._ops)

                    def commit(self) -> Dict[str, Any]:
                        res = self._client._post(f"/internal/osdk/{self._client.ontology_code}/unit-of-work", {"operations": self._ops})
                        self._ops.clear()
                        return res
                """);

        // 6. client.py
        files.put(pkgName + "/client.py", """
                from __future__ import annotations
                import os
                from dataclasses import fields, make_dataclass, field
                from types import SimpleNamespace
                from typing import Any, Dict, List, Optional
                import httpx
                from .query import ObjectSet
                from .unit_of_work import UnitOfWork


                class OntologyClient:
                    \"\"\"动态本体 OSDK 客户端：支持内部环境无参初始化与动态切换业务本体\"\"\"
                    def __init__(self, ontology_code: Optional[str] = None, base_url: Optional[str] = None, internal_token: Optional[str] = None):
                        self.base_url = (base_url or os.getenv("CORE_SERVICE_URL", "http://127.0.0.1:18081")).rstrip("/")
                        self.internal_token = internal_token or os.getenv("INTERNAL_TOKEN", "dc-internal-secret-2026")
                        self._http = httpx.Client(timeout=20.0, headers={"X-Internal-Token": self.internal_token})
                        self.ontology_code = ontology_code or os.getenv("ONTOLOGY_CODE", "%s")
                        self.objects = SimpleNamespace()
                        self.links = SimpleNamespace()
                        self.actions = SimpleNamespace()
                        self.functions = SimpleNamespace()
                        self._bind_ontology(self.ontology_code)

                    def switch_ontology(self, ontology_code: str) -> "OntologyClient":
                        self.ontology_code = ontology_code
                        self._bind_ontology(ontology_code)
                        return self

                    def batch(self) -> UnitOfWork:
                        return UnitOfWork(self)

                    def _bind_ontology(self, code: str) -> None:
                        meta = self._get(f"/internal/osdk/meta/{code}")
                        self.ontology_code = meta["ontology"]["code"]
                        self.objects = SimpleNamespace()
                        self.links = SimpleNamespace()
                        self.actions = SimpleNamespace()
                        self.functions = SimpleNamespace()
                        for ot in meta.get("objectTypes", []):
                            api = ot["api_name"]
                            prop_fields = [("pk_value", str, ""), ("title", str, ""), ("tags", List[str], field(default_factory=list))]
                            for p in ot.get("properties", []):
                                pn = p["apiName"]
                                if pn not in ("pk_value", "title", "tags"):
                                    prop_fields.append((pn, Any, None))
                            cls = make_dataclass(api, prop_fields, namespace={
                                "__object_type__": api,
                                "__pk_field__": ot.get("pk_property", "id"),
                                "to_props": lambda self: {k: v for k, v in self.__dict__.items() if not k.startswith("_") and k not in ("pk_value", "title", "tags") and v is not None}
                            })
                            setattr(self.objects, api, ObjectSet(self, api, cls))
                        for lt in meta.get("linkTypes", []):
                            lapi = lt["api_name"]
                            setattr(self.links, lapi, lambda limit=50, offset=0, _l=lapi: self._get(f"/internal/osdk/{self.ontology_code}/links/{_l}?limit={limit}&offset={offset}"))
                        for act in meta.get("actions", []):
                            acode = act["code"]
                            setattr(self.actions, acode, lambda _c=acode, **kwargs: self._post(f"/internal/osdk/{self.ontology_code}/actions/{_c}", kwargs))
                        for fn in meta.get("functions", []):
                            fcode = fn["code"]
                            setattr(self.functions, fcode, lambda _c=fcode, **kwargs: self._post(f"/internal/osdk/{self.ontology_code}/functions/{_c}", kwargs))

                    def _hydrate(self, cls: type, row: Dict[str, Any]) -> Any:
                        valid_keys = {f.name for f in fields(cls)}
                        kwargs: Dict[str, Any] = {"pk_value": row.get("pk_value", ""), "title": row.get("title", ""), "tags": row.get("tags", [])}
                        for k, v in (row.get("props") or {}).items():
                            if k in valid_keys:
                                kwargs[k] = v
                        return cls(**kwargs)

                    def _get(self, path: str) -> Any:
                        r = self._http.get(self.base_url + path)
                        r.raise_for_status()
                        return r.json().get("data")

                    def _post(self, path: str, body: Any) -> Any:
                        r = self._http.post(self.base_url + path, json=body)
                        r.raise_for_status()
                        return r.json().get("data")

                    def _put(self, path: str, body: Any) -> Any:
                        r = self._http.put(self.base_url + path, json=body)
                        r.raise_for_status()
                        return r.json().get("data")

                    def _delete(self, path: str) -> None:
                        r = self._http.delete(self.base_url + path)
                        r.raise_for_status()
                """.formatted(code));

        // 7. __init__.py (支持全量导入与按需导入)
        StringBuilder initPy = new StringBuilder();
        initPy.append("from .client import OntologyClient\n");
        initPy.append("from .query import Q, ObjectSet\n");
        initPy.append("from .unit_of_work import UnitOfWork\n");
        initPy.append("from .objects import *\n");
        initPy.append("from .links import *\n\n");
        List<String> allExports = new ArrayList<>(List.of("OntologyClient", "Q", "ObjectSet", "UnitOfWork"));
        allExports.addAll(exportedClasses);
        initPy.append("__all__ = [\n");
        for (String sym : allExports) {
            initPy.append("    \"").append(sym).append("\",\n");
        }
        initPy.append("]\n");
        files.put(pkgName + "/__init__.py", initPy.toString());

        return files;
    }

    public byte[] generateOsdkZip(Long ontologyId) {
        Map<String, String> files = generateOsdkFiles(ontologyId);
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
             ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            for (Map.Entry<String, String> e : files.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
            zos.finish();
            return baos.toByteArray();
        } catch (Exception e) {
            throw new BusinessException("打包 OSDK 失败: " + e.getMessage());
        }
    }

    public Map<String, Object> runOsdkSandbox(Long ontologyId, String code) {
        Map<String, Object> ont = resolveOntology(String.valueOf(ontologyId));
        String ontCode = String.valueOf(ont.get("code"));
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(pythonServiceUrl + "/internal/osdk/sandbox"))
                    .header("Content-Type", "application/json")
                    .header("X-Internal-Token", internalToken)
                    .timeout(Duration.ofSeconds(25))
                    .POST(HttpRequest.BodyPublishers.ofString(toJson(Map.of("ontology_code", ontCode, "code", code))))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 400) {
                throw new BusinessException("OSDK 沙箱运行失败: " + resp.body());
            }
            return objectMapper.readValue(resp.body(), new TypeReference<>() {});
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("调用 OSDK 沙箱失败: " + e.getMessage());
        }
    }

    private String toPascalCase(String s) {
        if (s == null || s.isBlank()) return "Obj";
        String[] parts = s.split("[^a-zA-Z0-9]+");
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (!p.isEmpty()) {
                sb.append(Character.toUpperCase(p.charAt(0))).append(p.substring(1));
            }
        }
        return sb.isEmpty() ? "Obj" : sb.toString();
    }

    private String mapToPyType(String dataType) {
        return switch (dataType.toUpperCase()) {
            case "INT", "INTEGER", "LONG", "BIGINT" -> "int";
            case "DOUBLE", "FLOAT", "DECIMAL", "NUMBER" -> "float";
            case "BOOLEAN", "BOOL" -> "bool";
            case "JSON", "OBJECT" -> "Dict[str, Any]";
            case "ARRAY", "LIST" -> "List[Any]";
            default -> "str";
        };
    }

    private String safeIdent(String s) {
        return s == null ? "" : s.replaceAll("[^a-zA-Z0-9_]", "");
    }

    private String toJson(Object o) {
        try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "{}"; }
    }

    private Map<String, Object> parseMap(Object o) {
        if (o == null) return new LinkedHashMap<>();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return new LinkedHashMap<>(); }
    }

    private List<Map<String, Object>> parseList(Object o) {
        if (o == null) return List.of();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); }
    }

    private List<String> parseStringList(Object o) {
        if (o == null) return List.of();
        try { return objectMapper.readValue(o.toString(), new TypeReference<>() {}); } catch (Exception e) { return List.of(); }
    }

    private Map<String, Object> castMap(Map<?, ?> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }
}
