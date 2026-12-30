package com.github.klboke.kkrepo.server.upload;

import com.github.klboke.kkrepo.protocol.ohpm.OhpmException;
import com.github.klboke.kkrepo.protocol.pypi.PypiExceptions;
import com.github.klboke.kkrepo.server.ansible.AnsibleGalaxyExceptions;
import com.github.klboke.kkrepo.server.cargo.CargoExceptions;
import com.github.klboke.kkrepo.server.npm.NpmExceptions;
import com.github.klboke.kkrepo.server.pub.PubExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.swift.SwiftExceptions;
import java.io.IOException;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(assignableTypes = ComponentUploadController.class)
public class ComponentUploadErrorAdvice {
  @ExceptionHandler(com.github.klboke.kkrepo.protocol.winget.WingetProtocol.Failure.class)
  public ResponseEntity<Map<String, String>> wingetFailure(
      com.github.klboke.kkrepo.protocol.winget.WingetProtocol.Failure e) {
    return body(HttpStatus.valueOf(e.status), e.getMessage());
  }

  @ExceptionHandler(OhpmException.class)
  public ResponseEntity<Map<String, Object>> ohpmFailure(OhpmException error) {
    return ResponseEntity.status(error.status()).body(error.response());
  }

  @ExceptionHandler({UploadValidationException.class, IllegalArgumentException.class})
  public ResponseEntity<Map<String, String>> badRequest(RuntimeException e) {
    return body(HttpStatus.BAD_REQUEST, e.getMessage());
  }

  @ExceptionHandler(IOException.class)
  public ResponseEntity<Map<String, String>> badUpload(IOException e) {
    return body(HttpStatus.BAD_REQUEST, e.getMessage());
  }

  @ExceptionHandler(SwiftExceptions.SwiftException.class)
  public ResponseEntity<Map<String, String>> swiftFailure(
      SwiftExceptions.SwiftException e) {
    return body(HttpStatus.valueOf(e.status()), e.getMessage());
  }

  @ExceptionHandler(AnsibleGalaxyExceptions.GalaxyException.class)
  public ResponseEntity<Map<String, String>> ansibleFailure(
      AnsibleGalaxyExceptions.GalaxyException e) {
    return body(HttpStatus.valueOf(e.status()), e.getMessage());
  }

  @ExceptionHandler({
      RepositoryExceptions.NotFoundException.class,
      NpmExceptions.NpmNotFoundException.class,
      PypiExceptions.PypiNotFoundException.class,
      CargoExceptions.CargoNotFoundException.class,
      PubExceptions.PubNotFoundException.class})
  public ResponseEntity<Map<String, String>> notFound(RuntimeException e) {
    return body(HttpStatus.NOT_FOUND, e.getMessage());
  }

  @ExceptionHandler({
      RepositoryExceptions.LayoutPolicyViolation.class,
      RepositoryExceptions.VersionPolicyViolation.class,
      RepositoryExceptions.WritePolicyDenied.class,
      RepositoryExceptions.BadRequestException.class,
      NpmExceptions.BadRequestException.class,
      NpmExceptions.WritePolicyDenied.class,
      PypiExceptions.BadRequestException.class,
      PypiExceptions.WritePolicyDenied.class,
      CargoExceptions.BadRequestException.class,
      CargoExceptions.WritePolicyDenied.class,
      PubExceptions.BadRequestException.class,
      PubExceptions.WritePolicyDenied.class})
  public ResponseEntity<Map<String, String>> invalidContent(RuntimeException e) {
    return body(HttpStatus.BAD_REQUEST, e.getMessage());
  }

  @ExceptionHandler({
      RepositoryExceptions.MethodNotAllowed.class,
      NpmExceptions.MethodNotAllowed.class,
      PypiExceptions.MethodNotAllowed.class,
      CargoExceptions.MethodNotAllowed.class,
      PubExceptions.MethodNotAllowed.class})
  public ResponseEntity<Map<String, String>> methodNotAllowed(RuntimeException e) {
    return body(HttpStatus.METHOD_NOT_ALLOWED, e.getMessage());
  }

  private ResponseEntity<Map<String, String>> body(HttpStatus status, String message) {
    return ResponseEntity.status(status)
        .body(Map.of("error", message == null ? status.getReasonPhrase() : message));
  }
}
