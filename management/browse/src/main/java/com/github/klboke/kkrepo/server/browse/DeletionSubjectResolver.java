package com.github.klboke.kkrepo.server.browse;

import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import java.util.List;
import java.util.Optional;

/** Resolve the package behind a browse row, then lock and revalidate it when deleting. */
public interface DeletionSubjectResolver {
  Optional<? extends Subject> resolve(
      RepositoryRecord repository, String kind, long identityId, String deletePath);

  Optional<? extends Subject> resolveLocked(
      RepositoryRecord repository, String kind, long identityId, String deletePath);

  interface Subject {
    long identityId();

    String kind();

    String key();

    String familyKey();

    String deletePath();

    List<Long> assetIds();

    String contentToken();
  }
}
