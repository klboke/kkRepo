package com.github.klboke.kkrepo.server.replication;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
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
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
final class ReplicationController {
  private static final Set<String> FIELDS = Set.of("transport", "interval", "onDemand");
  private final boolean readOnly;
  private final String database;
  private final URI endpoint;
  private final String token;
  private final ObjectMapper json;
  private final SecurityManagementService security;
  private final HttpClient client;

  ReplicationController(@Value("${kkrepo.read-only:false}") boolean readOnly,
      @Value("${kkrepo.replica.fetch-url:}") String url,
      @Value("${kkrepo.replica.fetch-token:}") String token,
      @Value("${kkrepo.database.type:mysql}") String database,
      ObjectMapper json, SecurityManagementService security) {
    this.readOnly = readOnly;
    this.database = database.trim().toUpperCase(Locale.ROOT);
    this.endpoint = readOnly && !url.isBlank() && !token.isBlank()
        ? URI.create(url).resolve("settings") : null;
    this.token = token;
    this.json = json;
    this.security = security;
    this.client = endpoint == null ? null : HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(2)).version(HttpClient.Version.HTTP_1_1).build();
  }

  @GetMapping(value = "/admin/replication", produces = MediaType.TEXT_HTML_VALUE)
  ResponseEntity<Resource> page() {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .header("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'; base-uri 'none'")
        .body(new ClassPathResource("replication/index.html"));
  }

  @GetMapping("/internal/replication")
  ResponseEntity<?> settings(HttpServletRequest request) {
    var subject = (AuthenticatedSubject) request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE);
    if (subject == null) return ResponseEntity.status(403).build();
    var info = new LinkedHashMap<String, Object>();
    info.put("readOnly", readOnly);
    info.put("database", database);
    info.put("configured", endpoint != null);
    info.put("editable", endpoint != null
        && security.decide(subject.permissionSubject(), "nexus:settings:update").allowed());
    if (endpoint != null) {
      var response = worker(null);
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
    return worker(values);
  }

  private ResponseEntity<?> worker(Map<String, Object> values) {
    try {
      var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(4))
          .header("Authorization", "Bearer " + token);
      if (values != null) {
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
