package com.github.klboke.kkrepo.server.repositories;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.BlobStoreDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityPrivilegeRecord;
import com.github.klboke.kkrepo.server.catalog.RepositoryNotFoundException;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryValidationException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class RepositoryRenameServiceTest {
  private final RepositoryDao repositories = mock(RepositoryDao.class);
  private final SecurityDao security = mock(SecurityDao.class);
  private final RepositoryRuntimeRegistry runtimes = mock(RepositoryRuntimeRegistry.class);
  private final RepositoryService service =
      new RepositoryService(repositories, mock(BlobStoreDao.class), security, runtimes, "/repository");

  @BeforeEach
  void renamesSucceed() {
    when(repositories.rename(anyLong(), anyString(), anyString(), anyBoolean())).thenReturn(true);
  }

  @Test
  void generatedPrivilegesAndCachesFollowTheName() {
    given(record(1, "old", RepositoryFormat.RAW, RepositoryType.HOSTED, Map.of()), "new");
    assertEquals("new", service.rename("old", "new", true).name());
    verify(repositories).rename(1, "old", "new", true);
    var replacement = ArgumentCaptor.forClass(SecurityPrivilegeRecord.class);
    verify(security).replacePrivilege(eq("nx-repository-view-raw-old-read"), replacement.capture());
    assertEquals("nx-repository-view-raw-new-read", replacement.getValue().privilegeId());
    assertEquals("new", replacement.getValue().properties().get("repository"));
    verify(runtimes).invalidateAll();
  }

  @Test
  void everyInvalidTargetIsRefusedBeforeAnyWrite() {
    var other = record(2, "taken", RepositoryFormat.RAW, RepositoryType.HOSTED, Map.of());
    given(record(1, "old", RepositoryFormat.RAW, RepositoryType.HOSTED, Map.of()), "unused");
    when(repositories.findByName("taken")).thenReturn(Optional.of(other));
    when(repositories.findByAlias("former")).thenReturn(Optional.of(other));
    for (String target : new String[] {null, "", "a/b", "old", "taken", "former"}) {
      assertThrows(RepositoryValidationException.class, () -> service.rename("old", target, true), target);
    }
    assertThrows(RepositoryNotFoundException.class, () -> service.rename("missing", "new", true));
    verify(repositories, never()).rename(anyLong(), any(), any(), anyBoolean());

    when(repositories.rename(1, "old", "raced", true)).thenReturn(false);
    assertThrows(RepositoryNotFoundException.class, () -> service.rename("old", "raced", true));
    verify(security, never()).replacePrivilege(any(), any());
  }

  @Test
  void aDockerGroupKeepsDeployingToItsRenamedMember() {
    given(record(1, "old", RepositoryFormat.DOCKER, RepositoryType.HOSTED, Map.of()), "new");
    var writable = record(2, "group", RepositoryFormat.DOCKER, RepositoryType.GROUP,
        Map.of("group", Map.of("writableMember", "old"), "docker", Map.of("x", 1)));
    var unrelated = record(3, "other", RepositoryFormat.DOCKER, RepositoryType.GROUP,
        Map.of("group", Map.of("writableMember", "someone")));
    when(repositories.listGroupsContaining(1)).thenReturn(List.of(writable, unrelated));
    when(repositories.lockByName("group")).thenReturn(Optional.of(writable));
    service.rename("old", "new", false);
    var updated = ArgumentCaptor.forClass(RepositoryRecord.class);
    verify(repositories).update(updated.capture());
    assertEquals("group", updated.getValue().name());
    assertEquals(Map.of("group", Map.of("writableMember", "new"), "docker", Map.of("x", 1)),
        updated.getValue().attributes());
  }

  @Test
  void everyWriteTargetOfAGroupFollowsTheRenameAndOtherSettingsStay() {
    given(record(1, "old", RepositoryFormat.RAW, RepositoryType.HOSTED, Map.of()), "new");
    var group = record(2, "group", RepositoryFormat.RAW, RepositoryType.GROUP,
        Map.of("group", Map.of("writeRepository", "old", "writableMember", "someone", "note", "old")));
    when(repositories.listGroupsContaining(1)).thenReturn(List.of(group));
    when(repositories.lockByName("group")).thenReturn(Optional.of(group));
    service.rename("old", "new", true);
    var updated = ArgumentCaptor.forClass(RepositoryRecord.class);
    verify(repositories).update(updated.capture());
    assertEquals(
        Map.of("group", Map.of("writeRepository", "new", "writableMember", "someone", "note", "old")),
        updated.getValue().attributes());
  }

  @Test
  void anAlpineRepositoryKeepsItsPublishedKeyFilename() {
    given(record(1, "old", RepositoryFormat.ALPINE, RepositoryType.HOSTED, Map.of()), "new");
    service.rename("old", "new", true);
    var updated = ArgumentCaptor.forClass(RepositoryRecord.class);
    verify(repositories).update(updated.capture());
    assertEquals("old", updated.getValue().name());
    assertTrue(updated.getValue().attributes().get("alpine").toString().contains("old"),
        updated.getValue().attributes().toString());

    given(record(1, "old", RepositoryFormat.ALPINE, RepositoryType.HOSTED, updated.getValue().attributes()), "new");
    org.mockito.Mockito.clearInvocations(repositories);
    service.rename("old", "new", true);
    verify(repositories, never()).update(any());
  }

  @Test
  void aliasesAreListedAndDeletedForOneRepository() {
    given(record(1, "repo", RepositoryFormat.RAW, RepositoryType.HOSTED, Map.of()), "unused");
    var alias = new RepositoryDao.RepositoryAlias("former", 1, java.time.Instant.EPOCH);
    when(repositories.listAliases(1)).thenReturn(List.of(alias));
    assertEquals(List.of(alias), service.aliases("repo"));
    when(repositories.deleteAlias(1, "former")).thenReturn(1);
    service.deleteAlias("repo", "former");
    verify(runtimes).invalidateAll();
    assertThrows(RepositoryNotFoundException.class, () -> service.deleteAlias("repo", "unknown"));
    assertThrows(RepositoryNotFoundException.class, () -> service.aliases("missing"));
  }

  private void given(RepositoryRecord current, String newName) {
    when(repositories.lockByName(current.name())).thenReturn(Optional.of(current));
    when(repositories.findByName(current.name())).thenReturn(Optional.of(current));
    // Read back only after the rename.
    when(repositories.findByName(newName)).thenReturn(Optional.empty(), Optional.of(
        record(current.id(), newName, current.format(), current.type(), current.attributes())));
    when(repositories.list()).thenReturn(List.of(current));
  }

  private static RepositoryRecord record(
      long id, String name, RepositoryFormat format, RepositoryType type, Map<String, Object> attributes) {
    return new RepositoryRecord(id, name, format, type, format.name().toLowerCase() + "-" + type.name().toLowerCase(),
        true, null, null, null, null, null, "ALLOW", true, attributes);
  }
}
