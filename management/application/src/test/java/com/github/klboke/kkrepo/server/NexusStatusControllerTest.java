package com.github.klboke.kkrepo.server;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import com.github.klboke.kkrepo.persistence.jdbc.api.ManagementStatusDao;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.web.server.ResponseStatusException;

class NexusStatusControllerTest {
  @Test
  void readinessDatabaseAndSchedulerHeartbeatsAreIndependent() {
    var availability = mock(ApplicationAvailability.class);
    var dao = mock(ManagementStatusDao.class);
    var controller = new NexusStatusController(availability, dao, "cleanup", "local");
    when(availability.getReadinessState()).thenReturn(ReadinessState.REFUSING_TRAFFIC);
    assertEquals(503, controller.status().getStatusCode().value());
    assertEquals(503, controller.writable().getStatusCode().value());
    verifyNoInteractions(dao);
    when(availability.getReadinessState()).thenReturn(ReadinessState.ACCEPTING_TRAFFIC);
    assertEquals(200, controller.status().getStatusCode().value());
    when(dao.writable()).thenReturn(true, false).thenThrow(new DataAccessResourceFailureException("offline"));
    var writable = controller.writable();
    assertEquals(200, writable.getStatusCode().value());
    assertEquals("Nexus/3.97.0-13 (KKREPO)", writable.getHeaders().getFirst("Server"));
    assertNull(writable.getBody());
    assertEquals(503, controller.writable().getStatusCode().value());
    assertEquals(503, controller.writable().getStatusCode().value());
    assertTrue(controller.check().get("Database").toString().contains("healthy=false"));
    assertEquals("local", controller.cluster().getFirst().get("nodeId"));
    when(dao.activeSchedulers(eq("cleanup"), anyLong())).thenReturn(List.of("first1798043170493", "second"));
    assertEquals(2, controller.cluster().size());
    assertEquals("first", controller.cluster().getFirst().get("hostname"));
    assertEquals("second", controller.node("second").get("nodeId"));
    assertThrows(ResponseStatusException.class, () -> controller.node("absent"));
  }
}
