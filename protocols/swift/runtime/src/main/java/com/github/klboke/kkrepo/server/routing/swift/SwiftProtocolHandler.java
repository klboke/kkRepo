package com.github.klboke.kkrepo.server.routing.swift;

import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.protocol.swift.SwiftMediaTypes;
import com.github.klboke.kkrepo.server.routing.LegacyRepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.swift.SwiftExceptions;
import com.github.klboke.kkrepo.server.swift.SwiftService;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.Part;
import java.io.IOException;
import java.util.Collection;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

@Component
public final class SwiftProtocolHandler implements LegacyRepositoryProtocolHandler {
  private static final List<RepositoryProtocolRoute> ROUTES =
      RepositoryProtocolRoute.forFormat(RepositoryFormat.SWIFT, 0);

  private final SwiftService swift;
  private final RepositoryRouteSupport http;

  public SwiftProtocolHandler(
      SwiftService swift,
      RepositoryRouteSupport http) {
    this.swift = swift;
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
        RepositoryResponse response = swift.get(runtime, raw, request.getQueryString(),
            http.repositoryBaseUrl(request, runtime.name()), request.getHeader(HttpHeaders.ACCEPT),
            headOnly, permissionSubject(request));
        if (headOnly) yield http.toHeadResponse(response, request);
        boolean archive = SwiftMediaTypes.ARCHIVE.equalsIgnoreCase(response.contentType());
        yield http.toStreamingResponse(response, request, archive);
      }
      case "PUT" -> publish(context);
      case "POST" -> login(context);
      case "DELETE" -> throw new SwiftExceptions.MethodNotAllowed(
          "Swift client repository paths do not support DELETE");
      default -> throw new RepositoryExceptions.MethodNotAllowed(
          context.method() + " is not supported for " + runtime.format() + " repositories");
    };
  }

  private ResponseEntity<byte[]> publish(RepositoryProtocolRequest context) throws IOException {
    var runtime = context.runtime();
    var request = context.servletRequest();
    String raw = http.extractRepositoryPath(context.repositoryName(), request, true);
    String accept = request.getHeader(HttpHeaders.ACCEPT);
    swift.validatePublishRequest(runtime, raw, request.getQueryString(), accept);
    if (!http.isMultipart(context.contentType())) {
      throw new SwiftExceptions.UnsupportedMediaType("Swift publish requires multipart/form-data");
    }
    RepositoryResponse response = swift.publish(runtime, raw, request.getQueryString(), swiftParts(request),
        request.getHeader("X-Swift-Package-Signature-Format"), http.repositoryBaseUrl(request, runtime.name()),
        accept, http.requestUserId(request), ClientAddress.from(request));
    // The shared PUT controller returns ResponseEntity<?>. Materialize the small JSON response
    // so MVC cannot serialize the streaming callback as an empty object.
    return http.toByteArrayResponse(response);
  }

  private ResponseEntity<Void> login(RepositoryProtocolRequest context) {
    var request = context.servletRequest();
    String raw = http.extractRepositoryPath(context.repositoryName(), request, true);
    if (!"login".equals(raw) || (request.getQueryString() != null && !request.getQueryString().isBlank())) {
      throw new SwiftExceptions.MethodNotAllowed("Unsupported Swift POST path");
    }
    return ResponseEntity.status(swift.login(context.runtime()).status())
        .header("Content-Version", "1")
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .build();
  }

  private static PermissionSubject permissionSubject(HttpServletRequest request) {
    Object subject = request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE);
    return subject instanceof AuthenticatedSubject authenticated
        ? authenticated.permissionSubject()
        : null;
  }

  private static Collection<Part> swiftParts(HttpServletRequest request) {
    try {
      return request.getParts();
    } catch (IllegalStateException e) {
      throw new SwiftExceptions.ContentTooLarge(
          "Swift publish multipart body exceeds the configured limit");
    } catch (ServletException | IOException e) {
      throw new SwiftExceptions.BadRequest("Unable to parse Swift publish multipart body", e);
    }
  }
}
