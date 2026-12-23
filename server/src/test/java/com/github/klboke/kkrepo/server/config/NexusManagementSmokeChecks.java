package com.github.klboke.kkrepo.server.config;

import static com.github.klboke.kkrepo.server.config.BrowseDirectoryDeletionSmokeChecks.request;
import static org.junit.jupiter.api.Assertions.*;

import com.github.klboke.kkrepo.server.repositories.RepositoryService;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.runtime.proxy.ProxyNegativeCache;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher;
import java.time.Duration;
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
    cache.rememberNotFound(runtime, "missing");
    assertTrue(cache.isNotFoundCached(runtime, "missing"));
    cache.invalidate(runtime, "missing");
    assertFalse(cache.isNotFoundCached(runtime, "missing"));
    assertEquals(400, request(writer, "DELETE", BLOB + "iac-files", null, true).statusCode());
    assertEquals(204, request(writer, "DELETE", REPOS + "iac-proxy", null, true).statusCode());
    assertEquals(404, request(reader, "GET", REPOS + "raw/proxy/iac-proxy", null, true).statusCode());
    assertEquals(204, request(reader, "DELETE", BLOB + "iac-files", null, true).statusCode());
  }
}
