package com.github.klboke.kkrepo.server.management;

import com.github.klboke.kkrepo.server.repositories.NexusStagingRepositoryView;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Exposes stage-session scoped repository rows to the shared Nexus repository controller. */
@Component
public class NexusStagingRepositoryViewAdapter implements NexusStagingRepositoryView {
  private final NexusStagingManagementService staging;

  public NexusStagingRepositoryViewAdapter(NexusStagingManagementService staging) {
    this.staging = staging;
  }

  @Override
  public List<Map<String, Object>> repositories(
      String stagingSession, HttpServletRequest request) {
    return staging.repositories(stagingSession, request).stream()
        .map(NexusStagingRepositoryViewAdapter::row)
        .toList();
  }

  @Override
  public Map<String, Object> repository(
      String stagingSession, String name, HttpServletRequest request) {
    return staging.repositories(stagingSession, request).stream()
        .filter(repository -> repository.name().equals(name))
        .map(NexusStagingRepositoryViewAdapter::row)
        .findFirst()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
  }

  private static Map<String, Object> row(NexusStagingManagementService.RepositoryView view) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("name", view.name());
    row.put("format", view.format());
    row.put("type", view.type());
    row.put("url", view.url());
    row.put("online", view.online());
    row.put("attributes", view.attributes() == null ? Map.of() : view.attributes());
    return row;
  }
}
