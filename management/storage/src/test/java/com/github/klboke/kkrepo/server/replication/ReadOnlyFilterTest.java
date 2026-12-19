package com.github.klboke.kkrepo.server.replication;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.core.RepositoryRecipes;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class ReadOnlyFilterTest {
  @Test
  void servletFilterHandlesContextPathsAndStopsRejectedRequests() throws Exception {
    var filter = new ReadOnlyFilter(mock(RepositoryDao.class));
    var chain = new MockFilterChain();
    var health = new MockHttpServletRequest("GET", "/ctx/actuator/health");
    health.setContextPath("/ctx");
    filter.doFilter(health, new MockHttpServletResponse(), chain);
    assertSame(health, chain.getRequest());

    chain.reset();
    var response = new MockHttpServletResponse();
    filter.doFilter(new MockHttpServletRequest("HEAD", "/repository/raw/%zz"), response, chain);
    assertEquals(404, response.getStatus());
    assertNull(response.getHeader("Allow"));
    assertNull(chain.getRequest());

    response = new MockHttpServletResponse();
    filter.doFilter(new MockHttpServletRequest("PUT", "/repository/raw/file"), response, chain);
    assertEquals(405, response.getStatus());
    assertEquals("GET, HEAD", response.getHeader("Allow"));
    assertNull(chain.getRequest());
  }

  @Test
  void missingReplicaFilesAreRetryable() {
    var response = new ReplicaErrorAdvice().unavailable();
    assertEquals(503, response.getStatusCode().value());
    assertEquals("5", response.getHeaders().getFirst("Retry-After"));
  }

  @Test
  void allRecipesSupportReadsButRejectWrites() {
    RepositoryDao dao = mock(RepositoryDao.class);
    ReadOnlyFilter filter = new ReadOnlyFilter(dao);
    for (var r : RepositoryRecipes.list()) {
      when(dao.findByName(r.name())).thenReturn(repo(r.name(), r.type(), true));
      String prefix = r.format() == RepositoryFormat.DOCKER ? "/v2/" : "/packages/";
      String url = prefix + r.name() + "/foo";
      for (String method : new String[]{"GET", "HEAD"}) {
        assertTrue(filter.allowed(url, "/packages/", method), url);
      }
      for (String method : new String[]{"POST", "PUT", "DELETE", "PATCH", "TRACE"}) {
        assertFalse(filter.allowed(url, "/packages/", method), url);
      }
    }
    assertTrue(filter.allowed("/repository/npm-group/@org%2Fname", "/repository/", "GET"));
    assertTrue(filter.allowed("/repository/gitlfs-hosted/info/lfs/objects/batch", "/repository/", "POST"));
    assertFalse(filter.allowed("/repository/raw-hosted/info/lfs/objects/batch", "/repository/", "POST"));
  }

  @Test
  void onlyAllowKnownRoutes() {
    RepositoryDao dao = mock(RepositoryDao.class);
    when(dao.findByName("docker")).thenReturn(repo("docker-hosted", RepositoryType.HOSTED, true));
    when(dao.findByName("raw")).thenReturn(repo("raw-hosted", RepositoryType.HOSTED, true));
    when(dao.findByName("proxy")).thenReturn(repo("raw-proxy", RepositoryType.PROXY, true));
    when(dao.findByName("off")).thenReturn(repo("raw-hosted", RepositoryType.HOSTED, false));
    ReadOnlyFilter filter = new ReadOnlyFilter(dao);
    assertTrue(filter.allowed("/v2/", "/repository/", "GET"));
    assertTrue(filter.allowed("/v2/docker/dev/app/manifests/main", "/repository/", "GET"));
    assertTrue(filter.allowed("/repository/raw/hello", "/repository/", "GET"));
    assertTrue(filter.allowed("/service/rest/v1/docker/token", "/repository/", "GET"));
    for (String uri : new String[]{"/internal/repositories", "/v2/raw/...", "/repository/off/file",
        "/repository/proxy/%252e%252e/file", "/repository/docker/hello", "/repository/raw/../proxy/file",
        "/repository/raw/%2e%2e/proxy/file", "/repository/raw/hello;foo", "/actuator/env"}) {
      assertFalse(filter.allowed(uri, "/repository/", "GET"), uri);
    }
  }

  private Optional<RepositoryRecord> repo(String recipe, RepositoryType type, boolean online) {
    return Optional.of(new RepositoryRecord(1L, "repo", RepositoryRecipes.byName(recipe).orElseThrow().format(), type, recipe, online, 1L, null,
        null, null, null, null, true, Map.of()));
  }
}
