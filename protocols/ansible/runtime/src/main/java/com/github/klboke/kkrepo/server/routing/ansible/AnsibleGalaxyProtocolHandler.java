package com.github.klboke.kkrepo.server.routing.ansible;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.server.ansible.AnsibleGalaxyExceptions;
import com.github.klboke.kkrepo.server.ansible.AnsibleGalaxyMultipartReader;
import com.github.klboke.kkrepo.server.ansible.AnsibleGalaxyService;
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
public final class AnsibleGalaxyProtocolHandler implements LegacyRepositoryProtocolHandler {
  private static final List<RepositoryProtocolRoute> ROUTES =
      RepositoryProtocolRoute.forFormat(RepositoryFormat.ANSIBLEGALAXY, 0);

  private final AnsibleGalaxyService ansible;
  private final AnsibleGalaxyMultipartReader multipart;
  private final RepositoryRouteSupport http;

  public AnsibleGalaxyProtocolHandler(
      AnsibleGalaxyService ansible,
      AnsibleGalaxyMultipartReader multipart,
      RepositoryRouteSupport http) {
    this.ansible = ansible;
    this.multipart = multipart;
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
        RepositoryResponse response = ansible().get(
            runtime, raw, request.getQueryString(), http.repositoryBaseUrl(request, runtime.name()),
            headOnly, http.requestUserId(request));
        if (headOnly) yield http.toHeadResponse(response, request);
        yield http.toStreamingResponse(response, request,
            "application/octet-stream".equalsIgnoreCase(response.contentType()));
      }
      case "PUT" -> {
        String userId = http.requestUserId(request);
        String raw = http.extractRepositoryPath(context.repositoryName(), request, true);
        if (request.getQueryString() != null && !request.getQueryString().isBlank()) {
          throw new AnsibleGalaxyExceptions.BadRequest(
              "Query parameters are not valid for Galaxy artifact upload");
        }
        RepositoryResponse response;
        try (InputStream body = request.getInputStream()) {
          response = ansible().putArtifact(runtime, raw, body, userId, ClientAddress.from(request));
        }
        yield ResponseEntity.status(response.status()).build();
      }
      case "DELETE" -> throw new AnsibleGalaxyExceptions.MethodNotAllowed(
          "Ansible Galaxy client repository paths do not support DELETE");
      case "POST" -> publish(context);
      default -> throw new RepositoryExceptions.MethodNotAllowed(
          "Unsupported repository HTTP method: " + context.method());
    };
  }

  private ResponseEntity<?> publish(RepositoryProtocolRequest context) {
    var runtime = context.runtime();
    var request = context.servletRequest();
    if (!runtime.isHosted()) {
      throw new AnsibleGalaxyExceptions.NotFound("Ansible Galaxy resource was not found");
    }
    if (!http.isMultipart(request.getContentType())) {
      throw new AnsibleGalaxyExceptions.UnsupportedMediaType(
          "Ansible collection publish requires multipart/form-data");
    }
    String raw = http.extractRepositoryPath(context.repositoryName(), request, true);
    ansible().validatePublishRequest(runtime, raw, request.getQueryString());
    if (multipart == null) {
      throw new IllegalStateException("Ansible Galaxy multipart reader is unavailable");
    }
    try (AnsibleGalaxyMultipartReader.Upload upload = multipart.read(request);
         InputStream body = upload.openStream()) {
      RepositoryResponse response = ansible.publish(
          runtime, raw, request.getQueryString(), http.repositoryBaseUrl(request, runtime.name()),
          body, upload.filename(), upload.sha256(), http.requestUserId(request),
          ClientAddress.from(request), false);
      return http.toByteArrayResponse(response);
    } catch (IOException e) {
      throw new AnsibleGalaxyExceptions.BadRequest(
          "Unable to read Ansible collection multipart artifact", e);
    }
  }

  private AnsibleGalaxyService ansible() {
    if (ansible == null) {
      throw new IllegalStateException("Ansible Galaxy repository service is unavailable");
    }
    return ansible;
  }
}
