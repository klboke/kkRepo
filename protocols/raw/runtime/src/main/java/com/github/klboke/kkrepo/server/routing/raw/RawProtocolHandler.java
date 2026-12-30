package com.github.klboke.kkrepo.server.routing.raw;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.server.raw.RawGroupService;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.raw.RawProxyService;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;
import com.github.klboke.kkrepo.staging.ContentView;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.List;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

@Component
public final class RawProtocolHandler implements RepositoryProtocolHandler {
  private static final List<RepositoryProtocolRoute> ROUTES =
      RepositoryProtocolRoute.forFormat(RepositoryFormat.RAW, 0);

  private final RawHostedService hosted;
  private final RawProxyService proxy;
  private final RawGroupService group;
  private final RepositoryRouteSupport http;

  public RawProtocolHandler(RawHostedService hosted, RawProxyService proxy,
      RawGroupService group, RepositoryRouteSupport http) {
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
    RepositoryRuntime runtime = context.runtime();
    HttpServletRequest request = context.servletRequest();
    String name = context.repositoryName();
    return switch (context.method().name()) {
      case "GET", "HEAD" -> {
        boolean headOnly = HttpMethod.HEAD.equals(context.method());
        String path = http.extractRepositoryPath(name, request, true);
        RepositoryResponse response = path.isBlank() && !request.getRequestURI().endsWith("/")
            ? http.badRepositoryPath(headOnly)
            : get(runtime, path, headOnly, ContentView.of(request));
        yield headOnly ? http.toHeadResponse(response, request) : http.toStreamingResponse(response, request);
      }
      case "PUT" -> {
        String path = http.extractRepositoryPath(name, request, true);
        try (InputStream body = request.getInputStream()) {
          var response = hosted.put(runtime, path, body, context.contentType(),
              http.requestUserId(request), ClientAddress.from(request));
          yield ResponseEntity.status(response.status()).build();
        }
      }
      case "DELETE" -> {
        String path = http.extractRepositoryPath(name, request, true);
        yield ResponseEntity.status(hosted.delete(runtime, path).status()).build();
      }
      default -> throw new RepositoryExceptions.MethodNotAllowed(
          context.method() + " is not supported for " + runtime.format() + " repositories");
    };
  }

  private RepositoryResponse get(
      RepositoryRuntime runtime, String path, boolean headOnly, ContentView view) {
    return switch (runtime.type()) {
      case HOSTED -> hosted.get(runtime, path, headOnly, view);
      case PROXY -> proxy.get(runtime, path, headOnly);
      case GROUP -> group.get(runtime, path, headOnly);
    };
  }
}
