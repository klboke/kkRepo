package com.github.klboke.kkrepo.server.routing;

import com.github.klboke.kkrepo.server.blob.TempBlobFiles;
import com.github.klboke.kkrepo.server.config.RepositoryUrlPrefix;
import com.github.klboke.kkrepo.server.http.ConditionalResponses;
import com.github.klboke.kkrepo.server.http.RepositoryRangeSupport;
import com.github.klboke.kkrepo.server.proxy.ProgressiveProxyService;
import com.github.klboke.kkrepo.server.runtime.DownloadHandoff;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRequestAttributes;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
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
import org.springframework.http.HttpHeaders;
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
    return serverBaseUrl(request) + request.getContextPath() + RepositoryUrlPrefix.path(request) + name;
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
