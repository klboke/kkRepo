package com.github.klboke.kkrepo.server.replication;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import com.github.klboke.kkrepo.storage.file.config.FileStorageProperties;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class ReplicationControllerTest {
  private final FileStorageProperties files = new FileStorageProperties();
  private final ObjectMapper json = new ObjectMapper();
  private final SecurityManagementService security = mock(SecurityManagementService.class);
  private final PermissionSubject subject = new PermissionSubject("Local", "user", Set.of(), null);
  private final ConcurrentLinkedQueue<String> requests = new ConcurrentLinkedQueue<>();
  private HttpServer server;
  private volatile int status = 200;

  private MockHttpServletRequest authenticated() {
    var request = new MockHttpServletRequest();
    request.setAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE,
        new AuthenticatedSubject("Local", "user", "local", null, subject));
    return request;
  }

  private ReplicationController startWorker() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/settings", exchange -> {
      try (exchange) {
        if (!"Bearer local-only".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
          exchange.sendResponseHeaders(401, -1);
          return;
        }
        requests.add(exchange.getRequestMethod() + " "
            + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        byte[] response = json.writeValueAsBytes(Map.of("running", "POST".equals(exchange.getRequestMethod())));
        exchange.sendResponseHeaders(status, response.length);
        exchange.getResponseBody().write(response);
      }
    });
    server.start();
    files.setRegionalPort(server.getAddress().getPort());
    files.setRegionalToken("local-only");
    return new ReplicationController(files, "postgresql", json, security);
  }

  @AfterEach
  void stopWorker() {
    if (server != null) server.stop(0);
  }

  @Test
  void unconfiguredNodeDoesNotAcceptChanges() {
    var api = new ReplicationController(files, "mysql", json, security);
    assertEquals("/admin/#admin/system/blob-sync", api.page().getHeaders().getLocation().toString());
    assertEquals(403, api.settings(new MockHttpServletRequest()).getStatusCode().value());
    assertEquals(Map.of("readOnly", false, "database", "MYSQL", "configured", false, "editable", false),
        api.settings(authenticated()).getBody());
    assertEquals(409, api.update(Map.of("interval", 30)).getStatusCode().value());
    assertEquals(409, api.sync().getStatusCode().value());
  }

  @Test
  void exposesOnlyWorkerStateAndForwardsPartialUpdates() throws Exception {
    var api = startWorker();
    when(security.decide(subject, "nexus:settings:update"))
        .thenReturn(AccessDecision.deny("reader"), AccessDecision.allow());
    var response = api.settings(authenticated());
    assertEquals("no-store", response.getHeaders().getCacheControl());
    assertEquals(Map.of("readOnly", false, "database", "POSTGRESQL", "configured", true,
        "editable", false, "worker", Map.of("running", false)), response.getBody());
    assertEquals(true, ((Map<?, ?>) api.settings(authenticated()).getBody()).get("editable"));
    assertEquals(400, api.update(Map.of()).getStatusCode().value());
    assertEquals(400, api.update(Map.of("token", "new")).getStatusCode().value());
    assertEquals(Map.of("running", false), api.update(Map.of("batchSize", 100)).getBody());
    assertEquals(Map.of("running", true), api.sync().getBody());
    assertArrayEquals(new String[]{"GET ", "GET ", "PUT {\"batchSize\":100}", "POST "}, requests.toArray());
  }

  @Test
  void interruptedSyncPreservesTheInterruptFlag() throws Exception {
    var api = startWorker();
    Thread.currentThread().interrupt();
    try {
      assertEquals(503, api.sync().getStatusCode().value());
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void preservesValidationAndConflictButHidesWorkerFailures() throws Exception {
    var api = startWorker();
    when(security.decide(subject, "nexus:settings:update")).thenReturn(AccessDecision.allow());
    status = 400;
    assertEquals(400, api.update(Map.of("interval", -1)).getStatusCode().value());
    status = 409;
    assertEquals(409, api.sync().getStatusCode().value());
    status = 500;
    assertEquals(503, api.sync().getStatusCode().value());
    assertFalse(((Map<?, ?>) api.settings(authenticated()).getBody()).containsKey("worker"));
    server.stop(0);
    server = null;
    assertEquals(503, api.sync().getStatusCode().value());
  }
}
