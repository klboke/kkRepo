package com.github.klboke.kkrepo.server.routing.maven;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.http.UriPathDecoder;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPath;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPathParser;
import com.github.klboke.kkrepo.server.config.RepositoryUrlPrefix;
import com.github.klboke.kkrepo.server.maven.MavenGroupService;
import com.github.klboke.kkrepo.server.maven.MavenHostedService;
import com.github.klboke.kkrepo.server.maven.MavenProxyService;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRequestAttributes;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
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
public final class MavenProtocolHandler implements RepositoryProtocolHandler {
  private static final List<RepositoryProtocolRoute> ROUTES =
      RepositoryProtocolRoute.forFormat(RepositoryFormat.MAVEN2, 1_000);

  private final MavenHostedService hosted;
  private final MavenProxyService proxy;
  private final MavenGroupService group;
  private final RepositoryRouteSupport http;
  private final MavenPathParser parser = new MavenPathParser();

  public MavenProtocolHandler(
      MavenHostedService hosted, MavenProxyService proxy, MavenGroupService group,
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
    String name = context.repositoryName();
    return switch (context.method().name()) {
      case "GET", "HEAD" -> {
        var directory = http.detectDirectory(name, request);
        if (directory != null) yield http.directoryResponse(context, directory, "maven2");
        MavenPath path = parsePath(name, request);
        boolean headOnly = HttpMethod.HEAD.equals(context.method());
        RepositoryResponse response = switch (runtime.type()) {
          case HOSTED -> hosted.get(runtime, path, headOnly, ContentView.of(request));
          case PROXY -> proxy.get(runtime, path, headOnly);
          case GROUP -> group.get(runtime, path, headOnly);
        };
        yield headOnly ? http.toHeadResponse(response, request)
            : http.toStreamingResponse(response, request, !parser.isRepositoryMetadata(path));
      }
      case "PUT" -> {
        String userId = http.requestUserId(request);
        MavenPath path = parsePath(name, request);
        RepositoryResponse response;
        try (InputStream body = request.getInputStream()) {
          response = hosted.put(runtime, path, body, context.contentType(), userId, ClientAddress.from(request));
        }
        yield ResponseEntity.status(response.status()).build();
      }
      case "DELETE" -> ResponseEntity.status(hosted.delete(runtime, parsePath(name, request)).status()).build();
      case "POST" -> throw new RepositoryExceptions.MethodNotAllowed(
          "POST is not supported for " + runtime.format() + " repositories");
      default -> throw new RepositoryExceptions.MethodNotAllowed(
          "Unsupported repository HTTP method: " + context.method());
    };
  }

  private MavenPath parsePath(String name, HttpServletRequest request) {
    // RepositorySecurityFilter decodes the path once, like Nexus, so `+` and `%2B` name the same
    // asset; decoding it again here would turn `%252B` into `+`.
    Object normalized = request.getAttribute(RepositoryRequestAttributes.NORMALIZED_REPOSITORY_PATH);
    if (normalized instanceof String path) {
      if (path.isEmpty()) {
        throw new RepositoryExceptions.NotFoundException("Missing path");
      }
      return parser.parsePath(path);
    }
    String uri = request.getRequestURI();
    String prefix = RepositoryUrlPrefix.path(request) + name + "/";
    int idx = uri.indexOf(prefix);
    if (idx < 0) {
      throw new RepositoryExceptions.NotFoundException("Bad maven URL: " + uri);
    }
    String rest = uri.substring(idx + prefix.length());
    if (rest.isEmpty()) {
      throw new RepositoryExceptions.NotFoundException("Missing path");
    }
    String decoded;
    try {
      decoded = UriPathDecoder.decodePath(rest);
    } catch (IllegalArgumentException e) {
      throw new RepositoryExceptions.BadRequestException(e.getMessage());
    }
    return parser.parsePath(decoded);
  }
}
