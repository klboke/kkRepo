package com.github.klboke.kkrepo.server.routing.builtin;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPath;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPathParser;
import com.github.klboke.kkrepo.server.conan.ConanService;
import com.github.klboke.kkrepo.server.config.RepositoryUrlPrefix;
import com.github.klboke.kkrepo.server.maven.MavenGroupService;
import com.github.klboke.kkrepo.server.maven.MavenHostedService;
import com.github.klboke.kkrepo.server.maven.MavenProxyService;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * Compatibility catch-all for protocol paths not yet owned by a focused route handler.
 *
 * <p>The dispatcher supplies one immutable repository runtime snapshot. New routes should be
 * implemented as focused handlers so this class can shrink as protocol runtimes move to their
 * owning modules.
 */
@Component
public class BuiltinRepositoryProtocolHandler implements RepositoryProtocolHandler {
  private static final List<RepositoryProtocolRoute> ROUTES =
      Arrays.stream(RepositoryFormat.values())
          .filter(format -> switch (format) {
            case RAW, NUGET, RUBYGEMS, HUGGINGFACE, HELM, YUM, PYPI, GITLFS, OHPM,
                NPM, CARGO, PUB, COMPOSER, GO, TERRAFORM, SWIFT, CONDA, ANSIBLEGALAXY,
                APT, ALPINE, R -> false;
            default -> true;
          })
          .flatMap(format -> RepositoryProtocolRoute.forFormat(format, 1_000).stream())
          .toList();

  private final MavenHostedService hosted;
  private final MavenProxyService proxy;
  private final MavenGroupService group;
  private ConanService conan;
  private final RepositoryRouteSupport http;
  private final MavenPathParser parser = new MavenPathParser();

  @Autowired(required = false)
  public void setConanService(ConanService conan) {
    this.conan = conan;
  }

  @Autowired
  public BuiltinRepositoryProtocolHandler(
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
  public ResponseEntity<?> handle(RepositoryProtocolRequest request)
      throws IOException, ServletException {
    return switch (request.method().name()) {
      case "GET" -> get(request.runtime(), request.repositoryName(), request.servletRequest());
      case "HEAD" -> head(request.runtime(), request.repositoryName(), request.servletRequest());
      case "PUT" -> put(
          request.runtime(), request.repositoryName(), request.servletRequest(), request.contentType());
      case "DELETE" -> delete(
          request.runtime(), request.repositoryName(), request.servletRequest());
      case "POST" -> throw new RepositoryExceptions.MethodNotAllowed(
          "POST is not supported for " + request.runtime().format() + " repositories");
      default -> throw new RepositoryExceptions.MethodNotAllowed(
          "Unsupported repository HTTP method: " + request.method());
    };
  }

  private ResponseEntity<StreamingResponseBody> get(
      RepositoryRuntime runtime, String name, HttpServletRequest request) {
    return serveBody(runtime, name, request, false);
  }

  private ResponseEntity<Void> head(
      RepositoryRuntime runtime, String name, HttpServletRequest request) {
    if (runtime.format() == RepositoryFormat.CONAN) {
      String raw = http.extractRepositoryPath(name, request, true);
      return http.toHeadResponse(conan().get(
          runtime, raw, request.getQueryString(), true, requestAuthenticatedSubject(request)),
          request);
    }
    var dir = http.detectDirectory(name, request);
    if (dir != null) {
      RepositoryResponse resp = dir.needsRedirect()
          ? http.badRepositoryPath(true)
          : mavenRepositoryInfo(runtime, request, true);
      return http.toHeadResponse(resp, request);
    }
    RuntimeAndPath rp = resolve(runtime, name, request);
    RepositoryResponse resp = dispatchGet(rp, true);
    return http.toHeadResponse(resp, request);
  }

  private ResponseEntity<?> put(
      RepositoryRuntime runtime,
      String name,
      HttpServletRequest request,
      String contentType)
      throws IOException, ServletException {
    String userId = http.requestUserId(request);
    if (runtime.format() == RepositoryFormat.CONAN) {
      String raw = http.extractRepositoryPath(name, request, true);
      RepositoryResponse response;
      try (InputStream body = request.getInputStream()) {
        response = conan().put(
            runtime,
            raw,
            body,
            request.getContentLengthLong(),
            contentType,
            request.getHeader("X-Checksum-Sha1"),
            request.getHeader("X-Checksum-Deploy") != null,
            requestAuthenticatedSubject(request),
            ClientAddress.from(request));
      }
      return ResponseEntity.status(response.status()).build();
    }
    if (runtime.format() != RepositoryFormat.MAVEN2) {
      throw new RepositoryExceptions.MethodNotAllowed("PUT is not supported for " + runtime.format() + " repositories");
    }
    RuntimeAndPath rp = resolve(runtime, name, request);
    RepositoryResponse resp;
    try (InputStream body = request.getInputStream()) {
      resp = hosted.put(rp.runtime(), rp.path(), body, contentType,
          userId, ClientAddress.from(request));
    }
    return ResponseEntity.status(resp.status()).build();
  }

  private ResponseEntity<?> delete(
      RepositoryRuntime runtime, String name, HttpServletRequest request) throws IOException {
    if (runtime.format() == RepositoryFormat.CONAN) {
      String raw = http.extractRepositoryPath(name, request, true);
      RepositoryResponse response = conan().delete(runtime, raw);
      return ResponseEntity.status(response.status()).build();
    }
    if (runtime.format() != RepositoryFormat.MAVEN2) {
      throw new RepositoryExceptions.MethodNotAllowed("DELETE is not supported for " + runtime.format() + " repositories");
    }
    RuntimeAndPath rp = resolve(runtime, name, request);
    RepositoryResponse resp = hosted.delete(rp.runtime(), rp.path());
    return ResponseEntity.status(resp.status()).build();
  }

  private ResponseEntity<StreamingResponseBody> serveBody(
      RepositoryRuntime runtime, String name, HttpServletRequest request, boolean headOnly) {
    if (runtime.format() == RepositoryFormat.CONAN) {
      String raw = http.extractRepositoryPath(name, request, true);
      RepositoryResponse response = conan().get(
          runtime,
          raw,
          request.getQueryString(),
          headOnly,
          requestAuthenticatedSubject(request));
      boolean packageResponse = !headOnly
          && (raw.endsWith("/conan_package.tgz")
              || raw.endsWith("/conan_package.txz")
              || raw.endsWith("/conan_package.tzst"));
      return http.toStreamingResponse(response, request, packageResponse);
    }
    var dir = http.detectDirectory(name, request);
    if (dir != null) {
      if (dir.needsRedirect()) {
        return http.toStreamingResponse(http.badRepositoryPath(headOnly), request, false);
      }
      return http.toStreamingResponse(mavenRepositoryInfo(runtime, request, headOnly), request, false);
    }
    RuntimeAndPath rp = resolve(runtime, name, request);
    RepositoryResponse resp = dispatchGet(rp, headOnly);
    return http.toStreamingResponse(resp, request, !headOnly && !parser.isRepositoryMetadata(rp.path()));
  }

  private RepositoryResponse dispatchGet(RuntimeAndPath rp, boolean headOnly) {
    return switch (rp.runtime().type()) {
      case HOSTED -> hosted.get(rp.runtime(), rp.path(), headOnly);
      case PROXY -> proxy.get(rp.runtime(), rp.path(), headOnly);
      case GROUP -> group.get(rp.runtime(), rp.path(), headOnly);
    };
  }

  private RuntimeAndPath resolve(RepositoryRuntime runtime, String name, HttpServletRequest request) {
    if (runtime.format() != RepositoryFormat.MAVEN2) {
      throw new RepositoryExceptions.NotFoundException("Repository is not Maven format: " + name);
    }
    String raw = extractMavenPath(name, request);
    MavenPath path = parser.parsePath(raw);
    return new RuntimeAndPath(runtime, path);
  }

  private ConanService conan() {
    if (conan == null) {
      throw new IllegalStateException("Conan repository service is unavailable");
    }
    return conan;
  }

  private RepositoryResponse mavenRepositoryInfo(
      RepositoryRuntime runtime,
      HttpServletRequest request,
      boolean headOnly) {
    return http.repositoryInfo(runtime, request, "maven2", headOnly);
  }

  private AuthenticatedSubject requestAuthenticatedSubject(HttpServletRequest request) {
    Object subject = request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE);
    return subject instanceof AuthenticatedSubject authenticated ? authenticated : null;
  }

  private String extractMavenPath(String name, HttpServletRequest request) {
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
    return rest;
  }

  private record RuntimeAndPath(RepositoryRuntime runtime, MavenPath path) {}
}
