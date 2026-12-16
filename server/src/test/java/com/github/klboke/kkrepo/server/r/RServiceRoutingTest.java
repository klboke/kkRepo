package com.github.klboke.kkrepo.server.r;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.RRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RoutingRuleDao;
import com.github.klboke.kkrepo.server.routingrules.RepositoryRoutingPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class RServiceRoutingTest {
  private static final String PATH = "src/contrib/demo_1.0.0.tar.gz";

  private final RRegistryDao registry = mock(RRegistryDao.class);
  private final RPublishedSnapshotCache published = mock(RPublishedSnapshotCache.class);
  private final RAssetSupport assets = mock(RAssetSupport.class);
  private final RProxyProjectionService proxy = mock(RProxyProjectionService.class);
  private final RepositoryRuntimeRegistry runtimes = mock(RepositoryRuntimeRegistry.class);
  private final RepositoryRuntime hosted = runtime(1L, RepositoryType.HOSTED, "ALLOW", List.of());
  private final RoutingRuleDao rules = mock(RoutingRuleDao.class);
  private final RepositoryRoutingPolicy policy = new RepositoryRoutingPolicy(rules);
  private final RService service = new RService(
      registry, published, new RSourcePackageInspector(), new RComponentFactory(), assets,
      mock(RIndexBuilder.class), mock(RLeaseManager.class), proxy, runtimes, policy);

  @AfterEach
  void clearRoutingRequest() { RequestContextHolder.resetRequestAttributes(); }

  @Test
  void allowedPinnedHostedPackageDoesNotRefreshUnrelatedProxyUnderRoutingPolicy() {
    RepositoryRuntime unhealthy = runtime(2L, RepositoryType.PROXY, "ALLOW", List.of());
    RepositoryRuntime group = runtime(3L, RepositoryType.GROUP, "ALLOW", List.of(unhealthy, hosted));
    when(rules.bindings()).thenReturn(List.of(new RoutingRuleDao.Binding(unhealthy.id(),
        new RoutingRuleDao.Rule(1, "rule", "", "BLOCK", List.of("/never")))));
    var request = new MockHttpServletRequest("GET", "/repository/group/" + PATH);
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    policy.initialize();
    RepositoryRuntime projected = policy.prepare(group, PATH, request);
    assertTrue(policy.isGroupFiltered(group.id()));
    when(published.find(group.id(), "src/contrib")).thenReturn(Optional.of(snapshot(group.id(), 9L, Map.of())));
    var binding = new RRegistryDao.GroupBinding(1L, group.id(), "src/contrib", 9L, PATH,
        hosted.id(), 4L, PATH, "a".repeat(32), "b".repeat(64), 12L, Instant.EPOCH);
    when(registry.findGroupBinding(group.id(), "src/contrib", 9L, PATH)).thenReturn(Optional.of(binding));
    when(assets.serve(hosted, PATH, false)).thenReturn(RepositoryResponse.noBody(200));
    when(runtimes.resolveById(hosted.id())).thenReturn(Optional.of(hosted));
    when(proxy.prepareGroupMember(eq(unhealthy), eq("src/contrib"), any(Instant.class)))
        .thenThrow(new RepositoryExceptions.BadUpstreamException("Malformed PACKAGES.gz"));
    assertEquals(200, service.get(projected, PATH, false).status());
    verify(assets).serve(hosted, PATH, false);
    verify(proxy, never()).prepareGroupMember(any(), anyString(), any());
  }

  @Test
  void deniedPinnedProxyBindingIsNeverServedFromPublishedGroupSnapshot() {
    RepositoryRuntime denied = runtime(2L, RepositoryType.PROXY, "ALLOW", List.of());
    RepositoryRuntime group = runtime(3L, RepositoryType.GROUP, "ALLOW", List.of(denied));
    when(rules.bindings()).thenReturn(List.of(new RoutingRuleDao.Binding(denied.id(),
        new RoutingRuleDao.Rule(1, "rule", "", "BLOCK", List.of("/src/.*")))));
    var request = new MockHttpServletRequest("GET", "/repository/group/" + PATH);
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    policy.initialize();
    RepositoryRuntime projected = policy.prepare(group, PATH, request);
    assertTrue(policy.isGroupFiltered(group.id()));
    when(published.find(group.id(), "src/contrib")).thenReturn(Optional.of(snapshot(group.id(), 9L,
        Map.of("@members", RService.fingerprint(Map.of())))));
    var binding = new RRegistryDao.GroupBinding(1L, group.id(), "src/contrib", 9L, PATH,
        denied.id(), 4L, PATH, "a".repeat(32), "b".repeat(64), 12L, Instant.EPOCH);
    when(registry.findGroupBinding(group.id(), "src/contrib", 9L, PATH)).thenReturn(Optional.of(binding));
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> service.get(projected, PATH, false));
    verify(proxy, never()).getBoundGroupPackage(any(), any(), anyBoolean());
    verify(runtimes, never()).resolveById(denied.id());
  }

  private static RRegistryDao.Snapshot snapshot(
      long repositoryId, long revision, Map<String, String> manifest) {
    return new RRegistryDao.Snapshot(
        repositoryId, "src/contrib", revision, 1, manifest, "c".repeat(64), Instant.EPOCH);
  }

  private static RepositoryRuntime runtime(
      long id, RepositoryType type, String writePolicy, List<RepositoryRuntime> members) {
    return new RepositoryRuntime(
        id, "r-" + id, RepositoryFormat.R, type, "r-" + type.name().toLowerCase(), true,
        1L, writePolicy, null, null, true,
        type == RepositoryType.PROXY ? "https://example.invalid/" : null,
        60, 60, true, null, members);
  }
}
