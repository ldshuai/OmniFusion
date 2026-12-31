package com.datacollect.ai.conversation;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.Map;
import com.datacollect.ai.gateway.DeerFlowSessionClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.test.util.ReflectionTestUtils;

import static org.mockito.Mockito.*;

import static org.junit.jupiter.api.Assertions.*;

/** PostgreSQL dependency probes against a transaction-local schema, without touching existing tables. */
@EnabledIfEnvironmentVariable(named="FOLLOWUP_TEST_JDBC_URL", matches="jdbc:postgresql:.*")
class FollowUpGateTest {
    private SingleConnectionDataSource ds;
    private JdbcTemplate jdbc;
    private FollowUpGate gate;
    private final UUID cid = UUID.randomUUID(), msg = UUID.randomUUID(), run = UUID.randomUUID();

    @BeforeEach void setup() throws Exception {
        ds = new SingleConnectionDataSource(System.getenv("FOLLOWUP_TEST_JDBC_URL"),
                System.getenv("FOLLOWUP_TEST_USER"),System.getenv("FOLLOWUP_TEST_PASSWORD"),true);
        ds.getConnection().setAutoCommit(false);
        jdbc = new JdbcTemplate(ds);
        String schema = "followup_test_" + cid.toString().replace("-","");
        jdbc.execute("CREATE SCHEMA " + schema);
        jdbc.execute("SET LOCAL search_path TO " + schema);
        for (int version : new int[]{19,20,23,27,33,34,35}) {
            try (var paths = Files.list(Path.of("src/main/resources/db/migration"))) {
                jdbc.execute(Files.readString(paths.filter(f -> f.getFileName().toString().startsWith("V"+version+"__"))
                        .findFirst().orElseThrow()));
            }
        }
        jdbc.execute("CREATE TABLE task_instance(id bigint PRIMARY KEY,status text)");
        jdbc.execute("CREATE TABLE data_export_job(id bigint PRIMARY KEY,status text)");
        conversation(cid);
        jdbc.update("INSERT INTO ai_message(id,conversation_id,ordinal,role,body) VALUES(?,?,1,'assistant','done')",msg,cid);
        jdbc.update("""
            INSERT INTO ai_run(id,conversation_id,state,answer_message_id,client_message_id,request_digest)
            VALUES(?,?,'done',?,'first','digest')
            """,run,cid,msg);
        gate = new FollowUpGate(jdbc);
    }

    private void conversation(UUID id) {
        jdbc.update("INSERT INTO ai_conversation(id,owner_id,thread_id,model) VALUES(?,1,?,'test')", id,id.toString());
    }

    @AfterEach void cleanup() throws Exception {
        if (ds != null) {
            try { ds.getConnection().rollback(); }
            finally { ds.destroy(); }
        }
    }

    private FollowUpGate.Decision result() {
        return gate.evaluate(cid,List.of(run));
    }

    @Test void unrelatedSuccessCannotClearUnknownOrMissingHistory() {
        UUID later = UUID.randomUUID();
        jdbc.update("UPDATE ai_run SET state='failed'");
        jdbc.update("""
            INSERT INTO ai_run(id,conversation_id,state,answer_message_id,client_message_id,request_digest)
            VALUES(?,?,'done',?,'new','digest')
            """,later,cid,msg);
        assertEquals("RUN_FAILED",result().reasonCode());
        assertEquals("ready",gate.evaluate(cid,List.of(later)).state());
        assertEquals("OUTCOME_UNKNOWN",gate.evaluate(cid,List.of()).reasonCode());
        jdbc.update("""
            INSERT INTO ai_operation(id,owner_id,run_id,action_key,tool,state,input_digest,receipt)
            VALUES(?,1,?,'rerun','ops_rerun','succeeded','x','{"data":{"instanceRef":"external:9"}}')
            """,UUID.randomUUID(),run);
        assertEquals("OUTCOME_UNKNOWN",result().reasonCode());
        assertFalse(result().canDrain());
    }

    @Test void lateConfirmationOfStopDoesNotEraseTheOriginalCancellation() {
        jdbc.update("UPDATE ai_run SET state='cancelled'");
        jdbc.update("""
            INSERT INTO ai_control_request(owner_id,request_id,action,target,input_digest,run_id,result)
            VALUES (1,?,'run_stop','abc','abc',?,'{"upstreamState":"pending"}')
            """,UUID.randomUUID(),run);
        assertFalse(result().canDrain());
        assertFalse(result().cancelled());
        assertEquals("CONTROL_PENDING",result().reasonCode());
        jdbc.update("UPDATE ai_control_request SET result='{\"upstreamState\":\"failed\"}'");
        assertEquals("OUTCOME_UNKNOWN",result().reasonCode());
        assertFalse(result().canDrain());
        jdbc.update("UPDATE ai_control_request SET result='{\"upstreamState\":\"acknowledged\"}'");
        assertEquals("PREDECESSOR_CANCELLED",result().reasonCode());
        assertTrue(result().cancelled());
        assertTrue(result().canDrain());
    }

    @Test void failureAndCancellationAreScopedToThePredecessor() {
        assertEquals("ready",result().state());
        jdbc.update("UPDATE ai_message SET body=?", " \n\t ");
        assertEquals("NO_ANSWER",result().reasonCode());
        jdbc.update("UPDATE ai_run SET state='cancelled'");
        assertTrue(result().cancelled());
        assertTrue(result().canDrain());
        UUID later = UUID.randomUUID();
        jdbc.update("""
            INSERT INTO ai_run(id,conversation_id,state,answer_message_id,client_message_id,request_digest)
            VALUES(?,?,'failed',null,'later','digest')
            """,later,cid);
        var next = gate.evaluate(cid,List.of(run,later));
        assertFalse(next.cancelled());
        assertEquals(2,next.blockerIds().size());
        assertEquals("OUTCOME_UNKNOWN",gate.evaluate(cid,List.of(UUID.randomUUID())).reasonCode());
    }

    @Test void planContinuedElsewhereAndOutstandingControlBlockConsumption() {
        UUID plan = UUID.randomUUID(), other = UUID.randomUUID(), step = UUID.randomUUID();
        conversation(other);
        jdbc.update("INSERT INTO ai_plan(id,conversation_id,owner_id,goal) VALUES(?,?,1,'goal')",plan,cid);
        jdbc.update("UPDATE ai_run SET plan_id=?",plan);
        jdbc.update("INSERT INTO ai_step(id,plan_id,step_key) VALUES(?,?,'step')",step,plan);
        assertEquals("PLAN_UNFINISHED",result().reasonCode());
        jdbc.update("""
            INSERT INTO ai_run(id,conversation_id,state,plan_id,client_message_id,request_digest)
            VALUES(?,?,'running',?,'continue','digest')
            """,UUID.randomUUID(),other,plan);
        assertEquals("waiting",result().state());
        jdbc.update("UPDATE ai_run SET state='done' WHERE conversation_id=?",other);
        jdbc.update("UPDATE ai_step SET state='succeeded'");
        jdbc.update("UPDATE ai_plan SET state='succeeded'");
        assertEquals("ready",result().state());
        jdbc.update("""
            INSERT INTO ai_run_dispatch(run_id,conversation_id,owner_id,origin,admission_key,request_digest,snapshot,state)
            SELECT id,conversation_id,1,'plan','key','digest','{}','verifying' FROM ai_run WHERE conversation_id=?
            """,other);
        assertEquals("OUTCOME_UNKNOWN",result().reasonCode());
        assertFalse(result().canDrain());
        jdbc.update("UPDATE ai_run_dispatch SET state='settled',interaction_state='pending'");
        assertEquals("held",result().state());
        assertFalse(result().canDrain());
        jdbc.update("UPDATE ai_run_dispatch SET interaction_state='clear'");
        assertEquals("ready",result().state());
        jdbc.update("""
            INSERT INTO ai_control_request(owner_id,request_id,action,target,input_digest,plan_id,result)
            VALUES (1,?,'instance_stop','abc','abc',?,'{"stopState":"requested"}')
            """,UUID.randomUUID(),plan);
        assertEquals("CONTROL_PENDING",result().reasonCode());
        jdbc.update("UPDATE ai_control_request SET result='{\"stopState\":\"unknown\"}'");
        assertEquals("OUTCOME_UNKNOWN",result().reasonCode());
        assertFalse(result().canDrain());
    }

    @Test void confirmedOperationStillRequiresTheActualInstance() {
        jdbc.update("""
            INSERT INTO ai_operation(id,owner_id,run_id,action_key,tool,state,input_digest,receipt)
            VALUES(?,1,?,'run','ops_rerun','succeeded','x','{"data":{"instanceRef":"task:42"}}')
            """,UUID.randomUUID(),run);
        assertEquals("OUTCOME_UNKNOWN",result().reasonCode());
        jdbc.update("INSERT INTO task_instance VALUES(42,'RUNNING')");
        assertEquals("waiting",result().state());
        jdbc.update("UPDATE task_instance SET status='FAILED'");
        assertTrue(result().canDrain());
        var failure = result().blockerIds();
        jdbc.update("UPDATE task_instance SET status='CANCELLED'");
        assertTrue(result().cancelled());
        assertNotEquals(failure,result().blockerIds());
        jdbc.update("UPDATE task_instance SET status='SUCCESS'");
        assertEquals("ready",result().state());
        jdbc.update("UPDATE ai_operation SET receipt=receipt || '{\"instanceRef\":\"task:43\"}'::jsonb");
        jdbc.update("INSERT INTO task_instance VALUES(43,'SUCCESS')");
        assertEquals("OUTCOME_UNKNOWN",result().reasonCode());
        assertFalse(result().canDrain());
        jdbc.update("UPDATE ai_operation SET receipt='{\"instanceRef\":\"export:66\"}',tool='portal_submit_async_export'");
        jdbc.update("INSERT INTO data_export_job VALUES(66,'DONE')");
        assertEquals("ready",result().state());
        jdbc.update("UPDATE ai_operation SET tool='etl_run_pipeline'");
        assertEquals("OUTCOME_UNKNOWN",result().reasonCode());
    }

    @Test void rerunsFollowNewChildInstanceAndNeverUseSuccessfulParentAsEvidence() {
        jdbc.update("INSERT INTO task_instance VALUES(10,'SUCCESS'),(11,'RUNNING')");
        jdbc.update("""
            INSERT INTO ai_operation(id,owner_id,run_id,action_key,tool,state,input_digest,receipt)
            VALUES(?,1,?,'rerun','ops_rerun','succeeded','x',
                   '{"data":{"taskType":"SPIDER","instanceId":10,"result":{"instanceId":11}}}')
            """,UUID.randomUUID(),run);
        assertEquals("waiting",result().state());
        jdbc.update("UPDATE task_instance SET status='FAILED' WHERE id=11");
        assertEquals("BUSINESS_FAILED",result().reasonCode());
        jdbc.update("UPDATE ai_operation SET receipt=replace(receipt::text,'SPIDER','QUALITY')::jsonb");
        assertEquals("BUSINESS_FAILED",result().reasonCode());
        jdbc.update("UPDATE task_instance SET status='SUCCESS' WHERE id=11");
        assertEquals("ready",result().state());
        jdbc.update("UPDATE ai_operation SET receipt=receipt #- '{data,result}'");
        assertEquals("OUTCOME_UNKNOWN",result().reasonCode());
        jdbc.update("UPDATE ai_operation SET tool='quality_run_plan',receipt='{\"data\":{\"instanceId\":11}}'");
        assertEquals("ready",result().state());
        jdbc.update("DELETE FROM task_instance WHERE id=11");
        assertEquals("OUTCOME_UNKNOWN",result().reasonCode());
    }

    @Test void streamIdentityAndPendingDeliveryPreventManualBypass() {
        UUID op=UUID.randomUUID(), job=UUID.randomUUID();
        jdbc.update("""
            INSERT INTO ai_operation(id,owner_id,run_id,action_key,tool,state,input_digest,receipt)
            VALUES(?,1,?,'run','realtime_start','succeeded','x','{"data":{"instanceRef":"stream:2"}}')
            """,op,run);
        assertFalse(result().canDrain());
        assertEquals("OUTCOME_UNKNOWN",result().reasonCode());
        jdbc.update("""
            INSERT INTO ai_stream_execution(execution_id,job_id,holder_id,owner_id,operation_id,state)
            VALUES(?,2,?,1,?,'cancelled')
            """,UUID.randomUUID(),UUID.randomUUID(),op);
        assertTrue(result().cancelled());
        jdbc.update("""
            INSERT INTO ai_gis_job(job_id,owner_id,conversation_id,thread_id,stage_run_id,origin_run_id,
                execution_state,delivery_state,delivery_key,inputs,ttl_seconds,download_expires_at)
            VALUES(?,1,?,'thread',?,?,'succeeded','pending_resume','job','{}',100,now())
            """,job,cid,run,run);
        assertFalse(result().canDrain());
        jdbc.update("UPDATE ai_gis_job SET delivery_state='delivered'");
        assertTrue(result().canDrain());
        jdbc.update("UPDATE ai_gis_job SET execution_state='unknown'");
        assertEquals("OUTCOME_UNKNOWN",result().reasonCode());
        assertFalse(result().canDrain());
    }

    private FollowUpService inbox() {
        var gateway=mock(DeerFlowSessionClient.class);
        when(gateway.resolveAndValidateModel("test")).thenReturn("test");
        var mapper=new ObjectMapper();
        var conversation=new ConversationService(jdbc,gateway,null,mapper);
        var access=mock(FollowUpAccess.class);
        when(access.currentScopes(1)).thenReturn(List.of("read"));
        var service=new FollowUpService(jdbc,mapper,conversation,gate,access,gateway,null);
        for(var f:List.of("enabled","dispatch","consume","idleStart"))ReflectionTestUtils.setField(service,f,true);
        jdbc.update("""
            INSERT INTO ai_run_dispatch(run_id,conversation_id,owner_id,origin,admission_key,request_digest,snapshot,state,interaction_state)
            VALUES(?,?,1,'user','key','digest','{}','settled','clear')
            """,run,cid);
        return service;
    }

    private Map<String,Object> follow(String key) {
        return Map.of("clientMessageId",key,"text","next","whenBusy","followUp","whenIdle","start","expectedRunId",run);
    }

    @Test void rolloutCannotBypassAdmissionAndExpiryPreservesKey() {
        var service=inbox();
        jdbc.update("UPDATE ai_run SET state='failed'");
        ReflectionTestUtils.setField(service,"owners","2, 3");
        assertEquals(false,service.capabilities(1).get("followUp"));
        assertEquals(true,service.capabilities(3).get("followUp"));
        assertThrows(FollowUpService.Problem.class,()->service.submit(1,cid,follow("f"),List.of("read")));
        ReflectionTestUtils.setField(service,"owners","1");
        var entry=(UUID)service.submit(1,cid,follow("f"),List.of("read")).get("entryId");
        service.command(1,cid,"withdraw",entry,Map.of("requestId",UUID.randomUUID(),"expectedRevision",1));
        jdbc.update("UPDATE ai_conversation_inbox SET settled_at=now()-interval '31 days'");
        service.expirePayloads();
        assertEquals("{}",jdbc.queryForObject("SELECT payload::text FROM ai_conversation_inbox",String.class));
        assertEquals(entry,service.submit(1,cid,follow("f"),List.of("read")).get("entryId"));
    }

    @Test void changedScopeHidesPayloadButAllowsWithdrawal() {
        var service=inbox();
        jdbc.update("UPDATE ai_run SET state='failed'");
        assertThrows(com.datacollect.common.BusinessException.class,
                ()->service.submit(1,cid,follow("restricted"),List.of("revoked")));
        var entry=(UUID)service.submit(1,cid,follow("restricted"),List.of("read")).get("entryId");
        when(((FollowUpAccess)ReflectionTestUtils.getField(service,"access")).currentScopes(1)).thenReturn(List.of());
        var result=service.inbox(1,cid);
        var item=(Map<?,?>)((List<?>)result.get("items")).get(0);
        assertEquals(true,item.get("redacted"));
        assertFalse(item.containsKey("payload"));
        assertEquals(false,result.get("canDrain"));
        service.command(1,cid,"withdraw",entry,Map.of("requestId",UUID.randomUUID(),"expectedRevision",1));
        assertEquals(0,service.inbox(1,cid).get("total"));
    }

    @Test void revokedAttachmentRedactsQueuedAndUnansweredCopiesWithoutRebinding() {
        var service=inbox();
        jdbc.update("UPDATE ai_run SET state='failed'");
        UUID attachment=UUID.randomUUID();
        jdbc.update("""
            INSERT INTO ai_attachment(id,owner_id,conversation_id,resource_ref,expires_at)
            VALUES(?,1,?,'file:test',now()+interval '1 hour')
            """,attachment,cid);
        var request=new java.util.HashMap<>(follow("attachment"));
        request.put("fileRefs",List.of(attachment.toString()));
        var entry=service.submit(1,cid,request,List.of("read")).get("entryId");
        var first=(Map<?,?>)((List<?>)service.inbox(1,cid).get("items")).get(0);
        assertTrue(first.containsKey("payload"));
        jdbc.update("UPDATE ai_attachment SET owner_id=2,conversation_id=NULL WHERE id=?",attachment);
        var masked=(Map<?,?>)((List<?>)service.inbox(1,cid).get("items")).get(0);
        assertEquals(true,masked.get("redacted"));
        assertFalse(masked.containsKey("payload"));
        jdbc.update("UPDATE ai_conversation_inbox SET status='unanswered',reason='access_revoked' WHERE id=?",entry);
        assertFalse(service.inbox(1,cid).containsKey("latestFailure"));
        assertNull(jdbc.queryForObject("SELECT conversation_id FROM ai_attachment WHERE id=?",UUID.class,attachment));
    }

    @Test void failureRequiresExplicitGrantAndCommandReplayCannotUndoEdits() {
        var service=inbox();
        jdbc.update("UPDATE ai_run SET state='failed'");
        var original=service.submit(1,cid,follow("f"),List.of("read"));
        assertEquals("held",original.get("state"));
        UUID entry=(UUID)original.get("entryId");
        var command=Map.<String,Object>of("requestId",UUID.randomUUID(),"expectedRevision",1,"payload",Map.of("text","edited"));
        service.command(1,cid,"edit",entry,command);
        service.command(1,cid,"edit",entry,command);
        assertEquals(2L,service.submit(1,cid,follow("f"),List.of("read")).get("revision"));
        assertEquals("edited",jdbc.queryForObject("SELECT payload->>'text' FROM ai_conversation_inbox",String.class));
        assertThrows(FollowUpService.Problem.class,()->service.command(1,cid,"withdraw",entry,command));
        var snapshot=service.inbox(1,cid);
        assertEquals(true,snapshot.get("canDrain"));
        var drain=Map.<String,Object>of("requestId",UUID.randomUUID(),"headId",entry,"expectedRevision",2,
                "acknowledgedBlockerIds",snapshot.get("blockerIds"),"expectedInboxRevision",snapshot.get("inboxRevision"));
        service.command(1,cid,"drain",null,drain);
        assertEquals(entry,jdbc.queryForObject("SELECT grant_entry FROM ai_inbox_schedule",UUID.class));
        service.submit(1,cid,follow("f2"),List.of("read"));
        assertNull(jdbc.queryForObject("SELECT grant_entry FROM ai_inbox_schedule",UUID.class));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM ai_run",Integer.class));
    }

    @Test void delayedFollowUpCannotBypassMissingEvidenceOrDifferentLatestRun() {
        var service=inbox();
        jdbc.update("UPDATE ai_run_dispatch SET interaction_state='unknown'");
        var problem=assertThrows(FollowUpService.Problem.class,()->service.submit(1,cid,follow("f"),List.of("read")));
        assertEquals("OUTCOME_UNKNOWN",problem.reason);
        jdbc.update("UPDATE ai_run_dispatch SET interaction_state='clear'");
        jdbc.update("INSERT INTO ai_run(id,conversation_id,state,client_message_id,request_digest) VALUES(?,?,'done','later','digest')",UUID.randomUUID(),cid);
        assertEquals("RUN_CHANGED",assertThrows(FollowUpService.Problem.class,
                ()->service.submit(1,cid,follow("f"),List.of("read"))).reason);
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM ai_conversation_inbox",Integer.class));
    }

    @Test void directCancellationSettlesOnlyPlacedInputAndPreservesTail() {
        var service=inbox();
        jdbc.update("UPDATE ai_run SET state='running',answer_message_id=NULL");
        var keep=service.submit(1,cid,follow("keep"),List.of("read"));
        var withdraw=new java.util.HashMap<>(follow("withdraw"));
        withdraw.put("onAbort","withdraw");
        service.submit(1,cid,withdraw,List.of("read"));
        jdbc.update("UPDATE ai_run SET state='cancelled'");
        jdbc.update("""
            INSERT INTO ai_control_request(owner_id,request_id,action,target,input_digest,run_id,result)
            VALUES (1,?,'run_stop','abc','abc',?,'{"upstreamState":"pending"}')
            """,UUID.randomUUID(),run);
        service.submit(1,cid,follow("pending"),List.of("read"));
        assertEquals("queued",service.lookup(1,cid,"withdraw").get("status"));
        jdbc.update("UPDATE ai_control_request SET result='{\"upstreamState\":\"acknowledged\"}'");
        service.submit(1,cid,follow("wake"),List.of("read"));
        assertEquals("unanswered",service.lookup(1,cid,"withdraw").get("status"));
        assertEquals("queued",service.lookup(1,cid,"keep").get("status"));
        assertEquals(keep.get("entryId"),service.inbox(1,cid).get("headId"));
    }

    @Test void replyTransfersOnlyAfterConfirmedUpstreamAndFencesPreviousCheck() {
        var service=inbox();
        jdbc.update("UPDATE ai_run_dispatch SET interaction_state='pending',generation=9,lease_owner=?,lease_until=now()+interval '1 minute'",UUID.randomUUID());
        var dispatch=new RunDispatchService(jdbc,null,new ObjectMapper(),null,null,null,null,true);
        UUID worker=(UUID)ReflectionTestUtils.getField(dispatch,"worker");
        for(boolean sent:List.of(false,true)){
            UUID child=UUID.randomUUID();
            jdbc.update("""
                INSERT INTO ai_run(id,conversation_id,state,client_message_id,request_digest)
                VALUES(?,?,?,?,'digest')
                """,child,cid,sent?"done":"failed",child.toString());
            jdbc.update("""
                INSERT INTO ai_conversation_inbox(id,conversation_id,owner_id,seq,client_message_id,original_digest,
                    current_digest,payload,scopes,model_id,thread_id,mode,admission,on_abort,target_run_id,dispatched_run_id,status)
                VALUES(?,?,1,?,?,'orig','edited','{}','[]','test','thread','direct','started','keep',?,?,'placed')
                """,UUID.randomUUID(),cid,sent?2:1,child.toString(),run,child);
            jdbc.update("""
                INSERT INTO ai_run_dispatch(run_id,conversation_id,owner_id,origin,admission_key,request_digest,snapshot,
                    state,upstream_run_id,lease_owner,lease_until,generation)
                VALUES(?,?,1,'user',?,'digest','{}',?,?,?,now()+interval '1 minute',1)
                """,child,cid,child.toString(),sent?"attached":"ready",sent?"verified":null,worker);
            dispatch.settle(new RunDispatchService.Lease(child,1,null),sent?"pending":"clear");
            assertEquals(sent?child:run,service.inbox(1,cid).get("pendingReplyRunId"));
            assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM ai_run_dispatch WHERE interaction_state='pending'",Integer.class));
        }
        assertEquals(10L,jdbc.queryForObject("SELECT generation FROM ai_run_dispatch WHERE run_id=?",Long.class,run));
        dispatch.shutdown();
    }

    @Test void partialPoliciesCannotFallThroughToDirectSend() {
        var service=inbox();
        for(String policy:List.of("whenBusy","whenIdle")){
            var request=Map.<String,Object>of("text","test","clientMessageId","partial",policy,policy.equals("whenBusy")?"reject":"start");
            assertEquals(400,assertThrows(FollowUpService.Problem.class,()->service.submit(1,cid,request,List.of("read"))).getCode());
        }
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM ai_conversation_inbox",Integer.class));
    }

    @Test void successfulUpstreamBeforeLateStopIsNotACancelAcknowledgement() {
        var service=inbox();
        jdbc.update("UPDATE ai_run SET state='cancelled'");
        jdbc.update("""
            INSERT INTO ai_control_request(owner_id,request_id,action,target,input_digest,run_id,result)
            VALUES (1,?,'run_stop','abc','abc',?,'{"upstreamState":"failed","upstreamTerminal":"success"}')
            """,UUID.randomUUID(),run);
        assertFalse(result().cancelled());
        assertEquals("held",result().state());
        assertTrue(result().canDrain());
        var request=new java.util.HashMap<>(follow("late"));
        request.put("onAbort","withdraw");
        assertEquals("queued",service.submit(1,cid,request,List.of("read")).get("status"));
        assertEquals("RUN_FAILED",service.inbox(1,cid).get("reasonCode"));
    }
}
