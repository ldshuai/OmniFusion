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
    private final UUID conv=UUID.randomUUID(), run=UUID.randomUUID(), msg=UUID.randomUUID();
    private static final long OWNER=989898L;

    @BeforeEach void setup() throws Exception {
        ds=new SingleConnectionDataSource("jdbc:postgresql://127.0.0.1:28883/upgradecheck","datacollect",
                System.getenv("OMNI_TEST_CLONE_PASSWORD"),true);
        ds.getConnection().setAutoCommit(false);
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
        db.update("INSERT INTO ai_conversation(id,owner_id,thread_id,model) VALUES(?,?,?,'omnifusion')",conv,OWNER,conv.toString());
        db.update("INSERT INTO ai_message(id,conversation_id,ordinal,role,body) VALUES(?,?,1,'user','test')",msg,conv);
        db.update("INSERT INTO ai_run(id,conversation_id,client_message_id,request_digest,basis_message_id) VALUES(?,?,'m','x',?)",run,conv,msg);
        ledger=new OperationLedger(db,mapper);
        plans=new PlanService(db,mapper);
    }
    @AfterEach void cleanup() throws Exception {
        if(ds!=null) try { ds.getConnection().rollback(); } finally { ds.destroy(); }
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
        assertFalse(plans.cancelActiveRun(OWNER,UUID.randomUUID()));
        assertTrue(plans.cancelActiveRun(OWNER,run));
        assertFalse(access.permits(ctx,tool));
        assertFalse(plans.cancelActiveRun(OWNER,run));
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
        assertTrue(plans.cancelActiveRun(OWNER,run));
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
        assertFalse(plans.cancelActiveRun(OWNER,run));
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
}
