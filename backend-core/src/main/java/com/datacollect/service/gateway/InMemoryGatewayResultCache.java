package com.datacollect.service.gateway;

import org.springframework.stereotype.Component;

import java.util.*;

/**
 * 轻量内置有界 LRU + TTL 查询结果缓存（默认最多 2000 条，零外部中间件）
 */
@Component
public class InMemoryGatewayResultCache {
    private static final int MAX_ENTRIES = 2000;

    private record CacheEntry(Map<String, Object> value, long expireAtMs, long serviceId) {}

    private final Map<String, CacheEntry> cache = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CacheEntry> eldest) {
                    return size() > MAX_ENTRIES;
                }
            }
    );

    public Optional<Map<String, Object>> get(String key) {
        CacheEntry entry = cache.get(key);
        if (entry == null) return Optional.empty();
        if (entry.expireAtMs() < System.currentTimeMillis()) {
            cache.remove(key);
            return Optional.empty();
        }
        return Optional.of(entry.value());
    }

    public void put(String key, long serviceId, Map<String, Object> value, int ttlSec) {
        if (ttlSec <= 0 || value == null) return;
        long expireAt = System.currentTimeMillis() + ttlSec * 1000L;
        cache.put(key, new CacheEntry(value, expireAt, serviceId));
    }

    public int invalidateByService(long serviceId) {
        int removed = 0;
        synchronized (cache) {
            Iterator<Map.Entry<String, CacheEntry>> it = cache.entrySet().iterator();
            while (it.hasNext()) {
                if (it.next().getValue().serviceId() == serviceId) {
                    it.remove();
                    removed++;
                }
            }
        }
        return removed;
    }

    public String buildKey(long serviceId, int version, Map<String, String> params) {
        String canonical = HmacSignVerifier.canonicalizeParams(params);
        return "svc:" + serviceId + ":v" + version + ":" + canonical;
    }

    public void clearAll() {
        cache.clear();
    }

    public int size() {
        return cache.size();
    }
}
