package com.github.klboke.kkrepo.server.routing.conan;

import static com.github.klboke.kkrepo.server.support.ProtocolRequests.body;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.content;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.http;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.repository;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.request;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.servlet;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.server.conan.ConanExceptions;
import com.github.klboke.kkrepo.server.conan.ConanService;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;

class ConanProtocolHandlerTest {
  private final RepositoryRuntime runtime = repository(RepositoryFormat.CONAN, RepositoryType.PROXY);
  private final ConanService service = mock(ConanService.class);
  private final ConanProtocolHandler handler = new ConanProtocolHandler(service, http());

  @Test
  void appliesRangesToAllThreeBinaryArchiveTypes() throws Exception {
    for (String extension : List.of("tgz", "txz", "tzst")) {
      String path = "v2/conans/demo/1.0/_/_/packages/id/files/conan_package." + extension;
      var get = request(runtime, HttpMethod.GET, path);
      servlet(get).addHeader(HttpHeaders.RANGE, "bytes=1-2");
      when(service.get(runtime, path, null, false, null))
          .thenReturn(content("abcd").withContentType("application/octet-stream"));

      var response = handler.handle(get);
      assertEquals(206, response.getStatusCode().value());
      assertEquals("bytes 1-2/4", response.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE));
      assertEquals("bc", body(response));
    }
  }

  @Test
  void returnsWholeExportAndRejectsUnsupportedMethodsBeforeDispatch() throws Exception {
    String path = "v2/conans/demo/1.0/_/_/files/conan_export.tgz";
    for (var method : List.of(HttpMethod.POST, HttpMethod.PATCH)) {
      assertThrows(RepositoryExceptions.MethodNotAllowed.class,
          () -> handler.handle(request(runtime, method, path)));
    }
    verifyNoInteractions(service);
    var get = request(runtime, HttpMethod.GET, path);
    servlet(get).addHeader(HttpHeaders.RANGE, "bytes=1-2");
    when(service.get(runtime, path, null, false, null))
        .thenReturn(content("export").withContentType("application/octet-stream"));
    var response = handler.handle(get);
    assertEquals(200, response.getStatusCode().value());
    assertEquals("export", body(response));
  }

  @Test
  void forwardsHeadToTheServiceWithoutSynthesizingAGet() {
    String path = "v2/conans/search";
    var head = request(runtime, HttpMethod.HEAD, path);
    servlet(head).setQueryString("q=a%2Bb");
    when(service.get(runtime, path, "q=a%2Bb", true, null))
        .thenThrow(new ConanExceptions.NotFound("Conan HEAD routes are not available"));
    assertThrows(ConanExceptions.NotFound.class, () -> handler.handle(head));
  }

  @Test
  void forwardsChecksumDeployAndDeleteStatus() throws Exception {
    var hosted = repository(RepositoryFormat.CONAN, RepositoryType.HOSTED);
    var subject = new AuthenticatedSubject("LOCAL", "alice", "realm", null, null);
    String path = "v2/conans/demo/1.0/_/_/revisions/r/files/file";
    var put = request(hosted, HttpMethod.PUT, path);
    var request = servlet(put);
    request.setContent(new byte[0]);
    request.addHeader("X-Checksum-Deploy", "true");
    request.addHeader("X-Checksum-Sha1", "a".repeat(40));
    request.setAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE, subject);
    request.setRemoteAddr("192.0.2.3");
    when(service.put(eq(hosted), eq(path), any(), eq(0L), eq(null), eq("a".repeat(40)),
        eq(true), eq(subject), eq("192.0.2.3"))).thenReturn(RepositoryResponse.noBody(201));
    assertEquals(201, handler.handle(put).getStatusCode().value());

    when(service.delete(hosted, path)).thenReturn(RepositoryResponse.noBody(204));
    assertEquals(204, handler.handle(request(hosted, HttpMethod.DELETE, path)).getStatusCode().value());
  }

  @Test
  void reportsAnUnavailableConanService() {
    var unavailable = new ConanProtocolHandler(null, http());
    assertThrows(IllegalStateException.class,
        () -> unavailable.handle(request(runtime, HttpMethod.HEAD, "v2/conans/demo/1.0/_/_/files/conan_export.tgz")));
  }
}
