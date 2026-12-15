package com.github.klboke.kkrepo.server.routing.helm;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.server.helm.HelmGroupService;
import com.github.klboke.kkrepo.server.helm.HelmHostedService;
import com.github.klboke.kkrepo.server.helm.HelmProxyService;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

class HelmProtocolHandlerTest {
  private final HelmHostedService hosted = mock(HelmHostedService.class);
  private final HelmProxyService proxy = mock(HelmProxyService.class);
  private final HelmGroupService group = mock(HelmGroupService.class);
  private final HelmProtocolHandler handler = new HelmProtocolHandler(hosted, proxy, group,
      new RepositoryRouteSupport(new ForwardedHeaderPolicy(""), null));

  @ParameterizedTest
  @EnumSource(RepositoryType.class)
  void indexReadsKeepTheBodyForGetAndReturnOnlyHeadersForHead(RepositoryType type) throws Exception {
    var repo = runtime(type);
    byte[] bytes = {1, 2, 3};
    var content = RepositoryResponse.ok(new ByteArrayInputStream(bytes), 3, "text/yaml", null, null);
    var meta = RepositoryResponse.noBody(200, 3, "text/yaml", null, null);
    switch (type) {
      case HOSTED -> {
        when(hosted.get(repo, "index.yaml", false)).thenReturn(content);
        when(hosted.get(repo, "index.yaml", true)).thenReturn(meta);
      }
      case PROXY -> {
        when(proxy.get(repo, "index.yaml", false)).thenReturn(content);
        when(proxy.get(repo, "index.yaml", true)).thenReturn(meta);
      }
      case GROUP -> {
        when(group.get(repo, "index.yaml", false)).thenReturn(content);
        when(group.get(repo, "index.yaml", true)).thenReturn(meta);
      }
    }
    var get = handler.handle(request(repo, HttpMethod.GET, "index.yaml"));
    var output = new ByteArrayOutputStream();
    assertInstanceOf(StreamingResponseBody.class, get.getBody()).writeTo(output);
    assertArrayEquals(bytes, output.toByteArray());
    var head = handler.handle(request(repo, HttpMethod.HEAD, "index.yaml"));
    assertEquals(3, head.getHeaders().getContentLength());
    assertNull(head.getBody());
  }

  @Test
  void hostedWritesPreserveContentAndClientAddress() throws Exception {
    var repo = runtime(RepositoryType.HOSTED);
    var put = request(repo, HttpMethod.PUT, "chart.tgz");
    var request = (MockHttpServletRequest) put.servletRequest();
    request.setContent(new byte[] {1, 2});
    request.setAttribute(ClientAddress.ATTRIBUTE, "192.0.2.3");
    when(hosted.put(eq(repo), eq("chart.tgz"), any(), eq("application/gzip"),
        eq("anonymous"), eq("192.0.2.3"))).thenAnswer(call -> {
          assertArrayEquals(new byte[] {1, 2}, call.<InputStream>getArgument(2).readAllBytes());
          return RepositoryResponse.created();
        });
    assertEquals(201, handler.handle(put).getStatusCode().value());
    when(hosted.delete(repo, "chart.tgz")).thenReturn(RepositoryResponse.noBody(204));
    assertEquals(204, handler.handle(request(repo, HttpMethod.DELETE, "chart.tgz")).getStatusCode().value());
    for (var method : List.of(HttpMethod.PATCH, HttpMethod.POST)) {
      assertThrows(RepositoryExceptions.MethodNotAllowed.class,
          () -> handler.handle(request(repo, method, "chart.tgz")));
    }
  }

  private static RepositoryProtocolRequest request(RepositoryRuntime repo, HttpMethod method, String path) {
    return new RepositoryProtocolRequest(repo, "repo", path, method,
        new MockHttpServletRequest(method.name(), "/repository/repo/" + path), "application/gzip", null);
  }

  private static RepositoryRuntime runtime(RepositoryType type) {
    return new RepositoryRuntime(1L, "repo", RepositoryFormat.HELM, type, "helm", true,
        1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());
  }
}
