package com.github.klboke.kkrepo.server.routing.cargo;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.protocol.cargo.CargoPath;
import com.github.klboke.kkrepo.protocol.cargo.CargoPathParser;
import com.github.klboke.kkrepo.server.cargo.CargoExceptions;
import com.github.klboke.kkrepo.server.cargo.CargoGroupService;
import com.github.klboke.kkrepo.server.cargo.CargoHostedService;
import com.github.klboke.kkrepo.server.cargo.CargoProxyService;
import com.github.klboke.kkrepo.server.cargo.CargoSearchQuery;
import com.github.klboke.kkrepo.server.routing.LegacyRepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.List;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

@Component
public final class CargoProtocolHandler implements LegacyRepositoryProtocolHandler {
  private static final List<RepositoryProtocolRoute> ROUTES =
      RepositoryProtocolRoute.forFormat(RepositoryFormat.CARGO, 0);

  private final CargoPathParser parser = new CargoPathParser();
  private final CargoHostedService hosted;
  private final CargoProxyService proxy;
  private final CargoGroupService group;
  private final RepositoryRouteSupport http;

  public CargoProtocolHandler(
      CargoHostedService hosted, CargoProxyService proxy, CargoGroupService group,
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
        CargoPath path = path(context);
        RepositoryResponse resp = read(
            runtime, path, http.repositoryBaseUrl(request, runtime.name()), cargoSearchQuery(request), headOnly);
        yield headOnly ? http.toHeadResponse(resp, request) : http.toStreamingResponse(resp, request);
      }
      case "PUT" -> put(runtime, path(context), request);
      case "DELETE" -> delete(runtime, path(context));
      default -> throw new RepositoryExceptions.MethodNotAllowed(
          context.method() + " is not supported for " + runtime.format() + " repositories");
    };
  }

  private CargoPath path(RepositoryProtocolRequest context) {
    return parser.parse(http.extractRepositoryPath(context.repositoryName(), context.servletRequest(), true));
  }

  private ResponseEntity<byte[]> put(RepositoryRuntime runtime, CargoPath path, HttpServletRequest request)
      throws IOException {
    String userId = http.requestUserId(request);
    RepositoryResponse resp;
    if (path.kind() == CargoPath.Kind.PUBLISH) {
      try (InputStream body = request.getInputStream()) {
        resp = hosted.publish(runtime, body, userId, ClientAddress.from(request));
      }
    } else if (path.kind() == CargoPath.Kind.UNYANK) {
      resp = hosted.yank(runtime, path.crateName(), path.version(), false);
    } else {
      throw new CargoExceptions.MethodNotAllowed("Unsupported Cargo PUT path: " + path.rawPath());
    }
    return http.toByteArrayResponse(resp);
  }

  private ResponseEntity<byte[]> delete(RepositoryRuntime runtime, CargoPath path) throws IOException {
    if (path.kind() != CargoPath.Kind.YANK) {
      throw new CargoExceptions.MethodNotAllowed("Unsupported Cargo DELETE path: " + path.rawPath());
    }
    RepositoryResponse resp = hosted.yank(runtime, path.crateName(), path.version(), true);
    return http.toByteArrayResponse(resp);
  }

  private RepositoryResponse read(
      RepositoryRuntime runtime,
      CargoPath path,
      String baseUrl,
      CargoSearchQuery search,
      boolean headOnly) {
    return switch (runtime.type()) {
      case HOSTED -> hosted.get(runtime, path, baseUrl, search, headOnly);
      case PROXY -> proxy.get(runtime, path, baseUrl, search, headOnly);
      case GROUP -> group.get(runtime, path, baseUrl, search, headOnly);
    };
  }

  private CargoSearchQuery cargoSearchQuery(HttpServletRequest request) {
    int perPage = Math.min(
        http.positiveIntParameter(request, "per_page", CargoSearchQuery.DEFAULT_PER_PAGE),
        CargoSearchQuery.MAX_PER_PAGE);
    int page = http.positiveIntParameter(request, "page", 1);
    return new CargoSearchQuery(request.getParameter("q"), perPage, page);
  }
}
