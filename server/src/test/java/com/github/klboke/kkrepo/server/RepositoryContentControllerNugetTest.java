package com.github.klboke.kkrepo.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.protocol.nuget.NugetPaths;
import com.github.klboke.kkrepo.server.nuget.NugetService;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolDispatcher;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.routing.nuget.NugetProtocolHandler;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import com.github.klboke.kkrepo.server.support.dao.RepositoryDaoAdapter;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockPart;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

class RepositoryContentControllerNugetTest {
  @Test
  void rootRepositoryUrlServesNugetServiceIndex() throws Exception {
    FakeRepositoryDao repositories = new FakeRepositoryDao();
    repositories.repository(repository("nuget-hosted", RepositoryFormat.NUGET, RepositoryType.HOSTED));
    ObjectMapper objectMapper = new ObjectMapper();
    NugetService nuget = new NugetService(null, null, null, objectMapper);
    RepositoryProtocolController controller = controller(repositories, nuget);
    MockHttpServletRequest request = new MockHttpServletRequest(
        "GET", "/repository/nuget-hosted/");
    request.setScheme("http");
    request.setServerName("localhost");
    request.setServerPort(28090);

    ResponseEntity<StreamingResponseBody> response = controller.get("nuget-hosted", request);
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    response.getBody().writeTo(body);
    String json = body.toString(StandardCharsets.UTF_8);

    assertEquals(200, response.getStatusCode().value());
    assertTrue(json.contains("\"version\":\"3.0.0\""));
    assertTrue(json.contains("http://localhost:28090/repository/nuget-hosted/v3-flatcontainer/"));
    assertTrue(json.contains("http://localhost:28090/repository/nuget-hosted/api/v2/package"));
  }

  @Test
  void rootMultipartPutPublishesNugetPackage() throws Exception {
    FakeRepositoryDao repositories = new FakeRepositoryDao();
    repositories.repository(repository("nuget-hosted", RepositoryFormat.NUGET, RepositoryType.HOSTED));
    CapturingNugetService nuget = new CapturingNugetService();
    RepositoryProtocolController controller = controller(repositories, nuget);
    MockHttpServletRequest request = new MockHttpServletRequest(
        "PUT", "/repository/nuget-hosted/");
    request.setContentType("multipart/form-data; boundary=test");
    request.addPart(new MockPart("package", "fixture.nupkg",
        "fake nupkg".getBytes(StandardCharsets.UTF_8)));

    ResponseEntity<?> response = controller.put("nuget-hosted", request, request.getContentType());

    assertEquals(201, response.getStatusCode().value());
    assertEquals(NugetPaths.PACKAGE_PUBLISH, nuget.rawPath);
    assertEquals("fake nupkg", nuget.body);
  }

  @Test
  void packagePublishPutPreservesDotnetPushPathWithTrailingSlash() throws Exception {
    FakeRepositoryDao repositories = new FakeRepositoryDao();
    repositories.repository(repository("nuget-hosted", RepositoryFormat.NUGET, RepositoryType.HOSTED));
    CapturingNugetService nuget = new CapturingNugetService();
    RepositoryProtocolController controller = controller(repositories, nuget);
    MockHttpServletRequest request = new MockHttpServletRequest(
        "PUT", "/repository/nuget-hosted/api/v2/package/");
    request.setContentType("application/octet-stream");
    request.setContent("fake nupkg".getBytes(StandardCharsets.UTF_8));

    ResponseEntity<?> response = controller.put("nuget-hosted", request, request.getContentType());

    assertEquals(201, response.getStatusCode().value());
    assertEquals(NugetPaths.PACKAGE_PUBLISH + "/", nuget.rawPath);
    assertEquals("fake nupkg", nuget.body);
  }

  @Test
  void packagePublishMultipartPutAcceptsDotnetPushEndpoint() throws Exception {
    FakeRepositoryDao repositories = new FakeRepositoryDao();
    repositories.repository(repository("nuget-hosted", RepositoryFormat.NUGET, RepositoryType.HOSTED));
    CapturingNugetService nuget = new CapturingNugetService();
    RepositoryProtocolController controller = controller(repositories, nuget);
    MockHttpServletRequest request = new MockHttpServletRequest(
        "PUT", "/repository/nuget-hosted/api/v2/package/");
    request.setContentType("multipart/form-data; boundary=test");
    request.addPart(new MockPart("package", "fixture.nupkg",
        "fake nupkg".getBytes(StandardCharsets.UTF_8)));

    ResponseEntity<?> response = controller.put("nuget-hosted", request, request.getContentType());

    assertEquals(201, response.getStatusCode().value());
    assertEquals(NugetPaths.PACKAGE_PUBLISH, nuget.rawPath);
    assertEquals("fake nupkg", nuget.body);
  }

  @Test
  void multipartUsesTheFirstFileUnlessANamedPackageIsPresent() throws Exception {
    FakeRepositoryDao repositories = new FakeRepositoryDao();
    repositories.repository(repository("nuget-hosted", RepositoryFormat.NUGET, RepositoryType.HOSTED));
    CapturingNugetService service = new CapturingNugetService();
    RepositoryProtocolController controller = controller(repositories, service);
    for (boolean named : List.of(false, true)) {
      var request = new MockHttpServletRequest("PUT", "/repository/nuget-hosted/api/v2/package");
      request.setContentType("multipart/form-data; boundary=test");
      request.addPart(new MockPart("description", "text".getBytes(StandardCharsets.UTF_8)));
      request.addPart(new MockPart("file", "first.nupkg", "first".getBytes(StandardCharsets.UTF_8)));
      request.addPart(new MockPart("other", "second.nupkg", "other".getBytes(StandardCharsets.UTF_8)));
      if (named) request.addPart(new MockPart("package", "preferred".getBytes(StandardCharsets.UTF_8)));

      assertEquals(201, controller.put("nuget-hosted", request).getStatusCode().value());
      assertEquals(named ? "preferred" : "first", service.body);
    }
  }

  private static RepositoryProtocolController controller(FakeRepositoryDao repositories, NugetService nuget) {
    var http = new RepositoryRouteSupport(new ForwardedHeaderPolicy(""), null);
    var handler = new NugetProtocolHandler(nuget, http);
    return new RepositoryProtocolController(new RepositoryProtocolDispatcher(
        new RepositoryRuntimeRegistry(repositories, 0), List.of(handler)));
  }

  private static RepositoryRecord repository(String name, RepositoryFormat format, RepositoryType type) {
    return new RepositoryRecord(
        1L,
        name,
        format,
        type,
        format.name().toLowerCase() + "-" + type.name().toLowerCase(),
        true,
        1L,
        null,
        null,
        null,
        null,
        null,
        true,
        Map.of());
  }

  private static final class FakeRepositoryDao extends RepositoryDaoAdapter {
    private RepositoryRecord repository;

    FakeRepositoryDao() {
      super(null, null);
    }

    void repository(RepositoryRecord repository) {
      this.repository = repository;
    }

    @Override
    public Optional<RepositoryRecord> findByName(String name) {
      return repository != null && repository.name().equals(name) ? Optional.of(repository) : Optional.empty();
    }

    @Override
    public List<RepositoryRecord> listMembers(long groupRepositoryId) {
      return List.of();
    }
  }

  private static final class CapturingNugetService extends NugetService {
    private String rawPath;
    private String body;

    CapturingNugetService() {
      super(null, null, null, new ObjectMapper());
    }

    @Override
    public RepositoryResponse putPackage(RepositoryRuntime runtime, String rawPath, InputStream body,
        String contentType, String createdBy, String createdByIp) {
      this.rawPath = rawPath;
      try {
        this.body = new String(body.readAllBytes(), StandardCharsets.UTF_8);
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
      return RepositoryResponse.created();
    }
  }
}
