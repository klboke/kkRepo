package com.github.klboke.kkrepo.server.securityscan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class SecurityScanRequestsTest {
  @Test
  void usesTheLastReturnedRowAsCursorOnlyWhenThereAreMoreResults() {
    var candidates = List.of(20L, 9L, 2L);
    var first = SecurityScanRequests.cursorPage(candidates, 2, id -> id);
    assertEquals(List.of(20L, 9L), first.items());
    assertEquals(9L, first.nextAfter());
    assertNull(SecurityScanRequests.cursorPage(candidates, 3, id -> id).nextAfter());
    assertEquals(50, SecurityScanRequests.limit(0));
    assertEquals(200, SecurityScanRequests.limit(201));
  }

  @Test
  void appliesTheQueryLimitAfterTrimming() {
    assertNull(SecurityScanRequests.normalizedQuery("  "));
    String max = "a".repeat(200);
    assertEquals(max, SecurityScanRequests.normalizedQuery(" " + max + " "));
    var error = assertThrows(ResponseStatusException.class,
        () -> SecurityScanRequests.normalizedQuery(max + "b"));
    assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
  }
}
