package com.datacollect.ai.interaction;

import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/**
 * 业务页面双向交互桥接器（P05: M194-M203）。
 * 维护短期 pageRef 绑定、SSE 指令下发与心跳、ack 回执等待（5s 超时）、去重、tab 隔离与 stale 修订检出。
 */
@Service
public class PageBridge {

    public static final Set<String> REGISTERED_ROUTES = Set.of(
            "source.list", "file.browser", "pipeline.hub",
            "etl.canvas", "realtime.canvas", "spider.canvas",
            "form.workbench", "quality.dashboard", "service.dev",
            "portal.product", "bi.dashboard", "automation.rules",
            "assistant.home"
    );

    private static final long PAGE_IDLE_TTL_SECONDS = 1800L;
    private static final Set<String> SENSITIVE_KEYS = Set.of(
            "password", "passwd", "pwd", "secret", "appsecret", "token",
            "accesstoken", "refreshtoken", "apikey", "privatekey", "credential"
    );

    public record PageBinding(
            String pageRef,
            Long ownerId,
            String tabId,
            String routeKey,
            String targetRef,
            long revision,
            Set<String> capabilities,
            Instant updatedAt
    ) {}

    private final ObjectMapper objectMapper;
    private final Map<String, PageBinding> pages = new ConcurrentHashMap<>();
    private final Map<String, SseEmitter> streams = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Map<String, Object>>> pendingAcks = new ConcurrentHashMap<>();

    public PageBridge(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Scheduled(fixedDelay = 30000L)
    public void sendHeartbeatsAndEvictIdle() {
        Instant cutoff = Instant.now().minusSeconds(PAGE_IDLE_TTL_SECONDS);
        for (Map.Entry<String, PageBinding> e : new ArrayList<>(pages.entrySet())) {
            String ref = e.getKey();
            PageBinding b = e.getValue();
            SseEmitter em = streams.get(ref);
            if (em != null) {
                try {
                    em.send(SseEmitter.event().comment("heartbeat"));
                    pages.replace(ref, b, new PageBinding(
                            b.pageRef(), b.ownerId(), b.tabId(), b.routeKey(),
                            b.targetRef(), b.revision(), b.capabilities(), Instant.now()
                    ));
                } catch (Exception ex) {
                    streams.remove(ref, em);
                }
            } else if (b.updatedAt().isBefore(cutoff)) {
                pages.remove(ref, b);
            }
        }
    }

    public PageBinding registerPage(Long ownerId, String tabId, String routeKey, String targetRef,
                                    long revision, Collection<String> capabilities) {
        if (routeKey == null || !REGISTERED_ROUTES.contains(routeKey)) {
            throw new BusinessException(400, "未登记的路由键: " + routeKey);
        }
        String pageRef = "p-" + UUID.randomUUID().toString().substring(0, 12);
        Set<String> capSet = new LinkedHashSet<>();
        if (capabilities != null) {
            capabilities.forEach(c -> {
                if (c != null && !c.isBlank()) capSet.add(c.trim());
            });
        }
        PageBinding binding = new PageBinding(
                pageRef, ownerId,
                tabId == null ? "" : tabId.trim(),
                routeKey,
                targetRef == null ? "" : targetRef.trim(),
                revision,
                Collections.unmodifiableSet(capSet),
                Instant.now()
        );
        pages.put(pageRef, binding);
        return binding;
    }

    public PageBinding updatePageState(Long ownerId, String pageRef, Long revision, String targetRef) {
        PageBinding existing = requireOwnedPage(ownerId, pageRef);
        long nextRev = revision != null ? revision : existing.revision();
        String nextTarget = targetRef != null ? targetRef.trim() : existing.targetRef();
        PageBinding updated = new PageBinding(
                existing.pageRef(), existing.ownerId(), existing.tabId(), existing.routeKey(),
                nextTarget, nextRev, existing.capabilities(), Instant.now()
        );
        if (nextRev < existing.revision() || !pages.replace(pageRef, existing, updated))
            throw new BusinessException(409,"页面状态已变化");

        return updated;
    }

    public void unregisterPage(Long ownerId, String pageRef) {
        PageBinding b = pages.get(pageRef);
        if (b != null && Objects.equals(b.ownerId(), ownerId)) {
            pages.remove(pageRef);
            SseEmitter em = streams.remove(pageRef);
            if (em != null) em.complete();
        }
    }

    public SseEmitter openCommandStream(Long ownerId, String pageRef) {
        PageBinding binding = requireOwnedPage(ownerId, pageRef);
        SseEmitter emitter = new SseEmitter(600_000L);
        SseEmitter old = streams.put(binding.pageRef(), emitter);
        if (old != null && old != emitter) {
            try { old.complete(); } catch (Exception ignored) {}
        }
        emitter.onCompletion(() -> streams.remove(binding.pageRef(), emitter));
        emitter.onTimeout(() -> streams.remove(binding.pageRef(), emitter));
        emitter.onError(ex -> streams.remove(binding.pageRef(), emitter));
        try {
            emitter.send(SseEmitter.event().comment("connected"));
        } catch (Exception ignored) {}
        return emitter;
    }

    public void recordAck(Long ownerId, String pageRef, Map<String, Object> ack) {
        if (ack == null) throw new BusinessException(400, "缺少回执内容");
        String commandId = String.valueOf(ack.getOrDefault("commandId", ""));
        if (commandId.isBlank()) {
            throw new BusinessException(400, "缺少 commandId");
        }
        String key=pageRef+":"+commandId;
        Navigation nav=navigations.get(key);
        if (nav==null) requireOwnedPage(ownerId,pageRef);
        else {
            if (!Objects.equals(nav.owner(),ownerId)) throw new BusinessException(403,"页面归属不匹配");
            if ("applied".equals(ack.get("status"))) {
                String next=String.valueOf(ack.get("pageRef"));
                PageBinding mounted=requireOwnedPage(ownerId,next);
                if (!nav.tab().equals(mounted.tabId()) || !nav.route().equals(mounted.routeKey())
                        || (nav.target()!=null && !nav.target().isBlank() && !nav.target().equals(mounted.targetRef())))
                    throw new BusinessException(409,"目标页面不匹配");
                if (jdbc!=null && jdbc.update("""
                    UPDATE ai_run SET page_ref=? WHERE id=? AND page_ref=? AND tab_id=? AND state='running'
                    """,next,UUID.fromString(nav.run()),pageRef,nav.tab())!=1)
                    throw new BusinessException(409,"运行或发起页已变更");
            }
        }
        Map<String, Object> sanitized = sanitizeAck(ack);
        CompletableFuture<Map<String, Object>> future = pendingAcks.remove(pageRef + ":" + commandId);
        if (future != null) {
            future.complete(sanitized);
        }
    }

    private record Navigation(Long owner, String tab, String route, String target, String run) {}
    private final Map<String,Navigation> navigations = new ConcurrentHashMap<>();
    private org.springframework.jdbc.core.JdbcTemplate jdbc;

    @org.springframework.beans.factory.annotation.Autowired
    public PageBridge(ObjectMapper mapper, org.springframework.jdbc.core.JdbcTemplate jdbc) {
        this(mapper);
        this.jdbc=jdbc;
    }

    // ---- Java方法映射.md 对应 10 项具名方法 ----

    public Map<String, Object> snapshot(Long ownerId, String pageRef, String runId, Map<String, Object> args) {
        String ref = boundPage(ownerId, pageRef, runId);
        return dispatchCommand(ownerId, ref, runId, "get_context", null, null, args);
    }

    public Map<String, Object> selection(Long ownerId, String pageRef, String runId, Map<String, Object> args) {
        return dispatchCommand(ownerId, boundPage(ownerId, pageRef, runId), runId, "get_selection", null, null, args);
    }

    public Map<String, Object> canvas(Long ownerId, String pageRef, String runId, Map<String, Object> args) {
        return dispatchCommand(ownerId, boundPage(ownerId, pageRef, runId), runId, "get_canvas_state", null, null, args);
    }

    public Map<String, Object> form(Long ownerId, String pageRef, String runId, Map<String, Object> args) {
        return dispatchCommand(ownerId, boundPage(ownerId, pageRef, runId), runId, "get_form_state", null, null, args);
    }

    public Map<String, Object> navigate(Long ownerId, String pageRef, String runId, String routeKey, String targetRef) {
        if (routeKey == null || !REGISTERED_ROUTES.contains(routeKey.trim())) {
            return Map.of("status", "unsupported", "routeKey", String.valueOf(routeKey), "message", "未登记的目标路由键，禁止跳转任意 URL");
        }
        String ref = boundPage(ownerId, pageRef, runId);
        Map<String, Object> navArgs = new LinkedHashMap<>();
        navArgs.put("routeKey", routeKey.trim());
        if (targetRef != null && !targetRef.isBlank()) {
            navArgs.put("targetRef", targetRef.trim());
        }
        return dispatchCommand(ownerId, ref, runId, "navigate", targetRef, null, navArgs);
    }

    public Map<String, Object> open(Long ownerId, String pageRef, String runId, Map<String, Object> args) {
        return dispatchCommand(ownerId, boundPage(ownerId, pageRef, runId), runId, "open_dialog", null, null, args);
    }

    public Map<String, Object> highlight(Long ownerId, String pageRef, String runId, String targetRef, Map<String, Object> args) {
        return dispatchCommand(ownerId, boundPage(ownerId, pageRef, runId), runId, "highlight", null, null, args);
    }

    public Map<String, Object> focus(Long ownerId, String pageRef, String runId, String targetRef, Long expectedRev, Map<String, Object> args) {
        return dispatchCommand(ownerId, boundPage(ownerId, pageRef, runId), runId, "focus_node", targetRef, expectedRev, args);
    }

    public Map<String, Object> apply(Long ownerId, String pageRef, String runId, String targetRef, Long expectedRev, Map<String, Object> args) {
        return dispatchCommand(ownerId, boundPage(ownerId, pageRef, runId), runId, "apply_draft", targetRef, expectedRev, args);
    }

    public Map<String, Object> show(Long ownerId, String pageRef, String runId, Map<String, Object> args) {
        return dispatchCommand(ownerId, boundPage(ownerId, pageRef, runId), runId, "show_result", null, null, args);
    }

    public Map<String, Object> dispatchCommand(Long ownerId, String pageRef, String runId,
                                               String action, String targetRef, Long expectedRevision,
                                               Map<String, Object> args) {
        String resolvedRef = (pageRef == null || pageRef.isBlank()) ? "" : pageRef.trim();
        PageBinding binding = pages.get(resolvedRef);
        if (binding == null) {
            return Map.of("status", "offline", "pageRef", resolvedRef, "message", "目标页面未连接或已离开");
        }
        if (!Objects.equals(binding.ownerId(), ownerId)) {
            return Map.of("status", "denied", "pageRef", resolvedRef, "message", "无权操作该标签页");
        }
        if (args != null && args.get("tabId") instanceof String reqTab && !reqTab.isBlank()
                && !binding.tabId().isBlank() && !binding.tabId().equals(reqTab.trim())) {
            return Map.of("status", "denied", "pageRef", resolvedRef, "message", "指令目标标签页不匹配");
        }
        if (expectedRevision != null && binding.revision() != expectedRevision) {
            return Map.of("status", "stale", "pageRef", resolvedRef, "revision", binding.revision(), "message", "页面状态已变化，请重读");
        }
        if (!"navigate".equals(action) && !binding.capabilities().isEmpty() && !binding.capabilities().contains(action)) {
            return Map.of("status", "unsupported", "pageRef", resolvedRef, "action", action, "message", "当前页面不支持该动作");
        }
        SseEmitter emitter = streams.get(resolvedRef);
        if (emitter == null) {
            return Map.of("status", "offline", "pageRef", resolvedRef, "message", "页面指令通道已断开");
        }

        String commandId = "c-" + UUID.randomUUID().toString().substring(0, 10);
        Map<String, Object> cmd = new LinkedHashMap<>();
        cmd.put("v", 1);
        cmd.put("commandId", commandId);
        cmd.put("runId", runId == null ? "" : runId);
        cmd.put("pageRef", resolvedRef);
        cmd.put("tabId", binding.tabId());
        cmd.put("action", action);
        cmd.put("targetRef", targetRef == null ? binding.targetRef() : targetRef);
        cmd.put("revision", expectedRevision != null ? expectedRevision : binding.revision());
        cmd.put("args", args == null ? Map.of() : args);

        CompletableFuture<Map<String, Object>> ackFuture = new CompletableFuture<>();
        String key=resolvedRef+":"+commandId;
        if ("navigate".equals(action)) navigations.put(key,new Navigation(ownerId,binding.tabId(),
                String.valueOf(args.get("routeKey")),targetRef,runId));
        pendingAcks.put(key, ackFuture);
        try {
            emitter.send(SseEmitter.event().id(commandId).name("page.command").data(objectMapper.writeValueAsString(cmd)));
            return ackFuture.get(5, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            pendingAcks.remove(resolvedRef + ":" + commandId);
            return Map.of("status", "timeout", "commandId", commandId, "pageRef", resolvedRef, "message", "页面在 5 秒内未应答");
        } catch (Exception e) {
            pendingAcks.remove(resolvedRef + ":" + commandId);
            return Map.of("status", "offline", "commandId", commandId, "pageRef", resolvedRef, "message", "页面通道发送失败");
        } finally {
            navigations.remove(key);
            pendingAcks.remove(key);
        }
    }

    public Map<String, Object> describeBinding(String pageRef) {
        PageBinding b = pages.get(pageRef);
        if (b == null) return Map.of("online", false);
        return Map.of(
                "online", streams.containsKey(pageRef),
                "pageRef", b.pageRef(),
                "routeKey", b.routeKey(),
                "targetRef", b.targetRef(),
                "revision", b.revision(),
                "capabilities", b.capabilities()
        );
    }

    private String boundPage(Long ownerId, String requested, String runId) {
        if (jdbc==null) return requested == null ? "" : requested;
        var rows=jdbc.queryForList("""
                SELECT r.page_ref,r.tab_id FROM ai_run r JOIN ai_conversation c ON c.id=r.conversation_id
                WHERE r.id=? AND c.owner_id=? AND r.state='running'
                """,UUID.fromString(runId),ownerId);
        if (rows.isEmpty()) return "";
        String ref=Objects.toString(rows.get(0).get("page_ref"),"");
        if(requested!=null && !requested.isBlank() && !requested.equals(ref)) return "";
        PageBinding page=pages.get(ref);
        return page!=null && page.tabId().equals(rows.get(0).get("tab_id")) ? ref : "";
    }

    private PageBinding requireOwnedPage(Long ownerId, String pageRef) {
        PageBinding b = pages.get(pageRef);
        if (b == null) throw new BusinessException(404, "页面引用不存在或已过期");
        if (!Objects.equals(b.ownerId(), ownerId)) throw new BusinessException(403, "无权访问该页面引用");
        return b;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> sanitizeAck(Map<String, Object> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            String k = e.getKey();
            String norm = k == null ? "" : k.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
            if (SENSITIVE_KEYS.contains(norm) || norm.endsWith("password") || norm.endsWith("secret")) {
                out.put(k, "***");
            } else if (e.getValue() instanceof Map<?, ?> sub) {
                out.put(k, sanitizeAck((Map<String, Object>) sub));
            } else {
                out.put(k, e.getValue());
            }
        }
        return out;
    }
}
