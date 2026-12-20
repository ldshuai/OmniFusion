package com.datacollect.etl;

import com.datacollect.common.CryptoService;
import com.datacollect.datasource.*;
import com.datacollect.datasource.DataSourceConfigDto.ConnInfo;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;

import static com.datacollect.etl.DagModels.*;
import static com.datacollect.etl.LocalExecutionTest.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "S1_PG_DB", matches = ".+")
class LocalSinkIntegrationTest {
    private final String name = "s1_" + UUID.randomUUID().toString().replace("-", "");
    private final ObjectMapper mapper = new ObjectMapper();
    private final CryptoService crypto = new CryptoService("0123456789abcdeffedcba9876543210");
    private final ConnInfo pg = new ConnInfo(1L,"pg","POSTGRESQL","127.0.0.1",Integer.parseInt(System.getenv().getOrDefault("S1_PG_PORT","15432")),System.getenv("S1_PG_DB"),
            System.getenv("S1_PG_USER"), System.getenv("S1_PG_PASSWORD"), Map.of());
    private final ConnInfo es = new ConnInfo(2L,"es","ES","127.0.0.1",19200,null,
            "elastic", System.getenv("S1_ES_PASSWORD"), Map.of());
    private final DataSourceService sources = new DataSourceService(null,crypto,
            List.of(new JdbcDataSourceAdapter(), new ElasticsearchAdapter(mapper)),mapper) {
        @Override public ConnInfo getConnInfo(Long id) { return id == 1 ? pg : es; }
    };
    private final DuckDbEtlEngine engine = new DuckDbEtlEngine(new DagValidator(new OperatorRegistry()), sources,
            null, crypto, mapper, System.getenv().getOrDefault("S1_PYTHON_URL","http://127.0.0.1:18000"), System.getenv("S1_TOKEN"));

    private DagNode sql(String query) {
        return node("sql_input", Map.of("datasourceId",1,"sql",query));
    }

    private DagNode target(String mode) {
        return node("table_output", Map.of("datasourceId",1,"tableName",name,"writeMode",mode,"batchSize",333,"upsertKeys","id"));
    }

    private RunResult run(DagNode... nodes) {
        return engine.execute(chain(nodes),false,1,null);
    }

    private void check(Statement st, String expected, String projection) throws SQLException {
        try (var rs = st.executeQuery("SELECT " + projection + " FROM " + name)) {
            assertTrue(rs.next());
            assertEquals(expected,rs.getString(1));
        }
    }

    @Test
    void committedCountsAndRollback() throws Exception {
        try (var db = sources.openJdbcConnection(pg); var st = db.createStatement()) {
            st.execute("CREATE TABLE " + name + " (id int primary key, label text NOT NULL, stamp date default current_date)");
            try {
                for (String text : List.of("旧","新")) {
                    var result = run(sql("SELECT id, '" + text + "' || id AS label FROM generate_series(1,10001) id"), target("UPSERT"));
                    assertTrue(result.success(),result.errorMessage());
                    assertEquals(10001,result.nodes().get(1).outRows());
                }
                var read = run(node("table_input", Map.of("datasourceId",1,"tableName",name)),
                        node("filter",Map.of("condition","id = 10001 AND stamp IS NOT NULL")));
                assertTrue(read.success(),read.errorMessage());
                assertEquals(10001,read.nodes().get(0).outRows());
                assertEquals("新10001",read.nodes().get(1).previewRows().get(0).get("label"));
                var bad = run(sql("SELECT CASE WHEN i=501 THEN 'bad' ELSE i::text END id, 'x' label FROM generate_series(1,501) i"),target("OVERWRITE"));
                assertFalse(bad.success());
                assertEquals(0,bad.nodes().get(1).outRows());
                check(st,"10001:10001:1:10001:新10001:10001",
                        "concat_ws(':',count(*),count(distinct id),min(id),max(id),max(label) filter(where id=10001),count(stamp))");
                assertFalse(run(sql("SELECT 1 id,'重复' label"),target("APPEND")).success());
                assertTrue(run(sql("SELECT 9 id,'替换' label"),target("OVERWRITE")).success());
                check(st,"替换","string_agg(label,',')");
                assertTrue(run(sql("SELECT 9 id,'x' label WHERE false"),target("OVERWRITE")).success());
                check(st,"0","count(*)");
            } finally { st.execute("DROP TABLE " + name); }
        }
    }

    @Test
    void postgisAndQuarantine() throws Exception {
        try (var db = sources.openJdbcConnection(pg); var st = db.createStatement()) {
            try {
                var result = run(sql("SELECT id, 120 lon, 30 lat, '{\"a\":1}' props FROM generate_series(1,10001) id"),
                        node("spatial_make_point", Map.of("lonField","lon","latField","lat","targetGeomField","geom")),
                        node("table_output", Map.of("datasourceId",1,"tableName",name,"geomColumns","geom","jsonbColumns","props")));
                assertTrue(result.success(),result.errorMessage());
                check(st,"10001:4326:POINT(120 30):1","concat_ws(':',count(*),min(st_srid(geom)),min(st_astext(geom)),min(props->>'a'))");
                st.execute("DROP TABLE " + name);
                var q = run(sql("SELECT id, NULL::text label FROM generate_series(1,5001) id"),
                        node("quality_gate",Map.of("scoreThreshold",95,"failAction","QUARANTINE","quarantineDatasourceId",1,"quarantineTable",name,
                                "inlineRulesJson","[{\"ruleType\":\"NOT_NULL\",\"columnName\":\"label\"}]")));
                assertTrue(q.success(),q.errorMessage());
                check(st,"5001:5001:1:5001","concat_ws(':',count(*),count(distinct id),min(id),max(id))");
            } finally { st.execute("DROP TABLE IF EXISTS " + name); }
        }
    }

    @Test
    void sandboxFailureStopsDownstream() throws Exception {
        try (var db = sources.openJdbcConnection(pg); var st = db.createStatement()) {
            st.execute("CREATE TABLE " + name + " (id int primary key)");
            try {
                var input = sql("SELECT id FROM generate_series(1,1001) id");
                for (var script : List.of(node("script_python",Map.of("code","raise ValueError('bad')")),
                        node("script_shell",Map.of("code","exit 7")),node("script_shell",Map.of("code","echo bad >&2")))) {
                    var res = run(input,script,target("APPEND"));
                    assertFalse(res.success());
                    assertEquals(2,res.nodes().size());
                    assertTrue(res.errorMessage().contains(script.params().get("code").equals("exit 7") ? "退出码 7" : "bad"),res.errorMessage());
                    check(st,"0","count(*)");
                }
                var empty = run(sql("SELECT 1 id WHERE false"),node("script_shell", Map.of("code","exit 7")),target("APPEND"));
                assertFalse(empty.success());
                assertTrue(empty.errorMessage().contains("退出码 7"));
                var ok = run(input,node("script_shell", Map.of("code","cat")),target("APPEND"));
                assertTrue(ok.success(),ok.errorMessage());
                assertTrue(ok.nodes().get(1).log().contains("本批输入 1 行"));
                check(st,"1001:1001","concat_ws(':',count(*),max(id))");
            } finally { st.execute("DROP TABLE " + name); }
        }
    }

    @Test
    void laterScriptBatchesCanAddColumnsAndReturnDecimals() {
        String code = """
                import json, sys
                rows = json.load(sys.stdin)
                print(json.dumps([{"v": 1}] if len(rows) == 1000 else [{"v": 2.75, "last_row": True}]))
                """;
        var result = run(sql("SELECT id FROM generate_series(1,1001) id"),
                node("script_python",Map.of("code",code)),
                node("filter",Map.of("condition","last_row")));
        assertTrue(result.success(),result.errorMessage());
        assertEquals(2,result.nodes().get(1).outRows());
        assertEquals(List.of(Map.of("v",2.75, "last_row",true)),result.nodes().get(2).previewRows());
    }

    private String esRequest(String method, String path, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:19200/" + name + path))
                .header("Authorization","Basic " + Base64.getEncoder().encodeToString(("elastic:" + es.plainPassword()).getBytes(StandardCharsets.UTF_8)))
                .header("Content-Type","application/json").method(method,HttpRequest.BodyPublishers.ofString(body)).build();
        var response = HttpClient.newHttpClient().send(request,HttpResponse.BodyHandlers.ofString());
        assertEquals(200,response.statusCode(),response.body());
        return response.body();
    }

    @Test
    void bulkCountsPartialSuccess() throws Exception {
        esRequest("PUT","","{\"mappings\":{\"properties\":{\"amount\":{\"type\":\"integer\"}}}}");
        try {
            var output = node("es_output",Map.of("datasourceId",2,"indexName",name,"docIdField","id","batchSize",5000));
            var ok = run(sql("SELECT id,id amount FROM generate_series(1,5001) id"),output);
            assertTrue(ok.success(),ok.errorMessage());
            assertEquals(5001,ok.nodes().get(1).outRows());
            esRequest("POST","/_refresh","");
            assertEquals(5001,mapper.readTree(esRequest("GET","/_count","")).path("count").asInt());
            assertEquals(5001,mapper.readTree(esRequest("GET","/_doc/5001","")).at("/_source/amount").asInt());
            var fail = run(sql("SELECT 1 id, '42' amount UNION ALL SELECT 2, 'bad'"),output);
            assertFalse(fail.success());
            assertTrue(fail.errorMessage().contains("失败 1 条"),fail.errorMessage());
            assertEquals(1,fail.nodes().get(1).outRows());
            assertEquals(42,mapper.readTree(esRequest("GET","/_doc/1","")).at("/_source/amount").asInt());
            assertEquals(2,mapper.readTree(esRequest("GET","/_doc/2","")).at("/_source/amount").asInt());
        } finally { esRequest("DELETE","",""); }
    }

    @Test
    void scriptsReplaceRowsAcrossBatchesAndCanFilterEverything() throws Exception {
        var input = sql("SELECT id, '杭州' AS city FROM generate_series(1,1001) id ORDER BY id");
        try (var db = sources.openJdbcConnection(pg); var st = db.createStatement()) {
            st.execute("CREATE TABLE " + name + " (id int PRIMARY KEY, city text)");
            try {
                for (String language : List.of("script_python", "script_shell")) {
                    String code = """
                            import sys, json
                            rows = json.load(sys.stdin)
                            print("处理批次", file=sys.stderr)
                            print(json.dumps([{"id": r["id"]+1, "city": r["city"]+"市"}
                                  for r in rows if r["id"] in (1, 1001)], ensure_ascii=False))
                            """;
                    if (language.equals("script_shell")) code = "python -c '" + code + "'";
                    var result = run(input,node(language,Map.of("code",code)),
                            node("script_sql",Map.of("sql","SELECT * FROM ${input}")),target("OVERWRITE"));
                    assertTrue(result.success(),result.errorMessage());
                    assertEquals(2,result.nodes().get(1).outRows());
                    assertTrue(result.nodes().get(1).log().contains("处理批次"));
                    check(st,"2杭州市,1002杭州市","string_agg(id || city, ',' ORDER BY id)");
                    String emptyCode = language.equals("script_shell") ? "echo '[]'" : "print('[]')";
                    var empty = run(input,node(language, Map.of("code",emptyCode)),target("OVERWRITE"));
                    assertTrue(empty.success(),empty.errorMessage());
                    assertEquals(0,empty.nodes().get(1).outRows());
                    check(st,"0","count(*)");
                }
            } finally { st.execute("DROP TABLE " + name); }
        }
    }

    @Test
    void malformedOutputNeverWritesEvenAfterValidFirstBatch() throws Exception {
        try (var db = sources.openJdbcConnection(pg); var st = db.createStatement()) {
            st.execute("CREATE TABLE " + name + " (id int PRIMARY KEY)");
            try {
                st.execute("INSERT INTO " + name + " VALUES (99)");
                var source = sql("SELECT id FROM generate_series(1,1001) id");
                for (var script : List.of(
                        node("script_shell",Map.of("code","echo 'shell step ok'")),
                        node("script_python",Map.of("code","print('hello from python sandbox')")),
                        node("script_shell",Map.of("code","echo '[1]'")),
                        node("script_shell",Map.of("code","echo '[] logs'")),
                        node("script_python",Map.of("code","print('{}')")),
                        node("script_python",Map.of("code","import sys,json; r=json.load(sys.stdin); print(json.dumps(r) if len(r)==1000 else 'bad')")))) {
                    var result = run(source,script,target("OVERWRITE"));
                    assertFalse(result.success());
                    assertTrue(result.errorMessage().contains("JSON 对象数组"),result.errorMessage());
                    assertEquals(2,result.nodes().size());
                    check(st,"99","sum(id)");
                }
            } finally { st.execute("DROP TABLE " + name); }
        }
    }
}
