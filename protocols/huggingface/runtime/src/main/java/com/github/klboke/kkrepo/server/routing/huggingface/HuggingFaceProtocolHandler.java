package com.github.klboke.kkrepo.server.routing.huggingface;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.server.huggingface.HuggingFaceService;
import com.github.klboke.kkrepo.server.routing.LegacyRepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.List;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

@Component
public final class HuggingFaceProtocolHandler implements LegacyRepositoryProtocolHandler {
  private static final List<RepositoryProtocolRoute> ROUTES =
      RepositoryProtocolRoute.forFormat(RepositoryFormat.HUGGINGFACE, 0);

  private final HuggingFaceService huggingFace;
  private final RepositoryRouteSupport http;

  public HuggingFaceProtocolHandler(HuggingFaceService huggingFace, RepositoryRouteSupport http) {
    this.huggingFace = huggingFace;
    this.http = http;
  }

  @Override
  public Collection<RepositoryProtocolRoute> routes() {
    return ROUTES;
  }

  @Override
  public ResponseEntity<?> handle(RepositoryProtocolRequest context) {
    RepositoryRuntime runtime = context.runtime();
    String name = context.repositoryName();
    HttpServletRequest request = context.servletRequest();
    return switch (context.method().name()) {
      case "GET", "HEAD" -> {
        boolean headOnly = HttpMethod.HEAD.equals(context.method());
        String raw = http.extractRepositoryPath(name, request, true);
        RepositoryResponse response = get(runtime, name, request, raw, headOnly);
        if (headOnly) yield http.toHeadResponse(response, request);
        boolean fileResponse = !raw.startsWith("api/models/") && raw.contains("/resolve/");
        yield http.toStreamingResponse(response, request, fileResponse);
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
      String raw,
      boolean headOnly) {
    var directory = http.detectDirectory(name, request);
    if (directory != null && directory.path().isEmpty()) {
      return directory.needsRedirect()
          ? http.badRepositoryPath(headOnly)
          : http.repositoryInfo(runtime, request, "huggingface", headOnly);
    }
    return huggingFace().get(
        runtime,
        raw,
        request.getQueryString(),
        http.repositoryBaseUrl(request, runtime.name()),
        headOnly);
  }

  private ResponseEntity<byte[]> post(
      RepositoryRuntime runtime, String name, HttpServletRequest request) {
    String raw = http.extractRepositoryPath(name, request, true);
    try (InputStream body = request.getInputStream()) {
      byte[] bytes = body.readNBytes(1024 * 1024 + 1);
      RepositoryResponse response = huggingFace().post(
          runtime, raw, request.getQueryString(), http.repositoryBaseUrl(request, runtime.name()),
          bytes, false);
      // Spring serializes a streaming lambda as "{}" for this wildcard POST endpoint.
      // Materialize the bounded paths-info response to preserve its body and length.
      return http.toByteArrayResponse(response);
    } catch (IOException error) {
      throw new RepositoryExceptions.BadRequestException(
          "Unable to read Hugging Face paths-info body", error);
    }
  }

  private HuggingFaceService huggingFace() {
    if (huggingFace == null) {
      throw new IllegalStateException("Hugging Face repository service is unavailable");
    }
    return huggingFace;
  }
}
