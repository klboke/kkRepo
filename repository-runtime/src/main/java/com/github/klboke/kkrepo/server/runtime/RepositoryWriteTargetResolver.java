package com.github.klboke.kkrepo.server.runtime;

import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import java.util.Optional;

/**
 * Resolves the hosted repository that receives writes sent to a group URL.
 *
 * <p>Defined in the repository runtime so authorization, upload and dispatch can consult it
 * without depending on the repository management module that implements it.
 */
public interface RepositoryWriteTargetResolver {
  /** Returns the hosted runtime that receives writes for this repository, if any. */
  Optional<RepositoryRuntime> writeTargetRuntime(RepositoryRuntime repository);

  /** Returns the hosted record that receives writes for this repository, if any. */
  Optional<RepositoryRecord> writeTargetRecord(RepositoryRecord repository);

  /** Returns the write target or rejects the write when the group has no hosted member. */
  default RepositoryRuntime requireWriteTarget(RepositoryRuntime repository) {
    return writeTargetRuntime(repository)
        .orElseThrow(() -> new RepositoryExceptions.MethodNotAllowed(
            "Group repository has no hosted member that can receive writes: "
                + repository.name()));
  }
}
