package com.github.klboke.kkrepo.server.npm;

import com.github.klboke.kkrepo.server.RepositoryProtocolController;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(assignableTypes = RepositoryProtocolController.class)
public class NpmErrorAdvice {
  @ExceptionHandler(NpmExceptions.NpmNotFoundException.class)
  public ResponseEntity<Map<String, Object>> npmNotFound(NpmExceptions.NpmNotFoundException e) {
    return npmBody(HttpStatus.NOT_FOUND, e.getMessage());
  }

  @ExceptionHandler(NpmExceptions.BadRequestException.class)
  public ResponseEntity<Map<String, Object>> npmBadRequest(NpmExceptions.BadRequestException e) {
    return npmBody(HttpStatus.BAD_REQUEST, e.getMessage());
  }

  @ExceptionHandler(NpmExceptions.WritePolicyDenied.class)
  public ResponseEntity<Map<String, Object>> npmWriteDenied(NpmExceptions.WritePolicyDenied e) {
    return npmBody(HttpStatus.BAD_REQUEST, e.getMessage());
  }

  @ExceptionHandler(NpmExceptions.ReleaseAgeDenied.class)
  public ResponseEntity<Map<String, Object>> npmReleaseAgeDenied(NpmExceptions.ReleaseAgeDenied e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND)
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .body(Map.of(
            "success", false,
            "error", e.getMessage() == null ? HttpStatus.NOT_FOUND.getReasonPhrase() : e.getMessage()));
  }

  @ExceptionHandler(NpmExceptions.MethodNotAllowed.class)
  public ResponseEntity<Map<String, Object>> npmMethod(NpmExceptions.MethodNotAllowed e) {
    return npmBody(HttpStatus.METHOD_NOT_ALLOWED, e.getMessage());
  }

  @ExceptionHandler(NpmExceptions.BadUpstreamException.class)
  public ResponseEntity<Map<String, Object>> npmUpstream(NpmExceptions.BadUpstreamException e) {
    return npmBody(HttpStatus.BAD_GATEWAY, e.getMessage());
  }

  private ResponseEntity<Map<String, Object>> npmBody(HttpStatus status, String message) {
    return ResponseEntity.status(status).body(Map.of(
        "success", false,
        "error", message == null ? status.getReasonPhrase() : message));
  }
}
