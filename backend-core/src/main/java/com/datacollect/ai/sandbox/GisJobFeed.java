package com.datacollect.ai.sandbox;

import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import java.util.*;
import java.util.concurrent.*;

@Service
public class GisJobFeed {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final GisAccess access;
    private final Map<SseEmitter,Subscription> listeners=new ConcurrentHashMap<>();
    private final ScheduledExecutorService pump=Executors.newSingleThreadScheduledExecutor();

    public GisJobFeed(JdbcTemplate db, ObjectMapper json, GisAccess access) {
        this.db=db;
        this.json=json;
        this.access=access;
    }

    @jakarta.annotation.PostConstruct
    void start() { pump.scheduleWithFixedDelay(this::flush,0,1,TimeUnit.SECONDS); }

    @jakarta.annotation.PreDestroy
    void stop() {
        pump.shutdownNow();
        listeners.keySet().forEach(SseEmitter::complete);
        listeners.clear();
    }

    private static final class Subscription {
        final long owner;
        final UUID conversation;
        long cursor;
        long nextHeartbeat;
        Subscription(long owner,UUID conversation,long cursor) {
            this.owner=owner;
            this.conversation=conversation;
            this.cursor=cursor;
        }
    }

    private long authorize(long owner, UUID conversation) {
        if (!access.enabled()) throw new BusinessException(404,"GIS 未启用");
        access.actor(owner);
        var rows=db.queryForList("""
                SELECT coalesce(g.value,0) FROM ai_conversation c LEFT JOIN ai_gis_cursor g ON g.conversation_id=c.id
                WHERE c.id=? AND c.owner_id=? AND c.deleted_at IS NULL
                AND c.agent IN ('data-governance','data-governance-private')
                """,Long.class,conversation,owner);
        if (rows.isEmpty()) throw new BusinessException(403,"无权订阅该会话");
        return rows.get(0);
    }

    private Map<String,Object> payload(Object raw) {
        try { return json.readValue(raw.toString(),new TypeReference<>(){}); }
        catch (Exception e) { throw new BusinessException(500,"GIS 事件无效"); }
    }

    // Called within the same repeatable-read snapshot as messages and activeRun.
    public void addSnapshot(long owner, UUID conversation, Map<String,Object> detail) {
        if (!access.enabled()) return;
        long cursor;
        try { cursor=authorize(owner,conversation); }
        catch (BusinessException denied) { return; }
        detail.put("jobCursor",cursor);
        detail.put("jobs",snapshot(conversation,cursor));
    }

    private List<Map<String,Object>> snapshot(UUID conversation,long cursor) {
        return db.query("""
            SELECT payload FROM (SELECT DISTINCT ON(job_id) cursor_id,payload
            FROM ai_gis_notification WHERE conversation_id=? AND cursor_id<=?
            ORDER BY job_id,cursor_id DESC) latest ORDER BY cursor_id
            """,(rs,i)->payload(rs.getObject(1)),conversation,cursor);
    }

    public SseEmitter subscribe(long owner,UUID conversation,Long after) {
        long latest=authorize(owner,conversation);
        if (after!=null && (after<0 || after>latest)) throw new BusinessException(410,"请重新加载会话快照");
        var emitter=new SseEmitter(300_000L);
        var sub=new Subscription(owner,conversation,after==null?latest:after);
        emitter.onTimeout(()->listeners.remove(emitter));
        emitter.onCompletion(()->listeners.remove(emitter));
        emitter.onError(e->listeners.remove(emitter));
        try {
            if (after==null) emitter.send(SseEmitter.event().id(Long.toString(latest)).name("gis.snapshot")
                    .data(Map.of("jobs",snapshot(conversation,latest))));
            else emitter.send(SseEmitter.event().comment("connected"));
            listeners.put(emitter,sub);
        } catch (java.io.IOException e) { emitter.completeWithError(e); }
        return emitter;
    }

    void flush() {
        listeners.forEach((emitter,sub)->{
            try {
                long latest=authorize(sub.owner,sub.conversation);
                if (sub.cursor<latest) {
                    var rows=db.queryForList("""
                        SELECT cursor_id,kind,payload FROM ai_gis_notification
                        WHERE conversation_id=? AND cursor_id>? ORDER BY cursor_id LIMIT 128
                        """,sub.conversation,sub.cursor);
                    if (rows.isEmpty()) {
                        emitter.send(SseEmitter.event().name("gis.reset").data(Map.of()));
                        listeners.remove(emitter);
                        emitter.complete();
                        return;
                    }
                    for (var row:rows) {
                        long seq=(long)row.get("cursor_id");
                        if (seq!=sub.cursor+1) {
                            emitter.send(SseEmitter.event().name("gis.reset").data(Map.of()));
                            listeners.remove(emitter);
                            emitter.complete();
                            return;
                        }
                        emitter.send(SseEmitter.event().id(Long.toString(seq)).name((String)row.get("kind"))
                                .data(payload(row.get("payload"))));
                        sub.cursor=seq;
                    }
                }
                if (sub.nextHeartbeat<System.currentTimeMillis()) {
                    emitter.send(SseEmitter.event().comment("heartbeat"));
                    sub.nextHeartbeat=System.currentTimeMillis()+20000;
                }
            } catch (Exception e) {
                listeners.remove(emitter);
                emitter.complete();
            }
        });
    }
}
