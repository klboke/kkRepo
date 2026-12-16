package com.github.klboke.kkrepo.server.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.server.alpine.AlpineService;
import com.github.klboke.kkrepo.server.ansible.AnsibleGalaxyMultipartReader;
import com.github.klboke.kkrepo.server.ansible.AnsibleGalaxyService;
import com.github.klboke.kkrepo.server.apt.AptService;
import com.github.klboke.kkrepo.server.cargo.CargoGroupService;
import com.github.klboke.kkrepo.server.cargo.CargoHostedService;
import com.github.klboke.kkrepo.server.cargo.CargoProxyService;
import com.github.klboke.kkrepo.server.composer.ComposerGroupService;
import com.github.klboke.kkrepo.server.composer.ComposerHostedService;
import com.github.klboke.kkrepo.server.composer.ComposerProxyService;
import com.github.klboke.kkrepo.server.conan.ConanService;
import com.github.klboke.kkrepo.server.conda.CondaService;
import com.github.klboke.kkrepo.server.goartifact.GoGroupService;
import com.github.klboke.kkrepo.server.goartifact.GoHostedService;
import com.github.klboke.kkrepo.server.goartifact.GoProxyService;
import com.github.klboke.kkrepo.server.helm.HelmGroupService;
import com.github.klboke.kkrepo.server.helm.HelmHostedService;
import com.github.klboke.kkrepo.server.helm.HelmProxyService;
import com.github.klboke.kkrepo.server.huggingface.HuggingFaceService;
import com.github.klboke.kkrepo.server.maven.MavenGroupService;
import com.github.klboke.kkrepo.server.maven.MavenHostedService;
import com.github.klboke.kkrepo.server.maven.MavenProxyService;
import com.github.klboke.kkrepo.server.npm.NpmGroupService;
import com.github.klboke.kkrepo.server.npm.NpmHostedService;
import com.github.klboke.kkrepo.server.npm.NpmProxyService;
import com.github.klboke.kkrepo.server.npm.NpmSearchService;
import com.github.klboke.kkrepo.server.security.NpmTokenOperations;
import com.github.klboke.kkrepo.server.nuget.NugetService;
import com.github.klboke.kkrepo.server.pub.PubGroupService;
import com.github.klboke.kkrepo.server.pub.PubHostedService;
import com.github.klboke.kkrepo.server.pub.PubProxyService;
import com.github.klboke.kkrepo.server.pypi.PypiGroupService;
import com.github.klboke.kkrepo.server.pypi.PypiHostedService;
import com.github.klboke.kkrepo.server.pypi.PypiProxyService;
import com.github.klboke.kkrepo.server.r.RService;
import com.github.klboke.kkrepo.server.raw.RawGroupService;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.raw.RawProxyService;
import com.github.klboke.kkrepo.server.routing.alpine.AlpineProtocolHandler;
import com.github.klboke.kkrepo.server.routing.ansible.AnsibleGalaxyProtocolHandler;
import com.github.klboke.kkrepo.server.routing.apt.AptProtocolHandler;
import com.github.klboke.kkrepo.server.routing.cargo.CargoProtocolHandler;
import com.github.klboke.kkrepo.server.routing.composer.ComposerProtocolHandler;
import com.github.klboke.kkrepo.server.routing.conan.ConanProtocolHandler;
import com.github.klboke.kkrepo.server.routing.conda.CondaProtocolHandler;
import com.github.klboke.kkrepo.server.routing.docker.DockerRepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.gitlfs.GitLfsProtocolHandler;
import com.github.klboke.kkrepo.server.routing.go.GoProtocolHandler;
import com.github.klboke.kkrepo.server.routing.helm.HelmChartUploadProtocolHandler;
import com.github.klboke.kkrepo.server.routing.helm.HelmProtocolHandler;
import com.github.klboke.kkrepo.server.routing.huggingface.HuggingFaceProtocolHandler;
import com.github.klboke.kkrepo.server.openvsx.OpenVsxGroupService;
import com.github.klboke.kkrepo.server.openvsx.OpenVsxHostedService;
import com.github.klboke.kkrepo.server.openvsx.OpenVsxProxyService;
import com.github.klboke.kkrepo.server.routing.maven.MavenProtocolHandler;
import com.github.klboke.kkrepo.server.routing.openvsx.OpenVsxProtocolHandler;
import com.github.klboke.kkrepo.server.routing.npm.NpmProtocolHandler;
import com.github.klboke.kkrepo.server.routing.nuget.NugetProtocolHandler;
import com.github.klboke.kkrepo.server.routing.ohpm.OhpmProtocolHandler;
import com.github.klboke.kkrepo.server.routing.pub.PubProtocolHandler;
import com.github.klboke.kkrepo.server.routing.pypi.PypiProtocolHandler;
import com.github.klboke.kkrepo.server.routing.r.RProtocolHandler;
import com.github.klboke.kkrepo.server.routing.raw.RawProtocolHandler;
import com.github.klboke.kkrepo.server.routing.rubygems.RubygemsProtocolHandler;
import com.github.klboke.kkrepo.server.routing.swift.SwiftProtocolHandler;
import com.github.klboke.kkrepo.server.routing.terraform.TerraformProtocolHandler;
import com.github.klboke.kkrepo.server.routing.yum.YumProtocolHandler;
import com.github.klboke.kkrepo.server.rubygems.RubygemsService;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import com.github.klboke.kkrepo.server.security.RepositorySecurityFilter;
import com.github.klboke.kkrepo.server.swift.SwiftService;
import com.github.klboke.kkrepo.server.terraform.TerraformService;
import com.github.klboke.kkrepo.server.yum.YumService;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.mock.web.MockPart;

class DedicatedProtocolHandlersTest {
  private final RepositoryRouteSupport http = new RepositoryRouteSupport(new ForwardedHeaderPolicy(""), null);
  private final NugetService nuget = mock(NugetService.class);
  private final RubygemsService ruby = mock(RubygemsService.class);
  private final HuggingFaceService huggingFace = mock(HuggingFaceService.class);
  private final Map<RepositoryFormat, RepositoryProtocolHandler> handlers = Map.ofEntries(
      Map.entry(RepositoryFormat.MAVEN2, new MavenProtocolHandler(
          mock(MavenHostedService.class), mock(MavenProxyService.class), mock(MavenGroupService.class), http)),
      Map.entry(RepositoryFormat.DOCKER, new DockerRepositoryProtocolHandler(http)),
      Map.entry(RepositoryFormat.APT, new AptProtocolHandler(mock(AptService.class), http)),
      Map.entry(RepositoryFormat.ALPINE, new AlpineProtocolHandler(mock(AlpineService.class), http)),
      Map.entry(RepositoryFormat.R, new RProtocolHandler(mock(RService.class), http)),
      Map.entry(RepositoryFormat.CONAN, new ConanProtocolHandler(mock(ConanService.class), http)),
      Map.entry(RepositoryFormat.CONDA, new CondaProtocolHandler(mock(CondaService.class), http)),
      Map.entry(RepositoryFormat.ANSIBLEGALAXY, new AnsibleGalaxyProtocolHandler(
          mock(AnsibleGalaxyService.class), mock(AnsibleGalaxyMultipartReader.class), http)),
      Map.entry(RepositoryFormat.GO, new GoProtocolHandler(
          mock(GoHostedService.class), mock(GoProxyService.class), mock(GoGroupService.class), http)),
      Map.entry(RepositoryFormat.TERRAFORM, new TerraformProtocolHandler(mock(TerraformService.class), http)),
      Map.entry(RepositoryFormat.SWIFT, new SwiftProtocolHandler(mock(SwiftService.class), http)),
      Map.entry(RepositoryFormat.NPM, new NpmProtocolHandler(
          mock(NpmHostedService.class), mock(NpmProxyService.class), mock(NpmGroupService.class),
          mock(NpmSearchService.class), mock(NpmTokenOperations.class), new ObjectMapper(), http)),
      Map.entry(RepositoryFormat.CARGO, new CargoProtocolHandler(
          mock(CargoHostedService.class), mock(CargoProxyService.class), mock(CargoGroupService.class), http)),
      Map.entry(RepositoryFormat.PUB, new PubProtocolHandler(
          mock(PubHostedService.class), mock(PubProxyService.class), mock(PubGroupService.class), http)),
      Map.entry(RepositoryFormat.COMPOSER, new ComposerProtocolHandler(
          mock(ComposerHostedService.class), mock(ComposerProxyService.class), mock(ComposerGroupService.class), http)),
      Map.entry(RepositoryFormat.YUM, new YumProtocolHandler(mock(YumService.class), http)),
      Map.entry(RepositoryFormat.GITLFS, mock(GitLfsProtocolHandler.class, CALLS_REAL_METHODS)),
      Map.entry(RepositoryFormat.OHPM, mock(OhpmProtocolHandler.class, CALLS_REAL_METHODS)),
      Map.entry(RepositoryFormat.HELM, new HelmProtocolHandler(
          mock(HelmHostedService.class), mock(HelmProxyService.class), mock(HelmGroupService.class), http)),
      Map.entry(RepositoryFormat.PYPI, new PypiProtocolHandler(
          mock(PypiHostedService.class), mock(PypiProxyService.class), mock(PypiGroupService.class),
          (repository, path) -> Optional.empty(), http)),
      Map.entry(RepositoryFormat.NUGET, new NugetProtocolHandler(nuget, http)),
      Map.entry(RepositoryFormat.RAW, new RawProtocolHandler(
          mock(RawHostedService.class), mock(RawProxyService.class), mock(RawGroupService.class), http)),
      Map.entry(RepositoryFormat.RUBYGEMS, new RubygemsProtocolHandler(ruby, http)),
      Map.entry(RepositoryFormat.HUGGINGFACE, new HuggingFaceProtocolHandler(huggingFace, http)),
      Map.entry(RepositoryFormat.OPENVSX, new OpenVsxProtocolHandler(
          mock(OpenVsxHostedService.class), mock(OpenVsxProxyService.class),
          mock(OpenVsxGroupService.class), new ForwardedHeaderPolicy(""),
          new ObjectMapper())));

  @Test
  void mavenAndDockerRejectPostWithoutReadingTheRequestBody() {
    for (var format : List.of(RepositoryFormat.MAVEN2, RepositoryFormat.DOCKER)) {
      var request = mock(HttpServletRequest.class);
      var context = new RepositoryProtocolRequest(runtime(format), "repo", "", HttpMethod.POST,
          request, null, null);
      var failure = assertThrows(RepositoryExceptions.MethodNotAllowed.class,
          () -> handlers.get(format).handle(context));
      assertEquals("POST is not supported for " + format + " repositories", failure.getMessage());
      verifyNoInteractions(request);
    }
  }

  @Test
  void mavenDockerAndRubyRejectUnknownMethods() {
    for (var format : List.of(RepositoryFormat.MAVEN2, RepositoryFormat.DOCKER, RepositoryFormat.RUBYGEMS)) {
      var context = new RepositoryProtocolRequest(runtime(format), "repo", "file", HttpMethod.PATCH,
          request(HttpMethod.PATCH, "file"), null, null);
      assertThrows(RepositoryExceptions.MethodNotAllowed.class, () -> handlers.get(format).handle(context));
    }
    verifyNoInteractions(ruby);
  }

  @Test
  void eachRouteHasExactlyOneOwnerAcrossAllRepositoryTypes() {
    assertEquals(EnumSet.allOf(RepositoryFormat.class), handlers.keySet());
    var methods = List.of(HttpMethod.GET, HttpMethod.HEAD, HttpMethod.PUT, HttpMethod.DELETE, HttpMethod.POST);
    handlers.forEach((format, handler) -> {
      var types = format == RepositoryFormat.GITLFS
          ? List.of(RepositoryType.HOSTED) : List.of(RepositoryType.values());
      assertEquals(types.size() * methods.size(), handler.routes().size());
      for (RepositoryType type : types) {
        for (HttpMethod method : methods) {
          int order = format == RepositoryFormat.MAVEN2 || format == RepositoryFormat.DOCKER ? 1_000 : 0;
          var expected = RepositoryProtocolRoute.anyPath(format, type, method, order);
          assertEquals(1, handler.routes().stream().filter(expected::equals).count(), expected.toString());
        }
      }
    });
  }

  @Test
  void exactHostedChartUploadTakesPrecedenceOverTheHelmFallback() throws Exception {
    var repo = runtime(RepositoryFormat.HELM);
    var registry = mock(RepositoryRuntimeRegistry.class);
    when(registry.resolve("repo")).thenReturn(Optional.of(repo));
    var helm = mock(HelmHostedService.class);
    var chart = new MockMultipartFile("chart", new byte[] {1});
    when(helm.push(eq(repo), eq(chart), eq("anonymous"), any())).thenReturn(RepositoryResponse.created());
    var routes = new RepositoryProtocolDispatcher(registry,
        List.of(handlers.get(RepositoryFormat.HELM), new HelmChartUploadProtocolHandler(helm)));
    assertEquals(201, routes.dispatch("repo", request(HttpMethod.POST, "api/charts"), HttpMethod.POST, chart)
        .getStatusCode().value());
    assertThrows(RepositoryExceptions.MethodNotAllowed.class,
        () -> routes.dispatch("repo", request(HttpMethod.POST, "api/other"), HttpMethod.POST, chart));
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
  void malformedNugetMultipartIsAClientErrorBeforePublication() throws Exception {
    var routes = dispatcher(runtime(RepositoryFormat.NUGET));
    var request = mock(HttpServletRequest.class);
    when(request.getContextPath()).thenReturn("");
    when(request.getRequestURI()).thenReturn("/repository/repo/api/v2/package");
    when(request.getContentType()).thenReturn("multipart/form-data");
    when(request.getParts()).thenThrow(new ServletException("malformed multipart"));

    var error = assertThrows(RepositoryExceptions.LayoutPolicyViolation.class,
        () -> routes.dispatch("repo", request, HttpMethod.PUT, null));
    assertEquals("Invalid NuGet multipart upload", error.getMessage());
    verifyNoInteractions(nuget);
  }

  @Test
  void unreadableRubyPushPreservesTheBodyReadFailure() throws Exception {
    var routes = dispatcher(runtime(RepositoryFormat.RUBYGEMS));
    var request = mock(HttpServletRequest.class);
    when(request.getContextPath()).thenReturn("");
    when(request.getRequestURI()).thenReturn("/repository/repo/api/v1/gems");
    var cause = new IOException("read failed");
    when(request.getInputStream()).thenThrow(cause);

    var error = assertThrows(IllegalStateException.class,
        () -> routes.dispatch("repo", request, HttpMethod.POST, null));
    assertSame(cause, error.getCause());
    verifyNoInteractions(ruby);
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
