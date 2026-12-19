package com.github.klboke.kkrepo.server.replication;

import com.github.klboke.kkrepo.storage.file.ReplicaBlobFetcher;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
@ConditionalOnProperty(name = "kkrepo.read-only", havingValue = "true")
@Order(Ordered.HIGHEST_PRECEDENCE)
final class ReplicaErrorAdvice {
  @ExceptionHandler(ReplicaBlobFetcher.Unavailable.class)
  ResponseEntity<Void> unavailable() {
    return ResponseEntity.status(503).header("Retry-After", "5").build();
  }
}
