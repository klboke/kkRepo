package com.github.klboke.kkrepo.server.routing.conda;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.server.conda.CondaService;
import com.github.klboke.kkrepo.server.routing.LegacyRepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.List;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

@Component
public final class CondaProtocolHandler implements LegacyRepositoryProtocolHandler {
  private static final List<RepositoryProtocolRoute> ROUTES =
      RepositoryProtocolRoute.forFormat(RepositoryFormat.CONDA, 0);

  private final CondaService conda;
  private final RepositoryRouteSupport http;

  public CondaProtocolHandler(CondaService conda, RepositoryRouteSupport http) {
    this.conda = conda;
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
        RepositoryResponse response = conda().get(runtime, raw, headOnly);
        if (headOnly) yield http.toHeadResponse(response, request);
        boolean packageResponse = raw.endsWith(".conda") || raw.endsWith(".tar.bz2");
        yield http.toStreamingResponse(response, request, packageResponse);
      }
      case "PUT" -> {
        String userId = http.requestUserId(request);
        String raw = http.extractRepositoryPath(context.repositoryName(), request, true);
        RepositoryResponse response;
        try (InputStream body = request.getInputStream()) {
          response = conda().put(
              runtime, raw, body, context.contentType(), userId, ClientAddress.from(request));
        }
        yield ResponseEntity.status(response.status()).build();
      }
      case "DELETE" -> {
        String raw = http.extractRepositoryPath(context.repositoryName(), request, true);
        yield ResponseEntity.status(conda().delete(runtime, raw).status()).build();
      }
      case "POST" -> throw new RepositoryExceptions.MethodNotAllowed(
          "POST is not supported for " + runtime.format() + " repositories");
      default -> throw new RepositoryExceptions.MethodNotAllowed(
          "Unsupported repository HTTP method: " + context.method());
    };
  }

  private CondaService conda() {
    if (conda == null) {
      throw new IllegalStateException("Conda repository service is unavailable");
    }
    return conda;
  }
}
