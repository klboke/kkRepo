package com.github.klboke.kkrepo.server.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.BlobObjectMetadata;
import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.core.http.UriPathDecoder;
import com.github.klboke.kkrepo.persistence.jdbc.api.BrowseNodeDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ProxyStateDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPath;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPathParser;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import com.github.klboke.kkrepo.server.cache.NexusCacheType;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheController;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheInfo;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher;
import com.github.klboke.kkrepo.server.runtime.proxy.ProxyNegativeCache;
import com.github.klboke.kkrepo.server.support.InMemorySharedCache;
import com.github.klboke.kkrepo.server.support.InMemoryVersionWatermark;
import com.github.klboke.kkrepo.server.support.dao.AssetDaoAdapter;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Upgrade from releases that did not decode Maven paths: their proxies stored the upstream file
 * {@code 1.0+b.7} under the path {@code 1.0%2Bb.7}, which now names another upstream file.
 */
class MavenLiteralPercentCacheTest {
  private static final String REMOTE = "http://127.0.0.1:8080/repository/maven-public";
  private static final String JAR = "com/acme/demo/1.0%2Bb.7/demo-1.0%2Bb.7.jar";
  private static final String METADATA = "com/acme/demo%2Bx/maven-metadata.xml";
  private static final Instant LONG_AGO = Instant.parse("2020-01-01T00:00:00Z");

  private final RepositoryRuntime hosted = runtime(2, RepositoryType.HOSTED, List.of());
  private final RepositoryRuntime proxy = runtime(3, RepositoryType.PROXY, List.of());
  private final RepositoryRuntime group = runtime(1, RepositoryType.GROUP, List.of(proxy, hosted));
  private final RepositoryRuntime outer = runtime(4, RepositoryType.GROUP, List.of(group));

  private final Assets assets = new Assets();
  private final Upstream upstream = new Upstream();
  private final ProxyStateDao proxyState = mock(ProxyStateDao.class);
  private final ProxyNegativeCache negativeCache =
      new ProxyNegativeCache(new InMemorySharedCache(), true, 1440);
  private final NexusLikeCacheController cacheController =
      new NexusLikeCacheController(new InMemoryVersionWatermark(), 60);
  private final MavenProxyService proxies;
  private final MavenGroupService groups;

  MavenLiteralPercentCacheTest() {
    AssetMetadataCache metadataCache = new AssetMetadataCache(new InMemorySharedCache(), false, 0, 0);
    @SuppressWarnings("unchecked")
    ObjectProvider<NexusLikeCacheController> controllers = mock(ObjectProvider.class);
    when(controllers.getIfAvailable()).thenReturn(cacheController);
    MavenAssetWriter writer = new MavenAssetWriter(
        assets, mock(ComponentDao.class), mock(BrowseNodeDao.class), metadataCache, null, controllers, null);
    BlobStorageRegistry storage = mock(BlobStorageRegistry.class);
    when(storage.forBlobStoreId(1L)).thenReturn(assets.storage);
    proxies = new MavenProxyService(
        assets, storage, writer, proxyState, upstream, negativeCache, metadataCache, cacheController);
    groups = new MavenGroupService(
        new MavenHostedService(assets, storage, writer, null, null, metadataCache, false),
        proxies, assets, storage, writer, metadataCache, cacheController, null, id -> false);
  }

  // ---- proxy ---------------------------------------------------------------------------------

  @ParameterizedTest
  @ValueSource(strings = {JAR, JAR + ".sha1", JAR + ".asc", METADATA, METADATA + ".sha1"})
  void freshLegacyEntryIsFetchedAgainAndThenCached(String path) throws Exception {
    legacyEntry(proxy, path, "plus file", Instant.now());
    upstream.serve(path.replace("%2B", "+"), "plus file").serve(path, "percent file!");

    assertEquals("percent file!".length(), proxies.get(proxy, path(path), true).contentLength());
    assertEquals("percent file!", body(proxies.get(proxy, path(path), false)));
    assertEquals(2, upstream.requests.size());
    upstream.requests.forEach(MavenLiteralPercentCacheTest::assertUnconditional);

    assertEquals("percent file!", body(proxies.get(proxy, path(path), false)));
    assertEquals(2, upstream.requests.size());
  }

  @Test
  void staleLegacyEntryIsNeitherRevalidatedNorAFallback() {
    legacyEntry(proxy, JAR, "plus file", LONG_AGO);
    upstream.serve(JAR.replace("%2B", "+"), "plus file");

    upstream.failure = 503;
    assertThrows(RepositoryExceptions.BadUpstreamException.class, () -> proxies.get(proxy, path(JAR), false));
    upstream.failure = 0;
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> proxies.get(proxy, path(JAR), false));
    assertEquals(2, upstream.requests.size());
    upstream.requests.forEach(MavenLiteralPercentCacheTest::assertUnconditional);

    when(proxyState.isBlocked(eq(proxy.id()), any()))
        .thenReturn(true);
    negativeCache.invalidateRepository(proxy.id());
    assertThrows(RepositoryExceptions.BadUpstreamException.class, () -> proxies.get(proxy, path(JAR), false));
  }

  @Test
  void entryFetchedByItsOwnNameIsRevalidatedAndServedStale() throws Exception {
    legacyEntry(proxy, JAR, "plus file", LONG_AGO);
    upstream.serve(JAR, "percent file!");
    body(proxies.get(proxy, path(JAR), false));
    assertUnconditional(upstream.requests.getFirst());

    for (int refresh = 0; refresh < 2; refresh++) {
      assets.age(proxy, JAR);
      assertEquals("percent file!", body(proxies.get(proxy, path(JAR), false)));
      assertEquals(Upstream.etag("percent file!"), upstream.requests.getLast().etag());
      assertEquals(304, upstream.lastStatus);
    }
    assets.age(proxy, JAR);
    upstream.files.clear();
    assertEquals("percent file!", body(proxies.get(proxy, path(JAR), false)));
    assertEquals(404, upstream.lastStatus);
  }

  @Test
  void entryRewrittenByAnOlderReplicaIsFetchedAgain() throws Exception {
    upstream.serve(JAR, "percent file!");
    body(proxies.get(proxy, path(JAR), false));
    // An older replica asks the upstream for `+` and keeps every asset attribute it finds.
    AssetRecord current = assets.findAssetByPath(proxy.id(), JAR).orElseThrow();
    assets.store(proxy, JAR, "plus file", Instant.now(), current.attributes());

    assertEquals("percent file!", body(proxies.get(proxy, path(JAR), false)));
  }

  @Test
  void entryImportedFromANexusProxyIsFetchedAgain() throws Exception {
    // A Nexus 3.70.1 proxy also requests `%2B` upstream for this path and stores the `+` file under it.
    assets.store(proxy, JAR, "plus file", Instant.now(), Map.of("source", "nexus-repository-data-migration"));
    upstream.serve(JAR, "percent file!");

    assertEquals("percent file!", body(proxies.get(proxy, path(JAR), false)));
  }

  @Test
  void notFoundRememberedForThePlusFileDoesNotHideTheOther() throws Exception {
    negativeCache.rememberNotFound(proxy, JAR, negativeCache.captureToken(proxy));
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> proxies.get(proxy, path(JAR), false));
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> proxies.get(proxy, path(JAR), false));
    assertEquals(1, upstream.requests.size());

    negativeCache.invalidateRepository(proxy.id());
    negativeCache.rememberNotFound(proxy, JAR, negativeCache.captureToken(proxy));
    upstream.serve(JAR, "percent file!");
    assertEquals("percent file!", body(proxies.get(proxy, path(JAR), false)));
  }

  @ParameterizedTest
  @ValueSource(strings = {"1.0+b.7", "1.0", "1.0%zz", "1.0%"})
  void entriesWithoutAnEscapeStayCached(String version) throws Exception {
    String path = "com/acme/demo/" + version + "/demo-" + version + ".jar";
    legacyEntry(proxy, path, "cached", Instant.now());

    assertEquals("cached", body(proxies.get(proxy, path(path), false)));
    assertEquals(0, upstream.requests.size());
  }

  // ---- group ---------------------------------------------------------------------------------

  @ParameterizedTest
  @ValueSource(strings = {JAR, JAR + ".sha1"})
  void freshLegacyGroupEntryIsReplacedByTheMemberFile(String path) throws Exception {
    legacyEntry(proxy, path, "plus file", Instant.now());
    assets.reference(group, path, proxy);
    assets.reference(outer, path, group);
    upstream.serve(path, "percent file!");

    // HEAD caches nothing, so it must not promote the legacy member entry either.
    assertEquals("percent file!".length(), groups.get(outer, path(path), true).contentLength());
    assertEquals("percent file!", body(groups.get(outer, path(path), false)));
    assertEquals("percent file!", body(groups.get(group, path(path), false)));
    assertEquals(2, upstream.requests.size());
  }

  @Test
  void groupServesItsOwnEntryAgainOnceRefreshed() throws Exception {
    legacyEntry(proxy, JAR, "plus file", Instant.now());
    assets.reference(group, JAR, proxy);
    upstream.serve(JAR, "percent file!");
    body(groups.get(group, path(JAR), false));

    assets.rows.remove(Assets.key(proxy, JAR));
    upstream.files.clear();
    assertEquals("percent file!", body(groups.get(group, path(JAR), false)));
    assertEquals(1, upstream.requests.size());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void legacyGroupEntryIsNotAFallbackWhenTheUpstreamLacksTheFile(boolean stale) {
    legacyEntry(proxy, JAR, "plus file", stale ? LONG_AGO : Instant.now());
    assets.reference(group, JAR, proxy);
    upstream.serve(JAR.replace("%2B", "+"), "plus file");

    assertThrows(RepositoryExceptions.NotFoundException.class, () -> groups.get(group, path(JAR), false));
    assertUnconditional(upstream.requests.getFirst());
  }

  @Test
  void groupKeepsServingHostedFilesWithALiteralEscape() throws Exception {
    AssetRecord stored = assets.store(hosted, JAR, "hosted file", Instant.now(), Map.of());
    assets.reference(group, JAR, hosted);

    for (int read = 0; read < 2; read++) {
      assertEquals("hosted file", body(groups.get(group, path(JAR), false)));
    }
    assertEquals(1, upstream.requests.size());
    assertEquals(stored, assets.findAssetByPath(hosted.id(), JAR).orElseThrow());
  }

  @Test
  void legacyGroupMetadataIsMergedAgain() throws Exception {
    legacyEntry(proxy, METADATA, metadata("plus"), Instant.now());
    legacyEntry(group, METADATA, metadata("plus"), Instant.now());
    upstream.serve(METADATA, metadata("percent"));

    for (int read = 0; read < 2; read++) {
      String merged = body(groups.get(group, path(METADATA), false));
      assertEquals(true, merged.contains("<version>percent</version>"), merged);
      assertEquals(false, merged.contains("<version>plus</version>"), merged);
    }
    assertEquals(1, upstream.requests.size());
  }

  // ---------------------------------------------------------------------------------------------

  private void legacyEntry(RepositoryRuntime repository, String path, String body, Instant updated) {
    legacyEntry(repository, path, body, updated, Map.of());
  }

  private void legacyEntry(
      RepositoryRuntime repository, String path, String body, Instant updated, Map<String, Object> attributes) {
    NexusCacheType type = path.contains("maven-metadata.xml") ? NexusCacheType.METADATA : NexusCacheType.CONTENT;
    assets.store(repository, path, body, updated, NexusLikeCacheInfo.applyToAttributes(
        attributes, cacheController.current(repository.id(), type, updated)));
  }

  private static void assertUnconditional(HttpRemoteFetcher.Request request) {
    assertNull(request.etag());
    assertNull(request.lastModified());
  }

  private static String metadata(String version) {
    return "<metadata><groupId>com.acme</groupId><artifactId>demo%2Bx</artifactId><versioning><versions><version>"
        + version + "</version></versions></versioning></metadata>";
  }

  private static MavenPath path(String path) {
    return new MavenPathParser().parsePath(path);
  }

  private static String body(RepositoryResponse response) throws IOException {
    try (InputStream body = response.body()) {
      return new String(body.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static RepositoryRuntime runtime(long id, RepositoryType type, List<RepositoryRuntime> members) {
    return new RepositoryRuntime(
        id, "maven-" + id, RepositoryFormat.MAVEN2, type, "maven2-" + type.name().toLowerCase(), true, 1L, null,
        "MIXED", "PERMISSIVE", true, type == RepositoryType.PROXY ? REMOTE : null, 1440, 1440, true, null, members);
  }

  /** Decodes the request path once, as an HTTP server does, and honours {@code If-None-Match}. */
  private static final class Upstream extends HttpRemoteFetcher {
    private final Map<String, String> files = new HashMap<>();
    private final List<Request> requests = new ArrayList<>();
    private int failure;
    private int lastStatus;

    Upstream() {
      super(null);
    }

    Upstream serve(String path, String body) {
      files.put(path, body);
      return this;
    }

    static String etag(String body) {
      return "etag-" + body.hashCode();
    }

    @Override
    public Result fetch(Request request) {
      requests.add(request);
      String body = files.get(UriPathDecoder.decodePath(
          URI.create(request.url()).getRawPath().substring(URI.create(REMOTE).getRawPath().length() + 1)));
      lastStatus = failure != 0 ? failure
          : body == null ? 404 : etag(body).equals(request.etag()) ? 304 : 200;
      byte[] bytes = lastStatus == 200 ? body.getBytes(StandardCharsets.UTF_8) : new byte[0];
      return new Result(lastStatus,
          lastStatus == 200
              ? Map.of("Content-Length", String.valueOf(bytes.length), "ETag", '"' + etag(body) + '"')
              : Map.of(),
          request.headOnly() ? InputStream.nullInputStream() : new ByteArrayInputStream(bytes));
    }
  }

  /** Asset and blob rows in memory; attributes make the JSON round trip of the real tables. */
  private static final class Assets extends AssetDaoAdapter {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Map<String, AssetRecord> rows = new HashMap<>();
    private final Map<Long, AssetBlobRecord> blobs = new HashMap<>();
    private final Map<String, byte[]> objects = new HashMap<>();
    private long ids = 100;

    private final BlobStorage storage = new BlobStorage() {
      @Override
      public BlobReference put(String repository, String path, InputStream content, long size, String sha256) {
        try {
          objects.put(sha256, content.readAllBytes());
        } catch (IOException e) {
          throw new AssertionError(e);
        }
        return new BlobReference("bucket", sha256, sha256, size);
      }

      @Override
      public Optional<InputStream> get(BlobReference reference) {
        return Optional.ofNullable(objects.get(reference.objectKey())).map(ByteArrayInputStream::new);
      }

      @Override
      public boolean exists(BlobReference reference) {
        return objects.containsKey(reference.objectKey());
      }

      @Override
      public Optional<BlobObjectMetadata> stat(BlobReference reference) {
        return Optional.empty();
      }

      @Override
      public void delete(BlobReference reference) {
      }
    };

    static String key(RepositoryRuntime repository, String path) {
      return repository.id() + ":" + path;
    }

    /** A row as written by an earlier release, with the validators of the file it fetched. */
    AssetRecord store(
        RepositoryRuntime repository, String path, String body, Instant updated, Map<String, Object> attributes) {
      byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
      objects.put(body, bytes);
      AssetBlobRecord blob = insertBlobOrFindExisting(new AssetBlobRecord(
          null, 1L, "s3://bucket/" + body, null, body, null, "sha1", "sha256-" + body, "md5", (long) bytes.length,
          "application/octet-stream", "proxy", null, updated, updated,
          Map.of("remoteEtag", Upstream.etag(body), "remoteLastModified", LONG_AGO.toString())));
      return put(repository, path, blob, updated, attributes);
    }

    void reference(RepositoryRuntime group, String path, RepositoryRuntime member) {
      AssetRecord source = findAssetByPath(member.id(), path).orElseThrow();
      Map<String, Object> attributes = MavenAssetWriter.groupCacheSourceAttributes(
          CachedAssetMetadata.of(source, blobs.get(source.assetBlobId())));
      attributes.put("cache", NexusLikeCacheInfo.applyToAttributes(Map.of(), new NexusLikeCacheInfo(
          source.lastUpdatedAt(), "0", NexusCacheType.CONTENT)).get("cache"));
      put(group, path, blobs.get(source.assetBlobId()), source.lastUpdatedAt(), attributes);
    }

    void age(RepositoryRuntime repository, String path) {
      AssetRecord row = findAssetByPath(repository.id(), path).orElseThrow();
      @SuppressWarnings("unchecked")
      Map<String, Object> cache = new HashMap<>((Map<String, Object>) row.attributes().get("cache"));
      cache.put("last_verified", LONG_AGO.toString());
      Map<String, Object> attributes = new HashMap<>(row.attributes());
      attributes.put("cache", cache);
      put(repository, path, blobs.get(row.assetBlobId()), LONG_AGO, attributes);
    }

    private AssetRecord put(
        RepositoryRuntime repository, String path, AssetBlobRecord blob, Instant updated,
        Map<String, Object> attributes) {
      AssetRecord row = new AssetRecord(
          ids++, repository.id(), null, blob.id(), RepositoryFormat.MAVEN2, path, null,
          path.substring(path.lastIndexOf('/') + 1), "artifact", "application/octet-stream", blob.size(), null,
          updated, json(attributes));
      rows.put(key(repository, path), row);
      return row;
    }

    private static Map<String, Object> json(Map<String, Object> attributes) {
      try {
        return JSON.readValue(JSON.writeValueAsBytes(attributes), new TypeReference<>() {});
      } catch (IOException e) {
        throw new AssertionError(e);
      }
    }

    @Override
    public Optional<AssetRecord> findAssetById(long id) {
      return rows.values().stream().filter(row -> row.id() == id).findFirst();
    }

    @Override
    public Optional<AssetRecord> findAssetByPath(long repositoryId, String path) {
      return Optional.ofNullable(rows.get(repositoryId + ":" + path));
    }

    @Override
    public Optional<AssetBlobRecord> findBlobById(long id) {
      return Optional.ofNullable(blobs.get(id));
    }

    @Override
    public long insertBlob(AssetBlobRecord blob) {
      long id = ids++;
      blobs.put(id, blob.withId(id));
      return id;
    }

    @Override
    public Optional<AssetBlobRecord> findReusableBlobBySha256(long blobStoreId, String sha256, long size) {
      return blobs.values().stream().filter(blob -> blob.sha256().equals(sha256)).findFirst();
    }

    @Override
    public Optional<AssetBlobRecord> recoverDeletedBlobBySha256(long blobStoreId, String sha256, long size) {
      return findReusableBlobBySha256(blobStoreId, sha256, size);
    }

    @Override
    public boolean hasLiveBlobForObjectKeyHash(long blobStoreId, byte[] hash) {
      return true;
    }

    @Override
    public int updateBlobAttributes(long id, Map<String, Object> attributes) {
      blobs.computeIfPresent(id, (ignored, blob) -> blob.withAttributes(attributes));
      return 1;
    }

    @Override
    public int markBlobDeletedIfUnreferenced(long id, String reason) {
      return 0;
    }

    @Override
    public OptionalLong tryInsertAsset(AssetRecord row) {
      long id = ids++;
      rows.put(row.repositoryId() + ":" + row.path(), with(row, id, row.assetBlobId(), row.size(),
          row.lastUpdatedAt(), row.attributes()));
      return OptionalLong.of(id);
    }

    @Override
    public int updateAssetBlobBindingAndMetadata(long id, Long componentId, long blobId, String kind,
        String contentType, long size, Instant updated, Map<String, Object> attributes) {
      rows.replaceAll((key, row) -> row.id() == id ? with(row, id, blobId, size, updated, attributes) : row);
      return 1;
    }

    @Override
    public int touchAssetLastUpdatedAndAttributes(long id, Instant updated, Map<String, Object> attributes) {
      rows.replaceAll((key, row) ->
          row.id() == id ? with(row, id, row.assetBlobId(), row.size(), updated, attributes) : row);
      return 1;
    }

    private static AssetRecord with(
        AssetRecord row, long id, Long blobId, Long size, Instant updated, Map<String, Object> attributes) {
      return new AssetRecord(id, row.repositoryId(), row.componentId(), blobId, row.format(), row.path(),
          row.pathHash(), row.name(), row.kind(), row.contentType(), size, null, updated, json(attributes));
    }
  }
}
