package com.github.klboke.kkrepo.server.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RoutingRuleDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPath;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPathParser;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import com.github.klboke.kkrepo.server.cache.NexusCacheType;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheController;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheInfo;
import com.github.klboke.kkrepo.server.cache.VersionWatermark;
import com.github.klboke.kkrepo.server.routingrules.RepositoryRoutingPolicy;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class MavenGroupRoutingTest {
  @Test
  void nestedCacheReplacedByAnotherRequestCannotBePromotedUnderRestrictivePolicy() throws IOException {
    assertNestedCachePromotion(true);
  }

  @Test
  void matchingNestedCacheGenerationCanStillBePromoted() throws IOException {
    assertNestedCachePromotion(false);
  }

  private void assertNestedCachePromotion(boolean overwritten) throws IOException {
    MavenPath path = new MavenPathParser().parsePath("org/acme/demo/1.0/demo-1.0.jar");
    var rules = mock(RoutingRuleDao.class);
    when(rules.bindings()).thenReturn(List.of(new RoutingRuleDao.Binding(3,
        new RoutingRuleDao.Rule(1, "private", "", "BLOCK", List.of(java.util.regex.Pattern.quote("/" + path.path()))))));
    var routing = new RepositoryRoutingPolicy(rules);
    routing.initialize();
    var tokens = new NexusLikeCacheController(mock(VersionWatermark.class), 2, routing);
    var hosted = runtime(2, "maven-releases", RepositoryType.HOSTED, List.of());
    var proxy = runtime(3, "nexus-dev", RepositoryType.PROXY, List.of());
    var nested = runtime(11, "nested", RepositoryType.GROUP, List.of(proxy, hosted));
    var outer = runtime(10, "outer", RepositoryType.GROUP, List.of(nested));
    var restrictive = new MockHttpServletRequest("GET", "/repository/outer/" + path.path());
    var permissive = new MockHttpServletRequest("GET", "/repository/outer/" + path.path());
    permissive.addParameter("allow", "true");
    try {
      RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(permissive));
      routing.prepare(outer, path.path(), permissive);
      var otherGeneration = tokens.current(nested.id(), NexusCacheType.CONTENT);
      RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(restrictive));
      RepositoryRuntime projected = routing.prepare(outer, path.path(), restrictive);
      var activeGeneration = tokens.current(nested.id(), NexusCacheType.CONTENT);
      assertNotEquals(activeGeneration.cacheToken(), otherGeneration.cacheToken());
      var safe = snapshot(900,
          NexusLikeCacheInfo.applyToAttributes(Map.of(), activeGeneration));
      var replaced = snapshot(901,
          NexusLikeCacheInfo.applyToAttributes(Map.of(), otherGeneration));
      var cache = mock(AssetMetadataCache.class);
      when(cache.find(eq(outer.id()), eq(path.path()), any())).thenReturn(Optional.empty());
      // Model B replacing the nested row after A selected its response and before outer promotion.
      when(cache.find(eq(nested.id()), eq(path.path()), any()))
          .thenReturn(Optional.of(safe), Optional.of(overwritten ? replaced : safe));
      var writer = mock(MavenAssetWriter.class);
      var storage = mock(BlobStorage.class);
      var registry = mock(BlobStorageRegistry.class);
      when(registry.forBlobStoreId(1L)).thenReturn(storage);
      when(storage.get(any())).thenReturn(Optional.of(
          new ByteArrayInputStream("allowed".getBytes(StandardCharsets.UTF_8))));
      var service = new MavenGroupService(mock(MavenHostedService.class), mock(MavenProxyService.class),
          mock(AssetDao.class), registry, writer, cache, tokens, null, routing);
      try (var body = service.get(projected, path, false).body()) {
        assertEquals("allowed", new String(body.readAllBytes(), StandardCharsets.UTF_8));
      }
      if (overwritten) {
        verifyNoInteractions(writer);
      } else {
        verify(writer).referenceCachedAsset(projected, path, safe, "group", nested.name());
      }
    } finally {
      RequestContextHolder.resetRequestAttributes();
    }
  }

  private static RepositoryRuntime runtime(
      long id, String name, RepositoryType type, List<RepositoryRuntime> members) {
    return new RepositoryRuntime(id, name, RepositoryFormat.MAVEN2, type,
        "maven2-" + type.name().toLowerCase(java.util.Locale.ROOT), true, 1L,
        null, "MIXED", "PERMISSIVE", true,
        type == RepositoryType.PROXY ? "https://repo.example/maven2/" : null,
        1440, 1440, true, null, members);
  }

  private static CachedAssetMetadata snapshot(long id, Map<String, Object> attributes) {
    var row = mock(CachedAssetMetadata.class);
    when(row.attributes()).thenReturn(attributes);
    when(row.toBlobRecord()).thenReturn(new AssetBlobRecord(
        id, 1L, "s3://bucket/objects/" + id, null, "objects/" + id, null,
        "sha1-" + id, "sha256-" + id, "md5-" + id, 7L, "application/java-archive",
        "system", null, Instant.EPOCH, Instant.EPOCH, Map.of()));
    return row;
  }
}
