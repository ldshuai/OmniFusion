package com.datacollect.ai;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 单机 AI 会话与在途运行生命周期管理器（S1-B1）。
 * - 签发随机不透明凭据（仅经 X-AI-Session 传递，禁止 URL 携带）
 * - 服务端绑定 sessionToken <-> threadId，不开放全局会话列表
 * - 支持闲置过期清理、单会话单在途运行控制、归属校验与幂等取消
 */
@Service
public class AiSessionService {

    private static final int MAX_MESSAGES_PER_SESSION = 40;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();

    public record SanitizedMessage(
            String id,
            String role,
            String requestId,
            String content,
            Map<String, Object> structuredResult,
            String createdAt
    ) {}

    public static final class SessionRecord {
        private final String sessionToken;
        private final String sessionDigest;
        private final String threadId;
        private final Instant createdAt;
        private volatile Instant lastActiveAt;
        private volatile Instant expiresAt;
        private final List<SanitizedMessage> messages = Collections.synchronizedList(new ArrayList<>());
        private final AtomicReference<String> activeRequestId = new AtomicReference<>(null);

        SessionRecord(String sessionToken, String sessionDigest, String threadId, Instant now, long ttlSeconds) {
            this.sessionToken = sessionToken;
            this.sessionDigest = sessionDigest;
            this.threadId = threadId;
            this.createdAt = now;
            this.lastActiveAt = now;
            this.expiresAt = now.plusSeconds(ttlSeconds);
        }

        public String sessionToken() { return sessionToken; }
        public String sessionDigest() { return sessionDigest; }
        public String threadId() { return threadId; }
        public Instant createdAt() { return createdAt; }
        public Instant lastActiveAt() { return lastActiveAt; }
        public Instant expiresAt() { return expiresAt; }

        void touch(Instant now, long ttlSeconds) {
            this.lastActiveAt = now;
            this.expiresAt = now.plusSeconds(ttlSeconds);
        }

        public List<SanitizedMessage> snapshotMessages() {
            synchronized (messages) {
                return new ArrayList<>(messages);
            }
        }

        public void appendMessage(SanitizedMessage msg) {
            synchronized (messages) {
                messages.add(msg);
                while (messages.size() > MAX_MESSAGES_PER_SESSION) {
                    messages.remove(0);
                }
            }
        }

        public List<String> recentUserQuestions(int limit) {
            synchronized (messages) {
                List<String> out = new ArrayList<>();
                for (int i = Math.max(0, messages.size() - limit * 2); i < messages.size(); i++) {
                    SanitizedMessage m = messages.get(i);
                    if ("user".equals(m.role()) && m.content() != null && !m.content().isBlank()) {
                        out.add(m.content());
                    }
                }
                return out;
            }
        }

        public void clearMessages() {
            synchronized (messages) {
                messages.clear();
            }
        }

        public boolean tryAcquireRun(String requestId) {
            return activeRequestId.compareAndSet(null, requestId);
        }

        public void releaseRun(String requestId) {
            activeRequestId.compareAndSet(requestId, null);
        }

        public String activeRequestId() {
            return activeRequestId.get();
        }
    }

    public static final class RunHandle {
        private final String requestId;
        private final String sessionToken;
        private final String sessionDigest;
        private final String threadId;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicBoolean finished = new AtomicBoolean(false);
        private volatile Thread workerThread;

        RunHandle(String requestId, String sessionToken, String sessionDigest, String threadId) {
            this.requestId = requestId;
            this.sessionToken = sessionToken;
            this.sessionDigest = sessionDigest;
            this.threadId = threadId;
        }

        public String requestId() { return requestId; }
        public String sessionToken() { return sessionToken; }
        public String sessionDigest() { return sessionDigest; }
        public String threadId() { return threadId; }
        public boolean isCancelled() { return cancelled.get(); }
        public boolean isFinished() { return finished.get(); }

        public void bindWorkerThread(Thread t) {
            this.workerThread = t;
        }

        public boolean markCancelled() {
            boolean changed = cancelled.compareAndSet(false, true);
            Thread t = this.workerThread;
            if (t != null && !finished.get()) {
                t.interrupt();
            }
            return changed;
        }

        public void markFinished() {
            finished.set(true);
            this.workerThread = null;
        }
    }

    public record CancelResult(boolean ok, int httpStatus, String errorCode, String message, boolean idempotent) {}

    private final AiProperties properties;
    private final AiAuditLogger auditLogger;
    private final Clock clock;
    private final ConcurrentHashMap<String, SessionRecord> sessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, RunHandle> runs = new ConcurrentHashMap<>();

    @Autowired
    public AiSessionService(AiProperties properties, AiAuditLogger auditLogger) {
        this(properties, auditLogger, Clock.systemUTC());
    }

    AiSessionService(AiProperties properties, AiAuditLogger auditLogger, Clock clock) {
        this.properties = properties;
        this.auditLogger = auditLogger;
        this.clock = clock;
    }

    public SessionRecord createSession() {
        byte[] raw = new byte[32];
        SECURE_RANDOM.nextBytes(raw);
        String token = URL_ENCODER.encodeToString(raw);
        String digest = sha256Prefix(token);
        String threadId = UUID.randomUUID().toString();
        Instant now = clock.instant();
        SessionRecord rec = new SessionRecord(token, digest, threadId, now, properties.getSessionIdleTtlSeconds());
        sessions.put(token, rec);
        auditLogger.record("sess-create", digest, "session.create", "-", "global", "ALLOW", 0, "OK");
        return rec;
    }

    public SessionRecord getValidSession(String sessionToken) {
        if (sessionToken == null || sessionToken.isBlank()) {
            return null;
        }
        SessionRecord rec = sessions.get(sessionToken.trim());
        if (rec == null) {
            return null;
        }
        Instant now = clock.instant();
        if (now.isAfter(rec.expiresAt())) {
            evictSession(rec, "SESSION_EXPIRED");
            return null;
        }
        rec.touch(now, properties.getSessionIdleTtlSeconds());
        return rec;
    }

    public boolean clearSession(String sessionToken) {
        SessionRecord rec = getValidSession(sessionToken);
        if (rec == null) {
            return false;
        }
        evictSession(rec, "SESSION_CLEARED");
        return true;
    }

    public RunHandle registerRun(SessionRecord session, String requestId) {
        if (!session.tryAcquireRun(requestId)) {
            return null;
        }
        RunHandle handle = new RunHandle(requestId, session.sessionToken(), session.sessionDigest(), session.threadId());
        runs.put(requestId, handle);
        return handle;
    }

    public void finishRun(SessionRecord session, RunHandle handle) {
        if (handle != null) {
            handle.markFinished();
        }
        if (session != null && handle != null) {
            session.releaseRun(handle.requestId());
        }
    }

    public CancelResult cancelRun(String sessionToken, String requestId) {
        SessionRecord session = getValidSession(sessionToken);
        if (session == null) {
            return new CancelResult(false, 401, "SESSION_INVALID", "会话不存在或已过期", false);
        }
        if (requestId == null || requestId.isBlank()) {
            return new CancelResult(false, 400, "REQUEST_ID_MISSING", "缺少 requestId", false);
        }
        RunHandle handle = runs.get(requestId.trim());
        if (handle == null) {
            // 未知请求号：按幂等或不存在处理（无法归属其他会话时返回 404）
            return new CancelResult(false, 404, "RUN_NOT_FOUND", "未找到对应的在途请求", false);
        }
        if (!handle.sessionToken().equals(session.sessionToken())) {
            auditLogger.record(requestId, session.sessionDigest(), "run.cancel", "-", "global", "DENY", 0, "SESSION_MISMATCH");
            return new CancelResult(false, 403, "SESSION_MISMATCH", "无权取消其他会话的请求", false);
        }
        boolean alreadyCancelledOrDone = handle.isCancelled() || handle.isFinished();
        handle.markCancelled();
        session.releaseRun(handle.requestId());
        auditLogger.record(requestId, session.sessionDigest(), "run.cancel", "-", "global", "ALLOW", 0,
                alreadyCancelledOrDone ? "CANCEL_IDEMPOTENT" : "CANCELLED");
        return new CancelResult(true, 200, null, "已停止请求", alreadyCancelledOrDone);
    }

    @Scheduled(fixedDelay = 60_000L)
    public int evictExpiredSessions() {
        Instant now = clock.instant();
        int evicted = 0;
        for (Map.Entry<String, SessionRecord> entry : sessions.entrySet()) {
            SessionRecord rec = entry.getValue();
            if (now.isAfter(rec.expiresAt())) {
                evictSession(rec, "SESSION_IDLE_EXPIRED");
                evicted++;
            }
        }
        // Clean finished run handles older than active sessions
        runs.entrySet().removeIf(e -> e.getValue().isFinished() && !sessions.containsKey(e.getValue().sessionToken()));
        return evicted;
    }

    private void evictSession(SessionRecord rec, String reason) {
        sessions.remove(rec.sessionToken());
        String activeReq = rec.activeRequestId();
        if (activeReq != null) {
            RunHandle handle = runs.get(activeReq);
            if (handle != null) {
                handle.markCancelled();
            }
            rec.releaseRun(activeReq);
        }
        rec.clearMessages();
        runs.entrySet().removeIf(e -> e.getValue().sessionToken().equals(rec.sessionToken()));
        auditLogger.record("sess-evict", rec.sessionDigest(), "session.evict", "-", "global", "ALLOW", 0, reason);
    }

    public int activeSessionCount() {
        return sessions.size();
    }

    public Map<String, Object> toSessionInfo(SessionRecord rec) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sessionToken", rec.sessionToken());
        out.put("expiresAt", rec.expiresAt().toString());
        out.put("idleTtlSeconds", properties.getSessionIdleTtlSeconds());
        return out;
    }

    public Map<String, Object> toRestorePayload(SessionRecord rec) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("active", true);
        out.put("expiresAt", rec.expiresAt().toString());
        out.put("messages", rec.snapshotMessages());
        return out;
    }

    static String sha256Prefix(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", digest[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return "digest-err";
        }
    }
}
