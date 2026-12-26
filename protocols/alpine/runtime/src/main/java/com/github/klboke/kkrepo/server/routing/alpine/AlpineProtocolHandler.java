package com.github.klboke.kkrepo.server.routing.alpine;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.server.alpine.AlpineService;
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
public final class AlpineProtocolHandler implements LegacyRepositoryProtocolHandler {
  private static final List<RepositoryProtocolRoute> ROUTES =
      RepositoryProtocolRoute.forFormat(RepositoryFormat.ALPINE, 0);

  private final AlpineService alpine;
  private final RepositoryRouteSupport http;

  public AlpineProtocolHandler(AlpineService alpine, RepositoryRouteSupport http) {
    this.alpine = alpine;
    this.http = http;
  }

  @Override
  public Collection<RepositoryProtocolRoute> routes() {
    return ROUTES;
  }

  @Override
  public ResponseEntity<?> handle(RepositoryProtocolRequest context) throws IOException {
    if (HttpMethod.POST.equals(context.method())) return publish(context);
    return http.packageContent(context, this::alpine, ".apk", "alpine");
  }

  private ResponseEntity<?> publish(RepositoryProtocolRequest context) {
    var runtime = context.runtime();
    var request = context.servletRequest();
    String name = context.repositoryName();
    if (!runtime.isHosted()) {
      throw new RepositoryExceptions.MethodNotAllowed(
          "Alpine upload is only valid on hosted repositories");
    }
    String raw = http.extractRepositoryPath(name, request, true);
    if (!raw.isBlank()) {
      throw new RepositoryExceptions.MethodNotAllowed(
          "Alpine multipart upload is only valid at repository root");
    }
    if (!http.isMultipart(request.getContentType())) {
      throw new RepositoryExceptions.BadRequestException(
          "Alpine upload requires multipart/form-data");
    }
    try {
      Part part = http.packagePart(request, "alpine.asset",
          "Alpine multipart upload requires an .apk file part", "Invalid Alpine multipart upload");
      Map<String, String> fields = http.multipartFields(request);
      try (InputStream body = part.getInputStream()) {
        AlpineService.PublishedPackage published = alpine().publish(
            runtime,
            RepositoryRouteSupport.firstNonBlank(fields.get("alpine.distribution"), fields.get("distribution")),
            RepositoryRouteSupport.firstNonBlank(fields.get("alpine.channel"), fields.get("channel")),
            RepositoryRouteSupport.firstNonBlank(
                fields.get("alpine.repositoryArchitecture"), fields.get("architecture")),
            part.getSubmittedFileName(),
            body,
            http.requestUserId(request),
            ClientAddress.from(request));
        return alpineUploadResponse(published);
      }
    } catch (IOException error) {
      throw new RepositoryExceptions.BadRequestException(
          "Unable to read Alpine multipart upload", error);
    }
  }

  private static ResponseEntity<?> alpineUploadResponse(
      AlpineService.PublishedPackage published) {
    return ResponseEntity.status(201)
        .header(HttpHeaders.LOCATION, published.path())
        .body(Map.of(
            "path", published.path(),
            "name", published.packageName(),
            "version", published.version(),
            "architecture", published.architecture(),
            "identity", published.identity(),
            "sha256", published.sha256(),
            "size", published.size()));
  }

  private AlpineService alpine() {
    if (alpine == null) {
      throw new IllegalStateException("Alpine repository service is unavailable");
    }
    return alpine;
  }
}
