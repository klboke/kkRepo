package com.github.klboke.kkrepo.server.routing.conan;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.server.conan.ConanService;
import com.github.klboke.kkrepo.server.routing.LegacyRepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.List;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

@Component
public final class ConanProtocolHandler implements LegacyRepositoryProtocolHandler {
  private static final List<RepositoryProtocolRoute> ROUTES =
      RepositoryProtocolRoute.forFormat(RepositoryFormat.CONAN, 0);

  private final ConanService conan;
  private final RepositoryRouteSupport http;

  public ConanProtocolHandler(ConanService conan, RepositoryRouteSupport http) {
    this.conan = conan;
    this.http = http;
  }

  @Override
  public Collection<RepositoryProtocolRoute> routes() {
    return ROUTES;
  }

  @Override
  public ResponseEntity<?> handle(RepositoryProtocolRequest context) throws IOException {
    var runtime = context.runtime();
    var request = context.servletRequest();
    return switch (context.method().name()) {
      case "GET", "HEAD" -> {
        boolean headOnly = HttpMethod.HEAD.equals(context.method());
        String raw = http.extractRepositoryPath(context.repositoryName(), request, true);
        RepositoryResponse response = conan().get(
            runtime, raw, request.getQueryString(), headOnly, subject(request));
        if (headOnly) yield http.toHeadResponse(response, request);
        boolean packageResponse = raw.endsWith("/conan_package.tgz")
            || raw.endsWith("/conan_package.txz")
            || raw.endsWith("/conan_package.tzst");
        yield http.toStreamingResponse(response, request, packageResponse);
      }
      case "PUT" -> {
        String raw = http.extractRepositoryPath(context.repositoryName(), request, true);
        RepositoryResponse response;
        try (InputStream body = request.getInputStream()) {
          response = conan().put(
              runtime, raw, body, request.getContentLengthLong(), context.contentType(),
              request.getHeader("X-Checksum-Sha1"), request.getHeader("X-Checksum-Deploy") != null,
              subject(request), ClientAddress.from(request));
        }
        yield ResponseEntity.status(response.status()).build();
      }
      case "DELETE" -> {
        String raw = http.extractRepositoryPath(context.repositoryName(), request, true);
        yield ResponseEntity.status(conan().delete(runtime, raw).status()).build();
      }
      case "POST" -> throw new RepositoryExceptions.MethodNotAllowed(
          "POST is not supported for " + runtime.format() + " repositories");
      default -> throw new RepositoryExceptions.MethodNotAllowed(
          "Unsupported repository HTTP method: " + context.method());
    };
  }

  private static AuthenticatedSubject subject(HttpServletRequest request) {
    Object value = request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE);
    return value instanceof AuthenticatedSubject subject ? subject : null;
  }

  private ConanService conan() {
    if (conan == null) {
      throw new IllegalStateException("Conan repository service is unavailable");
    }
    return conan;
  }
}
