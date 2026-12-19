package com.github.klboke.kkrepo.server.replication;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class ReplicationControllerTest {
  private final SecurityManagementService security = mock(SecurityManagementService.class);
  private final MockHttpServletRequest request = new MockHttpServletRequest();
  private final ObjectMapper json = new ObjectMapper();

  @Test
  void interruptedOrUnreachableWorkerRejectsUpdates() throws Exception {
    var worker = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    worker.start();
    var controller = new ReplicationController(true,
        "http://127.0.0.1:" + worker.getAddress().getPort() + "/fetch", "private",
        "mysql", json, security);
    try {
      Thread.currentThread().interrupt();
      assertEquals(503, controller.update(Map.of("interval", 60)).getStatusCode().value());
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
      worker.stop(0);
    }
    assertEquals(503, controller.update(Map.of("interval", 60)).getStatusCode().value());
  }

  @Test
  void writerHasNoWorkerAndDoesNotExposeSecrets() {
    var controller = new ReplicationController(false, "http://localhost/fetch", "private",
        "mysql", json, security);
    assertEquals(403, controller.settings(request).getStatusCode().value());
    request.setAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE, mock(AuthenticatedSubject.class));
    assertEquals(Map.of("readOnly", false, "database", "MYSQL", "configured", false,
        "editable", false), controller.settings(request).getBody());
    assertEquals(409, controller.update(Map.of("interval", 60)).getStatusCode().value());
    assertEquals("index.html", controller.page().getBody().getFilename());
    assertEquals("no-store", controller.page().getHeaders().getCacheControl());
    verifyNoInteractions(security);
  }

  @Test
  void readerForwardsOnlySupportedSettingsAndKeepsLocalStatusIfWorkerFails() throws Exception {
    var subject = mock(PermissionSubject.class);
    request.setAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE,
        new AuthenticatedSubject("test", "reader", "local", null, subject));
    when(security.decide(subject, "nexus:settings:update"))
        .thenReturn(AccessDecision.deny("read only"), AccessDecision.allow());
    var status = new AtomicInteger(200);
    var worker = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    worker.createContext("/settings", exchange -> {
      try (exchange) {
        if (!"Bearer private".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
          exchange.sendResponseHeaders(401, -1);
          return;
        }
        byte[] response = "PUT".equals(exchange.getRequestMethod())
            ? exchange.getRequestBody().readAllBytes() : json.writeValueAsBytes(Map.of("interval", 0));
        exchange.sendResponseHeaders(status.get(), response.length);
        exchange.getResponseBody().write(response);
      }
    });
    worker.start();
    try {
      var controller = new ReplicationController(true,
          "http://127.0.0.1:" + worker.getAddress().getPort() + "/fetch", "private",
          "postgresql", json, security);
      var info = (Map<?, ?>) controller.settings(request).getBody();
      assertEquals(Map.of("interval", 0), info.get("worker"));
      assertEquals(false, info.get("editable"));
      assertEquals(true, ((Map<?, ?>) controller.settings(request).getBody()).get("editable"));
      assertEquals(400, controller.update(Map.of()).getStatusCode().value());
      assertEquals(400, controller.update(Map.of("token", "new")).getStatusCode().value());
      assertEquals(Map.of("transport", "sftp"),
          controller.update(Map.of("transport", "sftp")).getBody());
      for (int code : new int[]{400, 409, 500}) {
        status.set(code);
        var response = controller.update(Map.of("interval", 10));
        assertEquals(code == 500 ? 503 : code, response.getStatusCode().value());
        assertNull(response.getBody());
      }
      var offline = (Map<?, ?>) controller.settings(request).getBody();
      assertEquals("POSTGRESQL", offline.get("database"));
      assertFalse(offline.containsKey("worker"));
    } finally {
      worker.stop(0);
    }
  }
}
