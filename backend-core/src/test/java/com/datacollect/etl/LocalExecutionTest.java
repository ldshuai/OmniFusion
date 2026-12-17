package com.datacollect.etl;

import com.datacollect.common.CryptoService;
import com.datacollect.datasource.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static com.datacollect.etl.DagModels.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LocalExecutionTest {
    final FileResourceService files = mock(FileResourceService.class);
    final DataSourceService sources = mock(DataSourceService.class);
    final ObjectMapper mapper = new ObjectMapper();

    DuckDbEtlEngine engine(String url, String token) {
        return new DuckDbEtlEngine(new DagValidator(new OperatorRegistry()), sources, files,
                new CryptoService("0123456789abcdeffedcba9876543210"), mapper, url, token);
    }

    static DagNode node(String key, Map<String, Object> params) {
        return new DagNode(key, key, key, new Position(0, 0), params);
    }

    static DagDefinition chain(DagNode... nodes) {
        List<DagEdge> edges = new ArrayList<>();
        for (int i = 1; i < nodes.length; i++)
            edges.add(new DagEdge("e" + i, nodes[i-1].id(), nodes[i].id(), "out", "in"));
        return new DagDefinition("1.0", List.of(nodes), edges, "LOCAL");
    }

    void file(String name, String body) throws Exception {
        var rec = Map.<String,Object>of("name", name);
        when(files.getById(1L)).thenReturn(rec);
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        when(files.openStream(rec)).thenAnswer(call -> new ByteArrayInputStream(data));
    }

    @Test
    void csvTransformBeyondLimit() throws Exception {
        var csv = new StringBuilder("id,label\n");
        for (int i = 1; i <= 100001; i++) csv.append(i).append(",abc\n");
        file("test.csv", csv.toString());
        var dag = chain(node("csv_input", Map.of("fileId", 1)),
                node("sec_md5", Map.of("field", "label")),
                node("num_radix_encode", Map.of("field","id","radix","16","targetField","hex_id")),
                node("filter", Map.of("condition", "id = '100001'")));
        var engine = engine("", "");
        assertEquals(500, engine.execute(dag, true, 1, null).nodes().get(0).outRows());
        var result = engine.execute(dag, false, 1, null);
        assertTrue(result.success(), result.errorMessage());
        for (var n : result.nodes().subList(0,3)) assertEquals(100001, n.outRows());
        assertEquals(List.of(Map.of("id","100001","label","900150983cd24fb0d6963f7d28e17f72","hex_id","186A1")),
                result.nodes().get(3).previewRows());
    }

    @Test
    void geoJsonBeyondLimit() throws Exception {
        String feature = "{\"geometry\":{\"type\":\"Point\",\"coordinates\":[120,30]}}";
        file("test.geojson", "{\"features\":[" + (feature + ",").repeat(50000) + feature + "]}");
        var result = engine("", "").execute(chain(node("spatial_file_input", Map.of("fileId",1)),
                node("spatial_validate_fix", Map.of("geomField","geom_wkb","validFlagField","valid")),
                node("filter", Map.of("condition","fid='feat:50001' AND valid"))), false, 1, null);
        assertTrue(result.success(), result.errorMessage());
        assertEquals(50001, result.nodes().get(1).outRows());
        assertEquals(1, result.nodes().get(2).outRows());
    }

    @Test
    void httpErrorsStopBeforeOutput() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = "{\"data\":{\"rows\":[]}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(exchange.getRequestURI().getPath().equals("/404") ? 404 : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            var engine = engine("", "");
            for (String reason : List.of("404","missing")) {
                var result = engine.execute(chain(node("api_input", Map.of("url", url + "/" + reason, "dataPath", reason)),
                        node("table_output", Map.of("datasourceId",1,"tableName","unused"))), false, 2, null);
                assertFalse(result.success());
                assertTrue(result.errorMessage().contains(reason), result.errorMessage());
                assertEquals(1, result.nodes().size());
            }
            verifyNoInteractions(sources);
            var empty = engine.execute(chain(node("api_input", Map.of("url",url,"dataPath","data.rows"))), false, 2, null);
            assertTrue(empty.success());
            assertEquals(0, empty.nodes().get(0).outRows());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void explicitSamplingAndPreviewNeverWrite() throws Exception {
        file("sample.csv", "id\n" + "1\n".repeat(1001));
        var source = node("csv_input", Map.of("fileId", 1));
        var sample = node("clean_sample", Map.of("sampleSize", 7));
        var engine = engine("", "");
        var sampled = engine.execute(chain(source, sample), false, 2, null);
        assertTrue(sampled.success(), sampled.errorMessage());
        assertEquals(7, sampled.nodes().get(1).outRows());
        assertEquals(2, sampled.nodes().get(1).previewRows().size());
        var preview = engine.execute(chain(source, node("table_output",
                Map.of("datasourceId",1,"tableName","unused","writeMode","OVERWRITE"))), true, 3, null);
        assertTrue(preview.success(), preview.errorMessage());
        assertEquals(0, preview.nodes().get(1).outRows());
        assertEquals(3, preview.nodes().get(1).previewRows().size());
        verifyNoInteractions(sources);
    }

    @Test
    void unsupportedSettingsAreRejectedBeforeWriting() throws Exception {
        file("sample.csv", "id\n1\n");
        var source = node("csv_input", Map.of("fileId", 1));
        var engine = engine("", "");
        for (String field : List.of("aliasName","recreateIndex","refreshIntervalAfter","indexSettingsJson")) {
            var result = engine.execute(chain(source, node("es_output",
                    Map.of("datasourceId",1,"indexName","unused",field,"true"))), false, 1, null);
            assertFalse(result.success());
            assertEquals("es_output",result.nodes().get(0).nodeId());
        }
        var missing = engine.execute(chain(source, node("table_output",
                Map.of("datasourceId",1,"tableName","unused","writeMode","UPSERT"))), false, 1, null);
        assertFalse(missing.success());
        assertTrue(missing.errorMessage().contains("upsertKeys"));
        verifyNoInteractions(sources);
    }

    @Test
    void httpMethodAndNestedArrayReachDownstream() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String json = "{\"data\":{\"rows\":[{\"verb\":\"" + exchange.getRequestMethod() + "\"}]}}";
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            for (String method : List.of("GET", "POST")) {
                var dag = chain(node("api_input", Map.of("url",url,"method",method,"dataPath","data.rows")),
                        node("script_sql",Map.of("sql","SELECT verb FROM ${input}")));
                var result = engine("", "").execute(dag, false, 2, null);
                assertTrue(result.success(), result.errorMessage());
                assertEquals(List.of(Map.of("verb",method)), result.nodes().get(1).previewRows());
            }
            var invalid = chain(node("api_input",Map.of("url",url,"method","PATCH")));
            assertFalse(new DagValidator(new OperatorRegistry()).validate(invalid).valid());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void oldOperatorIsUnavailableAndCannotPassThrough() throws Exception {
        var registry = new OperatorRegistry();
        assertTrue(registry.find("script_java").isEmpty());
        assertTrue(registry.find("script_sql").isPresent());
        var legacy = chain(node("csv_input", Map.of("fileId",1)),
                node("script_java",Map.of("code","original")),node("table_output",Map.of("datasourceId",1,"tableName","unused")));
        var problem = new DagValidator(registry).validate(legacy).nodeErrors().get(0);
        assertEquals("script_java",problem.nodeId());
        assertTrue(problem.message().contains("未知算子"));
        var result = engine("", "").execute(legacy,false,1,null);
        assertFalse(result.success());
        assertEquals("original",legacy.nodes().get(1).params().get("code"));
        verifyNoInteractions(files,sources);
    }

    @Test
    void registeredFileReadsFullStreamAndReportsBrokenReferences() throws Exception {
        var hub = mock(com.datacollect.service.DataServiceHubService.class);
        var validator = new DagValidator(new OperatorRegistry());
        validator.setResources(hub);
        var engine = new DuckDbEtlEngine(validator,sources,files,null,mapper,"","");
        when(hub.getResource(1L)).thenReturn(Map.of("resource_type","DATA_FILE","file_id",1L,"file_name","items.tsv"));
        when(hub.getResource(2L)).thenReturn(Map.of("resource_type","DB_TABLE","table_name","missing"));
        when(hub.getResource(3L)).thenReturn(Map.of("resource_type","FILE","file_id",1L,"file_name","items.pdf"));
        when(hub.getResource(4L)).thenThrow(new com.datacollect.common.BusinessException("数据资源不存在"));
        when(hub.getResource(5L)).thenReturn(Map.of("resource_type","UNKNOWN"));
        file("items.tsv","id\tlabel\n" + "1\t一\n".repeat(5000) + "5001\t末行\n");
        var registered = chain(node("resource_input",Map.of("resourceId","1")),
                node("filter",Map.of("condition","id='5001'")));
        var result = engine.execute(registered,false,1,null);
        assertTrue(result.success(),result.errorMessage());
        assertEquals(5001,result.nodes().get(0).outRows());
        assertEquals("末行",result.nodes().get(1).previewRows().get(0).get("label"));
        assertEquals("resource_input",result.nodes().get(0).operatorKey());
        assertEquals(500,engine.execute(registered,true,1,null).nodes().get(0).outRows());
        for (Object id : List.of(2,3,4,5,"invalid")) {
            var dag = chain(node("resource_input",Map.of("resourceId",id)));
            assertFalse(validator.validate(dag).valid());
            var failure = engine.execute(dag,false,1,null);
            assertFalse(failure.success());
            assertEquals("resource_input",failure.nodes().get(0).nodeId());
        }
    }
}
