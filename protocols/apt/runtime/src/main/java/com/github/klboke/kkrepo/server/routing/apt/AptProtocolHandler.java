package com.github.klboke.kkrepo.server.routing.apt;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.server.apt.AptService;
import com.github.klboke.kkrepo.server.routing.LegacyRepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;
import jakarta.servlet.http.Part;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

@Component
public final class AptProtocolHandler implements LegacyRepositoryProtocolHandler {
  private static final List<RepositoryProtocolRoute> ROUTES =
      RepositoryProtocolRoute.forFormat(RepositoryFormat.APT, 0);

  private final AptService apt;
  private final RepositoryRouteSupport http;

  public AptProtocolHandler(AptService apt, RepositoryRouteSupport http) {
    this.apt = apt;
    this.http = http;
  }

  @Override
  public Collection<RepositoryProtocolRoute> routes() {
    return ROUTES;
  }

  @Override
  public ResponseEntity<?> handle(RepositoryProtocolRequest context) throws IOException {
    if (HttpMethod.POST.equals(context.method())) return publish(context);
    return http.packageContent(context, this::apt, ".deb", null);
  }

  private ResponseEntity<?> publish(RepositoryProtocolRequest context) {
    var runtime = context.runtime();
    var request = context.servletRequest();
    String name = context.repositoryName();
    if (!runtime.isHosted()) {
      throw new RepositoryExceptions.MethodNotAllowed("APT upload is only valid on hosted repositories");
    }
    String raw = http.extractRepositoryPath(name, request, true);
    if (!raw.isBlank()) {
      throw new RepositoryExceptions.MethodNotAllowed("APT multipart upload is only valid at repository root");
    }
    if (!http.isMultipart(request.getContentType())) {
      throw new RepositoryExceptions.BadRequestException("APT upload requires multipart/form-data");
    }
    try {
      if (!http.hasMultipartBoundary(request.getContentType())) {
        try (InputStream body = request.getInputStream()) {
          AptService.PublishedPackage published = apt().publish(
              runtime,
              null,
              body,
              null,
              null,
              http.requestUserId(request),
              ClientAddress.from(request));
          return aptUploadResponse(published);
        }
      }
      Part part = http.packagePart(request, "apt.asset",
          "APT multipart upload requires a .deb file part", "Invalid APT multipart upload");
      Map<String, String> fields = http.multipartFields(request);
      try (InputStream body = part.getInputStream()) {
        AptService.PublishedPackage published = apt().publish(
            runtime,
            part.getSubmittedFileName(),
            body,
            RepositoryRouteSupport.firstNonBlank(fields.get("apt.distribution"), fields.get("distribution")),
            RepositoryRouteSupport.firstNonBlank(fields.get("apt.component"), fields.get("component")),
            http.requestUserId(request),
            ClientAddress.from(request));
        return aptUploadResponse(published);
      }
    } catch (IOException e) {
      throw new RepositoryExceptions.BadRequestException("Unable to read APT multipart upload", e);
    }
  }

  private static ResponseEntity<?> aptUploadResponse(AptService.PublishedPackage published) {
    return ResponseEntity.status(201)
        .header(HttpHeaders.LOCATION, published.path())
        .body(Map.of(
            "path", published.path(),
            "name", published.packageName(),
            "version", published.version(),
            "architecture", published.architecture(),
            "sha256", published.sha256(),
            "size", published.size()));
  }

  private AptService apt() {
    if (apt == null) {
      throw new IllegalStateException("APT repository service is unavailable");
    }
    return apt;
  }
}
