package com.github.klboke.kkrepo.server.npm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.NpmReleaseIndexDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ProxyStateDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.protocol.npm.NpmPackageId;
import com.github.klboke.kkrepo.protocol.npm.NpmMinimumReleaseAge;
import com.github.klboke.kkrepo.protocol.npm.NpmPath;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import com.github.klboke.kkrepo.server.proxy.PackageIntegrity;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.proxy.ProxyNegativeCache;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.proxy.RepositoryOutboundBlock.Blocked;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

class NpmProxyRuntimeTest {
  private static final NpmPackageId PACKAGE = NpmPackageId.parse("demo");
  private static final String TARBALL = "demo-1.0.0.tgz";
  private static final String TARBALL_PATH = "demo/-/" + TARBALL;

  @Test
  void invalidTarballLeavesTheCachedVersionAvailableForRetry() throws Exception {
    Fixture f = fixture();
    RepositoryRuntime runtime = runtime(1, 7L);
    var stale = snapshot(TARBALL_PATH, Instant.EPOCH, "tarball", Map.of());
    when(f.cache.find(eq(10L), eq(TARBALL_PATH), any())).thenReturn(Optional.empty(), Optional.of(stale));
    when(f.fetcher.fetchWithBodyRetry(any(), eq(TARBALL_PATH), any()))
        .thenThrow(PackageIntegrity.InvalidPackage.class);
    var fallback = RepositoryResponse.noBody(200);
    when(f.hosted.getTarball(runtime, PACKAGE, TARBALL, true)).thenReturn(fallback);
    assertThrows(NpmExceptions.BadUpstreamException.class,
        () -> f.service.getTarball(runtime, PACKAGE, TARBALL, true));
    assertEquals(fallback, f.service.getTarball(runtime, PACKAGE, TARBALL, true));
    verify(f.assetDao, never()).touchAssetLastUpdated(eq(stale.assetId()), any());
  }

  @Test
  void manualBlockServesPackageAndTarballFromLocalStorageWithoutFailureAccounting() throws Exception {
    var fixture = fixture();
    var runtime = runtime(1, 7L);
    var packageRoot = snapshot("demo", Instant.EPOCH, "package-root", Map.of());
    var tarball = snapshot(TARBALL_PATH, Instant.EPOCH, "tarball", Map.of());
    when(fixture.cache.find(eq(runtime.id()), eq("demo"), any())).thenReturn(Optional.of(packageRoot));
    when(fixture.cache.find(eq(runtime.id()), eq(TARBALL_PATH), any())).thenReturn(Optional.of(tarball));
    var cached = RepositoryResponse.noBody(200);
    when(fixture.hosted.getPackage(runtime, PACKAGE, "base", true, NpmPackumentVariant.FULL)).thenReturn(cached);
    when(fixture.hosted.getTarball(runtime, PACKAGE, TARBALL, true)).thenReturn(cached);
    when(fixture.fetcher.fetchWithBodyRetry(any(), anyString(), any())).thenThrow(new Blocked());

    assertEquals(0, fixture.service.search(runtime, "demo", 10).get("total"));
    assertSame(cached, fixture.service.getPackage(runtime, PACKAGE, "base", true));
    assertSame(cached, fixture.service.getTarball(runtime, PACKAGE, TARBALL, true));
    verify(fixture.proxyStateDao, never()).recordFailure(eq(runtime.id()), anyLong(), anyString(), any());
  }

  @Test
  void manualBlockPreservesReleaseAgeFilteringWithoutCachingAMiss() throws Exception {
    var fixture = fixture();
    var runtime = runtime(1, 7L, 60);
    var packageRoot = snapshot("demo", Instant.EPOCH, "package-root", Map.of());
    when(fixture.cache.find(eq(runtime.id()), eq("demo"), any()))
        .thenReturn(Optional.of(packageRoot), Optional.empty());
    when(fixture.hosted.packageRoot(packageRoot)).thenReturn(
        Optional.of(packument("1.0.0", "2026-07-19T11:00:00Z")));
    when(fixture.fetcher.fetchWithBodyRetry(any(), anyString(), any())).thenThrow(new Blocked());

    assertEquals(200, fixture.service.getPackage(runtime, PACKAGE, "base", true).status());
    assertThrows(NpmExceptions.NpmNotFoundException.class,
        () -> fixture.service.getPackage(runtime, PACKAGE, "base", true));
    verify(fixture.negativeCache, never()).rememberNotFound(eq(runtime), eq("demo"), any());
  }

  @Test
  void servesFreshPackageAndTarballFromHostedCache() throws Exception {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime(60, 7L);
    CachedAssetMetadata packageRoot = snapshot("demo", Instant.now(), "package-root", Map.of());
    CachedAssetMetadata tarball = snapshot(TARBALL_PATH, Instant.now(), "tarball", Map.of());
    when(fixture.cache.find(eq(10L), anyString(), any()))
        .thenAnswer(invocation -> Optional.of(
            invocation.getArgument(1).equals("demo") ? packageRoot : tarball));
    RepositoryResponse packageResponse = RepositoryResponse.noBody(200);
    RepositoryResponse tarballResponse = RepositoryResponse.noBody(200);
    when(fixture.hosted.getPackage(
        runtime, PACKAGE, "http://localhost/repository/npm", true, NpmPackumentVariant.FULL))
        .thenReturn(packageResponse);
    when(fixture.hosted.getTarball(runtime, PACKAGE, TARBALL, false))
        .thenReturn(tarballResponse);

    assertSame(packageResponse, fixture.service.getPackage(
        runtime, PACKAGE, "http://localhost/repository/npm", true));
    assertSame(tarballResponse, fixture.service.getTarball(runtime, PACKAGE, TARBALL, false));
    verify(fixture.fetcher, never()).fetchWithBodyRetry(any(), anyString(), any());
  }

  @Test
  void fetchesPackumentRewritesTarballUrlsAndSupportsInstallVariant() throws Exception {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime(1, 7L);
    when(fixture.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.empty());
    when(fixture.registry.forBlobStoreId(7L)).thenReturn(fixture.storage);
    respond(fixture.fetcher, new HttpRemoteFetcher.Result(
        200, Map.of("Content-Type", "application/json", "ETag", "\"root\""),
        new ByteArrayInputStream("""
            {"name":"demo","dist-tags":{"latest":"1.0.0"},"versions":{
              "1.0.0":{"name":"demo","version":"1.0.0",
                "dist":{"tarball":"https://registry.npmjs.org/demo/-/demo-1.0.0.tgz"}}
            }}
            """.getBytes(StandardCharsets.UTF_8))));
    when(fixture.writer.writePackageRoot(
        eq(runtime), eq(fixture.storage), eq(7L), eq(PACKAGE), any(),
        eq("proxy"), isNull(), eq(Map.of("remoteEtag", "root"))))
        .thenReturn(stored("demo", "package-root", "application/json"));

    RepositoryResponse response = fixture.service.getPackage(
        runtime, PACKAGE, "http://localhost/repository/npm", false,
        NpmPackumentVariant.INSTALL_V1);
    String json = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);

    assertTrue(json.contains("http://localhost/repository/npm/demo/-/demo-1.0.0.tgz"));
    assertEquals("application/json", response.contentType());
    verify(fixture.proxyStateDao).recordSuccess(eq(10L), any());
    verify(fixture.negativeCache).invalidate(runtime, "demo");
  }

  @Test
  void minimumReleaseAgeFiltersPackumentRewindsLatestAndRequestsFullMetadata() throws Exception {
    Instant now = Instant.parse("2026-07-19T12:00:00Z");
    Fixture fixture = fixture(Clock.fixed(now, ZoneOffset.UTC));
    RepositoryRuntime runtime = runtime(1, 7L, 60);
    when(fixture.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.empty());
    when(fixture.registry.forBlobStoreId(7L)).thenReturn(fixture.storage);
    respond(fixture.fetcher, new HttpRemoteFetcher.Result(
        200, Map.of("Content-Type", "application/json"),
        new ByteArrayInputStream("""
            {"name":"demo","dist-tags":{"latest":"1.1.0"},
             "time":{"1.0.0":"2026-07-18T12:00:00Z","1.1.0":"2026-07-19T11:30:01Z"},
             "versions":{
               "1.0.0":{"name":"demo","version":"1.0.0","dist":{"tarball":"https://registry.npmjs.org/demo/-/demo-1.0.0.tgz"}},
               "1.1.0":{"name":"demo","version":"1.1.0","dist":{"tarball":"https://registry.npmjs.org/demo/-/demo-1.1.0.tgz"}}
             }}
            """.getBytes(StandardCharsets.UTF_8))));
    when(fixture.writer.writePackageRoot(
        eq(runtime), eq(fixture.storage), eq(7L), eq(PACKAGE), any(),
        eq("proxy"), isNull(), any(),
        any(NpmMinimumReleaseAge.ReleaseIndex.class)))
        .thenAnswer(invocation -> stored(
            "demo", "package-root", "application/json", invocation.getArgument(7)));

    RepositoryResponse response = fixture.service.getPackage(runtime, PACKAGE, "base", false);
    Map<?, ?> body = new ObjectMapper().readValue(response.body(), Map.class);
    Map<?, ?> versions = (Map<?, ?>) body.get("versions");
    Map<?, ?> tags = (Map<?, ?>) body.get("dist-tags");
    Map<?, ?> time = (Map<?, ?>) body.get("time");

    assertTrue(versions.containsKey("1.0.0"));
    assertFalse(versions.containsKey("1.1.0"));
    assertEquals("1.0.0", tags.get("latest"));
    assertTrue(time.containsKey("1.0.0"));
    assertFalse(time.containsKey("1.1.0"));
    ArgumentCaptor<HttpRemoteFetcher.Request> request =
        ArgumentCaptor.forClass(HttpRemoteFetcher.Request.class);
    verify(fixture.fetcher).fetchWithBodyRetry(request.capture(), eq("demo"), any());
    assertEquals("application/json", request.getValue().accept());
  }

  @Test
  void minimumReleaseAgeBlocksDirectCachedTarballRequests() {
    Instant now = Instant.parse("2026-07-19T12:00:00Z");
    Fixture fixture = fixture(Clock.fixed(now, ZoneOffset.UTC));
    RepositoryRuntime runtime = runtime(60, 7L, 60);
    CachedAssetMetadata packageSnapshot = snapshot("demo", now, "package-root", Map.of());
    when(fixture.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.of(packageSnapshot));
    when(fixture.hosted.packageRoot(packageSnapshot)).thenReturn(Optional.of(packument(
        "1.0.0", "2026-07-19T11:30:01Z")));
    NpmReleaseIndexDao.TarballPolicy indexed = new NpmReleaseIndexDao.TarballPolicy(
        new NpmReleaseIndexDao.Status(1L, 2L, true, 1, now),
        false,
        List.of(new NpmReleaseIndexDao.Release(
            0, "1.0.0", Instant.parse("2026-07-19T11:30:01Z"), null, TARBALL)));
    when(fixture.releaseIndexDao.findTarballPolicy(1L, 2L, TARBALL, null, null))
        .thenReturn(Optional.empty(), Optional.of(indexed), Optional.of(indexed));

    NpmExceptions.ReleaseAgeDenied denied = null;
    for (int attempt = 0; attempt < 2; attempt++) {
      denied = assertThrows(
          NpmExceptions.ReleaseAgeDenied.class,
          () -> fixture.service.getTarball(runtime, PACKAGE, TARBALL, false));
    }

    assertTrue(denied.getMessage().contains("until 2026-07-19T12:30:01Z"));
    verify(fixture.hosted).packageRoot(packageSnapshot);
    verify(fixture.hosted, never()).getTarball(runtime, PACKAGE, TARBALL, false);
  }

  @Test
  void minimumReleaseAgeAllowsRepeatedCachedTarballWithoutReloadingPackument() throws Exception {
    Instant now = Instant.parse("2026-07-19T12:00:00Z");
    Fixture fixture = fixture(Clock.fixed(now, ZoneOffset.UTC));
    RepositoryRuntime runtime = runtime(60, 7L, 60);
    CachedAssetMetadata packageSnapshot = snapshot("demo", now, "package-root", Map.of());
    CachedAssetMetadata tarballSnapshot = snapshot(TARBALL_PATH, now, "tarball", Map.of());
    when(fixture.cache.find(eq(10L), anyString(), any())).thenAnswer(invocation ->
        Optional.of("demo".equals(invocation.getArgument(1))
            ? packageSnapshot
            : tarballSnapshot));
    when(fixture.hosted.packageRoot(packageSnapshot)).thenReturn(Optional.of(packument(
        "1.0.0", "2026-07-19T10:00:00Z")));
    NpmReleaseIndexDao.TarballPolicy indexed = new NpmReleaseIndexDao.TarballPolicy(
        new NpmReleaseIndexDao.Status(1L, 2L, true, 1, now),
        false,
        List.of(new NpmReleaseIndexDao.Release(
            0, "1.0.0", Instant.parse("2026-07-19T10:00:00Z"), null, TARBALL)));
    when(fixture.releaseIndexDao.findTarballPolicy(1L, 2L, TARBALL, null, null))
        .thenReturn(Optional.empty(), Optional.of(indexed), Optional.of(indexed));
    RepositoryResponse expected = RepositoryResponse.noBody(200);
    when(fixture.hosted.getTarball(runtime, PACKAGE, TARBALL, false)).thenReturn(expected);

    assertSame(expected, fixture.service.getTarball(runtime, PACKAGE, TARBALL, false));
    assertSame(expected, fixture.service.getTarball(runtime, PACKAGE, TARBALL, false));

    verify(fixture.hosted).packageRoot(packageSnapshot);
    verify(fixture.fetcher, never()).fetchWithBodyRetry(any(), anyString(), any());
  }

  @Test
  void minimumReleaseAgeAllowsSharedTarballWhenAnyIndexedVersionIsEligible() throws Exception {
    Instant now = Instant.parse("2026-07-19T12:00:00Z");
    Fixture fixture = fixture(Clock.fixed(now, ZoneOffset.UTC));
    RepositoryRuntime runtime = runtime(60, 7L, 60);
    CachedAssetMetadata packageSnapshot = snapshot(
        "demo", now, "package-root", Map.of("npmFullMetadata", "true"));
    CachedAssetMetadata tarballSnapshot = snapshot(TARBALL_PATH, now, "tarball", Map.of());
    when(fixture.cache.find(eq(10L), anyString(), any())).thenAnswer(invocation ->
        Optional.of("demo".equals(invocation.getArgument(1))
            ? packageSnapshot
            : tarballSnapshot));
    NpmReleaseIndexDao.TarballPolicy indexed = new NpmReleaseIndexDao.TarballPolicy(
        new NpmReleaseIndexDao.Status(1L, 2L, true, 2, now),
        false,
        List.of(
            new NpmReleaseIndexDao.Release(
                0, "1.0.0", Instant.parse("2026-07-19T10:00:00Z"), null, TARBALL),
            new NpmReleaseIndexDao.Release(
                1, "1.1.0", Instant.parse("2026-07-19T11:30:01Z"), null, TARBALL)));
    when(fixture.releaseIndexDao.findTarballPolicy(1L, 2L, TARBALL, null, null))
        .thenReturn(Optional.of(indexed));
    RepositoryResponse expected = RepositoryResponse.noBody(200);
    when(fixture.hosted.getTarball(runtime, PACKAGE, TARBALL, false)).thenReturn(expected);

    assertSame(expected, fixture.service.getTarball(runtime, PACKAGE, TARBALL, false));

    verify(fixture.hosted, never()).packageRoot(any(CachedAssetMetadata.class));
    verify(fixture.fetcher, never()).fetchWithBodyRetry(any(), anyString(), any());
  }

  @Test
  @SuppressWarnings("unchecked")
  void minimumReleaseAgeAllowsSharedTarballOnPackumentFallback() throws Exception {
    Instant now = Instant.parse("2026-07-19T12:00:00Z");
    Fixture fixture = fixtureWithoutReleaseIndex(Clock.fixed(now, ZoneOffset.UTC));
    RepositoryRuntime runtime = runtime(60, 7L, 60);
    CachedAssetMetadata packageSnapshot = snapshot(
        "demo", now, "package-root", Map.of("npmFullMetadata", "true"));
    CachedAssetMetadata tarballSnapshot = snapshot(TARBALL_PATH, now, "tarball", Map.of());
    when(fixture.cache.find(eq(10L), anyString(), any())).thenAnswer(invocation ->
        Optional.of("demo".equals(invocation.getArgument(1))
            ? packageSnapshot
            : tarballSnapshot));
    Map<String, Object> root = new ObjectMapper().readValue("""
        {"name":"demo","dist-tags":{"latest":"1.1.0"},
         "time":{"1.0.0":"2026-07-19T10:00:00Z","1.1.0":"2026-07-19T11:30:01Z"},
         "versions":{
           "1.0.0":{"name":"demo","version":"1.0.0","dist":{"tarball":"https://registry.npmjs.org/demo/-/demo-1.0.0.tgz"}},
           "1.1.0":{"name":"demo","version":"1.1.0","dist":{"tarball":"https://registry.npmjs.org/demo/-/demo-1.0.0.tgz"}}
         }}
        """, Map.class);
    when(fixture.hosted.packageRoot(packageSnapshot)).thenReturn(Optional.of(root));
    RepositoryResponse expected = RepositoryResponse.noBody(200);
    when(fixture.hosted.getTarball(runtime, PACKAGE, TARBALL, false)).thenReturn(expected);

    assertSame(expected, fixture.service.getTarball(runtime, PACKAGE, TARBALL, false));

    verify(fixture.fetcher, never()).fetchWithBodyRetry(any(), anyString(), any());
  }

  @Test
  void minimumReleaseAgeUsesTargetedIndexWithoutLoadingPackumentBlob() throws Exception {
    Instant now = Instant.parse("2026-07-19T12:00:00Z");
    Instant lastVerified = Instant.parse("2026-07-19T11:59:00Z");
    Fixture fixture = fixture(Clock.fixed(now, ZoneOffset.UTC));
    RepositoryRuntime runtime = runtime(60, 7L, 60);
    CachedAssetMetadata packageSnapshot = snapshot(
        "demo", lastVerified, "package-root", Map.of("npmFullMetadata", "true"));
    CachedAssetMetadata tarballSnapshot = snapshot(TARBALL_PATH, now, "tarball", Map.of());
    when(fixture.cache.find(eq(10L), anyString(), any())).thenAnswer(invocation ->
        Optional.of("demo".equals(invocation.getArgument(1))
            ? packageSnapshot
            : tarballSnapshot));
    NpmReleaseIndexDao.Status status =
        new NpmReleaseIndexDao.Status(1L, 2L, true, 1, lastVerified);
    List<NpmReleaseIndexDao.Release> releases = List.of(new NpmReleaseIndexDao.Release(
        0, "1.0.0", Instant.parse("2026-07-19T10:00:00Z"), null, TARBALL));
    when(fixture.releaseIndexDao.findTarballPolicy(
        1L, 2L, TARBALL,
        Instant.parse("2026-07-19T10:59:00Z"),
        Instant.parse("2026-07-19T11:00:00Z")))
        .thenReturn(Optional.of(new NpmReleaseIndexDao.TarballPolicy(
            status, false, releases)));
    RepositoryResponse expected = RepositoryResponse.noBody(200);
    when(fixture.hosted.getTarball(runtime, PACKAGE, TARBALL, false)).thenReturn(expected);

    assertSame(expected, fixture.service.getTarball(runtime, PACKAGE, TARBALL, false));

    verify(fixture.releaseIndexDao).findTarballPolicy(
        1L, 2L, TARBALL,
        Instant.parse("2026-07-19T10:59:00Z"),
        Instant.parse("2026-07-19T11:00:00Z"));
    verify(fixture.releaseIndexDao, never()).findStatus(eq(1L), eq(2L));
    verify(fixture.releaseIndexDao, never()).hasMaturityBoundary(
        eq(1L), eq(2L), any(), any());
    verify(fixture.releaseIndexDao, never()).findByTarball(eq(1L), eq(2L), anyString());
    verify(fixture.releaseIndexDao, never()).findSnapshot(eq(1L), eq(2L));
    verify(fixture.hosted, never()).packageRoot(any(CachedAssetMetadata.class));
    verify(fixture.fetcher, never()).fetchWithBodyRetry(any(), anyString(), any());
  }

  @Test
  @SuppressWarnings("unchecked")
  void minimumReleaseAgeAlsoFiltersDirectDistTagEndpoint() throws Exception {
    Instant now = Instant.parse("2026-07-19T12:00:00Z");
    Fixture fixture = fixture(Clock.fixed(now, ZoneOffset.UTC));
    RepositoryRuntime runtime = runtime(60, 7L, 60);
    CachedAssetMetadata packageSnapshot = snapshot("demo", now, "package-root", Map.of());
    Map<String, Object> raw = new ObjectMapper().readValue("""
        {"name":"demo","dist-tags":{"latest":"2.0.0"},
         "time":{"1.0.0":"2026-07-18T12:00:00Z","2.0.0":"2026-07-19T11:30:01Z"},
         "versions":{
           "1.0.0":{"name":"demo","version":"1.0.0","dist":{"tarball":"https://registry.npmjs.org/demo/-/demo-1.0.0.tgz"}},
           "2.0.0":{"name":"demo","version":"2.0.0","dist":{"tarball":"https://registry.npmjs.org/demo/-/demo-2.0.0.tgz"}}
         }}
        """, Map.class);
    when(fixture.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.of(packageSnapshot));
    when(fixture.hosted.packageRoot(packageSnapshot)).thenReturn(Optional.of(raw));

    RepositoryResponse response = fixture.service.getDistTags(runtime, PACKAGE, false);
    Map<?, ?> tags = new ObjectMapper().readValue(response.body(), Map.class);
    RepositoryResponse repeated = fixture.service.getDistTags(runtime, PACKAGE, false);

    assertEquals("1.0.0", tags.get("latest"));
    assertEquals(tags, new ObjectMapper().readValue(repeated.body(), Map.class));
    verify(fixture.hosted).packageRoot(packageSnapshot);
    verify(fixture.hosted, never()).getDistTags(runtime, PACKAGE, false);
  }

  @Test
  void verifiedFullMetadataWithMissingTimesDoesNotForceRefetchOnEveryRequest() throws Exception {
    Instant now = Instant.parse("2026-07-19T12:00:00Z");
    Fixture fixture = fixture(Clock.fixed(now, ZoneOffset.UTC));
    RepositoryRuntime runtime = runtime(60, 7L, 60);
    CachedAssetMetadata packageSnapshot = snapshot(
        "demo", now, "package-root",
        Map.of("npmFullMetadata", "true", "npmCompletePublishTimes", "false"));
    Map<String, Object> raw = packument("1.0.0", "2026-07-19T10:00:00Z");
    raw.remove("time");
    when(fixture.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.of(packageSnapshot));
    when(fixture.hosted.packageRoot(packageSnapshot)).thenReturn(Optional.of(raw));

    RepositoryResponse first = fixture.service.getPackage(runtime, PACKAGE, "base", false);
    RepositoryResponse second = fixture.service.getPackage(runtime, PACKAGE, "base", false);

    assertTrue(((Map<?, ?>) new ObjectMapper().readValue(first.body(), Map.class)
        .get("versions")).isEmpty());
    assertTrue(((Map<?, ?>) new ObjectMapper().readValue(second.body(), Map.class)
        .get("versions")).isEmpty());
    verify(fixture.hosted).packageRoot(packageSnapshot);
    verify(fixture.fetcher, never()).fetchWithBodyRetry(any(), anyString(), any());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void maturityBoundaryForcesRevalidationAndUnavailableUpstreamKeepsVersionHidden(boolean manuallyBlocked)
      throws Exception {
    Instant now = Instant.parse("2026-07-19T12:01:00Z");
    Instant lastVerified = Instant.parse("2026-07-19T11:59:00Z");
    Fixture fixture = fixture(Clock.fixed(now, ZoneOffset.UTC));
    RepositoryRuntime runtime = runtime(-1, 7L, 60);
    CachedAssetMetadata packageSnapshot = snapshot(
        "demo", lastVerified, "package-root", Map.of("remoteEtag", "root"));
    Map<String, Object> raw = packument("1.0.0", "2026-07-19T11:00:00Z");
    when(fixture.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.of(packageSnapshot));
    when(fixture.hosted.packageRoot(packageSnapshot)).thenReturn(Optional.of(raw));
    if (manuallyBlocked) {
      when(fixture.fetcher.fetchWithBodyRetry(any(), eq("demo"), any())).thenThrow(new Blocked());
    } else {
      respond(fixture.fetcher, new HttpRemoteFetcher.Result(
          503, Map.of(), new ByteArrayInputStream(new byte[0])));
    }

    RepositoryResponse response = fixture.service.getPackage(runtime, PACKAGE, "base", false);
    Map<?, ?> body = new ObjectMapper().readValue(response.body(), Map.class);

    assertTrue(((Map<?, ?>) body.get("versions")).isEmpty(),
        "a failed maturity-boundary revalidation must keep the release hidden");
    verify(fixture.fetcher).fetchWithBodyRetry(any(), eq("demo"), any());
    verify(fixture.proxyStateDao, org.mockito.Mockito.times(manuallyBlocked ? 0 : 1))
        .recordFailure(eq(10L), eq(30L), anyString(), eq(now));
  }

  @Test
  void cachesTarballForHeadAndInfersVersion() throws Exception {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime(1, 7L);
    when(fixture.cache.find(eq(10L), eq(TARBALL_PATH), any())).thenReturn(Optional.empty());
    when(fixture.registry.forBlobStoreId(7L)).thenReturn(fixture.storage);
    respond(fixture.fetcher, new HttpRemoteFetcher.Result(
        200, Map.of("Content-Type", "application/octet-stream", "ETag", "\"tar\""),
        new ByteArrayInputStream("tarball".getBytes(StandardCharsets.UTF_8))));
    when(fixture.writer.writeTarball(
        eq(runtime), eq(fixture.storage), eq(7L), eq(PACKAGE), eq("1.0.0"), eq(TARBALL),
        any(), eq("application/octet-stream"), eq("proxy"), isNull(),
        eq(Map.of("remoteEtag", "tar", "npmTarballSourceUrlHash",
            sourceHash("https://registry.npmjs.org/" + TARBALL_PATH))), eq(false), any()))
        .thenReturn(stored(TARBALL_PATH, "tarball", "application/octet-stream"));

    RepositoryResponse response = fixture.service.getTarball(runtime, PACKAGE, TARBALL, true);

    assertEquals(200, response.status());
    assertEquals(7L, response.contentLength());
    verify(fixture.negativeCache).invalidate(runtime, TARBALL_PATH);
  }

  @Test
  void handlesNotModifiedRemoteMissAndStaleFailureFallback() throws Exception {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime(1, 7L);
    CachedAssetMetadata stale = snapshot(
        "demo", Instant.EPOCH, "package-root",
        Map.of("remoteEtag", "etag", "remoteLastModified", "invalid"));
    RepositoryResponse expected = RepositoryResponse.noBody(200);
    when(fixture.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.of(stale));
    when(fixture.hosted.getPackage(
        runtime, PACKAGE, "base", true, NpmPackumentVariant.FULL)).thenReturn(expected);
    respond(fixture.fetcher, new HttpRemoteFetcher.Result(
        304, Map.of(), new ByteArrayInputStream(new byte[0])));

    assertSame(expected, fixture.service.getPackage(runtime, PACKAGE, "base", true));
    verify(fixture.assetDao).touchAssetLastUpdated(eq(1L), any());
    verify(fixture.cache).touchVerified(eq(10L), eq("demo"), any(), eq(null));

    Fixture missing = fixture();
    when(missing.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.empty());
    respond(missing.fetcher, new HttpRemoteFetcher.Result(
        404, Map.of(), new ByteArrayInputStream(new byte[0])));
    assertThrows(NpmExceptions.NpmNotFoundException.class,
        () -> missing.service.getPackage(runtime, PACKAGE, "base", false));
    verify(missing.negativeCache).rememberNotFound(eq(runtime), eq("demo"), any());

    Fixture failed = fixture();
    when(failed.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.of(stale));
    when(failed.hosted.getPackage(
        runtime, PACKAGE, "base", false, NpmPackumentVariant.FULL)).thenReturn(expected);
    respond(failed.fetcher, new HttpRemoteFetcher.Result(
        503, Map.of(), new ByteArrayInputStream(new byte[0])));
    assertSame(expected, failed.service.getPackage(runtime, PACKAGE, "base", false));
    verify(failed.proxyStateDao).recordFailure(eq(10L), eq(30L), anyString(), any());
  }

  @Test
  void refusedPathIsNotFoundAndDoesNotBlockTheRepository() throws Exception {
    for (int minimumReleaseAge : List.of(0, 60)) {
      RepositoryRuntime runtime = runtime(1, 7L, minimumReleaseAge);
      Fixture packageRoot = fixture();
      when(packageRoot.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.empty());
      respond(packageRoot.fetcher, new HttpRemoteFetcher.Result(403, Map.of(), InputStream.nullInputStream()));
      assertThrows(NpmExceptions.NpmNotFoundException.class,
          () -> packageRoot.service.getPackage(runtime, PACKAGE, "base", false));
      verify(packageRoot.proxyStateDao, never()).recordSuccess(eq(10L), any());
      verify(packageRoot.proxyStateDao, never()).recordFailure(anyLong(), anyLong(), any(), any());
      verify(packageRoot.negativeCache).rememberRefused(
          eq(runtime), eq("demo"), isNull(), eq(false), isNull(), any());
      verify(packageRoot.negativeCache, never()).rememberNotFound(any(), any(), any());
    }
  }

  @Test
  void refusedTarballOnlyBacksOffTheTarballPath() throws Exception {
    var runtime = runtime(1, 7L);
    var f = fixture();
    when(f.negativeCache.captureToken(runtime)).thenReturn("generation");
    respond(f.fetcher, new HttpRemoteFetcher.Result(403, Map.of("Retry-After", "120"), InputStream.nullInputStream()));
    assertThrows(NpmExceptions.NpmNotFoundException.class,
        () -> f.service.getTarball(runtime, PACKAGE, TARBALL, false));
    verify(f.negativeCache).rememberRefused(
        eq(runtime), eq(TARBALL_PATH), eq("generation"), eq(false), eq("120"), any());
    verify(f.proxyStateDao, never()).recordSuccess(anyLong(), any());
    verify(f.proxyStateDao, never()).recordFailure(anyLong(), anyLong(), any(), any());
  }

  @Test
  void refusalCooldownKeepsStaleContentAndReleaseAgeChecks() throws Exception {
    var f = fixture();
    var runtime = runtime(1, 7L);
    var packageRoot = snapshot("demo", Instant.EPOCH, "package-root", Map.of());
    var tarball = snapshot(TARBALL_PATH, Instant.EPOCH, "tarball", Map.of());
    when(f.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.of(packageRoot));
    when(f.cache.find(eq(10L), eq(TARBALL_PATH), any())).thenReturn(Optional.of(tarball));
    when(f.negativeCache.isNotFoundCached(any(), anyString())).thenReturn(true);
    var local = RepositoryResponse.noBody(200);
    when(f.hosted.getPackage(runtime, PACKAGE, "base", true, NpmPackumentVariant.FULL)).thenReturn(local);
    when(f.hosted.getTarball(runtime, PACKAGE, TARBALL, true)).thenReturn(local);
    assertSame(local, f.service.getPackage(runtime, PACKAGE, "base", true));
    assertSame(local, f.service.getTarball(runtime, PACKAGE, TARBALL, true));
    when(f.hosted.packageRoot(packageRoot)).thenReturn(Optional.of(packument("1.0.0", "2026-07-19T11:00:00Z")));
    assertEquals(200, f.service.getPackage(runtime(1, 7L, 60), PACKAGE, "base", true).status());
    verify(f.fetcher, never()).fetchWithBodyRetry(any(), anyString(), any());
  }

  @Test
  void validatesNegativeCacheRuntimeKindContentAndBlobStore() throws Exception {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime(1, 7L);
    when(fixture.cache.find(eq(10L), eq(TARBALL_PATH), any())).thenReturn(Optional.empty());
    when(fixture.negativeCache.isNotFoundCached(runtime, TARBALL_PATH)).thenReturn(true);
    assertThrows(NpmExceptions.NpmNotFoundException.class,
        () -> fixture.service.getTarball(runtime, PACKAGE, TARBALL, false));
    assertThrows(IllegalStateException.class, () -> fixture.service.get(
        hostedRuntime(),
        new NpmPath(NpmPath.Kind.PACKAGE_ROOT, "demo", PACKAGE, null, null, null, null),
        "base", false));

    Fixture html = fixture();
    when(html.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.empty());
    respond(html.fetcher, new HttpRemoteFetcher.Result(
        200, Map.of("Content-Type", "text/html"),
        new ByteArrayInputStream("<html>login</html>".getBytes(StandardCharsets.UTF_8))));
    assertThrows(NpmExceptions.NpmNotFoundException.class,
        () -> html.service.getPackage(runtime, PACKAGE, "base", false));

    Fixture noStore = fixture();
    when(noStore.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.empty());
    respond(noStore.fetcher, new HttpRemoteFetcher.Result(
        200, Map.of("Content-Type", "application/json"),
        new ByteArrayInputStream("{\"name\":\"demo\"}".getBytes(StandardCharsets.UTF_8))));
    assertThrows(IllegalStateException.class,
        () -> noStore.service.getPackage(runtime(1, null), PACKAGE, "base", false));
  }

  @Test
  void compatibilityConstructorsDefaultReleaseAgeCollaborators() {
    Fixture fixture = fixture();
    NpmProxyService withClock = new NpmProxyService(
        fixture.assetDao, fixture.registry, fixture.writer, fixture.proxyStateDao,
        fixture.fetcher, fixture.hosted, new ObjectMapper(), fixture.negativeCache,
        fixture.cache, null, Clock.systemUTC());
    NpmProxyService withReleaseAgeCache = new NpmProxyService(
        fixture.assetDao, fixture.registry, fixture.writer, fixture.proxyStateDao,
        fixture.fetcher, fixture.hosted, new ObjectMapper(), fixture.negativeCache,
        fixture.cache, null, new NpmReleaseAgeCache(16, 1024, 1), Clock.systemUTC());
    NpmProxyService withDefaults = new NpmProxyService(
        fixture.assetDao, fixture.registry, fixture.writer, fixture.proxyStateDao,
        fixture.fetcher, fixture.hosted, new ObjectMapper(), fixture.negativeCache,
        fixture.cache, null, null, fixture.releaseIndexDao, null);

    assertTrue(withClock != null);
    assertTrue(withReleaseAgeCache != null);
    assertTrue(withDefaults != null);
  }

  @Test
  void dispatchesEverySupportedGetKindAndRejectsUnknownPaths() {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime(60, 7L);
    CachedAssetMetadata packageRoot = snapshot("demo", Instant.now(), "package-root", Map.of());
    CachedAssetMetadata tarball = snapshot(TARBALL_PATH, Instant.now(), "tarball", Map.of());
    when(fixture.cache.find(eq(10L), anyString(), any())).thenAnswer(invocation ->
        Optional.of(TARBALL_PATH.equals(invocation.getArgument(1)) ? tarball : packageRoot));
    RepositoryResponse packageResponse = RepositoryResponse.noBody(200);
    RepositoryResponse tarballResponse = RepositoryResponse.noBody(200);
    RepositoryResponse tagsResponse = RepositoryResponse.noBody(200);
    when(fixture.hosted.getPackage(
        runtime, PACKAGE, "base", false, NpmPackumentVariant.FULL)).thenReturn(packageResponse);
    when(fixture.hosted.getPackage(
        runtime, PACKAGE, runtime.name(), true, NpmPackumentVariant.FULL))
        .thenReturn(packageResponse);
    when(fixture.hosted.getTarball(runtime, PACKAGE, TARBALL, false)).thenReturn(tarballResponse);
    when(fixture.hosted.getDistTags(runtime, PACKAGE, false)).thenReturn(tagsResponse);

    assertSame(packageResponse, fixture.service.get(runtime,
        path(NpmPath.Kind.PACKAGE_ROOT, null), "base", false));
    assertSame(packageResponse, fixture.service.get(runtime,
        path(NpmPath.Kind.PACKAGE_VERSION, null), "base", false));
    assertSame(tarballResponse, fixture.service.get(runtime,
        path(NpmPath.Kind.TARBALL, TARBALL), "base", false));
    assertSame(tagsResponse, fixture.service.get(runtime,
        path(NpmPath.Kind.DIST_TAGS, null), "base", false));
    assertThrows(NpmExceptions.NpmNotFoundException.class, () -> fixture.service.get(
        runtime, path(NpmPath.Kind.UNKNOWN, null), "base", false));
  }

  @Test
  void tarballUsesPersistedPackumentUrlIncludingScopePrefixEncodingAndQuery() throws Exception {
    var runtime = runtime(60, 7L);
    var pkg = NpmPackageId.parse("@abc/abc-ui");
    for (String scopedFilename : List.of("@abc/", "@abc%2F", "%40abc%2f")) {
      String original = "https://registry.npmjs.org/artgalaxy/repo/@abc%2fabc-ui/-/"
          + scopedFilename + "abc-ui-0.1.1-beta.1.tgz?download=1";
      for (String name : List.of("abc-ui-0.1.1-beta.1.tgz", "@abc/abc-ui-0.1.1-beta.1.tgz")) {
        Fixture fixture = fixture();
        when(fixture.hosted.packageRoot(runtime, pkg)).thenReturn(Optional.of(Map.of("versions", Map.of(
            "0.1.1-beta.1", Map.of("dist", Map.of("tarball", original))))));
        respond(fixture.fetcher, new HttpRemoteFetcher.Result(404, Map.of(), InputStream.nullInputStream()));
        assertThrows(NpmExceptions.NpmNotFoundException.class,
            () -> fixture.service.getTarball(runtime, pkg, name, false));
        var request = ArgumentCaptor.forClass(HttpRemoteFetcher.Request.class);
        verify(fixture.fetcher).fetchWithBodyRetry(request.capture(), eq(pkg.tarballPath(name)), any());
        assertEquals(original, request.getValue().url());
        assertEquals("registry.npmjs.org", request.getValue().trustedHost());
      }
    }
  }

  @Test
  void refreshesStalePackumentBeforeLockfileDownload() throws Exception {
    Fixture fixture = fixture();
    var runtime = runtime(1, 7L);
    when(fixture.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.of(
        snapshot("demo", Instant.EPOCH, "package-root", Map.of())));
    when(fixture.registry.forBlobStoreId(7L)).thenReturn(fixture.storage);
    String refreshed = "https://registry.npmjs.org/custom/demo-1.0.0.tgz?token=fresh";
    Map<String, Object> root = Map.of("versions", Map.of("1.0.0", Map.of("dist", Map.of("tarball", refreshed))));
    when(fixture.writer.writePackageRoot(eq(runtime), eq(fixture.storage), eq(7L), eq(PACKAGE),
        any(), eq("proxy"), isNull(), any())).thenAnswer(invocation -> {
          when(fixture.hosted.packageRoot(runtime, PACKAGE)).thenReturn(Optional.of(root));
          return stored("demo", "package-root", "application/json");
        });
    doAnswer(invocation -> {
      HttpRemoteFetcher.Request request = invocation.getArgument(0);
      HttpRemoteFetcher.ResultHandler<?> handler = invocation.getArgument(2);
      if (request.url().endsWith("/demo")) {
        return handler.handle(new HttpRemoteFetcher.Result(200, Map.of(),
            new ByteArrayInputStream(new ObjectMapper().writeValueAsBytes(root))));
      }
      assertEquals(refreshed, request.url());
      return handler.handle(new HttpRemoteFetcher.Result(404, Map.of(), InputStream.nullInputStream()));
    }).when(fixture.fetcher).fetchWithBodyRetry(any(), anyString(), any());
    assertThrows(NpmExceptions.NpmNotFoundException.class,
        () -> fixture.service.getTarball(runtime, PACKAGE, TARBALL, false));
    verify(fixture.fetcher, org.mockito.Mockito.times(2)).fetchWithBodyRetry(any(), anyString(), any());
  }

  @Test
  void fetchesAbsentPackumentBeforeColdLockfileDownload() throws Exception {
    Fixture fixture = fixture();
    var runtime = runtime(1, 7L);
    when(fixture.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.empty());
    when(fixture.registry.forBlobStoreId(7L)).thenReturn(fixture.storage);
    String refreshed = "https://registry.npmjs.org/custom/demo-1.0.0.tgz?token=fresh";
    Map<String, Object> root = Map.of("versions", Map.of("1.0.0", Map.of("dist", Map.of("tarball", refreshed))));
    when(fixture.writer.writePackageRoot(eq(runtime), eq(fixture.storage), eq(7L), eq(PACKAGE),
        any(), eq("proxy"), isNull(), any())).thenAnswer(invocation -> {
          when(fixture.hosted.packageRoot(runtime, PACKAGE)).thenReturn(Optional.of(root));
          return stored("demo", "package-root", "application/json");
        });
    doAnswer(invocation -> {
      HttpRemoteFetcher.Request request = invocation.getArgument(0);
      HttpRemoteFetcher.ResultHandler<?> handler = invocation.getArgument(2);
      if (request.url().endsWith("/demo")) {
        return handler.handle(new HttpRemoteFetcher.Result(200, Map.of(),
            new ByteArrayInputStream(new ObjectMapper().writeValueAsBytes(root))));
      }
      assertEquals(refreshed, request.url());
      return handler.handle(new HttpRemoteFetcher.Result(404, Map.of(), InputStream.nullInputStream()));
    }).when(fixture.fetcher).fetchWithBodyRetry(any(), anyString(), any());
    assertThrows(NpmExceptions.NpmNotFoundException.class,
        () -> fixture.service.getTarball(runtime, PACKAGE, TARBALL, false));
    verify(fixture.fetcher, org.mockito.Mockito.times(2)).fetchWithBodyRetry(any(), anyString(), any());
  }

  @Test
  void staleMetadataFailureFallsBackInsteadOfReusingAnExpiredSignedUrl() throws Exception {
    for (int status : List.of(404, 410, 503, 0, -1, 304)) {
      Fixture fixture = fixture();
      var runtime = runtime(1, 7L);
      when(fixture.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.of(
          snapshot("demo", Instant.EPOCH, "package-root", Map.of())));
      String expired = "https://registry.npmjs.org/download/" + TARBALL + "?token=expired";
      when(fixture.hosted.packageRoot(runtime, PACKAGE)).thenReturn(Optional.of(Map.of("versions", Map.of(
          "1.0.0", Map.of("dist", Map.of("tarball", expired))))));
      when(fixture.registry.forBlobStoreId(7L)).thenReturn(fixture.storage);
      when(fixture.writer.writeTarball(eq(runtime), any(), eq(7L), eq(PACKAGE), anyString(), eq(TARBALL),
          any(), any(), eq("proxy"), isNull(), any(), eq(false), any()))
          .thenReturn(stored(TARBALL_PATH, "tarball", "application/octet-stream"));
      if (status == -1) when(fixture.proxyStateDao.isBlocked(eq(10L), any())).thenReturn(false, true);
      doAnswer(invocation -> {
        HttpRemoteFetcher.Request request = invocation.getArgument(0);
        HttpRemoteFetcher.ResultHandler<?> handler = invocation.getArgument(2);
        if (request.url().endsWith("/demo")) {
          if (status == 0) throw new java.io.IOException("metadata unavailable");
          return handler.handle(new HttpRemoteFetcher.Result(status, Map.of(), InputStream.nullInputStream()));
        }
        assertEquals(status == 304 ? expired : "https://registry.npmjs.org/" + TARBALL_PATH, request.url());
        return handler.handle(new HttpRemoteFetcher.Result(200, Map.of(),
            new ByteArrayInputStream("tarball".getBytes(StandardCharsets.UTF_8))));
      }).when(fixture.fetcher).fetchWithBodyRetry(any(), anyString(), any());
      assertEquals(200, fixture.service.getTarball(runtime, PACKAGE, TARBALL, true).status());
      verify(fixture.fetcher, org.mockito.Mockito.times(status == -1 ? 1 : 2)).fetchWithBodyRetry(any(), anyString(), any());
    }
  }

  @Test
  void releaseAgePolicyDoesNotTreatStaleMetadataFallbackAsUrlRevalidation() throws Exception {
    Instant now = Instant.parse("2026-07-19T12:00:00Z");
    for (int status : List.of(503, 304)) {
      Fixture fixture = fixtureWithoutReleaseIndex(Clock.fixed(now, ZoneOffset.UTC));
      var runtime = runtime(1, 7L, 60);
      var metadata = snapshot("demo", now.minusSeconds(7200), "package-root", Map.of("npmFullMetadata", "true"));
      when(fixture.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.of(metadata));
      String expired = "https://registry.npmjs.org/download/" + TARBALL + "?token=expired";
      when(fixture.hosted.packageRoot(metadata)).thenReturn(Optional.of(Map.of(
          "time", Map.of("1.0.0", "2026-07-18T12:00:00Z"),
          "versions", Map.of("1.0.0", Map.of("dist", Map.of("tarball", expired))))));
      when(fixture.registry.forBlobStoreId(7L)).thenReturn(fixture.storage);
      when(fixture.writer.writeTarball(eq(runtime), any(), eq(7L), eq(PACKAGE), anyString(), eq(TARBALL),
          any(), any(), eq("proxy"), isNull(), any(), eq(false), any()))
          .thenReturn(stored(TARBALL_PATH, "tarball", "application/octet-stream"));
      doAnswer(invocation -> {
        HttpRemoteFetcher.Request request = invocation.getArgument(0);
        HttpRemoteFetcher.ResultHandler<?> handler = invocation.getArgument(2);
        if (request.url().endsWith("/demo")) {
          return handler.handle(new HttpRemoteFetcher.Result(status, Map.of(), InputStream.nullInputStream()));
        }
        assertEquals(status == 304 ? expired : "https://registry.npmjs.org/" + TARBALL_PATH, request.url());
        return handler.handle(new HttpRemoteFetcher.Result(200, Map.of(),
            new ByteArrayInputStream("tarball".getBytes(StandardCharsets.UTF_8))));
      }).when(fixture.fetcher).fetchWithBodyRetry(any(), anyString(), any());
      assertEquals(200, fixture.service.getTarball(runtime, PACKAGE, TARBALL, true).status());
      verify(fixture.fetcher, org.mockito.Mockito.times(3)).fetchWithBodyRetry(any(), anyString(), any());
    }
  }

  @Test
  void coldStandardTarballFallsBackWhenMetadataIsTemporarilyUnavailable() throws Exception {
    for (boolean ioFailure : List.of(false, true)) {
      Fixture fixture = fixture();
      var runtime = runtime(1, 7L);
      when(fixture.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.empty());
      when(fixture.registry.forBlobStoreId(7L)).thenReturn(fixture.storage);
      when(fixture.writer.writeTarball(eq(runtime), any(), eq(7L), eq(PACKAGE), anyString(), eq(TARBALL),
          any(), any(), eq("proxy"), isNull(), any(), eq(false), any()))
          .thenReturn(stored(TARBALL_PATH, "tarball", "application/octet-stream"));
      doAnswer(invocation -> {
        HttpRemoteFetcher.Request request = invocation.getArgument(0);
        HttpRemoteFetcher.ResultHandler<?> handler = invocation.getArgument(2);
        if (request.url().endsWith("/demo")) {
          if (ioFailure) throw new java.io.IOException("metadata temporarily unavailable");
          return handler.handle(new HttpRemoteFetcher.Result(503, Map.of(), InputStream.nullInputStream()));
        }
        assertEquals("https://registry.npmjs.org/" + TARBALL_PATH, request.url());
        return handler.handle(new HttpRemoteFetcher.Result(200, Map.of("Content-Type", "application/octet-stream"),
            new ByteArrayInputStream("tarball".getBytes(StandardCharsets.UTF_8))));
      }).when(fixture.fetcher).fetchWithBodyRetry(any(), anyString(), any());
      assertEquals(200, fixture.service.getTarball(runtime, PACKAGE, TARBALL, true).status());
      verify(fixture.fetcher, org.mockito.Mockito.times(2)).fetchWithBodyRetry(any(), anyString(), any());
    }
  }

  @Test
  void metadataFailureFallbackPreservesIncomingScopedPathEncoding() throws Exception {
    for (int status : List.of(404, 503, 0)) {
      for (boolean headOnly : List.of(false, true)) {
        Fixture fixture = fixture();
        var runtime = runtime(1, 7L);
        String rawPath = "@abc%2Fdemo/-/@abc%2Fdemo-1.0.0.tgz";
        var path = new com.github.klboke.kkrepo.protocol.npm.NpmPathParser().parse(rawPath);
        when(fixture.cache.find(eq(10L), anyString(), any())).thenReturn(Optional.empty());
        when(fixture.registry.forBlobStoreId(7L)).thenReturn(fixture.storage);
        when(fixture.writer.writeTarball(eq(runtime), any(), eq(7L), eq(path.packageId()),
            anyString(), eq(path.readTarballName()), any(), any(), eq("proxy"), isNull(), any(), eq(!headOnly), any()))
            .thenReturn(stored(path.assetPath(), "tarball", "application/octet-stream"));
        doAnswer(invocation -> {
          HttpRemoteFetcher.Request request = invocation.getArgument(0);
          HttpRemoteFetcher.ResultHandler<?> handler = invocation.getArgument(2);
          if (request.url().endsWith("/@abc%2Fdemo")) {
            if (status == 0) throw new java.io.IOException("metadata unavailable");
            return handler.handle(new HttpRemoteFetcher.Result(status, Map.of(), InputStream.nullInputStream()));
          }
          assertEquals("https://registry.npmjs.org/" + rawPath, request.url());
          return handler.handle(new HttpRemoteFetcher.Result(200, Map.of(),
              new ByteArrayInputStream("tarball".getBytes(StandardCharsets.UTF_8))));
        }).when(fixture.fetcher).fetchWithBodyRetry(any(), anyString(), any());
        assertEquals(200, fixture.service.get(runtime, path, "http://local/repository/npm", headOnly).status());
        verify(fixture.fetcher, org.mockito.Mockito.times(2)).fetchWithBodyRetry(any(), anyString(), any());
      }
    }
  }

  @Test
  void tarballValidatorsAreBoundToTheExactPersistedSourceUrl() throws Exception {
    String original = "https://registry.npmjs.org/download/" + TARBALL + "?token=old";
    for (String selected : List.of(original, original.replace("old", "new"), original.replace("download/", "other/"))) {
      Fixture fixture = fixture();
      var runtime = runtime(1, 7L);
      when(fixture.hosted.packageRoot(runtime, PACKAGE)).thenReturn(Optional.of(Map.of("versions", Map.of(
          "1.0.0", Map.of("dist", Map.of("tarball", selected))))));
      when(fixture.cache.find(eq(10L), eq(TARBALL_PATH), any())).thenReturn(Optional.of(snapshot(
          TARBALL_PATH, Instant.EPOCH, "tarball", Map.of("remoteEtag", "old-etag",
              "remoteLastModified", Instant.EPOCH.toString(), "npmTarballSourceUrlHash", sourceHash(original)))));
      RepositoryResponse cached = RepositoryResponse.noBody(200);
      when(fixture.hosted.getTarball(runtime, PACKAGE, TARBALL, true)).thenReturn(cached);
      doAnswer(invocation -> {
        HttpRemoteFetcher.Request request = invocation.getArgument(0);
        assertEquals(selected, request.url());
        assertEquals(selected.equals(original) ? "old-etag" : null, request.etag());
        assertEquals(selected.equals(original) ? Instant.EPOCH : null, request.lastModified());
        HttpRemoteFetcher.ResultHandler<?> handler = invocation.getArgument(2);
        return handler.handle(new HttpRemoteFetcher.Result(304, Map.of(), InputStream.nullInputStream()));
      }).when(fixture.fetcher).fetchWithBodyRetry(any(), anyString(), any());
      if (selected.equals(original)) {
        assertSame(cached, fixture.service.getTarball(runtime, PACKAGE, TARBALL, true));
      } else {
        assertThrows(NpmExceptions.BadUpstreamException.class,
            () -> fixture.service.getTarball(runtime, PACKAGE, TARBALL, true));
        verify(fixture.hosted, never()).getTarball(runtime, PACKAGE, TARBALL, true);
      }
    }
  }

  private static String sourceHash(String url) {
    return java.util.HexFormat.of().formatHex(
        com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes.sha256(url));
  }

  @Test
  void resolvesRelativeTarballAndIgnoresUnrelatedOrIncompleteVersionMetadata() throws Exception {
    var runtime = org.mockito.Mockito.spy(runtime(60, 7L));
    when(runtime.proxyRemoteUrl()).thenReturn("https://registry.npmjs.org/artgalaxy/repo");
    for (boolean matching : List.of(false, true)) {
      Fixture fixture = fixture();
      Map<String, Object> versions = new LinkedHashMap<>();
      versions.put("invalid", "not-an-object");
      versions.put("missing-dist", Map.of("name", "demo"));
      versions.put("missing-url", Map.of("dist", Map.of("shasum", "abc")));
      versions.put("another", Map.of("dist", Map.of("tarball", "other-2.0.0.tgz")));
      if (matching) versions.put("1.0.0", Map.of("dist", Map.of("tarball", "downloads/demo-1.0.0.tgz?download=1")));
      when(fixture.hosted.packageRoot(runtime, PACKAGE)).thenReturn(Optional.of(Map.of("versions", versions)));
      respond(fixture.fetcher, new HttpRemoteFetcher.Result(404, Map.of(), InputStream.nullInputStream()));
      assertThrows(NpmExceptions.NpmNotFoundException.class,
          () -> fixture.service.getTarball(runtime, PACKAGE, TARBALL, false));
      var request = ArgumentCaptor.forClass(HttpRemoteFetcher.Request.class);
      verify(fixture.fetcher).fetchWithBodyRetry(request.capture(), eq(TARBALL_PATH), any());
      assertEquals("https://registry.npmjs.org/artgalaxy/repo/" +
          (matching ? "downloads/demo-1.0.0.tgz?download=1" : TARBALL_PATH), request.getValue().url());
    }
  }

  @Test
  void declaredTarballUsesExistingCredentialAndUpgradePolicy() throws Exception {
    for (String remote : List.of("https://registry.npmjs.org/", "http://registry.npmjs.org/")) {
      var runtime = org.mockito.Mockito.spy(runtime(60, 7L));
      when(runtime.proxyRemoteUrl()).thenReturn(remote);
      when(runtime.proxyRemoteUsername()).thenReturn("robot");
      when(runtime.proxyRemotePassword()).thenReturn("secret");
      Fixture fixture = fixture();
      when(fixture.hosted.packageRoot(runtime, PACKAGE)).thenReturn(Optional.of(Map.of("versions", Map.of(
          "1.0.0", Map.of("dist", Map.of("tarball", "https://registry.npmjs.org/artgalaxy/demo-1.0.0.tgz"))))));
      respond(fixture.fetcher, new HttpRemoteFetcher.Result(404, Map.of(), InputStream.nullInputStream()));
      assertThrows(NpmExceptions.NpmNotFoundException.class,
          () -> fixture.service.getTarball(runtime, PACKAGE, TARBALL, true));
      var request = ArgumentCaptor.forClass(HttpRemoteFetcher.Request.class);
      verify(fixture.fetcher).fetchWithBodyRetry(request.capture(), eq(TARBALL_PATH), any());
      assertEquals("Basic cm9ib3Q6c2VjcmV0", request.getValue().authorizationHeader());
    }
    var runtime = org.mockito.Mockito.spy(runtime(60, 7L));
    when(runtime.allowsRedirectHost("cdn.example.org")).thenReturn(true);
    when(runtime.proxyRemoteBearerToken()).thenReturn("secret-token");
    Fixture fixture = fixture();
    when(fixture.hosted.packageRoot(runtime, PACKAGE)).thenReturn(Optional.of(Map.of("versions", Map.of(
        "1.0.0", Map.of("dist", Map.of("tarball", "https://cdn.example.org/demo-1.0.0.tgz"))))));
    respond(fixture.fetcher, new HttpRemoteFetcher.Result(404, Map.of(), InputStream.nullInputStream()));
    assertThrows(NpmExceptions.NpmNotFoundException.class,
        () -> fixture.service.getTarball(runtime, PACKAGE, TARBALL, false));
    var request = ArgumentCaptor.forClass(HttpRemoteFetcher.Request.class);
    verify(fixture.fetcher).fetchWithBodyRetry(request.capture(), eq(TARBALL_PATH), any());
    assertNull(request.getValue().authorizationHeader());
    assertEquals("cdn.example.org", request.getValue().trustedHost());
  }

  @Test
  void tarballDoesNotAliasUnadvertisedDirectoriesToADeclaredDownload() throws Exception {
    Fixture fixture = fixture();
    var runtime = runtime(60, 7L);
    when(fixture.hosted.packageRoot(runtime, PACKAGE)).thenReturn(Optional.of(Map.of("versions", Map.of(
        "1.0.0", Map.of("dist", Map.of("tarball", "https://registry.npmjs.org/demo/-/signed/demo.tgz"))))));
    assertThrows(NpmExceptions.NpmNotFoundException.class,
        () -> fixture.service.getTarball(runtime, PACKAGE, "attacker/demo.tgz", false));
    verify(fixture.fetcher, never()).fetchWithBodyRetry(any(), anyString(), any());
    org.mockito.Mockito.verifyNoInteractions(fixture.writer);
  }

  @Test
  void tarballRejectsUntrustedOrAmbiguousPackumentDestinationsBeforeFetching() throws Exception {
    var runtime = runtime(60, 7L);
    for (String url : List.of("https://other.example/demo-1.0.0.tgz", "http://registry.npmjs.org/demo-1.0.0.tgz",
        "https://registry.npmjs.org:8443/demo-1.0.0.tgz", "file:///demo-1.0.0.tgz",
        "https://user:secret@registry.npmjs.org/demo-1.0.0.tgz")) {
      Fixture fixture = fixture();
      when(fixture.hosted.packageRoot(runtime, PACKAGE)).thenReturn(Optional.of(Map.of("versions", Map.of(
          "1.0.0", Map.of("dist", Map.of("tarball", url))))));
      assertThrows(NpmExceptions.BadUpstreamException.class,
          () -> fixture.service.getTarball(runtime, PACKAGE, TARBALL, false));
      verify(fixture.fetcher, never()).fetchWithBodyRetry(any(), anyString(), any());
    }
    Fixture ambiguous = fixture();
    when(ambiguous.hosted.packageRoot(runtime, PACKAGE)).thenReturn(Optional.of(Map.of("versions", Map.of(
        "1.0.0", Map.of("dist", Map.of("tarball", "https://registry.npmjs.org/a/demo-1.0.0.tgz")),
        "2.0.0", Map.of("dist", Map.of("tarball", "https://registry.npmjs.org/b/demo-1.0.0.tgz"))))));
    assertThrows(NpmExceptions.BadUpstreamException.class,
        () -> ambiguous.service.getTarball(runtime, PACKAGE, TARBALL, false));
    verify(ambiguous.fetcher, never()).fetchWithBodyRetry(any(), anyString(), any());
  }

  @Test
  void refusedSearchPreservesTheErrorWithoutChangingRepositoryHealth() throws Exception {
    var fixture = fixture();
    respond(fixture.fetcher, new HttpRemoteFetcher.Result(403, Map.of(), InputStream.nullInputStream()));
    assertThrows(NpmExceptions.BadUpstreamException.class,
        () -> fixture.service.search(runtime(60, 7L), "demo", 10));
    verify(fixture.proxyStateDao, never()).recordSuccess(anyLong(), any());
    verify(fixture.proxyStateDao, never()).recordFailure(anyLong(), anyLong(), any(), any());
  }

  @Test
  void searchReturnsEmptyResultOnRemoteFailureOrIoAndValidatesRuntime() throws Exception {
    RepositoryRuntime runtime = runtime(60, 7L);
    Fixture failed = fixture();
    respond(failed.fetcher, new HttpRemoteFetcher.Result(
        503, Map.of(), new ByteArrayInputStream(new byte[0])));

    assertThrows(NpmExceptions.BadUpstreamException.class,
        () -> failed.service.search(runtime, null, 0));
    verify(failed.proxyStateDao).recordFailure(eq(10L), eq(30L), anyString(), any());

    Fixture io = fixture();
    failWithIo(io.fetcher, "search unavailable");
    assertThrows(NpmExceptions.BadUpstreamException.class,
        () -> io.service.search(runtime, "demo", 10));
    verify(io.proxyStateDao).recordFailure(eq(10L), eq(30L), anyString(), any());

    assertThrows(IllegalStateException.class,
        () -> io.service.search(hostedRuntime(), "demo", 10));
  }

  @Test
  void nonPolicyRequestsHonorNegativeCacheAndBlockedUpstreamFallbacks() throws Exception {
    RepositoryRuntime runtime = runtime(60, 7L);

    Fixture negative = fixture();
    when(negative.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.empty());
    when(negative.negativeCache.isNotFoundCached(runtime, "demo")).thenReturn(true);
    assertThrows(NpmExceptions.NpmNotFoundException.class,
        () -> negative.service.getPackage(runtime, PACKAGE, "base", false));

    Fixture blockedMiss = fixture();
    when(blockedMiss.cache.find(eq(10L), anyString(), any())).thenReturn(Optional.empty());
    when(blockedMiss.proxyStateDao.isBlocked(eq(10L), any())).thenReturn(true);
    assertThrows(NpmExceptions.BadUpstreamException.class,
        () -> blockedMiss.service.getPackage(runtime, PACKAGE, "base", false));
    assertThrows(NpmExceptions.BadUpstreamException.class,
        () -> blockedMiss.service.getTarball(runtime, PACKAGE, TARBALL, false));

    Fixture blockedCached = fixture();
    CachedAssetMetadata stalePackage = snapshot("demo", Instant.EPOCH, "package-root", Map.of());
    CachedAssetMetadata staleTarball = snapshot(TARBALL_PATH, Instant.EPOCH, "tarball", Map.of());
    when(blockedCached.cache.find(eq(10L), anyString(), any())).thenAnswer(invocation ->
        Optional.of(TARBALL_PATH.equals(invocation.getArgument(1)) ? staleTarball : stalePackage));
    when(blockedCached.proxyStateDao.isBlocked(eq(10L), any())).thenReturn(true);
    RepositoryResponse packageResponse = RepositoryResponse.noBody(200);
    RepositoryResponse tarballResponse = RepositoryResponse.noBody(200);
    when(blockedCached.hosted.getPackage(
        runtime, PACKAGE, "base", false, NpmPackumentVariant.FULL)).thenReturn(packageResponse);
    when(blockedCached.hosted.getTarball(runtime, PACKAGE, TARBALL, false))
        .thenReturn(tarballResponse);

    assertSame(packageResponse,
        blockedCached.service.getPackage(runtime, PACKAGE, "base", false));
    assertSame(tarballResponse,
        blockedCached.service.getTarball(runtime, PACKAGE, TARBALL, false));
  }

  @Test
  void policyHeadResponsesAndTransitionLookupUseCachedFullMetadata() throws Exception {
    Instant now = Instant.parse("2026-07-19T12:00:00Z");
    Fixture fixture = fixture(Clock.fixed(now, ZoneOffset.UTC));
    RepositoryRuntime policyRuntime = runtime(60, 7L, 60);
    CachedAssetMetadata snapshot = snapshot(
        "demo", now, "package-root", Map.of("npmFullMetadata", "true"));
    when(fixture.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.of(snapshot));
    when(fixture.hosted.packageRoot(snapshot)).thenReturn(Optional.of(packument(
        "1.0.0", "2026-07-19T11:30:00Z")));

    RepositoryResponse packageHead = fixture.service.getPackage(
        policyRuntime, PACKAGE, "base", true);
    RepositoryResponse tagsHead = fixture.service.getDistTags(policyRuntime, PACKAGE, true);

    assertEquals(200, packageHead.status());
    assertEquals(null, packageHead.body());
    assertEquals(200, tagsHead.status());
    assertEquals(
        Instant.parse("2026-07-19T12:30:00Z"),
        fixture.service.nextPolicyTransition(policyRuntime, PACKAGE, now).orElseThrow());
    assertTrue(fixture.service.nextPolicyTransition(runtime(60, 7L), PACKAGE, now).isEmpty());
  }

  @Test
  void policyResolutionHonorsNegativeCacheAndBothBlockedCacheStates() throws Exception {
    Instant now = Instant.parse("2026-07-19T12:00:00Z");
    RepositoryRuntime runtime = runtime(60, 7L, 60);

    Fixture negative = fixture(Clock.fixed(now, ZoneOffset.UTC));
    when(negative.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.empty());
    when(negative.negativeCache.isNotFoundCached(runtime, "demo")).thenReturn(true);
    assertThrows(NpmExceptions.NpmNotFoundException.class,
        () -> negative.service.getPackage(runtime, PACKAGE, "base", false));

    Fixture blockedMiss = fixture(Clock.fixed(now, ZoneOffset.UTC));
    when(blockedMiss.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.empty());
    when(blockedMiss.proxyStateDao.isBlocked(10L, now)).thenReturn(true);
    assertThrows(NpmExceptions.BadUpstreamException.class,
        () -> blockedMiss.service.getPackage(runtime, PACKAGE, "base", false));

    Fixture blockedStale = fixture(Clock.fixed(now, ZoneOffset.UTC));
    CachedAssetMetadata stale = snapshot(
        "demo", Instant.EPOCH, "package-root", Map.of("npmFullMetadata", "true"));
    when(blockedStale.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.of(stale));
    when(blockedStale.proxyStateDao.isBlocked(10L, now)).thenReturn(true);
    when(blockedStale.hosted.packageRoot(stale)).thenReturn(Optional.of(packument(
        "1.0.0", "2026-07-19T10:00:00Z")));
    assertEquals(200, blockedStale.service.getPackage(runtime, PACKAGE, "base", false).status());

    Fixture blockedLoaded = fixture(Clock.fixed(now, ZoneOffset.UTC));
    CachedAssetMetadata fresh = snapshot("demo", now, "package-root", Map.of());
    Map<String, Object> incomplete = packument("1.0.0", "2026-07-19T10:00:00Z");
    incomplete.remove("time");
    when(blockedLoaded.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.of(fresh));
    when(blockedLoaded.hosted.packageRoot(fresh)).thenReturn(Optional.of(incomplete));
    when(blockedLoaded.proxyStateDao.isBlocked(10L, now)).thenReturn(true);
    assertEquals(200, blockedLoaded.service.getPackage(runtime, PACKAGE, "base", false).status());
  }

  @Test
  void policyRemoteNotModifiedAndErrorStatusesUseSafeFallbacks() throws Exception {
    Instant now = Instant.parse("2026-07-19T12:00:00Z");
    RepositoryRuntime runtime = runtime(1, 7L, 60);
    CachedAssetMetadata stale = snapshot(
        "demo", Instant.EPOCH, "package-root", Map.of("npmFullMetadata", "true"));

    Fixture notModified = fixture(Clock.fixed(now, ZoneOffset.UTC));
    when(notModified.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.of(stale));
    when(notModified.hosted.packageRoot(stale)).thenReturn(Optional.of(packument(
        "1.0.0", "2026-07-19T10:00:00Z")));
    respond(notModified.fetcher, new HttpRemoteFetcher.Result(
        304, Map.of(), new ByteArrayInputStream(new byte[0])));
    assertEquals(200, notModified.service.getPackage(runtime, PACKAGE, "base", false).status());
    verify(notModified.assetDao).touchAssetLastUpdated(1L, now);

    Fixture removedCached = fixture(Clock.fixed(now, ZoneOffset.UTC));
    when(removedCached.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.of(stale));
    when(removedCached.hosted.packageRoot(stale)).thenReturn(Optional.of(packument(
        "1.0.0", "2026-07-19T10:00:00Z")));
    respond(removedCached.fetcher, new HttpRemoteFetcher.Result(
        404, Map.of(), new ByteArrayInputStream(new byte[0])));
    assertEquals(200, removedCached.service.getPackage(runtime, PACKAGE, "base", false).status());

    Fixture gone = fixture(Clock.fixed(now, ZoneOffset.UTC));
    when(gone.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.empty());
    respond(gone.fetcher, new HttpRemoteFetcher.Result(
        410, Map.of(), new ByteArrayInputStream(new byte[0])));
    assertThrows(NpmExceptions.NpmNotFoundException.class,
        () -> gone.service.getPackage(runtime, PACKAGE, "base", false));

    Fixture unavailable = fixture(Clock.fixed(now, ZoneOffset.UTC));
    when(unavailable.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.empty());
    respond(unavailable.fetcher, new HttpRemoteFetcher.Result(
        503, Map.of(), new ByteArrayInputStream(new byte[0])));
    assertThrows(NpmExceptions.BadUpstreamException.class,
        () -> unavailable.service.getPackage(runtime, PACKAGE, "base", false));
  }

  @Test
  void policyRemoteIoFallsBackOnlyWhenCachedMetadataExists() throws Exception {
    Instant now = Instant.parse("2026-07-19T12:00:00Z");
    RepositoryRuntime runtime = runtime(1, 7L, 60);
    CachedAssetMetadata stale = snapshot(
        "demo", Instant.EPOCH, "package-root", Map.of("npmFullMetadata", "true"));

    Fixture cached = fixture(Clock.fixed(now, ZoneOffset.UTC));
    when(cached.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.of(stale));
    when(cached.hosted.packageRoot(stale)).thenReturn(Optional.of(packument(
        "1.0.0", "2026-07-19T10:00:00Z")));
    failWithIo(cached.fetcher, "metadata unavailable");
    assertEquals(200, cached.service.getPackage(runtime, PACKAGE, "base", false).status());

    Fixture miss = fixture(Clock.fixed(now, ZoneOffset.UTC));
    when(miss.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.empty());
    failWithIo(miss.fetcher, "metadata unavailable");
    assertThrows(NpmExceptions.BadUpstreamException.class,
        () -> miss.service.getPackage(runtime, PACKAGE, "base", false));
  }

  @Test
  void indexedTarballPolicyRejectsUnknownRowsAndFallsBackWhenIncomplete() {
    Instant now = Instant.parse("2026-07-19T12:00:00Z");
    RepositoryRuntime runtime = runtime(60, 7L, 60);

    Fixture emptyRows = fixture(Clock.fixed(now, ZoneOffset.UTC));
    CachedAssetMetadata verified = snapshot(
        "demo", now, "package-root", Map.of("npmFullMetadata", "true"));
    when(emptyRows.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.of(verified));
    when(emptyRows.releaseIndexDao.findTarballPolicy(1L, 2L, TARBALL, null, null))
        .thenReturn(Optional.of(new NpmReleaseIndexDao.TarballPolicy(
            new NpmReleaseIndexDao.Status(1L, 2L, true, 0, now), false, List.of())));
    assertThrows(NpmExceptions.ReleaseAgeDenied.class,
        () -> emptyRows.service.getTarball(runtime, PACKAGE, TARBALL, false));

    Fixture incomplete = fixture(Clock.fixed(now, ZoneOffset.UTC));
    CachedAssetMetadata unverified = snapshot("demo", now, "package-root", Map.of());
    when(incomplete.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.of(unverified));
    when(incomplete.releaseIndexDao.findTarballPolicy(1L, 2L, TARBALL, null, null))
        .thenReturn(Optional.of(new NpmReleaseIndexDao.TarballPolicy(
            new NpmReleaseIndexDao.Status(1L, 2L, false, 0, now), false, List.of())));
    when(incomplete.hosted.packageRoot(unverified)).thenReturn(Optional.of(new LinkedHashMap<>(Map.of(
        "name", "demo", "versions", new LinkedHashMap<>()))));
    when(incomplete.proxyStateDao.isBlocked(10L, now)).thenReturn(true);
    assertThrows(NpmExceptions.ReleaseAgeDenied.class,
        () -> incomplete.service.getTarball(runtime, PACKAGE, TARBALL, false));
  }

  @Test
  void cachedNewScopedTarballCannotBorrowAnOldUnscopedVersionsReleaseAge() throws Exception {
    Instant now = Instant.parse("2026-07-19T12:00:00Z");
    Fixture fixture = fixtureWithoutReleaseIndex(Clock.fixed(now, ZoneOffset.UTC));
    var pkg = NpmPackageId.parse("@abc/demo");
    var runtime = runtime(60, 7L, 60);
    var metadata = snapshot(pkg.id(), now, "package-root", Map.of("npmFullMetadata", "true"));
    var tarball = snapshot(pkg.tarballPath("@abc/pkg.tgz"), now, "tarball", Map.of());
    when(fixture.cache.find(eq(10L), anyString(), any())).thenAnswer(invocation ->
        Optional.of(pkg.id().equals(invocation.getArgument(1)) ? metadata : tarball));
    Map<String, Object> root = Map.of("versions", Map.of(
        "1.0.0", Map.of("dist", Map.of("tarball", "https://registry.npmjs.org/pkg.tgz")),
        "2.0.0", Map.of("dist", Map.of("tarball", "https://registry.npmjs.org/@abc%2Fpkg.tgz"))),
        "time", Map.of("1.0.0", now.minusSeconds(7200).toString(), "2.0.0", now.minusSeconds(10).toString()));
    when(fixture.hosted.packageRoot(metadata)).thenReturn(Optional.of(root));
    assertThrows(NpmExceptions.ReleaseAgeDenied.class,
        () -> fixture.service.getTarball(runtime, pkg, "@abc/pkg.tgz", false));
    RepositoryResponse old = RepositoryResponse.noBody(200);
    when(fixture.hosted.getTarball(runtime, pkg, "pkg.tgz", false)).thenReturn(old);
    assertSame(old, fixture.service.getTarball(runtime, pkg, "pkg.tgz", false));
    verify(fixture.hosted, never()).getTarball(runtime, pkg, "@abc/pkg.tgz", false);
  }

  @Test
  void scopedLockfileUsesCanonicalPolicyLookupAndRebuildsLegacyIndex() throws Exception {
    Instant now = Instant.parse("2026-07-19T12:00:00Z");
    var pkg = NpmPackageId.parse("@abc/abc-ui");
    String name = "@abc/abc-ui-1.0.0.tgz";
    String canonical = "@abc/abc-ui-1.0.0.tgz";
    var runtime = runtime(60, 7L, 60);
    for (boolean legacy : List.of(false, true)) {
      Fixture fixture = fixture(Clock.fixed(now, ZoneOffset.UTC));
      var metadata = snapshot(pkg.id(), now, "package-root", Map.of("npmFullMetadata", "true"));
      var tarball = snapshot(pkg.tarballPath(name), now, "tarball", Map.of());
      when(fixture.cache.find(eq(10L), anyString(), any())).thenAnswer(invocation ->
          Optional.of(pkg.id().equals(invocation.getArgument(1)) ? metadata : tarball));
      var status = new NpmReleaseIndexDao.Status(1L, 2L, true, 1, now);
      var release = new NpmReleaseIndexDao.Release(0, "1.0.0", now.minusSeconds(7200), null, canonical);
      var policy = new NpmReleaseIndexDao.TarballPolicy(status, false, List.of(release));
      when(fixture.releaseIndexDao.findTarballPolicy(1L, 2L, canonical, null, null))
          .thenReturn(legacy ? Optional.empty() : Optional.of(policy), Optional.of(policy));
      when(fixture.hosted.packageRoot(metadata)).thenReturn(Optional.of(Map.of(
          "versions", Map.of("1.0.0", Map.of("dist", Map.of("tarball", "https://registry.npmjs.org/@abc%2Fabc-ui-1.0.0.tgz"))),
          "time", Map.of("1.0.0", now.minusSeconds(7200).toString()))));
      when(fixture.releaseIndexDao.findSnapshot(1L, 2L))
          .thenReturn(Optional.of(new NpmReleaseIndexDao.Snapshot(status, List.of(release))));
      RepositoryResponse expected = RepositoryResponse.noBody(200);
      when(fixture.hosted.getTarball(runtime, pkg, name, false)).thenReturn(expected);
      assertSame(expected, fixture.service.getTarball(runtime, pkg, name, false));
      verify(fixture.releaseIndexDao, org.mockito.Mockito.times(legacy ? 2 : 1))
          .findTarballPolicy(1L, 2L, canonical, null, null);
      verify(fixture.hosted, org.mockito.Mockito.times(legacy ? 1 : 0)).packageRoot(any(CachedAssetMetadata.class));
      verify(fixture.fetcher, never()).fetchWithBodyRetry(any(), anyString(), any());
    }
  }

  @Test
  void unscopedLegacyLockfileResolvesUniqueNestedReleaseIndexIdentity() throws Exception {
    Instant now = Instant.parse("2026-07-19T12:00:00Z");
    Fixture fixture = fixture(Clock.fixed(now, ZoneOffset.UTC));
    var runtime = runtime(60, 7L, 60);
    var metadata = snapshot(PACKAGE.id(), now, "package-root", Map.of("npmFullMetadata", "true"));
    var tarball = snapshot(TARBALL_PATH, now, "tarball", Map.of());
    when(fixture.cache.find(eq(10L), anyString(), any())).thenAnswer(invocation ->
        Optional.of(PACKAGE.id().equals(invocation.getArgument(1)) ? metadata : tarball));
    var status = new NpmReleaseIndexDao.Status(1L, 2L, true, 1, now);
    when(fixture.releaseIndexDao.findTarballPolicy(1L, 2L, TARBALL, null, null))
        .thenReturn(Optional.of(new NpmReleaseIndexDao.TarballPolicy(status, false, List.of())));
    when(fixture.releaseIndexDao.findSnapshot(1L, 2L)).thenReturn(Optional.of(new NpmReleaseIndexDao.Snapshot(
        status, List.of(new NpmReleaseIndexDao.Release(0, "1.0.0", now.minusSeconds(7200), null, "signed/" + TARBALL)))));
    RepositoryResponse expected = RepositoryResponse.noBody(200);
    when(fixture.hosted.getTarball(runtime, PACKAGE, TARBALL, false)).thenReturn(expected);
    assertSame(expected, fixture.service.getTarball(runtime, PACKAGE, TARBALL, false));
    verify(fixture.fetcher, never()).fetchWithBodyRetry(any(), anyString(), any());
  }

  @Test
  void indexedSnapshotAvoidsRebuildingAnalysisButStillWritesPackumentBody() throws Exception {
    Instant now = Instant.parse("2026-07-19T12:00:00Z");
    Fixture fixture = fixture(Clock.fixed(now, ZoneOffset.UTC));
    RepositoryRuntime runtime = runtime(60, 7L, 60);
    CachedAssetMetadata metadata = snapshot(
        "demo", now, "package-root", Map.of("npmFullMetadata", "true"));
    when(fixture.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.of(metadata));
    when(fixture.releaseIndexDao.findSnapshot(1L, 2L)).thenReturn(Optional.of(
        new NpmReleaseIndexDao.Snapshot(
            new NpmReleaseIndexDao.Status(1L, 2L, true, 1, now),
            List.of(new NpmReleaseIndexDao.Release(
                0, "1.0.0", Instant.parse("2026-07-19T10:00:00Z"), null, TARBALL)))));
    when(fixture.hosted.packageRoot(metadata)).thenReturn(Optional.of(packument(
        "1.0.0", "2026-07-19T10:00:00Z")));

    assertEquals(200, fixture.service.getPackage(runtime, PACKAGE, "base", false).status());
    verify(fixture.releaseIndexDao, never()).replaceIfCurrent(
        eq(1L), eq(2L), any(Boolean.class), any(), any());
  }

  @Test
  void indexedTarballDenialReportsEarliestKnownAvailabilityOrUnknownTime() {
    Instant now = Instant.parse("2026-07-19T12:00:00Z");
    RepositoryRuntime runtime = runtime(60, 7L, 60);
    CachedAssetMetadata metadata = snapshot(
        "demo", now, "package-root", Map.of("npmFullMetadata", "true"));

    Fixture ordered = fixture(Clock.fixed(now, ZoneOffset.UTC));
    when(ordered.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.of(metadata));
    when(ordered.releaseIndexDao.findTarballPolicy(1L, 2L, TARBALL, null, null))
        .thenReturn(Optional.of(new NpmReleaseIndexDao.TarballPolicy(
            new NpmReleaseIndexDao.Status(1L, 2L, true, 3, now),
            false,
            List.of(
                new NpmReleaseIndexDao.Release(
                    0, "unknown", null, "missing-publish-time", TARBALL),
                new NpmReleaseIndexDao.Release(
                    1, "1.0.0", Instant.parse("2026-07-19T11:30:00Z"), null, TARBALL),
                new NpmReleaseIndexDao.Release(
                    2, "2.0.0", Instant.parse("2026-07-19T11:45:00Z"), null, TARBALL)))));

    NpmExceptions.ReleaseAgeDenied known = assertThrows(
        NpmExceptions.ReleaseAgeDenied.class,
        () -> ordered.service.getTarball(runtime, PACKAGE, TARBALL, false));
    assertTrue(known.getMessage().contains("until 2026-07-19T12:30:00Z"));

    Fixture unknown = fixture(Clock.fixed(now, ZoneOffset.UTC));
    when(unknown.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.of(metadata));
    when(unknown.releaseIndexDao.findTarballPolicy(1L, 2L, TARBALL, null, null))
        .thenReturn(Optional.of(new NpmReleaseIndexDao.TarballPolicy(
            new NpmReleaseIndexDao.Status(1L, 2L, true, 1, now),
            false,
            List.of(new NpmReleaseIndexDao.Release(
                0, "unknown", null, "missing-publish-time", TARBALL)))));

    NpmExceptions.ReleaseAgeDenied missing = assertThrows(
        NpmExceptions.ReleaseAgeDenied.class,
        () -> unknown.service.getTarball(runtime, PACKAGE, TARBALL, false));
    assertTrue(missing.getMessage().contains("unknown (missing or invalid publish time)"));
  }

  @Test
  void legacyIndexBackfillAndCachedAnalysisFailWhenPackageBlobIsMissing() {
    Instant now = Instant.parse("2026-07-19T12:00:00Z");
    RepositoryRuntime runtime = runtime(60, 7L, 60);
    CachedAssetMetadata metadata = snapshot(
        "demo", now, "package-root", Map.of("npmFullMetadata", "true"));

    Fixture backfill = fixture(Clock.fixed(now, ZoneOffset.UTC));
    when(backfill.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.of(metadata));
    when(backfill.releaseIndexDao.findTarballPolicy(1L, 2L, TARBALL, null, null))
        .thenReturn(Optional.empty());
    when(backfill.hosted.packageRoot(metadata)).thenReturn(Optional.empty());
    IllegalStateException backfillError = assertThrows(
        IllegalStateException.class,
        () -> backfill.service.getTarball(runtime, PACKAGE, TARBALL, false));
    assertTrue(backfillError.getMessage().contains("Cached npm package root blob is missing"));

    Fixture analysis = fixture(Clock.fixed(now, ZoneOffset.UTC));
    when(analysis.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.of(metadata));
    when(analysis.releaseIndexDao.findSnapshot(1L, 2L)).thenReturn(Optional.empty());
    when(analysis.hosted.packageRoot(metadata)).thenReturn(Optional.empty());
    IllegalStateException analysisError = assertThrows(
        IllegalStateException.class,
        () -> analysis.service.getPackage(runtime, PACKAGE, "base", false));
    assertTrue(analysisError.getMessage().contains("Cached npm package root blob is missing"));
  }

  private static void respond(HttpRemoteFetcher fetcher, HttpRemoteFetcher.Result result)
      throws IOException {
    doAnswer(invocation -> {
      @SuppressWarnings("unchecked")
      HttpRemoteFetcher.ResultHandler<Object> handler = invocation.getArgument(2);
      return handler.handle(result);
    }).when(fetcher).fetchWithBodyRetry(any(), anyString(), any());
  }

  private static void failWithIo(HttpRemoteFetcher fetcher, String message) throws IOException {
    doAnswer(invocation -> {
      throw new IOException(message);
    }).when(fetcher).fetchWithBodyRetry(any(), anyString(), any());
  }

  private static NpmPath path(NpmPath.Kind kind, String tarballName) {
    return new NpmPath(kind, "demo", PACKAGE, null, tarballName, null, null);
  }

  private static Fixture fixture() {
    return fixture(Clock.systemUTC());
  }

  private static Fixture fixture(Clock clock) {
    return fixture(clock, true);
  }

  private static Fixture fixtureWithoutReleaseIndex(Clock clock) {
    return fixture(clock, false);
  }

  private static Fixture fixture(Clock clock, boolean releaseIndexEnabled) {
    AssetDao assetDao = mock(AssetDao.class);
    BlobStorageRegistry registry = mock(BlobStorageRegistry.class);
    NpmAssetWriter writer = mock(NpmAssetWriter.class);
    ProxyStateDao proxyStateDao = mock(ProxyStateDao.class);
    HttpRemoteFetcher fetcher = mock(HttpRemoteFetcher.class);
    NpmHostedService hosted = mock(NpmHostedService.class);
    ProxyNegativeCache negativeCache = mock(ProxyNegativeCache.class);
    AssetMetadataCache cache = mock(AssetMetadataCache.class);
    when(cache.find(eq(10L), org.mockito.ArgumentMatchers.argThat(path -> path != null && !path.contains("/-/")), any()))
        .thenAnswer(invocation -> Optional.of(snapshot(invocation.getArgument(1), clock.instant(), "package-root", Map.of())));
    NpmReleaseIndexDao releaseIndexDao = releaseIndexEnabled
        ? mock(NpmReleaseIndexDao.class)
        : null;
    BlobStorage storage = mock(BlobStorage.class);
    return new Fixture(
        assetDao, registry, writer, proxyStateDao, fetcher, hosted, negativeCache, cache,
        releaseIndexDao, storage, new NpmProxyService(
            assetDao, registry, writer, proxyStateDao, fetcher, hosted, new ObjectMapper(),
            negativeCache, cache, null,
            new NpmReleaseAgeCache(10000, 16L * 1024 * 1024, 30), releaseIndexDao, clock));
  }

  private static RepositoryRuntime runtime(int maxAgeMinutes, Long blobStoreId) {
    return runtime(maxAgeMinutes, blobStoreId, 0);
  }

  private static RepositoryRuntime runtime(
      int maxAgeMinutes, Long blobStoreId, int minimumReleaseAgeMinutes) {
    return new RepositoryRuntime(
        10L, "npm", RepositoryFormat.NPM, RepositoryType.PROXY, "npm", true, blobStoreId,
        null, null, null, true, "https://registry.npmjs.org/",
        maxAgeMinutes, maxAgeMinutes, true, null, List.of(), minimumReleaseAgeMinutes);
  }

  private static RepositoryRuntime hostedRuntime() {
    return new RepositoryRuntime(
        10L, "npm", RepositoryFormat.NPM, RepositoryType.HOSTED, "npm", true, 7L,
        "ALLOW", null, null, true, null, null, null, null, null, List.of());
  }

  private static CachedAssetMetadata snapshot(
      String path, Instant updatedAt, String kind, Map<String, Object> blobAttributes) {
    AssetRecord asset = new AssetRecord(
        1L, 10L, 3L, 2L, RepositoryFormat.NPM, path, null,
        path.substring(path.lastIndexOf('/') + 1), kind,
        "tarball".equals(kind) ? "application/octet-stream" : "application/json",
        7L, null, updatedAt, Map.of());
    return CachedAssetMetadata.of(asset, blob(blobAttributes));
  }

  private static NpmAssetWriter.Stored stored(String path, String kind, String contentType) {
    return stored(path, kind, contentType, Map.of());
  }

  private static NpmAssetWriter.Stored stored(
      String path,
      String kind,
      String contentType,
      Map<String, Object> blobAttributes) {
    AssetRecord asset = new AssetRecord(
        1L, 10L, 3L, 2L, RepositoryFormat.NPM, path, null,
        path.substring(path.lastIndexOf('/') + 1), kind, contentType,
        7L, null, Instant.now(), Map.of());
    return new NpmAssetWriter.Stored(
        asset, blob(blobAttributes),
        new NpmAssetWriter.Digests("md5", "sha1", "sha256", "sha512", 7L),
        true, null);
  }

  private static AssetBlobRecord blob(Map<String, Object> attributes) {
    return new AssetBlobRecord(
        2L, 7L, "blob://bucket/object", null, "object", null,
        "sha1", "sha256", "md5", 7L, "application/octet-stream",
        "proxy", "upstream", Instant.EPOCH, Instant.EPOCH, attributes);
  }

  private static Map<String, Object> packument(String version, String publishedAt) {
    Map<String, Object> root = new LinkedHashMap<>();
    root.put("name", "demo");
    root.put("dist-tags", new LinkedHashMap<>(Map.of("latest", version)));
    root.put("time", new LinkedHashMap<>(Map.of(version, publishedAt)));
    root.put("versions", new LinkedHashMap<>(Map.of(
        version,
        new LinkedHashMap<>(Map.of(
            "name", "demo",
            "version", version,
            "dist", new LinkedHashMap<>(Map.of(
                "tarball", "https://registry.npmjs.org/demo/-/demo-" + version + ".tgz")))))));
    return root;
  }

  private record Fixture(
      AssetDao assetDao,
      BlobStorageRegistry registry,
      NpmAssetWriter writer,
      ProxyStateDao proxyStateDao,
      HttpRemoteFetcher fetcher,
      NpmHostedService hosted,
      ProxyNegativeCache negativeCache,
      AssetMetadataCache cache,
      NpmReleaseIndexDao releaseIndexDao,
      BlobStorage storage,
      NpmProxyService service) {
  }
}
