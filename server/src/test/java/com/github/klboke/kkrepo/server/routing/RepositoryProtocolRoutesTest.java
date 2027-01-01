package com.github.klboke.kkrepo.server.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.server.RepositoryProtocolController;
import com.github.klboke.kkrepo.server.RepositoryProtocolControllerTestSupport.Services;
import com.github.klboke.kkrepo.server.RepositoryProtocolControllerTestSupport;
import com.github.klboke.kkrepo.server.cargo.CargoHostedService;
import com.github.klboke.kkrepo.server.helm.HelmHostedService;
import com.github.klboke.kkrepo.server.maven.MavenHostedService;
import com.github.klboke.kkrepo.server.npm.NpmGroupService;
import com.github.klboke.kkrepo.server.npm.NpmProxyService;
import com.github.klboke.kkrepo.server.npm.NpmSearchService;
import com.github.klboke.kkrepo.server.pub.PubExceptions;
import com.github.klboke.kkrepo.server.pub.PubHostedService;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import com.github.klboke.kkrepo.server.terraform.TerraformService;
import com.github.klboke.kkrepo.server.yum.YumService;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockPart;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/** Exercise the formats still using shared HTTP handling after the first routes move out. */
class RepositoryProtocolRoutesTest {
  private static final String BASE_URL = "http://localhost/repository/repo";

  @ParameterizedTest
  @EnumSource(value = RepositoryFormat.class, names = {"MAVEN2", "DOCKER", "GO", "HELM", "NPM"})
  void rootInfoHasTheSameLengthForGetAndHead(RepositoryFormat format) throws Exception {
    var controller = controller(runtime(format), services -> {});
    var response = controller.get("repo", request("GET", ""));
    var head = controller.head("repo", request("HEAD", ""));
    var output = new ByteArrayOutputStream();
    response.getBody().writeTo(output);
    assertTrue(output.toString(StandardCharsets.UTF_8).contains("Nexus Repository Manager"));
    assertEquals(output.size(), head.getHeaders().getContentLength());
    assertEquals(MediaType.TEXT_HTML, head.getHeaders().getContentType());
    assertNull(head.getBody());
  }

  @Test
  void dockerRepositoryUrlsKeepTheirCompatibilityResponses() throws Exception {
    var controller = controller(runtime(RepositoryFormat.DOCKER), services -> {});
    var directory = controller.get("repo", request("GET", "org/demo/"));
    assertTrue(read(directory.getBody()).contains("maven2 hosted repository"));
    assertEquals(400, controller.head("repo", new MockHttpServletRequest("HEAD", "/repository/repo"))
        .getStatusCode().value());
    assertEquals("Repository is not Maven format: repo",
        assertThrows(RepositoryExceptions.NotFoundException.class,
            () -> controller.get("repo", request("GET", "file"))).getMessage());
    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> controller.head("repo", request("HEAD", "file")));
    assertThrows(RepositoryExceptions.MethodNotAllowed.class,
        () -> controller.put("repo", request("PUT", "file")));
    assertThrows(RepositoryExceptions.MethodNotAllowed.class,
        () -> controller.delete("repo", request("DELETE", "file")));
  }

  @Test
  void npmRoutesSelectTheCorrectReadServiceAndLegacyIndex() throws Exception {
    var proxy = mock(NpmProxyService.class);
    var group = mock(NpmGroupService.class);
    var search = mock(NpmSearchService.class);
    var upstream = runtime(RepositoryFormat.NPM, RepositoryType.PROXY);
    var aggregate = runtime(RepositoryFormat.NPM, RepositoryType.GROUP);
    var proxyController = controller(upstream, services -> services.npmProxy = proxy);
    var groupController = controller(aggregate, services -> {
      services.npmGroup = group;
      services.npmSearch = search;
    });
    when(proxy.get(eq(upstream), any(), eq(BASE_URL), eq(false), any())).thenReturn(content("proxy"));
    when(group.get(eq(aggregate), any(), eq(BASE_URL), eq(false), any())).thenReturn(content("group"));
    when(search.search(aggregate, "demo", 7, BASE_URL)).thenReturn(Map.of("total", 1));
    var query = request("GET", "-/v1/search");
    query.addParameter("text", "demo");
    query.addParameter("size", "7");
    assertEquals("{\"total\":1}", read(groupController.get("repo", query).getBody()));
    when(search.legacyIndex(aggregate)).thenReturn(Map.of("demo", 1));
    assertEquals("proxy", read(proxyController.get("repo", request("GET", "demo")).getBody()));
    assertEquals("group", read(groupController.get("repo", request("GET", "demo")).getBody()));
    assertEquals("{\"demo\":1}", read(groupController.get("repo", request("GET", "-/all")).getBody()));
  }

  @Test
  void mavenBareRootRequiresSlashAndNestedDirectoriesReturnHtml() {
    var controller = controller(runtime(RepositoryFormat.MAVEN2), services -> {});
    assertEquals(400, controller.get("repo", new MockHttpServletRequest("GET", "/repository/repo"))
        .getStatusCode().value());
    assertEquals(400, controller.head("repo", new MockHttpServletRequest("HEAD", "/repository/repo"))
        .getStatusCode().value());
    assertEquals(200, controller.head("repo", request("HEAD", "com/example/")).getStatusCode().value());
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> controller.get("repo",
        new MockHttpServletRequest("GET", "/repository/other/file.jar")));
  }

  @Test
  void npmWhoamiReturnsJsonAndMetadataOnlyForHead() throws Exception {
    var controller = controller(runtime(RepositoryFormat.NPM), services -> {});
    var response = controller.get("repo", request("GET", "-/whoami"));
    var output = new ByteArrayOutputStream();
    response.getBody().writeTo(output);
    assertEquals("{\"username\":\"anonymous\"}", output.toString(StandardCharsets.UTF_8));
    var head = controller.head("repo", request("HEAD", "-/whoami"));
    assertEquals(output.size(), head.getHeaders().getContentLength());
    assertNull(head.getBody());
  }

  @Test
  void mavenArtifactHeadAndDeleteUseTheSameRepository() throws Exception {
    var runtime = runtime(RepositoryFormat.MAVEN2);
    var hosted = mock(MavenHostedService.class);
    var controller = controller(runtime, services -> services.hosted = hosted);
    var path = "org/demo/demo/1.0/demo-1.0.jar";
    when(hosted.get(eq(runtime), any(), eq(true), any()))
        .thenReturn(RepositoryResponse.noBody(200, 12, "application/java-archive", null, null));
    when(hosted.delete(eq(runtime), any())).thenReturn(RepositoryResponse.noBody(204));
    assertEquals(12, controller.head("repo", request("HEAD", path)).getHeaders().getContentLength());
    assertEquals(204, controller.delete("repo", request("DELETE", path)).getStatusCode().value());
  }

  @Test
  void yumReadsAndWritesKeepPathAndHttpStatus() throws Exception {
    var runtime = runtime(RepositoryFormat.YUM);
    var yum = mock(YumService.class);
    var controller = controller(runtime, services -> services.yum = yum);
    String path = "Packages/demo.rpm";
    when(yum.put(eq(runtime), eq(path), any(InputStream.class), eq("application/x-rpm"),
        eq("anonymous"), eq("127.0.0.1"))).thenReturn(RepositoryResponse.created());
    when(yum.get(runtime, path, false)).thenReturn(content("rpm"));
    when(yum.get(runtime, path, true)).thenReturn(RepositoryResponse.noBody(200, 3, null, null, null));
    when(yum.delete(runtime, path)).thenReturn(RepositoryResponse.noBody(204));
    var put = request("PUT", path);
    put.setContentType("application/x-rpm");
    put.setContent("rpm".getBytes(StandardCharsets.UTF_8));
    assertEquals(201, controller.put("repo", put).getStatusCode().value());
    assertEquals("rpm", read(controller.get("repo", request("GET", path)).getBody()));
    assertEquals(3, controller.head("repo", request("HEAD", path)).getHeaders().getContentLength());
    assertEquals(204, controller.delete("repo", request("DELETE", path)).getStatusCode().value());
    assertThrows(RepositoryExceptions.MethodNotAllowed.class,
        () -> controller.post("repo", request("POST", path)));
  }

  @Test
  void terraformMetadataUsesTheRepositoryUrlForGetAndHeadAndRejectsDelete() throws Exception {
    var runtime = runtime(RepositoryFormat.TERRAFORM);
    var terraform = mock(TerraformService.class);
    var controller = controller(runtime, services -> services.terraform = terraform);
    String path = "v1/providers/acme/cloud/versions";
    when(terraform.get(eq(runtime), any(), eq(BASE_URL), eq(null), eq(false))).thenReturn(content("{}"));
    when(terraform.get(eq(runtime), any(), eq(BASE_URL), eq(null), eq(true)))
        .thenReturn(RepositoryResponse.noBody(200, 2, null, null, null));
    assertEquals("{}", read(controller.get("repo", request("GET", path)).getBody()));
    assertEquals(2, controller.head("repo", request("HEAD", path)).getHeaders().getContentLength());
    assertThrows(RepositoryExceptions.MethodNotAllowed.class,
        () -> controller.delete("repo", request("DELETE", path)));
  }

  @Test
  void pubPublishRoutesKeepTheUploadSessionAndPrincipal() throws Exception {
    var runtime = runtime(RepositoryFormat.PUB);
    var pub = mock(PubHostedService.class);
    var controller = controller(runtime, services -> services.pubHosted = pub);
    String path = "api/packages/versions/";
    when(pub.initPublish(runtime, BASE_URL, "anonymous", null, true))
        .thenReturn(RepositoryResponse.noBody(200));
    assertEquals(200, controller.head("repo", request("HEAD", path + "new")).getStatusCode().value());
    var upload = request("POST", path + "upload/session");
    var part = new MockPart("file", "demo.tar.gz", new byte[] {1});
    upload.addPart(part);
    when(pub.upload(eq(runtime), eq("session"), any(), eq(part), eq(BASE_URL), eq("anonymous"), eq(null)))
        .thenReturn(RepositoryResponse.noBody(303));
    assertEquals(303, controller.post("repo", upload).getStatusCode().value());
    when(pub.finalizeUpload(runtime, "session", "anonymous", null, null, false)).thenReturn(content("done"));
    assertEquals("done", read(controller.get("repo", request("GET", path + "finalize/session")).getBody()));
  }

  @Test
  void pubPostFallbackRetainsItsPathAndUploadErrors() throws Exception {
    String path = "api/packages/versions/upload/session";
    var group = controller(runtime(RepositoryFormat.PUB, RepositoryType.GROUP), services -> {});
    assertThrows(PubExceptions.PubNotFoundException.class, () -> group.post("repo", request("POST", path)));
    var runtime = runtime(RepositoryFormat.PUB);
    var pub = mock(PubHostedService.class);
    var hosted = controller(runtime, services -> services.pubHosted = pub);
    assertThrows(PubExceptions.MethodNotAllowed.class,
        () -> hosted.post("repo", request("POST", "api/packages/versions/new")));
    var upload = request("POST", path);
    var part = new MockPart("file", "demo.tar.gz", new byte[] {1});
    upload.addPart(part);
    var failure = new IOException("interrupted");
    when(pub.upload(eq(runtime), eq("session"), any(), eq(part), eq(BASE_URL), eq("anonymous"), eq(null)))
        .thenThrow(failure);
    var error = assertThrows(PubExceptions.BadRequestException.class, () -> hosted.post("repo", upload));
    assertEquals(failure, error.getCause());
  }

  @Test
  void rawAndHelmDeletePropagateStatusesAndRejectUnsupportedPosts() throws Exception {
    var raw = mock(RawHostedService.class);
    var rawRepo = runtime(RepositoryFormat.RAW);
    var rawController = controller(rawRepo, services -> services.rawHosted = raw);
    when(raw.delete(rawRepo, "file")).thenReturn(RepositoryResponse.noBody(204));
    assertEquals(204, rawController.delete("repo", request("DELETE", "file")).getStatusCode().value());
    assertThrows(RepositoryExceptions.MethodNotAllowed.class,
        () -> rawController.post("repo", request("POST", "file")));

    var helm = mock(HelmHostedService.class);
    var helmRepo = runtime(RepositoryFormat.HELM);
    var helmController = controller(helmRepo, services -> services.helmHosted = helm);
    when(helm.delete(helmRepo, "chart.tgz")).thenReturn(RepositoryResponse.noBody(204));
    assertEquals(204, helmController.delete("repo", request("DELETE", "chart.tgz")).getStatusCode().value());
    assertThrows(RepositoryExceptions.MethodNotAllowed.class,
        () -> helmController.post("repo", request("POST", "chart.tgz")));
  }

  @Test
  void cargoYankMaterializesTheResponseAndHandlesAnEmptyBody() throws Exception {
    var runtime = runtime(RepositoryFormat.CARGO);
    var cargo = mock(CargoHostedService.class);
    var controller = controller(runtime, services -> services.cargoHosted = cargo);
    String path = "api/v1/crates/demo/1.0.0/yank";
    when(cargo.yank(runtime, "demo", "1.0.0", true))
        .thenReturn(content("{}"), RepositoryResponse.noBody(204));
    var response = controller.delete("repo", request("DELETE", path));
    assertEquals("{}", new String((byte[]) response.getBody(), StandardCharsets.UTF_8));
    var empty = controller.delete("repo", request("DELETE", path));
    assertEquals(0, empty.getHeaders().getContentLength());
    assertNull(empty.getBody());
  }

  private static RepositoryProtocolController controller(RepositoryRuntime runtime, Consumer<Services> services) {
    var registry = mock(RepositoryRuntimeRegistry.class);
    when(registry.resolve("repo")).thenReturn(Optional.of(runtime));
    return RepositoryProtocolControllerTestSupport.controller(registry, new ForwardedHeaderPolicy(""), services);
  }

  private static RepositoryRuntime runtime(RepositoryFormat format) {
    return runtime(format, RepositoryType.HOSTED);
  }

  private static RepositoryRuntime runtime(RepositoryFormat format, RepositoryType type) {
    return new RepositoryRuntime(1L, "repo", format, type, "repo", true,
        1L, null, null, null, true, null, null, null, null, null, List.of());
  }

  private static MockHttpServletRequest request(String method, String path) {
    return new MockHttpServletRequest(method, "/repository/repo/" + path);
  }

  private static RepositoryResponse content(String body) {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    return RepositoryResponse.ok(new ByteArrayInputStream(bytes), bytes.length, "application/json", null, null);
  }

  private static String read(StreamingResponseBody body) throws Exception {
    var out = new ByteArrayOutputStream();
    body.writeTo(out);
    return out.toString(StandardCharsets.UTF_8);
  }
}
