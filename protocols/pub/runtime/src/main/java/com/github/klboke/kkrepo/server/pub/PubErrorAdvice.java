package com.github.klboke.kkrepo.server.pub;

import com.github.klboke.kkrepo.protocol.pub.PubContentTypes;
import com.github.klboke.kkrepo.server.RepositoryProtocolController;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(assignableTypes = RepositoryProtocolController.class)
public class PubErrorAdvice {
  @ExceptionHandler(PubExceptions.PubNotFoundException.class)
  public ResponseEntity<Map<String, Object>> pubNotFound(PubExceptions.PubNotFoundException e) {
    return pubBody(HttpStatus.NOT_FOUND, e.getMessage());
  }

  // Preserve the shared controller's historical error response for unreadable form fields.
  @ExceptionHandler(RepositoryExceptions.InvalidMultipartFields.class)
  public ResponseEntity<Map<String, Object>> invalidMultipartFields() {
    return pubBody(HttpStatus.BAD_REQUEST, "Invalid Pub multipart fields");
  }

  @ExceptionHandler(PubExceptions.BadRequestException.class)
  public ResponseEntity<Map<String, Object>> pubBadRequest(PubExceptions.BadRequestException e) {
    return pubBody(HttpStatus.BAD_REQUEST, e.getMessage());
  }

  @ExceptionHandler(PubExceptions.WritePolicyDenied.class)
  public ResponseEntity<Map<String, Object>> pubWriteDenied(PubExceptions.WritePolicyDenied e) {
    return pubBody(HttpStatus.BAD_REQUEST, e.getMessage());
  }

  @ExceptionHandler(PubExceptions.MethodNotAllowed.class)
  public ResponseEntity<Map<String, Object>> pubMethod(PubExceptions.MethodNotAllowed e) {
    return pubBody(HttpStatus.METHOD_NOT_ALLOWED, e.getMessage());
  }

  @ExceptionHandler(PubExceptions.BadUpstreamException.class)
  public ResponseEntity<Map<String, Object>> pubUpstream(PubExceptions.BadUpstreamException e) {
    return pubBody(HttpStatus.BAD_GATEWAY, e.getMessage());
  }

  @SuppressWarnings("unchecked")
  private ResponseEntity<Map<String, Object>> pubBody(HttpStatus status, String message) {
    return ResponseEntity.status(status)
        .contentType(MediaType.parseMediaType(PubContentTypes.JSON))
        .body(PubResponses.errorBody(pubErrorCode(status), message == null ? status.getReasonPhrase() : message));
  }

  private static String pubErrorCode(HttpStatus status) {
    return switch (status) {
      case BAD_REQUEST -> "bad_request";
      case NOT_FOUND -> "not_found";
      case METHOD_NOT_ALLOWED -> "method_not_allowed";
      case BAD_GATEWAY -> "bad_upstream";
      default -> "pub_error";
    };
  }
}
