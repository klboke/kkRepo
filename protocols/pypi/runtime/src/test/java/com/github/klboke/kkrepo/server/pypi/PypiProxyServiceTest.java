package com.github.klboke.kkrepo.server.pypi;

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

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ProxyStateDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.protocol.pypi.PypiExceptions;
import com.github.klboke.kkrepo.protocol.pypi.PypiPaths;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import com.github.klboke.kkrepo.server.proxy.PackageIntegrity;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher;
import com.github.klboke.kkrepo.server.runtime.proxy.ProxyNegativeCache;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.proxy.RepositoryOutboundBlock.Blocked;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class PypiProxyServiceTest {
  private static final String WHEEL_SHA256 = "ba59926159d2aa256eb8739b8da7e2b574b960e1202c6d624cbe981cef996c91";
  @Test
  void usesJsonIndexHashForRefreshAndKeepsTheCachedWheelOnMismatch() throws Exception {
    Fixture f = fixture();
    var runtime = runtime(1, 7L);
    String path = "packages/demo/1.0.0/demo-1.0.0.whl";
    var stale = snapshot(path, Instant.EPOCH, Map.of());
    when(f.cache.find(eq(10L), eq(path), any())).thenReturn(Optional.empty(), Optional.of(stale));
    when(f.registry.forBlobStoreId(7L)).thenReturn(f.storage);
    String json = """
        {"files":[{"filename":"demo-1.0.0.whl","url":"../../files/demo-1.0.0.whl",
          "hashes":{"sha256":"%s"}}]}
        """.formatted(WHEEL_SHA256);
    doAnswer(call -> {
      HttpRemoteFetcher.ResultHandler<?> handler = call.getArgument(2);
      boolean index = call.<String>getArgument(1).startsWith("simple/");
      return handler.handle(new HttpRemoteFetcher.Result(200,
          Map.of("Content-Type", index ? "application/vnd.pypi.simple.v1+json" : "application/zip"),
          new ByteArrayInputStream((index ? json : "corrupt").getBytes(StandardCharsets.UTF_8))));
    }).when(f.fetcher).fetchWithBodyRetry(any(), anyString(), any());
    when(f.writer.write(eq(runtime), any(), eq(7L), eq(path), any(), any(), eq("package"),
        any(), any(), any(), any(), any(), eq(false), eq(PackageIntegrity.sha256(WHEEL_SHA256))))
        .thenThrow(PackageIntegrity.InvalidPackage.class);
    var fallback = RepositoryResponse.noBody(200);
    when(f.reader.serveSnapshot(stale, true, path)).thenReturn(fallback);
    assertThrows(PypiExceptions.BadUpstreamException.class, () -> f.service.getPackage(runtime, path, true));
    assertEquals(fallback, f.service.getPackage(runtime, path, true));
    verify(f.assetDao, never()).touchAssetLastUpdated(eq(stale.assetId()), any());
  }

  @Test
  void distributionHashIsSeparateFromSignedUrlsAndDetachedSignatures() {
    var base = java.net.URI.create("https://pypi.example/simple/demo/");
    String href = "../../files/demo.whl?token=abc#sha256=" + WHEEL_SHA256;
    var wheel = PypiProxyService.download(base, href, false);
    assertEquals("https://pypi.example/files/demo.whl?token=abc", wheel.url());
    assertEquals(PackageIntegrity.sha256(WHEEL_SHA256), wheel.digest());
    var signature = PypiProxyService.download(base, href, true);
    assertEquals("https://pypi.example/files/demo.whl.asc?token=abc", signature.url());
    assertNull(signature.digest());
    assertNull(PypiProxyService.download(base, "demo.whl", false).digest());
  }

  @Test
  void manualBlockServesStaleProjectAndPackageWithoutChangingRemoteState() throws Exception {
    var fixture = fixture();
    var runtime = runtime(1, 7L);
    String project = "simple/demo/";
    String packagePath = "packages/demo/1.0.0/demo-1.0.0.whl";
    var staleIndex = snapshot(project, Instant.EPOCH, Map.of());
    var stalePackage = snapshot(packagePath, Instant.EPOCH, Map.of());
    when(fixture.cache.find(eq(runtime.id()), eq(project), any()))
        .thenReturn(Optional.of(staleIndex), Optional.empty());
    when(fixture.cache.find(eq(runtime.id()), eq(packagePath), any()))
        .thenReturn(Optional.of(stalePackage), Optional.of(stalePackage), Optional.empty());
    when(fixture.reader.serveSnapshot(staleIndex, true, project)).thenReturn(RepositoryResponse.noBody(200));
    when(fixture.reader.serveSnapshot(stalePackage, true, packagePath)).thenReturn(RepositoryResponse.noBody(200));
    when(fixture.fetcher.fetchWithBodyRetry(any(), anyString(), any())).thenThrow(new Blocked());

    assertEquals(200, fixture.service.getIndex(runtime, "demo", true).status());
    assertThrows(PypiExceptions.PypiNotFoundException.class,
        () -> fixture.service.getIndex(runtime, "demo", true));
    assertEquals(200, fixture.service.getPackage(runtime, packagePath, true).status());

    doAnswer(invocation -> {
      HttpRemoteFetcher.ResultHandler<?> handler = invocation.getArgument(2);
      return handler.handle(new HttpRemoteFetcher.Result(200, Map.of(),
          new ByteArrayInputStream("""
              <a href="../../files/demo-1.0.0.whl">demo-1.0.0.whl</a>
              """.getBytes(StandardCharsets.UTF_8))));
    }).when(fixture.fetcher).fetchWithBodyRetry(any(), eq(project), any());
    assertEquals(200, fixture.service.getPackage(runtime, packagePath, true).status());
    assertThrows(PypiExceptions.PypiNotFoundException.class,
        () -> fixture.service.getPackage(runtime, packagePath, true));
    verify(fixture.proxyStateDao, never()).recordSuccess(eq(runtime.id()), any());
    verify(fixture.proxyStateDao, never()).recordFailure(eq(runtime.id()), anyLong(), anyString(), any());
  }

  @Test
  void servesFreshCacheAndBlockedStaleFallback() throws Exception {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime(60, 7L);
    CachedAssetMetadata fresh = snapshot("simple/demo/", Instant.now(), Map.of());
    RepositoryResponse expected = RepositoryResponse.noBody(200);
    when(fixture.cache.find(eq(10L), eq("simple/demo/"), any()))
        .thenReturn(Optional.of(fresh));
    when(fixture.reader.serveSnapshot(fresh, true, "simple/demo/")).thenReturn(expected);

    assertSame(expected, fixture.service.getIndex(runtime, "Demo", true));
    verify(fixture.fetcher, never()).fetchWithBodyRetry(any(), anyString(), any());

    CachedAssetMetadata stale = snapshot("simple/demo/", Instant.EPOCH, Map.of());
    when(fixture.cache.find(eq(10L), eq("simple/demo/"), any()))
        .thenReturn(Optional.of(stale));
    when(fixture.proxyStateDao.isBlocked(eq(10L), any())).thenReturn(true);
    when(fixture.reader.serveSnapshot(stale, false, "simple/demo/")).thenReturn(expected);
    assertSame(expected, fixture.service.getIndex(runtime(1, 7L), "demo", false));
  }

  @Test
  void blockedCacheMissLogsStoredUpstreamFailure() throws Exception {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime(1, 7L);
    Instant now = Instant.now();
    when(fixture.cache.find(eq(10L), eq("simple/certifi/"), any()))
        .thenReturn(Optional.empty());
    when(fixture.proxyStateDao.isBlocked(eq(10L), any())).thenReturn(true);
    when(fixture.proxyStateDao.loadState(10L)).thenReturn(Optional.of(
        new ProxyStateDao.ProxyRemoteState(
            10L,
            now.plusSeconds(300),
            4,
            null,
            now,
            "Upstream IO error:\nconnection reset")));
    LogCapture capture = attachAppender();

    try {
      PypiExceptions.BadUpstreamException failure = assertThrows(
          PypiExceptions.BadUpstreamException.class,
          () -> fixture.service.getIndex(runtime, "certifi", false));
      assertTrue(failure.getMessage().contains("Upstream temporarily blocked"));
    } finally {
      detachAppender(capture);
    }

    assertEquals(1, capture.appender().list.size());
    assertEquals(Level.DEBUG, capture.appender().list.get(0).getLevel());
    String message = capture.appender().list.get(0).getFormattedMessage();
    assertTrue(message.contains("repository=pypi"));
    assertTrue(message.contains("path=simple/certifi/"));
    assertTrue(message.contains("failCount=4"));
    assertTrue(message.contains("lastError=Upstream IO error: connection reset"));
    assertFalse(message.contains("\n"));
    verify(fixture.fetcher, never()).fetchWithBodyRetry(any(), anyString(), any());
  }

  @Test
  void blockedCacheMissLogsWhenSharedStateDisappearsConcurrently() {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime(1, 7L);
    when(fixture.cache.find(eq(10L), eq("simple/certifi/"), any()))
        .thenReturn(Optional.empty());
    when(fixture.proxyStateDao.isBlocked(eq(10L), any())).thenReturn(true);
    when(fixture.proxyStateDao.loadState(10L)).thenReturn(Optional.empty());
    LogCapture capture = attachAppender();

    try {
      assertThrows(
          PypiExceptions.BadUpstreamException.class,
          () -> fixture.service.getIndex(runtime, "certifi", false));
    } finally {
      detachAppender(capture);
    }

    assertEquals(1, capture.appender().list.size());
    assertEquals(Level.DEBUG, capture.appender().list.get(0).getLevel());
    assertTrue(capture.appender().list.get(0).getFormattedMessage().contains("state=unavailable"));
  }

  @Test
  void blockedCacheMissDoesNotLoadDiagnosticStateWhenDebugLoggingIsDisabled() {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime(1, 7L);
    when(fixture.cache.find(eq(10L), eq("packages/certifi.whl"), any()))
        .thenReturn(Optional.empty());
    when(fixture.proxyStateDao.isBlocked(eq(10L), any())).thenReturn(true);
    Logger logger = (Logger) LoggerFactory.getLogger(PypiProxyService.class);
    Level priorLevel = logger.getLevel();
    logger.setLevel(Level.INFO);

    try {
      assertThrows(
          PypiExceptions.BadUpstreamException.class,
          () -> fixture.service.getPackage(runtime, "packages/certifi.whl", false));
    } finally {
      logger.setLevel(priorLevel);
    }

    verify(fixture.proxyStateDao, never()).loadState(anyLong());
  }

  @Test
  void rewritesAndCachesRemoteProjectIndex() throws Exception {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime(1, 7L);
    when(fixture.cache.find(eq(10L), eq("simple/demo/"), any()))
        .thenReturn(Optional.empty());
    when(fixture.registry.forBlobStoreId(7L)).thenReturn(fixture.storage);
    respond(fixture.fetcher, new HttpRemoteFetcher.Result(
        200, Map.of("Content-Type", "text/html"),
        new ByteArrayInputStream("""
            <html><body>
            <a href="../../files/demo-1.0.0.whl#sha256=abc"
               data-requires-python="&gt;=3.11">demo-1.0.0.whl</a>
            </body></html>
            """.getBytes(StandardCharsets.UTF_8))));
    AtomicReference<String> written = new AtomicReference<>();
    doAnswer(invocation -> {
      written.set(new String(
          ((java.io.InputStream) invocation.getArgument(4)).readAllBytes(),
          StandardCharsets.UTF_8));
      return stored("simple/demo/", "text/html");
    }).when(fixture.writer).write(
        eq(runtime), eq(fixture.storage), eq(7L), eq("simple/demo/"), any(),
        eq("text/html"), eq("index"), eq(null), any(), any(),
        eq("proxy"), isNull(), eq(false));

    RepositoryResponse response = fixture.service.getIndex(runtime, "Demo", true);

    assertEquals(200, response.status());
    assertTrue(written.get().contains("../../packages/demo/1.0.0/demo-1.0.0.whl#sha256=abc"));
    assertTrue(written.get().contains("data-requires-python=\"&gt;=3.11\""));
    verify(fixture.proxyStateDao).recordSuccess(eq(10L), any());
    verify(fixture.negativeCache).invalidate(runtime, "simple/demo/");
  }

  @Test
  void emptyRemoteIndexPathFetchesProjectFromUpstreamRoot() throws Exception {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime(1, 7L);
    when(fixture.settings.get(runtime))
        .thenReturn(new PypiRepositorySettings.Settings(""));
    when(fixture.cache.find(eq(10L), eq("simple/torch/"), any()))
        .thenReturn(Optional.empty());
    AtomicReference<String> upstreamUrl = new AtomicReference<>();
    doAnswer(invocation -> {
      HttpRemoteFetcher.Request request = invocation.getArgument(0);
      upstreamUrl.set(request.url());
      @SuppressWarnings("unchecked")
      HttpRemoteFetcher.ResultHandler<RepositoryResponse> handler = invocation.getArgument(2);
      return handler.handle(new HttpRemoteFetcher.Result(
          404, Map.of(), new ByteArrayInputStream(new byte[0])));
    }).when(fixture.fetcher).fetchWithBodyRetry(any(), anyString(), any());

    assertThrows(PypiExceptions.PypiNotFoundException.class,
        () -> fixture.service.getIndex(runtime, "torch", false));

    assertEquals("https://pypi.example.test/torch/", upstreamUrl.get());
    verify(fixture.negativeCache).rememberNotFound(eq(runtime), eq("simple/torch/"), any());
  }

  @Test
  void emptyRemoteIndexPathResolvesCrossHostPackageLinks() throws Exception {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime(1, 7L);
    String packagePath = "packages/torch/2.7.0/torch-2.7.0.whl";
    when(fixture.settings.get(runtime))
        .thenReturn(new PypiRepositorySettings.Settings(""));
    when(fixture.cache.find(eq(10L), eq(packagePath), any())).thenReturn(Optional.empty());
    when(fixture.registry.forBlobStoreId(7L)).thenReturn(fixture.storage);
    AtomicReference<String> projectIndexUrl = new AtomicReference<>();
    AtomicReference<String> packageUrl = new AtomicReference<>();
    doAnswer(invocation -> {
      HttpRemoteFetcher.Request request = invocation.getArgument(0);
      String path = invocation.getArgument(1);
      @SuppressWarnings("unchecked")
      HttpRemoteFetcher.ResultHandler<RepositoryResponse> handler = invocation.getArgument(2);
      if (path.startsWith("simple/")) {
        projectIndexUrl.set(request.url());
        return handler.handle(new HttpRemoteFetcher.Result(
            200, Map.of(),
            new ByteArrayInputStream("""
                <a href="https://download-r2.pytorch.org/whl/cpu/torch-2.7.0.whl#sha256=%s">
                  torch-2.7.0.whl
                </a>
                """.formatted(WHEEL_SHA256).getBytes(StandardCharsets.UTF_8))));
      }
      packageUrl.set(request.url());
      return handler.handle(new HttpRemoteFetcher.Result(
          200, Map.of("Content-Type", "application/zip"),
          new ByteArrayInputStream("wheel".getBytes(StandardCharsets.UTF_8))));
    }).when(fixture.fetcher).fetchWithBodyRetry(any(), anyString(), any());
    when(fixture.writer.write(
        eq(runtime), eq(fixture.storage), eq(7L), eq(packagePath), any(),
        eq("application/zip"), eq("package"), any(), any(), any(),
        eq("proxy"), isNull(), eq(false), eq(PackageIntegrity.sha256(WHEEL_SHA256))))
        .thenReturn(stored(packagePath, "application/zip"));

    assertEquals(200, fixture.service.getPackage(runtime, packagePath, true).status());
    assertEquals("https://pypi.example.test/torch/", projectIndexUrl.get());
    assertEquals(
        "https://download-r2.pytorch.org/whl/cpu/torch-2.7.0.whl", packageUrl.get());
  }

  @Test
  void resolvesPackageUrlFromRemoteIndexAndCachesPackage() throws Exception {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime(1, 7L);
    String packagePath = "packages/demo/1.0.0/demo-1.0.0.whl";
    when(fixture.cache.find(eq(10L), eq(packagePath), any())).thenReturn(Optional.empty());
    when(fixture.registry.forBlobStoreId(7L)).thenReturn(fixture.storage);
    AtomicReference<String> packageUrl = new AtomicReference<>();
    doAnswer(invocation -> {
      HttpRemoteFetcher.Request request = invocation.getArgument(0);
      String path = invocation.getArgument(1);
      @SuppressWarnings("unchecked")
      HttpRemoteFetcher.ResultHandler<RepositoryResponse> handler = invocation.getArgument(2);
      if (path.startsWith("simple/")) {
        return handler.handle(new HttpRemoteFetcher.Result(
            200, Map.of(),
            new ByteArrayInputStream("""
                <a href="../../files/demo-1.0.0.whl#sha256=%s">demo-1.0.0.whl</a>
                """.formatted(WHEEL_SHA256).getBytes(StandardCharsets.UTF_8))));
      }
      packageUrl.set(request.url());
      return handler.handle(new HttpRemoteFetcher.Result(
          200, Map.of("Content-Type", "application/zip", "ETag", "\"wheel\""),
          new ByteArrayInputStream("wheel".getBytes(StandardCharsets.UTF_8))));
    }).when(fixture.fetcher).fetchWithBodyRetry(any(), anyString(), any());
    when(fixture.writer.write(
        eq(runtime), eq(fixture.storage), eq(7L), eq(packagePath), any(),
        eq("application/zip"), eq("package"), any(), any(), any(),
        eq("proxy"), isNull(), eq(false), eq(PackageIntegrity.sha256(WHEEL_SHA256))))
        .thenReturn(stored(packagePath, "application/zip"));

    assertEquals(200, fixture.service.getPackage(runtime, packagePath, true).status());
    assertEquals("https://pypi.example.test/files/demo-1.0.0.whl", packageUrl.get());
    verify(fixture.reader).beforeRead(1L, 2L, 10L);
    verify(fixture.writer).write(
        eq(runtime), eq(fixture.storage), eq(7L), eq(packagePath), any(),
        eq("application/zip"), eq("package"),
        eq(new PypiAssetWriter.PackageCoordinate("demo", "demo", "1.0.0", null)),
        any(), eq(Map.of("remoteEtag", "wheel")),
        eq("proxy"), isNull(), eq(false), eq(PackageIntegrity.sha256(WHEEL_SHA256)));
  }

  @Test
  void handlesNotModifiedMissAndUpstreamFailure() throws Exception {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime(1, 7L);
    CachedAssetMetadata stale = snapshot("simple/", Instant.EPOCH, Map.of());
    RepositoryResponse expected = RepositoryResponse.noBody(200);
    when(fixture.cache.find(eq(10L), eq("simple/"), any())).thenReturn(Optional.of(stale));
    when(fixture.reader.serveSnapshot(stale, true, "simple/")).thenReturn(expected);
    respond(fixture.fetcher, new HttpRemoteFetcher.Result(
        304, Map.of(), new ByteArrayInputStream(new byte[0])));

    assertSame(expected, fixture.service.getRootIndex(runtime, true));
    verify(fixture.assetDao).touchAssetLastUpdated(eq(1L), any());
    verify(fixture.cache).touchVerified(eq(10L), eq("simple/"), any(), eq(null));

    Fixture missing = fixture();
    when(missing.cache.find(eq(10L), eq("simple/demo/"), any()))
        .thenReturn(Optional.empty());
    respond(missing.fetcher, new HttpRemoteFetcher.Result(
        404, Map.of(), new ByteArrayInputStream(new byte[0])));
    assertThrows(PypiExceptions.PypiNotFoundException.class,
        () -> missing.service.getIndex(runtime, "demo", false));
    verify(missing.negativeCache).rememberNotFound(eq(runtime), eq("simple/demo/"), any());

    Fixture failed = fixture();
    when(failed.cache.find(eq(10L), eq("simple/"), any())).thenReturn(Optional.empty());
    respond(failed.fetcher, new HttpRemoteFetcher.Result(
        503, Map.of(), new ByteArrayInputStream(new byte[0])));
    assertThrows(PypiExceptions.BadUpstreamException.class,
        () -> failed.service.getRootIndex(runtime, false));
    verify(failed.proxyStateDao).recordFailure(eq(10L), eq(30L), anyString(), any());
  }

  @Test
  void validatesRuntimeNegativeCacheAndBlobStore() throws Exception {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime(1, 7L);
    when(fixture.cache.find(eq(10L), eq("simple/demo/"), any()))
        .thenReturn(Optional.empty());
    when(fixture.negativeCache.isNotFoundCached(runtime, "simple/demo/")).thenReturn(true);
    assertThrows(PypiExceptions.PypiNotFoundException.class,
        () -> fixture.service.getIndex(runtime, "demo", false));
    assertThrows(IllegalStateException.class,
        () -> fixture.service.getIndex(
            new RepositoryRuntime(
                10L, "pypi", RepositoryFormat.PYPI, RepositoryType.HOSTED, "pypi", true, 7L,
                "ALLOW", null, null, true, null, 1, 1, true, null, List.of()),
            "demo", false));

    Fixture noStore = fixture();
    when(noStore.cache.find(eq(10L), eq("simple/"), any())).thenReturn(Optional.empty());
    respond(noStore.fetcher, new HttpRemoteFetcher.Result(
        200, Map.of(),
        new ByteArrayInputStream("<a href=\"demo/\">demo</a>".getBytes(StandardCharsets.UTF_8))));
    assertThrows(IllegalStateException.class,
        () -> noStore.service.getRootIndex(runtime(1, null), false));
  }

  private static void respond(HttpRemoteFetcher fetcher, HttpRemoteFetcher.Result result)
      throws IOException {
    doAnswer(invocation -> {
      @SuppressWarnings("unchecked")
      HttpRemoteFetcher.ResultHandler<RepositoryResponse> handler = invocation.getArgument(2);
      return handler.handle(result);
    }).when(fetcher).fetchWithBodyRetry(any(), anyString(), any());
  }

  private static LogCapture attachAppender() {
    Logger logger = (Logger) LoggerFactory.getLogger(PypiProxyService.class);
    Level priorLevel = logger.getLevel();
    logger.setLevel(Level.DEBUG);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    return new LogCapture(logger, priorLevel, appender);
  }

  private static void detachAppender(LogCapture capture) {
    capture.logger().detachAppender(capture.appender());
    capture.logger().setLevel(capture.priorLevel());
  }

  private record LogCapture(Logger logger, Level priorLevel, ListAppender<ILoggingEvent> appender) {}

  private static Fixture fixture() {
    AssetDao assetDao = mock(AssetDao.class);
    BlobStorageRegistry registry = mock(BlobStorageRegistry.class);
    PypiAssetWriter writer = mock(PypiAssetWriter.class);
    PypiAssetReader reader = mock(PypiAssetReader.class);
    ProxyStateDao proxyStateDao = mock(ProxyStateDao.class);
    HttpRemoteFetcher fetcher = mock(HttpRemoteFetcher.class);
    ProxyNegativeCache negativeCache = mock(ProxyNegativeCache.class);
    AssetMetadataCache cache = mock(AssetMetadataCache.class);
    PypiRepositorySettings settings = mock(PypiRepositorySettings.class);
    BlobStorage storage = mock(BlobStorage.class);
    when(settings.get(any())).thenReturn(new PypiRepositorySettings.Settings("/simple"));
    return new Fixture(
        assetDao, registry, writer, reader, proxyStateDao, fetcher, negativeCache, cache, settings,
        storage, new PypiProxyService(
            assetDao, registry, writer, reader, proxyStateDao, fetcher, negativeCache, cache, null,
            settings));
  }

  private static RepositoryRuntime runtime(int maxAgeMinutes, Long blobStoreId) {
    return new RepositoryRuntime(
        10L, "pypi", RepositoryFormat.PYPI, RepositoryType.PROXY, "pypi", true, blobStoreId,
        null, null, null, true, "https://pypi.example.test/",
        maxAgeMinutes, maxAgeMinutes, true, null, List.of());
  }

  private static CachedAssetMetadata snapshot(
      String path, Instant updatedAt, Map<String, Object> attributes) {
    AssetRecord asset = new AssetRecord(
        1L, 10L, null, 2L, RepositoryFormat.PYPI, path, null,
        PypiPaths.fileName(path), path.startsWith("simple/") ? "index" : "package",
        path.startsWith("simple/") ? "text/html" : "application/zip",
        5L, null, updatedAt, attributes);
    return CachedAssetMetadata.of(asset, blob());
  }

  private static PypiAssetWriter.Stored stored(String path, String contentType) {
    AssetRecord asset = new AssetRecord(
        1L, 10L, null, 2L, RepositoryFormat.PYPI, path, null,
        PypiPaths.fileName(path), path.startsWith("simple/") ? "index" : "package",
        contentType, 5L, null, Instant.now(), Map.of());
    return new PypiAssetWriter.Stored(
        asset, blob(), new PypiAssetWriter.Digests("md5", "sha1", "sha256", "sha512", 5L),
        true, null);
  }

  private static AssetBlobRecord blob() {
    return new AssetBlobRecord(
        2L, 7L, "blob://bucket/object", null, "object", null,
        "sha1", "sha256", "md5", 5L, "application/octet-stream",
        "proxy", "upstream", Instant.EPOCH, Instant.EPOCH, Map.of());
  }

  private record Fixture(
      AssetDao assetDao,
      BlobStorageRegistry registry,
      PypiAssetWriter writer,
      PypiAssetReader reader,
      ProxyStateDao proxyStateDao,
      HttpRemoteFetcher fetcher,
      ProxyNegativeCache negativeCache,
      AssetMetadataCache cache,
      PypiRepositorySettings settings,
      BlobStorage storage,
      PypiProxyService service) {
  }
}
