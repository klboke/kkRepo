package com.github.klboke.kkrepo.server.cargo;

import com.github.klboke.kkrepo.server.RepositoryProtocolController;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(assignableTypes = RepositoryProtocolController.class)
public class CargoErrorAdvice {
  @ExceptionHandler(CargoExceptions.CargoNotFoundException.class)
  public ResponseEntity<Map<String, Object>> cargoNotFound(CargoExceptions.CargoNotFoundException e) {
    return cargoBody(HttpStatus.NOT_FOUND, e.getMessage());
  }

  @ExceptionHandler(CargoExceptions.CargoIndexNotFoundException.class)
  public ResponseEntity<Void> cargoIndexNotFound(CargoExceptions.CargoIndexNotFoundException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
  }

  @ExceptionHandler(CargoExceptions.BadRequestException.class)
  public ResponseEntity<Map<String, Object>> cargoBadRequest(CargoExceptions.BadRequestException e) {
    return cargoBody(HttpStatus.BAD_REQUEST, e.getMessage());
  }

  @ExceptionHandler(CargoExceptions.WritePolicyDenied.class)
  public ResponseEntity<Map<String, Object>> cargoWriteDenied(CargoExceptions.WritePolicyDenied e) {
    return cargoBody(HttpStatus.BAD_REQUEST, e.getMessage());
  }

  @ExceptionHandler(CargoExceptions.MethodNotAllowed.class)
  public ResponseEntity<Map<String, Object>> cargoMethod(CargoExceptions.MethodNotAllowed e) {
    return cargoBody(HttpStatus.METHOD_NOT_ALLOWED, e.getMessage());
  }

  @ExceptionHandler(CargoExceptions.BadUpstreamException.class)
  public ResponseEntity<Map<String, Object>> cargoUpstream(CargoExceptions.BadUpstreamException e) {
    return cargoBody(HttpStatus.BAD_GATEWAY, e.getMessage());
  }

  @SuppressWarnings("unchecked")
  private ResponseEntity<Map<String, Object>> cargoBody(HttpStatus status, String message) {
    return ResponseEntity.status(status).body(CargoResponses.errorBody(
        message == null ? status.getReasonPhrase() : message));
  }
}
