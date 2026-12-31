package com.datacollect.ai.execution;

import com.datacollect.ai.conversation.ConversationService;
import com.datacollect.ai.gateway.DeerFlowSessionClient;
import com.datacollect.auth.AuthPrincipal;
import com.datacollect.auth.AuthService;
import com.datacollect.common.BusinessException;
import com.datacollect.governance.mcp.RunAccess;
import com.datacollect.governance.mcp.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import java.util.*;
import java.nio.file.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Runs only against a disposable V21 clone. Every test rolls back its migrations and fixtures. */
@EnabledIfEnvironmentVariable(named="OMNI_TEST_CLONE_PASSWORD",matches=".+")
class AssistantDatabaseRegressionTest {
    private SingleConnectionDataSource ds;
    private JdbcTemplate db;
    private final ObjectMapper mapper = new ObjectMapper();
    private OperationLedger ledger;
    private PlanService plans;
    private DataSourceTransactionManager manager;
    private TransactionStatus transaction;
    private ExecutionControlService controls;
    private final UUID conv=UUID.randomUUID(), run=UUID.randomUUID(), msg=UUID.randomUUID();
    private static final long OWNER=989898L;

    @BeforeEach void setup() throws Exception {
        ds=new SingleConnectionDataSource("jdbc:postgresql://127.0.0.1:28883/upgradecheck","datacollect",
                System.getenv("OMNI_TEST_CLONE_PASSWORD"),true);
        manager = new DataSourceTransactionManager(ds);
        transaction = manager.getTransaction(null);
        db=new JdbcTemplate(ds);
        assertEquals("21",db.queryForObject("SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1",String.class));
        db.execute("CREATE TEMP TABLE gis_scenario(id bigint,ontology_id bigint,entity_styles_json jsonb)");
        db.execute("CREATE TEMP TABLE gis_alert_event(ontology_id bigint,target_ids_json jsonb)");
        db.execute("CREATE TEMP TABLE ws_legacy_key_map(entity_kind text,old_id bigint,new_id bigint)");
        db.execute("""
            INSERT INTO ws_legacy_key_map VALUES ('OBJECT_TYPE',4,7),('OBJECT_INSTANCE',4,9);
            INSERT INTO gis_scenario VALUES (1,2,'{"baseMap":"satellite","4":true}'),(2,null,'{"4":true}');
            INSERT INTO gis_alert_event VALUES (2,'[4,3,"label"]'),(null,'[4]')
            """);
        Path migrations=Path.of("src/main/resources/db/migration");
        db.execute(Files.readString(migrations.resolve("V22__cleanup_legacy_constraints_and_gis_json.sql")));
        db.execute(Files.readString(migrations.resolve("V23__ai_run_bindings.sql")));
        // RunAccess checks pending GIS resumes even for non-GIS tools.
        db.execute(Files.readString(migrations.resolve("V27__gis_sandbox_jobs.sql")));
        db.execute(Files.readString(migrations.resolve("V33__ai_execution_control.sql")));
        db.update("INSERT INTO ai_conversation(id,owner_id,thread_id,model) VALUES(?,?,?,'omnifusion')",conv,OWNER,conv.toString());
        db.update("INSERT INTO ai_message(id,conversation_id,ordinal,role,body) VALUES(?,?,1,'user','test')",msg,conv);
        db.update("INSERT INTO ai_run(id,conversation_id,client_message_id,request_digest,basis_message_id) VALUES(?,?,'m','x',?)",run,conv,msg);
        ledger=new OperationLedger(db,mapper);
        plans=new PlanService(db,mapper);
        var conversations = new ConversationService(db,mock(DeerFlowSessionClient.class),plans,mapper);
        controls = new ExecutionControlService(db,new ControlRequests(db,mapper),new TransactionTemplate(manager),
                conversations,mock(BusinessInstanceStopAdapter.class),new ToolRegistry(mapper));
        setField(controls,"independent",true);
        setField(controls,"guarded",true);
        setField(plans,"controls",controls);
    }
    @AfterEach void cleanup() throws Exception {
        if(ds!=null) try { if (transaction!=null) manager.rollback(transaction); } finally { ds.destroy(); }
    }

    @Test void migrationKeepsMixedKeysAndCurrentIds() {
        assertEquals(2,db.queryForObject("""
          SELECT count(*) FROM gis_scenario WHERE
            (id=1 AND entity_styles_json='{"baseMap":"satellite","7":true}'::jsonb)
            OR (id=2 AND entity_styles_json='{"4":true}'::jsonb)
          """,Integer.class));
        assertEquals(2,db.queryForObject("""
          SELECT count(*) FROM gis_alert_event WHERE target_ids_json IN ('[9,3,"label"]'::jsonb,'[4]'::jsonb)
          """,Integer.class));
    }

    @Test void activeRunRevocationAndLateCancel() {
        var auth=mock(AuthService.class);
        var access=new RunAccess(db,auth);
        var ctx=new ToolRegistry.ToolCallContext(run.toString(),OWNER,"user:"+OWNER,"global",conv.toString(),Set.of("portal_delete_tag"),true);
        var registry=new ToolRegistry(mapper);
        registry.loadCatalog();
        var tool=registry.findDefinition("portal_delete_tag").orElseThrow();
        var admin=new AuthPrincipal(OWNER,"test",List.of("ADMIN"),List.of());
        when(auth.loadPrincipal(OWNER)).thenReturn(admin,new AuthPrincipal(OWNER,"test",List.of(),List.of()),admin);
        assertTrue(access.permits(ctx,tool));
        assertFalse(access.permits(ctx,tool));
        assertEquals(404,assertThrows(BusinessException.class,()->controls.legacy(OWNER,UUID.randomUUID(),null)).getCode());
        assertEquals("cancelled",controls.legacy(OWNER,run,null));
        assertFalse(access.permits(ctx,tool));
        assertEquals("cancelled",controls.legacy(OWNER,run,null));
    }

    @Test void orderOwnershipIdempotencyAndLateOutcome() {
        String tool="portal_create_tag";
        var plan=plans.createForRun(run,OWNER,conv,"two",List.of(
            Map.of("stepKey","a","intent",Map.of("tool",tool)),
            Map.of("stepKey","b","dependsOn",List.of("a"),"intent",Map.of("tool",tool))));
        UUID id=UUID.fromString(plan.get("id").toString());
        UUID a=ledger.resolveStep(run,OWNER,tool,null);
        assertThrows(BusinessException.class,()->ledger.resolveStep(run,OWNER,tool,UUID.randomUUID()));
        assertThrows(BusinessException.class,()->ledger.resolveStep(run,OWNER,"etl_run_pipeline",null));
        assertEquals(msg,ledger.findBasisMessageId(run));
        var op=ledger.claim(OWNER,run,a,"step:"+a,tool,"target",Map.of(),msg);
        assertTrue(op.acquired());
        assertFalse(ledger.claim(OWNER,run,a,"step:"+a,tool,"target",Map.of(),msg).acquired());
        assertThrows(BusinessException.class,()->ledger.claim(OWNER,run,a,"step:"+a,tool,"target",Map.of("v",2),msg));
        assertThrows(BusinessException.class,()->ledger.resolveStep(run,OWNER,tool,null));
        ledger.markOutcome(op.operationId(),"succeeded",Map.of("status","ok"));
        ledger.bindStepOutcome(a,"succeeded",null,null);
        ledger.bindStepOutcome(a,"failed",null,null);
        UUID b=ledger.resolveStep(run,OWNER,tool,null);
        assertNotEquals(a,b);
        assertEquals("cancelled",controls.legacy(OWNER,run,null));
        assertEquals("succeeded",db.queryForObject("SELECT state FROM ai_step WHERE id=?",String.class,a));
        assertEquals("cancelled",db.queryForObject("SELECT state FROM ai_step WHERE id=?",String.class,b));
        assertThrows(BusinessException.class,()->plans.continueInConversation(OWNER,id,conv,2));
    }

    @Test void exportTerminalReceiptWithoutStep() {
        db.execute("CREATE TEMP TABLE data_export_job(id bigint,status text,total_rows bigint,error_message text)");
        db.execute("INSERT INTO data_export_job VALUES(700,'SUCCESS',4,NULL),(701,'FAILED',0,'test'),(702,'CANCELLED',0,NULL)");
        var reconciler=new InstanceReconciler(db,ledger,mapper);
        assertEquals("failed",reconciler.probeInstance("export:701").state());
        assertEquals("cancelled",reconciler.probeInstance("export:702").state());
        var op=ledger.claim(OWNER,run,null,run.toString(),"portal_submit_async_export","export",Map.of(),msg);
        ledger.markOutcome(op.operationId(),"accepted",Map.of("data",Map.of("instanceRef","export:700")));
        reconciler.reconcileUnknownOperations();
        assertEquals("succeeded",db.queryForObject("SELECT state FROM ai_operation WHERE id=?",String.class,op.operationId()));
    }

    @Test void snapshotAndConversationAttachmentBoundary() {
        var gateway=mock(DeerFlowSessionClient.class);
        var conversations=new ConversationService(db,gateway,plans,mapper);
        db.update("""
          INSERT INTO ai_event(run_id,seq,kind,payload) VALUES (?,1,'text.delta','{"delta":"A"}'),(?,2,'text.delta','{"delta":"B"}')
          """,run,run);
        db.update("UPDATE ai_run SET last_seq=2 WHERE id=?",run);
        var active=(Map<?,?>)conversations.getMessages(OWNER,conv,null,20).get("activeRun");
        assertEquals("AB",active.get("partialBody"));
        assertEquals(2L,active.get("lastSeq"));
        UUID other=UUID.randomUUID();
        db.update("INSERT INTO ai_conversation(id,owner_id,thread_id,model) VALUES(?,?,?,'omnifusion')",other,OWNER,other.toString());
        String file=conversations.registerAttachment(OWNER,conv,"file:1","text/csv",8).get("fileRef").toString();
        var err=assertThrows(BusinessException.class,()->conversations.startRun(OWNER,other,"test","test",Map.of(),List.of(file),null,List.of("file_upload")));
        assertEquals(403,err.getCode());
        verifyNoInteractions(gateway);
    }

    @Test void panelPagesExactHundredsWithoutLosingEarlyResourcesOrMixingConversations() {
        var conversations = new ConversationService(db, mock(DeerFlowSessionClient.class), plans, mapper);
        db.update("""
                UPDATE ai_message SET artifacts='[{"kind":"resource_ref","resourceType":"table","id":"42"}]'
                WHERE id=?
                """, msg);
        db.update("""
                INSERT INTO ai_message(id,conversation_id,ordinal,role,body)
                SELECT gen_random_uuid(),?,n,'user','test' FROM generate_series(2,200) n
                """, conv);
        UUID other = UUID.randomUUID();
        db.update("INSERT INTO ai_conversation(id,owner_id,thread_id,model) VALUES(?,?,?,'omnifusion')",
                other, OWNER, other.toString());
        db.update("INSERT INTO ai_message(id,conversation_id,ordinal,role,body) VALUES(?,?,1,'user','other')",
                UUID.randomUUID(), other);
        var recent = mapper.valueToTree(conversations.getMessages(OWNER, conv, null, 100)).path("items");
        var early = mapper.valueToTree(conversations.getMessages(OWNER, conv, recent.at("/0/ordinal").asLong(), 100)).path("items");
        assertEquals(100, recent.size());
        assertEquals(100, early.size());
        for (int i = 0; i < 100; i++) {
            assertEquals(i + 1, early.get(i).path("ordinal").asInt());
            assertEquals(i + 101, recent.get(i).path("ordinal").asInt());
        }
        assertEquals("42", early.at("/0/artifacts/0/id").asText());
        assertTrue(mapper.valueToTree(conversations.getMessages(OWNER, conv, 1L, 100)).path("items").isEmpty());
    }

    @Test void panelDistinguishesRunBindingFromLatestPlanAndProtectsOwnership() {
        var conversations = new ConversationService(db, mock(DeerFlowSessionClient.class), plans, mapper);
        var latest = plans.createPlan(OWNER, conv, "历史计划", List.of());
        UUID latestId = UUID.fromString(latest.get("id").toString());
        db.update("UPDATE ai_plan SET updated_at=now()+interval '1 minute' WHERE id=?", latestId);

        var unbound = mapper.valueToTree(conversations.getMessages(OWNER, conv, null, 20));
        assertTrue(unbound.at("/activeRun/planId").isNull());
        assertEquals(mapper.valueToTree(latest), unbound.path("plan"));
        assertFalse(unbound.at("/plan/canContinue").asBoolean());
        assertTrue(unbound.at("/plan/continueBlockedReason").asText().contains("等待生成步骤"));

        var bound = plans.createForRun(run, OWNER, conv, "当前计划", List.of(
                Map.of("stepKey", "a", "intent", Map.of("tool", "etl_run_pipeline"))));
        UUID boundId = UUID.fromString(bound.get("id").toString());
        var snapshot = mapper.valueToTree(conversations.getMessages(OWNER, conv, null, 20));
        assertEquals(boundId.toString(), snapshot.at("/activeRun/planId").asText());
        assertEquals(latestId.toString(), snapshot.at("/plan/id").asText());

        assertEquals(404, assertThrows(BusinessException.class,
                () -> conversations.getMessages(OWNER + 1, conv, null, 20)).getCode());
        assertEquals(404, assertThrows(BusinessException.class,
                () -> plans.getPlan(OWNER + 1, boundId)).getCode());
        assertEquals(404,assertThrows(BusinessException.class,()->controls.legacy(OWNER+1,run,null)).getCode());
        assertEquals("cancelled",controls.legacy(OWNER,run,null));
        assertNull(conversations.getMessages(OWNER, conv, null, 20).get("activeRun"));
        assertEquals(false, plans.getPlan(OWNER, latestId).get("canContinue"));
        assertEquals(false, plans.getPlan(OWNER, boundId).get("canContinue"));
        assertEquals("cancelled", plans.getPlan(OWNER, boundId).get("state"));
    }

    @Test void crossConversationContinuationUsesBoundPlanAndRejectsConcurrentBindings() throws Exception {
        var gateway = mock(DeerFlowSessionClient.class);
        when(gateway.resolveAndValidateModel("omnifusion")).thenReturn("omnifusion");
        var conversations = new ConversationService(db, gateway, plans, mapper);
        UUID target = UUID.randomUUID();
        db.update("INSERT INTO ai_conversation(id,owner_id,thread_id,model) VALUES(?,?,?,'omnifusion')",
                target, OWNER + 1, target.toString());
        var original = plans.createForRun(run, OWNER, conv, "跨会话任务", List.of(
                Map.of("stepKey", "a", "intent", Map.of("tool", "etl_run_pipeline"))));
        UUID id = UUID.fromString(original.get("id").toString());
        assertEquals(403, assertThrows(BusinessException.class,
                () -> plans.continueInConversation(OWNER, id, target, 1)).getCode());
        assertEquals(404, assertThrows(BusinessException.class,
                () -> plans.continueInConversation(OWNER + 1, id, target, 1)).getCode());
        db.update("UPDATE ai_conversation SET owner_id=? WHERE id=?", OWNER, target);
        var local = plans.createPlan(OWNER, target, "目标会话自己的计划", List.of());

        var beforeConflict = ds.getConnection().setSavepoint();
        var conflict = assertThrows(BusinessException.class, () -> conversations.startBoundRun(
                id, OWNER, target, "duplicate", "继续", Map.of(), List.of(), null, List.of()));
        assertEquals(409, conflict.getCode());
        ds.getConnection().rollback(beforeConflict);
        db.update("UPDATE ai_run SET state='done' WHERE id=?", run);
        var continuation = plans.continueInConversation(OWNER, id, target, 1);
        UUID resumed;
        // 不提交事务，避免触发 afterCommit 的上游请求。
        resumed = conversations.startBoundRun(id, OWNER, target, "resume",
                continuation.get("continuationPrompt").toString(), Map.of(), List.of(), null, List.of()).runId();
        db.update("""
                INSERT INTO ai_run(id,conversation_id,client_message_id,request_digest,state,created_at)
                VALUES(?,?,'other','x','done',now()+interval '1 minute')
                """, UUID.randomUUID(), target);
        var snapshot = mapper.valueToTree(conversations.getMessages(OWNER, target, null, 20));
        assertEquals(resumed.toString(), snapshot.at("/activeRun/runId").asText());
        assertEquals(id.toString(), snapshot.at("/activeRun/planId").asText());
        assertEquals(mapper.valueToTree(local), snapshot.path("plan"));
        var control = mapper.valueToTree(plans.getPlan(OWNER,id)).path("control");
        assertEquals(target.toString(),control.at("/boundRun/conversationId").asText());
        assertEquals(resumed.toString(),control.at("/boundRun/runId").asText());
        assertNull(conversations.getMessages(OWNER, conv, null, 20).get("activeRun"));
        assertEquals("cancelled",controls.legacy(OWNER,resumed,null));
        assertEquals("cancelled", plans.getPlan(OWNER, id).get("state"));
        assertEquals(local, conversations.getMessages(OWNER, target, null, 20).get("plan"));
    }

    @Test void panelAndContinueCheckEveryOperationEvenWhenLatestSucceeded() {
        var conversations = new ConversationService(db, mock(DeerFlowSessionClient.class), plans, mapper);
        var plan = plans.createForRun(run, OWNER, conv, "执行计划", List.of(
                Map.of("stepKey", "a", "intent", Map.of("tool", "etl_run_pipeline"))));
        UUID id = UUID.fromString(plan.get("id").toString());
        UUID step = ledger.resolveStep(run, OWNER, "etl_run_pipeline", null);
        db.update("""
                INSERT INTO ai_operation(id,owner_id,run_id,step_id,action_key,tool,input_digest,state,updated_at)
                VALUES (?,?,?,?,'older','etl_run_pipeline','a','unknown',now()-interval '1 minute'),
                       (?,?,?,?,'newer','etl_run_pipeline','b','succeeded',now())
                """, UUID.randomUUID(), OWNER, run, step, UUID.randomUUID(), OWNER, run, step);
        // 即使出现错误关联，其他用户的回执也不能覆盖本人的步骤结果。
        db.update("""
                INSERT INTO ai_operation(id,owner_id,step_id,action_key,tool,input_digest,state,updated_at,receipt)
                VALUES (?,?,?,'foreign','etl_run_pipeline','c','failed',now()+interval '1 minute','{"private":true}')
                """, UUID.randomUUID(), OWNER + 1, step);
        for (String state : List.of("pending", "unknown", "accepted")) {
            db.update("UPDATE ai_operation SET state=? WHERE step_id=? AND action_key='older'", state, step);
            var details = plans.getPlan(OWNER, id);
            var history = mapper.valueToTree(conversations.getMessages(OWNER, conv, null, 20));
            assertEquals("succeeded", history.at("/plan/steps/0/operationState").asText());
            assertFalse(history.at("/plan/steps/0/resultSummary").has("private"));
            assertEquals(mapper.valueToTree(details), history.path("plan"));
            assertEquals(false, details.get("canContinue"));
            var blocked = assertThrows(BusinessException.class, () -> plans.continueInConversation(OWNER, id, conv, 1));
            assertEquals(409, blocked.getCode());
            assertEquals(details.get("continueBlockedReason"), blocked.getMessage());
        }
        db.update("UPDATE ai_operation SET state='succeeded' WHERE step_id=?", step);
        for (String state : List.of("accepted", "running", "unknown")) {
            db.update("UPDATE ai_step SET state=? WHERE id=?", state, step);
            assertEquals(false, plans.getPlan(OWNER, id).get("canContinue"));
        }
        db.update("UPDATE ai_step SET state='failed' WHERE id=?", step);
        db.update("UPDATE ai_run SET state='done' WHERE id=?",run);
        assertEquals(false, plans.getPlan(OWNER, id).get("canContinue"));
        assertEquals("前置步骤未完成，请调整计划", plans.getPlan(OWNER,id).get("continueBlockedReason"));
        assertEquals(409, assertThrows(BusinessException.class,
                () -> plans.continueInConversation(OWNER, id, conv, 0)).getCode());
        db.update("UPDATE ai_plan SET state='succeeded' WHERE id=?", id);
        assertEquals(false, plans.getPlan(OWNER, id).get("canContinue"));
        assertEquals(409, assertThrows(BusinessException.class,
                () -> plans.continueInConversation(OWNER, id, conv, 1)).getCode());
    }

    @Test void continuationCannotAdvanceUnknownOrMoveBasis() {
        String tool="etl_run_pipeline";
        var plan=plans.createForRun(run,OWNER,conv,"resume",List.of(
                Map.of("stepKey","run","intent",Map.of("tool",tool))));
        UUID id=UUID.fromString(plan.get("id").toString());
        UUID step=ledger.resolveStep(run,OWNER,tool,null);
        db.update("UPDATE ai_run SET state='done' WHERE id=?",run);
        db.update("UPDATE ai_step SET state='unknown' WHERE id=?",step);
        assertThrows(BusinessException.class,()->plans.continueInConversation(OWNER,id,conv,1));
        assertEquals(1L,plans.getPlan(OWNER,id).get("revision"));
        db.update("UPDATE ai_step SET state='pending' WHERE id=?",step);
        plans.continueInConversation(OWNER,id,conv,1);
        UUID resumed=UUID.randomUUID();
        db.update("INSERT INTO ai_run(id,conversation_id,client_message_id,request_digest,plan_id) VALUES(?,?,'resume','x',?)",resumed,conv,id);
        assertEquals(msg,ledger.findBasisMessageId(resumed));
        assertEquals("done",controls.legacy(OWNER,run,null));
        assertEquals(step,ledger.resolveStep(resumed,OWNER,tool,null));
    }

    @Test void anotherTabCannotReceiveBoundCommands() {
        var bridge=new com.datacollect.ai.interaction.PageBridge(mapper,db);
        var a=bridge.registerPage(OWNER,"A","etl.canvas","etl:8",4,List.of("focus_node"));
        var b=bridge.registerPage(OWNER,"B","etl.canvas","etl:8",4,List.of("focus_node"));
        db.update("UPDATE ai_run SET page_ref=?,tab_id='A' WHERE id=?",a.pageRef(),run);
        assertEquals("offline",bridge.focus(OWNER,b.pageRef(),run.toString(),"etl:8",3L,Map.of()).get("status"));
        assertEquals("stale",bridge.focus(OWNER,null,run.toString(),"etl:8",3L,Map.of()).get("status"));
        assertThrows(BusinessException.class,()->bridge.updatePageState(OWNER,a.pageRef(),2L,null));
        bridge.unregisterPage(OWNER,a.pageRef());
        assertEquals("offline",bridge.focus(OWNER,null,run.toString(),"etl:8",3L,Map.of()).get("status"));
    }

    @Test void stalePipelineVersionCannotOverwriteManualChange() {
        var service=new com.datacollect.etl.EtlPipelineService(db,mapper,null,null,null,null,null,null,null,null,null);
        db.execute("CREATE TEMP TABLE etl_pipeline(id bigint,name text,description text,engine_mode text,dag_json jsonb,updated_at timestamptz)");
        db.execute("INSERT INTO etl_pipeline VALUES (8,'original','','LOCAL','{}',now())");
        String version=(String)service.getById(8L).get("expectedVersion");
        assertNotNull(version);
        db.update("UPDATE etl_pipeline SET name='manual' WHERE id=8");
        var conflict=assertThrows(BusinessException.class,()->
            service.updateChecked(8L,"late","",mapper.createObjectNode(),"LOCAL",version));
        assertEquals(409,conflict.getCode());
        assertEquals("manual",service.getById(8L).get("name"));
    }

    @Test void busyTargetRollsBackContinuation() throws Exception {
        UUID plan=UUID.fromString(plans.createPlan(OWNER,conv,"resume",List.of(
                Map.of("stepKey","a","intent",Map.of("tool","portal_create_tag")))).get("id").toString());
        var gateway=mock(DeerFlowSessionClient.class);
        when(gateway.resolveAndValidateModel("omnifusion")).thenReturn("omnifusion");
        var conversations=new ConversationService(db,gateway,plans,mapper);
        var controller=new com.datacollect.ai.conversation.AiV2Controller(null,conversations,gateway,null,plans,new ToolRegistry(mapper),null,null,null);
        var user=new AuthPrincipal(OWNER,"test",List.of("ADMIN"),List.of());
        var point=ds.getConnection().setSavepoint();
        var conflict=assertThrows(BusinessException.class,()->controller.continuePlan(user,plan,
                Map.of("conversationId",conv.toString(),"revision",1L)));
        assertEquals(409,conflict.getCode());
        ds.getConnection().rollback(point);
        assertEquals("planned",plans.getPlan(OWNER,plan).get("state"));
        assertEquals(1L,plans.getPlan(OWNER,plan).get("revision"));
        assertTrue(controller.getClass().getMethod("continuePlan",AuthPrincipal.class,UUID.class,Map.class)
                .isAnnotationPresent(org.springframework.transaction.annotation.Transactional.class));
    }

    private UUID planWithStep(String tool) {
        return UUID.fromString(plans.createForRun(run,OWNER,conv,"2A",List.of(
                Map.of("stepKey","first","intent",Map.of("tool",tool)))).get("id").toString());
    }

    private Map<String,Object> cancelInput(UUID target, UUID targetConversation, long revision) {
        var body = new LinkedHashMap<String,Object>();
        body.put("requestId",UUID.randomUUID().toString());
        body.put("revision",revision);
        body.put("expectedRunId",target==null ? null : target.toString());
        body.put("expectedRunConversationId",targetConversation==null ? null : targetConversation.toString());
        return body;
    }

    @Test void reservedClaimCannotCrossDispatchBoundaryAfterCancel() {
        String tool = "portal_create_tag";
        UUID plan = planWithStep(tool);
        UUID step = ledger.resolveStep(run,OWNER,tool,null);
        var claim = ledger.claim(OWNER,run,step,"step:"+step,tool,"target",Map.of(),msg);
        assertEquals(409,assertThrows(BusinessException.class,()->controls.cancelPlan(
                OWNER,plan,cancelInput(run,conv,1))).getCode());
        assertEquals(409,assertThrows(BusinessException.class,()->plans.updatePendingSteps(
                OWNER,plan,1,List.of(Map.of("stepKey","first","intent",Map.of("tool",tool))))).getCode());
        var body = cancelInput(run,conv,2);
        assertEquals("cancelled",controls.cancelPlan(OWNER,plan,body).get("planState"));
        assertEquals("cancelled",controls.cancelPlan(OWNER,plan,body).get("state"));
        assertEquals(409,assertThrows(BusinessException.class,()->ledger.beginDispatch(
                OWNER,run,step,tool,claim.operationId())).getCode());
        assertEquals("cancelled",db.queryForObject("SELECT state FROM ai_operation WHERE id=?",String.class,claim.operationId()));
        assertEquals("cancelled",db.queryForObject("SELECT state FROM ai_step WHERE id=?",String.class,step));
        assertEquals(3L,plans.getPlan(OWNER,plan).get("revision"));
        assertEquals(1,db.queryForObject("SELECT count(*) FROM ai_event WHERE run_id=? AND kind='run.failed'",Integer.class,run));
        var stop = Map.<String,Object>of("requestId",body.get("requestId"),"expectedPlanId",plan.toString(),
                "expectedPlanRevision",2,"conversationId",conv.toString());
        assertEquals(409,assertThrows(BusinessException.class,()->controls.stop(OWNER,run,stop)).getCode());
        body.put("revision",3);
        assertEquals(409,assertThrows(BusinessException.class,()->controls.cancelPlan(OWNER,plan,body)).getCode());
    }

    @Test void dispatchedClaimAcceptsLateOutcomeWithoutRevivingCancelledPlan() {
        String tool="portal_create_tag";
        UUID plan=planWithStep(tool);
        UUID step=ledger.resolveStep(run,OWNER,tool,null);
        var op=ledger.claim(OWNER,run,step,"step:"+step,tool,"target",Map.of(),msg);
        ledger.beginDispatch(OWNER,run,step,tool,op.operationId());
        assertThrows(BusinessException.class,()->ledger.beginDispatch(OWNER,run,step,tool,op.operationId()));
        controls.legacy(OWNER,run,null);
        assertEquals("running",db.queryForObject("SELECT state FROM ai_step WHERE id=?",String.class,step));
        ledger.markOutcome(op.operationId(),"succeeded",Map.of("receipt","committed"));
        ledger.markOutcome(op.operationId(),"failed",Map.of());
        assertEquals("succeeded",db.queryForObject("SELECT state FROM ai_step WHERE id=?",String.class,step));
        assertEquals("committed",db.queryForObject("SELECT receipt->>'receipt' FROM ai_operation WHERE id=?",String.class,op.operationId()));
        assertEquals("cancelled",plans.getPlan(OWNER,plan).get("state"));
    }

    @Test void failedDependencyBlocksOnlyDependentStepsAndMixedTerminalStatesNeverSucceed() {
        var plan=plans.createForRun(run,OWNER,conv,"依赖",List.of(
                Map.of("stepKey","a","intent",Map.of("tool","a")),
                Map.of("stepKey","b","intent",Map.of("tool","b"),"dependsOn",List.of("a")),
                Map.of("stepKey","c","intent",Map.of("tool","c"))));
        UUID id=UUID.fromString(plan.get("id").toString());
        UUID a=ledger.resolveStep(run,OWNER,"a",null);
        var op=ledger.claim(OWNER,run,a,"step:"+a,"a","target",Map.of(),msg);
        ledger.beginDispatch(OWNER,run,a,"a",op.operationId());
        ledger.complete(op.operationId(),"failed",Map.of(),null,Map.of("safeMessage","failed"),false);
        assertEquals("running",plans.getPlan(OWNER,id).get("state"));
        assertThrows(BusinessException.class,()->ledger.resolveStep(run,OWNER,"b",null));
        db.update("UPDATE ai_run SET state='done' WHERE id=?",run);
        PlanStateTransitions.refresh(db,id);
        var view=plans.getPlan(OWNER,id);
        assertEquals("failed",view.get("state"));
        assertEquals(true,view.get("canContinue"));
        plans.continueInConversation(OWNER,id,conv,((Number)view.get("revision")).longValue());
        UUID next=UUID.randomUUID();
        db.update("INSERT INTO ai_run(id,conversation_id,client_message_id,request_digest,plan_id) VALUES(?,?,'resume','x',?)",next,conv,id);
        assertThrows(BusinessException.class,()->ledger.resolveStep(next,OWNER,"b",null));
        assertThrows(BusinessException.class,()->ledger.resolveStep(next,OWNER,"a",null));
        assertNotNull(ledger.resolveStep(next,OWNER,"c",null));
        db.update("UPDATE ai_run SET state='done' WHERE id=?",next);
        db.update("UPDATE ai_step SET state=CASE WHEN step_key='a' THEN 'cancelled' ELSE 'succeeded' END WHERE plan_id=?",id);
        PlanStateTransitions.refresh(db,id);
        assertEquals("failed",plans.getPlan(OWNER,id).get("state"));
        assertEquals(false,plans.getPlan(OWNER,id).get("canContinue"));
    }

    @Test void crossConversationBindingConflictAndSuccessfulPlanPreserved() {
        UUID plan=planWithStep("task");
        UUID target=UUID.randomUUID(), other=UUID.randomUUID();
        db.update("INSERT INTO ai_conversation(id,owner_id,thread_id,model) VALUES(?,?,?,'omnifusion')",target,OWNER,target.toString());
        db.update("UPDATE ai_run SET state='done' WHERE id=?",run);
        db.update("INSERT INTO ai_run(id,conversation_id,client_message_id,request_digest,plan_id) VALUES(?,?,'resume','x',?)",other,target,plan);
        assertEquals(409,assertThrows(BusinessException.class,()->controls.cancelPlan(OWNER,plan,cancelInput(run,conv,1))).getCode());
        db.update("UPDATE ai_step SET state='succeeded' WHERE plan_id=?",plan);
        PlanStateTransitions.refresh(db,plan);
        assertEquals(409,assertThrows(BusinessException.class,()->controls.cancelPlan(OWNER,plan,cancelInput(other,target,2))).getCode());
        assertEquals("cancelled",controls.legacy(OWNER,other,null));
        assertEquals("succeeded",plans.getPlan(OWNER,plan).get("state"));
        assertEquals("done",controls.legacy(OWNER,run,null));
        assertEquals("succeeded",plans.getPlan(OWNER,plan).get("state"));
    }

    @Test void streamReconcilesOriginalGenerationEvenAfterRestart() {
        UUID plan=planWithStep("realtime_start");
        UUID step=ledger.resolveStep(run,OWNER,"realtime_start",null);
        var op=ledger.claim(OWNER,run,step,"step:"+step,"realtime_start","stream:1",Map.of(),msg);
        ledger.beginDispatch(OWNER,run,step,"realtime_start",op.operationId());
        UUID old=UUID.randomUUID(), next=UUID.randomUUID();
        ledger.complete(op.operationId(),"accepted",Map.of("data",Map.of("executionId",old,"instanceRef","stream:1")),
                "stream:1",null,false);
        db.update("""
                INSERT INTO ai_stream_execution(execution_id,job_id,owner_id,operation_id,step_id,holder_id,state,ended_at,end_reason)
                VALUES (?,1,?,?,?,?,'cancelled',now(),'user_stop'),(?,1,?,null,null,?,'running',null,null)
                """,old,OWNER,op.operationId(),step,UUID.randomUUID(),next,OWNER,UUID.randomUUID());
        UUID stop = UUID.randomUUID();
        db.update("""
                INSERT INTO ai_operation(id,owner_id,run_id,action_key,tool,input_digest,state,receipt)
                VALUES(?,?,?,'stop','realtime_stop','stop','accepted',
                    jsonb_build_object('data',jsonb_build_object('instanceRef','stream:1','executionId',?::text,'stopState','requested')))
                """,stop,OWNER,run,old);
        db.update("UPDATE ai_run SET state='done' WHERE id=?",run);
        var reconciler=new InstanceReconciler(db,ledger,mapper);
        assertEquals("unknown",reconciler.probeInstance("stream:1").state());
        reconciler.reconcileRunningSteps();
        assertEquals("cancelled",db.queryForObject("SELECT state FROM ai_step WHERE id=?",String.class,step));
        assertEquals("failed",plans.getPlan(OWNER,plan).get("state"));
        assertEquals(old.toString(),db.queryForObject("SELECT receipt#>>'{data,executionId}' FROM ai_operation WHERE id=?",String.class,op.operationId()));
        assertEquals("running",db.queryForObject("SELECT state FROM ai_stream_execution WHERE execution_id=?",String.class,next));
        assertEquals("succeeded",db.queryForObject("SELECT state FROM ai_operation WHERE id=?",String.class,stop));
        assertEquals("stopped",db.queryForObject("SELECT receipt->>'stopState' FROM ai_operation WHERE id=?",String.class,stop));
        assertEquals("requested",db.queryForObject("SELECT receipt#>>'{data,stopState}' FROM ai_operation WHERE id=?",String.class,stop));
    }

    @Test void mcpRequiresExplicitUserAuthorizationAndPairedNullableBinding() {
        var registry=new ToolRegistry(mapper);
        registry.loadCatalog();
        var def=registry.findDefinition("plan_cancel").orElseThrow();
        var body=cancelInput(null,null,1);
        UUID plan=UUID.fromString(plans.createPlan(OWNER,conv,"历史",List.of()).get("id").toString());
        body.put("planId",plan.toString());
        assertTrue(registry.validateArguments(def,body).isEmpty());
        body.remove("expectedRunId");
        assertFalse(registry.validateArguments(def,body).isEmpty());
        body.put("expectedRunId",42);
        assertFalse(registry.validateArguments(def,body).isEmpty());
        body.put("expectedRunId",null);
        assertEquals(403,assertThrows(BusinessException.class,()->plans.cancelFromTool(OWNER,run,body)).getCode());
        db.update("UPDATE ai_message SET body=? WHERE id=?","取消计划 "+plan+" 版本 1 无绑定",msg);
        assertEquals("cancelled",plans.cancelFromTool(OWNER,run,body).get("planState"));
        assertEquals("running",db.queryForObject("SELECT state FROM ai_run WHERE id=?",String.class,run));
    }

    @Test void taskTerminalWithoutOperationRefreshesPlanThroughLedger() {
        UUID plan=planWithStep("etl_run_pipeline");
        db.execute("CREATE TEMP TABLE task_instance(id bigint,status text,input_rows bigint,output_rows bigint,error_message text)");
        db.execute("INSERT INTO task_instance VALUES(92,'SUCCESS',4,3,null)");
        db.update("UPDATE ai_step SET state='accepted', instance_ref='task:92' WHERE plan_id=?",plan);
        var reconciler=new InstanceReconciler(db,ledger,mapper);
        assertEquals(1,reconciler.reconcileRunningSteps());
        assertEquals("succeeded",plans.getPlan(OWNER,plan).get("state"));
        assertEquals(2L,plans.getPlan(OWNER,plan).get("revision"));
        assertEquals(0,reconciler.reconcileRunningSteps());
    }

    @Test void expiredReservationAndUncertainSubmissionHaveDistinctOutcomes() {
        var first=ledger.claim(OWNER,run,null,"first","t","target",Map.of(),msg);
        var second=ledger.claim(OWNER,run,null,"second","t","target",Map.of(),msg);
        ledger.beginDispatch(OWNER,run,null,"t",second.operationId());
        assertFalse(ledger.expirePending(first.operationId()));
        db.update("UPDATE ai_operation SET updated_at=now()-interval '5 minutes' WHERE run_id=?",run);
        assertTrue(ledger.expirePending(first.operationId()));
        assertTrue(ledger.expirePending(second.operationId()));
        assertEquals("cancelled",db.queryForObject("SELECT state FROM ai_operation WHERE id=?",String.class,first.operationId()));
        assertEquals("unknown",db.queryForObject("SELECT state FROM ai_operation WHERE id=?",String.class,second.operationId()));
        assertThrows(BusinessException.class,()->ledger.beginDispatch(OWNER,run,null,"t",first.operationId()));
        UUID plan=planWithStep("portal_create_tag");
        db.update("UPDATE ai_run SET state='done' WHERE id=?",run);
        PlanStateTransitions.refresh(db,plan);
        assertEquals(false,plans.getPlan(OWNER,plan).get("canContinue"));
        ledger.markOutcome(second.operationId(),"succeeded",Map.of("status","ok"));
        assertEquals(true,plans.getPlan(OWNER,plan).get("canContinue"));
        assertEquals("planned",plans.getPlan(OWNER,plan).get("state"));
    }

    @Test void terminalStreamProbeBeforeStartAcknowledgmentPreservesBoth() {
        UUID plan=planWithStep("realtime_start");
        UUID step=ledger.resolveStep(run,OWNER,"realtime_start",null);
        var op=ledger.claim(OWNER,run,step,"step:"+step,"realtime_start","stream:1",Map.of(),msg);
        ledger.beginDispatch(OWNER,run,step,"realtime_start",op.operationId());
        UUID execution=UUID.randomUUID();
        db.update("""
                INSERT INTO ai_stream_execution(execution_id,job_id,owner_id,operation_id,step_id,holder_id,state,ended_at,end_reason)
                VALUES (?,1,?,?,?,?,'succeeded',now(),'completed')
                """,execution,OWNER,op.operationId(),step,UUID.randomUUID());
        new InstanceReconciler(db,ledger,mapper).reconcileRunningSteps();
        ledger.complete(op.operationId(),"accepted",Map.of("data",Map.of("executionId",execution,"instanceRef","stream:1",
                "result",Map.of("source","actual"))),"stream:1",null,false);
        assertEquals("succeeded",plans.getPlan(OWNER,plan).get("state"));
        assertEquals("actual",db.queryForObject("SELECT receipt#>>'{data,result,source}' FROM ai_operation WHERE id=?",String.class,op.operationId()));
        assertEquals("completed",db.queryForObject("SELECT receipt->>'endReason' FROM ai_operation WHERE id=?",String.class,op.operationId()));
    }

    @Test void durableCancellationRetriesAfterLateIdAndWorkerRestartWithoutDuplicatingEvents() {
        var gateway=mock(DeerFlowSessionClient.class);
        when(gateway.cancelConfirmed(conv.toString(),"late-id",OWNER)).thenReturn(false,true);
        UUID request=UUID.randomUUID();
        var body=new LinkedHashMap<String,Object>();
        body.put("conversationId",conv.toString());
        body.put("expectedPlanId",null);
        body.put("expectedPlanRevision",null);
        body.put("requestId",request.toString());
        db.update("UPDATE ai_run SET upstream_dispatched=true WHERE id=?",run);
        assertEquals("pending",controls.stop(OWNER,run,body).get("upstreamState"));
        var first=new UpstreamCancellation(db,gateway);
        first.drain();
        assertEquals("pending",controls.lookup(OWNER,request).get("upstreamState"));
        db.update("UPDATE ai_control_request SET attempts=7,check_after=now() WHERE request_id=?",request);
        first.drain();
        assertEquals("failed",controls.lookup(OWNER,request).get("upstreamState"));
        verifyNoInteractions(gateway);
        first.receivedId(run,"late-id");
        first.drain();
        assertEquals("pending",controls.stop(OWNER,run,body).get("upstreamState"));
        verify(gateway).cancelConfirmed(conv.toString(),"late-id",OWNER);
        first.close();
        var restarted=new UpstreamCancellation(db,gateway);
        db.update("UPDATE ai_control_request SET check_after=now() WHERE request_id=?",request);
        restarted.drain();
        assertEquals("acknowledged",controls.stop(OWNER,run,body).get("upstreamState"));
        restarted.receivedId(run,"unexpected-second-id");
        restarted.drain();
        restarted.close();
        verify(gateway,times(2)).cancelConfirmed(conv.toString(),"late-id",OWNER);
        verifyNoMoreInteractions(gateway);
        assertEquals("cancelled",controls.lookup(OWNER,request).get("state"));
        assertEquals(1,db.queryForObject("SELECT count(*) FROM ai_event WHERE run_id=? AND kind='run.failed'",Integer.class,run));
        assertEquals(1,db.queryForObject("SELECT count(*) FROM ai_control_request WHERE run_id=?",Integer.class,run));
    }
}
