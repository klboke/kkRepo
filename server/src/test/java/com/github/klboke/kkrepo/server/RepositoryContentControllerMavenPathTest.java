package com.github.klboke.kkrepo.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPath;
import com.github.klboke.kkrepo.server.maven.MavenHostedService;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import com.github.klboke.kkrepo.server.security.RepositorySecurityFilter;
import com.github.klboke.kkrepo.server.support.dao.RepositoryDaoAdapter;
import com.github.klboke.kkrepo.staging.ContentView;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/** Maven request paths are percent-decoded once, like Nexus: `+` and `%2B` name one asset. */
class RepositoryContentControllerMavenPathTest {
  private static final String DECODED = "com/acme/app/1.0+build.7/app-1.0+build.7.pom";

  @Test
  void literalAndEncodedPlusReachTheSameMavenPath() {
    RecordingHostedService hosted = new RecordingHostedService();
    RepositoryProtocolController controller = controller(hosted);

    for (String method : List.of("GET", "HEAD")) {
      for (String raw : List.of(
          "com/acme/app/1.0+build.7/app-1.0+build.7.pom",
          "com/acme/app/1.0%2Bbuild.7/app-1.0%2Bbuild.7.pom",
          "com/acme/app/1.0%2bbuild.7/app-1.0%2Bbuild.7.pom")) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, "/repository/maven/" + raw);
        assertEquals(200, controller.get("maven", request).getStatusCode().value(), raw);
      }
    }

    assertEquals(6, hosted.paths.size());
    hosted.paths.forEach(path -> assertEquals(DECODED, path));
  }

  @Test
  void percentEncodedSpaceIsDecodedOnce() {
    RecordingHostedService hosted = new RecordingHostedService();
    RepositoryProtocolController controller = controller(hosted);

    controller.get("maven", new MockHttpServletRequest(
        "GET", "/repository/maven/com/acme/app/1.0/app%201.0.txt"));
    controller.get("maven", new MockHttpServletRequest(
        "GET", "/repository/maven/com/acme/app/1.0/app%252B1.0.txt"));

    assertEquals(List.of("com/acme/app/1.0/app 1.0.txt", "com/acme/app/1.0/app%2B1.0.txt"),
        hosted.paths);
  }

  @Test
  void pathNormalizedBySecurityFilterIsNotDecodedAgain() {
    RecordingHostedService hosted = new RecordingHostedService();
    RepositoryProtocolController controller = controller(hosted);
    MockHttpServletRequest request = new MockHttpServletRequest(
        "GET", "/repository/maven/com/acme/app/1.0/app%252B1.0.txt");
    request.setAttribute(RepositorySecurityFilter.NORMALIZED_REPOSITORY_PATH_ATTRIBUTE,
        "com/acme/app/1.0/app%2B1.0.txt");

    controller.get("maven", request);

    assertEquals(List.of("com/acme/app/1.0/app%2B1.0.txt"), hosted.paths);
  }

  @Test
  void emptyNormalizedPathIsNotFound() {
    RecordingHostedService hosted = new RecordingHostedService();
    RepositoryProtocolController controller = controller(hosted);
    // GET on the repository root is answered as a directory before path extraction; DELETE is not.
    MockHttpServletRequest request = new MockHttpServletRequest("DELETE", "/repository/maven/");
    request.setAttribute(RepositorySecurityFilter.NORMALIZED_REPOSITORY_PATH_ATTRIBUTE, "");

    assertThrows(RepositoryExceptions.NotFoundException.class, () -> controller.delete("maven", request));
    assertEquals(List.of(), hosted.paths);
  }

  @Test
  void malformedPercentEncodingIsABadRequest() {
    RecordingHostedService hosted = new RecordingHostedService();
    RepositoryProtocolController controller = controller(hosted);

    // RepositoryErrorAdvice maps BadRequestException to HTTP 400.
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> controller.get(
        "maven", new MockHttpServletRequest("GET", "/repository/maven/com/acme/app/1.0/app%zz.pom")));
    assertEquals(List.of(), hosted.paths);
  }

  private static RepositoryProtocolController controller(MavenHostedService hosted) {
    FakeRepositoryDao repositories = new FakeRepositoryDao(new RepositoryRecord(
        1L, "maven", RepositoryFormat.MAVEN2, RepositoryType.HOSTED, "maven2-hosted", true, 1L,
        null, null, null, null, null, true, Map.of()));
    return RepositoryProtocolControllerTestSupport.controller(
        new RepositoryRuntimeRegistry(repositories, 0), new ForwardedHeaderPolicy(""),
        services -> services.hosted = hosted);
  }

  private static final class RecordingHostedService extends MavenHostedService {
    private final List<String> paths = new ArrayList<>();

    RecordingHostedService() {
      super(null, null, null, null, null, null, false);
    }

    @Override
    public RepositoryResponse get(
        RepositoryRuntime runtime, MavenPath path, boolean headOnly, ContentView view) {
      paths.add(path.path());
      return RepositoryResponse.noBody(200, 0, "application/octet-stream", "sha1",
          Instant.parse("2026-06-08T00:00:00Z"));
    }
  }

  private static final class FakeRepositoryDao extends RepositoryDaoAdapter {
    private final RepositoryRecord repository;

    FakeRepositoryDao(RepositoryRecord repository) {
      super(null, null);
      this.repository = repository;
    }

    @Override
    public Optional<RepositoryRecord> findByName(String name) {
      return repository.name().equals(name) ? Optional.of(repository) : Optional.empty();
    }

    @Override
    public List<RepositoryRecord> listMembers(long groupRepositoryId) {
      return List.of();
    }
  }
}
