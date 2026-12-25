package com.datacollect.ai.gateway;

import com.datacollect.ai.AiAuditLogger;
import com.datacollect.ai.AiProperties;
import com.datacollect.ai.AiServiceTokenManager;
import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class DeerFlowProjectClientTest {

    private HttpServer server;
    private AiProperties props;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicReference<String> lastMethod = new AtomicReference<>();
    private final AtomicReference<String> lastPath = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final AtomicReference<String> lastOwnerHeader = new AtomicReference<>();
    private final AtomicReference<String> lastInternalToken = new AtomicReference<>();
    private final AtomicReference<String> lastCsrfHeader = new AtomicReference<>();
    private final AtomicReference<String> lastCookieHeader = new AtomicReference<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/projects/config", ex -> respond(ex, 200,
                "{\"instructions_max_bytes\":8192,\"trash_retention_days\":30}"));
        server.createContext("/api/projects/p-conflict", ex -> respond(ex, 409,
                "{\"detail\":\"Project instructions were modified concurrently\"}"));
        server.createContext("/api/projects/p-1/documents", ex -> {
            record(ex);
            respond(ex, 200, "{\"document\":{\"id\":\"doc-1\",\"name\":\"spec.md\",\"size_bytes\":12,\"sha256\":\"abc\",\"created_at\":\"\",\"updated_at\":\"\"},\"deduplicated\":true}");
        });
        server.createContext("/api/projects/p-1/memory/f-1/lifecycle", ex -> {
            record(ex);
            respond(ex, 200, "{\"enabled\":true,\"facts\":[],\"max_facts\":30,\"successor_fact_id\":\"f-2\"}");
        });
        server.createContext("/api/projects", ex -> {
            record(ex);
            respond(ex, 201, "{\"id\":\"p-1\",\"name\":\"治理专项\",\"instructions\":\"\",\"presentation\":{},\"status\":\"active\",\"created_at\":\"\",\"updated_at\":\"\"}");
        });
        server.createContext("/api/trash/documents/doc-1/restore", ex -> {
            record(ex);
            respond(ex, 200, "{\"outcome\":\"restored\",\"document\":{\"id\":\"doc-1\",\"name\":\"spec.md\",\"size_bytes\":12,\"sha256\":\"abc\",\"created_at\":\"\",\"updated_at\":\"\"}}");
        });
        server.createContext("/api/threads", ex -> {
            record(ex);
            if (lastBody.get().contains("\"project_id\":\"p-archived\"")) {
                respond(ex, 404, "{\"detail\":\"Project not found\"}");
                return;
            }
            respond(ex, 200, "{\"thread_id\":\"omni-t-1\"}");
        });
        server.start();

        props = new AiProperties();
        props.setEnabled(true);
        props.setGatewayUrl("http://127.0.0.1:" + server.getAddress().getPort());
        props.setGatewayInternalToken("internal-secret");
        props.setGatewayOwnerUserId("fixed-deerflow-owner");
        props.setAssistantId("data-governance");
        props.setAllowedModel("omnifusion");
        props.setAllowedModels(List.of("omnifusion"));
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    private void record(com.sun.net.httpserver.HttpExchange ex) throws IOException {
        lastMethod.set(ex.getRequestMethod());
        lastPath.set(ex.getRequestURI().getPath());
        lastOwnerHeader.set(ex.getRequestHeaders().getFirst("X-DeerFlow-Owner-User-Id"));
        lastInternalToken.set(ex.getRequestHeaders().getFirst("X-DeerFlow-Internal-Token"));
        lastCsrfHeader.set(ex.getRequestHeaders().getFirst("X-CSRF-Token"));
        lastCookieHeader.set(ex.getRequestHeaders().getFirst("Cookie"));
        lastBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    }

    private void respond(com.sun.net.httpserver.HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    @Test
    void proxiesProjectCrudWithFixedOwnerHeader() {
        DeerFlowProjectClient client = new DeerFlowProjectClient(props, mapper);
        Map<String, Object> created = client.createProject(42L, Map.of("name", "治理专项", "instructions", ""));
        assertEquals("p-1", created.get("id"));
        assertEquals("POST", lastMethod.get());
        assertEquals("/api/projects", lastPath.get());
        assertEquals("fixed-deerflow-owner", lastOwnerHeader.get());
        assertEquals("internal-secret", lastInternalToken.get());
        assertNotNull(lastCsrfHeader.get());
        assertEquals("csrf_token=" + lastCsrfHeader.get(), lastCookieHeader.get());
    }

    @Test
    void preservesConflictStatusOnConcurrentInstructionEdit() {
        DeerFlowProjectClient client = new DeerFlowProjectClient(props, mapper);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> client.patchProject(42L, "p-conflict", Map.of("instructions", "new", "expected_instructions", "old")));
        assertEquals(409, ex.getCode());
        assertTrue(ex.getMessage().contains("concurrently"));
    }

    @Test
    void uploadsMultipartDocumentAndRestoresTrash() {
        DeerFlowProjectClient client = new DeerFlowProjectClient(props, mapper);
        Map<String, Object> up = client.uploadDocument(42L, "p-1", "spec.md", "text/markdown",
                "# hello".getBytes(StandardCharsets.UTF_8), null);
        assertEquals(Boolean.TRUE, up.get("deduplicated"));
        assertTrue(lastBody.get().contains("filename=\"spec.md\""));

        Map<String, Object> restored = client.restoreTrashDocument(42L, "doc-1", "p-1");
        assertEquals("restored", restored.get("outcome"));
        assertEquals("/api/trash/documents/doc-1/restore", lastPath.get());
    }

    @Test
    void rejectsPathTraversalInIdentifiers() {
        DeerFlowProjectClient client = new DeerFlowProjectClient(props, mapper);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> client.getProject(42L, "../other"));
        assertEquals(400, ex.getCode());
    }

    @Test
    void forwardsProjectIdAndInternalOwnerHeadersOnCreateAndMoveThread() {
        AiServiceTokenManager tokenManager = new AiServiceTokenManager(props, mapper);
        DeerFlowSessionClient sessionClient = new DeerFlowSessionClient(props, tokenManager, new AiAuditLogger(), mapper);

        String tid = sessionClient.createThread("omni-t-1", Map.of("owner_id", 42L), "p-1", 42L);
        assertEquals("omni-t-1", tid);
        assertTrue(lastBody.get().contains("\"project_id\":\"p-1\""));
        assertEquals("fixed-deerflow-owner", lastOwnerHeader.get());
        assertEquals("internal-secret", lastInternalToken.get());
        assertNotNull(lastCsrfHeader.get());
        assertEquals("csrf_token=" + lastCsrfHeader.get(), lastCookieHeader.get());

        sessionClient.setThreadProject("omni-t-1", null, 42L);
        assertEquals("POST", lastMethod.get());
        assertEquals("/api/threads/omni-t-1/move", lastPath.get());
        assertTrue(lastBody.get().contains("\"project_id\":null"));
        assertEquals("fixed-deerflow-owner", lastOwnerHeader.get());
        assertEquals("internal-secret", lastInternalToken.get());
        assertNotNull(lastCsrfHeader.get());
        assertEquals("csrf_token=" + lastCsrfHeader.get(), lastCookieHeader.get());

        BusinessException archivedEx = assertThrows(BusinessException.class,
                () -> sessionClient.createThread("omni-t-archived", Map.of("owner_id", 42L), "p-archived", 42L));
        assertEquals(404, archivedEx.getCode());
    }
}
