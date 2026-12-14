package com.github.klboke.kkrepo.server.routing.conda;

import static com.github.klboke.kkrepo.server.support.ProtocolRequests.body;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.content;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.http;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.repository;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.request;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.servlet;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.server.conda.CondaService;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;

class CondaProtocolHandlerTest {
  private final RepositoryRuntime runtime = repository(RepositoryFormat.CONDA, RepositoryType.PROXY);
  private final CondaService service = mock(CondaService.class);
  private final CondaProtocolHandler handler = new CondaProtocolHandler(service, http());

  @Test
  void appliesByteRangesToBothPackageFormats() throws Exception {
    for (String path : List.of("main/linux-64/demo-1-0.conda", "main/noarch/demo-1-0.tar.bz2")) {
      var get = request(runtime, HttpMethod.GET, path);
      servlet(get).addHeader(HttpHeaders.RANGE, "bytes=1-2");
      when(service.get(runtime, path, false)).thenReturn(content("abcd").withContentType("application/octet-stream"));

      var response = handler.handle(get);
      assertEquals(206, response.getStatusCode().value());
      assertEquals("bytes 1-2/4", response.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE));
      assertEquals("bc", body(response));
    }
  }

  @Test
  void returnsWholeMetadataAndRejectsUnsupportedMethodsBeforeDispatch() throws Exception {
    String path = "main/noarch/repodata.json";
    for (var method : List.of(HttpMethod.POST, HttpMethod.PATCH)) {
      assertThrows(RepositoryExceptions.MethodNotAllowed.class,
          () -> handler.handle(request(runtime, method, path)));
    }
    verifyNoInteractions(service);
    var get = request(runtime, HttpMethod.GET, path);
    servlet(get).addHeader(HttpHeaders.RANGE, "bytes=1-2");
    when(service.get(runtime, path, false)).thenReturn(content("{\"packages\":{}}"));
    var response = handler.handle(get);
    assertEquals(200, response.getStatusCode().value());
    assertEquals("{\"packages\":{}}", body(response));
  }

  @Test
  void reportsAnUnavailableCondaService() {
    var unavailable = new CondaProtocolHandler(null, http());
    assertThrows(IllegalStateException.class,
        () -> unavailable.handle(request(runtime, HttpMethod.HEAD, "main/noarch/repodata.json")));
  }
}
