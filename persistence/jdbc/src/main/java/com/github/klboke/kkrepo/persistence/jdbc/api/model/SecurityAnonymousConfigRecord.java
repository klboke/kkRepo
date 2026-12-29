package com.github.klboke.kkrepo.persistence.jdbc.api.model;

import java.util.List;
import java.util.Objects;

/** A missing source list preserves the current policy on update. An explicit empty list clears it. */
public record SecurityAnonymousConfigRecord(
    boolean enabled,
    String userSource,
    String userId,
    String realmName,
    List<String> allowedSources) {
  public SecurityAnonymousConfigRecord {
    allowedSources = allowedSources == null ? null : List.copyOf(allowedSources);
  }

  public SecurityAnonymousConfigRecord(boolean enabled, String userSource, String userId, String realmName) {
    this(enabled, userSource, userId, realmName, null);
  }

  public boolean matchesEnabledAccount(String source, String id, String realm) {
    return enabled && Objects.equals(userSource, source) && Objects.equals(userId, id)
        && Objects.equals(realmName, realm);
  }
}
