package com.github.klboke.kkrepo.server.routing.pypi;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.protocol.pypi.PypiExceptions;
import com.github.klboke.kkrepo.server.pypi.PypiGroupService;
import com.github.klboke.kkrepo.server.pypi.PypiHostedService;
import com.github.klboke.kkrepo.server.pypi.PypiProxyService;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryPathPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.mock.web.MockHttpServletRequest;

class PypiRepositoryControllerTest {
  private final RepositoryRuntimeRegistry registry = mock(RepositoryRuntimeRegistry.class);
  private final PypiHostedService hosted = mock(PypiHostedService.class);
  private final PypiProxyService proxy = mock(PypiProxyService.class);
  private final PypiGroupService group = mock(PypiGroupService.class);
  private final RepositoryPathPolicy policy = mock(RepositoryPathPolicy.class);
  private final PypiRepositoryController controller = new PypiRepositoryController(
      registry, hosted, proxy, group, policy, new RepositoryRouteSupport(new ForwardedHeaderPolicy(""), null));

  @ParameterizedTest
  @EnumSource(RepositoryType.class)
  void simplePagesUseProjectedRuntimeAndValidatorsButIgnoreByteRanges(RepositoryType type) throws Exception {
    var source = runtime(RepositoryFormat.PYPI, type);
    var projected = mock(RepositoryRuntime.class);
    when(projected.type()).thenReturn(type);
    when(registry.resolve("repo")).thenReturn(Optional.of(source));
    var root = new MockHttpServletRequest("GET", "/repository/repo/simple/");
    root.addHeader("Range", "bytes=1-2");
    var project = new MockHttpServletRequest("HEAD", "/repository/repo/simple/Foo_Bar/");
    project.addHeader("If-None-Match", "\"v2\"");
    when(policy.prepareCanonical(source, "simple/", root)).thenReturn(projected);
    when(policy.prepareCanonical(source, "simple/foo-bar/", project)).thenReturn(projected);
    byte[] html = {65, 66, 67};
    var body = RepositoryResponse.ok(new ByteArrayInputStream(html), html.length, "text/html", "v1", null);
    var metadata = RepositoryResponse.noBody(200, 9, "text/html", "v2", null);
    switch (type) {
      case HOSTED -> {
        when(hosted.getRootIndex(projected, false)).thenReturn(body);
        when(hosted.getIndex(projected, "Foo_Bar", true)).thenReturn(metadata);
      }
      case PROXY -> {
        when(proxy.getRootIndex(projected, false)).thenReturn(body);
        when(proxy.getIndex(projected, "Foo_Bar", true)).thenReturn(metadata);
      }
      case GROUP -> {
        when(group.getRootIndex(projected, false)).thenReturn(body);
        when(group.getIndex(projected, "Foo_Bar", true)).thenReturn(metadata);
      }
    }
    var get = controller.getRootIndex("repo", root);
    assertEquals(200, get.getStatusCode().value());
    var bytes = new ByteArrayOutputStream();
    get.getBody().writeTo(bytes);
    assertArrayEquals(html, bytes.toByteArray());
    var head = controller.headIndex("repo", "Foo_Bar", project);
    assertEquals(304, head.getStatusCode().value());
    assertEquals("\"v2\"", head.getHeaders().getETag());
    assertEquals(-1, head.getHeaders().getContentLength());
    assertNull(head.getBody());
  }

  @Test
  void rootHeadAndProjectGetRetainIndexHeaders() {
    var local = runtime(RepositoryFormat.PYPI, RepositoryType.HOSTED);
    when(registry.resolve("repo")).thenReturn(Optional.of(local));
    var head = new MockHttpServletRequest("HEAD", "/repository/repo/simple/");
    var get = new MockHttpServletRequest("GET", "/repository/repo/simple/demo/");
    when(policy.prepareCanonical(local, "simple/", head)).thenReturn(local);
    when(policy.prepareCanonical(local, "simple/demo/", get)).thenReturn(local);
    when(hosted.getRootIndex(local, true)).thenReturn(RepositoryResponse.noBody(200, 17, "text/html", null, null));
    when(hosted.getIndex(local, "demo", false)).thenReturn(RepositoryResponse.ok(
        new ByteArrayInputStream(new byte[0]), 0, "text/html", null, null).withHeader("Vary", "Accept"));
    assertEquals(17, controller.headRootIndex("repo", head).getHeaders().getContentLength());
    assertEquals("Accept", controller.getIndex("repo", "demo", get).getHeaders().getFirst("Vary"));
  }

  @Test
  void missingAndNonPypiRepositoriesReturnNotFoundBeforeProjection() {
    var request = new MockHttpServletRequest();
    when(registry.resolve("repo")).thenReturn(Optional.of(runtime(RepositoryFormat.RAW, RepositoryType.HOSTED)));
    for (String repository : List.of("missing", "repo")) {
      assertThrows(PypiExceptions.PypiNotFoundException.class, () -> controller.getRootIndex(repository, request));
    }
    verifyNoInteractions(policy, hosted, proxy, group);
  }

  private static RepositoryRuntime runtime(RepositoryFormat format, RepositoryType type) {
    return new RepositoryRuntime(1L, "repo", format, type, "repo", true,
        1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());
  }
}
