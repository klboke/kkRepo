package com.github.klboke.kkrepo.server.routing.nuget;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.protocol.nuget.NugetPaths;
import com.github.klboke.kkrepo.server.nuget.NugetService;
import com.github.klboke.kkrepo.server.routing.LegacyRepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.Part;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.List;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

@Component
public final class NugetProtocolHandler implements LegacyRepositoryProtocolHandler {
  private static final List<RepositoryProtocolRoute> ROUTES =
      RepositoryProtocolRoute.forFormat(RepositoryFormat.NUGET, 0);

  private final NugetService nuget;
  private final RepositoryRouteSupport http;

  public NugetProtocolHandler(NugetService nuget, RepositoryRouteSupport http) {
    this.nuget = nuget;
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
        String raw = http.extractRepositoryPath(name, request, true);
        RepositoryResponse response = nuget.get(
            runtime, raw, http.repositoryBaseUrl(request, runtime.name()), request, headOnly);
        yield headOnly ? http.toHeadResponse(response, request) : http.toStreamingResponse(response, request);
      }
      case "PUT" -> put(runtime, name, request, context.contentType());
      case "DELETE" -> {
        String raw = http.extractRepositoryPath(name, request, true);
        yield ResponseEntity.status(nuget.deletePackage(runtime, raw).status()).build();
      }
      default -> throw new RepositoryExceptions.MethodNotAllowed(
          context.method() + " is not supported for " + runtime.format() + " repositories");
    };
  }

  private ResponseEntity<Void> put(
      RepositoryRuntime runtime, String name, HttpServletRequest request, String contentType)
      throws IOException {
    String userId = http.requestUserId(request);
    String raw = http.extractRepositoryPath(name, request, true);
    RepositoryResponse resp;
    if (isNugetPackagePublishPath(raw) && http.isMultipart(contentType)) {
      Part part = nugetPackagePart(request);
      try (InputStream body = part.getInputStream()) {
        resp = nuget.putPackage(runtime, NugetPaths.PACKAGE_PUBLISH, body,
            part.getContentType(), userId, ClientAddress.from(request));
      }
    } else {
      try (InputStream body = request.getInputStream()) {
        resp = nuget.putPackage(runtime, raw, body, contentType, userId, ClientAddress.from(request));
      }
    }
    return ResponseEntity.status(resp.status()).build();
  }

  private static boolean isNugetPackagePublishPath(String rawPath) {
    String path = rawPath == null ? "" : rawPath.trim().replaceAll("/+", "/");
    while (path.startsWith("/")) path = path.substring(1);
    while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
    return path.isEmpty() || NugetPaths.PACKAGE_PUBLISH.equals(path);
  }

  private static Part nugetPackagePart(HttpServletRequest request) throws IOException {
    try {
      Part firstFile = null;
      for (Part part : request.getParts()) {
        if (part == null || part.getSize() <= 0) {
          continue;
        }
        boolean namedPackage = "package".equals(part.getName());
        boolean hasFilename = part.getSubmittedFileName() != null
            && !part.getSubmittedFileName().isBlank();
        if (namedPackage) {
          return part;
        }
        if (firstFile == null && hasFilename) {
          firstFile = part;
        }
      }
      if (firstFile != null) {
        return firstFile;
      }
      throw new RepositoryExceptions.LayoutPolicyViolation("NuGet multipart upload requires a package file part");
    } catch (ServletException e) {
      throw new RepositoryExceptions.LayoutPolicyViolation("Invalid NuGet multipart upload");
    }
  }
}
