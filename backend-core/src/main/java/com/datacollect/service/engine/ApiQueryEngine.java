package com.datacollect.service.engine;

import com.datacollect.common.BusinessException;
import com.datacollect.datasource.DataSourceConfigDto;
import com.datacollect.datasource.DataSourceService;
import com.datacollect.quality.engine.DqSqlDialect;
import com.datacollect.quality.engine.SqlSafetyChecker;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 数据服务只读参数化查询引擎（支持向导单表模式 + SQL 模板模式 + 多方言分页排序）
 */
@Component
public class ApiQueryEngine {
    private static final Pattern SAFE_IDENT = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*$");
    private static final Pattern OPTIONAL_BLOCK = Pattern.compile("/\\*\\[(.*?)\\]\\*/", Pattern.DOTALL);
    private static final Pattern NAMED_PARAM = Pattern.compile("#\\{\\s*([a-zA-Z_][a-zA-Z0-9_]*)\\s*}");

    private final DataSourceService dataSourceService;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbc;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public ApiQueryEngine(DataSourceService dataSourceService, ObjectMapper objectMapper) {
        this(dataSourceService, objectMapper, null);
    }

    @Autowired
    public ApiQueryEngine(DataSourceService dataSourceService, ObjectMapper objectMapper, JdbcTemplate jdbc) {
        this.dataSourceService = dataSourceService;
        this.objectMapper = objectMapper;
        this.jdbc = jdbc;
    }

    public record CompiledQuery(
            String countSql,
            String dataSql,
            List<Object> countParams,
            List<Object> dataParams,
            int page,
            int pageSize
    ) {}

    public record QueryExecutionResult(
            List<Map<String, Object>> records,
            long total,
            int page,
            int pageSize,
            boolean hasMore,
            String executedSql,
            long latencyMs
    ) {}

    @SuppressWarnings("unchecked")
    public QueryExecutionResult execute(Map<String, Object> svc, Map<String, String> queryParams) {
        long t0 = System.currentTimeMillis();
        Long dsId = svc.get("datasource_id") != null ? ((Number) svc.get("datasource_id")).longValue() : null;
        if (dsId == null) {
            throw new BusinessException("该数据服务关联的资源未绑定数据源");
        }
        DataSourceConfigDto.ConnInfo connInfo = dataSourceService.getConnInfo(dsId);
        String apiMode = String.valueOf(svc.getOrDefault("api_mode", "WIZARD")).toUpperCase(Locale.ROOT);
        String dsType = connInfo.dsType() != null ? connInfo.dsType().toUpperCase(Locale.ROOT) : "";
        int timeoutSec = intOrDefault(svc.get("timeout_sec"), 30);

        if ("ES_TEMPLATE".equals(apiMode) || "ES".equals(dsType) || "ELASTICSEARCH".equals(dsType)) {
            return executeEsTemplate(svc, connInfo, queryParams, timeoutSec, t0);
        }

        DqSqlDialect dialect = resolveDialectSafe(connInfo.dsType());

        CompiledQuery compiled = compile(svc, queryParams, dialect);

        long total = 0L;
        Map<String, Object> countRes = dataSourceService.executeParameterizedQuery(dsId, compiled.countSql(), compiled.countParams(), timeoutSec);
        List<Map<String, Object>> countRows = (List<Map<String, Object>>) countRes.getOrDefault("rows", List.of());
        if (!countRows.isEmpty()) {
            Object v = countRows.get(0).values().iterator().next();
            if (v instanceof Number n) {
                total = n.longValue();
            } else if (v != null) {
                total = Long.parseLong(v.toString());
            }
        }

        Map<String, Object> dataRes = dataSourceService.executeParameterizedQuery(dsId, compiled.dataSql(), compiled.dataParams(), timeoutSec);
        List<Map<String, Object>> records = new ArrayList<>((List<Map<String, Object>>) dataRes.getOrDefault("rows", List.of()));
        boolean hasMore = ((long) compiled.page() * compiled.pageSize()) < total;
        long latency = System.currentTimeMillis() - t0;
        return new QueryExecutionResult(records, total, compiled.page(), compiled.pageSize(), hasMore, compiled.dataSql(), latency);
    }

    @SuppressWarnings("unchecked")
    private QueryExecutionResult executeEsTemplate(
            Map<String, Object> svc,
            DataSourceConfigDto.ConnInfo connInfo,
            Map<String, String> queryParams,
            int timeoutSec,
            long t0) {
        Map<String, String> safeParams = queryParams != null ? queryParams : Map.of();
        int maxPageSize = Math.min(Math.max(intOrDefault(svc.get("max_page_size"), 100), 1), 1000);
        int page = Math.max(parseInt(safeParams.get("page"), 1), 1);
        int requestedSize = safeParams.containsKey("pageSize")
                ? parseInt(safeParams.get("pageSize"), 20)
                : parseInt(safeParams.get("limit"), 20);
        int pageSize = Math.min(Math.max(requestedSize, 1), maxPageSize);
        int from = (page - 1) * pageSize;

        String rawTemplate = str(svc.get("sql_template"));
        if (rawTemplate.isBlank()) {
            throw new BusinessException("ES_TEMPLATE 模式必须提供查询 DSL 模板 (sql_template)");
        }

        // 1. 解析入参（合并默认值并校验必填）
        List<Map<String, Object>> paramDefs = parseListOfMaps(svc.get("req_params_json"));
        Map<String, String> resolved = new HashMap<>();
        for (Map<String, Object> pd : paramDefs) {
            String pName = str(pd.get("name"));
            boolean required = Boolean.TRUE.equals(pd.get("required")) || Boolean.FALSE.equals(pd.get("nullable"));
            String defVal = pd.get("defaultVal") != null ? pd.get("defaultVal").toString() : "";
            String v = safeParams.get(pName);
            if (v == null || v.isBlank()) v = defVal;
            if ((v == null || v.isBlank()) && required) {
                throw new BusinessException(400, "缺少必填参数: " + pName);
            }
            if (v != null && !v.isBlank()) {
                resolved.put(pName, v.trim());
            }
        }
        for (var e : safeParams.entrySet()) {
            if (!resolved.containsKey(e.getKey()) && e.getValue() != null && !e.getValue().isBlank()) {
                resolved.put(e.getKey(), e.getValue().trim());
            }
        }

        // 派生辅助变量：分页、小写关键词与 sourceMode 复合过滤数组
        Set<String> rawJsonParams = new HashSet<>(Set.of("from", "size", "sourceModesJson"));
        resolved.put("from", String.valueOf(from));
        resolved.put("size", String.valueOf(pageSize));
        if (resolved.containsKey("q")) {
            resolved.put("qLower", resolved.get("q").toLowerCase(Locale.ROOT));
        }
        String srcMode = resolved.getOrDefault("sourceMode", "").toLowerCase(Locale.ROOT);
        switch (srcMode) {
            case "fused" -> resolved.put("sourceModesJson", "[\"fused\"]");
            case "geonames" -> resolved.put("sourceModesJson", "[\"geonames\",\"fused\"]");
            case "osm" -> resolved.put("sourceModesJson", "[\"osm\",\"fused\"]");
            case "manual" -> resolved.put("sourceModesJson", "[\"manual\"]");
            default -> resolved.remove("sourceModesJson");
        }

        // 2. 展开可选条件块 /*[ ... ]*/
        StringBuilder expanded = new StringBuilder();
        Matcher blockMatcher = OPTIONAL_BLOCK.matcher(rawTemplate);
        while (blockMatcher.find()) {
            String inner = blockMatcher.group(1);
            Matcher pm = NAMED_PARAM.matcher(inner);
            boolean allPresent = true;
            boolean hasAny = false;
            while (pm.find()) {
                hasAny = true;
                if (!resolved.containsKey(pm.group(1))) {
                    allPresent = false;
                    break;
                }
            }
            blockMatcher.appendReplacement(expanded, Matcher.quoteReplacement((hasAny && allPresent) ? inner : ""));
        }
        blockMatcher.appendTail(expanded);

        // 3. 安全替换 #{param}
        StringBuilder dslBuilder = new StringBuilder();
        Matcher paramMatcher = NAMED_PARAM.matcher(expanded.toString());
        while (paramMatcher.find()) {
            String name = paramMatcher.group(1);
            String val = resolved.get(name);
            if (val == null) {
                throw new BusinessException(400, "ES 模板缺少必要参数: " + name);
            }
            String replacement = rawJsonParams.contains(name) ? val : escapeJsonStringInner(val);
            paramMatcher.appendReplacement(dslBuilder, Matcher.quoteReplacement(replacement));
        }
        paramMatcher.appendTail(dslBuilder);
        String dslJson = dslBuilder.toString().trim();

        // 4. 动态解析索引指针宏 (@ACTIVE_PLACE_ES_INDEX -> dws_place_publication_state.active_es_index)
        String indexName = resolveEsIndexName(str(svc.get("table_name")));
        String host = connInfo.host() != null && !connInfo.host().isBlank() ? connInfo.host() : "elasticsearch";
        int port = connInfo.port() != null && connInfo.port() > 0 ? connInfo.port() : 9200;
        String url = "http://" + host + ":" + port + "/" + indexName + "/_search";

        try {
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(Math.max(timeoutSec, 5)))
                    .POST(HttpRequest.BodyPublishers.ofString(dslJson));
            if (connInfo.username() != null && !connInfo.username().isBlank()) {
                String auth = connInfo.username() + ":" + (connInfo.plainPassword() != null ? connInfo.plainPassword() : "");
                reqBuilder.header("Authorization", "Basic " + Base64.getEncoder().encodeToString(auth.getBytes(StandardCharsets.UTF_8)));
            }
            HttpResponse<String> resp = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 300) {
                throw new BusinessException("Elasticsearch 查询失败 (HTTP " + resp.statusCode() + "): " + resp.body());
            }
            JsonNode root = objectMapper.readTree(resp.body());
            JsonNode hitsNode = root.path("hits");
            long total = hitsNode.path("total").isObject()
                    ? hitsNode.path("total").path("value").asLong(0L)
                    : hitsNode.path("total").asLong(0L);
            List<Map<String, Object>> records = new ArrayList<>();
            for (JsonNode hit : hitsNode.path("hits")) {
                Map<String, Object> src = objectMapper.convertValue(hit.path("_source"), new TypeReference<LinkedHashMap<String, Object>>() {});
                if (src != null) {
                    if (!src.containsKey("id") && hit.has("_id")) {
                        src.put("id", hit.get("_id").asText());
                    }
                    records.add(src);
                }
            }
            boolean hasMore = ((long) page * pageSize) < total;
            return new QueryExecutionResult(records, total, page, pageSize, hasMore, dslJson, System.currentTimeMillis() - t0);
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            throw new BusinessException("调用 Elasticsearch 检索失败: " + e.getMessage());
        }
    }

    private String resolveEsIndexName(String configured) {
        if ("@ACTIVE_PLACE_ES_INDEX".equalsIgnoreCase(configured)) {
            try {
                String active = jdbc.queryForObject(
                        "SELECT active_es_index FROM dws_place_publication_state WHERE singleton_id = 1", String.class);
                if (active != null && !active.isBlank()) {
                    return active.trim();
                }
            } catch (Exception ignored) {}
            return "place-fused-search";
        }
        if (configured == null || configured.isBlank()) {
            throw new BusinessException("ES_TEMPLATE 服务未配置目标索引或指针宏");
        }
        return configured.trim();
    }

    private String escapeJsonStringInner(String raw) {
        try {
            String quoted = objectMapper.writeValueAsString(raw);
            return quoted.substring(1, quoted.length() - 1);
        } catch (Exception e) {
            return raw.replace("\\", "\\\\").replace("\"", "\\\"");
        }
    }

    /**
     * 编译向导或 SQL 模板为可执行的 COUNT + 分页数据 SQL 与参数列表（便于单元测试与调试预览）
     */
    public CompiledQuery compile(Map<String, Object> svc, Map<String, String> queryParams, DqSqlDialect dialect) {
        Map<String, String> safeParams = queryParams != null ? queryParams : Map.of();
        int maxPageSize = Math.min(Math.max(intOrDefault(svc.get("max_page_size"), 1000), 1), 5000);
        int page = Math.max(parseInt(safeParams.get("page"), 1), 1);
        int requestedSize = safeParams.containsKey("pageSize")
                ? parseInt(safeParams.get("pageSize"), 20)
                : parseInt(safeParams.get("limit"), 100);
        int pageSize = Math.min(Math.max(requestedSize, 1), maxPageSize);

        String apiMode = String.valueOf(svc.getOrDefault("api_mode", "WIZARD")).toUpperCase(Locale.ROOT);
        if ("SQL".equals(apiMode)) {
            return compileSqlTemplate(svc, safeParams, dialect, page, pageSize);
        }
        return compileWizard(svc, safeParams, dialect, page, pageSize);
    }

    // 推送使用同一查询的单个结果集，避免无固定排序时分页重读或漏读。
    public CompiledQuery compileForPush(Map<String, Object> svc, DqSqlDialect dialect) {
        return "SQL".equalsIgnoreCase(String.valueOf(svc.get("api_mode")))
                ? compileSqlTemplate(svc, Map.of(), dialect, 1, 0)
                : compileWizard(svc, Map.of(), dialect, 1, 0);
    }

    private CompiledQuery compileWizard(Map<String, Object> svc, Map<String, String> queryParams,
                                        DqSqlDialect dialect, int page, int pageSize) {
        String tbl = String.valueOf(svc.get("table_name"));
        String quotedTbl = dialect.quoteTable(tbl);

        List<Map<String, Object>> paramDefs = parseListOfMaps(svc.get("req_params_json"));
        String selectCols = buildSelectClause(svc.get("resp_fields_json"), dialect);

        List<String> wheres = new ArrayList<>();
        List<Object> params = new ArrayList<>();

        for (Map<String, Object> pd : paramDefs) {
            String pName = str(pd.get("name"));
            String field = str(pd.getOrDefault("field", pName));
            String op = str(pd.getOrDefault("op", "EQ")).toUpperCase(Locale.ROOT);
            String dataType = str(pd.getOrDefault("dataType", "STRING")).toUpperCase(Locale.ROOT);
            boolean multi = Boolean.TRUE.equals(pd.get("multiValue"));
            boolean required = Boolean.TRUE.equals(pd.get("required")) || Boolean.FALSE.equals(pd.get("nullable"));
            String defVal = pd.get("defaultVal") != null ? pd.get("defaultVal").toString() : "";

            String rawVal = queryParams.get(pName);
            if (rawVal == null || rawVal.isBlank()) {
                rawVal = defVal;
            }
            if (rawVal == null || rawVal.isBlank()) {
                if (required) {
                    throw new BusinessException(400, "缺少必填参数: " + pName);
                }
                continue;
            }
            if (!isSafeIdent(field)) {
                throw new BusinessException("非法查询字段: " + field);
            }
            String qField = dialect.quoteIdent(field);

            if ("IN".equals(op) || (multi && rawVal.contains(","))) {
                String[] parts = Arrays.stream(rawVal.split(","))
                        .map(String::trim).filter(s -> !s.isEmpty()).toArray(String[]::new);
                if (parts.length == 0) continue;
                String placeholders = String.join(", ", Collections.nCopies(parts.length, "?"));
                if ("STRING".equals(dataType)) {
                    wheres.add(dialect.castToVarchar(qField) + " IN (" + placeholders + ")");
                    for (String part : parts) params.add(part);
                } else {
                    wheres.add(qField + " IN (" + placeholders + ")");
                    for (String part : parts) params.add(convertValue(part, dataType, pName));
                }
            } else if ("BETWEEN".equals(op)) {
                String[] parts = rawVal.split(",");
                if (parts.length != 2) {
                    throw new BusinessException(400, "参数 " + pName + " 为 BETWEEN 范围查询，请使用逗号分隔起止值");
                }
                wheres.add(qField + " BETWEEN ? AND ?");
                params.add(convertValue(parts[0].trim(), dataType, pName));
                params.add(convertValue(parts[1].trim(), dataType, pName));
            } else {
                String normalizedOp = switch (op) {
                    case "!=", "<>" -> "NE";
                    case ">" -> "GT";
                    case ">=" -> "GTE";
                    case "<" -> "LT";
                    case "<=" -> "LTE";
                    case "=" -> "EQ";
                    default -> op;
                };
                switch (normalizedOp) {
                    case "NE" -> {
                        if ("STRING".equals(dataType)) {
                            wheres.add(dialect.castToVarchar(qField) + " <> ?");
                            params.add(rawVal);
                        } else {
                            wheres.add(qField + " <> ?");
                            params.add(convertValue(rawVal, dataType, pName));
                        }
                    }
                    case "LIKE" -> {
                        wheres.add(dialect.castToVarchar(qField) + " LIKE ?");
                        params.add("%" + rawVal + "%");
                    }
                    case "PREFIX_LIKE" -> {
                        wheres.add(dialect.castToVarchar(qField) + " LIKE ?");
                        params.add(rawVal + "%");
                    }
                    case "GT" -> {
                        wheres.add(qField + " > ?");
                        params.add(convertComparable(rawVal, dataType, pName));
                    }
                    case "GTE" -> {
                        wheres.add(qField + " >= ?");
                        params.add(convertComparable(rawVal, dataType, pName));
                    }
                    case "LT" -> {
                        wheres.add(qField + " < ?");
                        params.add(convertComparable(rawVal, dataType, pName));
                    }
                    case "LTE" -> {
                        wheres.add(qField + " <= ?");
                        params.add(convertComparable(rawVal, dataType, pName));
                    }
                    default -> {
                        if ("STRING".equals(dataType)) {
                            wheres.add(dialect.castToVarchar(qField) + " = ?");
                            params.add(rawVal);
                        } else {
                            wheres.add(qField + " = ?");
                            params.add(convertValue(rawVal, dataType, pName));
                        }
                    }
                }
            }
        }

        String whereClause = wheres.isEmpty() ? "" : " WHERE " + String.join(" AND ", wheres);
        String orderClause = buildOrderClause(svc.get("order_by_json"), queryParams, dialect);

        String countSql = "SELECT COUNT(*) AS cnt FROM " + quotedTbl + whereClause;
        String baseDataSql = "SELECT " + selectCols + " FROM " + quotedTbl + whereClause + orderClause;
        String pagedDataSql = appendPagination(baseDataSql, dialect, page, pageSize);

        return new CompiledQuery(countSql, pagedDataSql, List.copyOf(params), List.copyOf(params), page, pageSize);
    }

    private CompiledQuery compileSqlTemplate(Map<String, Object> svc, Map<String, String> queryParams,
                                             DqSqlDialect dialect, int page, int pageSize) {
        String rawTemplate = str(svc.get("sql_template"));
        if (rawTemplate.isBlank()) {
            throw new BusinessException("SQL 模板模式必须提供 sqlTemplate");
        }

        List<Map<String, Object>> paramDefs = parseListOfMaps(svc.get("req_params_json"));
        Map<String, Map<String, Object>> paramDefMap = new HashMap<>();
        for (Map<String, Object> pd : paramDefs) {
            String pName = str(pd.get("name"));
            if (!pName.isBlank()) {
                paramDefMap.put(pName, pd);
            }
        }

        // 1. 解析入参值（合并默认值并校验必填）
        Map<String, String> resolvedRaw = new HashMap<>();
        for (Map<String, Object> pd : paramDefs) {
            String pName = str(pd.get("name"));
            boolean required = Boolean.TRUE.equals(pd.get("required")) || Boolean.FALSE.equals(pd.get("nullable"));
            String defVal = pd.get("defaultVal") != null ? pd.get("defaultVal").toString() : "";
            String v = queryParams.get(pName);
            if (v == null || v.isBlank()) v = defVal;
            if ((v == null || v.isBlank()) && required) {
                throw new BusinessException(400, "缺少必填参数: " + pName);
            }
            if (v != null && !v.isBlank()) {
                resolvedRaw.put(pName, v);
            }
        }
        // 允许未在 paramDefs 显式声明但直接传入的命名参数
        for (Map.Entry<String, String> e : queryParams.entrySet()) {
            if (!resolvedRaw.containsKey(e.getKey()) && e.getValue() != null && !e.getValue().isBlank()) {
                resolvedRaw.put(e.getKey(), e.getValue());
            }
        }

        // 2. 处理可选动态片段 /*[ AND col = #{param} ]*/
        StringBuilder expanded = new StringBuilder();
        Matcher blockMatcher = OPTIONAL_BLOCK.matcher(rawTemplate);
        while (blockMatcher.find()) {
            String inner = blockMatcher.group(1);
            Matcher pm = NAMED_PARAM.matcher(inner);
            boolean allPresent = true;
            boolean hasAnyParam = false;
            while (pm.find()) {
                hasAnyParam = true;
                String name = pm.group(1);
                if (!resolvedRaw.containsKey(name)) {
                    allPresent = false;
                    break;
                }
            }
            String replacement = (hasAnyParam && allPresent) ? inner : "";
            blockMatcher.appendReplacement(expanded, Matcher.quoteReplacement(replacement));
        }
        blockMatcher.appendTail(expanded);

        // 3. 校验只读安全沙箱（先将 #{param} 临时替换为占位字面量再做词法检查）
        String sqlForSafetyCheck = NAMED_PARAM.matcher(expanded.toString()).replaceAll("''");
        SqlSafetyChecker.validateReadOnlySelect(sqlForSafetyCheck);

        // 4. 编译 #{param} -> ? 并构建有序参数列表
        String trimmedExpanded = expanded.toString().trim();
        if (trimmedExpanded.endsWith(";")) {
            trimmedExpanded = trimmedExpanded.substring(0, trimmedExpanded.length() - 1).trim();
        }
        List<Object> params = new ArrayList<>();
        StringBuilder compiledSql = new StringBuilder();
        Matcher paramMatcher = NAMED_PARAM.matcher(trimmedExpanded);
        while (paramMatcher.find()) {
            String name = paramMatcher.group(1);
            String rawVal = resolvedRaw.get(name);
            if (rawVal == null) {
                throw new BusinessException(400, "SQL 模板缺少必要参数: " + name);
            }
            Map<String, Object> pd = paramDefMap.get(name);
            String dataType = pd != null ? str(pd.getOrDefault("dataType", "STRING")).toUpperCase(Locale.ROOT) : "STRING";
            params.add(convertValue(rawVal, dataType, name));
            paramMatcher.appendReplacement(compiledSql, "?");
        }
        paramMatcher.appendTail(compiledSql);

        String innerSql = compiledSql.toString();
        String countSql = "SELECT COUNT(*) AS cnt FROM (" + innerSql + ") _api_cnt";
        String wrappedDataSql = "SELECT * FROM (" + innerSql + ") _api_page";
        String orderClause = buildOrderClause(svc.get("order_by_json"), queryParams, dialect);
        String pagedDataSql = appendPagination(wrappedDataSql + orderClause, dialect, page, pageSize);

        return new CompiledQuery(countSql, pagedDataSql, List.copyOf(params), List.copyOf(params), page, pageSize);
    }

    @SuppressWarnings("unchecked")
    private String buildSelectClause(Object respFieldsObj, DqSqlDialect dialect) {
        if (respFieldsObj == null) return "*";
        try {
            List<Object> items = objectMapper.readValue(respFieldsObj.toString(), new TypeReference<>() {});
            if (items.isEmpty()) return "*";
            List<String> cols = new ArrayList<>();
            for (Object item : items) {
                if (item instanceof String s && isSafeIdent(s)) {
                    cols.add(dialect.quoteIdent(s));
                } else if (item instanceof Map<?, ?> m) {
                    String field = str(m.get("field"));
                    String alias = str(m.get("alias"));
                    if (!isSafeIdent(field)) continue;
                    if (!alias.isBlank() && isSafeIdent(alias) && !alias.equals(field)) {
                        cols.add(dialect.quoteIdent(field) + " AS " + dialect.quoteIdent(alias));
                    } else {
                        cols.add(dialect.quoteIdent(field));
                    }
                }
            }
            return cols.isEmpty() ? "*" : String.join(", ", cols);
        } catch (Exception e) {
            return "*";
        }
    }

    private String buildOrderClause(Object orderByObj, Map<String, String> queryParams, DqSqlDialect dialect) {
        List<Map<String, Object>> defaults = parseListOfMaps(orderByObj);
        Set<String> allowedSortFields = new LinkedHashSet<>();
        for (Map<String, Object> item : defaults) {
            String f = str(item.get("field"));
            if (isSafeIdent(f)) allowedSortFields.add(f);
        }

        String sortBy = queryParams.get("sortBy");
        String sortOrder = queryParams.getOrDefault("sortOrder", "ASC").toUpperCase(Locale.ROOT);
        if (sortBy != null && !sortBy.isBlank()) {
            if (!isSafeIdent(sortBy)) {
                throw new BusinessException(400, "非法排序字段: " + sortBy);
            }
            if (!allowedSortFields.isEmpty() && !allowedSortFields.contains(sortBy)) {
                throw new BusinessException(400, "字段 " + sortBy + " 不在允许排序白名单中");
            }
            String dir = "DESC".equals(sortOrder) ? "DESC" : "ASC";
            return " ORDER BY " + dialect.quoteIdent(sortBy) + " " + dir;
        }

        if (defaults.isEmpty()) return "";
        List<String> clauses = new ArrayList<>();
        for (Map<String, Object> item : defaults) {
            String f = str(item.get("field"));
            if (!isSafeIdent(f)) continue;
            String dir = "DESC".equalsIgnoreCase(str(item.get("direction"))) ? "DESC" : "ASC";
            clauses.add(dialect.quoteIdent(f) + " " + dir);
        }
        return clauses.isEmpty() ? "" : " ORDER BY " + String.join(", ", clauses);
    }

    private String appendPagination(String baseSql, DqSqlDialect dialect, int page, int pageSize) {
        if (pageSize == 0) return baseSql;
        int offset = (page - 1) * pageSize;
        return switch (dialect) {
            case ORACLE -> baseSql + " OFFSET " + offset + " ROWS FETCH NEXT " + pageSize + " ROWS ONLY";
            case POSTGRESQL, MYSQL, DAMENG, DUCKDB -> baseSql + " LIMIT " + pageSize + " OFFSET " + offset;
        };
    }

    private Object convertComparable(String rawVal, String dataType, String paramName) {
        if (!"STRING".equals(dataType)) {
            return convertValue(rawVal, dataType, paramName);
        }
        try {
            return new BigDecimal(rawVal);
        } catch (NumberFormatException ignored) {
            return rawVal;
        }
    }

    private Object convertValue(String rawVal, String dataType, String paramName) {
        try {
            return switch (dataType) {
                case "INT", "INTEGER", "LONG" -> Long.parseLong(rawVal);
                case "DECIMAL", "NUMBER", "DOUBLE", "FLOAT" -> new BigDecimal(rawVal);
                case "BOOLEAN", "BOOL" -> Boolean.parseBoolean(rawVal);
                case "DATE" -> Date.valueOf(LocalDate.parse(rawVal));
                case "TIMESTAMP", "DATETIME" -> parseTimestamp(rawVal);
                default -> rawVal;
            };
        } catch (Exception e) {
            throw new BusinessException(400, "参数 " + paramName + " 类型格式不合法（期望 " + dataType + "）: " + rawVal);
        }
    }

    private Timestamp parseTimestamp(String raw) {
        try {
            return Timestamp.from(Instant.parse(raw));
        } catch (Exception ignored) {
            String normalized = raw.replace("T", " ");
            if (normalized.length() == 10) normalized += " 00:00:00";
            return Timestamp.valueOf(LocalDateTime.parse(normalized, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        }
    }

    private DqSqlDialect resolveDialectSafe(String dsType) {
        try {
            return DqSqlDialect.fromDsType(dsType);
        } catch (Exception ignored) {
            return DqSqlDialect.POSTGRESQL;
        }
    }

    private List<Map<String, Object>> parseListOfMaps(Object o) {
        if (o == null) return List.of();
        try {
            return objectMapper.readValue(o.toString(), new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private boolean isSafeIdent(String s) {
        return s != null && SAFE_IDENT.matcher(s).matches();
    }

    private String str(Object o) {
        return o == null ? "" : o.toString().trim();
    }

    private int intOrDefault(Object o, int def) {
        if (o instanceof Number n) return n.intValue();
        return parseInt(o != null ? o.toString() : null, def);
    }

    private int parseInt(String s, int def) {
        try {
            return s == null || s.isBlank() ? def : Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }
}
