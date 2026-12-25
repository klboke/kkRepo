package com.github.klboke.kkrepo.server.routing;

import com.github.klboke.kkrepo.server.blob.TempBlobFiles;
import com.github.klboke.kkrepo.server.config.RepositoryUrlPrefix;
import com.github.klboke.kkrepo.server.http.ConditionalResponses;
import com.github.klboke.kkrepo.server.http.RepositoryRangeSupport;
import com.github.klboke.kkrepo.server.proxy.ProgressiveProxyService;
import com.github.klboke.kkrepo.server.runtime.DownloadHandoff;
import com.github.klboke.kkrepo.server.runtime.PackageRepository;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryPublicName;
import com.github.klboke.kkrepo.server.runtime.RepositoryRequestAttributes;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.Part;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/** Shared HTTP behavior for repository routes, independent of the package format. */
@Component
public final class RepositoryRouteSupport {
  private final ForwardedHeaderPolicy forwardedHeaderPolicy;
  private final DownloadHandoff downloadOffload;
  private final RepositoryRangeSupport partialFetch = new RepositoryRangeSupport();

  public RepositoryRouteSupport(ForwardedHeaderPolicy forwardedHeaderPolicy, DownloadHandoff downloadOffload) {
    this.forwardedHeaderPolicy = forwardedHeaderPolicy;
    this.downloadOffload = downloadOffload;
  }

  public ResponseEntity<Void> toHeadResponse(RepositoryResponse resp, HttpServletRequest request) {
    if (ConditionalResponses.shouldReturnNotModified(
        request, resp.status(), resp.etag(), resp.lastModified())) {
      resp.closeBodyIfOpen();
      return ResponseEntity.status(HttpStatus.NOT_MODIFIED).headers(notModifiedHeaders(resp)).build();
    }
    HttpHeaders headers = responseHeaders(resp, true);
    return ResponseEntity.status(resp.status()).headers(headers).build();
  }

  public ResponseEntity<StreamingResponseBody> toStreamingResponse(RepositoryResponse resp) {
    return toStreamingResponse(resp, null, false);
  }

  public ResponseEntity<byte[]> toByteArrayResponse(RepositoryResponse resp) throws IOException {
    HttpHeaders headers = responseHeaders(resp, true);
    InputStream responseBody = resp.body();
    if (responseBody == null) {
      headers.setContentLength(0);
      return ResponseEntity.status(resp.status()).headers(headers).body(null);
    }
    byte[] bytes;
    try (responseBody) {
      bytes = responseBody.readAllBytes();
    }
    headers.setContentLength(bytes.length);
    return ResponseEntity.status(resp.status()).headers(headers).body(bytes);
  }

  public ResponseEntity<StreamingResponseBody> toStreamingResponse(RepositoryResponse resp, HttpServletRequest request) {
    return toStreamingResponse(resp, request, false);
  }

  public ResponseEntity<StreamingResponseBody> toStreamingResponse(
      RepositoryResponse resp, HttpServletRequest request, boolean partialFetchAllowed) {
    if (ConditionalResponses.shouldReturnNotModified(
        request, resp.status(), resp.etag(), resp.lastModified())) {
      resp.closeBodyIfOpen();
      return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
          .headers(notModifiedHeaders(resp))
          .body(null);
    }
    if (partialFetchAllowed || ProgressiveProxyService.rangeAllowed(request)) {
      resp = partialFetch.apply(request, resp);
    }
    HttpHeaders headers = responseHeaders(resp, true);
    InputStream responseBody = resp.body();
    if ((downloadOffload != null && downloadOffload.tryHandoff(request, resp.status(), headers, responseBody))
        || TempBlobFiles.tryUseTomcatSendfile(request, responseBody)) {
      return ResponseEntity.status(resp.status()).headers(headers).body(null);
    }
    long contentLength = resp.contentLength();
    StreamingResponseBody body = output ->
        TempBlobFiles.copyResponse(responseBody, output, request, contentLength);
    return ResponseEntity.status(resp.status()).headers(headers).body(body);
  }

  /**
   * Stream an open body with protocol-supplied status and headers. A successful handoff
   * transfers ownership to the host. Otherwise the streaming callback closes the input.
   */
  public static ResponseEntity<StreamingResponseBody> streamOrHandoff(
      HttpServletRequest request, int status, HttpHeaders headers, InputStream body, DownloadHandoff handoff) {
    if (handoff != null && handoff.tryHandoff(request, status, headers, body)) {
      return ResponseEntity.status(status).headers(headers).build();
    }
    return ResponseEntity.status(status).headers(headers).body(output -> {
      try (body) {
        body.transferTo(output);
      }
    });
  }

  private HttpHeaders responseHeaders(RepositoryResponse resp, boolean includeEntityHeaders) {
    HttpHeaders headers = new HttpHeaders();
    if (includeEntityHeaders && resp.contentType() != null) {
      try {
        headers.setContentType(MediaType.parseMediaType(resp.contentType()));
      } catch (RuntimeException ignored) {
        headers.add(HttpHeaders.CONTENT_TYPE, resp.contentType());
      }
    }
    if (includeEntityHeaders && resp.contentLength() > 0) {
      headers.setContentLength(resp.contentLength());
    }
    ConditionalResponses.addValidators(headers, resp.etag(), resp.lastModified());
    resp.headers().forEach(headers::add);
    return headers;
  }

  private HttpHeaders notModifiedHeaders(RepositoryResponse resp) {
    return responseHeaders(resp, false);
  }

  public String requestUserId(HttpServletRequest request) {
    Object subject = request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE);
    if (subject instanceof AuthenticatedSubject authenticated
        && authenticated.userId() != null
        && !authenticated.userId().isBlank()) {
      return authenticated.userId();
    }
    return "anonymous";
  }

  public Long requestApiKeyId(HttpServletRequest request) {
    Object subject = request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE);
    if (subject instanceof AuthenticatedSubject authenticated) {
      return authenticated.apiKeyId();
    }
    return null;
  }

  public int positiveIntParameter(HttpServletRequest request, String name, int fallback) {
    String raw = request.getParameter(name);
    if (raw == null || raw.isBlank()) return fallback;
    try {
      return Math.max(1, Integer.parseInt(raw));
    } catch (NumberFormatException e) {
      return fallback;
    }
  }

  /**
   * Package routes with a status-only delete and a Location header on PUT.
   * A null root label leaves the root to the service. Resolve the service lazily so root
   * information and unsupported methods do not require a service call.
   */
  public ResponseEntity<?> packageContent(
      RepositoryProtocolRequest context,
      Supplier<PackageRepository> service,
      String packageSuffix,
      String rootLabel) throws IOException {
    var runtime = context.runtime();
    var request = context.servletRequest();
    String name = context.repositoryName();
    return switch (context.method().name()) {
      case "GET", "HEAD" -> {
        boolean headOnly = HttpMethod.HEAD.equals(context.method());
        var directory = rootLabel == null ? null : detectDirectory(name, request);
        if (directory != null && directory.path().isEmpty()) {
          yield directoryResponse(context, directory, rootLabel);
        }
        String raw = extractRepositoryPath(name, request, true);
        RepositoryResponse response = service.get().get(runtime, raw, headOnly);
        yield headOnly ? toHeadResponse(response, request)
            : toStreamingResponse(response, request, raw.endsWith(packageSuffix));
      }
      case "PUT" -> {
        String userId = requestUserId(request);
        String raw = extractRepositoryPath(name, request, true);
        RepositoryResponse response;
        try (InputStream body = request.getInputStream()) {
          response = service.get().put(
              runtime, raw, body, context.contentType(), userId, ClientAddress.from(request));
        }
        yield ResponseEntity.status(response.status())
            .header(HttpHeaders.LOCATION, response.headers().get(HttpHeaders.LOCATION))
            .build();
      }
      case "DELETE" -> {
        String raw = extractRepositoryPath(name, request, true);
        RepositoryResponse response = service.get().delete(runtime, raw, "repository-content-delete", true);
        yield ResponseEntity.status(response.status()).build();
      }
      case "POST" -> throw new RepositoryExceptions.MethodNotAllowed(
          "POST is not supported for " + runtime.format() + " repositories");
      default -> throw new RepositoryExceptions.MethodNotAllowed(
          "Unsupported repository HTTP method: " + context.method());
    };
  }

  /** Prefer a named asset part but accept the first nonempty file from older clients. */
  public Part packagePart(
      HttpServletRequest request, String preferredName, String missingMessage, String invalidMessage) {
    try {
      Part firstFile = null;
      for (Part part : request.getParts()) {
        if (part == null || part.getSize() <= 0 || part.getSubmittedFileName() == null
            || part.getSubmittedFileName().isBlank()) continue;
        if (preferredName.equals(part.getName()) || "asset".equals(part.getName())
            || "file".equals(part.getName())) return part;
        if (firstFile == null) firstFile = part;
      }
      if (firstFile != null) return firstFile;
      throw new RepositoryExceptions.BadRequestException(missingMessage);
    } catch (IOException | ServletException error) {
      throw new RepositoryExceptions.BadRequestException(invalidMessage, error);
    }
  }

  public static String firstNonBlank(String first, String second) {
    if (first != null && !first.isBlank()) return first;
    return second == null || second.isBlank() ? null : second;
  }

  public Map<String, String> multipartFields(HttpServletRequest request) {
    Map<String, String> fields = new LinkedHashMap<>();
    try {
      for (Part part : request.getParts()) {
        if (part == null || part.getSubmittedFileName() != null) {
          continue;
        }
        try (InputStream in = part.getInputStream()) {
          fields.put(part.getName(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
      }
      return fields;
    } catch (IOException | ServletException e) {
      throw new RepositoryExceptions.InvalidMultipartFields(e);
    }
  }

  /** Handles a directory after the protocol has decided which paths get a repository page. */
  public ResponseEntity<?> directoryResponse(
      RepositoryProtocolRequest context, DirectoryRequest directory, String formatLabel) {
    boolean headOnly = HttpMethod.HEAD.equals(context.method());
    var request = context.servletRequest();
    RepositoryResponse response = directory.needsRedirect()
        ? badRepositoryPath(headOnly)
        : repositoryInfo(context.runtime(), request, formatLabel, headOnly);
    return headOnly ? toHeadResponse(response, request) : toStreamingResponse(response, request, false);
  }

  public RepositoryResponse repositoryInfo(
      RepositoryRuntime runtime,
      HttpServletRequest request,
      String formatLabel,
      boolean headOnly) {
    String type = runtime.type().name().toLowerCase(Locale.ROOT);
    String body = """
        <!DOCTYPE html>
        <html lang="en">
        <head>
          <title>Repository - Nexus Repository Manager</title>
          <meta http-equiv="Content-Type" content="text/html; charset=UTF-8"/>
        </head>
        <body>
        <div class="nexus-body">
          <div class="content-header">
            <span class="title">Repository</span>
            <span class="description">%s</span>
          </div>
          <div class="content-body">
            <div class="content-section">
              <p>This %s %s repository is not directly browseable at this URL.</p>
              <p>Please use the <a href="%s/browse/#browse/browse:%s">browse</a>
              or <a href="%s/service/rest/repository/browse/%s/">HTML index</a>
              views to inspect the contents of this repository.</p>
            </div>
          </div>
        </div>
        </body>
        </html>
        """.formatted(
        escapeHtml(runtime.name()),
        escapeHtml(formatLabel),
        escapeHtml(type),
        escapeHtml(request.getContextPath().isBlank() ? "" : request.getContextPath()),
        escapeHtml(runtime.name()),
        escapeHtml(serverBaseUrl(request)),
        escapeHtml(runtime.name()));
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    if (headOnly) {
      return RepositoryResponse.noBody(200, bytes.length, MediaType.TEXT_HTML_VALUE, null, null);
    }
    return RepositoryResponse.ok(new ByteArrayInputStream(bytes), bytes.length, MediaType.TEXT_HTML_VALUE, null, null);
  }

  public RepositoryResponse badRepositoryPath(boolean headOnly) {
    String body = """
        <!DOCTYPE html>
        <html lang="en">
        <head>
          <title>400 - Nexus Repository Manager</title>
          <meta http-equiv="Content-Type" content="text/html; charset=UTF-8"/>
        </head>
        <body>
        <div class="nexus-body">
          <div class="content-header">
            <span class="title">Error 400</span>
            <span class="description">Bad Request</span>
          </div>
          <div class="content-body">
            <div class="content-section">
              Repository path must have another '/' after initial '/'
            </div>
          </div>
        </div>
        </body>
        </html>
        """;
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    if (headOnly) {
      return RepositoryResponse.noBody(400, bytes.length, MediaType.TEXT_HTML_VALUE, null, null);
    }
    return RepositoryResponse.ok(new ByteArrayInputStream(bytes), bytes.length, MediaType.TEXT_HTML_VALUE, null, null)
        .withStatus(400);
  }

  public String extractRepositoryPath(String name, HttpServletRequest request, boolean allowEmpty) {
    Object normalized = request.getAttribute(RepositoryRequestAttributes.NORMALIZED_REPOSITORY_PATH);
    if (normalized instanceof String path) return path;
    String uri = request.getRequestURI();
    String root = request.getContextPath() + RepositoryUrlPrefix.path(request) + name;
    if (uri.equals(root)) {
      if (allowEmpty) return "";
      throw new RepositoryExceptions.NotFoundException("Missing path");
    }
    String prefix = root + "/";
    if (!uri.startsWith(prefix)) {
      throw new RepositoryExceptions.NotFoundException("Bad repository URL: " + uri);
    }
    String rest = uri.substring(prefix.length());
    if (rest.isEmpty() && !allowEmpty) {
      throw new RepositoryExceptions.NotFoundException("Missing path");
    }
    return rest;
  }

  public String repositoryBaseUrl(HttpServletRequest request, String name) {
    return serverBaseUrl(request) + request.getContextPath() + RepositoryUrlPrefix.path(request)
        + RepositoryPublicName.of(request, name);
  }

  private String serverBaseUrl(HttpServletRequest request) {
    return forwardedHeaderPolicy.serverBaseUrl(request);
  }

  private static String escapeHtml(String s) {
    if (s == null) return "";
    return s.replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;");
  }

  public boolean hasMultipartBoundary(String contentType) {
    return contentType != null
        && contentType.toLowerCase(Locale.ROOT).contains("boundary=");
  }

  public boolean isMultipart(String contentType) {
    return contentType != null
        && contentType.toLowerCase(Locale.ROOT).startsWith(MediaType.MULTIPART_FORM_DATA_VALUE);
  }

  /**
   * Detects {@code /repository/{name}} (needsRedirect=true) and {@code /repository/{name}/[path/]}
   * (directory). Returns null for file requests.
   */
  public DirectoryRequest detectDirectory(String name, HttpServletRequest request) {
    String uri = request.getRequestURI();
    String prefix = request.getContextPath() + RepositoryUrlPrefix.path(request) + name;
    if (uri.equals(prefix)) {
      return new DirectoryRequest("", true);
    }
    String prefixSlash = prefix + "/";
    if (!uri.startsWith(prefixSlash)) {
      return null;
    }
    String rest = uri.substring(prefixSlash.length());
    if (rest.isEmpty()) {
      return new DirectoryRequest("", false);
    }
    if (rest.endsWith("/")) {
      return new DirectoryRequest(rest.substring(0, rest.length() - 1), false);
    }
    return null;
  }

  public record DirectoryRequest(String path, boolean needsRedirect) {}
}
