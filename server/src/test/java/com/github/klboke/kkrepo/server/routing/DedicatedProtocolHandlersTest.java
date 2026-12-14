package com.github.klboke.kkrepo.server.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.server.huggingface.HuggingFaceService;
import com.github.klboke.kkrepo.server.nuget.NugetService;
import com.github.klboke.kkrepo.server.routing.builtin.BuiltinRepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.huggingface.HuggingFaceProtocolHandler;
import com.github.klboke.kkrepo.server.routing.nuget.NugetProtocolHandler;
import com.github.klboke.kkrepo.server.routing.rubygems.RubygemsProtocolHandler;
import com.github.klboke.kkrepo.server.rubygems.RubygemsService;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import com.github.klboke.kkrepo.server.security.RepositorySecurityFilter;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockPart;

class DedicatedProtocolHandlersTest {
  private final RepositoryRouteSupport http = new RepositoryRouteSupport(new ForwardedHeaderPolicy(""), null);
  private final NugetService nuget = mock(NugetService.class);
  private final RubygemsService ruby = mock(RubygemsService.class);
  private final HuggingFaceService huggingFace = mock(HuggingFaceService.class);
  private final Map<RepositoryFormat, RepositoryProtocolHandler> handlers = Map.of(
      RepositoryFormat.NUGET, new NugetProtocolHandler(nuget, http),
      RepositoryFormat.RUBYGEMS, new RubygemsProtocolHandler(ruby, http),
      RepositoryFormat.HUGGINGFACE, new HuggingFaceProtocolHandler(huggingFace, http));

  @Test
  void eachRouteHasExactlyOneOwnerAcrossAllRepositoryTypes() {
    var builtin = mock(BuiltinRepositoryProtocolHandler.class, CALLS_REAL_METHODS);
    assertFalse(builtin.routes().stream().anyMatch(route -> handlers.containsKey(route.format())));
    var methods = List.of(HttpMethod.GET, HttpMethod.HEAD, HttpMethod.PUT, HttpMethod.DELETE, HttpMethod.POST);
    handlers.forEach((format, handler) -> {
      assertEquals(RepositoryType.values().length * methods.size(), handler.routes().size());
      for (RepositoryType type : RepositoryType.values()) {
        for (HttpMethod method : methods) {
          var expected = RepositoryProtocolRoute.anyPath(format, type, method, 0);
          assertEquals(1, handler.routes().stream().filter(expected::equals).count(), expected.toString());
        }
      }
    });
  }

  @Test
  void unsupportedVerbsStillRejectWithoutInvokingServices() {
    var hf = dispatcher(runtime(RepositoryFormat.HUGGINGFACE));
    var dotnet = dispatcher(runtime(RepositoryFormat.NUGET));
    for (HttpMethod method : List.of(HttpMethod.DELETE, HttpMethod.PUT)) {
      assertThrows(RepositoryExceptions.MethodNotAllowed.class,
          () -> hf.dispatch("repo", request(method, "example"), method, null));
    }
    assertThrows(RepositoryExceptions.MethodNotAllowed.class,
        () -> dotnet.dispatch("repo", request(HttpMethod.POST, "example"), HttpMethod.POST, null));
    verifyNoInteractions(nuget, ruby, huggingFace);
  }

  @Test
  void nugetPreservesHeadMetadataDeleteAndMissingFileErrors() throws Exception {
    var runtime = runtime(RepositoryFormat.NUGET);
    var routes = dispatcher(runtime);
    var head = request(HttpMethod.HEAD, "index.json");
    when(nuget.get(runtime, "index.json", "http://localhost/repository/repo", head, true))
        .thenReturn(RepositoryResponse.noBody(200, 42, "application/json", null, null));
    var result = routes.dispatchRead("repo", head, HttpMethod.HEAD);
    assertEquals(42, result.getHeaders().getContentLength());
    assertNull(result.getBody());

    var put = request(HttpMethod.PUT, "api/v2/package");
    put.setContentType("multipart/form-data");
    put.addPart(new MockPart("package", "empty.nupkg", new byte[0]));
    assertThrows(RepositoryExceptions.LayoutPolicyViolation.class,
        () -> routes.dispatch("repo", put, HttpMethod.PUT, null));

    String path = "api/v2/package/Test/1.0.0";
    when(nuget.deletePackage(runtime, path)).thenReturn(RepositoryResponse.noBody(204));
    assertEquals(204, routes.dispatch("repo", request(HttpMethod.DELETE, path),
        HttpMethod.DELETE, null).getStatusCode().value());
  }

  @Test
  void rubyYankAndDeleteKeepNormalizedPathAndRawQuery() throws Exception {
    var runtime = runtime(RepositoryFormat.RUBYGEMS);
    var routes = dispatcher(runtime);
    String path = "api/v1/gems/yank";
    String query = "gem_name=hello%2Bworld&version=1.0";
    when(ruby.delete(runtime, path + "?" + query)).thenReturn(RepositoryResponse.noBody(202));
    for (HttpMethod method : List.of(HttpMethod.POST, HttpMethod.DELETE)) {
      var request = request(method, "original");
      request.setAttribute(RepositorySecurityFilter.NORMALIZED_REPOSITORY_PATH_ATTRIBUTE, path);
      request.setQueryString(query);
      assertEquals(202, routes.dispatch("repo", request, method, null).getStatusCode().value());
    }
  }

  @Test
  void rubyPushKeepsThePostQueryAndUsesTheExplicitPutMediaType() throws Exception {
    var runtime = runtime(RepositoryFormat.RUBYGEMS);
    var routes = dispatcher(runtime);
    for (HttpMethod method : List.of(HttpMethod.POST, HttpMethod.PUT)) {
      var request = request(method, "api/v1/gems");
      request.setQueryString("x=1");
      request.setContentType("application/octet-stream");
      String path = method == HttpMethod.POST ? "api/v1/gems?x=1" : "api/v1/gems";
      String media = method == HttpMethod.POST ? request.getContentType() : "application/x-gem";
      when(ruby.put(eq(runtime), eq(path), any(InputStream.class), eq(media), eq("anonymous"), any()))
          .thenReturn(RepositoryResponse.created());
      assertEquals(201, routes.dispatch("repo", request, method, "application/x-gem", null)
          .getStatusCode().value());
    }
  }

  private RepositoryProtocolDispatcher dispatcher(RepositoryRuntime runtime) {
    var registry = mock(RepositoryRuntimeRegistry.class);
    when(registry.resolve("repo")).thenReturn(Optional.of(runtime));
    return new RepositoryProtocolDispatcher(registry, List.copyOf(handlers.values()));
  }

  private static RepositoryRuntime runtime(RepositoryFormat format) {
    return new RepositoryRuntime(1L, "repo", format, RepositoryType.HOSTED, "repo", true,
        1L, null, null, null, true, null, null, null, null, null, List.of());
  }

  private static MockHttpServletRequest request(HttpMethod method, String path) {
    return new MockHttpServletRequest(method.name(), "/repository/repo/" + path);
  }
}
