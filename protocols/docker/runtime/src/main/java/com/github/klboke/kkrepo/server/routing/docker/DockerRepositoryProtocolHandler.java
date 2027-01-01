package com.github.klboke.kkrepo.server.routing.docker;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.server.routing.LegacyRepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import java.util.Collection;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

/** Compatibility responses for Docker repositories under the generic repository URL.
 * Registry operations are served separately under /v2.
 */
@Component
public final class DockerRepositoryProtocolHandler implements LegacyRepositoryProtocolHandler {
  private static final List<RepositoryProtocolRoute> ROUTES =
      RepositoryProtocolRoute.forFormat(RepositoryFormat.DOCKER, 1_000);

  private final RepositoryRouteSupport http;

  public DockerRepositoryProtocolHandler(RepositoryRouteSupport http) {
    this.http = http;
  }

  @Override
  public Collection<RepositoryProtocolRoute> routes() {
    return ROUTES;
  }

  @Override
  public ResponseEntity<?> handle(RepositoryProtocolRequest context) {
    return switch (context.method().name()) {
      case "GET", "HEAD" -> {
        var directory = http.detectDirectory(context.repositoryName(), context.servletRequest());
        if (directory == null) {
          throw new RepositoryExceptions.NotFoundException(
              "Repository is not Maven format: " + context.repositoryName());
        }
        // The legacy generic URL renders this label even for a Docker directory.
        yield http.directoryResponse(context, directory, "maven2");
      }
      case "PUT", "DELETE", "POST" -> throw new RepositoryExceptions.MethodNotAllowed(
          context.method() + " is not supported for " + context.runtime().format() + " repositories");
      default -> throw new RepositoryExceptions.MethodNotAllowed(
          "Unsupported repository HTTP method: " + context.method());
    };
  }
}
