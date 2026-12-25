package com.github.klboke.kkrepo.server.repositories;

import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryRecipe;
import com.github.klboke.kkrepo.core.RepositoryRecipes;
import com.github.klboke.kkrepo.persistence.jdbc.api.StorageStatisticsDao.RepositoryUsage;
import com.github.klboke.kkrepo.server.catalog.RepositoryNotFoundException;
import com.github.klboke.kkrepo.server.catalog.RepositoryView;
import com.github.klboke.kkrepo.server.runtime.RepositoryValidationException;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.SecurityManagementFilter;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import com.github.klboke.kkrepo.server.statistics.StorageStatisticsService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

@RestController
@RequestMapping("/service/rest/v1")
public class NexusRepositoryController {
  private final RepositoryService repositories;
  private final SecurityManagementService security;
  private final StorageStatisticsService statistics;
  private NexusStagingRepositoryView stagingView;

  public NexusRepositoryController(RepositoryService repositories, SecurityManagementService security,
      StorageStatisticsService statistics) {
    this.repositories = repositories;
    this.security = security;
    this.statistics = statistics;
  }

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setStagingRepositoryView(NexusStagingRepositoryView stagingView) {
    this.stagingView = stagingView;
  }

  @GetMapping("/repositories")
  public List<Map<String, Object>> list(HttpServletRequest request) {
    String stagingSession = request.getParameter("stagingSession");
    if (stagingView != null && stagingSession != null && !stagingSession.isBlank()) {
      return stagingView.repositories(stagingSession, request);
    }
    var subject = subject(request);
    boolean all = security.decide(subject.permissionSubject(), "nexus:repository-view:*:*:browse").allowed();
    var visible = repositories.summaries().stream()
        .filter(s -> all || visible(subject, s.view(), PermissionAction.BROWSE)).toList();
    var sizes = statistics.assets(visible.stream().map(s -> s.view().id()).toList()).usage();
    String origin = origin(request);
    return visible.stream().map(s -> {
      var row = s.summary(origin);
      row.put("size", sizes.getOrDefault(s.view().id(), RepositoryUsage.EMPTY).totalBytes());
      return row;
    }).toList();
  }

  @GetMapping("/repositorySettings")
  public List<Map<String, Object>> settings(HttpServletRequest request) {
    var subject = subject(request);
    boolean all = allowed(subject, null, null, "read");
    String origin = origin(request);
    return repositories.settings().stream()
        .filter(s -> all || allowed(subject, s.view().format(), s.view().name(), "read"))
        .map(s -> s.detail(origin)).toList();
  }

  @GetMapping("/repositories/{name}")
  public Map<String, Object> get(@PathVariable("name") String name, HttpServletRequest request) {
    String stagingSession = request.getParameter("stagingSession");
    if (stagingView != null && stagingSession != null && !stagingSession.isBlank()) {
      return stagingView.repository(stagingSession, name, request);
    }
    var summary = repositories.summary(name);
    var view = summary.view();
    var subject = subject(request);
    if (!visible(subject, view, PermissionAction.BROWSE) && !visible(subject, view, PermissionAction.READ)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
    return summary.summary(origin(request));
  }

  @GetMapping("/repositories/{format}/{type}/{name}")
  public Map<String, Object> getSettings(@PathVariable("format") String format, @PathVariable("type") String type,
      @PathVariable("name") String name, HttpServletRequest request) {
    RepositoryRecipe recipe = recipe(format, type);
    if (!allowed(subject(request), recipe.format(), name, "read")) throw new RepositoryNotFoundException(name);
    var settings = repositories.settings(name);
    if (!recipe.name().equals(settings.view().recipe()) || settings.oci() != format.equals("oci")) {
      throw new RepositoryNotFoundException(name);
    }
    return settings.detail(origin(request));
  }

  @PostMapping("/repositories/{format}/{type}")
  public ResponseEntity<Void> create(@PathVariable("format") String format, @PathVariable("type") String type,
      @RequestBody Map<String, Object> body, HttpServletRequest request) {
    RepositoryRecipe recipe = recipe(format, type);
    var input = NexusRepositoryRequest.parse(recipe, null, body, format.equals("oci"));
    require(request, recipe.format(), input.command().name(), "add");
    if (input.policies() != null && !input.policies().isEmpty()) requirePolicyAdmin(request, input);
    repositories.create(input.command(), input.options(), input.policies());
    return ResponseEntity.status(HttpStatus.CREATED).build();
  }

  @PutMapping("/repositories/{format}/{type}/{name}")
  public ResponseEntity<Void> update(@PathVariable("format") String format, @PathVariable("type") String type,
      @PathVariable("name") String name, @RequestBody Map<String, Object> body, HttpServletRequest request) {
    RepositoryRecipe recipe = recipe(format, type);
    require(request, recipe.format(), name, "edit");
    var input = NexusRepositoryRequest.parse(recipe, name, body, format.equals("oci"));
    requirePolicyAdmin(request, input);
    repositories.update(name, input.update(), recipe.name(), input.options(), input.policies());
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/repositories/{name}/invalidate-cache")
  public ResponseEntity<Void> invalidate(@PathVariable("name") String name, HttpServletRequest request) {
    var view = repositories.get(name);
    require(request, view.format(), name, "edit");
    repositories.invalidateCache(view);
    return ResponseEntity.noContent().build();
  }

  @DeleteMapping("/repositories/{name}")
  public ResponseEntity<Void> delete(@PathVariable("name") String name, HttpServletRequest request) {
    var view = repositories.get(name);
    require(request, view.format(), name, "delete");
    repositories.delete(name, view.id());
    return ResponseEntity.noContent().build();
  }

  private static RepositoryRecipe recipe(String format, String type) {
    // Unsupported management resources must not look like deleted resources during refresh.
    String mapped = switch (format) {
      case "maven" -> "maven2";
      case "oci" -> "docker";
      default -> format;
    };
    return RepositoryRecipes.byName(mapped + "-" + type)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED, "Unsupported repository recipe"));
  }

  private static String origin(HttpServletRequest request) {
    return ServletUriComponentsBuilder.fromContextPath(request).build().toUriString();
  }

  private static AuthenticatedSubject subject(HttpServletRequest request) {
    if (request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE) instanceof AuthenticatedSubject subject) {
      return subject;
    }
    throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
  }

  private boolean allowed(AuthenticatedSubject subject, RepositoryFormat format, String name, String action) {
    return security.decide(subject.permissionSubject(),
        NexusRepositorySecurityContributor.adminPermission(format, name, action)).allowed();
  }

  private boolean visible(AuthenticatedSubject subject, RepositoryView view, PermissionAction action) {
    return security.decide(subject.permissionSubject(),
        new RepositoryPermission(view.name(), view.format(), "", action)).allowed();
  }

  private void requirePolicyAdmin(HttpServletRequest request, NexusRepositoryRequest input) {
    if (input.policies() != null && !security.decide(subject(request).permissionSubject(), "nexus:*").allowed()) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
  }

  private void require(HttpServletRequest request, RepositoryFormat format, String name, String action) {
    String permission = NexusRepositorySecurityContributor.adminPermission(format, name, action);
    request.setAttribute(SecurityManagementFilter.REQUESTED_PERMISSION_ATTRIBUTE, permission);
    if (!security.decide(subject(request).permissionSubject(), permission).allowed()) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
  }

  @ExceptionHandler(ResponseStatusException.class)
  public ResponseEntity<List<Map<String, String>>> failure(ResponseStatusException error) {
    if (error.getReason() == null) return ResponseEntity.status(error.getStatusCode()).build();
    return ResponseEntity.status(error.getStatusCode()).body(List.of(Map.of("id", "*", "message", error.getReason())));
  }

  @ExceptionHandler(RepositoryNotFoundException.class)
  public ResponseEntity<Void> missing() {
    return ResponseEntity.notFound().build();
  }

  @ExceptionHandler({RepositoryValidationException.class, DuplicateKeyException.class})
  public ResponseEntity<List<Map<String, String>>> invalid(RuntimeException error) {
    String message = error instanceof RepositoryValidationException ? error.getMessage() : "Duplicate repository";
    return ResponseEntity.badRequest().body(List.of(Map.of("id", "*", "message", message)));
  }
}
