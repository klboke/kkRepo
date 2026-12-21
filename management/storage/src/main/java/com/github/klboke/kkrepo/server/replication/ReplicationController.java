package com.github.klboke.kkrepo.server.replication;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import com.github.klboke.kkrepo.storage.file.config.FileStorageProperties;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
final class ReplicationController {
  private static final Set<String> FIELDS = Set.of(
      "transport", "interval", "concurrency", "batchSize", "bandwidth", "verifyAll");
  private final String database;
  private final URI endpoint;
  private final String token;
  private final ObjectMapper json;
  private final SecurityManagementService security;
  private final HttpClient client;

  ReplicationController(FileStorageProperties files,
      @Value("${kkrepo.database.type:mysql}") String database,
      ObjectMapper json, SecurityManagementService security) {
    this.database = database.trim().toUpperCase(Locale.ROOT);
    this.endpoint = files.getRegionalPort() == 0 ? null
        : URI.create("http://127.0.0.1:" + files.getRegionalPort() + "/settings");
    this.token = files.getRegionalToken();
    this.json = json;
    this.security = security;
    this.client = endpoint == null ? null : HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
        .connectTimeout(Duration.ofSeconds(2)).version(HttpClient.Version.HTTP_1_1).build();
  }

  @GetMapping(value = "/admin/replication", produces = MediaType.TEXT_HTML_VALUE)
  ResponseEntity<Void> page() {
    return ResponseEntity.status(302).cacheControl(CacheControl.noStore())
        .location(URI.create("/admin/#admin/system/blob-sync")).build();
  }

  @GetMapping("/internal/replication")
  ResponseEntity<?> settings(HttpServletRequest request) {
    var subject = (AuthenticatedSubject) request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE);
    if (subject == null) return ResponseEntity.status(403).build();
    var info = new LinkedHashMap<String, Object>();
    info.put("readOnly", false);
    info.put("database", database);
    info.put("configured", endpoint != null);
    info.put("editable", endpoint != null
        && security.decide(subject.permissionSubject(), "nexus:settings:update").allowed());
    if (endpoint != null) {
      var response = worker(null, false);
      if (response.getStatusCode().is2xxSuccessful()) info.put("worker", response.getBody());
    }
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(info);
  }

  @PutMapping(value = "/internal/replication", consumes = MediaType.APPLICATION_JSON_VALUE,
      headers = "X-KkRepo-Settings=replication")
  ResponseEntity<?> update(@RequestBody Map<String, Object> values) {
    if (endpoint == null) return ResponseEntity.status(409).build();
    if (values.isEmpty() || !FIELDS.containsAll(values.keySet())) {
      return ResponseEntity.badRequest().build();
    }
    return worker(values, false);
  }

  @PostMapping(value = "/internal/replication", headers = "X-KkRepo-Settings=replication")
  ResponseEntity<?> sync() {
    if (endpoint == null) return ResponseEntity.status(409).build();
    return worker(null, true);
  }

  private ResponseEntity<?> worker(Map<String, Object> values, boolean sync) {
    try {
      var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(4))
          .header("Authorization", "Bearer " + token);
      if (sync) {
        request.POST(HttpRequest.BodyPublishers.noBody());
      } else if (values != null) {
        request.header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(values)));
      }
      var result = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
      if (result.statusCode() == 200) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(json.readValue(result.body(), Map.class));
      }
      if (result.statusCode() == 400 || result.statusCode() == 409) {
        return ResponseEntity.status(result.statusCode()).build();
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } catch (IOException unavailable) {
      // Keep local mode and the database visible even if the transfer worker is offline.
    }
    return ResponseEntity.status(503).build();
  }
}
