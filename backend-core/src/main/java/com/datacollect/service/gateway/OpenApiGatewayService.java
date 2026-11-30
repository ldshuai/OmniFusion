package com.datacollect.service.gateway;

import com.datacollect.common.BusinessException;
import com.datacollect.service.engine.ApiQueryEngine;
import com.datacollect.service.engine.DataMaskingEngine;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

/**
 * 轻量内置 Open-API 网关管线：
 * 路由与状态校验 -> 分层鉴权/HMAC防重放 -> IP过滤 -> 订阅授权 -> 滑动窗口QPS限流 & 日配额 -> LRU结果缓存 -> 参数化查询 -> 动态脱敏 -> 审计日志
 */
@Service
public class OpenApiGatewayService {
    private final JdbcTemplate jdbc;
    private final ApiQueryEngine queryEngine;
    private final DataMaskingEngine maskingEngine;
    private final DataServiceAppService appService;
    private final InMemoryGatewayRateLimiter rateLimiter;
    private final InMemoryGatewayResultCache resultCache;

    public OpenApiGatewayService(
            JdbcTemplate jdbc,
            ApiQueryEngine queryEngine,
            DataMaskingEngine maskingEngine,
            DataServiceAppService appService,
            InMemoryGatewayRateLimiter rateLimiter,
            InMemoryGatewayResultCache resultCache) {
        this.jdbc = jdbc;
        this.queryEngine = queryEngine;
        this.maskingEngine = maskingEngine;
        this.appService = appService;
        this.rateLimiter = rateLimiter;
        this.resultCache = resultCache;
    }

    public record GatewayRequest(
            String serviceCode,
            String httpMethod,
            Map<String, String> params,
            String appKey,
            String timestamp,
            String nonce,
            String signature,
            String clientIp
    ) {}

    public Map<String, Object> invoke(GatewayRequest req) {
        long t0 = System.currentTimeMillis();
        Map<String, Object> svc = loadServiceWithResource(req.serviceCode());
        Long svcId = ((Number) svc.get("id")).longValue();
        Long resourceId = svc.get("resource_id") != null ? ((Number) svc.get("resource_id")).longValue() : null;
        String status = str(svc.getOrDefault("status", "PUBLISHED")).toUpperCase(Locale.ROOT);
        boolean enabled = !Boolean.FALSE.equals(svc.get("enabled"));
        int version = intOrDefault(svc.get("current_version"), 1);

        Long appId = null;
        String callerKey = req.appKey() != null && !req.appKey().isBlank() ? req.appKey() : "anonymous";

        try {
            // 1. 状态与下线检查
            if (!enabled || "OFFLINE".equals(status) || "DRAFT".equals(status)) {
                throw new BusinessException(403, "该数据服务未发布或已下线");
            }

            // 2. 分层鉴权 + IP 黑白名单 + 订阅授权
            String authMode = str(svc.getOrDefault("auth_mode", "NONE")).toUpperCase(Locale.ROOT);
            int effectiveQps = intOrDefault(svc.get("qps_limit"), 50);
            int effectiveDailyQuota = Integer.MAX_VALUE;

            if (!"NONE".equals(authMode)) {
                if (req.appKey() == null || req.appKey().isBlank()) {
                    throw new BusinessException(401, "缺少鉴权头 X-App-Key 或 X-API-Key");
                }
                Map<String, Object> app = appService.findByAppKey(req.appKey())
                        .orElseThrow(() -> new BusinessException(401, "无效的 AppKey"));
                if (!"ACTIVE".equalsIgnoreCase(str(app.get("status")))) {
                    throw new BusinessException(403, "应用已被禁用");
                }
                appId = ((Number) app.get("id")).longValue();
                callerKey = str(app.get("app_key"));

                // HMAC-SHA256 签名与防重放
                if ("APP_SIGN".equals(authMode)) {
                    if (!HmacSignVerifier.isTimestampValid(req.timestamp())) {
                        throw new BusinessException(401, "请求时间戳缺失或超出 ±300s 有效窗口");
                    }
                    if (!rateLimiter.checkAndRecordNonce(callerKey, req.nonce())) {
                        throw new BusinessException(401, "检测到重复或无效的 X-Nonce 防重放令牌");
                    }
                    String secret = appService.decryptAppSecret(app);
                    boolean sigOk = HmacSignVerifier.verify(
                            secret, req.httpMethod(), req.serviceCode(), req.params(),
                            req.timestamp(), req.nonce(), req.signature());
                    if (!sigOk) {
                        throw new BusinessException(401, "HMAC-SHA256 签名校验失败");
                    }
                }

                // 3. IP 黑白名单
                if (!appService.isIpAllowed(app, req.clientIp())) {
                    throw new BusinessException(403, "来源 IP 不在应用允许访问范围内: " + req.clientIp());
                }

                // 4. 订阅授权与有效期校验
                List<Map<String, Object>> grants = jdbc.queryForList(
                        "SELECT * FROM data_app_api_grant WHERE app_id = ? AND service_id = ? AND enabled = TRUE",
                        appId, svcId);
                if (grants.isEmpty()) {
                    throw new BusinessException(403, "当前应用尚未获得该数据服务的调用授权，请先在数据门户申请订阅");
                }
                Map<String, Object> grant = grants.get(0);
                Object exp = grant.get("expires_at");
                if (exp instanceof Timestamp ts && ts.toInstant().isBefore(Instant.now())) {
                    throw new BusinessException(403, "该数据服务授权已过期，请在门户续期");
                }
                effectiveQps = Math.min(effectiveQps, intOrDefault(grant.get("qps_limit"), intOrDefault(app.get("default_qps_limit"), 20)));
                effectiveDailyQuota = intOrDefault(grant.get("daily_quota"), intOrDefault(app.get("default_daily_quota"), 10000));
            }

            // 5. QPS 滑动窗口限流与日配额检查
            String rateBucket = (appId != null ? "app:" + appId : "pub") + ":svc:" + svcId;
            if (!rateLimiter.tryAcquireQps(rateBucket, effectiveQps)) {
                throw new BusinessException(429, "触发服务 QPS 限流保护（上限 " + effectiveQps + " 次/秒）");
            }
            if (appId != null && effectiveDailyQuota > 0 && effectiveDailyQuota < Integer.MAX_VALUE) {
                long usedToday = incrementAndGetDailyQuota(appId, svcId);
                if (usedToday > effectiveDailyQuota) {
                    throw new BusinessException(429, "超出当日调用配额（上限 " + effectiveDailyQuota + " 次/日）");
                }
            }

            // 6. 本地内存结果缓存
            int cacheTtl = intOrDefault(svc.get("cache_ttl_sec"), 0);
            String cacheKey = resultCache.buildKey(svcId, version, req.params());
            if (cacheTtl > 0) {
                Optional<Map<String, Object>> cached = resultCache.get(cacheKey);
                if (cached.isPresent()) {
                    long latency = System.currentTimeMillis() - t0;
                    Map<String, Object> hitResp = new LinkedHashMap<>(cached.get());
                    hitResp.put("cacheHit", true);
                    hitResp.put("latencyMs", latency);
                    int rowCnt = hitResp.get("count") instanceof Number n ? n.intValue() : 0;
                    logCall(svcId, req.serviceCode(), appId, callerKey, req.clientIp(), req.httpMethod(),
                            digestParams(req.params()), 200, latency, rowCnt, true, null, null);
                    return hitResp;
                }
            }

            // 7. 参数化 SQL 查询执行
            ApiQueryEngine.QueryExecutionResult exec = queryEngine.execute(svc, req.params());

            // 8. 全链路动态字段脱敏
            Map<String, String> resourceDefaults = loadResourceMaskDefaults(resourceId);
            List<DataMaskingEngine.MaskRule> apiRules = maskingEngine.parseRules(svc.get("masking_json"));
            Map<String, DataMaskingEngine.MaskRule> mergedRules = maskingEngine.mergeRules(resourceDefaults, apiRules);
            List<Map<String, Object>> maskedRecords = maskingEngine.maskRecords(exec.records(), mergedRules);

            long latency = System.currentTimeMillis() - t0;
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("serviceCode", req.serviceCode());
            result.put("serviceName", svc.get("name"));
            result.put("version", version);
            result.put("deprecated", "DEPRECATED".equals(status));
            result.put("cacheHit", false);
            result.put("latencyMs", latency);
            result.put("page", exec.page());
            result.put("pageSize", exec.pageSize());
            result.put("total", exec.total());
            result.put("hasMore", exec.hasMore());
            result.put("count", maskedRecords.size());
            result.put("records", maskedRecords);

            if (cacheTtl > 0) {
                resultCache.put(cacheKey, svcId, result, cacheTtl);
            }

            // 9. 审计日志落库
            logCall(svcId, req.serviceCode(), appId, callerKey, req.clientIp(), req.httpMethod(),
                    digestParams(req.params()), 200, latency, maskedRecords.size(), false, null, null);
            return result;
        } catch (BusinessException be) {
            int code = be.getCode() >= 400 && be.getCode() < 600 ? be.getCode() : 400;
            logCall(svcId, req.serviceCode(), appId, callerKey, req.clientIp(), req.httpMethod(),
                    digestParams(req.params()), code, System.currentTimeMillis() - t0, 0, false,
                    "ERR_" + code, be.getMessage());
            throw be;
        } catch (Exception e) {
            logCall(svcId, req.serviceCode(), appId, callerKey, req.clientIp(), req.httpMethod(),
                    digestParams(req.params()), 500, System.currentTimeMillis() - t0, 0, false,
                    "ERR_500", e.getMessage());
            throw new BusinessException("数据服务调用失败: " + e.getMessage());
        }
    }

    /**
     * 平台内部登录态免签调试接口（支持 DRAFT 状态试调，返回执行 SQL 与脱敏前后条数）
     */
    public Map<String, Object> debugInvoke(Long apiId, Map<String, String> params, boolean applyMasking) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT s.*, r.datasource_id, r.table_name FROM data_service_api s " +
                "JOIN data_resource r ON s.resource_id = r.id WHERE s.id = ?", apiId);
        if (rows.isEmpty()) throw new BusinessException(404, "数据服务接口不存在: " + apiId);
        Map<String, Object> svc = rows.get(0);
        Long resourceId = svc.get("resource_id") != null ? ((Number) svc.get("resource_id")).longValue() : null;

        ApiQueryEngine.QueryExecutionResult exec = queryEngine.execute(svc, params);
        List<Map<String, Object>> records = exec.records();
        if (applyMasking) {
            Map<String, DataMaskingEngine.MaskRule> merged = maskingEngine.mergeRules(
                    loadResourceMaskDefaults(resourceId), maskingEngine.parseRules(svc.get("masking_json")));
            records = maskingEngine.maskRecords(records, merged);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("serviceCode", svc.get("service_code"));
        out.put("serviceName", svc.get("name"));
        out.put("apiMode", svc.getOrDefault("api_mode", "WIZARD"));
        out.put("executedSql", exec.executedSql());
        out.put("latencyMs", exec.latencyMs());
        out.put("page", exec.page());
        out.put("pageSize", exec.pageSize());
        out.put("total", exec.total());
        out.put("hasMore", exec.hasMore());
        out.put("count", records.size());
        out.put("records", records);
        return out;
    }

    public int clearServiceCache(Long serviceId) {
        return resultCache.invalidateByService(serviceId);
    }

    private Map<String, Object> loadServiceWithResource(String serviceCode) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT s.*, r.datasource_id, r.table_name FROM data_service_api s " +
                "JOIN data_resource r ON s.resource_id = r.id WHERE s.service_code = ?", serviceCode);
        if (rows.isEmpty()) throw new BusinessException(404, "数据服务接口不存在: " + serviceCode);
        return rows.get(0);
    }

    private Map<String, String> loadResourceMaskDefaults(Long resourceId) {
        if (resourceId == null) return Map.of();
        try {
            List<Map<String, Object>> cols = jdbc.queryForList(
                    "SELECT column_name, default_mask_rule FROM data_resource_column WHERE resource_id = ? AND default_mask_rule <> 'NONE'",
                    resourceId);
            Map<String, String> map = new LinkedHashMap<>();
            for (Map<String, Object> c : cols) {
                map.put(str(c.get("column_name")), str(c.get("default_mask_rule")));
            }
            return map;
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    private long incrementAndGetDailyQuota(Long appId, Long serviceId) {
        LocalDate today = LocalDate.now();
        Long cnt = jdbc.queryForObject(
                "INSERT INTO data_service_quota_usage (usage_date, app_id, service_id, call_count, updated_at) " +
                "VALUES (?, ?, ?, 1, NOW()) " +
                "ON CONFLICT (usage_date, app_id, service_id) DO UPDATE SET call_count = data_service_quota_usage.call_count + 1, updated_at = NOW() " +
                "RETURNING call_count",
                Long.class, today, appId, serviceId);
        return cnt != null ? cnt : 1L;
    }

    private void logCall(Long svcId, String code, Long appId, String callerKey, String clientIp,
                         String method, String paramsDigest, int status, long latency,
                         int rowCount, boolean cacheHit, String errorCode, String errorMsg) {
        try {
            String safeErr = errorMsg != null && errorMsg.length() > 500 ? errorMsg.substring(0, 500) : errorMsg;
            jdbc.update(
                    "INSERT INTO data_service_call_log (service_id, service_code, app_id, caller_key, client_ip, http_method, req_params_digest, status_code, latency_ms, row_count, cache_hit, error_code, error_message) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    svcId, code, appId, callerKey, clientIp, method, paramsDigest, status, (int) latency, rowCount, cacheHit, errorCode, safeErr);
        } catch (Exception ignored) {
        }
    }

    private String digestParams(Map<String, String> params) {
        String s = HmacSignVerifier.canonicalizeParams(params);
        return s.length() > 500 ? s.substring(0, 500) : s;
    }

    private String str(Object o) { return o == null ? "" : o.toString().trim(); }
    private int intOrDefault(Object o, int def) { return o instanceof Number n ? n.intValue() : def; }
}
