package com.github.klboke.kkrepo.server.pub;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BrowseNodeDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.PubUploadSessionDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.PubUploadSessionRecord;
import com.github.klboke.kkrepo.protocol.pub.PubContentTypes;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.support.dao.ComponentDaoAdapter;
import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;

class PubHostedServiceTest {
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final TypeReference<Map<String, Object>> JSON_MAP = new TypeReference<>() {
  };

  @Test
  void packageMetadataUsesPubContentTypeStableArchiveUrlsAndSemverLatest() throws Exception {
    FakeComponentDao components = new FakeComponentDao(List.of(
        component("example_package", "1.0.0-dev.1", "aaa", Instant.parse("2026-07-01T00:00:00Z")),
        component("example_package", "1.0.0", "bbb", Instant.parse("2026-07-02T00:00:00Z")),
        component("example_package", "1.10.0", "ccc", Instant.parse("2026-07-03T00:00:00Z")),
        component("example_package", "1.2.0", "ddd", Instant.parse("2026-07-04T00:00:00Z")),
        component("example_package", "2.0.0-dev.1", "eee", Instant.parse("2026-07-05T00:00:00Z"))));
    PubHostedService service = new PubHostedService(
        null, components, null, null, null, null, null, MAPPER);

    RepositoryResponse response =
        service.packageMetadata(runtime(), "example_package", "https://repo.test/repository/pub-hosted", false);

    assertEquals(200, response.status());
    assertEquals(PubContentTypes.JSON, response.contentType());
    Map<String, Object> body = readJson(response);
    assertEquals("example_package", body.get("name"));
    assertEquals("1.10.0", ((Map<?, ?>) body.get("latest")).get("version"));
    List<?> versions = (List<?>) body.get("versions");
    assertEquals(List.of("1.0.0-dev.1", "1.0.0", "1.2.0", "1.10.0", "2.0.0-dev.1"),
        versions.stream().map(entry -> ((Map<?, ?>) entry).get("version")).toList());
    Map<?, ?> stable = (Map<?, ?>) versions.get(1);
    assertEquals("https://repo.test/repository/pub-hosted/api/archives/example_package-1.0.0.tar.gz",
        stable.get("archive_url"));
    assertEquals("bbb", stable.get("archive_sha256"));
  }

  @Test
  void versionJsonUsesGenericJsonContentType() throws Exception {
    FakeComponentDao components = new FakeComponentDao(List.of(
        component("example_package", "1.0.0", "bbb", Instant.parse("2026-07-02T00:00:00Z"))));
    PubHostedService service = new PubHostedService(
        null, components, null, null, null, null, null, MAPPER);

    RepositoryResponse response =
        service.versionJson(runtime(), "example_package", "1.0.0", "https://repo.test/repository/pub-hosted", false);

    assertEquals(200, response.status());
    assertEquals(PubContentTypes.VERSION_JSON, response.contentType());
    Map<String, Object> body = readJson(response);
    assertEquals("1.0.0", body.get("version"));
    assertEquals("https://repo.test/repository/pub-hosted/api/archives/example_package-1.0.0.tar.gz",
        body.get("archive_url"));
  }

  @Test
  void unknownHostedPackageReturnsPubNotFound() {
    PubHostedService service = new PubHostedService(
        null, new FakeComponentDao(List.of()), null, null, null, null, null, MAPPER);

    assertThrows(PubExceptions.PubNotFoundException.class,
        () -> service.packageMetadata(runtime(), "missing_package", "https://repo.test/repository/pub-hosted", false));
  }

  @Test
  void finalizedUploadSessionCanBeRetriedAfterTtlExpires() {
    PubUploadSessionRecord session = session(PubUploadSessionDao.STATUS_FINALIZED, Instant.EPOCH);

    PubHostedService.validateSessionUsable(
        session, PubUploadSessionDao.STATUS_UPLOADED, "alice", 42L);
  }

  @Test
  void uploadFormTokenIsRequired() {
    PubUploadSessionRecord session = session(PubUploadSessionDao.STATUS_NEW, Instant.now().plusSeconds(60));

    assertThrows(PubExceptions.BadRequestException.class,
        () -> PubHostedService.validateFieldToken(session, Map.of()));
    assertThrows(PubExceptions.BadRequestException.class,
        () -> PubHostedService.validateFieldToken(session, Map.of("token", "wrong")));
    PubHostedService.validateFieldToken(session, Map.of("token", "field-token"));
  }

  @Test
  void failedFinalizeKeepsTheStagedArchiveForRetryAfterAStoreChange() {
    RepositoryRuntime runtime = runtime(2L);
    PubUploadSessionRecord session = uploadedSession(1L);
    PubUploadSessionDao sessions = mock(PubUploadSessionDao.class);
    BlobStorageRegistry stores = mock(BlobStorageRegistry.class);
    BlobStorage source = mock(BlobStorage.class);
    AssetDao assets = mock(AssetDao.class);
    ComponentDao components = mock(ComponentDao.class);
    PubAssetWriter writer = new PubAssetWriter(
        assets, components, mock(BrowseNodeDao.class), mock(AssetMetadataCache.class), null);
    PubHostedService service = new PubHostedService(
        assets, components, sessions, stores, writer, null, null, MAPPER);
    when(sessions.lock(runtime.id(), session.sessionId())).thenReturn(Optional.of(session));
    when(stores.forBlobStoreId(1L)).thenReturn(source);
    when(assets.insertBlobOrFindExisting(any(AssetBlobRecord.class)))
        .thenThrow(new CannotAcquireLockException("lock wait timeout"))
        .thenAnswer(call -> call.getArgument(0, AssetBlobRecord.class).withId(10L));
    when(components.insert(any())).thenReturn(20L);
    when(assets.tryInsertAsset(any())).thenReturn(OptionalLong.of(30L));

    assertThrows(CannotAcquireLockException.class, () ->
        service.finalizeUpload(runtime, session.sessionId(), "alice", 42L, "dart-pub", false));
    verify(sessions, never()).markFinalized(anyLong(), any());
    verify(source, never()).delete(any());
    verify(assets, never()).hasLiveBlobForObjectKeyHash(anyLong(), any());

    RepositoryResponse retry = service.finalizeUpload(
        runtime, session.sessionId(), "alice", 42L, "dart-pub", false);
    assertEquals(200, retry.status());
    verify(assets, times(2)).insertBlobOrFindExisting(argThat(blob ->
        blob.blobStoreId() == 1L && session.objectKey().equals(blob.objectKey())));
    verify(sessions).markFinalized(eq(session.id()), any());
  }

  @Test
  void finalizeUploadUsesSessionBlobStoreWhenPresent() {
    RepositoryRuntime runtimeOnStore2 = runtime(2L);
    PubUploadSessionRecord session = uploadedSession(1L);
    PubUploadSessionDao uploadSessionDao = mock(PubUploadSessionDao.class);
    BlobStorageRegistry blobStorageRegistry = mock(BlobStorageRegistry.class);
    BlobStorage sourceStorage = mock(BlobStorage.class);
    PubAssetWriter writer = mock(PubAssetWriter.class);
    when(uploadSessionDao.lock(runtimeOnStore2.id(), session.sessionId())).thenReturn(Optional.of(session));
    when(blobStorageRegistry.forBlobStoreId(1L)).thenReturn(sourceStorage);
    PubHostedService service = new PubHostedService(
        null, null, uploadSessionDao, blobStorageRegistry, writer, null, null, MAPPER);

    RepositoryResponse response = service.finalizeUpload(
        runtimeOnStore2, session.sessionId(), "alice", 42L, "dart-pub", false);

    assertEquals(200, response.status());
    assertEquals(PubContentTypes.JSON, response.contentType());
    verify(blobStorageRegistry).forBlobStoreId(1L);
    verify(blobStorageRegistry, never()).forBlobStoreId(2L);
    verify(writer).persistStagedArchive(
        eq(runtimeOnStore2),
        same(sourceStorage),
        eq(1L),
        eq(new BlobReference("file-store", "pub/uploads/session-1.tar.gz", "c".repeat(64), 123L)),
        eq(new PubAssetWriter.Digests("a".repeat(32), "b".repeat(40), "c".repeat(64), "d".repeat(128), 123L)),
        eq(new PubPackageMetadata("example_package", "1.0.0", Map.of("name", "example_package", "version", "1.0.0"))),
        any(),
        eq("alice"),
        isNull());
    verify(uploadSessionDao).markFinalized(eq(session.id()), any(Instant.class));
  }

  @Test
  void finalizeUploadFallsBackToRuntimeBlobStoreWhenSessionBlobStoreIsNull() {
    RepositoryRuntime runtimeOnStore2 = runtime(2L);
    PubUploadSessionRecord session = uploadedSession(null);
    PubUploadSessionDao uploadSessionDao = mock(PubUploadSessionDao.class);
    BlobStorageRegistry blobStorageRegistry = mock(BlobStorageRegistry.class);
    BlobStorage targetStorage = mock(BlobStorage.class);
    PubAssetWriter writer = mock(PubAssetWriter.class);
    when(uploadSessionDao.lock(runtimeOnStore2.id(), session.sessionId())).thenReturn(Optional.of(session));
    when(blobStorageRegistry.forBlobStoreId(2L)).thenReturn(targetStorage);
    PubHostedService service = new PubHostedService(
        null, null, uploadSessionDao, blobStorageRegistry, writer, null, null, MAPPER);

    RepositoryResponse response = service.finalizeUpload(
        runtimeOnStore2, session.sessionId(), "alice", 42L, "dart-pub", false);

    assertEquals(200, response.status());
    assertEquals(PubContentTypes.JSON, response.contentType());
    verify(blobStorageRegistry).forBlobStoreId(2L);
    verify(writer).persistStagedArchive(
        eq(runtimeOnStore2),
        same(targetStorage),
        eq(2L),
        eq(new BlobReference("file-store", "pub/uploads/session-1.tar.gz", "c".repeat(64), 123L)),
        eq(new PubAssetWriter.Digests("a".repeat(32), "b".repeat(40), "c".repeat(64), "d".repeat(128), 123L)),
        eq(new PubPackageMetadata("example_package", "1.0.0", Map.of("name", "example_package", "version", "1.0.0"))),
        any(),
        eq("alice"),
        isNull());
    verify(uploadSessionDao).markFinalized(eq(session.id()), any(Instant.class));
  }

  private static ComponentRecord component(String name, String version, String sha256, Instant updatedAt) {
    Map<String, Object> pubspec = new LinkedHashMap<>();
    pubspec.put("name", name);
    pubspec.put("version", version);
    Map<String, Object> attrs = new LinkedHashMap<>();
    attrs.put("archiveSha256", sha256);
    attrs.put("archivePath", "packages/" + name + "/versions/" + version + ".tar.gz");
    attrs.put("pubspec", pubspec);
    attrs.put("publishedAt", updatedAt.toString());
    return new ComponentRecord(
        null,
        1L,
        RepositoryFormat.PUB,
        null,
        name,
        version,
        "pub-package",
        new byte[] {1},
        attrs,
        updatedAt);
  }

  private static PubUploadSessionRecord session(String status, Instant expiresAt) {
    return new PubUploadSessionRecord(
        1L,
        1L,
        "session-1",
        "field-token",
        "alice",
        42L,
        status,
        expiresAt,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        Map.of(),
        null,
        PubUploadSessionDao.STATUS_FINALIZED.equals(status) ? Instant.now() : null,
        Instant.now(),
        Instant.now());
  }

  private static PubUploadSessionRecord uploadedSession(Long blobStoreId) {
    return new PubUploadSessionRecord(
        1L,
        1L,
        "session-1",
        "field-token",
        "alice",
        42L,
        PubUploadSessionDao.STATUS_UPLOADED,
        Instant.now().plusSeconds(300),
        blobStoreId,
        "blob://file-store/pub/uploads/session-1.tar.gz",
        "pub/uploads/session-1.tar.gz",
        "a".repeat(32),
        "b".repeat(40),
        "c".repeat(64),
        "d".repeat(128),
        123L,
        "example_package",
        "1.0.0",
        Map.of("name", "example_package", "version", "1.0.0"),
        null,
        null,
        Instant.now(),
        Instant.now());
  }

  private static Map<String, Object> readJson(RepositoryResponse response) throws IOException {
    try (var body = response.body()) {
      return MAPPER.readValue(body, JSON_MAP);
    }
  }

  private static RepositoryRuntime runtime() {
    return runtime(1L);
  }

  private static RepositoryRuntime runtime(long blobStoreId) {
    return new RepositoryRuntime(
        1L,
        "pub-hosted",
        RepositoryFormat.PUB,
        RepositoryType.HOSTED,
        "pub-hosted",
        true,
        blobStoreId,
        "ALLOW_ONCE",
        null,
        null,
        true,
        null,
        null,
        null,
        List.of());
  }

  private static final class FakeComponentDao extends ComponentDaoAdapter {
    private final List<ComponentRecord> components;

    FakeComponentDao(List<ComponentRecord> components) {
      super(null, null);
      this.components = components;
    }

    @Override
    public List<ComponentRecord> listByName(long repositoryId, String name) {
      return components.stream()
          .filter(component -> component.repositoryId() == repositoryId && component.name().equals(name))
          .toList();
    }

    @Override
    public Optional<ComponentRecord> findByNameAndVersion(long repositoryId, String name, String version) {
      return components.stream()
          .filter(component -> component.repositoryId() == repositoryId
              && component.name().equals(name)
              && component.version().equals(version))
          .findFirst();
    }
  }
}
