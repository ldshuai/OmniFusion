package com.datacollect.ai.sandbox;

import com.datacollect.ai.AiProperties;
import com.datacollect.auth.AuthPrincipal;
import com.datacollect.auth.AuthService;
import com.datacollect.governance.mcp.ToolRegistry.ToolCallContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionTemplate;

import static org.mockito.Mockito.*;

/** Disposable JVM owning only the short wait. No request is retried by the parent. */
public class GisWaitProcess {
    public static void main(String[] args) throws Exception {
        var source=new DriverManagerDataSource(System.getenv("GIS_TEST_JDBC_URL"),"postgres",System.getenv("GIS_TEST_PASSWORD"));
        source.setSchema(args[0]);
        var db=new JdbcTemplate(source);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        var ai=new AiProperties();
        ai.setEnabled(true);
        ai.setAssistantId("data-governance");
        ai.setGatewayOwnerUserId(args[1]);
        var env=new MockEnvironment().withProperty("GIS_ENABLED","true")
                .withProperty("GIS_RUNNER_URL",System.getenv("GIS_TEST_RUNNER"))
                .withProperty("GIS_RUNNER_TOKEN",System.getenv("GIS_TEST_TOKEN"));
        var auth=mock(AuthService.class);
        when(auth.loadPrincipal(1L)).thenReturn(new AuthPrincipal(1L,"fixture",List.of("ADMIN"),List.of()));
        var access=new GisAccess(auth,env,ai);
        var json=new ObjectMapper();
        var stage=new SandboxStagingService(db,access,null,json,env,null);
        var jobs=new GisJobs(db,tx,json,access,stage,new GisRunnerClient(env),20);
        var ctx=new ToolCallContext(args[2],1L,"user:1","conversation",args[3],Set.of(),true);
        jobs.execute(ctx,Map.of("jobId",args[4],"script","""
                sleep 3
                echo '{"validationPassed":true}' > results/report.json
                """));
        throw new AssertionError("Test did not interrupt the waiting process");
    }
}
