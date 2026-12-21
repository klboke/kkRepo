package com.github.klboke.kkrepo.server.blob;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class RegionalErrorAdviceTest {
  @Test
  void unavailableStorageIsRetryableAndDoesNotExposeWorkerDetails() {
    var response = new RegionalErrorAdvice().unavailable();
    assertEquals(503, response.getStatusCode().value());
    assertEquals("5", response.getHeaders().getFirst("Retry-After"));
    assertNull(response.getBody());
  }
}
