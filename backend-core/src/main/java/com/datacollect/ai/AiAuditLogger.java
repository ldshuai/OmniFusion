package com.datacollect.ai;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * AI 助手元数据审计记录器。
 * 仅记录请求 ID、会话摘要、工具、资源引用、授权结论、耗时与错误码，严禁记录请求或响应原文。
 */
@Component
public class AiAuditLogger {

    private static final Logger AUDIT_LOG = LoggerFactory.getLogger("com.datacollect.ai.AUDIT");
    private static final int MAX_RECENT_RECORDS = 100;

    public record AuditEntry(
            Instant timestamp,
            String requestId,
            String sessionDigest,
            String action,
            String tool,
            String resourceRef,
            String authzDecision,
            long durationMs,
            String errorCode
    ) {}

    private final Deque<AuditEntry> recentEntries = new ConcurrentLinkedDeque<>();

    public void record(
            String requestId,
            String sessionDigest,
            String action,
            String tool,
            String resourceRef,
            String authzDecision,
            long durationMs,
            String errorCode
    ) {
        AuditEntry entry = new AuditEntry(
                Instant.now(),
                safeMeta(requestId),
                safeMeta(sessionDigest),
                safeMeta(action),
                safeMeta(tool),
                safeMeta(resourceRef),
                safeMeta(authzDecision),
                Math.max(0L, durationMs),
                safeMeta(errorCode)
        );
        recentEntries.addLast(entry);
        while (recentEntries.size() > MAX_RECENT_RECORDS) {
            recentEntries.pollFirst();
        }
        AUDIT_LOG.info(
                "requestId={} sessionDigest={} action={} tool={} resourceRef={} authz={} durationMs={} errorCode={}",
                entry.requestId(),
                entry.sessionDigest(),
                entry.action(),
                entry.tool(),
                entry.resourceRef(),
                entry.authzDecision(),
                entry.durationMs(),
                entry.errorCode()
        );
    }

    public List<AuditEntry> recent() {
        return new ArrayList<>(recentEntries);
    }

    public void clearRecentForTest() {
        recentEntries.clear();
    }

    private static String safeMeta(String value) {
        if (value == null || value.isBlank()) {
            return "-";
        }
        String sanitized = value.replaceAll("[\\r\\n\\t]+", " ").trim();
        return sanitized.length() > 96 ? sanitized.substring(0, 96) : sanitized;
    }
}
