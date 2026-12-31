package com.github.klboke.kkrepo.server.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockServletContext;

class ApplicationUrlsTest {
  private final ForwardedHeaderPolicy headers = new ForwardedHeaderPolicy("10.0.0.1");

  @Test
  void usesOnlyTheMountAndRepositoryPrefixOfTheCurrentRequest() {
    var servlet = new MockServletContext();
    new RepositoryUrlPrefix("/artifacts/content").onStartup(servlet);
    var request = new MockHttpServletRequest(servlet);
    request.setContextPath("/team/kkrepo");
    request.setServerName("backend");
    request.setServerPort(8080);
    request.addHeader("X-Forwarded-Host", "repo.example");
    request.addHeader("X-Forwarded-Proto", "https");
    request.addHeader("X-Forwarded-Prefix", "/ignored");
    assertEquals("/team/kkrepo/browse/?q=a%2Bb#item",
        ApplicationUrls.path(request, "/browse/?q=a%2Bb#item"));
    assertEquals("http://backend:8080/team/kkrepo/artifacts/content/raw",
        ApplicationUrls.repositoryUrl(request, headers, "raw"));
    request.setRemoteAddr("10.0.0.1");
    assertEquals("https://repo.example/team/kkrepo/artifacts/content/raw",
        ApplicationUrls.repositoryUrl(request, headers, "raw"));
    assertEquals("https://repo.example/team/kkrepo/service/rest/v1/docker/token",
        ApplicationUrls.absolute(request, headers, "/service/rest/v1/docker/token"));
    assertEquals("/repository/raw", ApplicationUrls.repositoryPath(new MockHttpServletRequest(), "raw"));
  }

  @Test
  void catalogPathsWithoutARequestUseTheOwningApplication() {
    var first = new MockServletContext();
    first.setContextPath("/tools/kkrepo");
    new RepositoryUrlPrefix("/packages").onStartup(first);
    var second = new MockServletContext();
    new RepositoryUrlPrefix("/r").onStartup(second);

    assertEquals("/tools/kkrepo/packages/raw", ApplicationUrls.repositoryPath("raw", first));
    assertEquals("/r/raw", ApplicationUrls.repositoryPath("raw", second));
    assertEquals("/repository/raw", ApplicationUrls.repositoryPath("raw"));
  }

  @Test
  void aMountCanHaveTheSameNameAsTheFirstRouteSegment() {
    var request = new MockHttpServletRequest();
    request.setContextPath("/admin");
    assertEquals("/admin/admin/", ApplicationUrls.path(request, "/admin/"));
    assertEquals("/admin/", ApplicationUrls.path(null, "/admin/"));
  }
}
