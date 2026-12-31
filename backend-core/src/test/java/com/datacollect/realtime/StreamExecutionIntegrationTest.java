package com.datacollect.realtime;

import com.datacollect.ai.execution.*;
import com.datacollect.common.BusinessException;
import com.datacollect.common.CryptoService;
import com.datacollect.etl.DagModels.*;
import com.datacollect.etl.DagValidator;
import com.datacollect.etl.OperatorRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/** Disposable local PostgreSQL database with the V33 schema. Uses real WebSocket sources, no external sink writes. */
@EnabledIfEnvironmentVariable(named="OMNI_TEST_STREAM_PASSWORD",matches=".+")
class StreamExecutionIntegrationTest {
    private final DriverManagerDataSource ds = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:29744/streamtest",
            "streamtest",System.getenv("OMNI_TEST_STREAM_PASSWORD"));
    private final JdbcTemplate db = new JdbcTemplate(ds);
    private final TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    private final ObjectMapper mapper = new ObjectMapper();
    private final StreamExecutions executions = new StreamExecutions(db);
    private final BusinessInstanceStopAdapter adapter = new BusinessInstanceStopAdapter(db,new ControlRequests(db,mapper),executions,tx);
    private final RealtimeJobManager manager = manager(executions);

    private RealtimeJobManager manager(StreamExecutions store) {
        return new RealtimeJobManager(db,mapper,new StreamTransformProcessor(mapper,
                new CryptoService("0123456789abcdeffedcba9876543210")),null,null,null,new DagValidator(new OperatorRegistry()),
                new RealtimeOperatorRegistry(),store,"127.0.0.1:1");
    }
    private final UUID conversation=UUID.randomUUID(),run=UUID.randomUUID(),plan=UUID.randomUUID(),
            operation=UUID.randomUUID(),step=UUID.randomUUID();
    private static final long OWNER = 931331L;
    private Long job;
    private String ref;
    private UUID execution;

    private void prepare(int port) {
        var source = new DagNode("in","rt_ws_source","in",new Position(0,0),Map.of("url","ws://127.0.0.1:"+port+"/data"));
        var sink = new DagNode("out","rt_kafka_sink","out",new Position(10,0),Map.of("bootstrapServers","127.0.0.1:1","topic","unused"));
        var dag = new DagDefinition("1.0",List.of(source,sink),List.of(new DagEdge("link","in","out","out","in")));
        job = manager.create("isolated-"+step,dag,OWNER);
        ref = "stream:"+job;
        db.update("INSERT INTO ai_conversation(id,owner_id,thread_id,model) VALUES(?,?,?,'test')",conversation,OWNER,conversation.toString());
        db.update("INSERT INTO ai_plan(id,conversation_id,owner_id,goal,state) VALUES(?,?,?,'isolated','running')",plan,conversation,OWNER);
        db.update("INSERT INTO ai_run(id,conversation_id,plan_id,client_message_id,request_digest) VALUES(?,?,?,'x','x')",run,conversation,plan);
        db.update("INSERT INTO ai_step(id,plan_id,step_key,state,instance_ref) VALUES(?,?,'test','running',?)",step,plan,ref);
        db.update("""
                INSERT INTO ai_operation(id,owner_id,run_id,step_id,action_key,tool,input_digest)
                VALUES(?,?,?,?,?,'realtime_start','digest')
                """,operation,OWNER,run,step,"step:"+step);
    }

    private void accepted() throws Exception {
        var data = Map.of("instanceRef",ref,"executionId",execution.toString());
        db.update("UPDATE ai_operation SET state='accepted',receipt=?::jsonb WHERE id=?",
                mapper.writeValueAsString(Map.of("data",data,"status","accepted")),operation);
        db.update("UPDATE ai_run SET state='cancelled' WHERE id=?",run);
        db.update("UPDATE ai_plan SET state='cancelled' WHERE id=?",plan);
    }

    private Map<String,Object> body() {
        return new HashMap<>(Map.of("requestId",UUID.randomUUID().toString(),"operationId",operation.toString(),
                "stepId",step.toString(),"executionId",execution.toString()));
    }

    private Map<String,Object> stop(Map<String,Object> body) {
        return tx.execute(status -> adapter.stop(OWNER,ref,body));
    }

    private void await(UUID batch, String state) throws Exception {
        for (int i=0;i<80;i++) {
            String actual = db.queryForObject("SELECT state FROM ai_stream_execution WHERE execution_id=?",String.class,batch);
            if (state.equals(actual)) return;
            Thread.sleep(100);
        }
        fail("Expected "+batch+" to reach "+state);
    }

    // Minimal loopback WebSocket peer. Code 1000 tests natural completion, code 1011 tests failure.
    private Socket connect(ServerSocket server) throws Exception {
        server.setSoTimeout(5000);
        Socket socket = server.accept();
        socket.setSoTimeout(5000);
        var lines = new BufferedReader(new InputStreamReader(socket.getInputStream(),StandardCharsets.US_ASCII));
        String key = null;
        for (String line; (line=lines.readLine())!=null && !line.isEmpty();) {
            if (line.toLowerCase(Locale.ROOT).startsWith("sec-websocket-key:")) key = line.split(":",2)[1].trim();
        }
        assertNotNull(key);
        String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                .digest((key+"258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
        String response = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "+accept+"\r\n\r\n";
        socket.getOutputStream().write(response.getBytes(StandardCharsets.US_ASCII));
        return socket;
    }

    @Test void onlyTheOriginalBatchCanBeStopped() throws Exception {
        try (var socket = new ServerSocket(0,5,InetAddress.getByName("127.0.0.1"))) {
            prepare(socket.getLocalPort());
            execution = UUID.fromString(manager.startJob(job,OWNER,operation).get("executionId").toString());
            var a = body();
            var b = body();
            UUID stopOperation = UUID.randomUUID();
            try (var peer = connect(socket)) {
                assertThrows(BusinessException.class,() -> stop(a)); // missing original receipt
                accepted();
                var view = body();
                view.put("instanceRef",ref);
                view.put("id",step.toString());
                adapter.decorate(OWNER,view);
                assertEquals(true,((Map<?,?>)view.get("stopControl")).get("allowed"));
                view.put("instanceRef","task:9");
                adapter.decorate(OWNER,view);
                assertEquals("unsupported",((Map<?,?>)view.get("stopControl")).get("stopState"));
                assertThrows(BusinessException.class,() -> adapter.stop(OWNER+1,ref,a));
                assertThrows(BusinessException.class,() -> adapter.stop(OWNER,"task:1",a));
                var wrong = body();
                wrong.remove("executionId");
                assertThrows(BusinessException.class,() -> stop(wrong));
                wrong.put("executionId",UUID.randomUUID().toString());
                assertEquals(409,assertThrows(BusinessException.class,() -> stop(wrong)).getCode());
                var first = CompletableFuture.supplyAsync(() -> stop(a));
                var second = CompletableFuture.supplyAsync(() -> stop(b));
                var result = first.get(10,TimeUnit.SECONDS);
                assertEquals("requested",result.get("stopState"));
                assertEquals(result,second.get(10,TimeUnit.SECONDS));
                assertEquals(result,stop(a));
                var changed = new HashMap<>(b);
                changed.put("executionId",UUID.randomUUID().toString());
                assertEquals(409,assertThrows(BusinessException.class,() -> stop(changed)).getCode());
                assertEquals(409,assertThrows(BusinessException.class,() -> manager.delete(job)).getCode());
                assertEquals(1,db.queryForObject("SELECT count(*) FROM ai_control_request WHERE execution_id=?",Integer.class,execution));
                assertFalse(new StreamExecutions(db).claim(execution));
                // An independent MCP request targets the same batch. Simulate losing its response.
                UUID followUp=UUID.randomUUID();
                db.update("INSERT INTO ai_run(id,conversation_id,client_message_id,request_digest) VALUES(?,?,'stop','s')",
                        followUp,conversation);
                db.update("""
                        INSERT INTO ai_operation(id,owner_id,run_id,action_key,tool,input_digest)
                        VALUES(?,?,?,?,'realtime_stop','stop-digest')
                        """,stopOperation,OWNER,followUp,"stop:"+execution);
                tx.executeWithoutResult(status -> manager.stopJob(job,OWNER,execution,stopOperation));
                manager.pollStops();
                assertFalse(executions.claim(execution));
                await(execution,"cancelled");
                assertEquals(0x88,peer.getInputStream().read());
            }
            tx.executeWithoutResult(s -> new InstanceReconciler(db,new OperationLedger(db,mapper),mapper).reconcileRunningSteps());
            adapter.reconcile();
            assertEquals("cancelled",db.queryForObject("SELECT state FROM ai_step WHERE id=?",String.class,step));
            assertEquals("cancelled",db.queryForObject("SELECT state FROM ai_plan WHERE id=?",String.class,plan));
            assertEquals(execution.toString(),db.queryForObject("SELECT receipt#>>'{data,executionId}' FROM ai_operation WHERE id=?",String.class,operation));
            assertEquals("succeeded",db.queryForObject("SELECT state FROM ai_operation WHERE id=?",String.class,stopOperation));
            assertEquals("stopped",db.queryForObject("SELECT receipt->>'stopState' FROM ai_operation WHERE id=?",String.class,stopOperation));
            assertEquals("stopped",stop(a).get("stopState"));
            assertEquals("stopped",stop(b).get("stopState"));
            UUID next = UUID.fromString(manager.startJob(job,OWNER,null).get("executionId").toString());
            try (var peer = connect(socket)) {
                assertEquals(409,assertThrows(BusinessException.class,() -> stop(body())).getCode());
                assertEquals("stopped",stop(a).get("stopState"));
                assertThrows(BusinessException.class,() -> manager.stopJob(job,OWNER,execution));
                assertThrows(BusinessException.class,() -> manager.stopJob(job,OWNER+1,next));
                assertEquals("RUNNING",manager.getById(job).get("status"));
                peer.getOutputStream().write(new byte[]{(byte)0x88,2,3,(byte)232});
                await(next,"succeeded");
            }
            UUID last = UUID.fromString(manager.startJob(job,OWNER,null).get("executionId").toString());
            try (var peer = connect(socket)) {
                peer.getOutputStream().write(new byte[]{(byte)0x88,2,3,(byte)243});
                await(last,"failed");
            }
        }
    }

    @Test void naturalCloseBeforeDispatchReturnsAlreadyFinished() throws Exception {
        closeBeforeDispatch(1000,"succeeded","already_finished");
    }

    @Test void sourceErrorBeforeDispatchDoesNotReportSuccess() throws Exception {
        closeBeforeDispatch(1011,"failed","failed");
    }

    private void closeBeforeDispatch(int code, String expectedBatch, String expectedStop) throws Exception {
        try (var socket = new ServerSocket(0,5,InetAddress.getByName("127.0.0.1"))) {
            prepare(socket.getLocalPort());
            execution = UUID.fromString(manager.startJob(job,OWNER,operation).get("executionId").toString());
            try (var peer = connect(socket)) {
                accepted();
                var request = body();
                assertEquals("requested",stop(request).get("stopState"));
                // Source closes before the holder polls the durable stop command.
                peer.getOutputStream().write(new byte[]{(byte)0x88,2,3,(byte)code});
                await(execution,expectedBatch);
                manager.pollStops();
                adapter.reconcile();
                assertEquals(expectedStop,stop(request).get("stopState"));
            }
        }
    }

    /** Child JVM holds the source. Stall only the terminal database write, after the real close frame. */
    public static void main(String[] args) throws Exception {
        var fixture = new StreamExecutionIntegrationTest();
        var holder = fixture.manager(new StreamExecutions(fixture.db) {
            @Override public void finish(Long id, UUID batch, String state, String metrics) {
                new CompletableFuture<Void>().join();
            }
        });
        holder.startJob(Long.valueOf(args[0]),OWNER,UUID.fromString(args[1]));
        while (System.in.read()!=-1) holder.pollStops();
    }

    @Test void lostHolderDoesNotTriggerAnotherDispatch() throws Exception {
        Map<String,Object> request;
        try (var socket = new ServerSocket(0,5,InetAddress.getByName("127.0.0.1"))) {
            prepare(socket.getLocalPort());
            var child = new ProcessBuilder(System.getProperty("java.home")+"/bin/java","-cp",
                    System.getProperty("java.class.path"),getClass().getName(),job.toString(),operation.toString())
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            try (var peer = connect(socket)) {
                execution = db.queryForObject("SELECT execution_id FROM ai_stream_execution WHERE job_id=?",UUID.class,job);
                accepted();
                request = body();
                assertEquals("requested",stop(request).get("stopState"));
                child.getOutputStream().write(1);
                child.getOutputStream().flush();
                assertEquals(0x88,peer.getInputStream().read());
                assertTrue(db.queryForObject("SELECT dispatched_at IS NOT NULL FROM ai_stream_execution WHERE execution_id=?",
                        Boolean.class,execution));
            } finally {
                child.destroyForcibly();
                assertTrue(child.waitFor(5,TimeUnit.SECONDS));
            }
        }
        db.update("UPDATE ai_stream_execution SET heartbeat_at=now()-interval '60 seconds' WHERE execution_id=?",execution);
        var restarted = new StreamExecutions(db);
        restarted.heartbeat(List.of());
        adapter.reconcile();
        assertEquals("unknown",stop(request).get("stopState"));
        assertFalse(restarted.claim(execution));
        assertThrows(BusinessException.class,() -> restarted.requestStop(job,OWNER,execution));
        assertEquals("UNKNOWN",manager.getById(job).get("status"));
    }
}
