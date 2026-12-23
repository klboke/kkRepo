package com.github.klboke.kkrepo.server.config;

import static com.github.klboke.kkrepo.server.config.BrowseDirectoryDeletionSmokeChecks.request;
import static org.junit.jupiter.api.Assertions.*;

import com.github.klboke.kkrepo.server.repositories.RepositoryService;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.runtime.proxy.ProxyNegativeCache;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.context.ConfigurableApplicationContext;

/** Exercise the real security filters, DB-backed settings and read-after-write on the other replica. */
final class NexusManagementSmokeChecks {
  private static final String API = "/service/rest/v1/";
  private static final String REPOS = API + "repositories/";
  private static final String BLOB = API + "blobstores/";

  static void exercise(ConfigurableApplicationContext writer, ConfigurableApplicationContext reader) throws Exception {
    var ready = request(writer, "GET", API + "status/writable", null, false);
    assertEquals(200, ready.statusCode());
    assertTrue(ready.headers().firstValue("Server").orElseThrow().contains("KKREPO"));
    assertEquals(401, request(writer, "GET", API + "repositories", null, false).statusCode());
    assertEquals(401, request(reader, "GET", BLOB + "file/smoke-file", null, false).statusCode());
    assertEquals(200, request(reader, "GET", "/service/rest/beta/status/check/cluster", null, true).statusCode());
    assertEquals(204, request(writer, "POST", BLOB + "file", """
        {"name":"iac-files","path":"iac-files","softQuota":{"type":"spaceUsedQuota","limit":5000000000}}
        """, true).statusCode());
    assertTrue(request(reader, "GET", BLOB + "file/iac-files", null, true).body().contains("5000000000"));
    assertEquals(201, request(reader, "POST", REPOS + "raw/proxy", """
        {"name":"iac-proxy","online":true,
         "storage":{"blobStoreName":"iac-files","strictContentTypeValidation":true},
         "negativeCache":{"enabled":true,"timeToLive":17},
         "proxy":{"remoteUrl":"https://example.org/","contentMaxAge":5,"metadataMaxAge":30},
         "httpClient":{"blocked":true,"autoBlock":true,"connection":{"timeout":60,"useTrustStore":false},
                       "authentication":{"type":"username","username":"reader","password":"not-in-responses"}}}
        """, true).statusCode());
    var details = request(writer, "GET", REPOS + "raw/proxy/iac-proxy", null, true);
    assertEquals(200, details.statusCode());
    assertFalse(details.body().contains("not-in-responses"));
    assertTrue(details.body().contains("reader"));
    assertEquals(404, request(writer, "GET", REPOS + "raw/hosted/iac-proxy", null, true).statusCode());
    long id = writer.getBean(RepositoryService.class).get("iac-proxy").id();
    var runtime = writer.getBean(RepositoryRuntimeRegistry.class).resolveFreshById(id).orElseThrow();
    assertEquals(17, runtime.negativeCacheMinutes());
    var upstream = HttpRemoteFetcher.Request.get("https://example.org/index");
    assertEquals(Duration.ofSeconds(60), upstream.withRepository(runtime).timeout());
    assertEquals(Duration.ofSeconds(60), upstream.withRepositoryAllowingUnsignedRedirects(runtime, false).timeout());
    assertEquals(400, request(reader, "POST", REPOS + "raw/hosted", """
        {"name":"iac-invalid","online":true,"cleanup":{"policyNames":["missing"]},
         "storage":{"blobStoreName":"iac-files","strictContentTypeValidation":true,"writePolicy":"ALLOW"}}
        """, true).statusCode());
    assertEquals(404, request(writer, "GET", REPOS + "iac-invalid", null, true).statusCode());
    var cache = writer.getBean(ProxyNegativeCache.class);
    cache.rememberNotFound(runtime, "missing", cache.captureToken(runtime));
    assertTrue(cache.isNotFoundCached(runtime, "missing"));
    cache.invalidate(runtime, "missing");
    assertFalse(cache.isNotFoundCached(runtime, "missing"));
    assertEquals(400, request(writer, "DELETE", BLOB + "iac-files", null, true).statusCode());
    assertEquals(204, request(writer, "DELETE", REPOS + "iac-proxy", null, true).statusCode());
    assertEquals(404, request(reader, "GET", REPOS + "raw/proxy/iac-proxy", null, true).statusCode());
    assertEquals(204, request(reader, "DELETE", BLOB + "iac-files", null, true).statusCode());
    invalidateAcrossReplicas(writer, reader);
  }

  private static void invalidateAcrossReplicas(ConfigurableApplicationContext writer,
      ConfigurableApplicationContext reader) throws Exception {
    var replaced = new AtomicBoolean();
    var hits = new AtomicInteger();
    // Invalidate on the fetching replica between upstream request and response.
    var invalidateDuringFetch = new FutureTask<>(() ->
        request(writer, "POST", REPOS + "iac-refresh/invalidate-cache", null, true).statusCode());
    var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    upstream.createContext("/", exchange -> {
      hits.incrementAndGet();
      try (exchange) {
        if (exchange.getRequestURI().getPath().endsWith("late.txt") && !invalidateDuringFetch.isDone()) {
          invalidateDuringFetch.run();
          exchange.sendResponseHeaders(404, -1);
          return;
        }
        if (!replaced.get() && exchange.getRequestURI().getPath().endsWith("missing.txt")) {
          exchange.sendResponseHeaders(404, -1);
          return;
        }
        byte[] bytes = (replaced.get() ? "after" : "before").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
      }
    });
    upstream.start();
    try {
      var created = request(writer, "POST", REPOS + "raw/proxy", """
          {"name":"iac-refresh","online":true,
           "storage":{"blobStoreName":"smoke-file","strictContentTypeValidation":true},
           "negativeCache":{"enabled":true,"timeToLive":1440},
           "proxy":{"remoteUrl":"http://127.0.0.1:%d/","contentMaxAge":-1,"metadataMaxAge":-1},
           "httpClient":{"blocked":false,"autoBlock":false}}
          """.formatted(upstream.getAddress().getPort()), true);
      assertEquals(201, created.statusCode(), created.body());
      var group = request(writer, "POST", REPOS + "raw/group", """
          {"name":"iac-all","online":true,
           "storage":{"blobStoreName":"smoke-file","strictContentTypeValidation":true},
           "group":{"memberNames":["iac-refresh"]}}
          """, true);
      assertEquals(201, group.statusCode(), group.body());
      String file = "/repository/iac-all/file.txt";
      String missing = "/repository/iac-all/missing.txt";
      assertEquals("before", request(reader, "GET", file, null, true).body());
      assertEquals(404, request(reader, "GET", missing, null, true).statusCode());
      replaced.set(true);
      assertEquals("before", request(reader, "GET", file, null, true).body());
      assertEquals(404, request(reader, "GET", missing, null, true).statusCode());
      assertEquals(2, hits.get());
      assertEquals(204, request(writer, "POST", REPOS + "iac-all/invalidate-cache", null, true).statusCode());
      // The reader's token cache has a bounded TTL. Neither content TTL nor 404 TTL may win.
      long deadline = System.nanoTime() + Duration.ofSeconds(12).toNanos();
      while (!"after".equals(request(reader, "GET", file, null, true).body()) && System.nanoTime() < deadline) {
        Thread.sleep(200);
      }
      assertEquals("after", request(reader, "GET", file, null, true).body());
      assertEquals("after", request(reader, "GET", missing, null, true).body());
      assertEquals("after", request(reader, "GET", "/repository/iac-refresh/file.txt", null, true).body());
      assertEquals(4, hits.get(), "newly verified content should stay cached");

      String late = "/repository/iac-refresh/late.txt";
      assertEquals(404, request(writer, "GET", late, null, true).statusCode());
      assertEquals(204, invalidateDuringFetch.get(5, TimeUnit.SECONDS));
      assertEquals("after", request(writer, "GET", late, null, true).body());
      assertEquals(6, hits.get(), "the late 404 must not suppress the next fetch");
    } finally {
      upstream.stop(0);
    }
  }
}
