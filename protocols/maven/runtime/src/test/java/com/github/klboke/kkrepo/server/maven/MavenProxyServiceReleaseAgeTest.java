package com.github.klboke.kkrepo.server.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.endsWith;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher;
import com.github.klboke.kkrepo.server.runtime.proxy.ProxyNegativeCache;
import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.MavenPublicationTimesDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.MavenPublicationTimesDao.PublicationTime;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.MavenPublicationTimesDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.ProxyStateDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPath;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPathParser;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import com.github.klboke.kkrepo.server.runtime.proxy.RepositoryOutboundBlock.Blocked;
import com.github.klboke.kkrepo.server.releaseage.ReleaseAgeDeniedException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class MavenProxyServiceReleaseAgeTest {
  private static final Instant NOW = Instant.parse("2026-01-10T12:00:00Z");
  private static final int FORTY_EIGHT_HOURS = 48 * 60;
  private static final MavenPathParser PARSER = new MavenPathParser();
  private static final String METADATA_PATH = "com/acme/demo/maven-metadata.xml";
  private static final String METADATA = """
      <?xml version="1.0" encoding="UTF-8"?>
      <metadata>
        <groupId>com.acme</groupId>
        <artifactId>demo</artifactId>
        <versioning>
          <latest>1.2</latest>
          <release>1.2</release>
          <versions>
            <version>1.0</version>
            <version>1.1</version>
            <version>1.2</version>
            <version>2.0-SNAPSHOT</version>
          </versions>
          <lastUpdated>20260110120000</lastUpdated>
        </versioning>
      </metadata>
      """;

  @Test
  void missingBlobAndUpstreamHtmlAreMissesRatherThanDownloadableArtifacts() {
    var fixture = fixture();
    var runtime = runtime(0);
    var jar = path("com/acme/demo/1.0/demo-1.0.jar");
    var snapshot = mock(CachedAssetMetadata.class);
    when(snapshot.lastUpdatedAt()).thenReturn(NOW);
    when(fixture.cache.find(eq(runtime.id()), eq(jar.path()), any()))
        .thenReturn(Optional.of(snapshot), Optional.empty());
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> fixture.service.get(runtime, jar, true));
    fixture.stubUpstream(jar.path(), 200, Map.of("Content-Type", "text/html; charset=utf-8"));
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> fixture.service.get(runtime, jar, false));
  }

  @Test
  void notModifiedRefreshRemovesNegativeEntryAndReusesTheCachedArtifact() throws Exception {
    var fixture = fixture();
    var runtime = runtime(0);
    var jar = path("com/acme/demo/1.0/demo-1.0.jar");
    fixture.cached(jar.path(), "cached", NOW.minus(Duration.ofHours(3)));
    fixture.stubUpstream(jar.path(), 304, Map.of());
    assertEquals("cached", body(fixture.service.get(runtime, jar, false)));
    verify(fixture.negativeCache).invalidate(runtime, jar.path());
  }

  @Test
  void repeatedChecksumsUseOnlyTheRequestedPathEvenWhenMetadataIsFiltered() throws Exception {
    Fixture fixture = fixture();
    fixture.cached(METADATA_PATH, METADATA);
    fixture.pom("1.0", NOW.minus(Duration.ofHours(100)));
    fixture.pom("1.1", NOW.minus(Duration.ofHours(49)));
    fixture.pom("1.2", NOW.minus(Duration.ofHours(1)));
    var proxy = runtime(FORTY_EIGHT_HOURS);
    String missing = METADATA_PATH + ".md5.sha256";
    fixture.upstreamMissing(missing);
    String explicit = METADATA_PATH + ".sha1.sha1";
    fixture.cached(explicit, "explicit upstream file");

    for (boolean head : new boolean[] {true, false}) {
      assertThrows(RepositoryExceptions.NotFoundException.class,
          () -> fixture.service.get(proxy, path(missing), head));
    }
    assertEquals("explicit upstream file", body(fixture.service.get(proxy, path(explicit), false)));
    verify(fixture.fetcher, never()).fetchWithBodyRetry(any(), endsWith(".pom"), any());
  }

  @Test
  void filteredHeadReportsTheLengthOfTheSameFilteredDocument() throws Exception {
    Fixture fixture = fixture();
    fixture.cached(METADATA_PATH, METADATA);
    fixture.pom("1.0", NOW.minus(Duration.ofHours(100)));
    fixture.pom("1.1", NOW.minus(Duration.ofHours(49)));
    fixture.pom("1.2", NOW.minus(Duration.ofHours(1)));
    var runtime = runtime(FORTY_EIGHT_HOURS);
    var head = fixture.service.get(runtime, path(METADATA_PATH), true);
    assertEquals(false, head.hasBody());
    var get = fixture.service.get(runtime, path(METADATA_PATH), false);
    assertEquals(head.contentLength(), get.body().readAllBytes().length);
    assertEquals(head.etag(), get.etag());
  }

  @Test
  void unreadableMetadataAndPublicationDatesUseTheSharedUpstreamError() throws Exception {
    var runtime = runtime(FORTY_EIGHT_HOURS);
    Fixture fixture = fixture();
    fixture.cached(METADATA_PATH, "bad metadata");
    assertThrows(RepositoryExceptions.BadUpstreamException.class,
        () -> fixture.service.get(runtime, path(METADATA_PATH), false));

    var broken = mock(InputStream.class);
    when(broken.readNBytes(org.mockito.ArgumentMatchers.anyInt())).thenThrow(new IOException("read failed"));
    doReturn(Optional.of(broken)).when(fixture.storage).get(any());
    assertThrows(RepositoryExceptions.BadUpstreamException.class,
        () -> fixture.service.get(runtime, path(METADATA_PATH), false));
    verify(broken).close();

    var tooLarge = new ByteArrayInputStream(new byte[8 * 1024 * 1024 + 1]);
    doReturn(Optional.of(tooLarge)).when(fixture.storage).get(any());
    assertThrows(RepositoryExceptions.BadUpstreamException.class,
        () -> fixture.service.get(runtime, path(METADATA_PATH), false));

    doThrow(new IOException("no response")).when(fixture.fetcher).fetchWithBodyRetry(any(), any(), any());
    assertThrows(RepositoryExceptions.BadUpstreamException.class, () ->
        fixture.service.get(runtime, path("com/acme/demo/1.2/demo-1.2.jar"), false));
  }

  @Test
  void blockedAndDirectoryMissesDoNotOpenRemoteBodies() throws Exception {
    Fixture fixture = fixture();
    var runtime = runtime(0);
    MavenPath directory = mock(MavenPath.class);
    when(directory.path()).thenReturn("com/acme/");
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> fixture.service.get(runtime, directory, false));
    when(fixture.proxyState.isBlocked(runtime.id(), NOW)).thenReturn(true);
    assertThrows(RepositoryExceptions.BadUpstreamException.class,
        () -> fixture.service.get(runtime, path(METADATA_PATH), false));
    verify(fixture.fetcher, never()).fetchWithBodyRetry(any(), any(), any());
  }

  @Test
  void metadataHidesQuarantinedReleasesButKeepsSnapshots() throws Exception {
    Fixture fixture = fixture();
    fixture.cached(METADATA_PATH, METADATA);
    fixture.pom("1.0", NOW.minus(Duration.ofHours(100)));
    fixture.pom("1.1", NOW.minus(Duration.ofHours(49)));
    fixture.pom("1.2", NOW.minus(Duration.ofHours(1)));

    String xml = body(fixture.service.get(runtime(FORTY_EIGHT_HOURS), path(METADATA_PATH), false));

    assertTrue(xml.contains("<version>1.0</version>"), xml);
    assertTrue(xml.contains("<version>1.1</version>"), xml);
    assertTrue(xml.contains("<version>2.0-SNAPSHOT</version>"), xml);
    assertTrue(!xml.contains("<version>1.2</version>"), xml);
    assertTrue(xml.contains("<release>1.1</release>"), xml);
    assertTrue(xml.contains("<latest>2.0-SNAPSHOT</latest>"), xml);
  }

  @Test
  void recordsPublicationTimeAndReusesItWhileFresh() throws Exception {
    var fixture = fixture();
    var runtime = runtime(FORTY_EIGHT_HOURS);
    String artifact = "com/acme/demo/1.0/demo-1.0.pom";
    fixture.cached(artifact, "<project/>");
    Instant published = NOW.minus(Duration.ofDays(3));
    fixture.pom("1.0", published);
    var times = mock(MavenPublicationTimesDao.class);
    fixture.service.setPublicationTimes(times);
    var key = PersistenceHashes.sha256(runtime.proxyRemoteUrl(), "com.acme", "demo", "1.0");
    var proof = new PublicationTime(published, NOW);
    when(times.find(runtime.id(), key)).thenReturn(Optional.empty(), Optional.of(proof));

    assertEquals(200, fixture.service.get(runtime, path(artifact), true).status());
    verify(times).record(runtime.id(), key, proof);
    assertEquals(200, fixture.service.get(runtime, path(artifact), true).status());
    verify(fixture.fetcher).fetchWithBodyRetry(any(), eq(artifact), any());
  }

  @Test
  void blockedProxyUsesPreviouslyVerifiedTimesFromSharedStorage() throws Exception {
    var fixture = fixture();
    fixture.cached(METADATA_PATH, METADATA);
    var runtime = runtime(FORTY_EIGHT_HOURS);
    var times = mock(MavenPublicationTimesDao.class);
    fixture.service.setPublicationTimes(times);
    var key = PersistenceHashes.sha256(runtime.proxyRemoteUrl(), "com.acme", "demo", "1.0");
    Instant published = NOW.minus(Duration.ofDays(3));
    when(times.find(runtime.id(), key))
        .thenReturn(Optional.of(new PublicationTime(published, NOW.minus(Duration.ofHours(7)))));
    doThrow(new Blocked()).when(fixture.fetcher).fetchWithBodyRetry(any(), any(), any());

    String xml = body(fixture.service.get(runtime, path(METADATA_PATH), false));
    assertTrue(xml.contains("<version>2.0-SNAPSHOT</version>"), xml);
    assertTrue(xml.contains("<version>1.0</version>"), xml);
    assertTrue(!xml.contains("<version>1.1</version>"), xml);
    assertTrue(!xml.contains("<version>1.2</version>"), xml);
    verify(times, never()).record(eq(runtime.id()), any(), any());
  }

  @Test
  void metadataChecksumsAreDerivedFromTheFilteredBytes() throws Exception {
    Fixture fixture = fixture();
    fixture.cached(METADATA_PATH, METADATA);
    fixture.cached(METADATA_PATH + ".sha1", "upstream-checksum-for-the-unfiltered-document");
    fixture.pom("1.0", NOW.minus(Duration.ofHours(100)));
    fixture.pom("1.1", NOW.minus(Duration.ofHours(49)));
    fixture.pom("1.2", NOW.minus(Duration.ofHours(1)));
    RepositoryRuntime runtime = runtime(FORTY_EIGHT_HOURS);

    byte[] filtered = body(fixture.service.get(runtime, path(METADATA_PATH), false))
        .getBytes(StandardCharsets.UTF_8);
    String sha1 = body(fixture.service.get(runtime, path(METADATA_PATH + ".sha1"), false));
    String sha256 = body(fixture.service.get(runtime, path(METADATA_PATH + ".sha256"), false));

    assertEquals(hex("SHA-1", filtered), sha1);
    assertEquals(hex("SHA-256", filtered), sha256);
  }

  @Test
  void metadataIsServedUnchangedWhenNothingIsHidden() throws Exception {
    Fixture fixture = fixture();
    fixture.cached(METADATA_PATH, METADATA);
    for (String version : List.of("1.0", "1.1", "1.2")) {
      fixture.pom(version, NOW.minus(Duration.ofHours(100)));
    }

    assertEquals(
        METADATA,
        body(fixture.service.get(runtime(FORTY_EIGHT_HOURS), path(METADATA_PATH), false)));
  }

  @Test
  void metadataIsNotFoundWhenEveryReleaseIsQuarantined() {
    Fixture fixture = fixture();
    fixture.cached(METADATA_PATH, METADATA.replace("<version>2.0-SNAPSHOT</version>", ""));
    for (String version : List.of("1.0", "1.1", "1.2")) {
      fixture.pom(version, NOW.minus(Duration.ofHours(1)));
    }

    assertThrows(
        RepositoryExceptions.NotFoundException.class,
        () -> fixture.service.get(runtime(FORTY_EIGHT_HOURS), path(METADATA_PATH), false));
  }

  @Test
  void versionWithUnknownPublishTimeIsHiddenFromMetadata() throws Exception {
    Fixture fixture = fixture();
    fixture.cached(METADATA_PATH, METADATA);
    fixture.pom("1.0", NOW.minus(Duration.ofHours(100)));
    fixture.pom("1.1", NOW.minus(Duration.ofHours(100)));
    fixture.upstreamMissing("com/acme/demo/1.2/demo-1.2.pom");

    String xml = body(fixture.service.get(runtime(FORTY_EIGHT_HOURS), path(METADATA_PATH), false));

    assertTrue(!xml.contains("<version>1.2</version>"), xml);
  }

  @Test
  void groupLevelAndSnapshotMetadataAreNotFiltered() throws Exception {
    Fixture fixture = fixture();
    String groupLevel = "<metadata><plugins/></metadata>";
    fixture.cached("com/acme/maven-metadata.xml", groupLevel);
    String snapshotLevel = "<metadata><groupId>com.acme</groupId><artifactId>demo</artifactId>"
        + "<version>2.0-SNAPSHOT</version></metadata>";
    fixture.cached("com/acme/demo/2.0-SNAPSHOT/maven-metadata.xml", snapshotLevel);

    assertEquals(
        groupLevel,
        body(fixture.service.get(
            runtime(FORTY_EIGHT_HOURS), path("com/acme/maven-metadata.xml"), false)));
    assertEquals(
        snapshotLevel,
        body(fixture.service.get(
            runtime(FORTY_EIGHT_HOURS),
            path("com/acme/demo/2.0-SNAPSHOT/maven-metadata.xml"), false)));
  }

  @Test
  void artifactFilesChecksumsAndSignaturesAreForbiddenWhileQuarantined() {
    Fixture fixture = fixture();
    fixture.pom("1.2", NOW.minus(Duration.ofHours(1)));
    RepositoryRuntime runtime = runtime(FORTY_EIGHT_HOURS);

    for (String file : List.of(
        "demo-1.2.jar", "demo-1.2.jar.sha1", "demo-1.2.jar.asc", "demo-1.2-sources.jar",
        "demo-1.2.pom", "demo-1.2.module")) {
      String full = "com/acme/demo/1.2/" + file;
      ReleaseAgeDeniedException denied = assertThrows(
          ReleaseAgeDeniedException.class,
          () -> fixture.service.get(runtime, path(full), false), file);
      assertEquals(NOW.minus(Duration.ofHours(1)).plus(Duration.ofHours(48)), denied.eligibleAt());
      // Decided before the cache is consulted, so nothing cached can leak past the gate.
      verify(fixture.cache, never()).find(eq(10L), eq(full), any());
    }
    // A denial must never be remembered as "not found": the version matures later.
    verify(fixture.negativeCache, never()).rememberNotFound(any(RepositoryRuntime.class), any(String.class), any());
  }

  @Test
  void artifactFileIsServedOnceTheVersionHasMatured() throws Exception {
    Fixture fixture = fixture();
    fixture.pom("1.1", NOW.minus(Duration.ofHours(49)));
    fixture.cached("com/acme/demo/1.1/demo-1.1.jar", "jar-bytes");

    assertEquals(
        "jar-bytes",
        body(fixture.service.get(
            runtime(FORTY_EIGHT_HOURS), path("com/acme/demo/1.1/demo-1.1.jar"), false)));
  }

  @Test
  void publishTimeIsReadFromTheUpstreamPomOfTheSameName() throws Exception {
    Fixture fixture = fixture();
    String version = "1.0%2Bbuild.7";
    String jar = "com/acme/demo/" + version + "/demo-" + version + ".jar";
    fixture.stubUpstream(jar, 200, Map.of());
    fixture.pom(version, NOW.minus(Duration.ofHours(100)));

    assertEquals(200, fixture.service.get(runtime(FORTY_EIGHT_HOURS), path(jar), true).status());

    ArgumentCaptor<HttpRemoteFetcher.Request> head = ArgumentCaptor.forClass(HttpRemoteFetcher.Request.class);
    verify(fixture.fetcher).fetchWithBodyRetry(head.capture(), endsWith(".pom"), any());
    assertEquals(
        "https://repo.example/maven2/com/acme/demo/1.0%252Bbuild.7/demo-1.0%252Bbuild.7.pom",
        head.getValue().url());
  }

  @Test
  void snapshotsAreExemptAndNeverLookedUpUpstream() throws Exception {
    Fixture fixture = fixture();
    String snapshotJar = "com/acme/demo/2.0-SNAPSHOT/demo-2.0-20260110.115900-1.jar";
    fixture.cached(snapshotJar, "snapshot-bytes");

    assertEquals(
        "snapshot-bytes",
        body(fixture.service.get(runtime(FORTY_EIGHT_HOURS), path(snapshotJar), false)));
    verify(fixture.fetcher, never()).fetchWithBodyRetry(any(), any(), any());
  }

  @Test
  void unknownPublishTimeIsQuarantinedWithoutAnEligibleInstant() {
    Fixture fixture = fixture();
    fixture.upstreamFailing("com/acme/demo/1.2/demo-1.2.pom", 503);
    fixture.upstreamFailing("com/acme/demo/1.2/demo-1.2.jar", 503);

    ReleaseAgeDeniedException denied = assertThrows(
        ReleaseAgeDeniedException.class,
        () -> fixture.service.get(
            runtime(FORTY_EIGHT_HOURS), path("com/acme/demo/1.2/demo-1.2.jar"), false));

    assertNull(denied.eligibleAt());
  }

  @Test
  void upstreamWithoutLastModifiedIsQuarantinedToo() {
    Fixture fixture = fixture();
    fixture.upstreamFailing("com/acme/demo/1.2/demo-1.2.pom", 200);
    fixture.upstreamFailing("com/acme/demo/1.2/demo-1.2.jar", 200);

    ReleaseAgeDeniedException denied = assertThrows(
        ReleaseAgeDeniedException.class,
        () -> fixture.service.get(
            runtime(FORTY_EIGHT_HOURS), path("com/acme/demo/1.2/demo-1.2.jar"), false));

    assertNull(denied.eligibleAt());
  }

  @Test
  void versionThatDoesNotExistUpstreamIsNotQuarantined() {
    Fixture fixture = fixture();
    fixture.upstreamMissing("com/acme/demo/1.2/demo-1.2.pom");
    fixture.upstreamMissing("com/acme/demo/1.2/demo-1.2.jar");

    // A 404 stays a 404 (never a 403) so a client or group can fall through to the next repository.
    assertThrows(
        RepositoryExceptions.NotFoundException.class,
        () -> fixture.service.get(
            runtime(FORTY_EIGHT_HOURS), path("com/acme/demo/1.2/demo-1.2.jar"), false));
  }

  @Test
  void publishTimeLearnedFromTheFormerUpstreamDoesNotAnswerForANewRemoteUrl() {
    Fixture fixture = fixture();
    fixture.cached("com/acme/demo/1.2/demo-1.2.jar", "jar-bytes");
    fixture.pom("1.2", NOW.minus(Duration.ofDays(10)));

    // Warm this node's publish-time cache against the original, long-published upstream.
    assertDoesNotThrow(() -> fixture.service.get(
        runtime(FORTY_EIGHT_HOURS, "https://repo.example/maven2/"),
        path("com/acme/demo/1.2/demo-1.2.jar"), false));

    // The administrator points the same repository at a different upstream whose pom is brand new.
    // A fresh node would HEAD it and refuse; this warm node must not reuse the former timestamp.
    fixture.pom("1.2", NOW.minus(Duration.ofHours(1)));
    assertThrows(
        ReleaseAgeDeniedException.class,
        () -> fixture.service.get(
            runtime(FORTY_EIGHT_HOURS, "https://other-upstream.example/maven2/"),
            path("com/acme/demo/1.2/demo-1.2.jar"), false));
  }

  @Test
  void publishTimeOfThePlusVersionDoesNotAnswerForTheLiteralEscape() {
    Fixture fixture = fixture();
    var runtime = runtime(FORTY_EIGHT_HOURS);
    var times = new HashMap<String, MavenPublicationTimesDao.PublicationTime>();
    fixture.service.setPublicationTimes(new MavenPublicationTimesDao() {
      @Override
      public Optional<PublicationTime> find(long repositoryId, byte[] versionKey) {
        return Optional.ofNullable(times.get(HexFormat.of().formatHex(versionKey)));
      }

      @Override
      public void record(long repositoryId, byte[] versionKey, PublicationTime time) {
        times.put(HexFormat.of().formatHex(versionKey), time);
      }
    });
    // Recorded before paths were decoded, from the pom of 1.0+b.7.
    times.put(
        HexFormat.of().formatHex(PersistenceHashes.sha256(
            runtime.proxyRemoteUrl(), "com.acme", "demo", "1.0%2Bb.7")),
        new MavenPublicationTimesDao.PublicationTime(NOW.minus(Duration.ofDays(10)), NOW));
    fixture.pom("1.0%2Bb.7", NOW.minus(Duration.ofHours(1)));

    assertThrows(
        ReleaseAgeDeniedException.class,
        () -> fixture.service.get(runtime, path("com/acme/demo/1.0%2Bb.7/demo-1.0%2Bb.7.jar"), false));
  }

  @Test
  void versionWithdrawnUpstreamIsNotServedFromAnOlderCacheEntry() {
    Fixture fixture = fixture();
    // Cached before the policy was enabled; the upstream has since removed the version and its pom.
    fixture.cached("com/acme/demo/1.2/demo-1.2.jar", "withdrawn-bytes");
    fixture.upstreamMissing("com/acme/demo/1.2/demo-1.2.pom");
    fixture.upstreamMissing("com/acme/demo/1.2/demo-1.2.jar");

    assertThrows(
        RepositoryExceptions.NotFoundException.class,
        () -> fixture.service.get(
            runtime(FORTY_EIGHT_HOURS), path("com/acme/demo/1.2/demo-1.2.jar"), false));
  }

  @Test
  void policyDisabledNeverContactsTheUpstreamForPublishTimes() throws Exception {
    Fixture fixture = fixture();
    fixture.cached("com/acme/demo/1.2/demo-1.2.jar", "jar-bytes");
    fixture.cached(METADATA_PATH, METADATA);

    assertEquals(
        "jar-bytes",
        body(fixture.service.get(runtime(0), path("com/acme/demo/1.2/demo-1.2.jar"), false)));
    assertEquals(METADATA, body(fixture.service.get(runtime(0), path(METADATA_PATH), false)));
    verify(fixture.fetcher, never()).fetchWithBodyRetry(any(), any(), any());
  }

  // ---------------------------------------------------------------------------------------------

  private static MavenPath path(String path) {
    return PARSER.parsePath(path);
  }

  private static String body(RepositoryResponse response) throws IOException {
    return new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
  }

  private static String hex(String algorithm, byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(bytes));
  }

  private static RepositoryRuntime runtime(int minimumReleaseAgeMinutes) {
    return runtime(minimumReleaseAgeMinutes, "https://repo.example/maven2/");
  }

  private static RepositoryRuntime runtime(int minimumReleaseAgeMinutes, String remoteUrl) {
    return new RepositoryRuntime(
        10L, "maven-central", RepositoryFormat.MAVEN2, RepositoryType.PROXY, "maven2-proxy", true,
        7L, null, "RELEASE", "STRICT", true, remoteUrl,
        60, 60, true, null, List.of(), minimumReleaseAgeMinutes);
  }

  private static Fixture fixture() {
    return new Fixture();
  }

  private static final class Fixture {
    final AssetMetadataCache cache = mock(AssetMetadataCache.class);
    final HttpRemoteFetcher fetcher = mock(HttpRemoteFetcher.class);
    final ProxyNegativeCache negativeCache = mock(ProxyNegativeCache.class);
    final BlobStorage storage = mock(BlobStorage.class);
    final Map<String, byte[]> blobs = new HashMap<>();
    final ProxyStateDao proxyState = mock(ProxyStateDao.class);
    final MavenProxyService service;

    Fixture() {
      BlobStorageRegistry registry = mock(BlobStorageRegistry.class);
      when(registry.forBlobStoreId(7L)).thenReturn(storage);
      when(storage.get(any())).thenAnswer(invocation -> {
        BlobReference ref = invocation.getArgument(0);
        byte[] bytes = blobs.get(ref.objectKey());
        return bytes == null
            ? Optional.empty()
            : Optional.of(new ByteArrayInputStream(bytes));
      });
      service = new MavenProxyService(
          mock(AssetDao.class), registry, mock(MavenAssetWriter.class), proxyState,
          fetcher, negativeCache, cache, null, null, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    /** A fresh cached upstream response, so no upstream fetch is needed. */
    void cached(String path, String body) {
      cached(path, body, NOW);
    }

    void cached(String path, String body, Instant updated) {
      blobs.put(path, body.getBytes(StandardCharsets.UTF_8));
      AssetRecord asset = new AssetRecord(
          1L, 10L, 3L, 2L, RepositoryFormat.MAVEN2, path, null, path, "X", "application/xml",
          (long) body.length(), null, updated, Map.of());
      AssetBlobRecord blob = new AssetBlobRecord(
          2L, 7L, "blob://bucket/" + path, null, path, null, "sha1", "sha256", "md5",
          body.length(), "application/xml", "proxy", "upstream", Instant.EPOCH, Instant.EPOCH,
          Map.of());
      when(cache.find(eq(10L), eq(path), any()))
          .thenReturn(Optional.of(CachedAssetMetadata.of(asset, blob)));
    }

    /** Upstream HEAD of the version's pom reports this Last-Modified. */
    void pom(String version, Instant lastModified) {
      String path = "com/acme/demo/" + version + "/demo-" + version + ".pom";
      stubUpstream(path, 200, Map.of(
          "Last-Modified",
          DateTimeFormatter.RFC_1123_DATE_TIME.format(lastModified.atZone(ZoneOffset.UTC))));
    }

    void upstreamMissing(String path) {
      stubUpstream(path, 404, Map.of());
    }

    void upstreamFailing(String path, int status) {
      stubUpstream(path, status, Map.of());
    }

    private void stubUpstream(String path, int status, Map<String, String> headers) {
      try {
        doAnswer(invocation -> {
          @SuppressWarnings("unchecked")
          HttpRemoteFetcher.ResultHandler<Object> handler = invocation.getArgument(2);
          return handler.handle(new HttpRemoteFetcher.Result(
              status, headers, new ByteArrayInputStream(new byte[0])));
        }).when(fetcher).fetchWithBodyRetry(any(), eq(path), any());
      } catch (IOException e) {
        throw new IllegalStateException(e);
      }
    }
  }
}
