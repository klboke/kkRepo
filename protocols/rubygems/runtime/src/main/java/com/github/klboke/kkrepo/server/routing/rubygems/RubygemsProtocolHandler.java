package com.github.klboke.kkrepo.server.routing.rubygems;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.server.routing.LegacyRepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.rubygems.RubygemsService;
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
public final class RubygemsProtocolHandler implements LegacyRepositoryProtocolHandler {
  private static final List<RepositoryProtocolRoute> ROUTES =
      RepositoryProtocolRoute.forFormat(RepositoryFormat.RUBYGEMS, 0);

  private final RubygemsService rubygems;
  private final RepositoryRouteSupport http;

  public RubygemsProtocolHandler(RubygemsService rubygems, RepositoryRouteSupport http) {
    this.rubygems = rubygems;
    this.http = http;
  }

  @Override
  public Collection<RepositoryProtocolRoute> routes() {
    return ROUTES;
  }

  @Override
  public ResponseEntity<?> handle(RepositoryProtocolRequest context) throws IOException {
    RepositoryRuntime runtime = context.runtime();
    String name = context.repositoryName();
    HttpServletRequest request = context.servletRequest();
    return switch (context.method().name()) {
      case "GET", "HEAD" -> {
        boolean headOnly = HttpMethod.HEAD.equals(context.method());
        RepositoryResponse response = get(runtime, name, request, headOnly);
        yield headOnly ? http.toHeadResponse(response, request) : http.toStreamingResponse(response, request);
      }
      case "PUT" -> put(runtime, name, request, context.contentType());
      case "DELETE" -> {
        String raw = withQuery(http.extractRepositoryPath(name, request, true), request);
        yield ResponseEntity.status(rubygems.delete(runtime, raw).status()).build();
      }
      case "POST" -> post(runtime, name, request);
      default -> throw new RepositoryExceptions.MethodNotAllowed(
          context.method() + " is not supported for " + runtime.format() + " repositories");
    };
  }

  private RepositoryResponse get(
      RepositoryRuntime runtime,
      String name,
      HttpServletRequest request,
      boolean headOnly) {
    var directory = http.detectDirectory(name, request);
    if (directory != null && directory.path().isEmpty()) {
      return directory.needsRedirect()
          ? http.badRepositoryPath(headOnly)
          : http.repositoryInfo(runtime, request, "rubygems", headOnly);
    }
    String raw = withQuery(http.extractRepositoryPath(name, request, true), request);
    return rubygems.get(runtime, raw, headOnly);
  }

  private ResponseEntity<Void> put(
      RepositoryRuntime runtime, String name, HttpServletRequest request, String contentType)
      throws IOException {
    String userId = http.requestUserId(request);
    String raw = http.extractRepositoryPath(name, request, true);
    RepositoryResponse resp;
    try (InputStream body = request.getInputStream()) {
      resp = rubygems.put(runtime, raw, body, contentType, userId, ClientAddress.from(request));
    }
    return ResponseEntity.status(resp.status()).build();
  }

  private ResponseEntity<Void> post(
      RepositoryRuntime runtime, String name, HttpServletRequest request) {
    String raw = withQuery(http.extractRepositoryPath(name, request, true), request);
    String userId = http.requestUserId(request);
    if (raw.startsWith("api/v1/gems/yank")) {
      RepositoryResponse resp = rubygems.delete(runtime, raw);
      return ResponseEntity.status(resp.status()).build();
    }
    try (InputStream body = request.getInputStream()) {
      RepositoryResponse resp = rubygems.put(runtime, raw, body,
          request.getContentType(), userId, ClientAddress.from(request));
      return ResponseEntity.status(resp.status()).build();
    } catch (IOException e) {
      throw new IllegalStateException("Failed reading RubyGems request body", e);
    }
  }

  private static String withQuery(String path, HttpServletRequest request) {
    String query = request.getQueryString();
    return query == null || query.isBlank() ? path : path + "?" + query;
  }
}
