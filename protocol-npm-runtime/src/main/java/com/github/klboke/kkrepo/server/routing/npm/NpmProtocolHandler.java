package com.github.klboke.kkrepo.server.routing.npm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.protocol.npm.NpmPath;
import com.github.klboke.kkrepo.protocol.npm.NpmPathParser;
import com.github.klboke.kkrepo.protocol.npm.NpmTokenPaths;
import com.github.klboke.kkrepo.server.config.RepositoryUrlPrefix;
import com.github.klboke.kkrepo.server.npm.NpmExceptions;
import com.github.klboke.kkrepo.server.npm.NpmGroupService;
import com.github.klboke.kkrepo.server.npm.NpmHostedService;
import com.github.klboke.kkrepo.server.npm.NpmPackumentVariant;
import com.github.klboke.kkrepo.server.npm.NpmProxyService;
import com.github.klboke.kkrepo.server.npm.NpmSearchService;
import com.github.klboke.kkrepo.server.npm.NpmTokenOperations;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRequestAttributes;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;
import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

@Component
public final class NpmProtocolHandler implements RepositoryProtocolHandler {
  private static final List<RepositoryProtocolRoute> ROUTES =
      RepositoryProtocolRoute.forFormat(RepositoryFormat.NPM, 0);

  private final NpmPathParser parser = new NpmPathParser();
  private final NpmHostedService hosted;
  private final NpmProxyService proxy;
  private final NpmGroupService group;
  private final NpmSearchService search;
  private final NpmTokenOperations tokens;
  private final ObjectMapper objectMapper;
  private final RepositoryRouteSupport http;

  public NpmProtocolHandler(
      NpmHostedService hosted, NpmProxyService proxy, NpmGroupService group,
      NpmSearchService search, NpmTokenOperations tokens, ObjectMapper objectMapper,
      RepositoryRouteSupport http) {
    this.hosted = hosted;
    this.proxy = proxy;
    this.group = group;
    this.search = search;
    this.tokens = tokens;
    this.objectMapper = objectMapper;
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
    String rawPath = extractRepositoryPath(context.repositoryName(), request);
    return switch (context.method().name()) {
      case "GET", "HEAD" -> {
        boolean headOnly = HttpMethod.HEAD.equals(context.method());
        var response = read(runtime, parser.parse(rawPath), request, headOnly);
        yield headOnly ? http.toHeadResponse(response, request) : http.toStreamingResponse(response, request);
      }
      case "PUT" -> put(runtime, rawPath, request);
      case "DELETE" -> delete(runtime, rawPath, request);
      case "POST" -> post(parser.parse(rawPath));
      default -> throw new RepositoryExceptions.MethodNotAllowed(
          context.method() + " is not supported for " + runtime.format() + " repositories");
    };
  }

  private ResponseEntity<?> put(RepositoryRuntime runtime, String rawPath, HttpServletRequest request)
      throws IOException {
    String userId = http.requestUserId(request);
    if (NpmTokenPaths.isLoginPath(rawPath)) {
      try (InputStream body = request.getInputStream()) {
        return http.toByteArrayResponse(tokens.login(body));
      }
    }
    NpmPath path = parser.parse(rawPath);
    RepositoryResponse resp;
    try (InputStream body = request.getInputStream()) {
      resp = switch (path.kind()) {
        case PACKAGE_ROOT -> hosted.putPackage(runtime, path.packageId(), path.revision(),
            body, userId, ClientAddress.from(request));
        case DIST_TAG -> hosted.putDistTag(runtime, path.packageId(), path.tag(),
            body, userId, ClientAddress.from(request));
        default -> throw new NpmExceptions.MethodNotAllowed("Unsupported npm PUT path: " + path.rawPath());
      };
    }
    return http.toStreamingResponse(resp);
  }

  private ResponseEntity<?> delete(RepositoryRuntime runtime, String rawPath, HttpServletRequest request)
      throws IOException {
    if (NpmTokenPaths.isLogoutPath(rawPath)) {
      return http.toByteArrayResponse(tokens.logout(request));
    }
    NpmPath path = parser.parse(rawPath);
    String userId = http.requestUserId(request);
    RepositoryResponse resp = switch (path.kind()) {
      case PACKAGE_ROOT -> hosted.deletePackage(runtime, path.packageId(), path.revision());
      case TARBALL -> hosted.deleteTarball(runtime, path.packageId(), path.tarballName(), path.revision());
      case DIST_TAG -> hosted.deleteDistTag(runtime, path.packageId(), path.tag(), userId, ClientAddress.from(request));
      default -> throw new NpmExceptions.MethodNotAllowed("Unsupported npm DELETE path: " + path.rawPath());
    };
    return http.toStreamingResponse(resp);
  }

  private ResponseEntity<?> post(NpmPath path) {
    if (path.kind() == NpmPath.Kind.ADVISORIES_BULK) {
      return ResponseEntity.ok()
          .contentType(MediaType.APPLICATION_JSON)
          .body(Map.of());
    }
    if (path.kind() == NpmPath.Kind.AUDIT || path.kind() == NpmPath.Kind.AUDIT_QUICK) {
      return ResponseEntity.ok()
          .contentType(MediaType.APPLICATION_JSON)
          .body(emptyNpmAuditReport());
    }
    throw new NpmExceptions.MethodNotAllowed("Unsupported npm POST path: " + path.rawPath());
  }

  private Map<String, Object> emptyNpmAuditReport() {
    Map<String, Integer> severities = Map.of(
        "info", 0,
        "low", 0,
        "moderate", 0,
        "high", 0,
        "critical", 0);
    return Map.of(
        "actions", List.of(),
        "advisories", Map.of(),
        "muted", List.of(),
        "metadata", Map.of(
            "vulnerabilities", severities,
            "dependencies", 0,
            "devDependencies", 0,
            "optionalDependencies", 0,
            "totalDependencies", 0));
  }

  private RepositoryResponse read(
      RepositoryRuntime runtime,
      NpmPath path,
      HttpServletRequest request,
      boolean headOnly) {
    return switch (path.kind()) {
      case REPOSITORY_ROOT -> http.repositoryInfo(runtime, request, "npm", headOnly);
      case PING -> npmJson(Map.of(), headOnly);
      case WHOAMI -> npmJson(Map.of("username", http.requestUserId(request)), headOnly);
      case SEARCH_V1 -> npmJson(search.search(runtime, request.getParameter("text"),
          http.positiveIntParameter(request, "size", 20),
          http.repositoryBaseUrl(request, runtime.name())), headOnly);
      case SEARCH_INDEX -> npmJson(search.legacyIndex(runtime), headOnly);
      case PACKAGE_ROOT, PACKAGE_VERSION, TARBALL, DIST_TAGS -> {
        String base = http.repositoryBaseUrl(request, runtime.name());
        var variant = NpmPackumentVariant.fromAccept(request.getHeader(HttpHeaders.ACCEPT));
        yield switch (runtime.type()) {
          case HOSTED -> hosted.get(runtime, path, base, headOnly, variant);
          case PROXY -> proxy.get(runtime, path, base, headOnly, variant);
          case GROUP -> group.get(runtime, path, base, headOnly, variant);
        };
      }
      default -> throw new NpmExceptions.NpmNotFoundException(path.rawPath());
    };
  }

  private RepositoryResponse npmJson(Object value, boolean headOnly) {
    byte[] bytes;
    try {
      bytes = objectMapper.writeValueAsBytes(value);
    } catch (IOException e) {
      throw new IllegalStateException("Failed to serialize npm JSON", e);
    }
    if (headOnly) {
      return RepositoryResponse.noBody(200, bytes.length, "application/json", null, null);
    }
    return RepositoryResponse.ok(new ByteArrayInputStream(bytes), bytes.length, "application/json", null, null);
  }

  private String extractRepositoryPath(String name, HttpServletRequest request) {
    Object normalized = request.getAttribute(RepositoryRequestAttributes.NORMALIZED_REPOSITORY_PATH);
    if (normalized instanceof String path) return path;
    String uri = request.getRequestURI();
    String base = request.getContextPath() + RepositoryUrlPrefix.path(request) + name;
    if (uri.equals(base)) {
      return "";
    }
    String prefix = base + "/";
    int idx = uri.indexOf(prefix);
    if (idx < 0) {
      throw new NpmExceptions.NpmNotFoundException("Bad npm URL: " + uri);
    }
    return uri.substring(idx + prefix.length());
  }
}
