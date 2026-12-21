package com.github.klboke.kkrepo.server.blob;

import com.github.klboke.kkrepo.storage.file.RegionalStorageUnavailable;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
final class RegionalErrorAdvice {
  @ExceptionHandler(RegionalStorageUnavailable.class)
  ResponseEntity<Void> unavailable() {
    return ResponseEntity.status(503).header("Retry-After", "5").build();
  }
}
