package com.github.klboke.kkrepo.server.routing.helm;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.server.helm.HelmGroupService;
import com.github.klboke.kkrepo.server.helm.HelmHostedService;
import com.github.klboke.kkrepo.server.helm.HelmProxyService;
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
public final class HelmProtocolHandler implements LegacyRepositoryProtocolHandler {
  private static final List<RepositoryProtocolRoute> ROUTES =
      RepositoryProtocolRoute.forFormat(RepositoryFormat.HELM, 0);

  private final HelmHostedService hosted;
  private final HelmProxyService proxy;
  private final HelmGroupService group;
  private final RepositoryRouteSupport http;

  public HelmProtocolHandler(HelmHostedService hosted, HelmProxyService proxy,
      HelmGroupService group, RepositoryRouteSupport http) {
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
    String path = http.extractRepositoryPath(context.repositoryName(), request, true);
    return switch (context.method().name()) {
      case "GET", "HEAD" -> {
        boolean headOnly = HttpMethod.HEAD.equals(context.method());
        RepositoryResponse response = path.isBlank()
            ? http.repositoryInfo(runtime, request, "helm", headOnly)
            : switch (runtime.type()) {
              case HOSTED -> hosted.get(runtime, path, headOnly);
              case PROXY -> proxy.get(runtime, path, headOnly);
              case GROUP -> group.get(runtime, path, headOnly);
            };
        yield headOnly ? http.toHeadResponse(response, request) : http.toStreamingResponse(response, request);
      }
      case "PUT" -> {
        try (InputStream body = request.getInputStream()) {
          var response = hosted.put(runtime, path, body, context.contentType(),
              http.requestUserId(request), ClientAddress.from(request));
          yield ResponseEntity.status(response.status()).build();
        }
      }
      case "DELETE" -> ResponseEntity.status(hosted.delete(runtime, path).status()).build();
      case "POST" -> throw new RepositoryExceptions.MethodNotAllowed("Unsupported Helm POST path: " + path);
      default -> throw new RepositoryExceptions.MethodNotAllowed(
          context.method() + " is not supported for " + runtime.format() + " repositories");
    };
  }
}
