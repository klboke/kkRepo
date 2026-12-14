package com.github.klboke.kkrepo.server.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import com.github.klboke.kkrepo.server.security.RepositorySecurityFilter;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;

class RepositoryRouteSupportTest {
  private final RepositoryRouteSupport http = new RepositoryRouteSupport(new ForwardedHeaderPolicy(""), null);

  @Test
  void malformedOrMissingPathsNeverSelectADifferentRepository() {
    for (String uri : new String[] {"/repository/a", "/repository/a/", "/repository/ab/file"}) {
      var request = new MockHttpServletRequest("GET", uri);
      assertThrows(RepositoryExceptions.NotFoundException.class, () -> http.extractRepositoryPath("a", request, false));
    }
    var normalized = new MockHttpServletRequest("GET", "/repository/a/original");
    normalized.setAttribute(RepositorySecurityFilter.NORMALIZED_REPOSITORY_PATH_ATTRIBUTE, "normalized");
    assertEquals("normalized", http.extractRepositoryPath("a", normalized, false));
  }

  @Test
  void headPreservesOpaqueContentTypeAndNotModifiedHasNoEntity() {
    var request = new MockHttpServletRequest("HEAD", "/repository/a/file");
    var response = RepositoryResponse.noBody(200, 123, "custom-type", null, null);
    var head = http.toHeadResponse(response, request);
    assertEquals("custom-type", head.getHeaders().getFirst(HttpHeaders.CONTENT_TYPE));
    assertEquals(123, head.getHeaders().getContentLength());
    var cached = http.toHeadResponse(RepositoryResponse.notModified("v1", null), request);
    assertEquals(304, cached.getStatusCode().value());
    assertNull(cached.getBody());
  }
}
