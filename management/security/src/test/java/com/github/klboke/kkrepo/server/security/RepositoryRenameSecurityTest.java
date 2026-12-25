package com.github.klboke.kkrepo.server.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityPrivilegeRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityRepositoryTargetRecord;
import com.github.klboke.kkrepo.server.runtime.RepositoryValidationException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class RepositoryRenameSecurityTest {
  private final SecurityDao security = mock(SecurityDao.class);

  @Test
  void everyPrivilegeShapeFollowsTheRepository() {
    assertEquals("new", renamed("repository-view", "repository", "old", true));
    assertEquals("new", renamed("repository-admin", "repositoryName", "OLD", true));
    assertEquals("raw/new", renamed("repository-content-selector", "repository", "raw/old", true));
    assertEquals("a,new,b", renamed("repository-view", "repository", "a, old ,b", true));
    assertEquals("nexus:repository-view:raw:new:read",
        renamed("wildcard", "pattern", "nexus:repository-view:raw:old:read", true));
    assertEquals("nexus:repository-admin:*:x,new:*",
        renamed(null, "permission", "nexus:repository-admin:*:x,old:*", true));
    assertEquals("nexus:repository-content-selector:sel:raw:new:read",
        renamed("wildcard", "pattern", "nexus:repository-content-selector:sel:raw:old:read", true));
    assertEquals("nexus:*:raw:new", renamed("wildcard", "pattern", "nexus:*:raw:old", true));
  }

  @Test
  void unrelatedPrivilegesAreNotTouched() {
    for (String pattern : List.of("nexus:repository-view:raw:*:read", "nexus:repository-view:old:raw:read",
        "nexus:users:raw:old:read", "nexus:repository-view:raw:old-two:read", "old", "nexus:repository-view")) {
      assertUntouched("wildcard", "pattern", pattern, true);
    }
    assertUntouched("application", "repository", "old", true);
    assertUntouched("repository-view", "repository", "*", true);
    // Another repository differs only by case, so its privileges stay where they are.
    assertUntouched("repository-view", "repository", "OLD", false);
    when(security.listPrivileges()).thenReturn(List.of(
        new SecurityPrivilegeRecord("p", "p", null, "wildcard", false, null)));
    RepositoryRenameSecurity.apply(security, "old", "new", true);
    verify(security, never()).upsertPrivilege(any());
  }

  @Test
  void contentSelectorsFollowOrBlockTheRename() {
    when(security.listRepositoryTargets()).thenReturn(List.of(
        target("equal", "repository == \"old\""), target("other", "path =^ \"/old\"")));
    RepositoryRenameSecurity.apply(security, "old", "new", true);
    var written = ArgumentCaptor.forClass(SecurityRepositoryTargetRecord.class);
    verify(security).upsertRepositoryTarget(written.capture());
    assertEquals("equal", written.getValue().name());
    assertEquals("repository == \"new\"", written.getValue().contentExpression());

    when(security.listRepositoryTargets()).thenReturn(List.of(target("pattern", "repository =^ \"ol\"")));
    var failure = assertThrows(RepositoryValidationException.class,
        () -> RepositoryRenameSecurity.apply(security, "old", "new", true));
    assertTrue(failure.getMessage().contains("'pattern'"));
  }

  private String renamed(String type, String key, String value, boolean anyCase) {
    org.mockito.Mockito.clearInvocations(security);
    when(security.listPrivileges()).thenReturn(List.of(
        new SecurityPrivilegeRecord("p", "name", "text", type, false, Map.of(key, value, "actions", "read"))));
    RepositoryRenameSecurity.apply(security, "old", "new", anyCase);
    var written = ArgumentCaptor.forClass(SecurityPrivilegeRecord.class);
    verify(security).upsertPrivilege(written.capture());
    assertEquals("p", written.getValue().privilegeId());
    assertEquals("read", written.getValue().properties().get("actions"));
    return (String) written.getValue().properties().get(key);
  }

  private void assertUntouched(String type, String key, String value, boolean anyCase) {
    when(security.listPrivileges()).thenReturn(List.of(
        new SecurityPrivilegeRecord("p", "name", "text", type, false, Map.of(key, value))));
    RepositoryRenameSecurity.apply(security, "old", "new", anyCase);
    verify(security, never()).upsertPrivilege(any());
  }

  private static SecurityRepositoryTargetRecord target(String name, String expression) {
    return new SecurityRepositoryTargetRecord(1L, name, name, "raw", expression, Map.of(), Map.of());
  }
}
