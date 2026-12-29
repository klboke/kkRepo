package com.github.klboke.kkrepo.server.staging;

import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.config.RepositoryUrlPrefix;
import com.github.klboke.kkrepo.server.http.ConditionalResponses;
import com.github.klboke.kkrepo.server.runtime.RepositoryDispatchPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRequestAttributes;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolDispatcher;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import com.github.klboke.kkrepo.staging.StagingService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * HTTP entry point for staging session URLs.
 *
 * <p>{@code /staging/<session>/repository/<repository>/<path>} serves the session view of hosted
 * Raw and Maven repositories: a staged file is returned with exactly the bytes promotion will
 * publish at that URL, and every other path falls back to live content. Writes always go to the
 * session, a DELETE removes a staged file (409 for a path the session does not hold), and group,
 * proxy or unsupported formats are refused with 409 by the security filter before this controller
 * runs.
 *
 * <p>Authentication and the repository permission decision are applied by the repository security
 * filter; the session resolution once per request is also the filter's work, shared through
 * request attributes.
 */
@RestController
@RequestMapping(StagingSessionContentController.SESSION_URL_PREFIX + "/{sessionKey}"
    + "/repository/{name}")
public class StagingSessionContentController
    implements com.github.klboke.kkrepo.server.routing.RepositoryHttpController {
  /** Fixed prefix of the session URL; also recognized by the repository security filter. */
  public static final String SESSION_URL_PREFIX = "/staging";
  static final String SESSION_ACTION_HEADER = "X-KkRepo-Staging-Action";
  static final String SESSION_ID_HEADER = "X-KkRepo-Staging-Session";

  private final StagingServiceImpl staging;
  private final RepositoryProtocolDispatcher protocols;
  private final RepositoryRuntimeRegistry runtimes;
  private final ForwardedHeaderPolicy forwardedHeaderPolicy;
  private RepositoryDispatchPolicy routingPolicy;

  public StagingSessionContentController(
      StagingServiceImpl staging,
      RepositoryProtocolDispatcher protocols,
      RepositoryRuntimeRegistry runtimes,
      ForwardedHeaderPolicy forwardedHeaderPolicy) {
    this.staging = staging;
    this.protocols = protocols;
    this.runtimes = runtimes;
    this.forwardedHeaderPolicy = forwardedHeaderPolicy;
  }

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setRoutingPolicy(RepositoryDispatchPolicy policy) {
    this.routingPolicy = policy;
  }

  @GetMapping("/**")
  public ResponseEntity<StreamingResponseBody> get(
      @PathVariable("sessionKey") String sessionKey,
      @PathVariable("name") String name,
      HttpServletRequest request) {
    return cast(read(sessionKey, name, request, false));
  }

  @RequestMapping(value = "/**", method = RequestMethod.HEAD)
  public ResponseEntity<Void> head(
      @PathVariable("sessionKey") String sessionKey,
      @PathVariable("name") String name,
      HttpServletRequest request) {
    return cast(read(sessionKey, name, request, true));
  }

  @PutMapping("/**")
  public ResponseEntity<?> put(
      @PathVariable("sessionKey") String sessionKey,
      @PathVariable("name") String name,
      HttpServletRequest request) throws IOException {
    RepositoryRuntime runtime = runtime(name, request);
    String path = path(name, request);
    StagingService.StagingWriteResult result = staging.putRequest(
        runtime, sessionKey, path, request, subject(request), ClientAddress.from(request));
    return ResponseEntity.status(HttpStatus.CREATED)
        .header(SESSION_ID_HEADER, String.valueOf(result.sessionId()))
        .header(SESSION_ACTION_HEADER, result.action())
        .build();
  }

  @DeleteMapping("/**")
  public ResponseEntity<?> delete(
      @PathVariable("sessionKey") String sessionKey,
      @PathVariable("name") String name,
      HttpServletRequest request) {
    RepositoryRuntime runtime = runtime(name, request);
    String path = path(name, request);
    staging.deleteStaged(runtime, sessionKey, path, subject(request), ClientAddress.from(request));
    return ResponseEntity.noContent().build();
  }

  private ResponseEntity<?> read(
      String sessionKey, String name, HttpServletRequest request, boolean headOnly) {
    RepositoryRuntime runtime = runtime(name, request);
    String path = path(name, request);
    Object sessionAttribute =
        request.getAttribute(RepositoryRequestAttributes.STAGING_SESSION_RECORD);
    if (!(sessionAttribute
        instanceof com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingSessionRecord
            session)) {
      throw new RepositoryExceptions.NotFoundException("Staging session not found");
    }
    Optional<RepositoryResponse> staged = staging.getStagedContent(
        runtime, session, path, headOnly, subject(request), repositoryBaseUrl(runtime, request));
    if (staged.isEmpty()) {
      // Not staged: the session view of this path is the live content.
      return protocols.dispatchRead(name, request, headOnly ? HttpMethod.HEAD : HttpMethod.GET);
    }
    RepositoryResponse response = staged.get();
    return headOnly
        ? headResponse(response, request)
        : streamingResponse(response, request);
  }

  private RepositoryRuntime runtime(String name, HttpServletRequest request) {
    Object record = request.getAttribute(RepositoryRequestAttributes.REPOSITORY_RECORD);
    if (!(record instanceof RepositoryRecord repository) || !name.equals(repository.name())) {
      throw new RepositoryExceptions.NotFoundException("Repository not found: " + name);
    }
    RepositoryRuntime runtime = runtimes.resolve(repository)
        .orElseThrow(() -> new RepositoryExceptions.NotFoundException(
            "Repository not found: " + name));
    String path = path(name, request);
    if (routingPolicy != null) {
      runtime = routingPolicy.prepareForDispatch(runtime, path, request);
    }
    return runtime;
  }

  private static String path(String name, HttpServletRequest request) {
    Object normalized = request.getAttribute(
        RepositoryRequestAttributes.NORMALIZED_REPOSITORY_PATH);
    if (normalized instanceof String path) return path;
    String uri = request.getRequestURI();
    String root = request.getContextPath() + SESSION_URL_PREFIX + "/" + name;
    if (uri.startsWith(root + "/")) {
      return uri.substring(root.length() + 1);
    }
    return "";
  }

  private String repositoryBaseUrl(RepositoryRuntime runtime, HttpServletRequest request) {
    String prefix = forwardedHeaderPolicy != null
        ? forwardedHeaderPolicy.serverBaseUrl(request)
        : request.getScheme() + "://" + request.getServerName()
            + (request.getServerPort() > 0 ? ":" + request.getServerPort() : "");
    return prefix + request.getContextPath() + RepositoryUrlPrefix.path(request) + runtime.name();
  }

  private static com.github.klboke.kkrepo.auth.PermissionSubject subject(
      HttpServletRequest request) {
    Object value = request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE);
    if (value instanceof AuthenticatedSubject authenticated) {
      return authenticated.permissionSubject();
    }
    return null;
  }

  private static ResponseEntity<?> headResponse(
      RepositoryResponse response, HttpServletRequest request) {
    if (ConditionalResponses.shouldReturnNotModified(
        request, response.status(), response.etag(), response.lastModified())) {
      response.closeBodyIfOpen();
      return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
          .headers(notModifiedHeaders(response)).build();
    }
    return ResponseEntity.status(response.status())
        .headers(responseHeaders(response, true)).build();
  }

  private static ResponseEntity<StreamingResponseBody> streamingResponse(
      RepositoryResponse response, HttpServletRequest request) {
    if (ConditionalResponses.shouldReturnNotModified(
        request, response.status(), response.etag(), response.lastModified())) {
      response.closeBodyIfOpen();
      return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
          .headers(notModifiedHeaders(response)).build();
    }
    org.springframework.http.HttpHeaders headers = responseHeaders(response, true);
    if (!response.hasBody()) {
      return ResponseEntity.status(response.status()).headers(headers).body(null);
    }
    InputStream body = response.body();
    long contentLength = response.contentLength();
    StreamingResponseBody streaming = output ->
        com.github.klboke.kkrepo.server.blob.TempBlobFiles.copyResponse(body, output, request, contentLength);
    return ResponseEntity.status(response.status()).headers(headers).body(streaming);
  }

  private static org.springframework.http.HttpHeaders notModifiedHeaders(
      RepositoryResponse response) {
    org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
    ConditionalResponses.addValidators(headers, response.etag(), response.lastModified());
    return headers;
  }

  private static org.springframework.http.HttpHeaders responseHeaders(
      RepositoryResponse response, boolean entityHeaders) {
    org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
    if (entityHeaders && response.contentType() != null) {
      try {
        headers.setContentType(MediaType.parseMediaType(response.contentType()));
      } catch (RuntimeException ignored) {
        headers.add(org.springframework.http.HttpHeaders.CONTENT_TYPE, response.contentType());
      }
    }
    if (entityHeaders && response.contentLength() > 0) {
      headers.setContentLength(response.contentLength());
    }
    ConditionalResponses.addValidators(headers, response.etag(), response.lastModified());
    response.headers().forEach(headers::add);
    return headers;
  }

  @SuppressWarnings("unchecked")
  private static <T> ResponseEntity<T> cast(ResponseEntity<?> response) {
    return (ResponseEntity<T>) response;
  }
}
