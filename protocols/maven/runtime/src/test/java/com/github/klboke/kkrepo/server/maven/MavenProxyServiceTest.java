package com.github.klboke.kkrepo.server.maven;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.proxy.CapturingFetcher;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher;
import com.github.klboke.kkrepo.server.runtime.proxy.ProxyNegativeCache;
import com.github.klboke.kkrepo.server.runtime.proxy.UpstreamBodyReadException;
import com.github.klboke.kkrepo.core.BlobObjectMetadata;
import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.core.http.UriPathDecoder;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ProxyStateDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPath;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPathParser;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxyConfig;
import com.github.klboke.kkrepo.server.runtime.proxy.ProxiedHttpClientFactory;
import com.github.klboke.kkrepo.server.runtime.proxy.RepositoryOutboundBlock;
import com.github.klboke.kkrepo.server.runtime.security.OutboundRequestPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryReadPolicy;
import com.github.klboke.kkrepo.server.support.InMemorySharedCache;
import com.github.klboke.kkrepo.server.support.dao.AssetDaoAdapter;
import com.github.klboke.kkrepo.server.support.dao.ProxyStateDaoAdapter;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class MavenProxyServiceTest {
  private static final String REMOTE = "http://127.0.0.1:8080/repository/maven-public";
  private static final MavenPathParser PARSER = new MavenPathParser();

  @AfterEach
  void resetRequestContext() {
    RequestContextHolder.resetRequestAttributes();
  }

  @ParameterizedTest
  @ValueSource(ints = {403, 404, 410})
  void headMissUsesRemoteHeadAndReturnsNotFound(int upstreamStatus) {
    CapturingFetcher fetcher = new CapturingFetcher(new HttpRemoteFetcher.Result(
        upstreamStatus, Map.of(), InputStream.nullInputStream()));
    RecordingProxyStateDao proxyState = new RecordingProxyStateDao();
    MavenProxyService service = service(fetcher, proxyState);

    RepositoryExceptions.NotFoundException error = assertThrows(
        RepositoryExceptions.NotFoundException.class,
        () -> service.get(runtime(), path("org/gradle/kotlin/missing/missing-1.0.jar"), true));

    assertEquals("org/gradle/kotlin/missing/missing-1.0.jar", error.getMessage());
    assertNotNull(fetcher.request);
    assertTrue(fetcher.request.headOnly());
    assertNull(fetcher.request.timeout());
    assertEquals(
        REMOTE + "/org/gradle/kotlin/missing/missing-1.0.jar",
        fetcher.request.url());
    assertEquals(upstreamStatus == 403 ? 0 : 1, proxyState.successCount);
    assertEquals(0, proxyState.failureCount);
  }

  @Test
  void refusedHeadDoesNotHideGetAndRepeatedRefusalsLeaveHealthAlone() {
    var fetcher = new SequencedFetcher(
        new HttpRemoteFetcher.Result(403, Map.of(), InputStream.nullInputStream()),
        new HttpRemoteFetcher.Result(403, Map.of("retry-after", "120"), InputStream.nullInputStream()));
    var state = new RecordingProxyStateDao();
    var service = new MavenProxyService(new EmptyAssetDao(), null, new FailingWriter(), state, fetcher,
        new ProxyNegativeCache(new InMemorySharedCache(), true, 5),
        new AssetMetadataCache(new InMemorySharedCache(), false, 0, 0), null, null);
    var file = path("org/sample/test/1.0/test-1.0.pom");
    for (boolean head : List.of(true, true, false, false)) {
      assertThrows(RepositoryExceptions.NotFoundException.class, () -> service.get(runtime(), file, head));
    }
    assertEquals(2, fetcher.calls);
    assertEquals(0, state.successCount);
    assertEquals(0, state.failureCount);
  }

  @Test
  void headHitReturnsRemoteHeadersWithoutWritingBlob() {
    HttpRemoteFetcher.Result upstream = new HttpRemoteFetcher.Result(
        200,
        Map.of(
            "Content-Length", "47706",
            "Content-Type", "binary/octet-stream",
            "ETag", "\"fb9532624e7bf327a6c6249c59b64d377e0a2866\"",
            "Last-Modified", "Mon, 25 May 2026 07:24:48 GMT"),
        InputStream.nullInputStream());
    CapturingFetcher fetcher = new CapturingFetcher(upstream);
    RecordingProxyStateDao proxyState = new RecordingProxyStateDao();
    RepositoryReadPolicy downloadPolicy = mock(RepositoryReadPolicy.class);
    MavenProxyService service = service(fetcher, proxyState, downloadPolicy);
    MavenPath requestedPath = path(
        "org/gradle/kotlin/gradle-kotlin-dsl-plugins/4.2.1/"
            + "gradle-kotlin-dsl-plugins-4.2.1.jar");

    RepositoryRuntime runtime = runtime();
    RepositoryResponse response = service.get(runtime, requestedPath, true);

    assertNotNull(fetcher.request);
    assertTrue(fetcher.request.headOnly());
    assertNull(fetcher.request.timeout());
    assertEquals(200, response.status());
    assertEquals(47706, response.contentLength());
    assertEquals("binary/octet-stream", response.contentType());
    assertEquals("fb9532624e7bf327a6c6249c59b64d377e0a2866", response.etag());
    assertEquals(Instant.parse("2026-05-25T07:24:48Z"), response.lastModified());
    assertEquals(1, proxyState.successCount);
    assertEquals(0, proxyState.failureCount);
    verifyNoInteractions(downloadPolicy);
  }

  @Test
  void getMissPersistsBeforePendingPolicyBlocksTheResponse() {
    byte[] upstreamBytes = "artifact-bytes".getBytes(StandardCharsets.UTF_8);
    HttpRemoteFetcher.Result upstream = new HttpRemoteFetcher.Result(
        200,
        Map.of(
            "Content-Type", "application/java-archive"),
        new java.io.ByteArrayInputStream(upstreamBytes));
    CapturingFetcher fetcher = new CapturingFetcher(upstream);
    RecordingProxyStateDao proxyState = new RecordingProxyStateDao();
    CountingBlobStorage storage = new CountingBlobStorage();
    TempFileWriter writer = new TempFileWriter();
    RepositoryReadPolicy downloadPolicy = mock(RepositoryReadPolicy.class);
    RepositoryRuntime runtime = runtime();
    MavenPath requestedPath = path("com/acme/demo/1.0.0/demo-1.0.0.jar");
    RuntimeException blocked = new RuntimeException("blocked after persistence");
    doThrow(blocked).when(downloadPolicy).beforeReadFromRepository(88L, 99L, runtime.id());
    MavenProxyService service = new MavenProxyService(
        new EmptyAssetDao(),
        new FixedBlobStorageRegistry(storage),
        writer,
        proxyState,
        fetcher,
        null,
        new AssetMetadataCache(new InMemorySharedCache(), false, 0, 0),
        null,
        downloadPolicy);

    RuntimeException actual = assertThrows(
        RuntimeException.class,
        () -> service.get(runtime, requestedPath, false));

    assertSame(blocked, actual);
    assertTrue(writer.keepResponseFile);
    assertEquals(1, proxyState.successCount);
    verify(downloadPolicy).beforeReadFromRepository(88L, 99L, runtime.id());
  }

  @Test
  void getMissServesPersistedTempFileWithoutReadingBlobStore() throws Exception {
    byte[] upstream = "artifact-bytes".getBytes(StandardCharsets.UTF_8);
    CapturingFetcher fetcher = new CapturingFetcher(new HttpRemoteFetcher.Result(
        200, Map.of("Content-Type", "application/java-archive"), new java.io.ByteArrayInputStream(upstream)));
    RecordingProxyStateDao proxyState = new RecordingProxyStateDao();
    CountingBlobStorage storage = new CountingBlobStorage();
    TempFileWriter writer = new TempFileWriter();
    MavenProxyService service = new MavenProxyService(
        new EmptyAssetDao(),
        new FixedBlobStorageRegistry(storage),
        writer,
        proxyState,
        fetcher,
        null,
        new AssetMetadataCache(new InMemorySharedCache(), false, 0, 0));

    RepositoryResponse response = service.get(
        runtime(),
        path("com/acme/demo/1.0.0/demo-1.0.0.jar"),
        false);

    assertEquals(200, response.status());
    assertEquals("application/java-archive", response.contentType());
    try (InputStream body = response.body()) {
      assertArrayEquals(upstream, body.readAllBytes());
    }
    assertTrue(writer.keepResponseFile);
    assertEquals(0, storage.getCalls);
    assertEquals(1, proxyState.successCount);
    assertNotNull(fetcher.request);
    assertNull(fetcher.request.timeout());
  }

  @ParameterizedTest
  @ValueSource(strings = {"1.0+build.7", "1.0%2Bbuild.7"})
  void decodedPathReachesTheUpstreamFileOfTheSameName(String version) throws Exception {
    String directory = "com/acme/demo/" + version + "/";
    for (String file : List.of(
        directory + "demo-" + version + ".jar",
        directory + "demo-" + version + ".jar.sha1",
        directory + "maven-metadata.xml")) {
      DecodingUpstream upstream = new DecodingUpstream(
          Map.of(file.replace("%2B", "+"), "plus file", file.replace("+", "%2B"), "literal percent file"));
      TempFileWriter writer = new TempFileWriter();
      MavenProxyService proxy = new MavenProxyService(
          new EmptyAssetDao(), new FixedBlobStorageRegistry(new CountingBlobStorage()), writer,
          new RecordingProxyStateDao(), upstream, null,
          new AssetMetadataCache(new InMemorySharedCache(), false, 0, 0));
      MavenGroupService group = new MavenGroupService(
          null, proxy, null, null, null, null, null, null, id -> false);
      RepositoryRuntime member = runtime();
      RepositoryRuntime groupRuntime = new RepositoryRuntime(
          11, "maven-group", RepositoryFormat.MAVEN2, RepositoryType.GROUP, "maven2-group", true, 1L, null,
          "MIXED", "PERMISSIVE", true, null, 1440, 1440, true, null, List.of(member));
      String url = REMOTE + "/" + file.replace("%", "%25");
      String expected = version.contains("%") ? "literal percent file" : "plus file";

      try (InputStream body = proxy.get(member, path(file), false).body()) {
        assertEquals(expected, new String(body.readAllBytes(), StandardCharsets.UTF_8));
      }
      assertEquals(url, upstream.lastUrl);
      assertEquals(file, writer.writtenPath.path());

      assertEquals(expected.length(), proxy.get(member, path(file), true).contentLength());
      assertEquals(url, upstream.lastUrl);

      if (!file.endsWith("maven-metadata.xml")) {
        writer.writtenPath = null;
        try (InputStream body = group.get(groupRuntime, path(file), false).body()) {
          assertEquals(expected, new String(body.readAllBytes(), StandardCharsets.UTF_8));
        }
        assertEquals(url, upstream.lastUrl);
        assertEquals(file, writer.writtenPath.path());
      }
    }
  }

  @Test
  void gradlePluginPortalRedirectCanBeAllowlistedAndCachedUnderTheRequestedMavenPath()
      throws Exception {
    String requestedPath =
        "com/bmuschko/gradle-docker-plugin/3.6.1/gradle-docker-plugin-3.6.1.pom";
    URI pluginPortal = URI.create("https://plugins.gradle.org/m2/" + requestedPath);
    URI artifactHost = URI.create(
        "https://plugins-artifacts.gradle.org/com.bmuschko/gradle-docker-plugin/3.6.1/"
            + "5fe2ae0bf2f5be95c6d0e4ee5f36dce5fe935a5712dcb309ffd862b42a90c301/"
            + "gradle-docker-plugin-3.6.1.pom");
    byte[] pom = "<project><modelVersion>4.0.0</modelVersion></project>"
        .getBytes(StandardCharsets.UTF_8);
    ProxiedHttpClientFactory transport = mock(ProxiedHttpClientFactory.class);
    List<URI> targets = new ArrayList<>();
    List<String> authorizations = new ArrayList<>();
    when(transport.execute(
        anyString(),
        any(OutboundProxyConfig.class),
        eq("GET"),
        any(OutboundRequestPolicy.ResolvedHttpTarget.class),
        anyMap(),
        nullable(byte[].class),
        anyLong())).thenAnswer(invocation -> {
          OutboundRequestPolicy.ResolvedHttpTarget target = invocation.getArgument(3);
          Map<String, String> headers = invocation.getArgument(4);
          targets.add(target.uri());
          authorizations.add(headers.get("Authorization"));
          if (target.uri().equals(pluginPortal)) {
            return proxiedResponse(303, Map.of("Location", artifactHost.toString()), new byte[0]);
          }
          return proxiedResponse(200, Map.of("Content-Type", "application/xml"), pom);
        });
    HttpRemoteFetcher fetcher = new HttpRemoteFetcher(
        new OutboundRequestPolicy(false, ""),
        null,
        transport,
        "HTTP_1_1",
        30,
        60,
        300,
        5,
        1);
    CountingBlobStorage storage = new CountingBlobStorage();
    TempFileWriter writer = new TempFileWriter();
    RecordingProxyStateDao proxyState = new RecordingProxyStateDao();
    MavenProxyService service = new MavenProxyService(
        new EmptyAssetDao(),
        new FixedBlobStorageRegistry(storage),
        writer,
        proxyState,
        fetcher,
        null,
        new AssetMetadataCache(new InMemorySharedCache(), false, 0, 0));

    RepositoryResponse response = service.get(gradlePluginPortalRuntime(), path(requestedPath), false);

    assertEquals(200, response.status());
    try (InputStream body = response.body()) {
      assertArrayEquals(pom, body.readAllBytes());
    }
    assertEquals(List.of(pluginPortal, artifactHost), targets);
    assertNotNull(authorizations.get(0));
    assertNull(authorizations.get(1), "repository credentials must not cross redirect origins");
    assertTrue(writer.keepResponseFile);
    assertEquals(requestedPath, writer.writtenPath.path());
    assertEquals(0, storage.getCalls);
    assertEquals(1, proxyState.successCount);
  }

  @Test
  void initialAndRefreshedCacheWritesAuditClientIpInsteadOfLongRemoteUrl() throws Exception {
    String remote = "https://repo.example.test/" + "nested-path/".repeat(12);
    assertTrue(remote.length() > 64);
    MavenPath requestedPath = path("com/acme/demo/1.0.0/demo-1.0.0.jar");
    byte[] upstream = "artifact-bytes".getBytes(StandardCharsets.UTF_8);
    CapturingFetcher fetcher = new CapturingFetcher(new HttpRemoteFetcher.Result(
        200, Map.of("Content-Type", "application/java-archive"),
        new java.io.ByteArrayInputStream(upstream)));
    TempFileWriter writer = new TempFileWriter();
    MavenProxyService service = new MavenProxyService(
        new EmptyAssetDao(),
        new FixedBlobStorageRegistry(new CountingBlobStorage()),
        writer,
        new RecordingProxyStateDao(),
        fetcher,
        null,
        new AssetMetadataCache(new InMemorySharedCache(), false, 0, 0));
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setRemoteAddr("203.0.113.209");
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

    RepositoryRuntime runtime = runtime(remote);
    RepositoryResponse response = service.get(runtime, requestedPath, false);

    try (InputStream body = response.body()) {
      assertArrayEquals(upstream, body.readAllBytes());
    }
    assertEquals("203.0.113.209", writer.createdByIp);

    Instant old = Instant.parse("2020-01-01T00:00:00Z");
    AssetBlobRecord cachedBlob = new AssetBlobRecord(
        99L, 1L, "s3://bucket/old", new byte[32], "old", new byte[32],
        "sha1", "sha256", "md5", 3L, "application/java-archive",
        "proxy", "192.0.2.1", old, old, Map.of());
    AssetRecord cachedAsset = new AssetRecord(
        88L, runtime.id(), null, cachedBlob.id(), RepositoryFormat.MAVEN2,
        requestedPath.path(), new byte[32], requestedPath.fileName(), "artifact",
        "application/java-archive", 3L, null, old, Map.of());
    byte[] refreshed = "refreshed-artifact".getBytes(StandardCharsets.UTF_8);
    CapturingFetcher refreshFetcher = new CapturingFetcher(new HttpRemoteFetcher.Result(
        200, Map.of("Content-Type", "application/java-archive"),
        new java.io.ByteArrayInputStream(refreshed)));
    TempFileWriter refreshWriter = new TempFileWriter();
    MavenProxyService refreshService = new MavenProxyService(
        new CachedAssetDao(cachedAsset, cachedBlob),
        new FixedBlobStorageRegistry(new CountingBlobStorage()),
        refreshWriter,
        new RecordingProxyStateDao(),
        refreshFetcher,
        null,
        new AssetMetadataCache(new InMemorySharedCache(), false, 0, 0));

    RepositoryResponse refreshedResponse = refreshService.get(runtime, requestedPath, false);

    try (InputStream body = refreshedResponse.body()) {
      assertArrayEquals(refreshed, body.readAllBytes());
    }
    assertEquals("203.0.113.209", refreshWriter.createdByIp);
  }

  @Test
  void getBodyReadFailureRetriesFreshUpstreamGet() throws Exception {
    byte[] upstream = "artifact-bytes".getBytes(StandardCharsets.UTF_8);
    SequencedFetcher fetcher = new SequencedFetcher(
        new HttpRemoteFetcher.Result(
            200,
            Map.of("Content-Type", "application/java-archive"),
            new java.io.ByteArrayInputStream("truncated".getBytes(StandardCharsets.UTF_8))),
        new HttpRemoteFetcher.Result(
            200,
            Map.of("Content-Type", "application/java-archive"),
            new java.io.ByteArrayInputStream(upstream)));
    RecordingProxyStateDao proxyState = new RecordingProxyStateDao();
    CountingBlobStorage storage = new CountingBlobStorage();
    FlakyBodyIoWriter writer = new FlakyBodyIoWriter(1);
    MavenProxyService service = new MavenProxyService(
        new EmptyAssetDao(),
        new FixedBlobStorageRegistry(storage),
        writer,
        proxyState,
        fetcher,
        null,
        new AssetMetadataCache(new InMemorySharedCache(), false, 0, 0));

    RepositoryResponse response = service.get(
        runtime(),
        path("com/acme/demo/1.0.0/demo-1.0.0.jar"),
        false);

    assertEquals(200, response.status());
    try (InputStream body = response.body()) {
      assertArrayEquals(upstream, body.readAllBytes());
    }
    assertEquals(2, fetcher.calls);
    assertNull(fetcher.request.timeout());
    assertEquals(1, proxyState.successCount);
    assertEquals(0, proxyState.failureCount);
  }

  @Test
  void bodyReadFailureServesStaleCacheAfterRetryExhausted() throws Exception {
    MavenPath path = path("com/acme/legacy/1.0.0/legacy-1.0.0.jar");
    byte[] cachedBytes = "cached-artifact".getBytes(StandardCharsets.UTF_8);
    Instant old = Instant.parse("2020-01-01T00:00:00Z");
    AssetBlobRecord blob = new AssetBlobRecord(
        99L, 1L, "s3://bucket/key", new byte[32], "key", new byte[32],
        "sha1", "sha256", "md5", (long) cachedBytes.length, "application/java-archive",
        "proxy", REMOTE, old, old, Map.of());
    AssetRecord asset = new AssetRecord(
        88L, runtime().id(), null, blob.id(), RepositoryFormat.MAVEN2, path.path(), new byte[32],
        path.fileName(), "artifact", "application/java-archive", (long) cachedBytes.length, null, old, Map.of());
    SequencedFetcher fetcher = new SequencedFetcher(
        new HttpRemoteFetcher.Result(
            200,
            Map.of("Content-Type", "application/java-archive"),
            new java.io.ByteArrayInputStream("first".getBytes(StandardCharsets.UTF_8))),
        new HttpRemoteFetcher.Result(
            200,
            Map.of("Content-Type", "application/java-archive"),
            new java.io.ByteArrayInputStream("second".getBytes(StandardCharsets.UTF_8))));
    RecordingProxyStateDao proxyState = new RecordingProxyStateDao();
    ByteBlobStorage storage = new ByteBlobStorage(cachedBytes);
    MavenProxyService service = new MavenProxyService(
        new CachedAssetDao(asset, blob),
        new FixedBlobStorageRegistry(storage),
        new FlakyBodyIoWriter(2),
        proxyState,
        fetcher,
        null,
        new AssetMetadataCache(new InMemorySharedCache(), false, 0, 0));

    RepositoryResponse response = service.get(runtime(), path, false);

    assertEquals(200, response.status());
    try (InputStream body = response.body()) {
      assertArrayEquals(cachedBytes, body.readAllBytes());
    }
    assertEquals(2, fetcher.calls);
    assertEquals(0, proxyState.successCount);
    assertEquals(1, proxyState.failureCount);
    assertEquals(1, storage.getCalls);
  }

  @Test
  void repeatedNotFoundUsesSharedNegativeCacheWithoutRemoteFetch() {
    CapturingFetcher fetcher = new CapturingFetcher(new HttpRemoteFetcher.Result(
        404, Map.of(), InputStream.nullInputStream()));
    RecordingProxyStateDao proxyState = new RecordingProxyStateDao();
    MavenProxyService service = new MavenProxyService(
        new EmptyAssetDao(),
        null,
        new FailingWriter(),
        proxyState,
        fetcher,
        new ProxyNegativeCache(new InMemorySharedCache(), true, 1440),
        new AssetMetadataCache(new InMemorySharedCache(), false, 0, 0));
    MavenPath missing = path("org/example/missing/1.0.0/missing-1.0.0.module");

    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> service.get(runtime(), missing, false));
    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> service.get(runtime(), missing, false));

    assertEquals(1, fetcher.calls);
    assertEquals(1, proxyState.successCount);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void staleCachedAssetIsReturnedWhenRemoteReturnsNotFoundOrIsBlocked(boolean blocked) throws Exception {
    MavenPath path = path("com/acme/legacy/1.0.0/legacy-1.0.0.jar");
    byte[] cachedBytes = "cached-artifact".getBytes(StandardCharsets.UTF_8);
    Instant old = Instant.parse("2020-01-01T00:00:00Z");
    AssetBlobRecord blob = new AssetBlobRecord(
        99L, 1L, "s3://bucket/key", new byte[32], "key", new byte[32],
        "sha1", "sha256", "md5", (long) cachedBytes.length, "application/java-archive",
        "proxy", REMOTE, old, old, Map.of());
    AssetRecord asset = new AssetRecord(
        88L, runtime().id(), null, blob.id(), RepositoryFormat.MAVEN2, path.path(), new byte[32],
        path.fileName(), "artifact", "application/java-archive", (long) cachedBytes.length, null, old, Map.of());
    CapturingFetcher fetcher = new CapturingFetcher(new HttpRemoteFetcher.Result(
        404, Map.of(), InputStream.nullInputStream()));
    RecordingProxyStateDao proxyState = new RecordingProxyStateDao();
    ByteBlobStorage storage = new ByteBlobStorage(cachedBytes);
    MavenProxyService service = new MavenProxyService(
        new CachedAssetDao(asset, blob),
        new FixedBlobStorageRegistry(storage),
        new FailingWriter(),
        proxyState,
        fetcher,
        null,
        new AssetMetadataCache(new InMemorySharedCache(), false, 0, 0));
    var repositories = mock(RepositoryDao.class);
    when(repositories.findByName(runtime().name())).thenReturn(Optional.of(proxyRecord(blocked)));
    fetcher.setOutboundBlock(new RepositoryOutboundBlock(repositories));

    RepositoryResponse response = service.get(runtime(), path, false);

    assertEquals(200, response.status());
    try (InputStream body = response.body()) {
      assertArrayEquals(cachedBytes, body.readAllBytes());
    }
    assertEquals(blocked ? 0 : 1, fetcher.calls);
    assertEquals(blocked ? 0 : 1, proxyState.successCount);
    assertEquals(0, proxyState.failureCount);
    assertEquals(1, storage.getCalls);
  }

  @Test
  void blockedMissDoesNotFetchOrPoisonTheCacheWhenUnblocked() {
    var fetcher = new CapturingFetcher(new HttpRemoteFetcher.Result(200, Map.of(), InputStream.nullInputStream()));
    var state = new RecordingProxyStateDao();
    var service = new MavenProxyService(new EmptyAssetDao(), null, new FailingWriter(), state, fetcher,
        new ProxyNegativeCache(new InMemorySharedCache(), true, 1440),
        new AssetMetadataCache(new InMemorySharedCache(), false, 0, 0));
    var repositories = mock(RepositoryDao.class);
    var runtime = runtime();
    when(repositories.findByName(runtime.name())).thenReturn(Optional.of(proxyRecord(true)));
    fetcher.setOutboundBlock(new RepositoryOutboundBlock(repositories));
    var missing = path("com/acme/example/1.0/example-1.0.pom");
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> service.get(runtime, missing, false));
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> service.get(runtime, missing, true));
    assertEquals(0, fetcher.calls);
    assertEquals(0, state.failureCount);

    when(repositories.findByName(runtime.name())).thenReturn(Optional.of(proxyRecord(false)));
    assertEquals(200, service.get(runtime, missing, true).status());
    assertEquals(1, fetcher.calls);
  }

  private static RepositoryRecord proxyRecord(boolean blocked) {
    var runtime = runtime();
    return new RepositoryRecord(runtime.id(), runtime.name(), RepositoryFormat.MAVEN2, RepositoryType.PROXY,
        "maven2-proxy", true, runtime.blobStoreId(), null, REMOTE, null, null, null, true,
        Map.of("proxy", Map.of("blockOutboundConnections", blocked)));
  }

  private static MavenProxyService service(CapturingFetcher fetcher, RecordingProxyStateDao proxyState) {
    return service(fetcher, proxyState, null);
  }

  private static MavenProxyService service(
      CapturingFetcher fetcher,
      RecordingProxyStateDao proxyState,
      RepositoryReadPolicy downloadPolicy) {
    return new MavenProxyService(
        new EmptyAssetDao(),
        null,
        new FailingWriter(),
        proxyState,
        fetcher,
        null,
        new AssetMetadataCache(new InMemorySharedCache(), false, 0, 0),
        null,
        downloadPolicy);
  }

  private static RepositoryRuntime runtime() {
    return runtime(REMOTE);
  }

  private static RepositoryRuntime runtime(String remote) {
    return new RepositoryRuntime(
        10,
        "maven-public",
        RepositoryFormat.MAVEN2,
        RepositoryType.PROXY,
        "maven2-proxy",
        true,
        1L,
        null,
        "MIXED",
        "PERMISSIVE",
        true,
        remote,
        1440,
        1440,
        true, null, List.of());
  }

  private static RepositoryRuntime gradlePluginPortalRuntime() {
    return new RepositoryRuntime(
        10,
        "gradle-plugins",
        RepositoryFormat.MAVEN2,
        RepositoryType.PROXY,
        "maven2-proxy",
        true,
        1L,
        null,
        "MIXED",
        "PERMISSIVE",
        true,
        "https://plugins.gradle.org/m2/",
        1440,
        1440,
        true,
        "robot",
        "secret",
        null,
        null,
        null,
        null,
        null,
        null,
        List.of(),
        new OutboundProxyConfig(
            OutboundProxyConfig.Type.HTTP, "proxy.example", 8080, null, null),
        null,
        Set.of("plugins-artifacts.gradle.org"));
  }

  private static MavenPath path(String rawPath) {
    return PARSER.parsePath(rawPath);
  }

  private static ProxiedHttpClientFactory.ProxiedResponse proxiedResponse(
      int status, Map<String, String> headers, byte[] body) throws IOException {
    ProxiedHttpClientFactory.ProxiedResponse response =
        mock(ProxiedHttpClientFactory.ProxiedResponse.class);
    when(response.status()).thenReturn(status);
    when(response.headers()).thenReturn(headers);
    when(response.header(anyString())).thenAnswer(invocation -> {
      String name = invocation.getArgument(0);
      return headers.entrySet().stream()
          .filter(entry -> entry.getKey().equalsIgnoreCase(name))
          .map(Map.Entry::getValue)
          .findFirst()
          .orElse(null);
    });
    when(response.body()).thenAnswer(ignored -> new java.io.ByteArrayInputStream(body));
    return response;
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

  private static class CachedAssetDao extends EmptyAssetDao {
    private final AssetRecord asset;
    private final AssetBlobRecord blob;

    CachedAssetDao(AssetRecord asset, AssetBlobRecord blob) {
      this.asset = asset;
      this.blob = blob;
    }

    @Override
    public Optional<AssetRecord> findAssetByPath(long repositoryId, String path) {
      return asset.repositoryId() == repositoryId && asset.path().equals(path)
          ? Optional.of(asset)
          : Optional.empty();
    }

    @Override
    public Optional<AssetBlobRecord> findBlobById(long assetBlobId) {
      return blob.id() == assetBlobId ? Optional.of(blob) : Optional.empty();
    }
  }

  private static class RecordingProxyStateDao extends ProxyStateDaoAdapter {
    int successCount;
    int failureCount;

    RecordingProxyStateDao() {
      super(null, 0);
    }

    @Override
    public boolean isBlocked(long repositoryId, Instant now) {
      return false;
    }

    @Override
    public Optional<ProxyRemoteState> loadState(long repositoryId) {
      return Optional.empty();
    }

    @Override
    public void recordSuccess(long repositoryId, Instant now) {
      successCount++;
    }

    @Override
    public ProxyRemoteState recordFailure(long repositoryId, long blockSeconds, String error, Instant now) {
      failureCount++;
      return new ProxyRemoteState(repositoryId, null, failureCount, null, now, error);
    }
  }

  private static class SequencedFetcher extends HttpRemoteFetcher {
    private final Queue<HttpRemoteFetcher.Result> results = new ArrayDeque<>();
    private HttpRemoteFetcher.Request request;
    private int calls;

    SequencedFetcher(HttpRemoteFetcher.Result... results) {
      super(null);
      for (HttpRemoteFetcher.Result result : results) {
        this.results.add(result);
      }
    }

    @Override
    public HttpRemoteFetcher.Result fetch(HttpRemoteFetcher.Request req) throws IOException {
      calls++;
      request = req;
      if (results.isEmpty()) {
        fail("unexpected upstream fetch");
      }
      return results.remove();
    }
  }

  /** Decodes the request path once, as an HTTP server does, and serves the file of that name. */
  private static class DecodingUpstream extends HttpRemoteFetcher {
    private final Map<String, String> files;
    private String lastUrl;

    DecodingUpstream(Map<String, String> files) {
      super(null);
      this.files = files;
    }

    @Override
    public HttpRemoteFetcher.Result fetch(HttpRemoteFetcher.Request req) {
      lastUrl = req.url();
      String file = UriPathDecoder.decodePath(
          URI.create(req.url()).getRawPath().substring(URI.create(REMOTE).getRawPath().length() + 1));
      byte[] body = files.get(file).getBytes(StandardCharsets.UTF_8);
      return new HttpRemoteFetcher.Result(
          200, Map.of("Content-Length", String.valueOf(body.length)),
          req.headOnly() ? InputStream.nullInputStream() : new java.io.ByteArrayInputStream(body));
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

  private static class CountingBlobStorage implements BlobStorage {
    int getCalls;

    @Override
    public BlobReference put(String repository, String logicalPath, InputStream content, long size, String sha256) {
      return new BlobReference("bucket", "key", sha256, size);
    }

    @Override
    public Optional<InputStream> get(BlobReference reference) {
      getCalls++;
      return Optional.empty();
    }

    @Override
    public boolean exists(BlobReference reference) {
      return false;
    }

    @Override
    public Optional<BlobObjectMetadata> stat(BlobReference reference) {
      return Optional.empty();
    }

    @Override
    public void delete(BlobReference reference) {
    }
  }

  private static class ByteBlobStorage extends CountingBlobStorage {
    private final byte[] bytes;

    ByteBlobStorage(byte[] bytes) {
      this.bytes = bytes;
    }

    @Override
    public Optional<InputStream> get(BlobReference reference) {
      getCalls++;
      return Optional.of(new java.io.ByteArrayInputStream(bytes));
    }
  }

  private static class TempFileWriter extends MavenAssetWriter {
    boolean keepResponseFile;
    String createdByIp;
    MavenPath writtenPath;

    TempFileWriter() {
      super(null, null, null, new AssetMetadataCache(new InMemorySharedCache(), false, 0, 0), null);
    }

    @Override
    public Stored writePrimary(
        RepositoryRuntime runtime,
        BlobStorage storage,
        long blobStoreId,
        MavenPath path,
        InputStream body,
        String contentTypeHint,
        String createdBy,
        String createdByIp,
        Map<String, String> extraBlobAttributes,
        boolean writeChecksumSiblings,
        boolean keepResponseFile) {
      this.keepResponseFile = keepResponseFile;
      this.createdByIp = createdByIp;
      this.writtenPath = path;
      try {
        Path tmp = Files.createTempFile("kkrepo-test-", ".bin");
        long size = Files.copy(body, tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Instant now = Instant.parse("2026-05-26T00:00:00Z");
        AssetBlobRecord blob = new AssetBlobRecord(
            99L, blobStoreId, "s3://bucket/key", new byte[32], "key", new byte[32],
            "sha1", "sha256", "md5", size, contentTypeHint, createdBy, createdByIp,
            now, now, Map.of());
        AssetRecord asset = new AssetRecord(
            88L, runtime.id(), null, blob.id(), RepositoryFormat.MAVEN2, path.path(), new byte[32],
            path.fileName(), "artifact", contentTypeHint, size, null, now, Map.of());
        return new Stored(asset, blob, new Digests("md5", "sha1", "sha256", "sha512", size),
            true, tmp);
      } catch (IOException e) {
        throw new AssertionError(e);
      }
    }
  }

  private static class FlakyBodyIoWriter extends TempFileWriter {
    private int remainingFailures;

    FlakyBodyIoWriter(int remainingFailures) {
      this.remainingFailures = remainingFailures;
    }

    @Override
    public Stored writePrimary(
        RepositoryRuntime runtime,
        BlobStorage storage,
        long blobStoreId,
        MavenPath path,
        InputStream body,
        String contentTypeHint,
        String createdBy,
        String createdByIp,
        Map<String, String> extraBlobAttributes,
        boolean writeChecksumSiblings,
        boolean keepResponseFile) {
      if (remainingFailures > 0) {
        remainingFailures--;
        throw new UpstreamBodyReadException(new EOFException("EOF reached while reading"));
      }
      return super.writePrimary(
          runtime,
          storage,
          blobStoreId,
          path,
          body,
          contentTypeHint,
          createdBy,
          createdByIp,
          extraBlobAttributes,
          writeChecksumSiblings,
          keepResponseFile);
    }
  }

  private static class FailingWriter extends MavenAssetWriter {
    FailingWriter() {
      super(null, null, null, new AssetMetadataCache(new InMemorySharedCache(), false, 0, 0), null);
    }

    @Override
    public Stored writePrimary(
        RepositoryRuntime runtime,
        BlobStorage storage,
        long blobStoreId,
        MavenPath path,
        InputStream body,
        String contentTypeHint,
        String createdBy,
        String createdByIp,
        Map<String, String> extraBlobAttributes,
        boolean writeChecksumSiblings) {
      fail("HEAD proxy requests must not persist remote response bodies");
      return null;
    }
  }
}
