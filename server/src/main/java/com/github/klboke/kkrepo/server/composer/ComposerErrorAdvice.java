package com.github.klboke.kkrepo.server.composer;

import com.github.klboke.kkrepo.server.RepositoryProtocolController;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(assignableTypes = RepositoryProtocolController.class)
public class ComposerErrorAdvice {
  @ExceptionHandler(ComposerExceptions.BadRequestException.class)
  public ResponseEntity<Map<String, Object>> composerBadRequest(ComposerExceptions.BadRequestException e) {
    HttpStatus status = HttpStatus.BAD_REQUEST;
    String message = e.getMessage();
    return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(Map.of(
        "status", status.value(),
        "error", status.getReasonPhrase(),
        "message", message == null ? status.getReasonPhrase() : message));
  }
}
