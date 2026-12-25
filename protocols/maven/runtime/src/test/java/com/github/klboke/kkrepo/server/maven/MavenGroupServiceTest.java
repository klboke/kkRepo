package com.github.klboke.kkrepo.server.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

import com.github.klboke.kkrepo.core.BlobObjectMetadata;
import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.protocol.maven.path.HashType;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPath;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPathParser;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache.Loaded;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryReadPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.support.InMemorySharedCache;
import com.github.klboke.kkrepo.server.support.dao.AssetDaoAdapter;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class MavenGroupServiceTest {
  private static final MavenPathParser PARSER = new MavenPathParser();

  @Test
  void emptyGroupsAndGroupsWithoutAReadableMemberReturnNotFound() {
    var hosted = mock(MavenHostedService.class);
    var service = uncached(hosted, new FailingProxyService());
    var path = markerJar();
    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> service.get(group(1L, "empty", List.of()), path, false));
    verifyNoInteractions(hosted);
    var member = hosted();
    when(hosted.get(member, path, false)).thenThrow(new RepositoryExceptions.MethodNotAllowed("write only"));
    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> service.get(group(1L, "unreadable", List.of(member)), path, false));
    verify(hosted).get(member, path, false);
  }

  @Test
  void headMissStaysNotFoundWhenLaterProxyIsUnavailable() {
    MavenGroupService service = service();

    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> service.get(group(), markerJar(), true));
  }

  @Test
  void getMissStaysNotFoundWhenLaterProxyIsUnavailable() {
    MavenGroupService service = service();

    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> service.get(group(), markerJar(), false));
  }

  @Test
  void getMissesWhenOnlyGroupMemberHasBadUpstream() {
    MavenGroupService service = service();

    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> service.get(failingOnlyGroup(), markerJar(), false));
  }

  @Test
  void gradleModuleMetadataMissStillProbesLaterMembersLikeNexus() throws IOException {
    MavenGroupService service = uncached(new MissingHostedService(), new SuccessfulProxyService());

    RepositoryResponse response = service.get(group(), gradleModuleMetadata(), false);

    assertEquals(200, response.status());
    assertEquals("module-ok", new String(response.body().readAllBytes(), StandardCharsets.UTF_8));
  }

  @Test
  void nestedGroupCycleDoesNotRecurseForeverAndContinuesLaterMembers() throws IOException {
    MavenGroupService service = uncached(new MissingHostedService(), new SuccessfulProxyService());
    List<RepositoryRuntime> rootMembers = new ArrayList<>();
    List<RepositoryRuntime> nestedMembers = new ArrayList<>();
    RepositoryRuntime root = group(10, "root", rootMembers);
    RepositoryRuntime nested = group(11, "nested", nestedMembers);
    rootMembers.add(nested);
    nestedMembers.add(root);
    nestedMembers.add(proxy());

    RepositoryResponse response = service.get(root, markerJar(), false);

    assertEquals(200, response.status());
    assertEquals("module-ok", new String(response.body().readAllBytes(), StandardCharsets.UTF_8));
  }

  @Test
  void filteredGroupsSkipLegacyArtifactAndMetadataRows() {
    var cache = mock(AssetMetadataCache.class);
    var repo = group();
    var hosted = mock(MavenHostedService.class);
    var marker = new IllegalStateException("member lookup");
    var service = new MavenGroupService(hosted, new FailingProxyService(),
        new EmptyAssetDao(), null, null, cache, null, null, id -> id == repo.id());
    for (MavenPath path : List.of(markerJar(), PARSER.parsePath("org/acme/demo/maven-metadata.xml"))) {
      when(cache.find(eq(repo.id()), eq(path.path()), any())).thenReturn(
          Optional.of(snapshot(100L, repo.id(), path.path(), blob(900L))));
      when(hosted.get(eq(repo.members().getFirst()), eq(path), anyBoolean())).thenThrow(marker);
      assertEquals(marker, assertThrows(IllegalStateException.class, () -> service.get(repo, path, true)));
    }
  }

  @Test
  void cachedGroupArtifactServedBeforeMemberFanout() throws IOException {
    InMemorySharedCache shared = new InMemorySharedCache();
    AssetMetadataCache cache = new AssetMetadataCache(shared, true, 120, 5);
    MavenPath path = markerJar();
    warmCache(cache, 1L, path.path(), snapshot(100L, 1L, path.path(), blob(900L)));
    MavenGroupService service = new MavenGroupService(
        new MissingHostedService(),
        new FailingProxyService(),
        new EmptyAssetDao(),
        new FixedBlobStorageRegistry(new BytesBlobStorage("cached-group")),
        null,
        cache, null, null, id -> false);

    RepositoryResponse response = service.get(group(), path, false);

    assertEquals(200, response.status());
    assertEquals("sha1-900", response.etag());
    assertEquals("cached-group", new String(response.body().readAllBytes(), StandardCharsets.UTF_8));
  }

  @Test
  void cachedGroupArtifactEnforcesPolicyAgainstConcreteMemberAsset() {
    InMemorySharedCache shared = new InMemorySharedCache();
    AssetMetadataCache cache = new AssetMetadataCache(shared, true, 120, 5);
    MavenPath path = markerJar();
    CachedAssetMetadata concrete =
        snapshot(101L, 3L, path.path(), blob(900L));
    Map<String, Object> sourceAttributes =
        MavenAssetWriter.groupCacheSourceAttributes(concrete);
    warmCache(
        cache,
        1L,
        path.path(),
        snapshot(100L, 1L, path.path(), blob(900L), Instant.now(), sourceAttributes));
    RepositoryReadPolicy policy = mock(RepositoryReadPolicy.class);
    MavenGroupService service = new MavenGroupService(
        new MissingHostedService(),
        new FailingProxyService(),
        new EmptyAssetDao(),
        new FixedBlobStorageRegistry(new BytesBlobStorage("cached-group")),
        null,
        cache,
        null,
        policy, id -> false);

    RepositoryResponse response = service.get(group(), path, true);

    assertEquals(200, response.status());
    verify(policy).beforeGroupCacheRead(new RepositoryReadPolicy.GroupCacheRead(
        101L, 900L, 3L, RepositoryFormat.MAVEN2, path.path(), "artifact",
        "application/java-archive", 12L, 1L));
    assertEquals(true, sourceAttributes.get("mavenGroupCache"));
    assertEquals(900L, sourceAttributes.get("sourceBlobId"));
  }

  @Test
  void nestedGroupCachePreservesTheOuterEntryRepositoryForPolicy() {
    InMemorySharedCache shared = new InMemorySharedCache();
    AssetMetadataCache cache = new AssetMetadataCache(shared, true, 120, 5);
    MavenPath path = markerJar();
    CachedAssetMetadata concrete = snapshot(101L, 3L, path.path(), blob(900L));
    warmCache(
        cache,
        11L,
        path.path(),
        snapshot(
            201L,
            11L,
            path.path(),
            blob(900L),
            Instant.now(),
            MavenAssetWriter.groupCacheSourceAttributes(concrete)));
    RepositoryRuntime nested = group(11L, "nested", List.of(proxy()));
    RepositoryRuntime outer = group(10L, "outer", List.of(nested));
    RepositoryReadPolicy policy = mock(RepositoryReadPolicy.class);
    MavenGroupService service = new MavenGroupService(
        new MissingHostedService(),
        new FailingProxyService(),
        new EmptyAssetDao(),
        new FixedBlobStorageRegistry(new BytesBlobStorage("cached-nested-group")),
        null,
        cache,
        null,
        policy, id -> false);

    RepositoryResponse response = service.get(outer, path, true);

    assertEquals(200, response.status());
    verify(policy).beforeGroupCacheRead(new RepositoryReadPolicy.GroupCacheRead(
        101L, 900L, 3L, RepositoryFormat.MAVEN2, path.path(), "artifact",
        "application/java-archive", 12L, 10L));
  }

  @Test
  void nestedGroupCacheFlattensTheConcreteMemberIdentity() {
    MavenPath path = markerJar();
    CachedAssetMetadata nestedGroupAsset = snapshot(
        201L,
        11L,
        path.path(),
        blob(900L),
        Instant.now(),
        Map.of(
            "mavenGroupCache", true,
            "sourceAssetId", 101L,
            "sourceBlobId", 900L,
            "sourceRepositoryId", 3L,
            "sourcePath", path.path()));

    Map<String, Object> attributes =
        MavenAssetWriter.groupCacheSourceAttributes(nestedGroupAsset);

    assertEquals(101L, attributes.get("sourceAssetId"));
    assertEquals(900L, attributes.get("sourceBlobId"));
    assertEquals(3L, attributes.get("sourceRepositoryId"));
    assertEquals(path.path(), attributes.get("sourcePath"));
  }

  @Test
  void cachedGroupArtifactExpiresUsingShortestMemberContentMaxAge() throws IOException {
    InMemorySharedCache shared = new InMemorySharedCache();
    AssetMetadataCache cache = new AssetMetadataCache(shared, true, 120, 5);
    MavenPath path = markerJar();
    warmCache(cache, 1L, path.path(),
        snapshot(100L, 1L, path.path(), blob(900L), Instant.now().minusSeconds(120)));
    MavenGroupService service = new MavenGroupService(
        new MissingHostedService(),
        new SuccessfulProxyService(),
        new EmptyAssetDao(),
        new FixedBlobStorageRegistry(new BytesBlobStorage("cached-group")),
        null,
        cache, null, null, id -> false);

    RepositoryResponse response = service.get(group(1L, "maven-public", List.of(proxy(1, 1440))), path, false);

    assertEquals(200, response.status());
    assertEquals("module-ok", new String(response.body().readAllBytes(), StandardCharsets.UTF_8));
  }

  @Test
  void memberHitWritesGroupArtifactReferenceCache() {
    InMemorySharedCache shared = new InMemorySharedCache();
    AssetMetadataCache cache = new AssetMetadataCache(shared, true, 120, 5);
    MavenPath path = markerJar();
    warmCache(cache, 3L, path.path(), snapshot(101L, 3L, path.path(), blob(901L)));
    CapturingWriter writer = new CapturingWriter();
    MavenGroupService service = new MavenGroupService(
        new MissingHostedService(),
        new SuccessfulProxyService(),
        new EmptyAssetDao(),
        null,
        writer,
        cache, null, null, id -> false);

    RepositoryResponse response = service.get(group(), path, true);

    assertEquals(200, response.status());
    assertEquals("maven-public:" + path.path() + ":3", writer.reference);
  }

  @Test
  void metadataChecksumDescribesTheMergedDocumentEvenWhenRequestedFirst() throws Exception {
    MergedMetadataFixture fixture = new MergedMetadataFixture(true);

    for (var type : HashType.values()) {
      for (boolean headOnly : new boolean[] {false, true}) {
        var response = fixture.service.get(group(), fixture.metadata.hash(type), headOnly);
        String expected = fixture.expected(type);
        assertEquals(expected.length(), response.contentLength());
        assertEquals("text/plain", response.contentType());
        if (!headOnly) {
          assertEquals(expected, new String(response.body().readAllBytes(), StandardCharsets.UTF_8));
        }
      }
    }

    String merged = new String(fixture.written.get(), StandardCharsets.UTF_8);
    assertTrue(merged.contains("<version>1.0</version>") && merged.contains("<version>2.0</version>"), merged);
    // The writer stored the digests with the document, so no request opened the document.
    verify(fixture.storage, never()).get(any());
  }

  @Test
  void mergedMetadataExposesItsOwnSha1InTheNexusEtagWithoutReadingTheBlob() throws Exception {
    for (boolean stored : new boolean[] {true, false}) {
      var fixture = new MergedMetadataFixture(stored);
      var fresh = fixture.service.get(group(), fixture.metadata, false);
      String etag = "{SHA1{" + fixture.expected(HashType.SHA1) + "}}";
      assertEquals(etag, fresh.etag()); // Even if the writer reused a legacy row.
      fixture.cached();
      for (boolean headOnly : new boolean[] {true, false}) {
        var cached = fixture.service.get(group(), fixture.metadata, headOnly);
        if (stored) {
          assertEquals(etag, cached.etag());
        } else {
          assertNull(cached.etag());
        }
      }
      verify(fixture.storage, never()).get(any());
    }
  }

  @Test
  void warmMetadataChecksumUsesTheStoredDigestAndTheReadPolicy() throws Exception {
    MergedMetadataFixture fixture = new MergedMetadataFixture(true);
    fixture.service.get(group(), fixture.metadata, true);
    fixture.cached();

    var response = fixture.service.get(group(), fixture.metadata.hash(HashType.SHA512), false);

    assertEquals(fixture.expected(HashType.SHA512),
        new String(response.body().readAllBytes(), StandardCharsets.UTF_8));
    verify(fixture.writer, times(1)).writeBytes(
        any(), any(), anyLong(), any(), any(), any(), any(), any());
    verify(fixture.storage, never()).get(any());
    verify(fixture.policy, times(2)).beforeReadFromRepository(101L, 900L, 1L);
  }

  @Test
  void metadataChecksumIsComputedWhenAnOldRowHasNoDigest() throws Exception {
    MergedMetadataFixture fixture = new MergedMetadataFixture(false);
    // The writer returns the digests also when it reuses an old row, so the write needs no read.
    fixture.service.get(group(), fixture.metadata.hash(HashType.SHA512), false);
    verify(fixture.storage, never()).get(any());
    fixture.cached();

    for (var type : HashType.values()) {
      var response = fixture.service.get(group(), fixture.metadata.hash(type), false);
      assertEquals(fixture.expected(type),
          new String(response.body().readAllBytes(), StandardCharsets.UTF_8));
    }

    when(fixture.storage.get(any())).thenAnswer(call -> Optional.of(new java.io.InputStream() {
      @Override
      public int read() throws java.io.IOException {
        throw new java.io.IOException("storage is gone");
      }
    }));
    var failure = assertThrows(IllegalStateException.class,
        () -> fixture.service.get(group(), fixture.metadata.hash(HashType.MD5), false));
    assertInstanceOf(java.io.IOException.class, failure.getCause());
  }

  @Test
  void repeatedMetadataChecksumSuffixesAreNotFound() {
    MergedMetadataFixture fixture = new MergedMetadataFixture(true);

    for (String suffix : List.of(".sha1.sha1", ".md5.sha256", ".sha512.md5.sha1")) {
      MavenPath path = PARSER.parsePath(fixture.metadata.path() + suffix);
      for (boolean headOnly : new boolean[] {false, true}) {
        assertThrows(RepositoryExceptions.NotFoundException.class,
            () -> fixture.service.get(group(), path, headOnly), suffix);
      }
    }
  }

  /** A group with a hosted member (version 1.0) and a proxy member (version 2.0). */
  private static final class MergedMetadataFixture {
    final MavenPath metadata = PARSER.parsePath("org/acme/demo/maven-metadata.xml");
    final java.util.concurrent.atomic.AtomicReference<byte[]> written =
        new java.util.concurrent.atomic.AtomicReference<>();
    final MavenAssetWriter writer = mock(MavenAssetWriter.class);
    final BlobStorage storage = mock(BlobStorage.class);
    final RepositoryReadPolicy policy = mock(RepositoryReadPolicy.class);
    final AssetMetadataCache cache = new AssetMetadataCache(new InMemorySharedCache(), true, 120, 5);
    final boolean digests;
    final MavenGroupService service;

    MergedMetadataFixture(boolean digests) {
      this.digests = digests;
      var hosted = mock(MavenHostedService.class);
      when(hosted.get(any(), any(), anyBoolean())).thenAnswer(call -> member(call.getArgument(1), "1.0"));
      var proxies = mock(MavenProxyService.class);
      when(proxies.get(any(), any(), anyBoolean())).thenAnswer(call -> member(call.getArgument(1), "2.0"));
      when(writer.writeBytes(any(), any(), anyLong(), eq(metadata), any(), any(), any(), any()))
          .thenAnswer(call -> {
            written.set(call.getArgument(4));
            return new MavenAssetWriter.Stored(
                row().toAssetRecord(), row().toBlobRecord(), new MavenAssetWriter.Digests(
                    expected(HashType.MD5), expected(HashType.SHA1), expected(HashType.SHA256),
                    expected(HashType.SHA512), written.get().length), true, null);
          });
      when(storage.get(any())).thenAnswer(call -> Optional.of(new ByteArrayInputStream(written.get())));
      var registry = mock(BlobStorageRegistry.class);
      when(registry.forBlobStoreId(1L)).thenReturn(storage);
      service = new MavenGroupService(
          hosted, proxies, new EmptyAssetDao(), registry, writer, cache, null, policy, id -> false);
    }

    void cached() throws Exception {
      cache.evict(group().id(), metadata.path());
      warmCache(cache, group().id(), metadata.path(), row());
    }

    private RepositoryResponse member(MavenPath path, String version) {
      if (!path.equals(metadata)) {
        throw new RepositoryExceptions.NotFoundException(path.path());
      }
      return xml(version);
    }

    private CachedAssetMetadata row() throws Exception {
      return snapshot(101L, 1L, metadata.path(), new AssetBlobRecord(
          900L, 1L, "s3://bucket/objects/900", null, "objects/900", null,
          digests ? expected(HashType.SHA1) : null,
          digests ? expected(HashType.SHA256) : null,
          digests ? expected(HashType.MD5) : null,
          written.get().length, "application/xml", "group", null, Instant.EPOCH, Instant.EPOCH,
          digests ? Map.of("sha512", expected(HashType.SHA512)) : Map.of()));
    }

    String expected(HashType type) throws Exception {
      return java.util.HexFormat.of().formatHex(
          java.security.MessageDigest.getInstance(type.javaAlgorithm()).digest(written.get()));
    }
  }

  private static RepositoryResponse xml(String version) {
    byte[] body = ("<metadata><groupId>org.acme</groupId><artifactId>demo</artifactId><versioning>"
        + "<versions><version>" + version + "</version></versions></versioning></metadata>")
        .getBytes(StandardCharsets.UTF_8);
    return RepositoryResponse.ok(new ByteArrayInputStream(body), body.length, "application/xml", null, null);
  }

  private static MavenGroupService uncached(MavenHostedService hosted, MavenProxyService proxy) {
    return new MavenGroupService(hosted, proxy, null, null, null, null, null, null, id -> false);
  }

  private static MavenGroupService service() {
    return uncached(new MissingHostedService(), new FailingProxyService());
  }

  private static MavenPath markerJar() {
    return PARSER.parsePath(
        "org/gradle/kotlin/org.gradle.kotlin.kotlin-dsl.gradle.plugin/4.2.1/"
            + "org.gradle.kotlin.kotlin-dsl.gradle.plugin-4.2.1.jar");
  }

  private static MavenPath gradleModuleMetadata() {
    return PARSER.parsePath(
        "io/sentry/sentry-logback/6.9.1/sentry-logback-6.9.1.module");
  }

  private static RepositoryRuntime group() {
    return group(1, "maven-public", List.of(hosted(), proxy()));
  }

  private static RepositoryRuntime group(long id, String name, List<RepositoryRuntime> members) {
    return new RepositoryRuntime(
        id,
        name,
        RepositoryFormat.MAVEN2,
        RepositoryType.GROUP,
        "maven2-group",
        true,
        1L,
        null,
        "MIXED",
        "PERMISSIVE",
        true,
        null,
        1440,
        1440,
        true,
        null,
        members);
  }

  private static RepositoryRuntime failingOnlyGroup() {
    return new RepositoryRuntime(
        11,
        "maven-public",
        RepositoryFormat.MAVEN2,
        RepositoryType.GROUP,
        "maven2-group",
        true,
        1L,
        null,
        "MIXED",
        "PERMISSIVE",
        true,
        null,
        1440,
        1440,
        true,
        null,
        List.of(proxy()));
  }

  private static RepositoryRuntime hosted() {
    return new RepositoryRuntime(
        2,
        "maven-releases",
        RepositoryFormat.MAVEN2,
        RepositoryType.HOSTED,
        "maven2-hosted",
        true,
        1L,
        null,
        "RELEASE",
        "PERMISSIVE",
        true,
        null,
        1440,
        1440,
        true, null, List.of());
  }

  private static RepositoryRuntime proxy() {
    return proxy(1440, 1440);
  }

  private static RepositoryRuntime proxy(int contentMaxAgeMinutes, int metadataMaxAgeMinutes) {
    return new RepositoryRuntime(
        3,
        "nexus-dev",
        RepositoryFormat.MAVEN2,
        RepositoryType.PROXY,
        "maven2-proxy",
        true,
        1L,
        null,
        "MIXED",
        "PERMISSIVE",
        true,
        "http://127.0.0.1:8080/repository/maven-public/",
        contentMaxAgeMinutes,
        metadataMaxAgeMinutes,
        true, null, List.of());
  }

  private static CachedAssetMetadata snapshot(long assetId, long repositoryId, String path, AssetBlobRecord blob) {
    return snapshot(assetId, repositoryId, path, blob, Instant.now().minusSeconds(60));
  }

  private static CachedAssetMetadata snapshot(
      long assetId,
      long repositoryId,
      String path,
      AssetBlobRecord blob,
      Instant lastUpdatedAt) {
    return snapshot(assetId, repositoryId, path, blob, lastUpdatedAt, Map.of());
  }

  private static CachedAssetMetadata snapshot(
      long assetId,
      long repositoryId,
      String path,
      AssetBlobRecord blob,
      Instant lastUpdatedAt,
      Map<String, Object> attributes) {
    return CachedAssetMetadata.of(new AssetRecord(
        assetId,
        repositoryId,
        null,
        blob.id(),
        RepositoryFormat.MAVEN2,
        path,
        null,
        path.substring(path.lastIndexOf('/') + 1),
        "artifact",
        "application/java-archive",
        blob.size(),
        null,
        lastUpdatedAt,
        attributes),
        blob);
  }

  private static AssetBlobRecord blob(long id) {
    return new AssetBlobRecord(
        id,
        1L,
        "s3://bucket/objects/" + id,
        null,
        "objects/" + id,
        null,
        "sha1-" + id,
        "sha256-" + id,
        "md5-" + id,
        12L,
        "application/java-archive",
        "system",
        null,
        Instant.parse("2026-06-02T00:00:00Z"),
        Instant.parse("2026-06-02T00:00:00Z"),
        Map.of());
  }

  private static void warmCache(
      AssetMetadataCache cache, long repositoryId, String path, CachedAssetMetadata snapshot) {
    cache.find(repositoryId, path,
        () -> Optional.of(new Loaded(snapshot.toAssetRecord(), snapshot.toBlobRecord())));
  }

  private static class EmptyAssetDao extends AssetDaoAdapter {
    EmptyAssetDao() {
      super(null, null);
    }

    @Override
    public Optional<AssetRecord> findAssetByPath(long repositoryId, String path) {
      return Optional.empty();
    }
  }

  private static class CapturingWriter extends MavenAssetWriter {
    private String reference;

    CapturingWriter() {
      super(null, null, null, null, null);
    }

    @Override
    public CachedAssetMetadata referenceCachedAsset(
        RepositoryRuntime runtime,
        MavenPath path,
        CachedAssetMetadata source,
        String createdBy,
        String createdByIp) {
      reference = runtime.name() + ":" + path.path() + ":" + source.repositoryId();
      return source;
    }
  }

  private static class FixedBlobStorageRegistry extends BlobStorageRegistry {
    private final BlobStorage storage;

    FixedBlobStorageRegistry(BlobStorage storage) {
      super(null, java.util.List.of(), false, null, null);
      this.storage = storage;
    }

    @Override
    public BlobStorage forBlobStoreId(long blobStoreId) {
      return storage;
    }
  }

  private static class BytesBlobStorage implements BlobStorage {
    private final byte[] bytes;

    BytesBlobStorage(String body) {
      this.bytes = body.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public BlobReference put(String repository, String logicalPath, InputStream content, long size, String sha256) {
      return null;
    }

    @Override
    public Optional<InputStream> get(BlobReference reference) {
      return Optional.of(new ByteArrayInputStream(bytes));
    }

    @Override
    public boolean exists(BlobReference reference) {
      return true;
    }

    @Override
    public Optional<BlobObjectMetadata> stat(BlobReference reference) {
      return Optional.empty();
    }

    @Override
    public void delete(BlobReference reference) {
    }
  }

  private static class MissingHostedService extends MavenHostedService {
    MissingHostedService() {
      super(null, null, null, null, null, null, false);
    }

    @Override
    public RepositoryResponse get(RepositoryRuntime runtime, MavenPath path, boolean headOnly) {
      throw new RepositoryExceptions.NotFoundException(path.path());
    }
  }

  private static class FailingProxyService extends MavenProxyService {
    FailingProxyService() {
      super(null, null, null, null, null, null, null);
    }

    @Override
    public RepositoryResponse get(RepositoryRuntime runtime, MavenPath path, boolean headOnly) {
      throw new RepositoryExceptions.BadUpstreamException("Upstream timed out");
    }
  }

  private static class SuccessfulProxyService extends MavenProxyService {
    SuccessfulProxyService() {
      super(null, null, null, null, null, null, null);
    }

    @Override
    public RepositoryResponse get(RepositoryRuntime runtime, MavenPath path, boolean headOnly) {
      if (headOnly) {
        return RepositoryResponse.noBody(200, 9, "application/octet-stream", "etag", Instant.EPOCH);
      }
      return RepositoryResponse.ok(
          new ByteArrayInputStream("module-ok".getBytes(StandardCharsets.UTF_8)),
          9,
          "application/octet-stream",
          "etag",
          Instant.EPOCH);
    }
  }
}
