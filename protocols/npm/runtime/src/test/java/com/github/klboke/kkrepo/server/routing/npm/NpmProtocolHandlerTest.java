package com.github.klboke.kkrepo.server.routing.npm;

import static com.github.klboke.kkrepo.server.support.ProtocolRequests.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.http.HttpMethod.*;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.protocol.npm.NpmPackageId;
import com.github.klboke.kkrepo.server.npm.NpmExceptions;
import com.github.klboke.kkrepo.server.npm.NpmGroupService;
import com.github.klboke.kkrepo.server.npm.NpmHostedService;
import com.github.klboke.kkrepo.server.npm.NpmPackumentVariant;
import com.github.klboke.kkrepo.server.npm.NpmProxyService;
import com.github.klboke.kkrepo.server.npm.NpmSearchService;
import com.github.klboke.kkrepo.server.security.NpmTokenOperations;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRequestAttributes;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

class NpmProtocolHandlerTest {
  private final NpmHostedService hosted = mock(NpmHostedService.class);
  private final NpmProxyService proxy = mock(NpmProxyService.class);
  private final NpmGroupService group = mock(NpmGroupService.class);
  private final NpmSearchService search = mock(NpmSearchService.class);
  private final NpmTokenOperations tokens = mock(NpmTokenOperations.class);
  private final NpmProtocolHandler handler = new NpmProtocolHandler(
      hosted, proxy, group, search, tokens, new ObjectMapper(), http());
  private final RepositoryRuntime local = repository(RepositoryFormat.NPM, RepositoryType.HOSTED);

  @Test
  void usesCanonicalPathAndNegotiatesInstallMetadataForEachRepositoryType() throws Exception {
    var hostedGet = request(local, GET, "alias");
    servlet(hostedGet).setAttribute(RepositoryRequestAttributes.NORMALIZED_REPOSITORY_PATH, "demo");
    servlet(hostedGet).addHeader(HttpHeaders.ACCEPT, "application/vnd.npm.install-v1+json");
    when(hosted.get(eq(local), argThat(p -> NpmPackageId.parse("demo").equals(p.packageId())),
        eq(BASE_URL), eq(false), eq(NpmPackumentVariant.INSTALL_V1))).thenReturn(content("local"));
    assertEquals("local", body(handler.handle(hostedGet)));

    var remote = repository(RepositoryFormat.NPM, RepositoryType.PROXY);
    var combined = repository(RepositoryFormat.NPM, RepositoryType.GROUP);
    when(proxy.get(eq(remote), any(), eq(BASE_URL), eq(false), eq(NpmPackumentVariant.FULL)))
        .thenReturn(content("remote"));
    when(group.get(eq(combined), any(), eq(BASE_URL), eq(false), eq(NpmPackumentVariant.FULL)))
        .thenReturn(content("combined"));
    assertEquals("remote", body(handler.handle(request(remote, GET, "demo"))));
    assertEquals("combined", body(handler.handle(request(combined, GET, "demo"))));
  }

  @Test
  void servesRepositoryRootAndHeadPingWithoutAServiceCall() throws Exception {
    var root = request(local, GET, "");
    servlet(root).setRequestURI("/repository/repo");
    assertTrue(body(handler.handle(root)).contains("repo"));
    var ping = handler.handle(request(local, HEAD, "-/ping"));
    assertNull(ping.getBody());
    assertEquals(2, ping.getHeaders().getContentLength());
    assertEquals("{}", body(handler.handle(request(local, GET, "-/ping"))));
    verifyNoInteractions(hosted, proxy, group, search, tokens);
  }

  @Test
  void deleteKeepsPackageAndTarballRevisions() throws Exception {
    var id = NpmPackageId.parse("demo");
    when(hosted.deletePackage(local, id, "42")).thenReturn(content("package"));
    when(hosted.deleteTarball(local, id, "demo-1.0.0.tgz", "43")).thenReturn(content("tarball"));
    assertEquals("package", body(handler.handle(request(local, DELETE, "demo/-rev/42"))));
    assertEquals("tarball", body(handler.handle(request(local, DELETE, "demo/-/demo-1.0.0.tgz/-rev/43"))));
  }

  @Test
  void auditAndAdvisoryPostsKeepTheirDistinctResponseShapes() throws Exception {
    String prefix = "-/npm/v1/security/";
    assertEquals(Map.of(), handler.handle(request(local, POST, prefix + "advisories/bulk")).getBody());
    var expected = handler.handle(request(local, POST, prefix + "audits")).getBody();
    assertEquals(List.of(), ((Map<?, ?>) expected).get("actions"));
    assertEquals(expected, handler.handle(request(local, POST, prefix + "audits/quick")).getBody());
  }

  @Test
  void rejectsBadPathsAndUnsupportedMethods() {
    var outside = request(local, GET, "");
    servlet(outside).setRequestURI("/outside");
    assertThrows(NpmExceptions.NpmNotFoundException.class, () -> handler.handle(outside));
    assertThrows(NpmExceptions.NpmNotFoundException.class,
        () -> handler.handle(request(local, GET, "-/package/demo/dist-tags/latest")));
    for (var method : List.of(PUT, DELETE, POST)) {
      assertThrows(NpmExceptions.MethodNotAllowed.class, () -> handler.handle(request(local, method, "-/ping")));
    }
    assertThrows(RepositoryExceptions.MethodNotAllowed.class, () -> handler.handle(request(local, PATCH, "demo")));
  }

  @Test
  void retainsCauseWhenJsonSerializationFails() throws Exception {
    var json = mock(ObjectMapper.class);
    var cause = new JsonProcessingException("could not serialize") {};
    when(json.writeValueAsBytes(any())).thenThrow(cause);
    var failing = new NpmProtocolHandler(hosted, proxy, group, search, tokens, json, http());
    var failure = assertThrows(IllegalStateException.class, () -> failing.handle(request(local, GET, "-/ping")));
    assertSame(cause, failure.getCause());
  }
}
