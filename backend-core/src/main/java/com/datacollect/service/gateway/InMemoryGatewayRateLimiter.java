package com.datacollect.service.gateway;

import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 轻量内置滑动窗口 QPS 限流器 + 5 分钟 Nonce 防重放检查器（零外部中间件，可平滑替换 Redis 实现）
 */
@Component
public class InMemoryGatewayRateLimiter {
    private static final long NONCE_TTL_MS = 300_000L;
    private static final int MAX_NONCE_ENTRIES = 50_000;

    private final ConcurrentHashMap<String, Deque<Long>> windows = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> nonces = new ConcurrentHashMap<>();

    /**
     * 尝试获取 1 秒滑动窗口令牌
     */
    public boolean tryAcquireQps(String bucketKey, int qpsLimit) {
        if (qpsLimit <= 0) return true;
        long now = System.currentTimeMillis();
        long cutoff = now - 1000L;
        Deque<Long> q = windows.computeIfAbsent(bucketKey, k -> new ArrayDeque<>());
        synchronized (q) {
            while (!q.isEmpty() && q.peekFirst() <= cutoff) {
                q.pollFirst();
            }
            if (q.size() >= qpsLimit) {
                return false;
            }
            q.addLast(now);
            return true;
        }
    }

    /**
     * 校验 Nonce 在 5 分钟窗口内未被重复使用；首次出现返回 true，重放返回 false
     */
    public boolean checkAndRecordNonce(String appKey, String nonce) {
        if (nonce == null || nonce.isBlank()) return false;
        long now = System.currentTimeMillis();
        if (nonces.size() > MAX_NONCE_ENTRIES) {
            evictExpiredNonces(now);
        }
        String key = appKey + ":" + nonce.trim();
        Long existing = nonces.putIfAbsent(key, now + NONCE_TTL_MS);
        if (existing == null) {
            return true;
        }
        if (existing < now) {
            nonces.put(key, now + NONCE_TTL_MS);
            return true;
        }
        return false;
    }

    private void evictExpiredNonces(long now) {
        Iterator<Map.Entry<String, Long>> it = nonces.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue() < now) {
                it.remove();
            }
        }
    }
}
