package com.datacollect.ai.conversation;

import com.datacollect.ai.gateway.DeerFlowSessionClient;
import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;


import java.util.*;


@Service
public class FollowUpService {
    private static final org.slf4j.Logger log=LoggerFactory.getLogger(FollowUpService.class);
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final ConversationService conversations;
    private final FollowUpGate gate;
    private final FollowUpAccess access;
    private final DeerFlowSessionClient gateway;
    private final TransactionTemplate tx;

    @Value("${omni.follow-up.dispatch-enabled:false}") private boolean dispatch;
    @Value("${omni.follow-up.enabled:false}") private boolean enabled;
    @Value("${omni.follow-up.consume-enabled:false}") private boolean consume;
    @Value("${omni.follow-up.idle-start:true}") private boolean idleStart;

    public FollowUpService(JdbcTemplate db, ObjectMapper mapper, @Lazy ConversationService conversations,
                           FollowUpGate gate, FollowUpAccess access, DeerFlowSessionClient gateway, TransactionTemplate tx) {
        this.db=db;
        this.json=mapper.copy().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
        this.conversations=conversations;
        this.gate=gate;
        this.access=access;
        this.gateway=gateway;
        this.tx=tx;
    }
    @Value("${omni.follow-up.owners:}") private String owners="";
    @Value("${omni.follow-up.payload-days:30}") private int payloadDays=30;

    private boolean enrolled(long owner) {
        return owners.isBlank() || Arrays.stream(owners.split(",")).map(String::trim).anyMatch(Long.toString(owner)::equals);
    }
    private boolean accepting(long owner){return dispatch && enabled && enrolled(owner);}
    private boolean consuming(long owner){return dispatch && consume && enrolled(owner);}
    public boolean durable(){return dispatch;}
    boolean managed(UUID id,long owner,String clientId){
        if(dispatch)return true;
        return one("""
            SELECT 1 FROM ai_conversation_inbox WHERE conversation_id=? AND owner_id=? AND
            (client_message_id=? OR status IN ('queued','placed')) LIMIT 1
            """,id,owner,clientId)!=null;
    }
    public Map<String,Object> capabilities(long owner){
        return Map.of("followUp",accepting(owner),"followUpIdleStart",accepting(owner) && idleStart,
                "inboxVersion",dispatch?1:0,"limits",Map.of("items",20,"bytes",262144));
    }

    static class Problem extends BusinessException {
        final String reason;
        Problem(int status,String reason,String message){super(status,message);this.reason=reason;}
    }
    static Problem conflict(String reason,String message){return new Problem(409,reason,message);}
    static Problem invalid(){return new Problem(400,"INVALID_REQUEST","请求参数无效，请刷新后重试");}
    private String encode(Object value){
        try{return json.writeValueAsString(value);}catch(Exception e){throw invalid();}
    }
    private <T> T read(Object value,TypeReference<T> type){
        try{return json.readValue(value.toString(),type);}catch(Exception e){throw invalid();}
    }
    private String digest(Object value){return ConversationService.sha256("v1:"+encode(value));}
    private static UUID uuid(Object raw){
        try{return UUID.fromString(raw.toString());}catch(Exception e){throw invalid();}
    }
    private static long number(Object raw){
        if(raw instanceof Integer || raw instanceof Long)return ((Number)raw).longValue();
        throw invalid();
    }
    private static String text(Object raw){
        if(!(raw instanceof String s)||s.isBlank()) throw invalid();
        return s.trim();
    }
    private Map<String,Object> one(String sql,Object...args){
        var rows=db.queryForList(sql,args);
        return rows.isEmpty()?null:rows.get(0);
    }
    private Map<String,Object> schedule(UUID id){
        return db.queryForMap("SELECT *, grant_until>now() AS valid_grant,move_until>now() AS moving FROM ai_inbox_schedule WHERE conversation_id=?",id);
    }
    private Map<String,Object> lock(long owner,UUID id){
        String q="SELECT id FROM ai_plan WHERE owner_id=? AND (conversation_id=? OR id IN (SELECT plan_id FROM ai_run WHERE conversation_id=?)) ORDER BY id";
        var plans=db.queryForList(q+" FOR UPDATE",UUID.class,owner,id,id);
        var conv=conversations.lockConversation(owner,id);
        if(!plans.equals(db.queryForList(q,UUID.class,owner,id,id)))throw conflict("PLAN_CHANGED","计划已变化，请刷新");
        db.update("INSERT INTO ai_inbox_schedule(conversation_id) VALUES(?) ON CONFLICT DO NOTHING",id);
        return conv;
    }
    private List<Map<String,Object>> queue(UUID id){
        return db.queryForList("SELECT * FROM ai_conversation_inbox WHERE conversation_id=? AND status='queued' ORDER BY seq",id);
    }
    private Map<String,Object> current(UUID id){
        return one("""
                SELECT r.id,r.state,r.client_message_id,d.state AS dispatch_state,d.interaction_state
                FROM ai_run r LEFT JOIN ai_run_dispatch d ON d.run_id=r.id
                LEFT JOIN ai_inbox_schedule s ON s.conversation_id=r.conversation_id
                WHERE r.conversation_id=? ORDER BY (r.state IN ('running','waiting_approval')) DESC,(r.id=s.latest_run_id) DESC,r.created_at DESC,r.id LIMIT 1
                """,id);
    }
    private String hardBlock(UUID id){
        if (one("SELECT id FROM ai_run WHERE conversation_id=? AND state='waiting_approval' LIMIT 1", id) != null) {
            return "APPROVAL_REQUIRED";
        }
        var row=one("""
            SELECT d.state,d.interaction_state FROM ai_run_dispatch d JOIN ai_run r ON r.id=d.run_id
            WHERE r.conversation_id=? AND r.state<>'running' AND
             (d.state NOT IN ('settled','cancelled') OR d.interaction_state IS DISTINCT FROM 'clear')
            ORDER BY (d.interaction_state='pending_approval') DESC,(d.interaction_state='pending') DESC,r.created_at DESC LIMIT 1
            """,id);
        if(row==null)return null;
        if ("pending_approval".equals(row.get("interaction_state"))) return "APPROVAL_REQUIRED";
        return "pending".equals(row.get("interaction_state"))?"INTERACTION_REQUIRED":"OUTCOME_UNKNOWN";
    }
    private UUID pendingReply(UUID id) {
        var row=one("""
            SELECT d.run_id FROM ai_run_dispatch d JOIN ai_inbox_schedule s ON s.conversation_id=d.conversation_id
            WHERE s.conversation_id=? AND (d.run_id=s.latest_run_id OR EXISTS(
                SELECT FROM ai_conversation_inbox i JOIN ai_run_dispatch reply ON reply.run_id=i.dispatched_run_id
                WHERE i.conversation_id=s.conversation_id AND i.mode='direct' AND i.target_run_id=d.run_id
                  AND reply.run_id=s.latest_run_id AND reply.upstream_run_id IS NULL
                  AND reply.state IN ('cancelled','settled')))
            AND d.state='settled' AND d.interaction_state='pending'
            AND NOT EXISTS(SELECT FROM ai_run_dispatch other WHERE other.conversation_id=s.conversation_id
            AND other.run_id<>d.run_id AND (other.state NOT IN ('settled','cancelled') OR other.interaction_state<>'clear'))
            """,id);
        return row==null?null:(UUID)row.get("run_id");
    }
    private boolean gis(UUID id){
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT FROM ai_gis_job WHERE conversation_id=? AND delivery_state IN ('pending_resume','resuming'))",Boolean.class,id));
    }
    private void checkHard(UUID id){
        String block=hardBlock(id);
        if(block!=null)throw conflict(block,"当前会话正在等待交互或核查，请先处理");
        if(Boolean.TRUE.equals(schedule(id).get("moving")))throw conflict("PROJECT_CHANGED","正在移动会话");
    }

    // Used by plan continuation, GIS and ordinary sends. The scheduler calls the
    // internal placement method only after validating the locked head.
    void guard(UUID id,boolean system){
        db.update("INSERT INTO ai_inbox_schedule(conversation_id) VALUES(?) ON CONFLICT DO NOTHING",id);
        checkHard(id);
        if(system)return;
        if(gis(id))throw conflict("DISPATCH_PENDING","请等待 GIS 交付");
        var pending=queue(id);
        if(!pending.isEmpty())refresh(id,pending);
        if(!queue(id).isEmpty() && (!"held".equals(schedule(id).get("state"))
                || Boolean.TRUE.equals(schedule(id).get("valid_grant"))))
            throw conflict("DISPATCH_PENDING","会话有排队任务，请勿插队");
    }
    void guardChange(UUID id){
        guard(id,false);
        if(!queue(id).isEmpty() || one("SELECT id FROM ai_run WHERE conversation_id=? AND state IN ('running','waiting_approval')",id)!=null)
            throw conflict("DISPATCH_PENDING","请先处理运行中的任务和待办");
    }
    @Transactional
    public void reserveMove(long owner,UUID id){
        lock(owner,id);
        guardChange(id);
        db.update("UPDATE ai_inbox_schedule SET move_until=now()+interval '5 minutes' WHERE conversation_id=?",id);
    }
    public void releaseMove(UUID id){
        db.update("UPDATE ai_inbox_schedule SET move_until=NULL WHERE conversation_id=?",id);
    }
    public Map<String,Object> summary(UUID id){
        return db.queryForMap("""
                SELECT coalesce(s.inbox_revision,0) inbox_revision,coalesce(s.state,'ready') state,s.reason,
                       (SELECT count(*) FROM ai_conversation_inbox WHERE conversation_id=? AND status='queued') total
                FROM (SELECT 1) a LEFT JOIN ai_inbox_schedule s ON s.conversation_id=?
                """,id,id);
    }
    private void changed(UUID id){
        db.update("""
            UPDATE ai_inbox_schedule SET inbox_revision=inbox_revision+1,wake_at=now(),
            grant_entry=NULL,grant_until=NULL,grant_blockers=NULL,grant_revision=NULL WHERE conversation_id=?
            """,id);
    }

    private record Input(String text, Map<String,Object> page,List<String> fileRefs,
                         List<Map<String,Object>> resourceRefs,String modelId,boolean regenerate,
                         Map<String,Object> humanInputResponse, String approvalMode){}
    private Input input(Map<String,Object> body){
        List<String> files=new ArrayList<>();
        if(body.containsKey("fileRefs")){
            if(!(body.get("fileRefs") instanceof List<?> list))throw invalid();
            for(Object f:list)files.add(text(f));
        }
        List<Map<String,Object>> refs=new ArrayList<>();
        if(body.containsKey("resourceRefs")){
            if(!(body.get("resourceRefs") instanceof List<?> list))throw invalid();
            for(Object ref:list){
                if(!(ref instanceof Map<?,?> m))throw invalid();
                refs.add(select(m,"kind","id","label","parentId","resourceType"));
            }
        }
        if(body.containsKey("page") && !(body.get("page") instanceof Map))throw invalid();
        var page=select((Map<?,?>)body.getOrDefault("page",Map.of()),"pageRef","tabId","revision","dirty",
                "selection","routeKey","targetRef","withoutMemory");
        Map<String,Object> humanInputResponse = null;
        if(body.containsKey("humanInputResponse") && body.get("humanInputResponse")!=null){
            try { humanInputResponse = HumanInputSupport.normalizeResponse(body.get("humanInputResponse")); }
            catch (BusinessException ex) { throw invalid(); }
        }
        String approvalMode = null;
        if (body.containsKey("approvalMode") && body.get("approvalMode") != null) {
            approvalMode = text(body.get("approvalMode"));
            if (!Set.of("auto", "ask").contains(approvalMode)) throw invalid();
        }
        return new Input(text(body.get("text")),page,files,refs,
                body.get("modelId")==null?null:text(body.get("modelId")),Boolean.TRUE.equals(body.get("regenerate")),
                humanInputResponse, approvalMode);
    }
    private static Map<String,Object> select(Map<?,?> raw,String...fields){
        Map<String,Object> m=new LinkedHashMap<>();
        for(String k:fields)if(raw.get(k)!=null)m.put(k,raw.get(k));
        return m;
    }
    private void validate(long owner,UUID id,Input in){
        conversations.validateOwnedAttachments(owner,id,in.fileRefs);
        var refs=conversations.normalizeAndCheckResourceRefs(in.resourceRefs);
        if(refs.size()!=in.resourceRefs.size() || refs.stream().anyMatch(r->Boolean.TRUE.equals(r.get("stale"))))
            throw conflict("INVALID_CONTEXT","资源引用已失效，请重新选择");
    }
    private void capacity(UUID id,Input in,UUID exclude){
        var used=db.queryForMap("""
            SELECT count(*) AS count,coalesce(sum(octet_length(payload::text)),0) AS bytes FROM ai_conversation_inbox
            WHERE conversation_id=? AND status='queued' AND id IS DISTINCT FROM ?
            """,id,exclude);
        if(number(used.get("count"))>=20 || number(used.get("bytes"))+
                db.queryForObject("SELECT octet_length(?::jsonb::text)",Integer.class,encode(in))>262144)
            throw new Problem(429,"QUEUE_FULL","待办已达 20 条或 256 KiB 上限");
    }

    private Map<String,Object> entry(UUID id,String key){
        return one("SELECT * FROM ai_conversation_inbox WHERE conversation_id=? AND client_message_id=?",id,key);
    }
    private Map<String,Object> receipt(Map<String,Object> row,boolean reused){
        var out=new LinkedHashMap<String,Object>();
        UUID id=(UUID)row.get("conversation_id");
        out.put("entryId",row.get("id"));
        out.put("revision",row.get("revision"));
        out.put("inboxRevision",schedule(id).get("inbox_revision"));
        out.put("admission",row.get("admission"));
        out.put("status",row.get("status"));
        out.put("targetRunId",row.get("target_run_id"));
        out.put("answerMessageId",row.get("answer_message_id"));
        out.put("dispatchedRunId",row.get("dispatched_run_id"));
        out.put("reused",reused);
        out.put("reasonCode",row.get("reason"));
        if(row.get("dispatched_run_id")!=null){
            UUID run=(UUID)row.get("dispatched_run_id");
            out.put("runId",run);
            out.put("eventsUrl","/api/ai/v2/runs/"+run+"/events");
            var dispatchRow=one("SELECT state,interaction_state FROM ai_run_dispatch WHERE run_id=?",run);
            boolean unknown=dispatchRow==null || "verifying".equals(dispatchRow.get("state")) ||
                    ("settled".equals(dispatchRow.get("state")) && "unknown".equals(dispatchRow.get("interaction_state")));
            out.put("resolution",unknown?"unknown":"known");
            out.put("allowedActions",List.of("viewRun"));
        }else if("queued".equals(row.get("status"))){
            var s=schedule(id);
            out.put("state",s.get("state"));
            out.put("reasonCode",s.get("reason"));
            out.put("resolution","OUTCOME_UNKNOWN".equals(s.get("reason"))?"unknown":"known");
            out.put("allowedActions","queued".equals(row.get("status")) ? List.of("viewInbox","withdraw") : List.of());
        }
        return out;
    }

    @Transactional
    public Map<String,Object> submit(long owner,UUID id,Map<String,Object> body,List<String> scopes){
        var conv=lock(owner,id);
        String key=text(body.get("clientMessageId"));
        if(key.startsWith("gis-completed:")||key.startsWith("plan-cont-")||key.length()>256)throw invalid();
        if(body.containsKey("whenBusy")!=body.containsKey("whenIdle"))throw invalid();
        var canonical=new LinkedHashMap<>(body);
        canonical.put("clientMessageId",key);
        canonical.put("text",text(body.get("text")));
        canonical.putIfAbsent("regenerate",false);
        canonical.putIfAbsent("page",Map.of());
        canonical.putIfAbsent("fileRefs",List.of());
        canonical.putIfAbsent("resourceRefs",List.of());
        if("followUp".equals(body.get("whenBusy"))){
            canonical.putIfAbsent("onAbort","keep");
            canonical.putIfAbsent("appendToQueue",false);
        }else if(!body.containsKey("whenBusy")){
            canonical.put("whenBusy","reject");
            canonical.putIfAbsent("whenIdle","start");
        }
        if(body.containsKey("onAbort") && body.get("onAbort")==null
            || body.containsKey("appendToQueue") && !(body.get("appendToQueue") instanceof Boolean)
            || body.containsKey("regenerate") && !(body.get("regenerate") instanceof Boolean))throw invalid();
        String hash=digest(canonical);
        var prior=entry(id,key);
        if(prior!=null){
            if(!hash.equals(prior.get("original_digest")))throw conflict("KEY_CONFLICT","同一提交标识的内容已变化");
            return receipt(prior,true);
        }
        boolean append=Boolean.TRUE.equals(body.get("appendToQueue"));
        boolean follow="followUp".equals(body.get("whenBusy"));
        String idle=text(body.getOrDefault("whenIdle","start"));
        if(!List.of("start","reject").contains(idle)
                || (!follow && (!"reject".equals(body.getOrDefault("whenBusy","reject")) || body.containsKey("appendToQueue") ||
                body.containsKey("expectedRunId")||body.containsKey("onAbort"))) ||
                (append && (!idle.equals("reject") || body.containsKey("expectedRunId"))) ||
                (!append && body.containsKey("expectedInboxRevision")) ||
                body.containsKey("expectedPlanId") || body.containsKey("expectedPlanRevision"))throw invalid();
        String policy=text(body.getOrDefault("onAbort","keep"));
        if(!Set.of("keep","withdraw").contains(policy))throw invalid();
        var in=input(body);
        if(body.containsKey("replyToRunId") && (!dispatch || follow || in.regenerate || !in.fileRefs.isEmpty() || !in.resourceRefs.isEmpty()))throw invalid();
        if(in.humanInputResponse()!=null && (follow || in.regenerate))throw invalid();
        if(follow && in.regenerate)throw invalid();
        var legacy=one("SELECT * FROM ai_run WHERE conversation_id=? AND client_message_id=?",id,key);
        if(legacy!=null){
            var model=in.modelId==null?conv.get("model"):in.modelId;
            String old=conversations.legacyDigest(in.text,model.toString(),in.fileRefs,in.resourceRefs,in.page,in.humanInputResponse());
            if(follow||!old.equals(legacy.get("request_digest")))throw conflict("KEY_CONFLICT","提交标识已使用");
            return Map.of("runId",legacy.get("id"),"eventsUrl","/api/ai/v2/runs/"+legacy.get("id")+"/events",
                    "reused",true,"admission","started","status",legacy.get("state"));
        }
        if(follow && !accepting(owner))throw conflict("FOLLOW_UP_DISABLED","当前未开放排队");
        if(follow && idle.equals("start") && !idleStart)throw conflict("FOLLOW_UP_IDLE_START_DISABLED","自动衔接未开启");
        // The signed login token may predate account deactivation or role changes.
        if(scopes.isEmpty() || !access.currentScopes(owner).containsAll(scopes))
            throw new BusinessException(403,"账号或工具权限已变化，请重新登录");
        if(Boolean.TRUE.equals(conv.get("archived")))throw conflict("INVALID_CONTEXT","会话已归档");
        var current=current(id);
        boolean waitingApproval = current != null && "waiting_approval".equals(current.get("state"));
        boolean busy=current!=null && "running".equals(current.get("state"));
        var s=schedule(id);
        var pending=queue(id);
        UUID target=null,batch=null;
        boolean immediate=!follow;
        if(!follow){
            if(waitingApproval)throw conflict("APPROVAL_REQUIRED","当前会话存在待审批操作，请先批准、拒绝或取消");
            if(busy)throw conflict("CONVERSATION_BUSY","当前会话已有运行中的任务");
            if(idle.equals("reject"))throw conflict("CONVERSATION_IDLE","当前会话已空闲");
            if(body.containsKey("replyToRunId")){
                if(!pending.isEmpty())batch=(UUID)pending.get(0).get("batch_id");
                target=uuid(body.get("replyToRunId"));
                if(!target.equals(pendingReply(id)))
                    throw conflict("RUN_CHANGED","澄清请求已变更，请刷新会话");
            }else guard(id,false);
        }else{
            if(append){
                long expected=number(body.get("expectedInboxRevision"));
                if(pending.isEmpty() || expected!=number(s.get("inbox_revision")))
                    throw conflict("REVISION_CHANGED","待办队列已变化");
                target=(UUID)pending.get(0).get("wait_for_run_id");
            }else{
                target=uuid(body.get("expectedRunId"));
                if(one("SELECT id FROM ai_run WHERE id=? AND conversation_id=?",target,id)==null)
                    throw new BusinessException(404,"目标运行不可见");
                if(current==null || !target.equals(s.get("latest_run_id")) || !target.equals(current.get("id"))
                    || current.get("dispatch_state")==null || current.get("client_message_id").toString().startsWith("gis-completed:"))
                    throw conflict("RUN_CHANGED","原运行已变化，请刷新会话");
                if(!busy && idle.equals("reject"))throw conflict("CONVERSATION_IDLE","原运行已结束");
                if(!pending.isEmpty() && !target.equals(pending.get(0).get("wait_for_run_id")))
                    throw conflict("QUEUE_CHANGED","请明确选择追加到已有队列");
            }
            checkHard(id);
            batch=pending.isEmpty()?UUID.randomUUID():(UUID)pending.get(0).get("batch_id");
            var decision=gate.evaluate(id,List.of(target));
            if(decision.cancelled() && policy.equals("withdraw"))
                throw conflict("PREDECESSOR_CANCELLED","前序任务已取消，未加入待办");
            immediate=consuming(owner) && !busy && pending.isEmpty() && "ready".equals(decision.state()) && !gis(id);
            if(!immediate)capacity(id,in,null);
            validate(owner,id,in);
        }
        String model=gateway.resolveAndValidateModel(in.modelId==null?conv.get("model").toString():in.modelId);
        var entryId=UUID.randomUUID();
        long seq=db.queryForObject("UPDATE ai_inbox_schedule SET next_seq=next_seq+1 WHERE conversation_id=? RETURNING next_seq-1",Long.class,id);
        db.update("""
            INSERT INTO ai_conversation_inbox(id,conversation_id,owner_id,seq,batch_id,client_message_id,
             original_digest,current_digest,payload,scopes,model_id,project_id,thread_id,mode,admission,on_abort,
             target_run_id,wait_for_run_id,status)
            VALUES(?,?,?,?,?,?,?,?,?::jsonb,?::jsonb,?,?,?,?,?,?,?,?,?)
            """,entryId,id,owner,seq,batch,key,hash,digest(in),encode(in),encode(scopes),model,conv.get("project_id"),
            conv.get("thread_id"),follow?"follow_up":"direct",immediate?"started":"queued",policy,target,target,
            immediate?"placed":"queued");
        changed(id);
        if(immediate)place(conv,entry(id,key),in,scopes);
        else refresh(id,queue(id));
        return receipt(entry(id,key),false);
    }

    private void place(Map<String,Object> conv,Map<String,Object> row,Input in,List<String> scopes){
        UUID id=(UUID)conv.get("id");
        Map<String, Object> page = in.page == null ? new LinkedHashMap<>() : new LinkedHashMap<>(in.page);
        if (in.approvalMode() != null && !in.approvalMode().isBlank()) {
            page.put("approvalMode", in.approvalMode());
        }
        var handle=conversations.placeAcceptedRun(null,number(conv.get("owner_id")),id,row.get("client_message_id").toString(),
                in.text,page,in.fileRefs,in.resourceRefs,row.get("model_id").toString(),scopes,in.humanInputResponse());
        if(handle.reused())throw conflict("KEY_CONFLICT","运行标识已被使用");
        UUID run=handle.runId();
        db.update("""
            UPDATE ai_conversation_inbox SET dispatched_run_id=?,user_message_id=(SELECT basis_message_id FROM ai_run WHERE id=?),
              status='placed',updated_at=now(),revision=revision+1 WHERE id=?
            """,run,run,row.get("id"));
        if(row.get("batch_id")!=null){
            db.update("""
                UPDATE ai_conversation_inbox SET wait_for_run_id=?,revision=revision+1,updated_at=now()
                WHERE conversation_id=? AND batch_id=? AND status='queued'
                """,run,id,row.get("batch_id"));
            changed(id);
        }
    }

    private List<UUID> sources(UUID id,Object batch){
        var rows=db.queryForList("""
                SELECT target_run_id,dispatched_run_id FROM ai_conversation_inbox
                WHERE conversation_id=? AND batch_id=? ORDER BY seq
                """,id,batch);
        Set<UUID> ids=new LinkedHashSet<>();
        for(var r:rows){
            if(r.get("target_run_id")!=null)ids.add((UUID)r.get("target_run_id"));
            if(r.get("dispatched_run_id")!=null)ids.add((UUID)r.get("dispatched_run_id"));
        }
        return List.copyOf(ids);
    }

    private FollowUpGate.Decision refresh(UUID id,List<Map<String,Object>> pending){
        FollowUpGate.Decision d=new FollowUpGate.Decision("ready",null,List.of(),false,false);
        if(!pending.isEmpty()){
            Object batch=pending.get(0).get("batch_id");
            d=gate.evaluate(id,sources(id,batch));
            String hard=hardBlock(id);
            if(d.cancelled() && hard==null){
                int n=db.update("""
                    UPDATE ai_conversation_inbox SET status='unanswered',reason='aborted',revision=revision+1,
                      settled_at=now(),updated_at=now() WHERE conversation_id=? AND batch_id=?
                      AND status='queued' AND on_abort='withdraw'
                    """,id,batch);
                if(n>0){changed(id);return refresh(id,queue(id));}
            }
            if(hard==null && gis(id))hard="GIS_PENDING";
            if(hard==null && !consuming(number(pending.get(0).get("owner_id"))))hard="SCHEDULING_DISABLED";
            if(hard!=null)d=new FollowUpGate.Decision("OUTCOME_UNKNOWN".equals(hard)?"held":"waiting",hard,List.of(hard),false,false);
            else {
                var failures=db.queryForList("""
                     SELECT id FROM ai_conversation_inbox WHERE conversation_id=? AND batch_id=?
                       AND status='unanswered' AND dispatched_run_id IS NULL AND reason<>'aborted' ORDER BY seq
                     """,UUID.class,id,batch);
                if(!failures.isEmpty() && ("ready".equals(d.state())||d.canDrain())){
                    var blockers=new ArrayList<>(d.blockerIds());
                    failures.forEach(x->blockers.add(x.toString()));
                    d=new FollowUpGate.Decision("held","INVALID_CONTEXT",blockers,true,false);
                }
            }
        }
        String blockers=encode(d.blockerIds());
        db.update("""
            UPDATE ai_inbox_schedule SET state=?,reason=?,blockers=?::jsonb,can_drain=?,inbox_revision=inbox_revision+1,
              grant_entry=NULL,grant_until=NULL WHERE conversation_id=? AND
              (state,reason,blockers,can_drain) IS DISTINCT FROM (?,?,?::jsonb,?)
            """,d.state(),d.reasonCode(),blockers,d.canDrain(),id,d.state(),d.reasonCode(),blockers,d.canDrain());
        return d;
    }

    private boolean visible(Map<String,Object> row, List<String> allowed, Map<String,Object> conversation) {
        List<String> scopes=read(row.get("scopes"),new TypeReference<>(){});
        return !scopes.isEmpty() && allowed.containsAll(scopes)
                && Objects.equals(conversation.get("project_id"),row.get("project_id"))
                && Objects.equals(conversation.get("thread_id"),row.get("thread_id"))
                && attachmentsVisible(row);
    }

    private boolean attachmentsVisible(Map<String,Object> row) {
        Input input=read(row.get("payload"),new TypeReference<>(){});
        if(input.fileRefs.isEmpty())return true;
        // A read must never bind an unassigned file to this conversation.
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT NOT EXISTS (
                    SELECT FROM jsonb_array_elements_text(?::jsonb) AS ref(id)
                    WHERE NOT EXISTS (SELECT FROM ai_attachment a WHERE a.id=ref.id::uuid
                        AND a.owner_id=? AND a.conversation_id=? AND a.expires_at>now()))
                """, Boolean.class,encode(input.fileRefs),row.get("owner_id"),row.get("conversation_id")));
    }

    @Transactional
    public Map<String,Object> inbox(long owner,UUID id){
        var conv=conversations.lockConversation(owner,id);
        var out=new LinkedHashMap<String,Object>(capabilities(owner));
        var s=one("SELECT * FROM ai_inbox_schedule WHERE conversation_id=?",id);
        var items=new ArrayList<Map<String,Object>>();
        var failure=one("""
            SELECT id,scopes,project_id,thread_id,owner_id,conversation_id,payload,payload->>'text' AS text,reason FROM ai_conversation_inbox
            WHERE conversation_id=? AND mode='follow_up' AND status='unanswered' AND reason<>'aborted'
              AND payload->>'text' IS NOT NULL ORDER BY seq DESC LIMIT 1
            """,id);
        var pending=queue(id);
        var allowed=pending.isEmpty() && failure==null ? List.<String>of() : access.currentScopes(owner);
        for(var r:pending){
            var item=new LinkedHashMap<String,Object>();
            Input in=read(r.get("payload"),new TypeReference<>(){});
            item.put("entryId",r.get("id"));
            item.put("revision",r.get("revision"));
            if(visible(r,allowed,conv)){
                item.put("text",in.text);
                item.put("payload",in);
            }else{
                item.put("text","权限或会话归属已变化，可撤回此待办");
                item.put("redacted",true);
            }
            item.put("allowedActions",!item.containsKey("redacted") && accepting(owner)
                    ? List.of("edit","withdraw") : List.of("withdraw"));
            item.put("status",r.get("status"));
            item.put("targetRunId",r.get("target_run_id"));
            item.put("onAbort",r.get("on_abort"));
            items.add(item);
        }
        out.put("items",items);
        out.put("total",items.size());
        out.put("headId",items.isEmpty()?null:items.get(0).get("entryId"));
        out.put("inboxRevision",s==null?0:s.get("inbox_revision"));
        out.put("state",s==null?"ready":s.get("state"));
        out.put("reasonCode",s==null?null:s.get("reason"));
        out.put("canDrain",!items.isEmpty() && !items.get(0).containsKey("redacted") && s!=null && Boolean.TRUE.equals(s.get("can_drain")) && consuming(owner));
        out.put("blockerIds",s==null?List.of():read(s.get("blockers"),new TypeReference<List<String>>(){}));
        var active=one("SELECT id FROM ai_run WHERE conversation_id=? AND state='running'",id);
        out.put("activeRunId",active==null?null:active.get("id"));
        out.put("pendingReplyRunId",active==null?pendingReply(id):null);
        var latest=one("""
            SELECT d.state,d.interaction_state FROM ai_inbox_schedule s JOIN ai_run_dispatch d ON d.run_id=s.latest_run_id
            WHERE s.conversation_id=?
            """,id);
        if(latest!=null){
            out.put("dispatchState",latest.get("state"));
            if("unknown".equals(latest.get("interaction_state")) && active==null)out.put("reasonCode","OUTCOME_UNKNOWN");
        }
        if(failure!=null && visible(failure,allowed,conv))out.put("latestFailure",Map.of("entryId",failure.get("id"),"text",failure.get("text"),
                "reasonCode",failure.get("reason").toString().toUpperCase(Locale.ROOT)));
        return out;
    }

    @Transactional
    public Map<String,Object> lookup(long owner,UUID id,String key){
        conversations.lockConversation(owner,id);
        var r=entry(id,key);
        if(r==null)throw new BusinessException(404,"未找到该提交");
        return receipt(r,true);
    }
    private Map<String,Object> priorCommand(long owner,UUID id,UUID key){
        return one("SELECT * FROM ai_inbox_command WHERE owner_id=? AND conversation_id=? AND request_id=?",owner,id,key);
    }
    @Transactional
    public Map<String,Object> commandResult(long owner,UUID id,UUID key){
        conversations.lockConversation(owner,id);
        var cmd=priorCommand(owner,id,key);
        if(cmd==null)throw new BusinessException(404,"命令不存在");
        Map<String,Object> out=read(cmd.get("result"),new TypeReference<>(){});
        if(out.get("entryId")!=null){
            var r=one("SELECT * FROM ai_conversation_inbox WHERE conversation_id=? AND id=?",id,uuid(out.get("entryId")));
            if(r!=null)out.put("current",receipt(r,true));
        }
        return out;
    }
    @Transactional
    public Map<String,Object> command(long owner,UUID id,String action,UUID selected,Map<String,Object> body){
        var conv=lock(owner,id);
        UUID key=uuid(body.get("requestId"));
        String hash=digest(Arrays.asList(action,id,selected,body));
        var old=priorCommand(owner,id,key);
        if(old!=null){
            if(!hash.equals(old.get("digest")))throw conflict("KEY_CONFLICT","命令已被使用");
            return commandResult(owner,id,key);
        }
        var pending=queue(id);
        var d=refresh(id,pending);
        pending=queue(id);
        var s=schedule(id);
        if(selected!=null){
            var row=one("SELECT * FROM ai_conversation_inbox WHERE id=? AND conversation_id=?",selected,id);
            if(row==null)throw new BusinessException(404,"待办不存在");
            if(!"queued".equals(row.get("status")))throw conflict("ALREADY_PLACED","该待办已处理，请刷新");
            if(number(row.get("revision"))!=number(body.get("expectedRevision")))
                throw conflict("REVISION_CHANGED","待办已变化，请刷新");
            if(action.equals("withdraw"))withdraw(selected);
            else{
                if(!accepting(owner))throw conflict("FOLLOW_UP_DISABLED","排队已关闭");
                if(!visible(row,access.currentScopes(owner),conv))throw new BusinessException(403,"权限或会话归属已变化");
                if(!(body.get("payload") instanceof Map<?,?> payload))throw invalid();
                Map<String,Object> data=read(encode(payload),new TypeReference<>(){});
                if(body.containsKey("mode") || !Set.of("text","modelId","page","fileRefs","resourceRefs","regenerate")
                        .containsAll(data.keySet()))throw invalid();
                var in=input(data);
                if(in.regenerate)throw invalid();
                validate(owner,id,in);
                capacity(id,in,selected);
                String model=gateway.resolveAndValidateModel(in.modelId==null?row.get("model_id").toString():in.modelId);
                db.update("""
                    UPDATE ai_conversation_inbox SET payload=?::jsonb,current_digest=?,model_id=?,revision=revision+1,
                    updated_at=now() WHERE id=?
                    """,encode(in),digest(in),model,selected);
            }
            changed(id);
        }else{
            if(number(s.get("inbox_revision"))!=number(body.get("expectedInboxRevision"))||pending.isEmpty())
                throw conflict("REVISION_CHANGED","队列已变化，请刷新");
            if(action.equals("clear")){
                if(!(body.get("entryIds") instanceof List<?> list) || list.isEmpty())throw invalid();
                var ids=list.stream().map(FollowUpService::uuid).toList();
                if(!pending.stream().map(r->r.get("id")).toList().containsAll(ids))
                    throw conflict("REVISION_CHANGED","待办已被领取");
                ids.forEach(this::withdraw);
                changed(id);
            }else{
                selected=uuid(body.get("headId"));
                var head=pending.get(0);
                if(!visible(head,access.currentScopes(owner),conv))throw new BusinessException(403,"权限或会话归属已变化");
                if(!consuming(owner) || !d.canDrain() || !head.get("id").equals(selected)
                        || number(head.get("revision"))!=number(body.get("expectedRevision"))
                        || !d.blockerIds().equals(body.get("acknowledgedBlockerIds")))
                    throw conflict("REVISION_CHANGED","请重新核对当前队首和阻塞原因");
                db.update("""
                    UPDATE ai_inbox_schedule SET grant_entry=?,grant_revision=?,grant_until=now()+interval '60 seconds',
                    grant_blockers=blockers,wake_at=now(),inbox_revision=inbox_revision+1 WHERE conversation_id=?
                    """,selected,head.get("revision"),id);
            }
        }
        refresh(id,queue(id));
        var result=new LinkedHashMap<String,Object>();
        result.put("requestId",key);
        result.put("entryId",selected);
        result.put("inboxRevision",schedule(id).get("inbox_revision"));
        if(selected!=null)result.putAll(receipt(db.queryForMap("SELECT * FROM ai_conversation_inbox WHERE id=?",selected),false));
        if(db.update("""
            INSERT INTO ai_inbox_command(owner_id,request_id,conversation_id,action,digest,result)
            VALUES(?,?,?,?,?,?::jsonb) ON CONFLICT DO NOTHING
            """,owner,key,id,action,hash,encode(result))!=1)throw conflict("KEY_CONFLICT","命令已被使用");
        return result;
    }
    private void withdraw(UUID selected){
        db.update("""
            UPDATE ai_conversation_inbox SET status='unanswered',reason='aborted',revision=revision+1,
            updated_at=now(),settled_at=now() WHERE id=? AND status='queued'
            """,selected);
    }

    // Keep admission hashes for idempotency. Never discard input needed to reconcile an in-flight run.
    @Scheduled(fixedDelay=3600000)
    void expirePayloads(){
        db.update("""
            WITH expired AS (
                SELECT i.id FROM ai_conversation_inbox i
                WHERE i.status IN ('done','unanswered') AND i.payload<>'{}'::jsonb
                  AND i.settled_at < now() - make_interval(days => ?)
                  AND NOT EXISTS (SELECT FROM ai_run_dispatch d WHERE d.run_id=i.dispatched_run_id
                      AND (d.state NOT IN ('settled','cancelled') OR d.interaction_state IS DISTINCT FROM 'clear'))
                ORDER BY i.settled_at LIMIT 500 FOR UPDATE SKIP LOCKED
            )
            UPDATE ai_conversation_inbox i SET payload='{}',scopes='[]' FROM expired e WHERE i.id=e.id
            """,Math.max(1,payloadDays));
    }

    // No network work under the queue lock. A crash releases the database locks;
    // the separate run dispatch lease owns all work after local placement.
    @Scheduled(fixedDelayString="${omni.follow-up.poll-ms:1000}")
    public void poll(){
        var due=db.queryForList("""
            SELECT s.conversation_id,c.owner_id FROM ai_inbox_schedule s JOIN ai_conversation c ON c.id=s.conversation_id
            WHERE s.wake_at<=now() AND EXISTS(SELECT FROM ai_conversation_inbox i WHERE i.conversation_id=c.id AND i.status='queued')
            ORDER BY s.wake_at LIMIT 32
            """);
        for(var row:due){
            UUID id=(UUID)row.get("conversation_id");
            long owner=number(row.get("owner_id"));
            try{
                tx.executeWithoutResult(t->tick(owner,id));
            }catch(Exception failure){
                log.warn("Queue check deferred conversation={} cause={}",id,failure.getClass().getSimpleName());
                db.update("UPDATE ai_inbox_schedule SET wake_at=now()+interval '5 seconds' WHERE conversation_id=? AND wake_at<=now()",id);
            }
        }
    }
    private void tick(long owner,UUID id){
        db.execute("SET LOCAL lock_timeout = '500ms'");
        var conv=lock(owner,id);
        int claimed=db.update("""
            UPDATE ai_inbox_schedule SET wake_at=now()+interval '2 seconds'
            WHERE conversation_id=? AND wake_at<=now()
            """,id);
        if(claimed==0)return;
        refresh(id,queue(id));
        var pending=queue(id);
        if(!consuming(owner)||pending.isEmpty())return;
        var head=pending.get(0);
        var s=schedule(id);
        boolean approved=Boolean.TRUE.equals(s.get("can_drain")) && Boolean.TRUE.equals(s.get("valid_grant"))
                && head.get("id").equals(s.get("grant_entry")) && head.get("revision").equals(s.get("grant_revision"))
                && s.get("blockers").toString().equals(String.valueOf(s.get("grant_blockers")));
        if(!"ready".equals(s.get("state"))&&!approved)return;
        if (one("SELECT id FROM ai_run WHERE conversation_id=? AND state='running'",id)!=null)return;
        checkHard(id);
        Input in=read(head.get("payload"),new TypeReference<>(){});
        List<String> scopes=read(head.get("scopes"),new TypeReference<>(){});
        try{
            if(!Objects.equals(head.get("project_id"),conv.get("project_id")) ||
                    !Objects.equals(head.get("thread_id"),conv.get("thread_id")) || Boolean.TRUE.equals(conv.get("archived")))
                throw conflict("INVALID_CONTEXT","会话归属已变化");
            if(scopes.isEmpty() || !access.currentScopes(owner).containsAll(scopes))throw new BusinessException(403,"工具权限已变化");
            gateway.resolveAndValidateModel(head.get("model_id").toString());
            validate(owner,id,in);
        }catch(BusinessException ex){
            if(ex.getCode()>=500)throw ex;
            String reason=switch(ex.getCode()){
                case 410 -> "attachment_expired";
                case 401,403 -> "access_revoked";
                default -> "invalid_context";
            };
            db.update("""
                UPDATE ai_conversation_inbox SET status='unanswered',reason=?,revision=revision+1,
                updated_at=now(),settled_at=now() WHERE id=?
                """,reason,head.get("id"));
            changed(id);
            refresh(id,queue(id));
            return;
        }
        place(conv,head,in,scopes);
        refresh(id,queue(id));
    }
}
