package com.github.klboke.kkrepo.server.maven;

import com.github.klboke.kkrepo.server.RepositoryProtocolController;
import com.github.klboke.kkrepo.server.releaseage.ReleaseAgeDeniedException;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(assignableTypes = RepositoryProtocolController.class)
public class MavenErrorAdvice {
  @ExceptionHandler(MavenExceptions.MavenNotFoundException.class)
  public ResponseEntity<Map<String, Object>> notFound(MavenExceptions.MavenNotFoundException e) {
    return body(HttpStatus.NOT_FOUND, e.getMessage());
  }

  @ExceptionHandler(MavenExceptions.LayoutPolicyViolation.class)
  public ResponseEntity<Map<String, Object>> layout(MavenExceptions.LayoutPolicyViolation e) {
    return body(HttpStatus.BAD_REQUEST, e.getMessage());
  }

  @ExceptionHandler(MavenExceptions.VersionPolicyViolation.class)
  public ResponseEntity<Map<String, Object>> version(MavenExceptions.VersionPolicyViolation e) {
    return body(HttpStatus.BAD_REQUEST, e.getMessage());
  }

  @ExceptionHandler(MavenExceptions.WritePolicyDenied.class)
  public ResponseEntity<Map<String, Object>> writeDenied(MavenExceptions.WritePolicyDenied e) {
    return body(HttpStatus.BAD_REQUEST, e.getMessage());
  }

  @ExceptionHandler(MavenExceptions.BadRequestException.class)
  public ResponseEntity<Map<String, Object>> badRequest(MavenExceptions.BadRequestException e) {
    return body(HttpStatus.BAD_REQUEST, e.getMessage());
  }

  @ExceptionHandler(MavenExceptions.MethodNotAllowed.class)
  public ResponseEntity<Map<String, Object>> method(MavenExceptions.MethodNotAllowed e) {
    return body(HttpStatus.METHOD_NOT_ALLOWED, e.getMessage());
  }

  @ExceptionHandler(MavenExceptions.BadUpstreamException.class)
  public ResponseEntity<Map<String, Object>> upstream(MavenExceptions.BadUpstreamException e) {
    return body(HttpStatus.BAD_GATEWAY, e.getMessage());
  }

  /** Go, Maven and PyPI proxies quarantine too-new artifacts with 403 (npm keeps its 404). */
  @ExceptionHandler(ReleaseAgeDeniedException.class)
  public ResponseEntity<Map<String, Object>> releaseAgeDenied(ReleaseAgeDeniedException e) {
    return ResponseEntity.status(HttpStatus.FORBIDDEN)
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .body(Map.of("success", false, "error", e.getMessage()));
  }

  private ResponseEntity<Map<String, Object>> body(HttpStatus status, String message) {
    // This is ordinary JSON, not RFC 9457. Maven 3.10 advertises problem+json and
    // otherwise misclassifies missing metadata as a fatal transfer failure.
    return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(Map.of(
        "status", status.value(),
        "error", status.getReasonPhrase(),
        "message", message == null ? status.getReasonPhrase() : message));
  }
}
