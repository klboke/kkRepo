package com.github.klboke.kkrepo.server.management;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class NexusStatusControllerTest {
  private final NexusStatusController controller = new NexusStatusController();

  @Test
  void statusDescribesTheNexusCompatibleProduct() {
    NexusStatusController.StatusXo status = controller.status();

    assertEquals("kkrepo", status.productName());
    assertEquals("Community", status.edition());
    assertEquals("dev", status.version());
    assertTrue(status.available());
    Instant.parse(status.timestamp());
  }

  @Test
  void checkReportsAvailabilityHealthAndATimestamp() {
    Map<String, Object> check = controller.check();

    assertEquals(true, check.get("available"));
    assertEquals(true, check.get("healthy"));
    Instant.parse((String) check.get("timestamp"));
  }

  @Test
  void writableAndReadOnlyExposeTheNexusHttpContract() {
    assertEquals(HttpStatus.OK, controller.writable().getStatusCode());
    assertEquals(HttpStatus.METHOD_NOT_ALLOWED, controller.readOnly().getStatusCode());
  }
}
