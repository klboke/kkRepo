package com.github.klboke.kkrepo.server.nativeimage;

import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityPrivilegeRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityRepositoryTargetRecord;
import com.github.klboke.kkrepo.server.security.SecurityAuthorizationCache.AuthorizationSnapshot;
import org.springframework.aot.hint.BindingReflectionHintsRegistrar;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;

/** Dynamic JSON bindings used for authorization snapshots and security records. */
public final class SecurityJsonRuntimeHints implements RuntimeHintsRegistrar {
  @Override
  public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
    new BindingReflectionHintsRegistrar().registerReflectionHints(hints.reflection(),
        AuthorizationSnapshot.class, SecurityPrivilegeRecord.class, SecurityRepositoryTargetRecord.class);
  }
}
