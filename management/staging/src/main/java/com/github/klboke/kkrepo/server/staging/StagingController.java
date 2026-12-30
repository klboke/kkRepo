package com.github.klboke.kkrepo.server.staging;

import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingManifestRecord;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.staging.StagingService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Internal API for multi-repository staging sessions.
 *
 * <p>Files are never uploaded here: they are addressed through the session URL
 * {@code /staging/<session>/repository/<repository>/<path>}, which the repository security filter
 * authorizes like any repository request.
 */
@RestController
@RequestMapping("/internal/staging")
@org.springframework.aot.hint.annotation.RegisterReflectionForBinding({
    StagingService.CreateSessionRequest.class,
    StagingService.StagingSessionView.class,
    StagingService.StagingRepositoryView.class,
    StagingService.StagingItemView.class,
    StagingService.StagingReport.class,
    StagingService.StagingWriteResult.class,
    StagingController.AddRepositoryRequest.class,
    com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingSessionRecord.class
})
public class StagingController {
  private final StagingServiceImpl staging;

  public StagingController(StagingServiceImpl staging) {
    this.staging = staging;
  }

  @PostMapping("/sessions")
  public StagingService.StagingSessionView create(
      @RequestBody StagingService.CreateSessionRequest request,
      HttpServletRequest servlet) {
    return staging.create(request, subject(servlet), ClientAddress.from(servlet));
  }

  @GetMapping("/sessions")
  public List<StagingService.StagingSessionView> list(
      @RequestParam(value = "state", required = false) String state,
      @RequestParam(value = "limit", defaultValue = "50") int limit,
      HttpServletRequest servlet) {
    return staging.list(state, limit, subject(servlet));
  }

  @GetMapping("/sessions/{id}")
  public StagingService.StagingSessionView get(
      @PathVariable("id") long id, HttpServletRequest servlet) {
    return staging.get(id, subject(servlet));
  }

  @PostMapping("/sessions/{id}/repositories")
  public StagingService.StagingSessionView addRepository(
      @PathVariable("id") long id,
      @RequestBody AddRepositoryRequest request,
      HttpServletRequest servlet) {
    if (request == null || request.repository() == null || request.repository().isBlank()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "repository is required");
    }
    return staging.addRepository(
        id, request.repository().trim(), subject(servlet), ClientAddress.from(servlet));
  }

  @DeleteMapping("/sessions/{id}/repositories/{repositoryId}")
  public StagingService.StagingSessionView removeRepository(
      @PathVariable("id") long id,
      @PathVariable("repositoryId") long repositoryId,
      HttpServletRequest servlet) {
    return staging.removeRepository(
        id, repositoryId, subject(servlet), ClientAddress.from(servlet));
  }

  @GetMapping("/sessions/{id}/items")
  public List<StagingService.StagingItemView> items(
      @PathVariable("id") long id, HttpServletRequest servlet) {
    return staging.items(id, subject(servlet));
  }

  @PostMapping("/sessions/{id}/freeze")
  public StagingService.StagingSessionView freeze(
      @PathVariable("id") long id, HttpServletRequest servlet) {
    return staging.freeze(id, subject(servlet), ClientAddress.from(servlet));
  }

  @GetMapping("/sessions/{id}/manifest")
  public Map<String, Object> manifest(
      @PathVariable("id") long id, HttpServletRequest servlet) {
    StagingManifestRecord manifest = staging.manifest(id, subject(servlet))
        .orElseThrow(() -> new ResponseStatusException(
            HttpStatus.NOT_FOUND, "The session is not frozen yet"));
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("sessionId", manifest.sessionId());
    fields.put("manifestSha256", manifest.manifestSha256());
    fields.put("itemCount", manifest.itemCount());
    fields.put("createdAt", String.valueOf(manifest.createdAt()));
    fields.put("manifest", manifest.manifest());
    return fields;
  }

  @PostMapping("/sessions/{id}/preflight")
  public StagingService.StagingReport preflight(
      @PathVariable("id") long id, HttpServletRequest servlet) {
    return staging.preflight(id, subject(servlet), ClientAddress.from(servlet));
  }

  @PostMapping("/sessions/{id}/promote")
  public StagingService.StagingReport promote(
      @PathVariable("id") long id, HttpServletRequest servlet) {
    return staging.promote(id, subject(servlet), ClientAddress.from(servlet));
  }

  @PostMapping("/sessions/{id}/cancel")
  public StagingService.StagingSessionView cancel(
      @PathVariable("id") long id, HttpServletRequest servlet) {
    return staging.cancel(id, subject(servlet), ClientAddress.from(servlet));
  }

  @GetMapping("/sessions/{id}/report")
  public StagingService.StagingReport report(
      @PathVariable("id") long id, HttpServletRequest servlet) {
    return staging.report(id, subject(servlet));
  }

  @ExceptionHandler(ResponseStatusException.class)
  public ResponseEntity<Map<String, Object>> refused(ResponseStatusException error) {
    return refusal(error);
  }

  /** Same body as a refused repository request, so the caller learns which file is concerned. */
  static ResponseEntity<Map<String, Object>> refusal(ResponseStatusException error) {
    HttpStatus status = HttpStatus.valueOf(error.getStatusCode().value());
    return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(Map.of(
        "status", status.value(),
        "error", status.getReasonPhrase(),
        "message", error.getReason() == null ? status.getReasonPhrase() : error.getReason()));
  }

  private static PermissionSubject subject(HttpServletRequest request) {
    Object subject = request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE);
    if (subject instanceof AuthenticatedSubject authenticated
        && authenticated.permissionSubject() != null) {
      return authenticated.permissionSubject();
    }
    throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required");
  }

  public record AddRepositoryRequest(String repository) {
  }
}
