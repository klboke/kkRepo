package com.github.klboke.kkrepo.server.nativeimage;

import static com.github.klboke.kkrepo.server.support.BindingAssertions.assertRecordBinding;

import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityPrivilegeRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityRepositoryTargetRecord;
import com.github.klboke.kkrepo.server.security.SecurityAuthorizationCache.AuthorizationSnapshot;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;

class SecurityJsonRuntimeHintsTest {
  @Test
  void registersDynamicSecurityValues() {
    var hints = new RuntimeHints();
    new SecurityJsonRuntimeHints().registerHints(hints, getClass().getClassLoader());
    assertRecordBinding(hints, AuthorizationSnapshot.class);
    assertRecordBinding(hints, SecurityPrivilegeRecord.class);
    assertRecordBinding(hints, SecurityRepositoryTargetRecord.class);
  }
}
