package com.github.klboke.kkrepo.server;

import com.github.klboke.kkrepo.persistence.jdbc.api.ManagementStatusDao;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/service/rest")
public class NexusStatusController {
  private final ApplicationAvailability availability;
  private final ManagementStatusDao status;
  private final String scheduler;
  private final String hostname;

  public NexusStatusController(ApplicationAvailability availability, ManagementStatusDao status,
      @Value("${spring.quartz.scheduler-name:kkrepo-cleanup}") String scheduler,
      @Value("${HOSTNAME:localhost}") String hostname) {
    this.availability = availability;
    this.status = status;
    this.scheduler = scheduler;
    this.hostname = hostname;
  }

  @GetMapping("/v1/status")
  public ResponseEntity<Void> status() {
    return ResponseEntity.status(ready() ? 200 : 503).build();
  }

  @GetMapping("/v1/status/writable")
  public ResponseEntity<Void> writable() {
    // Only the bootstrap endpoint advertises the REST dialect. The provider parses this
    // exact header grammar to select a client. KKREPO deliberately identifies our edition.
    return ResponseEntity.status(ready() && writableDatabase() ? 200 : 503)
        .header("Server", "Nexus/3.97.0-13 (KKREPO)").build();
  }

  @GetMapping("/v1/status/check")
  public Map<String, Object> check() {
    Instant now = Instant.now();
    return Map.of("Database", Map.of("healthy", writableDatabase(), "time", now.toEpochMilli(),
        "timestamp", now.toString()), "Application", Map.of("healthy", ready(),
        "time", now.toEpochMilli(), "timestamp", now.toString()));
  }

  @GetMapping("/beta/status/check/cluster")
  public List<Map<String, Object>> cluster() {
    // Quartz publishes a shared heartbeat. With scheduling disabled only the responding
    // node is known. Never manufacture health checks for another instance.
    List<String> nodes = status.activeSchedulers(scheduler, System.currentTimeMillis());
    if (nodes.isEmpty()) nodes = List.of(hostname);
    return nodes.stream().map(id -> Map.<String, Object>of(
        "nodeId", id, "hostname", schedulerHost(id), "results", Map.of())).toList();
  }

  // Quartz AUTO appends epoch milliseconds to the hostname. Respect custom instance IDs.
  private static String schedulerHost(String id) {
    int suffix = id.length() - 13;
    return suffix > 0 && id.substring(suffix).matches("1[0-9]{12}") ? id.substring(0, suffix) : id;
  }

  @GetMapping("/beta/status/check/{nodeId}")
  public Map<String, Object> node(@PathVariable("nodeId") String nodeId) {
    return cluster().stream().filter(node -> nodeId.equals(node.get("nodeId"))).findFirst()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
  }

  private boolean ready() {
    return availability.getReadinessState() == ReadinessState.ACCEPTING_TRAFFIC;
  }

  private boolean writableDatabase() {
    try {
      return status.writable();
    } catch (DataAccessException unavailable) {
      return false;
    }
  }
}
