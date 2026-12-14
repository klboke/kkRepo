package com.github.klboke.kkrepo.server.support;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/** Exercise a protocol handler in its own module, without loading the host dispatcher. */
public final class ProtocolRequests {
  public static final String BASE_URL = "http://localhost/repository/repo";

  private ProtocolRequests() {}

  public static RepositoryRouteSupport http() {
    return new RepositoryRouteSupport(new ForwardedHeaderPolicy(""), null);
  }

  public static RepositoryRuntime repository(RepositoryFormat format, RepositoryType type) {
    return new RepositoryRuntime(1L, "repo", format, type, "repo", true,
        1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());
  }

  public static RepositoryProtocolRequest request(RepositoryRuntime repo, HttpMethod method, String path) {
    var servlet = new MockHttpServletRequest(method.name(), "/repository/" + repo.name() + "/" + path);
    return new RepositoryProtocolRequest(repo, repo.name(), path, method, servlet, null, null);
  }

  public static MockHttpServletRequest servlet(RepositoryProtocolRequest request) {
    return (MockHttpServletRequest) request.servletRequest();
  }

  public static RepositoryResponse content(String text) {
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    return RepositoryResponse.ok(new ByteArrayInputStream(bytes), bytes.length, "application/json", null, null);
  }

  public static String body(ResponseEntity<?> response) throws IOException {
    var output = new ByteArrayOutputStream();
    ((StreamingResponseBody) response.getBody()).writeTo(output);
    return output.toString(StandardCharsets.UTF_8);
  }
}
