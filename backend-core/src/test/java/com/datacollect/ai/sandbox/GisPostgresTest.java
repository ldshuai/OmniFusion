package com.datacollect.ai.sandbox;

import com.datacollect.ai.AiProperties;
import com.datacollect.ai.conversation.AiV2Controller;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import com.datacollect.ai.conversation.ConversationService;
import com.datacollect.ai.gateway.DeerFlowSessionClient;
import com.datacollect.auth.*;
import com.datacollect.common.BusinessException;
import com.datacollect.common.CryptoService;
import com.datacollect.governance.mcp.ToolRegistry;
import com.datacollect.governance.mcp.tools.SandboxStagingTools;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import io.minio.MinioClient;
import io.minio.GetObjectArgs;
import java.security.MessageDigest;
import java.util.HexFormat;
import io.minio.MakeBucketArgs;
import io.minio.UploadObjectArgs;
import io.minio.ListObjectsArgs;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.io.ByteArrayOutputStream;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named="GIS_TEST_JDBC_URL",matches=".+")
class GisPostgresTest {
    @TempDir Path home;
    final UUID conversation=UUID.randomUUID(), origin=UUID.randomUUID(), user=UUID.randomUUID();
    final String schema="gis_"+conversation.toString().replace("-","");
    final ToolRegistry.ToolCallContext ctx=new ToolRegistry.ToolCallContext(origin.toString(),1L,"user:1","global",
            conversation.toString(),Set.of(),true);
    final GisRunnerClient runner=mock(GisRunnerClient.class);
    final AuthService auth=mock(AuthService.class);
    final DeerFlowSessionClient gateway=mock(DeerFlowSessionClient.class);
    final ObjectMapper json=new ObjectMapper();
    final GisPublisher publisher=mock(GisPublisher.class);
    JdbcTemplate jdbc;
    TransactionTemplate tx;
    GisAccess access;
    SandboxStagingService staging;
    GisJobs jobs;
    GisDelivery delivery;
    ConversationService conversations;
    ToolRegistry registry;

    final CryptoService crypto=new CryptoService(UUID.randomUUID().toString().replace("-",""));
    MockEnvironment env;

    @BeforeEach void setup() throws Exception {
        var source=new DriverManagerDataSource(System.getenv("GIS_TEST_JDBC_URL"),System.getenv().getOrDefault("GIS_TEST_USER","postgres"),System.getenv("GIS_TEST_PASSWORD"));
        jdbc=new JdbcTemplate(source);
        jdbc.execute("CREATE SCHEMA "+schema);
        source.setSchema(schema);
        tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V19__ai_conversations_runs_receipts.sql"),
                new ClassPathResource("db/migration/V20__ai_plans_and_steps.sql"),
                new ClassPathResource("db/migration/V23__ai_run_bindings.sql"),
                new ClassPathResource("db/migration/V31__sql_result_snapshots.sql"),
                new ClassPathResource("db/migration/V33__ai_execution_control.sql"),
                new ClassPathResource("db/migration/V27__gis_sandbox_jobs.sql")).execute(source);
        jdbc.execute(new ClassPathResource("db/migration/V28__gis_publication_and_events.sql").getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        jdbc.execute(new ClassPathResource("db/migration/V29__gis_datasource_refs.sql").getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        jdbc.execute(new ClassPathResource("db/migration/V30__sql_analysis_artifacts.sql").getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        jdbc.execute("CREATE TABLE ds_datasource(id bigint PRIMARY KEY,name text,ds_type text,host text,port int,database_name text,username text,password_enc text,status smallint,created_by bigint)");
        jdbc.execute("CREATE TABLE ds_file_resource(id bigint,name text,folder_path text,archive_root text,bucket text,object_key text,size_bytes bigint,created_by bigint)");
        jdbc.update("INSERT INTO ai_conversation(id,owner_id,thread_id,model) VALUES (?,1,'omni-1','model')",conversation);
        jdbc.update("INSERT INTO ai_run(id,conversation_id,client_message_id,request_digest,without_memory) VALUES (?,?,'first','digest',true)",origin,conversation);
        jdbc.update("INSERT INTO ds_file_resource VALUES(1,'a.gdbtable','/d_1/test.gdb/','/d_1/','bucket',?,9,1)",user.toString());
        when(auth.loadPrincipal(1L)).thenReturn(new AuthPrincipal(1L,"test",List.of(),List.of("governance.gis.execute")));
        env=new MockEnvironment().withProperty("GIS_ENABLED","true").withProperty("OMNI_DEERFLOW_HOME",home.toString())
                .withProperty("GIS_SANDBOX_GID",Files.getAttribute(home,"unix:gid").toString())
                .withProperty("OMNI_MINIO_EXTERNAL_ENDPOINT","http://external.test:9000")
                .withProperty("dc.minio.access-key","access").withProperty("dc.minio.secret-key","test-only-secret");
        var ai=new AiProperties();
        ai.setEnabled(true);
        ai.setAssistantId("data-governance");
        ai.setGatewayOwnerUserId(user.toString());
        access=new GisAccess(auth,env,ai);
        staging=new SandboxStagingService(jdbc,access,new GisStorage(null,env),json,env,new GisDataSources(jdbc,env,crypto));
        jobs=new GisJobs(jdbc,tx,json,access,staging,runner,0);
        conversations=new ConversationService(jdbc,gateway,null,json);
        ReflectionTestUtils.setField(conversations,"transactions",tx);
        delivery=new GisDelivery(jdbc,tx,jobs,access,conversations);
        registry=new ToolRegistry(json);
        registry.loadCatalog();
        new SandboxStagingTools(registry,access,staging,jobs,Optional.of(publisher));
    }

    @AfterEach void cleanup() { jdbc.execute("DROP SCHEMA "+schema+" CASCADE"); }

    UUID stage() throws Exception {
        return GisAccess.id(staging.stage(ctx,Map.of("fileIds",List.of(1))).get("jobId"));
    }

    GisEvent success(UUID id) {
        return new GisEvent(UUID.randomUUID(),id,5,"succeeded",null,100,null,
                List.of(new GisEvent.Output("report.json",1,"a".repeat(64))));
    }

    @Test void stagesLogicalNamesAndChecksAccess() throws Exception {
        UUID job=stage();
        Path manifest=home.resolve("users/"+user+"/threads/omni-1/user-data/workspace/.gis-context/"+job+"/files.json");
        var file=json.readTree(manifest.toFile()).at("/items/0");
        assertEquals("test.gdb/a.gdbtable",file.path("relative_path").asText());
        assertTrue(file.path("download_url").asText().startsWith("http://external.test:9000/bucket/"+user+"?"));
        assertFalse(jdbc.queryForObject("SELECT inputs::text FROM ai_gis_job",String.class).contains("http"));
        jdbc.update("INSERT INTO ds_file_resource VALUES(2,'a','/b/d_1',null,'bucket','x',1,1),(3,'b','/dx1/',null,'bucket','y',1,2)");
        var inputs=staging.resolve(access.actor(1),List.of(1),List.of("d_1","/b/d_1/"),true);
        assertEquals(2,inputs.size());
        assertNotEquals(inputs.get(0).group(),inputs.get(1).group());
        for(String root:List.of("/","","dx1","../d_1","missing"))
            assertThrows(BusinessException.class,()->staging.stage(ctx,Map.of("folderPaths",List.of(root))));
        assertThrows(BusinessException.class,()->staging.stage(ctx,Map.of()));
        assertThrows(BusinessException.class,()->staging.stage(ctx,Map.of("threadId","other")));
        jdbc.update("UPDATE ai_conversation SET deleted_at=now()");
        assertThrows(BusinessException.class,()->jobs.status(ctx,job));
        verifyNoInteractions(runner);
    }

    @Test void commandTimeoutBoundsAndDefault() throws Exception {
        var definition=registry.findDefinition("sandbox_execute").orElseThrow();
        for(int timeout:List.of(0,3601)) {
            UUID job=stage();
            var args=Map.<String,Object>of("jobId",job.toString(),"script","true","timeoutSeconds",timeout);
            assertFalse(registry.validateArguments(definition,args).isEmpty());
            assertThrows(BusinessException.class,()->jobs.execute(ctx,args));
        }
        verifyNoInteractions(runner);
        for(int timeout:List.of(1,900,3600)) {
            UUID job=stage();
            var args=new HashMap<String,Object>();
            args.put("jobId",job.toString());
            args.put("script","true");
            if (timeout!=900) args.put("timeoutSeconds",timeout);
            when(runner.submit(any())).thenReturn(success(job));
            call(ctx,"sandbox_execute",args);
            verify(runner).submit(argThat(body -> job.equals(body.get("jobId")) && Integer.valueOf(timeout).equals(body.get("timeoutSeconds"))));
        }
    }

    @Test void earlyCallbackAndReplay() throws Exception {
        var inline=new GisJobs(jdbc,tx,json,access,staging,runner,20);
        var id=stage();
        var event=success(id);
        when(runner.submit(any())).thenAnswer(i->{
            staging.prepare(id);
            jobs.event(id,event);
            return new GisEvent(UUID.randomUUID(),id,1,"queued",null,null,null,null);
        });
        var args=Map.<String,Object>of("jobId",id,"script","echo hello");
        assertEquals("inline",inline.execute(ctx,args).get("delivery_state"));
        assertEquals("succeeded",inline.execute(ctx,args).get("execution_state"));
        assertThrows(BusinessException.class,()->inline.execute(ctx,Map.of("jobId",id,"script","other")));
        verify(runner).submit(any());
        jobs.event(id,event);
        delivery.drain();
        registry.findHandler("sandbox_publish_outputs").orElseThrow().handle(ctx,Map.of("jobId",id));
        verify(publisher).publish(id,origin,List.of("report.json"));
        doAnswer(i->{
            Consumer<DeerFlowSessionClient.GatewayEvent> sink=i.getArgument(9);
            sink.accept(new DeerFlowSessionClient.GatewayEvent("messages","[{\"type\":\"AIMessageChunk\",\"content\":\"已处理\"},{}]"));
            return null;
        }).when(gateway).streamRun(any(),any(),any(),any(),any(),any(),any(),any(),any(),any());
        ReflectionTestUtils.invokeMethod(conversations,"executeUpstreamRun",origin,1L,conversation,"omni-1","model",
                "转换",Map.of(),List.of(),List.of("sandbox_execute"));
        assertEquals("delivered",jobs.status(ctx,id).get("delivery_state"));
        assertEquals(List.of("assistant"),jdbc.queryForList("SELECT role FROM ai_message",String.class));
        delivery.reconcile();
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM ai_gis_resume",Integer.class));
    }

    @Test void busyDefersThenResumesOnce() throws Exception {
        UUID id=stage();
        when(runner.submit(any())).thenReturn(new GisEvent(UUID.randomUUID(),id,1,"queued",null,null,null,null));
        assertEquals("pending_resume",jobs.execute(ctx,Map.of("jobId",id,"script","test")).get("delivery_state"));
        for (int seq=2;seq<=4;seq++) jobs.event(id,new GisEvent(UUID.randomUUID(),id,seq,"running","download",seq,null,null));
        assertEquals(4,jobs.status(ctx,id).get("progress"));
        var event=success(id);
        var concurrent=new CyclicBarrier(2);
        var duplicate=CompletableFuture.runAsync(()->{
            try { concurrent.await(5,TimeUnit.SECONDS); jobs.event(id,event); }
            catch (Exception e) { throw new CompletionException(e); }
        });
        concurrent.await(5,TimeUnit.SECONDS);
        jobs.event(id,event);
        duplicate.join();
        jobs.event(id,new GisEvent(UUID.randomUUID(),id,6,"running",null,null,null,null));
        assertEquals("succeeded",jobs.status(ctx,id).get("execution_state"));
        jdbc.update("UPDATE ai_run SET state='done'");
        jdbc.update("INSERT INTO ai_run(id,conversation_id,client_message_id,request_digest) VALUES (?,?,'next','digest')",UUID.randomUUID(),conversation);
        // Simulate an already selected candidate after the next run acquired the conversation.
        tx.executeWithoutResult(ignored -> ReflectionTestUtils.invokeMethod(delivery,"resume",id));
        delivery.drain();
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM ai_gis_resume",Integer.class));
        verifyNoInteractions(gateway);
        jdbc.update("UPDATE ai_run SET state='done'");
        doAnswer(i->{
            Consumer<DeerFlowSessionClient.GatewayEvent> sink=i.getArgument(9);
            sink.accept(new DeerFlowSessionClient.GatewayEvent("messages","[{\"type\":\"AIMessageChunk\",\"content\":\"完成\"},{}]"));
            return null;
        }).when(gateway).streamRun(eq("omni-1"),anyString(),eq("user:1"),eq("model"),contains(id.toString()),
                argThat(p->Boolean.TRUE.equals(p.get("withoutMemory"))),anyList(),eq(List.of("sandbox_job_status","sandbox_publish_outputs")),any(),any());
        delivery.drain();
        delivery.drain();
        for(int i=0;i<100 && !"delivered".equals(jobs.status(ctx,id).get("delivery_state"));i++) Thread.sleep(20);
        assertEquals("delivered",jobs.status(ctx,id).get("delivery_state"));
        assertEquals(List.of("assistant"),jdbc.queryForList("SELECT role FROM ai_message",String.class));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM ai_run WHERE client_message_id LIKE 'gis-completed:%'",Integer.class));
    }

    @Test void lostAckAndRevocation() throws Exception {
        UUID id=stage();
        when(runner.submit(any())).thenThrow(new org.springframework.web.client.ResourceAccessException("lost"));
        when(runner.snapshot(id)).thenReturn(new GisEvent(UUID.randomUUID(),id,2,"failed",null,null,"PREPARATION_FAILED",null));
        assertEquals("failed",jobs.execute(ctx,Map.of("jobId",id,"script","test")).get("execution_state"));
        assertThrows(BusinessException.class,()->registry.findHandler("sandbox_publish_outputs").orElseThrow().handle(ctx,Map.of("jobId",id)));
        jdbc.update("UPDATE ai_run SET state='done'");
        when(auth.loadPrincipal(1L)).thenReturn(new AuthPrincipal(1L,"test",List.of(),List.of()));
        delivery.drain();
        assertEquals("suppressed",jdbc.queryForObject("SELECT delivery_state FROM ai_gis_job",String.class));
        verifyNoInteractions(gateway,publisher);
    }

    @Test void interruptedResumeRecoversOneNoticeWithoutReplay() throws Exception {
        UUID id=stage();
        var inline=new GisJobs(jdbc,tx,json,access,staging,runner,20);
        when(runner.submit(any())).thenReturn(success(id));
        assertEquals("inline",inline.execute(ctx,Map.of("jobId",id,"script","compute")).get("delivery_state"));
        jdbc.update("UPDATE ai_run SET updated_at=now()-interval '5 minutes'");
        delivery.reconcile();
        assertEquals("pending_resume",jobs.status(ctx,id).get("delivery_state"));
        // Simulate a committed resume followed by process death before its first model event.
        UUID resume=UUID.randomUUID();
        jdbc.update("INSERT INTO ai_run(id,conversation_id,client_message_id,request_digest,updated_at) VALUES (?,?,?,'digest',now()-interval '5 minutes')",
                resume,conversation,"gis-completed:"+id);
        jdbc.update("UPDATE ai_gis_job SET delivery_state='resuming',resume_run_id=?",resume);
        jdbc.update("DELETE FROM ai_gis_resume");
        delivery.reconcile();
        delivery.drain();
        delivery.reconcile();
        delivery.drain();
        assertEquals("delivered",jobs.status(ctx,id).get("delivery_state"));
        assertEquals(List.of("assistant"),jdbc.queryForList("SELECT role FROM ai_message",String.class));
        verify(runner).submit(any());
        verifyNoInteractions(gateway,publisher);
    }

    @Test void gapAndDeletedConversation() throws Exception {
        UUID id=stage();
        when(runner.submit(any())).thenReturn(new GisEvent(UUID.randomUUID(),id,1,"queued",null,null,null,null));
        jobs.execute(ctx,Map.of("jobId",id,"script","test"));
        jobs.event(id,new GisEvent(UUID.randomUUID(),id,3,"running","compute",null,null,null));
        when(runner.snapshot(id)).thenReturn(success(id));
        delivery.reconcile();
        verify(runner).snapshot(id);
        assertEquals("succeeded",jobs.status(ctx,id).get("execution_state"));
        jdbc.update("UPDATE ai_run SET state='done'");
        jdbc.update("UPDATE ai_conversation SET deleted_at=now()");
        delivery.drain();
        assertEquals("suppressed",jdbc.queryForObject("SELECT delivery_state FROM ai_gis_job",String.class));
        verifyNoInteractions(gateway,publisher);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"19900,inline","20000,pending_resume","20100,pending_resume"})
    void concurrentCutoff(long elapsed, String expected) throws Exception {
        UUID id=stage();
        var cutoff=java.time.Instant.parse("2026-12-24T00:00:20Z");
        jdbc.update("""
                UPDATE ai_gis_job SET origin_run_id=?,execution_state='running',delivery_state='waiting',wait_until=?
                """,origin,java.sql.Timestamp.from(cutoff));
        var locked=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        var node=new GisJobs(jdbc,tx,json,access,staging,runner,20) {
            @Override java.time.Instant databaseNow() {
                locked.countDown();
                try { assertTrue(release.await(5,TimeUnit.SECONDS)); }
                catch(InterruptedException ex) { throw new AssertionError(ex); }
                return cutoff.plusMillis(elapsed-20000);
            }
        };
        var callback=CompletableFuture.runAsync(()->node.event(id,success(id)));
        assertTrue(locked.await(5,TimeUnit.SECONDS));
        var timeout=CompletableFuture.runAsync(()->jobs.background(id));
        release.countDown();
        CompletableFuture.allOf(callback,timeout).get(10,TimeUnit.SECONDS);
        assertEquals(expected,jobs.status(ctx,id).get("delivery_state"));
        assertEquals(expected.equals("inline")?0:1,jdbc.queryForObject("SELECT count(*) FROM ai_gis_resume",Integer.class));
    }

    @Test void manifestQuotaAndOwnershipAtSubmission() throws Exception {
        jdbc.execute("""
                INSERT INTO ds_file_resource SELECT i,'part'||i,'/many/',NULL,'bucket','key'||i,1,1
                FROM generate_series(2,2001) i
                """);
        assertEquals(2000,staging.resolve(access.actor(1),List.of(),List.of("many"),true).size());
        jdbc.update("INSERT INTO ds_file_resource VALUES(2002,'extra','/many/',NULL,'bucket','extra',1,1)");
        assertThrows(BusinessException.class,()->staging.resolve(access.actor(1),List.of(),List.of("many"),true));
        UUID id=stage();
        UUID second=UUID.randomUUID();
        jdbc.update("INSERT INTO ai_conversation(id,owner_id,thread_id,model) VALUES (?,1,'omni-2','model')",second);
        var other=new ToolRegistry.ToolCallContext(origin.toString(),1L,"user:1","global",second.toString(),Set.of(),true);
        assertThrows(BusinessException.class,()->jobs.status(other,id));
        jdbc.update("UPDATE ai_gis_job SET execution_state='queued'");
        jdbc.update("UPDATE ds_file_resource SET created_by=2 WHERE id=1");
        assertThrows(BusinessException.class,()->staging.prepare(id));
    }

    @Test void disallowsExternalIdentityAndMissingReceiptDoesNotResubmit() throws Exception {
        var definition=registry.findDefinition("sandbox_stage_inputs").orElseThrow();
        for (String field:List.of("ownerId","threadId","workspace","password","host"))
            assertFalse(registry.validateArguments(definition,Map.of("fileIds",List.of(1),field,"x")).isEmpty());
        UUID job=stage();
        when(runner.submit(any())).thenThrow(new org.springframework.web.client.ResourceAccessException("lost"));
        when(runner.snapshot(job)).thenThrow(org.springframework.web.client.HttpClientErrorException.create(
                org.springframework.http.HttpStatus.NOT_FOUND,"missing",new org.springframework.http.HttpHeaders(),null,null));
        var args=Map.<String,Object>of("jobId",job,"script","compute");
        assertEquals("unknown",jobs.execute(ctx,args).get("execution_state"));
        assertEquals("unknown",jobs.execute(ctx,args).get("execution_state"));
        verify(runner).submit(any());
        verifyNoInteractions(publisher);
    }

    @Test void postgisPermissionsAndRefresh() throws Exception {
        var request=Map.<String,Object>of("datasourceIds",List.of(1,1),"fileIds",List.of(1));
        var write=Map.<String,Object>of("datasourceIds",List.of(1),"writeDatasourceIds",List.of(1));
        jdbc.update("INSERT INTO ds_datasource VALUES(1,'demo','POSTGRESQL','postgres',5432,'db','reader',?,1,1)",crypto.encryptSm4("fixture"));
        assertThrows(BusinessException.class,()->staging.stage(ctx,request));
        env.withProperty("GIS_READ_ONLY_DATASOURCE_IDS","1");
        assertThrows(BusinessException.class,()->staging.stage(ctx,write));
        assertThrows(BusinessException.class,()->staging.stage(ctx,Map.of("datasourceIds",List.of(1),"writeDatasourceIds",List.of(2))));
        for (String change:List.of("ds_type='MYSQL'","ds_type='POSTGRESQL',status=0","status=1,created_by=2")) {
            jdbc.execute("UPDATE ds_datasource SET "+change);
            assertThrows(BusinessException.class,()->staging.stage(ctx,request));
        }
        jdbc.execute("UPDATE ds_datasource SET created_by=1");
        var staged=staging.stage(ctx,request);
        UUID job=GisAccess.id(staged.get("jobId"));
        var context=home.resolve("users/"+user+"/threads/omni-1/user-data/workspace/.gis-context/"+job);
        assertTrue(Files.isRegularFile(context.resolve("files.json")));
        var path=context.resolve("datasources.json");
        assertEquals(0640,(int)Files.getAttribute(path,"unix:mode") & 0777);
        assertEquals(1,json.readTree(path.toFile()).path("datasources").size());
        assertFalse(json.writeValueAsString(staged).contains("fixture"));
        jdbc.execute("UPDATE ai_gis_job SET execution_state='queued'");
        jdbc.update("UPDATE ds_datasource SET password_enc=?",crypto.encryptSm4("rotated"));
        staging.prepare(job);
        assertTrue(Files.readString(path).contains("rotated"));
        jdbc.execute("UPDATE ds_datasource SET status=0");
        assertThrows(BusinessException.class,()->staging.prepare(job));
        verifyNoInteractions(runner);
    }

    @Test
    @EnabledIfEnvironmentVariable(named="GIS_TEST_POSTGIS",matches="true")
    void realPostgis() throws Exception {
        runDelivery(Scenario.POSTGIS);
    }

    private void cleanReceipt(Object value) throws Exception {
        assertFalse(json.writeValueAsString(value).contains(System.getenv("GIS_TEST_DB_MARKER")));
    }

    private UUID databaseJob(int id,String script,String state) throws Exception {
        var request=new HashMap<String,Object>();
        request.put("datasourceIds",List.of(id));
        if (id==2) request.put("writeDatasourceIds",List.of(id));
        var staged=(Map<?,?>)call(ctx,"sandbox_stage_inputs",request);
        cleanReceipt(staged);
        UUID job=GisAccess.id(staged.get("jobId"));
        var args=Map.<String,Object>of("jobId",job.toString(),"script",script);
        var result=(Map<?,?>)call(ctx,"sandbox_execute",args);
        cleanReceipt(result);
        assertEquals(state,result.get("execution_state"),"job "+id+" "+result.get("error"));
        assertEquals(result,call(ctx,"sandbox_execute",args));
        cleanReceipt(call(ctx,"sandbox_job_status",Map.of("jobId",job.toString())));
        return job;
    }

    private void databaseScenario(GisArtifacts artifacts) throws Exception {
        String endpoint=System.getenv("GIS_TEST_DB_ENDPOINT");
        env.withProperty("GIS_DB_ENDPOINTS","postgres:5432="+endpoint)
                .withProperty("GIS_READ_ONLY_DATASOURCE_IDS","1");
        when(auth.loadPrincipal(1L)).thenReturn(new AuthPrincipal(1L,"test",List.of(),
                List.of("governance.gis.execute","governance.gis.datasource.write")));
        for (int id:List.of(1,2)) jdbc.update("""
            INSERT INTO ds_datasource VALUES(?,'demo','POSTGRESQL','postgres',5432,'spatial',?,?,1,1)
            """,id,id==1?"reader":"writer",crypto.encryptSm4(System.getenv("GIS_TEST_DB_SECRET")));
        var check=new JdbcTemplate(new DriverManagerDataSource("jdbc:postgresql://"+endpoint+"/spatial",
                "postgres",System.getenv("GIS_TEST_PASSWORD")));
        UUID probe=databaseJob(1,"""
            ogrinfo -ro -so "$(gis-ds-env 1 --format gdal)" sample.sites | grep 'Feature Count: 3'
            python - <<'PY'
            import subprocess, sqlalchemy, json
            url=subprocess.check_output(['gis-ds-env','1','--format','sqlalchemy'],text=True).strip()
            with sqlalchemy.create_engine(url).connect() as conn:
                assert conn.exec_driver_sql("SHOW transaction_read_only").scalar()=="on"
                assert conn.exec_driver_sql("SELECT PostGIS_Version()").scalar()
                count,srid,kind=conn.exec_driver_sql('SELECT count(*),min(ST_SRID(geom)),min(GeometryType(geom)) FROM sample.sites').one()
                assert (count,srid,kind)==(3,3857,'POINT')
                assert not conn.exec_driver_sql("SELECT has_schema_privilege('analysis','CREATE')").scalar()
            json.dump(dict(validationPassed=True,probe=dict(crsKnown=True,sourceEpsg=srid,featureCount=count)),open('results/report.json','w'))
            PY
            ""","succeeded");
        var published=(Map<?,?>)call(ctx,"sandbox_publish_outputs",Map.of("jobId",probe.toString(),"paths",List.of("report.json")));
        cleanReceipt(published);
        assertEquals(Map.of("featureCount",3L,"crsKnown",true,"sourceEpsg",3857L),published.get("probe"));
        databaseJob(1,"""
            python - <<'PY'
            import psycopg,subprocess
            with psycopg.connect(subprocess.check_output(['gis-ds-env','1','--format','psycopg'],text=True).strip()) as c:
                c.execute('CREATE TABLE analysis.forbidden(id int)')
            PY
            ""","failed");
        String connect="""
            python - <<'PY'
            import psycopg,subprocess,json,os
            dsn=subprocess.check_output(['gis-ds-env','2','--format','psycopg'],text=True).strip()
            with psycopg.connect(dsn) as c:
            """;
        UUID buffered=databaseJob(2,connect+"""
                c.execute('CREATE TABLE analysis.buffered AS SELECT id,ST_Buffer(geom,25)::geometry(Polygon,3857) geom FROM sample.sites')
                count,ok=c.execute("SELECT count(*),bool_and(ST_IsValid(geom) AND ST_SRID(geom)=3857 AND GeometryType(geom)='POLYGON') FROM analysis.buffered").fetchone()
                assert count==3 and ok
            json.dump(dict(validationPassed=True,target='analysis.buffered',featureCount=count,srid=3857,radius=25),open('results/report.json','w'))
            PY
            ""","succeeded");
        var result=call(ctx,"sandbox_publish_outputs",Map.of("jobId",buffered.toString(),"paths",List.of("report.json")));
        cleanReceipt(result);
        UUID artifact=UUID.fromString(json.valueToTree(result).at("/artifacts/0/artifactId").asText());
        var bytes=new ByteArrayOutputStream();
        artifacts.download(1L,conversation,artifact).getBody().writeTo(bytes);
        cleanReceipt(bytes.toString());
        assertEquals("analysis.buffered",json.readTree(bytes.toByteArray()).path("target").asText());
        assertEquals(3,check.queryForObject("""
            SELECT count(*) FROM analysis.buffered WHERE ST_IsValid(geom) AND ST_SRID(geom)=3857
            AND GeometryType(geom)='POLYGON' AND abs(ST_Area(geom)-1950.9)<1
            """,Integer.class));
        check.execute("CREATE TABLE analysis.receipts(id int); GRANT INSERT ON analysis.receipts TO writer");
        String insert=connect+"    c.execute('INSERT INTO analysis.receipts VALUES(1)')\n";
        databaseJob(2,insert+"    os._exit(9)\nPY","unknown");
        assertEquals(0,check.queryForObject("SELECT count(*) FROM analysis.receipts",Integer.class));
        UUID lost=databaseJob(2,insert+"os._exit(9)\nPY","unknown");
        jobs.reconcile(lost);
        assertEquals("unknown",jobs.status(ctx,lost).get("execution_state"));
        assertEquals(1,check.queryForObject("SELECT count(*) FROM analysis.receipts",Integer.class));
        assertNull(check.queryForObject("SELECT to_regclass('analysis.forbidden')",String.class));
        cleanReceipt(jdbc.queryForList("SELECT row_to_json(j)::text FROM ai_gis_job j",String.class));
        doAnswer(i->{
            cleanReceipt(Arrays.asList(i.getArguments()).subList(0,8));
            Consumer<DeerFlowSessionClient.GatewayEvent> sink=i.getArgument(9);
            sink.accept(new DeerFlowSessionClient.GatewayEvent("messages","[{\"type\":\"AIMessageChunk\",\"content\":\"已写入 analysis.buffered，另有任务待核实\"},{}]"));
            return null;
        }).when(gateway).streamRun(any(),any(),any(),any(),any(),any(),any(),any(),any(),any());
        ReflectionTestUtils.invokeMethod(conversations,"executeUpstreamRun",origin,1L,conversation,"omni-1","model",
                "空间缓冲",Map.of(),List.of(),List.of("sandbox_execute"));
        var history=json.valueToTree(conversations.getMessages(1L,conversation,null,100));
        cleanReceipt(history);
        assertEquals(2,history.at("/items/0/artifacts").size());
    }

    @Test
    @EnabledIfEnvironmentVariable(named="GIS_TEST_RUNNER",matches=".+")
    void realShapeToGpkg() throws Exception { runDelivery(Scenario.SHAPE); }

    @Test
    @EnabledIfEnvironmentVariable(named="GIS_TEST_QUEUE",matches="true")
    void realQueueAndFailure() throws Exception {
        runDelivery(Scenario.QUEUE);
    }

    private ToolRegistry.ToolCallContext anotherRun(long owner, String thread) {
        UUID conv=UUID.randomUUID(),run=UUID.randomUUID();
        jdbc.update("INSERT INTO ai_conversation(id,owner_id,thread_id,model) VALUES (?,?,?,'model')",conv,owner,thread);
        jdbc.update("INSERT INTO ai_run(id,conversation_id,client_message_id,request_digest) VALUES (?,?,'first','digest')",run,conv);
        return new ToolRegistry.ToolCallContext(run.toString(),owner,"user:"+owner,"conversation",conv.toString(),Set.of(),true);
    }

    private UUID shapeJob(ToolRegistry.ToolCallContext actor) throws Exception {
        var staged=(Map<?,?>)call(actor,"sandbox_stage_inputs",Map.of("folderPaths",List.of("shape"),"ttlSeconds",60));
        return GisAccess.id(staged.get("jobId"));
    }

    private CompletableFuture<Map<String,Object>> executeAsync(ToolRegistry.ToolCallContext actor,UUID job,String script) {
        return CompletableFuture.supplyAsync(()->{
            try { return jobs.execute(actor,Map.of("jobId",job,"script",script)); }
            catch (Exception e) { throw new CompletionException(e); }
        });
    }

    private void awaitState(UUID job,String state) throws Exception {
        for(int attempt=0; attempt<200;attempt++) {
            if (state.equals(jdbc.queryForObject("SELECT execution_state FROM ai_gis_job WHERE job_id=?",String.class,job))) return;
            Thread.sleep(100);
        }
        fail("Missing state "+state);
    }

    private void queueScenario() throws Exception {
        when(auth.loadPrincipal(2L)).thenReturn(new AuthPrincipal(2L,"second",List.of(),
                List.of("governance.gis.execute","governance.gis.files.all")));
        var sibling=anotherRun(1,"omni-sibling");
        var second=anotherRun(2,"omni-second");
        UUID first=shapeJob(ctx), competing=shapeJob(sibling), queued=shapeJob(second);
        String ok="""
                ogr2ogr -f GPKG results/sites.gpkg inputs/shape/sites.shp -t_srs EPSG:4490
                ogrinfo -ro -al results/sites.gpkg > intermediate/check.txt
                grep -F 'Feature Count: 2' intermediate/check.txt
                grep -F 'ID["EPSG",4490]' intermediate/check.txt
                grep -F 'POINT (116.4 39.9)' intermediate/check.txt
                echo '{"validationPassed":true,"epsg":4490,"featureCount":2}' > results/report.json
                """;
        String quota="true".equals(System.getenv("GIS_TEST_QUOTA")) ? """
                python - <<'PY'
                import errno,os,pathlib
                root=pathlib.Path('/tmp/gis_work')
                assert root.is_mount() and pathlib.Path(os.environ['TMPDIR']).is_relative_to(root)
                fs=os.statvfs(root)
                assert 27*1024**3 <= fs.f_blocks*fs.f_frsize <= 30*1024**3
                with open("intermediate/quota-check","xb") as f:
                    try:
                        os.posix_fallocate(f.fileno(),0,30*1024**3+1)
                    except OSError as exc:
                        assert exc.errno==errno.ENOSPC
                    else:
                        raise AssertionError("Disk limit not applied")
                os.unlink("intermediate/quota-check")
                PY
                """ : "";
        var running=executeAsync(ctx,first,"sleep 5\n"+quota+ok);
        awaitState(first,"running");
        var denied=assertThrows(BusinessException.class,()->jobs.execute(sibling,Map.of("jobId",competing,"script",ok)));
        assertEquals(409,denied.getCode());
        assertEquals("staged",jobs.status(sibling,competing).get("execution_state"));
        jdbc.update("UPDATE ai_gis_job SET download_expires_at=now()-interval '1 second' WHERE job_id=?",queued);
        var next=executeAsync(second,queued,ok);
        awaitState(queued,"queued");
        assertTrue(jdbc.queryForObject("SELECT download_expires_at<now() FROM ai_gis_job WHERE job_id=?",Boolean.class,queued));
        var done=running.get(75,TimeUnit.SECONDS);
        assertEquals("inline",done.get("delivery_state"));
        assertEquals("succeeded",done.get("execution_state"));
        var publish=Map.<String,Object>of("jobId",first.toString(),"paths",List.of("sites.gpkg","report.json"));
        assertEquals(call(ctx,"sandbox_publish_outputs",publish),call(ctx,"sandbox_publish_outputs",publish));
        assertEquals("succeeded",next.get(75,TimeUnit.SECONDS).get("execution_state"));
        assertTrue(jdbc.queryForObject("SELECT download_expires_at>now() FROM ai_gis_job WHERE job_id=?",Boolean.class,queued));
        assertEquals(2,jdbc.queryForObject("SELECT count(*) FROM ai_gis_publication",Integer.class));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM ai_gis_resume",Integer.class));
        doAnswer(i->{
            Consumer<DeerFlowSessionClient.GatewayEvent> sink=i.getArgument(9);
            sink.accept(new DeerFlowSessionClient.GatewayEvent("messages","[{\"type\":\"AIMessageChunk\",\"content\":\"完成\"},{}]"));
            return null;
        }).when(gateway).streamRun(any(),any(),any(),any(),any(),any(),any(),any(),any(),any());
        ReflectionTestUtils.invokeMethod(conversations,"executeUpstreamRun",origin,1L,conversation,"omni-1","model",
                "核对要素数",Map.of(),List.of(),List.of("sandbox_execute"));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM ai_message WHERE role='assistant' AND jsonb_array_length(artifacts)=2",Integer.class));
        assertEquals("delivered",jobs.status(ctx,first).get("delivery_state"));
        var failure=jobs.execute(sibling,Map.of("jobId",competing,"script","echo secret_fixture >&2; exit 17"));
        // A busy Runner can finish after the inline wait budget. Observe the
        // original job instead of treating a pending delivery as its final state.
        if (Set.of("queued","running").contains(failure.get("execution_state"))) {
            awaitState(competing,"failed");
            failure=jobs.status(sibling,competing);
        }
        assertEquals("failed",failure.get("execution_state"));
        assertEquals("GIS_EXECUTION_FAILED",failure.get("error"));
        assertFalse(failure.toString().contains("secret_fixture"));
        assertThrows(BusinessException.class,()->call(sibling,"sandbox_publish_outputs",
                Map.of("jobId",competing.toString(),"paths",List.of("report.json"))));
        assertTrue(GisArtifacts.forJob(jdbc,competing).isEmpty());
        assertEquals(2,jdbc.queryForObject("SELECT count(*) FROM ai_gis_publication",Integer.class));
    }

    @Test
    @EnabledIfEnvironmentVariable(named="GIS_TEST_QUEUE",matches="true")
    void realLostWait() throws Exception {
        runDelivery(Scenario.RESTART);
    }

    private void restartScenario() throws Exception {
        UUID job=shapeJob(ctx);
        Process waiting=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-cp",System.getProperty("surefire.test.class.path",System.getProperty("java.class.path")),
                GisWaitProcess.class.getName(),schema,user.toString(),origin.toString(),conversation.toString(),job.toString())
                .redirectErrorStream(true).redirectOutput(home.resolve("short-wait.log").toFile()).start();
        try {
            awaitState(job,"running");
            assertTrue(waiting.isAlive());
            assertEquals("waiting",jobs.status(ctx,job).get("delivery_state"));
        } finally {
            waiting.destroyForcibly();
            assertTrue(waiting.waitFor(10,TimeUnit.SECONDS));
        }
        var client=new GisRunnerClient(env);
        for(int i=0;i<120 && !"succeeded".equals(client.snapshot(job).state());i++) Thread.sleep(250);
        assertEquals("succeeded",client.snapshot(job).state());
        assertEquals("running",jobs.status(ctx,job).get("execution_state"));
        // Advance only the persisted deadlines. There is no Future in this process.
        jdbc.update("UPDATE ai_run SET updated_at=now()-interval '4 minutes' WHERE id=?",origin);
        jdbc.update("UPDATE ai_gis_job SET wait_until=now()-interval '2 minutes',last_heartbeat_at=now()-interval '2 minutes' WHERE job_id=?",job);
        doAnswer(i->{
            var resume=new ToolRegistry.ToolCallContext(i.getArgument(1),1L,"user:1","conversation",
                    conversation.toString(),Set.of("sandbox_job_status","sandbox_publish_outputs"),true);
            call(resume,"sandbox_publish_outputs",Map.of("jobId",job.toString(),"paths",List.of("report.json")));
            Consumer<DeerFlowSessionClient.GatewayEvent> sink=i.getArgument(9);
            sink.accept(new DeerFlowSessionClient.GatewayEvent("messages","[{\"type\":\"AIMessageChunk\",\"content\":\"恢复完成\"},{}]"));
            return null;
        }).when(gateway).streamRun(any(),any(),any(),any(),any(),any(),any(),
                eq(List.of("sandbox_job_status","sandbox_publish_outputs")),any(),any());
        delivery.reconcile();
        delivery.drain();
        awaitDelivery(job);
        delivery.reconcile();
        delivery.drain();
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM ai_run WHERE client_message_id LIKE 'gis-completed:%'",Integer.class));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM ai_message WHERE role='assistant' AND jsonb_array_length(artifacts)=1",Integer.class));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM ai_gis_publication",Integer.class));
    }

    private void awaitDelivery(UUID job) throws Exception {
        for (int i=0;i<100 && !"delivered".equals(jobs.status(ctx,job).get("delivery_state"));i++) Thread.sleep(100);
        assertEquals("delivered",jobs.status(ctx,job).get("delivery_state"));
    }

    private enum Scenario { SHAPE, POSTGIS, QUEUE, RESTART }

    private void runDelivery(Scenario scenario) throws Exception {
        Path root=Path.of(System.getenv("GIS_TEST_ROOT"));
        String token=System.getenv("GIS_TEST_TOKEN");
        String endpoint=System.getenv("GIS_TEST_MINIO");
        String secret=System.getenv("GIS_TEST_PASSWORD");
        String bucket="gis-"+user;
        env=new MockEnvironment().withProperty("GIS_ENABLED","true")
                .withProperty("OMNI_DEERFLOW_HOME",root.resolve("home").toString())
                .withProperty("OMNI_MINIO_EXTERNAL_ENDPOINT",endpoint)
                .withProperty("dc.minio.access-key","gischeck").withProperty("dc.minio.secret-key",secret)
                .withProperty("dc.minio.default-bucket",bucket)
                .withProperty("GIS_RUNNER_URL",System.getenv("GIS_TEST_RUNNER")).withProperty("GIS_RUNNER_TOKEN",token);
        var minio=MinioClient.builder().endpoint(endpoint).credentials("gischeck",secret).build();
        minio.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
        int index=1;
        try (var paths=Files.list(root.resolve("shape"))) {
            for (Path file:paths.toList()) {
                String key="extracted/"+UUID.randomUUID();
                minio.uploadObject(UploadObjectArgs.builder().bucket(bucket).object(key).filename(file.toString()).build());
                jdbc.update("INSERT INTO ds_file_resource VALUES(?,?,'/shape/',NULL,?,?,?,1)",
                        ++index,file.getFileName().toString(),bucket,key,Files.size(file));
            }
        }
        staging=new SandboxStagingService(jdbc,access,new GisStorage(minio,env),json,env,new GisDataSources(jdbc,env,crypto));
        // Single-replica tests include sandbox eviction and cold starts in the inline window.
        int waitSeconds = switch (scenario) {
            case POSTGIS -> 90;
            case QUEUE -> Boolean.parseBoolean(System.getenv("GIS_TEST_LOW_MEMORY")) ? 60 : 20;
            default -> 0;
        };
        jobs=new GisJobs(jdbc,tx,json,access,staging,new GisRunnerClient(env),waitSeconds);
        delivery=new GisDelivery(jdbc,tx,jobs,access,conversations);
        var artifacts=new GisArtifacts(jdbc,tx,minio,json,env,access);
        var feed=new GisJobFeed(jdbc,json,access);
        ReflectionTestUtils.setField(conversations,"gisFeed",feed);
        new SandboxStagingTools(registry,access,staging,jobs,Optional.of(artifacts));
        var callback=new GisCallbackController(jobs,staging,token);
        URI address=URI.create(System.getenv("GIS_TEST_CALLBACK"));
        var server=HttpServer.create(new InetSocketAddress(address.getHost(),address.getPort()),0);
        var preparations=new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/internal/gis/jobs/",http->{
            int code=200;
            try {
                String[] parts=http.getRequestURI().getPath().split("/");
                UUID job=UUID.fromString(parts[4]);
                String authHeader=http.getRequestHeaders().getFirst("Authorization");
                if (parts[5].equals("prepare")) {
                    callback.prepare(job,authHeader);
                    preparations.incrementAndGet();
                } else {
                    var event=json.readValue(http.getRequestBody(),GisEvent.class);
                    if (scenario!=Scenario.RESTART || !GisEvent.FINAL.contains(event.state()))
                        callback.event(job,authHeader,event);
                }
            } catch(Exception e) { code=409; }
            http.sendResponseHeaders(code,-1);
            http.close();
        });
        server.start();
        try {
            if (scenario == Scenario.RESTART) {
                restartScenario();
                assertEquals(1,preparations.get());
                return;
            }
            if (scenario == Scenario.QUEUE) {
                queueScenario();
                assertEquals(3,preparations.get());
                return;
            }
            if (scenario == Scenario.POSTGIS) {
                databaseScenario(artifacts);
                assertEquals(5,preparations.get());
                return;
            }
            var staged=(Map<?,?>)call(ctx,"sandbox_stage_inputs",Map.of("folderPaths",List.of("shape")));
            UUID job=GisAccess.id(staged.get("jobId"));
            var args=Map.<String,Object>of("jobId",job.toString(),"script","""
                ogr2ogr -f GPKG results/sites.gpkg inputs/shape/sites.shp -t_srs EPSG:3857
                ogrinfo -so results/sites.gpkg sites | grep -q 'Feature Count: 2'
                echo '{"validationPassed":true,"count":2,"epsg":3857,"probe":{"crsKnown":true,"sourceEpsg":4326,"featureCount":2,"other":"omit"}}' > results/report.json
                """);
            call(ctx,"sandbox_execute",args);
            call(ctx,"sandbox_execute",args);
            jdbc.update("UPDATE ai_run SET state='done'");
            for (int i=0;i<240 && !GisEvent.FINAL.contains(jobs.status(ctx,job).get("execution_state"));i++)
                Thread.sleep(500);
            assertEquals("succeeded",jobs.status(ctx,job).get("execution_state"),jobs.status(ctx,job).toString());
            assertEquals(1,preparations.get());
            // Simulate the model selecting the real registered tools during the offline resume.
            var error=new java.util.concurrent.atomic.AtomicReference<Throwable>();
            doAnswer(invocation->{
                try {
                    var resume=new ToolRegistry.ToolCallContext(invocation.getArgument(1),1L,"user:1","global",
                            conversation.toString(),Set.of("sandbox_job_status","sandbox_publish_outputs"),true);
                    call(resume,"sandbox_job_status",Map.of("jobId",job.toString()));
                    var publish=Map.<String,Object>of("jobId",job.toString(),"paths",List.of("sites.gpkg"));
                    jdbc.execute("ALTER TABLE ai_gis_artifact ADD CONSTRAINT interrupted CHECK(false)");
                    assertThrows(BusinessException.class,()->call(resume,"sandbox_publish_outputs",publish));
                    assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM ai_gis_artifact",Integer.class));
                    var before=objects(minio,bucket);
                    assertEquals(2,before.size());
                    jdbc.execute("ALTER TABLE ai_gis_artifact DROP CONSTRAINT interrupted");
                    Object result=call(resume,"sandbox_publish_outputs",publish);
                    assertFalse(((Map<?,?>)result).containsKey("probe"));
                    var report=(Map<?,?>)call(resume,"sandbox_publish_outputs",Map.of("jobId",job.toString(),"paths",List.of("report.json")));
                    assertEquals(Map.of("crsKnown",true,"sourceEpsg",4326L,"featureCount",2L),report.get("probe"));
                    assertEquals(result,call(resume,"sandbox_publish_outputs",publish));
                    assertEquals(before,objects(minio,bucket));
                    Consumer<DeerFlowSessionClient.GatewayEvent> sink=invocation.getArgument(9);
                    sink.accept(new DeerFlowSessionClient.GatewayEvent("messages","[{\"type\":\"AIMessageChunk\",\"content\":\"完成\"},{}]"));
                } catch(Throwable ex) { error.set(ex); }
                return null;
            }).when(gateway).streamRun(any(),any(),any(),any(),any(),any(),any(),any(),any(),any());
            delivery.drain();
            for(int i=0;i<200 && error.get()==null && !"delivered".equals(jobs.status(ctx,job).get("delivery_state"));i++)
                Thread.sleep(100);
            if (error.get()!=null) throw new AssertionError(error.get());
            assertEquals("delivered",jobs.status(ctx,job).get("delivery_state"));
            assertEquals(1,preparations.get());
            Path folder=GisOutputFiles.directory(root.resolve("home"),user.toString(),"omni-1",job);
            Files.move(folder,folder.resolveSibling(job+"-detached"));
            if ("true".equals(System.getenv("GIS_TEST_WAIT_RECYCLE"))) {
                Files.createFile(root.resolve("published"));
                for (int i=0;i<600 && !Files.exists(root.resolve("recycled"));i++) Thread.sleep(100);
                assertTrue(Files.exists(root.resolve("recycled")),"Runner was not recycled");
            }
            verifyRestoredObjects(minio,bucket,job,root);
            var history=json.valueToTree(conversations.getMessages(1L,conversation,null,100));
            assertEquals(1,history.get("items").size());
            assertEquals(2,history.at("/items/0/artifacts").size());
            assertEquals("delivered",history.at("/jobs/0/delivery_state").asText());
            assertTrue(history.get("jobCursor").asLong()>=5);
            assertEquals(2,jdbc.queryForObject("SELECT count(*) FROM ai_event WHERE kind='artifact'",Integer.class));
            assertEquals(2,jdbc.queryForObject("SELECT count(*) FROM ai_gis_publication",Integer.class));
            for (var file:history.at("/items/0/artifacts")) {
                UUID id=UUID.fromString(file.get("artifactId").asText());
                var bytes=new ByteArrayOutputStream();
                artifacts.download(1L,conversation,id).getBody().writeTo(bytes);
                assertEquals(file.get("sizeBytes").asLong(),bytes.size());
                Files.write(root.resolve(file.get("name").asText()),bytes.toByteArray());
                assertThrows(BusinessException.class,()->artifacts.download(1L,UUID.randomUUID(),id));
                when(auth.loadPrincipal(2L)).thenReturn(new AuthPrincipal(2L,"other",List.of("ADMIN"),List.of()));
                assertThrows(BusinessException.class,()->artifacts.download(2L,conversation,id));
            }
            jdbc.update("UPDATE ai_conversation SET deleted_at=now()");
            UUID id=UUID.fromString(history.at("/items/0/artifacts/0/artifactId").asText());
            assertThrows(BusinessException.class,()->artifacts.download(1L,conversation,id));
        } finally {
            server.stop(0);
            feed.stop();
        }
    }

    private Object call(ToolRegistry.ToolCallContext context,String name,Map<String,Object> args) throws Exception {
        assertEquals(List.of(),registry.validateArguments(registry.findDefinition(name).orElseThrow(),args));
        return registry.findHandler(name).orElseThrow().handle(context,args);
    }

    private void verifyRestoredObjects(MinioClient minio, String bucket, UUID job, Path root) throws Exception {
        String restored = bucket + "-restored";
        minio.makeBucket(MakeBucketArgs.builder().bucket(restored).build());
        var refs = jdbc.queryForList("SELECT object_key,sha256 FROM ai_gis_artifact WHERE job_id=? AND bucket=?",job,bucket);
        assertEquals(2,refs.size());
        for (var ref : refs) {
            String key = (String)ref.get("object_key");
            Path backup = root.resolve(UUID.randomUUID().toString());
            try (var input = minio.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build())) {
                Files.copy(input,backup);
            }
            minio.uploadObject(UploadObjectArgs.builder().bucket(restored).object(key).filename(backup.toString()).build());
            try (var input = minio.getObject(GetObjectArgs.builder().bucket(restored).object(key).build())) {
                // The isolated fixture contains one small GPKG and its validation report.
                var hash = MessageDigest.getInstance("SHA-256").digest(input.readAllBytes());
                assertEquals(ref.get("sha256"),HexFormat.of().formatHex(hash));
            }
        }
    }

    private Map<String,String> objects(MinioClient minio,String bucket) throws Exception {
        var result=new HashMap<String,String>();
        for (var object:minio.listObjects(ListObjectsArgs.builder().bucket(bucket).prefix("gis-results/").recursive(true).build()))
            result.put(object.get().objectName(),object.get().lastModified().toString());
        return result;
    }

    @Test void streamSnapshotCursorReplayAndRevocation() throws Exception {
        var feed=new GisJobFeed(jdbc,json,access);
        var controller=new AiV2Controller(null,conversations,gateway,null,null,registry,null,null,feed);
        var principal=mock(HandlerMethodArgumentResolver.class);
        when(principal.supportsParameter(any())).thenReturn(true);
        var actor=access.actor(1);
        when(principal.resolveArgument(any(),any(),any(),any())).thenReturn(actor);
        var mvc=MockMvcBuilders.standaloneSetup(controller).setCustomArgumentResolvers(principal).build();
        String url="/api/ai/v2/conversations/"+conversation+"/job-events";
        try {
            UUID first=stage();
            when(runner.submit(any())).thenReturn(new GisEvent(UUID.randomUUID(),first,1,"queued",null,null,null,null));
            jobs.execute(ctx,Map.of("jobId",first,"script","test"));
            var initial=mvc.perform(get(url)).andReturn();
            String snap=initial.getResponse().getContentAsString();
            assertTrue(snap.contains("event:gis.snapshot"));
            assertTrue(snap.contains(first.toString()));
            long cursor=jdbc.queryForObject("SELECT value FROM ai_gis_cursor",Long.class);
            jobs.event(first,success(first));
            UUID second=stage();
            when(runner.submit(any())).thenReturn(new GisEvent(UUID.randomUUID(),second,1,"queued",null,null,null,null));
            jobs.execute(ctx,Map.of("jobId",second,"script","test"));
            var replay=mvc.perform(get(url).header("Last-Event-ID",cursor)).andReturn();
            feed.flush();
            String events=replay.getResponse().getContentAsString();
            assertTrue(events.contains("id:"+(cursor+1)+"\nevent:gis.job.completed"));
            assertTrue(events.indexOf(first.toString())<events.indexOf(second.toString()));
            assertFalse(events.contains("event:gis.snapshot"));
            assertFalse(events.contains("outputs"));
            feed.flush();
            assertEquals(events,replay.getResponse().getContentAsString());
            assertThrows(BusinessException.class,()->feed.subscribe(1,conversation,Long.MAX_VALUE));
            jdbc.update("UPDATE ai_conversation SET deleted_at=now()");
            feed.flush();
            assertThrows(BusinessException.class,()->feed.subscribe(1,conversation,null));
            assertTrue(((Map<?,?>)ReflectionTestUtils.getField(feed,"listeners")).isEmpty());
        } finally { feed.stop(); }
    }

    @Test void recoveryReusesPublishedReferences() throws Exception {
        UUID job=stage();
        when(runner.submit(any())).thenReturn(success(job));
        new GisJobs(jdbc,tx,json,access,staging,runner,20).execute(ctx,Map.of("jobId",job,"script","test"));
        UUID artifact=UUID.randomUUID();
        jdbc.update("""
            INSERT INTO ai_gis_artifact(artifact_id,job_id,relative_path,object_key,size_bytes,mime_type,sha256,file_name)
            VALUES(?,?,'report.json','gis-results/test',1,'application/json',?,'report.json')
            """,artifact,job,"a".repeat(64));
        jdbc.update("INSERT INTO ai_gis_publication VALUES(?,?)",origin,artifact);
        jdbc.update("UPDATE ai_run SET state='failed'");
        for (int i=0;i<2;i++) { delivery.reconcile(); delivery.drain(); }
        assertEquals(artifact.toString(),jdbc.queryForObject("SELECT artifacts->0->>'artifactId' FROM ai_message",String.class));
        assertEquals("delivered",jobs.status(ctx,job).get("delivery_state"));
        verifyNoInteractions(gateway,publisher);
        verify(runner).submit(any());
    }

    @Test void signedMcpScopesRequireActiveGovernanceRunAndCurrentPermission() throws Exception {
        var properties=new AiProperties();
        properties.setEnabled(true);
        properties.setServiceSecret("fixture-only-test-mcp-governance-scope");
        var tokens=new com.datacollect.ai.AiServiceTokenManager(properties,json);
        var audit=new com.datacollect.ai.AiAuditLogger();
        var accessControl=new com.datacollect.governance.mcp.RunAccess(jdbc,auth);
        var guard=new com.datacollect.governance.mcp.ToolGuard(accessControl,properties,tokens,audit);
        var controller=new com.datacollect.governance.mcp.GovernanceMcpController(registry,guard,
            new com.datacollect.governance.mcp.ResultProjector(json),audit,null,json,null);
        var scopes=List.of("sandbox_stage_inputs","sandbox_execute","sandbox_job_status","sandbox_publish_outputs");
        java.util.function.Function<UUID,String> issue=id->tokens.issueToken(id.toString(),"user:1","global",conversation.toString(),scopes);
        java.util.function.Function<UUID,Integer> visible=id->json.valueToTree(controller.handleRpc(
            issue.apply(id),id.toString(),null,Map.of("method","tools/list","id",1)).getBody()).at("/result/tools").size();
        for (String name:List.of("data-governance","data-governance-private","other")) {
            jdbc.update("UPDATE ai_conversation SET agent=?",name);
            assertEquals(name.equals("other")?0:4,visible.apply(origin));
        }
        var stageCall=Map.<String,Object>of("method","tools/call","id",2,"params",Map.of("name","sandbox_stage_inputs",
                "arguments",Map.of("fileIds",List.of(1))));
        String oldToken=issue.apply(origin);
        assertTrue(json.valueToTree(controller.handleRpc(oldToken,origin.toString(),null,stageCall).getBody()).at("/result/isError").asBoolean());
        jdbc.update("UPDATE ai_conversation SET agent='data-governance'");
        UUID job=stage();
        when(runner.submit(any())).thenReturn(new GisEvent(UUID.randomUUID(),job,1,"queued",null,null,null,null));
        jobs.execute(ctx,Map.of("jobId",job,"script","test"));
        assertEquals(0,visible.apply(origin));
        assertTrue(json.valueToTree(controller.handleRpc(oldToken,origin.toString(),null,stageCall).getBody()).at("/result/isError").asBoolean());
        jdbc.update("UPDATE ai_run SET state='done'");
        UUID next=UUID.randomUUID();
        jdbc.update("INSERT INTO ai_run(id,conversation_id,client_message_id,request_digest) VALUES (?,?,'next','digest')",next,conversation);
        assertEquals(4,visible.apply(next));
        assertEquals(401,controller.handleRpc(oldToken,next.toString(),null,stageCall).getStatusCode().value());
        when(auth.loadPrincipal(1L)).thenReturn(new AuthPrincipal(1L,"test",List.of(),List.of()));
        assertEquals(0,visible.apply(next));
        when(auth.loadPrincipal(1L)).thenReturn(new AuthPrincipal(1L,"test",List.of("ADMIN"),List.of()));
        jdbc.update("UPDATE ai_run SET client_message_id=? WHERE id=?","gis-completed:"+job,next);
        assertEquals(2,visible.apply(next));
        verify(runner).submit(any());
        verifyNoInteractions(publisher);
    }
}
