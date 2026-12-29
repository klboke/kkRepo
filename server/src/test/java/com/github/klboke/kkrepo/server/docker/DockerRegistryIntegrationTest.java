package com.github.klboke.kkrepo.server.docker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.RoutingRuleDao;
import com.github.klboke.kkrepo.protocol.docker.DockerConstants;
import com.github.klboke.kkrepo.protocol.docker.DockerDigest;
import com.github.klboke.kkrepo.server.routingrules.RepositoryRoutingPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryPathPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.ClientAddressFilter;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class DockerRegistryIntegrationTest {
  @Test
  void routingRulesUseParsedDockerPathsBeforeBlobReads() {
    RepositoryRuntime runtime = repository("docker-proxy", RepositoryType.PROXY);
    DockerProxyService proxy = mock(DockerProxyService.class);
    var registry = registry(runtime);
    var controller = controller(registry, mock(DockerHostedService.class), proxy);
    var rules = mock(RoutingRuleDao.class);
    String digest = "sha256:" + "a".repeat(64);
    when(rules.bindings()).thenReturn(List.of(new RoutingRuleDao.Binding(1,
        new RoutingRuleDao.Rule(1, "blocked", "", "BLOCK",
            List.of("/v2/private/pkg/blobs/" + digest, "/v2/private/pkg/tags/list")))));
    var policy = new RepositoryRoutingPolicy(rules);
    policy.initialize();
    controller.setRoutingPolicy(policy);
    for (String method : List.of("GET", "HEAD")) {
      for (String path : List.of("private/pkg/blobs/" + digest + "/",
          "private/pkg/blobs/" + digest.toUpperCase(java.util.Locale.ROOT), "private/pkg/tags/list/")) {
        var request = new MockHttpServletRequest(method, "/v2/docker-proxy/" + path);
        DockerTarget.resolve(request, registry).bind(request);
        assertThrows(RepositoryPathPolicy.Blocked.class,
            () -> { if (method.equals("GET")) controller.get(request, 100, null, null); else controller.head(request); });
      }
    }
    org.mockito.Mockito.verifyNoInteractions(proxy);
  }

  @Test
  void completedBlobUploadPersistsVerifiedClientProvenance() throws Exception {
    RepositoryRuntime runtime = repository("docker-hosted", RepositoryType.HOSTED);
    DockerHostedService hosted = mock(DockerHostedService.class);
    DockerDigest digest = DockerDigest.parse("sha256:" + "a".repeat(64));
    when(hosted.completeUpload(eq(runtime), eq("upload-1"), any(), eq(3L), eq(null),
        eq(digest), anyString(), eq("203.0.113.45")))
        .thenReturn(new DockerUploadService.CompleteResult(digest, 3L));
    var registry = registry(runtime);
    DockerRegistryController controller = controller(registry, hosted, mock(DockerProxyService.class));
    var request = new MockHttpServletRequest(
        "PUT", "/v2/docker-hosted/library/alpine/blobs/uploads/upload-1");
    DockerTarget.resolve(request, registry).bind(request);
    request.setContent(new byte[] {1, 2, 3});
    request.setRemoteAddr("127.0.0.1");
    request.addHeader("X-Forwarded-For", "198.51.100.1, 203.0.113.45");
    new ClientAddressFilter(new ForwardedHeaderPolicy("127.0.0.1"))
        .doFilter(request, new MockHttpServletResponse(), (req, res) -> {
          var response = controller.put(request, digest.value(), null, "application/octet-stream", null);
          assertEquals(HttpStatus.CREATED, response.getStatusCode());
          assertEquals(digest.value(), response.getHeaders().getFirst(DockerConstants.CONTENT_DIGEST_HEADER));
        });
    verify(hosted).completeUpload(eq(runtime), eq("upload-1"), any(), eq(3L), eq(null),
        eq(digest), anyString(), eq("203.0.113.45"));
  }


  private static RepositoryRuntimeRegistry registry(RepositoryRuntime runtime) {
    var registry = mock(RepositoryRuntimeRegistry.class);
    when(registry.resolve(runtime.name())).thenReturn(Optional.of(runtime));
    return registry;
  }

  private static DockerRegistryController controller(
      RepositoryRuntimeRegistry registry, DockerHostedService hosted, DockerProxyService proxy) {
    return new DockerRegistryController(registry, hosted, proxy, mock(DockerGroupService.class),
        mock(DockerRangeSupport.class), null, new ForwardedHeaderPolicy(""));
  }

  private static RepositoryRuntime repository(String name, RepositoryType type) {
    return new RepositoryRuntime(1L, name, RepositoryFormat.DOCKER, type, name, true, 1L,
        "ALLOW", null, null, true, null, null, null, null, null, true, 5000, null, List.of());
  }
}
