package com.github.klboke.kkrepo.server.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxyConfig;
import com.github.klboke.kkrepo.server.runtime.security.ProxyRedirectPolicy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class RepositoryRuntimeTest {

  @Test
  void routingProjectionPreservesTheConfiguredWriterWithoutSelectingAnotherMember() {
    var catalog = org.mockito.Mockito.mock(RepositoryDao.class);
    var group = new RepositoryRecord(1L, "images", RepositoryFormat.DOCKER, RepositoryType.GROUP,
        "docker-group", true, 1L, null, null, null, null, null, true,
        Map.of("group", Map.of("writableMember", "writer")));
    org.mockito.Mockito.when(catalog.findById(1L)).thenReturn(Optional.of(group));
    var runtime = new RepositoryRuntimeRegistry(catalog, 0).resolveFreshById(1L).orElseThrow();
    assertEquals("writer", runtime.dockerWritableMember());
    assertEquals("writer", runtime.withMembers(List.of()).dockerWritableMember());
    RepositoryPathPolicy policy = (repository, path, request) -> repository;
    assertThrows(RepositoryPathPolicy.Blocked.class, () -> policy.forInternalRead(runtime, "/v2/team/app"));
  }

  @Test
  void publicHttpsRuntimeRequiresHttpsUpstreamAndDirectTransport() {
    for (String url : new String[] {null, "http://repo.example", "ftp://repo.example"}) {
      var error = assertThrows(IllegalArgumentException.class,
          () -> redirectRuntime(url, null, ProxyRedirectPolicy.PUBLIC_HTTPS));
      assertEquals("Standalone * requires an HTTPS upstream and direct outbound transport", error.getMessage());
    }
    for (var type : OutboundProxyConfig.Type.values()) {
      var proxy = new OutboundProxyConfig(type, "proxy.example", 8080, null, null);
      assertThrows(IllegalArgumentException.class,
          () -> redirectRuntime("https://repo.example", proxy, ProxyRedirectPolicy.PUBLIC_HTTPS));
      assertEquals(ProxyRedirectPolicy.ALLOWLIST,
          redirectRuntime("http://repo.example", proxy, null).contentRedirectPolicy());
    }
    var publicRuntime = redirectRuntime("HTTPS://repo.example", null, ProxyRedirectPolicy.PUBLIC_HTTPS);
    assertEquals(ProxyRedirectPolicy.PUBLIC_HTTPS, publicRuntime.contentRedirectPolicy());
    assertEquals(Set.of(), publicRuntime.allowedRedirectHostsWith(Set.of()));
    assertEquals(Set.of(), publicRuntime.allowedRedirectHostsWith(null));
    var disabled = new OutboundProxyConfig(null, "", 0, null, null);
    assertEquals(ProxyRedirectPolicy.PUBLIC_HTTPS,
        redirectRuntime("https://repo.example", disabled, ProxyRedirectPolicy.PUBLIC_HTTPS).contentRedirectPolicy());
  }

  private static RepositoryRuntime redirectRuntime(
      String remoteUrl, OutboundProxyConfig proxy, ProxyRedirectPolicy policy) {
    return new RepositoryRuntime(1L, "proxy", RepositoryFormat.MAVEN2, RepositoryType.PROXY,
        "maven2-proxy", true, 1L, null, "MIXED", "PERMISSIVE", true, remoteUrl,
        1440, 1440, false, null, null, null, null, false, null, null, false,
        List.of(), proxy, null, policy == ProxyRedirectPolicy.PUBLIC_HTTPS ? Set.of("*") : Set.of(), null);
  }

  @Test
  void effectiveMaxAgeUsesShortestFiniteMemberValue() {
    RepositoryRuntime proxy = repository(2L, RepositoryType.PROXY, 1, 5, List.of());
    RepositoryRuntime hosted = repository(3L, RepositoryType.HOSTED, null, null, List.of());
    RepositoryRuntime group = repository(1L, RepositoryType.GROUP, 1440, 1440, List.of(proxy, hosted));

    assertEquals(1, group.effectiveContentMaxAgeMinutesOrDefault());
    assertEquals(5, group.effectiveMetadataMaxAgeMinutesOrDefault());
  }

  @Test
  void effectiveMaxAgeWalksNestedGroups() {
    RepositoryRuntime proxy = repository(3L, RepositoryType.PROXY, 3, 2, List.of());
    RepositoryRuntime inner = repository(2L, RepositoryType.GROUP, 60, 60, List.of(proxy));
    RepositoryRuntime outer = repository(1L, RepositoryType.GROUP, 1440, 1440, List.of(inner));

    assertEquals(3, outer.effectiveContentMaxAgeMinutesOrDefault());
    assertEquals(2, outer.effectiveMetadataMaxAgeMinutesOrDefault());
  }

  @Test
  void disabledAgeDoesNotMaskFiniteMemberValue() {
    RepositoryRuntime proxy = repository(2L, RepositoryType.PROXY, 1, 1, List.of());
    RepositoryRuntime group = repository(1L, RepositoryType.GROUP, -1, -1, List.of(proxy));

    assertEquals(1, group.effectiveContentMaxAgeMinutesOrDefault());
    assertEquals(1, group.effectiveMetadataMaxAgeMinutesOrDefault());
  }

  @Test
  void allDisabledAgesRemainDisabled() {
    RepositoryRuntime proxy = repository(2L, RepositoryType.PROXY, -1, -1, List.of());
    RepositoryRuntime group = repository(1L, RepositoryType.GROUP, -1, -1, List.of(proxy));

    assertEquals(-1, group.effectiveContentMaxAgeMinutesOrDefault());
    assertEquals(-1, group.effectiveMetadataMaxAgeMinutesOrDefault());
  }

  @Test
  void groupCycleDoesNotRecurseForever() {
    List<RepositoryRuntime> rootMembers = new ArrayList<>();
    List<RepositoryRuntime> nestedMembers = new ArrayList<>();
    RepositoryRuntime root = repository(1L, RepositoryType.GROUP, 1440, 1440, rootMembers);
    RepositoryRuntime nested = repository(2L, RepositoryType.GROUP, -1, -1, nestedMembers);
    rootMembers.add(nested);
    nestedMembers.add(root);
    nestedMembers.add(repository(3L, RepositoryType.PROXY, 10, 8, List.of()));

    assertEquals(10, root.effectiveContentMaxAgeMinutesOrDefault());
    assertEquals(8, root.effectiveMetadataMaxAgeMinutesOrDefault());
  }

  private static RepositoryRuntime repository(
      long id,
      RepositoryType type,
      Integer contentMaxAgeMinutes,
      Integer metadataMaxAgeMinutes,
      List<RepositoryRuntime> members) {
    return new RepositoryRuntime(
        id,
        "repo-" + id,
        RepositoryFormat.MAVEN2,
        type,
        "maven2-" + type.name().toLowerCase(),
        true,
        1L,
        null,
        "MIXED",
        "PERMISSIVE",
        true,
        type == RepositoryType.PROXY ? "http://example.invalid/repository/repo-" + id + "/" : null,
        contentMaxAgeMinutes,
        metadataMaxAgeMinutes,
        members);
  }
}
