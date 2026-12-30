package com.github.klboke.kkrepo.server.staging;

import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingSessionRecord;
import com.github.klboke.kkrepo.server.routing.RepositoryHttpController;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolDispatcher;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRequestAttributes;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.staging.StagingService;
import com.github.klboke.kkrepo.staging.StagingSessions;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * HTTP entry point for staging session URLs,
 * {@code /staging/<session>/repository/<repository>/<path>}.
 *
 * <p>Reads run the normal hosted read path with the view of the session. Writes always go to the
 * session. The repository security filter authorizes the request, resolves the session once and
 * refuses every repository that the session does not hold before this controller runs.
 */
@RestController
@RequestMapping(StagingSessions.SESSION_URL_PREFIX + "/{sessionKey}/repository/{name}")
public class StagingSessionContentController implements RepositoryHttpController {
  static final String SESSION_ACTION_HEADER = "X-KkRepo-Staging-Action";
  static final String SESSION_ID_HEADER = "X-KkRepo-Staging-Session";

  private final StagingServiceImpl staging;
  private final RepositoryProtocolDispatcher protocols;
  private final RepositoryRuntimeRegistry runtimes;

  public StagingSessionContentController(
      StagingServiceImpl staging,
      RepositoryProtocolDispatcher protocols,
      RepositoryRuntimeRegistry runtimes) {
    this.staging = staging;
    this.protocols = protocols;
    this.runtimes = runtimes;
  }

  @GetMapping("/**")
  public ResponseEntity<StreamingResponseBody> get(
      @PathVariable("name") String name, HttpServletRequest request) {
    return read(name, request, HttpMethod.GET);
  }

  @RequestMapping(value = "/**", method = RequestMethod.HEAD)
  public ResponseEntity<Void> head(
      @PathVariable("name") String name, HttpServletRequest request) {
    return read(name, request, HttpMethod.HEAD);
  }

  @SuppressWarnings("unchecked")
  private <T> ResponseEntity<T> read(String name, HttpServletRequest request, HttpMethod method) {
    if (!(request.getAttribute(RepositoryRequestAttributes.STAGING_SESSION_RECORD)
        instanceof StagingSessionRecord session)) {
      throw new RepositoryExceptions.NotFoundException("Staging session not found");
    }
    request.setAttribute(RepositoryRequestAttributes.CONTENT_VIEW, staging.contentView(session));
    return (ResponseEntity<T>) protocols.dispatchRead(name, request, method);
  }

  @PutMapping("/**")
  public ResponseEntity<?> put(
      @PathVariable("sessionKey") String sessionKey,
      @PathVariable("name") String name,
      HttpServletRequest request) throws IOException {
    StagingService.StagingWriteResult result = staging.putRequest(
        runtime(name, request), sessionKey, path(request), request, subject(request),
        ClientAddress.from(request));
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
    staging.deleteStaged(runtime(name, request), sessionKey, path(request), subject(request),
        ClientAddress.from(request));
    return ResponseEntity.noContent().build();
  }

  @ExceptionHandler(ResponseStatusException.class)
  public ResponseEntity<Map<String, Object>> refused(ResponseStatusException error) {
    return StagingController.refusal(error);
  }

  private RepositoryRuntime runtime(String name, HttpServletRequest request) {
    if (request.getAttribute(RepositoryRequestAttributes.REPOSITORY_RECORD)
        instanceof RepositoryRecord repository && name.equals(repository.name())) {
      return runtimes.resolve(repository).orElseThrow(
          () -> new RepositoryExceptions.NotFoundException("Repository not found: " + name));
    }
    throw new RepositoryExceptions.NotFoundException("Repository not found: " + name);
  }

  /** The security filter sets this path for every session request. */
  private static String path(HttpServletRequest request) {
    return (String) request.getAttribute(RepositoryRequestAttributes.NORMALIZED_REPOSITORY_PATH);
  }

  private static PermissionSubject subject(HttpServletRequest request) {
    return request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE)
        instanceof AuthenticatedSubject authenticated ? authenticated.permissionSubject() : null;
  }
}
