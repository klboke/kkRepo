package com.github.klboke.kkrepo.server.routing.go;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.server.goartifact.GoGroupService;
import com.github.klboke.kkrepo.server.goartifact.GoHostedService;
import com.github.klboke.kkrepo.server.goartifact.GoProxyService;
import com.github.klboke.kkrepo.server.routing.LegacyRepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.List;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

@Component
public final class GoProtocolHandler implements LegacyRepositoryProtocolHandler {
  private static final List<RepositoryProtocolRoute> ROUTES =
      RepositoryProtocolRoute.forFormat(RepositoryFormat.GO, 0);

  private final GoHostedService hosted;
  private final GoProxyService proxy;
  private final GoGroupService group;
  private final RepositoryRouteSupport http;

  public GoProtocolHandler(
      GoHostedService hosted,
      GoProxyService proxy,
      GoGroupService group,
      RepositoryRouteSupport http) {
    this.hosted = hosted;
    this.proxy = proxy;
    this.group = group;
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
        RepositoryResponse response = raw.isBlank()
            ? http.repositoryInfo(runtime, request, "go", headOnly)
            : read(runtime, raw, headOnly);
        yield headOnly ? http.toHeadResponse(response, request) : http.toStreamingResponse(response, request);
      }
      case "PUT" -> {
        String raw = http.extractRepositoryPath(context.repositoryName(), request, true);
        try (InputStream body = request.getInputStream()) {
          hosted().publish(runtime, raw, body, http.requestUserId(request), ClientAddress.from(request));
        }
        yield ResponseEntity.status(RepositoryResponse.created().status()).build();
      }
      default -> throw new RepositoryExceptions.MethodNotAllowed(
          context.method() + " is not supported for " + runtime.format() + " repositories");
    };
  }

  private RepositoryResponse read(RepositoryRuntime runtime, String rawPath, boolean headOnly) {
    return switch (runtime.type()) {
      case HOSTED -> hosted().get(runtime, rawPath, headOnly);
      case PROXY -> proxy.get(runtime, rawPath, headOnly);
      case GROUP -> group.get(runtime, rawPath, headOnly);
    };
  }

  private GoHostedService hosted() {
    if (hosted == null) {
      throw new IllegalStateException("Go hosted service is not available");
    }
    return hosted;
  }
}
