package com.datacollect.ai.execution;

import com.datacollect.ai.conversation.AiV2Controller;
import com.datacollect.ai.conversation.ApprovalService;
import com.datacollect.ai.conversation.ConversationService;
import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.BusinessException;
import com.datacollect.governance.mcp.ToolRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;

@Service
public class ExecutionControlService {
    private final JdbcTemplate jdbc;
    private final ControlRequests requests;
    private final TransactionTemplate tx;
    private final ConversationService conversations;
    private final BusinessInstanceStopAdapter instances;
    private final ToolRegistry tools;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @Lazy
    private ApprovalService approvals;
    @Value("${omni.control.guarded-stop:false}") private boolean guarded;
    @Value("${omni.control.plan-cancel:false}") private boolean independent;
    @Value("${omni.control.instance-stop:false}") private boolean stream;

    public ExecutionControlService(JdbcTemplate jdbc, ControlRequests requests, TransactionTemplate tx,
                                   @Lazy ConversationService conversations, BusinessInstanceStopAdapter instances,
                                   @Lazy ToolRegistry tools) {
        this.jdbc = jdbc;
        this.requests = requests;
        this.tx = tx;
        this.conversations = conversations;
        this.instances = instances;
        this.tools = tools;
    }

    private boolean mayStop(Long owner) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof AuthPrincipal user && owner.equals(user.userId())
                && tools.findDefinition("realtime_stop").filter(d -> AiV2Controller.isToolAllowedForUser(user,d)).isPresent();
    }

    public Map<String,Object> capabilities(Long owner) {
        return Map.of("guardedStop",guarded,"planCancel",independent,
                "instanceStop",stream && mayStop(owner) ? List.of("stream") : List.of(),"panelItemsVersion",0);
    }

    public Map<String,Object> stopInstance(Long owner, String ref, Map<String,Object> body) {
        if (!stream || !mayStop(owner)) throw new BusinessException(403,"无权停止业务任务");
        return instances.stop(owner,ref,body);
    }

    private Map<String,Object> active(UUID plan) {
        var hits = jdbc.queryForList("""
                SELECT r.id,r.conversation_id,c.title,c.owner_id,c.deleted_at FROM ai_run r
                JOIN ai_conversation c ON c.id=r.conversation_id WHERE r.plan_id=? AND r.state IN ('running','waiting_approval')
                """,plan);
        return hits.isEmpty() ? null : hits.get(0);
    }

    @SuppressWarnings("unchecked")
    public void decorate(Long owner, Map<String,Object> plan) {
        var bound = active(UUID.fromString(plan.get("id").toString()));
        var control = new LinkedHashMap<String,Object>();
        String reason = null;
        if (bound != null && (!owner.equals(bound.get("owner_id")) || bound.get("deleted_at") != null)) {
            reason = "无法确认绑定会话";
        } else {
            control.put("boundRun",bound == null ? null : Map.of("runId",bound.get("id"),
                    "conversationId",bound.get("conversation_id"),"title",Objects.toString(bound.get("title"),"未命名会话")));
            if (!Set.of("planned","running","failed").contains(plan.get("state"))) reason = "计划已结束";
        }
        control.put("canCancel",reason == null);
        control.put("blockedReason",reason);
        plan.put("control",control);
        boolean permitted = stream && mayStop(owner);
        for (var step : (List<Map<String,Object>>) plan.get("steps")) {
            instances.decorate(owner,step);
            if (!permitted && step.get("stopControl") instanceof Map<?,?> raw && Boolean.TRUE.equals(raw.get("supported"))) {
                var stop = new LinkedHashMap<>((Map<String,Object>)raw);
                stop.put("allowed",false);
                stop.put("canStop",false);
                stop.put("reason",stream ? "无权停止任务" : "当前未开放停止任务");
                step.put("stopControl",stop);
            }
        }
    }

    @org.springframework.transaction.annotation.Transactional(readOnly=true,
            isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Map<String,Object> lookup(Long owner, UUID id) {
        var rows = jdbc.queryForList("SELECT * FROM ai_control_request WHERE owner_id=? AND request_id=?",owner,id);
        if (rows.isEmpty()) throw new BusinessException(404,"未查询到控制请求");
        var row = rows.get(0);
        if ("instance_stop".equals(row.get("action")) && !mayStop(owner)) throw new BusinessException(403,"无权查询任务");
        if (row.get("plan_id") instanceof UUID p) plan(owner,p,false);
        if (row.get("run_id") instanceof UUID r) run(owner,r,false);
        var result = requests.read(row.get("result"));
        result.put("action",row.get("action"));
        result.put("target",row.get("target"));
        if (row.get("operation_id")!=null) result.put("operationId",row.get("operation_id"));
        result.putIfAbsent("requestId",id);
        result.put("updatedAt",row.get("updated_at"));
        result.put("status",result.getOrDefault("stopState",result.get("upstreamState")));
        return result;
    }

    private static UUID id(Map<String,Object> body, String key, boolean nullable) {
        Object raw = body.get(key);
        if (nullable && raw == null && body.containsKey(key)) return null;
        if (raw instanceof String s && s.length()==36) {
            try { UUID parsed = UUID.fromString(s); if (parsed.toString().equalsIgnoreCase(s)) return parsed; } catch (IllegalArgumentException ignored) {}
        }
        throw new BusinessException(400,"缺少或无效的 "+key);
    }

    private static Long revision(Map<String,Object> body,String key,boolean empty) {
        Object v = body.get(key);
        if (empty && body.containsKey(key) && v==null) return null;
        if (!empty && (v instanceof Long || v instanceof Integer) && ((Number)v).longValue()>=0)
            return ((Number)v).longValue();
        throw new BusinessException(400,"计划版本与绑定参数不匹配");
    }

    private record Intent(UUID request, UUID conversation, UUID plan, Long revision, UUID run, String action,
                          Map<String,Object> body, UUID sourceRun) {}

    public Map<String,Object> stop(Long owner, UUID run, Map<String,Object> body) {
        if (!guarded) throw new BusinessException(403,"未开放受保护停止");
        UUID plan = id(body,"expectedPlanId",true);
        return execute(owner,new Intent(id(body,"requestId",false),id(body,"conversationId",false),plan,
                revision(body,"expectedPlanRevision",plan==null),run,"run_stop",body,null));
    }

    public Map<String,Object> cancelPlan(Long owner, UUID plan, Map<String,Object> body) {
        return cancelPlanFromTool(owner,plan,body,null);
    }

    public Map<String,Object> cancelPlanFromTool(Long owner, UUID plan, Map<String,Object> body, UUID sourceRun) {
        if (!independent) throw new BusinessException(403,"未开放取消计划");
        UUID run = id(body,"expectedRunId",true);
        UUID conversation = id(body,"expectedRunConversationId",true);
        if ((run==null)!=(conversation==null)) throw new BusinessException(400,"运行与会话必须成对提供");
        return execute(owner,new Intent(id(body,"requestId",false),conversation,plan,
                revision(body,"revision",false),run,"plan_cancel",body,sourceRun));
    }

    public String legacy(Long owner, UUID run, String reason) {
        return (String)execute(owner,new Intent(UUID.randomUUID(),null,null,null,run,"legacy_cancel",
                Map.of("reason",Objects.toString(reason,"")),null)).get("state");
    }

    private Map<String,Object> run(Long owner, UUID id, boolean lock) {
        var rows = jdbc.queryForList("""
                SELECT r.* FROM ai_run r JOIN ai_conversation c ON c.id=r.conversation_id
                WHERE r.id=? AND c.owner_id=? AND c.deleted_at IS NULL
                """ + (lock ? " FOR UPDATE OF r" : ""),id,owner);
        if (rows.isEmpty()) throw new BusinessException(404,"运行不存在");
        return rows.get(0);
    }

    private Map<String,Object> plan(Long owner, UUID id, boolean lock) {
        var rows = jdbc.queryForList("""
                SELECT p.* FROM ai_plan p JOIN ai_conversation c ON c.id=p.conversation_id
                WHERE p.id=? AND p.owner_id=? AND c.owner_id=? AND c.deleted_at IS NULL
                """ + (lock ? " FOR UPDATE OF p" : ""),id,owner,owner);
        if (rows.isEmpty()) throw new BusinessException(404,"计划不存在");
        return rows.get(0);
    }

    private static final class BindingChanged extends RuntimeException {}

    private Map<String,Object> execute(Long owner, Intent i) {
        if (i.body.get("reason")!=null && !(i.body.get("reason") instanceof String))
            throw new BusinessException(400,"取消原因格式无效");
        // An unbound run may acquire a plan between discovery and locking. Never invert the lock order.
        String[] releaseThreadId = new String[1];
        for (int attempt=0; attempt<2; attempt++) {
            releaseThreadId[0] = null;
            try {
                Map<String, Object> result = tx.execute(status -> apply(owner, i, releaseThreadId));
                if (approvals != null && releaseThreadId[0] != null) {
                    approvals.awaitPendingRelease(releaseThreadId[0], 15_000L);
                }
                return result;
            }
            catch (BindingChanged ex) { /* Rediscover the plan, then validate the original intent. */ }
        }
        throw new BusinessException(409,"运行绑定已变更，请刷新后重新确认");
    }

    private Map<String,Object> apply(Long owner, Intent i, String[] releaseThreadId) {
        boolean byPlan = "plan_cancel".equals(i.action);
        boolean legacy = "legacy_cancel".equals(i.action);
        var candidate = byPlan ? plan(owner,i.plan,false) : run(owner,i.run,false);
        UUID planId = byPlan ? i.plan : (UUID)candidate.get("plan_id");
        String target = (byPlan ? i.plan : i.run).toString();
        var replay = requests.replay(owner,i.request,i.action,target,i.body);
        if (replay!=null) {
            if (replay.get("runId")!=null) run(owner,UUID.fromString(replay.get("runId").toString()),false);
            if (replay.get("planId")!=null) plan(owner,UUID.fromString(replay.get("planId").toString()),false);
            return replay;
        }
        var p = planId==null ? null : plan(owner,planId,true);
        String planState = p==null ? null : (String)p.get("state");
        Long version = p==null ? null : ((Number)p.get("revision")).longValue();
        boolean already = byPlan && "cancelled".equals(planState);
        var binding = byPlan && !already ? active(planId) : null;
        UUID runId = byPlan ? (binding==null ? null : (UUID)binding.get("id")) : i.run;
        UUID cid = (UUID)(binding==null ? candidate : binding).get("conversation_id");
        UUID home = p==null ? cid : (UUID)p.get("conversation_id");
        UUID sourceConversation = i.sourceRun==null ? cid : (UUID)run(owner,i.sourceRun,false).get("conversation_id");
        var locked = jdbc.queryForList("""
                SELECT id FROM ai_conversation WHERE id IN (?,?,?) AND owner_id=? AND deleted_at IS NULL ORDER BY id FOR UPDATE
                """,UUID.class,cid,home,sourceConversation,owner);
        if (!locked.containsAll(List.of(cid,home,sourceConversation)))
            throw new BusinessException(404,"关联会话不可用");
        if (i.sourceRun!=null) {
            jdbc.queryForList("SELECT id FROM ai_run WHERE id IN (?,?) ORDER BY id FOR UPDATE",i.sourceRun,runId);
            if (!"running".equals(run(owner,i.sourceRun,false).get("state")))
                throw new BusinessException(409,"发起取消的运行已结束");
        }
        var r = runId==null ? null : run(owner,runId,true);
        if (r!=null && !Objects.equals(planId,r.get("plan_id"))) throw new BindingChanged();
        String state = r==null ? null : (String)r.get("state");
        boolean waitingApproval = "waiting_approval".equals(state);
        boolean running = "running".equals(state) || waitingApproval;
        if (!byPlan && !legacy && !cid.equals(i.conversation)) throw new BusinessException(409,"运行所属会话不匹配");
        if (byPlan && "succeeded".equals(planState)) throw new BusinessException(409,"计划已经成功");
        if (!already && !legacy && (byPlan || running) &&
                (!Objects.equals(runId,i.run) || !Objects.equals(planId,i.plan) || !Objects.equals(version,i.revision)
                        || (runId!=null && !cid.equals(i.conversation))))
            throw new BusinessException(409,"计划版本或绑定已改变，请刷新后重新确认");

        String upstream = "not_required";
        if (running || (byPlan && !already)) {
            PlanStateTransitions.cancelReserved(jdbc,planId,runId);
            if (p!=null && Set.of("planned","running","failed").contains(planState)) {
                jdbc.update("UPDATE ai_step SET state='cancelled',updated_at=now() WHERE plan_id=? AND state='pending'",planId);
                jdbc.update("UPDATE ai_plan SET state='cancelled',revision=revision+1,updated_at=now() WHERE id=?",planId);
                version++;
                planState="cancelled";
            }
            if (running) {
                jdbc.update("UPDATE ai_run SET state='cancelled',updated_at=now() WHERE id=?",runId);
                state="cancelled";
                if (waitingApproval) {
                    if (approvals != null) {
                        releaseThreadId[0] = approvals.cancelPendingApprovalsForRun(owner, runId, (String) i.body.get("reason"));
                    }
                    upstream = "acknowledged";
                } else if (r.get("upstream_run_id")!=null || !Boolean.FALSE.equals(r.get("upstream_dispatched"))) {
                    upstream="pending";
                }
                conversations.appendCancellation(runId,(String)i.body.get("reason"));
            }
        }
        var result = new LinkedHashMap<String,Object>();
        result.put("runId",runId);
        result.put("state",state);
        result.put("planId",planId);
        result.put("planState",planState);
        result.put("revision",version);
        result.put("upstreamState",upstream);
        requests.record(owner,i.request,i.action,target,i.body,cid,runId,planId,null,result);
        return result;
    }
}
