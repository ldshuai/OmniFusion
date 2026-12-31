package com.datacollect.ai.execution;

import com.datacollect.ai.conversation.ConversationService;
import com.datacollect.ai.gateway.DeerFlowSessionClient;
import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.springframework.test.util.ReflectionTestUtils.setField;

/** Separate connections are necessary to exercise lock waits and committed changes. */
@EnabledIfEnvironmentVariable(named="OMNI_TEST_CLONE_PASSWORD", matches=".+")
class PlanControlConcurrencyTest {
    @Test void cancelContinueEditAndClaimRecheckTheLockedPlan() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:28883/upgradecheck",
                "datacollect",System.getenv("OMNI_TEST_CLONE_PASSWORD"));
        var db = new JdbcTemplate(ds);
        String schema = "race_" + UUID.randomUUID().toString().replace("-","");
        db.execute("CREATE SCHEMA "+schema);
        var pool = Executors.newFixedThreadPool(4);
        try {
            ds.setSchema(schema);
            var setup = new ResourceDatabasePopulator();
            for (String file : List.of("V19__ai_conversations_runs_receipts","V20__ai_plans_and_steps",
                    "V23__ai_run_bindings","V33__ai_execution_control"))
                setup.addScript(new ClassPathResource("db/migration/"+file+".sql"));
            setup.execute(ds);
            var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
            tx.setTimeout(10);
            var mapper = new ObjectMapper();
            var ledger = new OperationLedger(db,mapper);
            var plans = new PlanService(db,mapper);
            var conversations = new ConversationService(db,mock(DeerFlowSessionClient.class),plans,mapper);
            var controls = new ExecutionControlService(db,new ControlRequests(db,mapper),tx,conversations,null,null);
            setField(controls,"independent",true);

            UUID conv=UUID.randomUUID(), msg=UUID.randomUUID(), run=UUID.randomUUID();
            db.update("INSERT INTO ai_conversation(id,owner_id,thread_id,model) VALUES(?,1,'race','test')",conv);
            db.update("INSERT INTO ai_message(id,conversation_id,ordinal,role) VALUES(?,?,1,'user')",msg,conv);
            db.update("INSERT INTO ai_run(id,conversation_id,client_message_id,request_digest,basis_message_id) VALUES(?,?,'x','x',?)",run,conv,msg);
            var created = tx.execute(t -> plans.createForRun(run,1L,conv,"race",
                    List.of(Map.of("stepKey","s","intent",Map.of("tool","first")))));
            UUID plan = UUID.fromString(created.get("id").toString());
            UUID step = ledger.resolveStep(run,1L,"first",null);
            var cancel = Map.<String,Object>of("revision",1,"requestId",UUID.randomUUID().toString(),
                    "expectedRunId",run.toString(),"expectedRunConversationId",conv.toString());
            // Changing the tool invalidates the concurrent claim, regardless of lock acquisition order.
            List<Runnable> actions = List.of(
                    () -> controls.cancelPlan(1L,plan,cancel),
                    () -> plans.continueInConversation(1L,plan,conv,1L),
                    () -> plans.updateFromTool(1L,run,plan,1L,List.of(Map.of("stepKey","s","intent",Map.of("tool","second")))),
                    () -> ledger.claim(1L,run,step,"step:"+step,"first","target",Map.of(),msg));
            var ready = new CyclicBarrier(actions.size());
            List<Future<Boolean>> results = new ArrayList<>();
            for (var action : actions) results.add(pool.submit(() -> {
                ready.await(10,TimeUnit.SECONDS);
                try {
                    tx.executeWithoutResult(t -> action.run());
                    return true;
                } catch (BusinessException conflict) {
                    assertEquals(409,conflict.getCode());
                    return false;
                }
            }));
            int successes=0;
            for (var result : results) if (result.get(15,TimeUnit.SECONDS)) successes++;
            assertEquals(1,successes);
            assertFalse(results.get(1).get());
            assertEquals(2L,db.queryForObject("SELECT revision FROM ai_plan",Long.class));
            assertEquals(results.get(0).get()?1:0,db.queryForObject("SELECT count(*) FROM ai_event WHERE kind='run.failed'",Integer.class));
            assertEquals(results.get(3).get()?1:0,db.queryForObject("SELECT count(*) FROM ai_operation",Integer.class));
        } finally {
            pool.shutdownNow();
            db.execute("DROP SCHEMA "+schema+" CASCADE");
        }
    }
}
