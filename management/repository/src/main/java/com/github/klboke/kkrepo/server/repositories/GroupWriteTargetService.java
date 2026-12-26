package com.github.klboke.kkrepo.server.repositories;

import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.runtime.RepositoryDispatchInterceptor;
import com.github.klboke.kkrepo.server.runtime.RepositoryWriteTargetResolver;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * Resolves the hosted repository that receives writes sent to a group URL.
 *
 * <p>Groups stay read-only for clients, like Nexus, unless an operator explicitly sets
 * {@code group.writeRepository}: without it no write target is resolved and the format handler
 * keeps rejecting group writes. The target must be a hosted repository of the same format and a
 * direct group member. Authorization is evaluated against the target by
 * {@code RepositorySecurityFilter}.
 */
@Service
public class GroupWriteTargetService implements RepositoryWriteTargetResolver,
    RepositoryDispatchInterceptor {
  private final RepositoryDao repositories;

  public GroupWriteTargetService(RepositoryDao repositories) {
    this.repositories = repositories;
  }

  @Override
  public RepositoryRuntime prepareRuntime(
      RepositoryRuntime runtime,
      org.springframework.http.HttpMethod method,
      String path,
      jakarta.servlet.http.HttpServletRequest request) {
    if (runtime == null || !runtime.isGroup() || method == null
        || !(org.springframework.http.HttpMethod.PUT.equals(method)
            || org.springframework.http.HttpMethod.POST.equals(method)
            || org.springframework.http.HttpMethod.DELETE.equals(method)
            || org.springframework.http.HttpMethod.PATCH.equals(method))) {
      return runtime;
    }
    if (org.springframework.http.HttpMethod.POST.equals(method)
        && runtime.format() == com.github.klboke.kkrepo.core.RepositoryFormat.OPENVSX
        && isOpenVsxReadOnlyPost(path)) {
      // Read-only gallery POSTs classify as reads in the permission filter; keep them on the
      // group so every member is queried instead of silently redirecting to the write member.
      return runtime;
    }
    return writeTargetRuntime(runtime).orElse(runtime);
  }

  private static boolean isOpenVsxReadOnlyPost(String path) {
    if (path == null) return false;
    String normalized = path;
    while (normalized.startsWith("/")) normalized = normalized.substring(1);
    while (normalized.endsWith("/")) normalized = normalized.substring(0, normalized.length() - 1);
    return "vscode/gallery/extensionquery".equals(normalized)
        || "vscode/item".equals(normalized);
  }

  @Override
  public Optional<RepositoryRuntime> writeTargetRuntime(RepositoryRuntime group) {
    if (group == null || !group.isGroup()) {
      return Optional.ofNullable(group);
    }
    String configured = configuredTarget(group.id());
    return configured == null ? Optional.empty() : findRuntime(group.members(), configured);
  }


  @Override
  public Optional<RepositoryRecord> writeTargetRecord(RepositoryRecord group) {
    if (group == null || group.type() != RepositoryType.GROUP) {
      return Optional.ofNullable(group);
    }
    String configured = configuredTarget(group.id());
    return configured == null ? Optional.empty() : findRecord(group.id(), configured, new HashSet<>());
  }

  private Optional<RepositoryRuntime> findRuntime(
      List<RepositoryRuntime> members, String name) {
    for (RepositoryRuntime member : members) {
      if (member.name().equals(name)) {
        return member.isHosted() ? Optional.of(member) : Optional.empty();
      }
      if (member.isGroup()) {
        Optional<RepositoryRuntime> nested = findRuntime(member.members(), name);
        if (nested.isPresent()) return nested;
      }
    }
    return Optional.empty();
  }


  private Optional<RepositoryRecord> findRecord(
      long groupId, String name, Set<Long> visited) {
    if (!visited.add(groupId)) return Optional.empty();
    for (RepositoryRecord member : repositories.listMembers(groupId)) {
      if (member.name().equals(name)) {
        return member.type() == RepositoryType.HOSTED
            ? Optional.of(member) : Optional.empty();
      }
      if (member.type() == RepositoryType.GROUP) {
        Optional<RepositoryRecord> nested = findRecord(member.id(), name, visited);
        if (nested.isPresent()) return nested;
      }
    }
    return Optional.empty();
  }


  private String configuredTarget(long groupId) {
    return repositories.findById(groupId)
        .map(RepositoryRecord::attributes)
        .map(attributes -> attributes == null ? null : attributes.get("group"))
        .filter(Map.class::isInstance)
        .map(Map.class::cast)
        .map(group -> group.get("writeRepository"))
        .filter(java.util.Objects::nonNull)
        .map(Object::toString)
        .filter(value -> !value.isBlank())
        .map(String::trim)
        .orElse(null);
  }
}
