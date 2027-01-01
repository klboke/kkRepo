package com.github.klboke.kkrepo.server.support;

import static com.github.klboke.kkrepo.server.support.ProtocolRequests.body;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.content;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.request;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.servlet;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.server.routing.LegacyRepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.runtime.PackageRepository;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;

public final class PackageRouteAssertions {
  private PackageRouteAssertions() {}

  public static void verifyRanges(
      LegacyRepositoryProtocolHandler handler,
      PackageRepository service,
      RepositoryRuntime runtime,
      String path,
      String metadata) throws Exception {
    var get = request(runtime, HttpMethod.GET, path);
    servlet(get).addHeader(HttpHeaders.RANGE, "bytes=1-2");
    when(service.get(runtime, path, false)).thenReturn(content("abcd").withContentType("application/octet-stream"));
    var result = handler.handle(get);
    assertEquals(206, result.getStatusCode().value());
    assertEquals("bytes 1-2/4", result.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE));
    assertEquals("bc", body(result));

    var index = request(runtime, HttpMethod.GET, metadata);
    servlet(index).addHeader(HttpHeaders.RANGE, "bytes=1-2");
    when(service.get(runtime, metadata, false)).thenReturn(content("index"));
    var complete = handler.handle(index);
    assertEquals(200, complete.getStatusCode().value());
    assertEquals("index", body(complete));
  }
}
