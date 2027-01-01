package com.github.klboke.kkrepo.server.routing.yum;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.protocol.yum.YumPaths;
import com.github.klboke.kkrepo.server.routing.LegacyRepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;
import com.github.klboke.kkrepo.server.yum.YumService;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.List;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

@Component
public final class YumProtocolHandler implements LegacyRepositoryProtocolHandler {
  private static final List<RepositoryProtocolRoute> ROUTES =
      RepositoryProtocolRoute.forFormat(RepositoryFormat.YUM, 0);

  private final YumService yum;
  private final RepositoryRouteSupport http;

  public YumProtocolHandler(YumService yum, RepositoryRouteSupport http) {
    this.yum = yum;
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
    String path = http.extractRepositoryPath(context.repositoryName(), request, true);
    return switch (context.method().name()) {
      case "GET", "HEAD" -> {
        boolean headOnly = HttpMethod.HEAD.equals(context.method());
        RepositoryResponse response = yum.get(runtime, path, headOnly);
        // dnf and yum resume an interrupted package download with a byte range.
        yield headOnly ? http.toHeadResponse(response, request)
            : http.toStreamingResponse(response, request, YumPaths.isRpm(path));
      }
      case "PUT" -> {
        try (InputStream body = request.getInputStream()) {
          var response = yum.put(runtime, path, body, context.contentType(),
              http.requestUserId(request), ClientAddress.from(request));
          yield ResponseEntity.status(response.status()).build();
        }
      }
      case "DELETE" -> ResponseEntity.status(yum.delete(runtime, path).status()).build();
      default -> throw new RepositoryExceptions.MethodNotAllowed(
          context.method() + " is not supported for " + runtime.format() + " repositories");
    };
  }
}
