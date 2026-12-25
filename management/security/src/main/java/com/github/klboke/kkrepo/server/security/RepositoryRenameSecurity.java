package com.github.klboke.kkrepo.server.security;

import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityPrivilegeRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityRepositoryTargetRecord;
import com.github.klboke.kkrepo.server.runtime.RepositoryValidationException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Moves security settings that name a repository when that repository is renamed.
 *
 * <p>Runs in the rename transaction. Anything left behind would both revoke access to the renamed
 * repository and grant it on a later repository that takes the old name.
 */
public final class RepositoryRenameSecurity {
  private static final List<String> NAME_KEYS = List.of("repository", "name", "repositoryId", "repositoryName");
  private static final List<String> PATTERN_KEYS = List.of("pattern", "permission", "wildcard");

  private final SecurityDao security;
  private final String from;
  private final String to;
  /** Permissions ignore case. Only claim another spelling if no other repository answers to it. */
  private final boolean anyCase;

  private RepositoryRenameSecurity(SecurityDao security, String from, String to, boolean anyCase) {
    this.security = security;
    this.from = from;
    this.to = to;
    this.anyCase = anyCase;
  }

  /**
   * @param anyCase whether privileges naming {@code from} with another case belong to this repository
   */
  public static void apply(SecurityDao security, String from, String to, boolean anyCase) {
    var rename = new RepositoryRenameSecurity(security, from, to, anyCase);
    rename.contentSelectors();
    rename.privileges();
  }

  private void contentSelectors() {
    for (SecurityRepositoryTargetRecord selector : security.listRepositoryTargets()) {
      String expression = selector.contentExpression();
      String renamed;
      try {
        renamed = ContentSelectorExpressionEvaluator.renameRepository(expression, from, to);
      } catch (IllegalArgumentException pattern) {
        throw new RepositoryValidationException("Content selector '" + selector.name()
            + "' matches the repository name with a pattern that gives another result for '" + to
            + "'. Edit the selector before renaming the repository.");
      }
      if (renamed != null && !renamed.equals(expression)) {
        security.upsertRepositoryTarget(new SecurityRepositoryTargetRecord(
            selector.id(), selector.targetId(), selector.name(), selector.format(), renamed,
            selector.pathPatterns(), selector.attributes()));
      }
    }
  }

  private void privileges() {
    for (SecurityPrivilegeRecord privilege : security.listPrivileges()) {
      if (privilege.properties() == null) continue;
      Map<String, Object> properties = rename(privilege);
      if (!properties.equals(privilege.properties())) {
        security.upsertPrivilege(new SecurityPrivilegeRecord(
            privilege.privilegeId(), privilege.name(), privilege.description(), privilege.type(),
            privilege.readOnly(), properties));
      }
    }
  }

  private Map<String, Object> rename(SecurityPrivilegeRecord privilege) {
    Map<String, Object> properties = new LinkedHashMap<>(privilege.properties());
    String type = privilege.type() == null ? "wildcard" : privilege.type();
    switch (type) {
      case "application" -> { }
      case "repository-view", "repository-admin", "repository-content-selector" ->
          replace(properties, NAME_KEYS, this::repositorySegment);
      default -> replace(properties, PATTERN_KEYS, this::pattern);
    }
    return properties;
  }

  private static void replace(
      Map<String, Object> properties, List<String> keys, java.util.function.UnaryOperator<String> renaming) {
    for (String key : keys) {
      if (properties.get(key) instanceof String value) properties.put(key, renaming.apply(value));
    }
  }

  /** {@code nexus:repository-view:FORMAT:NAME:ACTION}, or with a selector name before the format. */
  private String pattern(String pattern) {
    String[] parts = pattern.split(":", -1);
    if (parts.length < 2) return pattern;
    int name = parts[1].contains("repository-content-selector") ? 4 : 3;
    boolean repositoryDomain = List.of(parts[1].split(",")).stream().map(String::trim)
        .anyMatch(domain -> domain.equals("*") || domain.toLowerCase(java.util.Locale.ROOT).startsWith("repository-"));
    if (!repositoryDomain || parts.length <= name) return pattern;
    parts[name] = repositorySegment(parts[name]);
    return String.join(":", parts);
  }

  /** One name, a comma-separated list, or the {@code FORMAT/NAME} form of selector privileges. */
  private String repositorySegment(String segment) {
    List<String> names = new ArrayList<>();
    boolean changed = false;
    for (String option : segment.split(",", -1)) {
      String value = option.trim();
      int separator = value.indexOf('/') + 1;
      String candidate = value.substring(separator);
      if (candidate.equals(from) || anyCase && candidate.equalsIgnoreCase(from)) {
        names.add(value.substring(0, separator) + to);
        changed = true;
      } else {
        names.add(option);
      }
    }
    return changed ? String.join(",", names) : segment;
  }
}
