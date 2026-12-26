package com.github.klboke.kkrepo.server.repositories;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.springframework.http.HttpMethod;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

class GroupWriteTargetServiceTest {
  private final RepositoryDao repositories = mock(RepositoryDao.class);

  @Test
  void usesTheConfiguredHostedMember() {
    RepositoryRecord group = repository(10, "group", RepositoryType.GROUP, "hosted");
    RepositoryRecord hosted = repository(11, "hosted", RepositoryType.HOSTED, null);
    when(repositories.findById(10)).thenReturn(java.util.Optional.of(group));
    when(repositories.listMembers(10)).thenReturn(List.of(hosted));
    GroupWriteTargetService service = new GroupWriteTargetService(repositories);

    assertEquals("hosted", service.writeTargetRecord(group).orElseThrow().name());
  }

  @Test
  void keepsGroupsReadOnlyWithoutAConfiguredTarget() {
    RepositoryRecord group = repository(10, "group", RepositoryType.GROUP, null);
    RepositoryRecord proxy = repository(11, "proxy", RepositoryType.PROXY, null);
    RepositoryRecord hosted = repository(12, "hosted", RepositoryType.HOSTED, null);
    when(repositories.findById(10)).thenReturn(java.util.Optional.of(group));
    when(repositories.listMembers(10)).thenReturn(List.of(proxy, hosted));
    GroupWriteTargetService service = new GroupWriteTargetService(repositories);

    // Like Nexus, a group URL is read-only unless an operator names the write target.
    assertTrue(service.writeTargetRecord(group).isEmpty());

  }

  @Test
  void resolvesNestedGroupsAndRejectsMissingTargets() {
    RepositoryRecord group = repository(10, "group", RepositoryType.GROUP, "hosted");
    RepositoryRecord nested = repository(11, "nested", RepositoryType.GROUP, null);
    RepositoryRecord hosted = repository(12, "hosted", RepositoryType.HOSTED, null);
    when(repositories.findById(10)).thenReturn(java.util.Optional.of(group));
    when(repositories.listMembers(10)).thenReturn(List.of(nested));
    when(repositories.listMembers(11)).thenReturn(List.of(hosted));
    GroupWriteTargetService service = new GroupWriteTargetService(repositories);

    assertEquals(12, service.writeTargetRecord(group).orElseThrow().id());
    assertTrue(service.writeTargetRecord(repository(20, "empty", RepositoryType.GROUP, null))
        .isEmpty());
  }

  @Test
  void readsTheConfiguredWriteRepositoryAttribute() {
    RepositoryRecord group = repository(
        10, "group", RepositoryType.GROUP, "hosted");
    RepositoryRecord hosted = repository(11, "hosted", RepositoryType.HOSTED, null);
    when(repositories.findById(10)).thenReturn(java.util.Optional.of(group));
    when(repositories.listMembers(10)).thenReturn(List.of(hosted));
    GroupWriteTargetService service = new GroupWriteTargetService(repositories);

    assertEquals(11, service.writeTargetRecord(group).orElseThrow().id());
  }

  @Test
  void readOnlyOpenVsxGalleryPostsStayOnTheGroupDuringDispatch() {
    RepositoryRuntime aux = runtime(2L, "vs-aux", RepositoryType.HOSTED, List.of());
    RepositoryRuntime main = runtime(3L, "vs-main", RepositoryType.HOSTED, List.of());
    RepositoryRuntime group = runtime(1L, "group", RepositoryType.GROUP, List.of(aux, main));
    RepositoryRecord record = new RepositoryRecord(
        1L, "group", RepositoryFormat.OPENVSX, RepositoryType.GROUP, "openvsx-group", true, 1L,
        null, null, null, null, null, true,
        Map.of("group", Map.of("writeRepository", "vs-aux")));
    when(repositories.findById(1L)).thenReturn(Optional.of(record));
    when(repositories.listMembers(1L)).thenReturn(List.of(
        new RepositoryRecord(2L, "vs-aux", RepositoryFormat.OPENVSX, RepositoryType.HOSTED,
            "openvsx-hosted", true, 1L, null, null, null, null, "ALLOW", true, Map.of()),
        new RepositoryRecord(3L, "vs-main", RepositoryFormat.OPENVSX, RepositoryType.HOSTED,
            "openvsx-hosted", true, 1L, null, null, null, null, "ALLOW", true, Map.of())));
    GroupWriteTargetService service = new GroupWriteTargetService(repositories);

    assertSame(group, service.prepareRuntime(
        group, HttpMethod.POST, "vscode/gallery/extensionquery", null));
    assertSame(group, service.prepareRuntime(group, HttpMethod.POST, "vscode/item", null));
    assertSame(aux, service.prepareRuntime(group, HttpMethod.POST, "api/-/publish", null));
    assertSame(aux, service.prepareRuntime(group, HttpMethod.PUT,
        "api/acme/demo/1.0.0/file/x", null));
    assertSame(aux, service.prepareRuntime(group, HttpMethod.DELETE,
        "api/acme/demo/1.0.0/file/x", null));
  }

  private static RepositoryRuntime runtime(
      long id, String name, RepositoryType type, List<RepositoryRuntime> members) {
    return new RepositoryRuntime(
        id, name, RepositoryFormat.OPENVSX, type, "openvsx-" + type.name().toLowerCase(), true,
        1L, type == RepositoryType.HOSTED ? "ALLOW" : null, null, null, true, null, 60, 30, true,
        null, members);
  }

  private static RepositoryRecord repository(
      long id, String name, RepositoryType type, String writeRepository) {
    Map<String, Object> group = writeRepository == null
        ? Map.of() : Map.of("writeRepository", writeRepository);
    return new RepositoryRecord(
        id, name, RepositoryFormat.RAW, type, "raw-" + type.name().toLowerCase(), true, 1L,
        null, null, null, null, type == RepositoryType.HOSTED ? "ALLOW" : null, true,
        type == RepositoryType.GROUP ? Map.of("group", group) : Map.of());
  }

  @Test
  void onlyWritesToAConfiguredGroupAreRedirected() {
    RepositoryRecord record = repository(10, "group", RepositoryType.GROUP, "hosted");
    when(repositories.findById(10)).thenReturn(java.util.Optional.of(record));
    var hosted = runtime(12, "hosted", RepositoryType.HOSTED);
    var nested = runtime(11, "nested", RepositoryType.GROUP, hosted);
    var group = runtime(10, "group", RepositoryType.GROUP, nested);
    var unconfigured = runtime(20, "read-only", RepositoryType.GROUP, hosted);
    GroupWriteTargetService service = new GroupWriteTargetService(repositories);

    for (var method : List.of(HttpMethod.PUT, HttpMethod.POST, HttpMethod.PATCH, HttpMethod.DELETE)) {
      assertEquals(hosted, service.prepareRuntime(group, method, "file", null));
      assertEquals(unconfigured, service.prepareRuntime(unconfigured, method, "file", null));
    }
    assertEquals(group, service.prepareRuntime(group, HttpMethod.GET, "file", null));
    assertEquals(hosted, service.prepareRuntime(hosted, HttpMethod.PUT, "file", null));
    assertEquals(hosted, service.writeTargetRuntime(hosted).orElseThrow());
    assertTrue(service.writeTargetRuntime(null).isEmpty());
  }

  @Test
  void aTargetThatIsNoLongerAHostedMemberKeepsTheGroupReadOnly() {
    RepositoryRecord record = repository(10, "group", RepositoryType.GROUP, "target");
    when(repositories.findById(10)).thenReturn(java.util.Optional.of(record));
    GroupWriteTargetService service = new GroupWriteTargetService(repositories);
    for (var member : List.of(runtime(11, "target", RepositoryType.PROXY),
        runtime(11, "other", RepositoryType.HOSTED),
        runtime(11, "nested", RepositoryType.GROUP))) {
      assertTrue(service.writeTargetRuntime(
          runtime(10, "group", RepositoryType.GROUP, member)).isEmpty());
    }
    RepositoryRecord proxy = repository(11, "target", RepositoryType.PROXY, null);
    // Two groups containing each other must not recurse forever.
    RepositoryRecord cycle = repository(12, "cycle", RepositoryType.GROUP, null);
    when(repositories.listMembers(10)).thenReturn(List.of(cycle));
    when(repositories.listMembers(12)).thenReturn(List.of(record));
    assertTrue(service.writeTargetRecord(record).isEmpty());
    when(repositories.listMembers(10)).thenReturn(List.of(proxy));
    assertTrue(service.writeTargetRecord(record).isEmpty());
    assertEquals(proxy, service.writeTargetRecord(proxy).orElseThrow());
  }

  private static com.github.klboke.kkrepo.server.runtime.RepositoryRuntime runtime(
      long id, String name, RepositoryType type,
      com.github.klboke.kkrepo.server.runtime.RepositoryRuntime... members) {
    return new com.github.klboke.kkrepo.server.runtime.RepositoryRuntime(
        id, name, RepositoryFormat.RAW, type, "raw-" + type.name().toLowerCase(), true, 1L,
        "ALLOW", null, null, true, null, null, null, null, null, List.of(members));
  }
}
