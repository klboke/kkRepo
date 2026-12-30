package com.github.klboke.kkrepo.server.routing.raw;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.server.raw.RawGroupService;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.raw.RawProxyService;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRequestAttributes;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import com.github.klboke.kkrepo.staging.ContentView;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

class RawProtocolHandlerTest {
  private final RawHostedService hosted = mock(RawHostedService.class);
  private final RawProxyService proxy = mock(RawProxyService.class);
  private final RawGroupService group = mock(RawGroupService.class);
  private final RawProtocolHandler handler = new RawProtocolHandler(hosted, proxy, group,
      new RepositoryRouteSupport(new ForwardedHeaderPolicy(""), null));

  @Test
  void streamsTheCanonicalHostedPathAndHonorsValidators() throws Exception {
    var request = request(RepositoryType.HOSTED, HttpMethod.GET, "/a%20b");
    request.servletRequest().setAttribute(RepositoryRequestAttributes.NORMALIZED_REPOSITORY_PATH, "a b");
    byte[] bytes = {1, 2, 3};
    when(hosted.get(request.runtime(), "a b", false, ContentView.LIVE)).thenReturn(RepositoryResponse.ok(
        () -> new ByteArrayInputStream(bytes), bytes.length, "application/octet-stream", "\"v1\"", null));

    var response = handler.handle(request);
    var output = new ByteArrayOutputStream();
    assertInstanceOf(StreamingResponseBody.class, response.getBody()).writeTo(output);
    assertArrayEquals(bytes, output.toByteArray());
    assertEquals(3, response.getHeaders().getContentLength());

    ((MockHttpServletRequest) request.servletRequest()).addHeader("If-None-Match", "\"v1\"");
    assertEquals(304, handler.handle(request).getStatusCode().value());
    verifyNoInteractions(proxy, group);
  }

  @Test
  void proxyHeadPreservesLengthAndGroupRootWithSlashIsAValidDirectory() throws Exception {
    var head = request(RepositoryType.PROXY, HttpMethod.HEAD, "/file");
    when(proxy.get(head.runtime(), "file", true))
        .thenReturn(RepositoryResponse.noBody(200, 42, "text/plain", null, null));
    var response = handler.handle(head);
    assertNull(response.getBody());
    assertEquals(42, response.getHeaders().getContentLength());

    var root = request(RepositoryType.GROUP, HttpMethod.HEAD, "/");
    when(group.get(root.runtime(), "", true)).thenReturn(RepositoryResponse.noBody(200));
    assertEquals(200, handler.handle(root).getStatusCode().value());
    verifyNoInteractions(hosted);
  }

  /** A session request that lost its view must not read live content. */
  @Test
  void aSessionRequestReadsThroughItsViewOrFails() throws Exception {
    var request = request(RepositoryType.HOSTED, HttpMethod.GET, "/file");
    var servlet = request.servletRequest();
    servlet.setAttribute(RepositoryRequestAttributes.STAGING_SESSION_KEY, "7");
    servlet.setAttribute(RepositoryRequestAttributes.NORMALIZED_REPOSITORY_PATH, "file");
    assertThrows(IllegalStateException.class, () -> handler.handle(request));
    verifyNoInteractions(hosted);

    ContentView view = mock(ContentView.class);
    servlet.setAttribute(RepositoryRequestAttributes.CONTENT_VIEW, view);
    when(hosted.get(request.runtime(), "file", false, view)).thenReturn(RepositoryResponse.noBody(200));
    assertEquals(200, handler.handle(request).getStatusCode().value());
  }

  @Test
  void missingSlashAndUnsupportedPostNeverReachServices() throws Exception {
    for (var method : List.of(HttpMethod.GET, HttpMethod.HEAD)) {
      var response = handler.handle(request(RepositoryType.HOSTED, method, ""));
      assertEquals(400, response.getStatusCode().value());
    }
    assertThrows(RepositoryExceptions.MethodNotAllowed.class,
        () -> handler.handle(request(RepositoryType.HOSTED, HttpMethod.POST, "/file")));
    verifyNoInteractions(hosted, proxy, group);
  }

  @Test
  void writesUseTheCanonicalPathAndPreserveUploadIdentityAndStatuses() throws Exception {
    var put = request(RepositoryType.HOSTED, HttpMethod.PUT, "/a%20b");
    var servlet = (MockHttpServletRequest) put.servletRequest();
    servlet.setContent(new byte[] {42});
    servlet.setRemoteAddr("192.0.2.3");
    servlet.setAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE,
        new AuthenticatedSubject("local", "publisher", "local", null, null));
    servlet.setAttribute(RepositoryRequestAttributes.NORMALIZED_REPOSITORY_PATH, "a b");
    when(hosted.put(eq(put.runtime()), eq("a b"), any(InputStream.class),
        eq("application/zip"), eq("publisher"), eq("192.0.2.3"))).thenAnswer(invocation -> {
          assertEquals(42, invocation.getArgument(2, InputStream.class).read());
          return RepositoryResponse.created();
        });
    assertEquals(201, handler.handle(put).getStatusCode().value());

    var delete = request(RepositoryType.HOSTED, HttpMethod.DELETE, "/a%20b");
    delete.servletRequest().setAttribute(RepositoryRequestAttributes.NORMALIZED_REPOSITORY_PATH, "a b");
    when(hosted.delete(delete.runtime(), "a b")).thenReturn(RepositoryResponse.noBody(204));
    assertEquals(204, handler.handle(delete).getStatusCode().value());
    verifyNoInteractions(proxy, group);
  }

  private static RepositoryProtocolRequest request(RepositoryType type, HttpMethod method, String suffix) {
    var runtime = new RepositoryRuntime(1L, "raw", RepositoryFormat.RAW, type, "raw", true, 1L,
        "ALLOW", null, null, true, null, null, null, null, null, List.of());
    var servlet = new MockHttpServletRequest(method.name(), "/context/repository/raw" + suffix);
    servlet.setContextPath("/context");
    return new RepositoryProtocolRequest(runtime, "raw", suffix, method, servlet, "application/zip", null);
  }
}
