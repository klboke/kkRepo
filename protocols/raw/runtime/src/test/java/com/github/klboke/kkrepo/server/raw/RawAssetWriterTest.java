package com.github.klboke.kkrepo.server.raw;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BrowseNodeDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class RawAssetWriterTest {
  private static final String PATH = "docs/file.txt";

  @Test
  void preparedUploadSeparatesStorageFromTransactionAndProtectsCommittedReferences(@TempDir Path directory)
      throws Exception {
    Fixture fixture = fixture();
    stubUploadedBlob(fixture);
    Path file = Files.writeString(directory.resolve("content.har"), "body");
    when(fixture.storage.putFile(anyString(), anyString(), any(), anyString())).thenAnswer(call -> {
      assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
      return new BlobReference("bucket", "prepared", call.getArgument(3), 4);
    });
    when(fixture.assetDao.tryInsertAsset(any())).thenReturn(OptionalLong.of(11L));
    var prepared = fixture.writer.prepareFile(runtime(), fixture.storage, 1L, PATH, file);
    verify(fixture.assetDao, never()).findReusableBlobBySha256(anyLong(), anyString(), anyLong());
    assertThrows(IllegalStateException.class, () ->
        prepared.publish(runtime(), PATH, "alice", "127.0.0.1", persistedComponent(22), PATH, false));
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      assertThrows(IllegalStateException.class, () ->
          fixture.writer.prepareFile(runtime(), fixture.storage, 1L, PATH, file));
      assertThrows(IllegalStateException.class, prepared::close);
      var changed = mock(RepositoryRuntime.class);
      assertThrows(IllegalStateException.class, () ->
          prepared.publish(changed, PATH, "alice", "127.0.0.1", persistedComponent(22), PATH, false));
      assertTrue(prepared.publish(runtime(), PATH, "alice", "127.0.0.1", persistedComponent(22), PATH, false));
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
    when(fixture.assetDao.hasLiveBlobForObjectKeyHash(eq(1L), any())).thenReturn(true);
    prepared.close();
    prepared.close();
    verify(fixture.storage, never()).delete(any());
    assertThrows(IllegalStateException.class, () ->
        prepared.publish(runtime(), PATH, "alice", "127.0.0.1", persistedComponent(22), PATH, false));
  }

  @Test
  void abandonedPreparedUploadDeletesOnlyItsOwnObjectAndMissingInputNeverUploads(@TempDir Path directory)
      throws Exception {
    Fixture fixture = fixture();
    stubUploadedBlob(fixture);
    Path file = Files.writeString(directory.resolve("content.har"), "body");
    try (var prepared = fixture.writer.prepareFile(runtime(), fixture.storage, 1L, PATH, file)) {
      verify(fixture.storage, never()).delete(any());
    }
    verify(fixture.storage).delete(any());
    assertThrows(java.io.UncheckedIOException.class, () ->
        fixture.writer.prepareFile(runtime(), fixture.storage, 1L, PATH, directory.resolve("missing")));
    assertThrows(java.io.UncheckedIOException.class, () -> fixture.writer.writeFile(
        runtime(), fixture.storage, 1L, PATH, directory.resolve("missing"), "application/octet-stream",
        Map.of(), "alice", null, persistedComponent(22L)));
    verify(fixture.storage).putFile(anyString(), anyString(), any(), anyString());
  }

  @Test
  void writesNewAssetWithDigestsAttributesAndResponseBody() throws Exception {
    Fixture fixture = fixture();
    stubUploadedBlob(fixture);
    when(fixture.assetDao.findAssetByPath(1L, PATH)).thenReturn(Optional.empty());
    when(fixture.componentDao.upsertReturningId(any())).thenReturn(22L);
    when(fixture.assetDao.tryInsertAsset(any())).thenReturn(OptionalLong.of(11L));

    RawAssetWriter.Stored stored = fixture.writer.write(
        runtime(), fixture.storage, 1L, PATH,
        new ByteArrayInputStream("body".getBytes(StandardCharsets.UTF_8)),
        null, Map.of("remoteEtag", "etag"), "alice", "127.0.0.1", true);

    assertTrue(stored.created());
    assertEquals(11L, stored.asset().id());
    assertEquals("application/octet-stream", stored.asset().contentType());
    assertEquals(4L, stored.digests().size());
    assertNotNull(stored.digests().sha512());
    assertEquals("etag", stored.blob().attributes().get("remoteEtag"));
    assertEquals("body",
        new String(stored.openBody().readAllBytes(), StandardCharsets.UTF_8));
    verify(fixture.browseNodeDao).upsertPathAncestors(1L, PATH, 11L, 22L);
    verify(fixture.cache).evictAfterCommit(1L, PATH);
  }

  @Test
  void replacesExistingAssetAndMarksOldBlobDeleted() {
    Fixture fixture = fixture();
    stubUploadedBlob(fixture);
    AssetRecord existing = asset(11L, 33L);
    when(fixture.assetDao.findAssetByPath(1L, PATH)).thenReturn(Optional.of(existing));
    when(fixture.assetDao.findBlobById(33L)).thenReturn(Optional.of(blob(33L, "old")));
    when(fixture.componentDao.upsertReturningId(any())).thenReturn(22L);

    RawAssetWriter.Stored stored = fixture.writer.write(
        runtime(), fixture.storage, 1L, PATH,
        new ByteArrayInputStream("body".getBytes(StandardCharsets.UTF_8)),
        "text/plain", Map.of(), "alice", "127.0.0.1");

    assertFalse(stored.created());
    assertEquals(2L, stored.asset().assetBlobId());
    verify(fixture.assetDao).updateAssetBlobBindingAndMetadata(
        eq(11L), eq(22L), eq(2L), eq("raw"), eq("text/plain"),
        eq(4L), any(Instant.class), eq(Map.of("path", PATH)));
    verify(fixture.assetDao).markBlobDeletedIfUnreferenced(33L, "asset replaced");
  }

  @Test
  void updatesConcurrentInsertWinner() {
    Fixture fixture = fixture();
    stubUploadedBlob(fixture);
    AssetRecord winner = asset(12L, 44L);
    when(fixture.assetDao.findAssetByPath(1L, PATH))
        .thenReturn(Optional.empty(), Optional.of(winner));
    when(fixture.assetDao.findBlobById(44L)).thenReturn(Optional.of(blob(44L, "winner")));
    when(fixture.componentDao.upsertReturningId(any())).thenReturn(22L);
    when(fixture.assetDao.tryInsertAsset(any())).thenReturn(OptionalLong.empty());

    RawAssetWriter.Stored stored = fixture.writer.write(
        runtime(), fixture.storage, 1L, PATH,
        new ByteArrayInputStream("body".getBytes(StandardCharsets.UTF_8)),
        "text/plain", Map.of(), "alice", "127.0.0.1");

    assertFalse(stored.created());
    assertEquals(12L, stored.asset().id());
    verify(fixture.assetDao).markBlobDeletedIfUnreferenced(44L, "asset replaced");
  }

  @Test
  void allowOnceInsertConflictFailsInsidePersistenceWithoutLeavingARecoverableBlob(@TempDir Path dir) {
    Fixture fixture = fixture();
    stubUploadedBlob(fixture);
    var registry = mock(BlobStorageRegistry.class);
    when(registry.forBlobStoreId(1L)).thenReturn(fixture.storage);
    when(fixture.storage.stagingDirectory()).thenReturn(Optional.of(dir));
    var service = new RawHostedService(fixture.assetDao, registry, fixture.writer, null, null);
    var repo = new RepositoryRuntime(1L, "raw", RepositoryFormat.RAW, RepositoryType.HOSTED, "raw",
        true, 1L, "ALLOW_ONCE", null, null, true, null, 60, 60, true, "ATTACHMENT", List.of());
    when(fixture.assetDao.tryInsertAsset(any())).thenReturn(OptionalLong.empty());
    var component = persistedComponent(22L);
    var staged = new java.util.concurrent.atomic.AtomicReference<Path>();

    assertThrows(RepositoryExceptions.WritePolicyDenied.class, () -> service.putWithComponent(
        repo, PATH, new ByteArrayInputStream("body".getBytes(StandardCharsets.UTF_8)), "text/plain",
        "alice", null, file -> {
          staged.set(file);
          assertEquals("body", Files.readString(file));
          return new RawHostedService.ComponentMetadata(component, Map.of());
        }));

    verify(fixture.assetDao).tryInsertAsset(any());
    verify(fixture.assetDao, never()).markBlobDeletedIfUnreferenced(anyLong(), anyString());
    verify(fixture.storage).putFile(eq("raw"), eq(PATH), eq(staged.get()), anyString());
    verify(fixture.storage).delete(any());
    assertFalse(Files.exists(staged.get()));
    verifyNoInteractions(fixture.browseNodeDao);
  }

  @Test
  void immutableFileWriteNeverRebindsAConcurrentWinner(@TempDir Path tempDir) throws Exception {
    Fixture fixture = fixture();
    stubUploadedBlob(fixture);
    AssetRecord winner = asset(12L, 44L);
    AssetBlobRecord winnerBlob = blob(44L, "winner");
    when(fixture.assetDao.findAssetByPath(1L, PATH))
        .thenReturn(Optional.empty(), Optional.of(winner));
    when(fixture.assetDao.findBlobById(44L)).thenReturn(Optional.of(winnerBlob));
    when(fixture.componentDao.upsertReturningId(any())).thenReturn(22L);
    when(fixture.assetDao.tryInsertAsset(any())).thenReturn(OptionalLong.empty());
    Path file = Files.writeString(tempDir.resolve("collection.tar.gz"), "body");
    ComponentRecord component = new ComponentRecord(
        null, 1L, RepositoryFormat.RAW, "acme", "tools", "1.0.0", "logical",
        new byte[32], Map.of(), Instant.now());

    RawAssetWriter.Stored stored = fixture.writer.writeFileAtBrowsePathIfAbsent(
        runtime(), fixture.storage, 1L, PATH, file, "application/octet-stream", Map.of(),
        "ansible", "127.0.0.1", component,
        "acme/tools/1.0.0/acme-tools-1.0.0.tar.gz");

    assertFalse(stored.created());
    assertEquals(winner, stored.asset());
    assertEquals(winnerBlob, stored.blob());
    verify(fixture.assetDao, never()).updateAssetBlobBindingAndMetadata(
        anyLong(), any(), anyLong(), anyString(), anyString(), anyLong(), any(), any());
    verify(fixture.assetDao).markBlobDeletedIfUnreferenced(
        2L, "immutable asset insert lost");
    verifyNoInteractions(fixture.browseNodeDao);
  }

  @Test
  void reusesLiveBlobAndRecoversDeletedBlobWithExtraAttributes() {
    Fixture reusable = fixture();
    AssetBlobRecord live = blob(5L, "shared").withAttributes(Map.of("dockerDigest", "sha256:shared"));
    when(reusable.assetDao.findReusableBlobBySha256(eq(1L), anyString(), eq(4L)))
        .thenReturn(Optional.of(live));
    when(reusable.assetDao.findAssetByPath(1L, PATH)).thenReturn(Optional.empty());
    when(reusable.componentDao.upsertReturningId(any())).thenReturn(22L);
    when(reusable.assetDao.tryInsertAsset(any())).thenReturn(OptionalLong.of(11L));

    RawAssetWriter.Stored reused = reusable.writer.write(
        runtime(), reusable.storage, 1L, PATH,
        new ByteArrayInputStream("body".getBytes(StandardCharsets.UTF_8)),
        "text/plain", Map.of(), "alice", "127.0.0.1");

    assertEquals(5L, reused.blob().id());
    assertEquals(reused.digests().sha512(), reused.blob().attributes().get("sha512"));
    assertEquals("sha256:shared", reused.blob().attributes().get("dockerDigest"));
    verify(reusable.assetDao).updateBlobAttributes(5L, reused.blob().attributes());
    verify(reusable.storage, never()).putFile(anyString(), anyString(), any(), anyString());

    Fixture recovered = fixture();
    BlobReference uploaded = new BlobReference("bucket", "uploaded", "sha256", 4L);
    when(recovered.storage.putFile(eq("raw"), eq(PATH), any(Path.class), anyString()))
        .thenReturn(uploaded);
    when(recovered.assetDao.recoverDeletedBlobBySha256(eq(1L), anyString(), eq(4L)))
        .thenReturn(Optional.of(live));
    when(recovered.assetDao.findAssetByPath(1L, PATH)).thenReturn(Optional.empty());
    when(recovered.componentDao.upsertReturningId(any())).thenReturn(22L);
    when(recovered.assetDao.tryInsertAsset(any())).thenReturn(OptionalLong.of(11L));
    when(recovered.assetDao.hasLiveBlobForObjectKeyHash(eq(1L), any())).thenReturn(false);

    RawAssetWriter.Stored restored = recovered.writer.write(
        runtime(), recovered.storage, 1L, PATH,
        new ByteArrayInputStream("body".getBytes(StandardCharsets.UTF_8)),
        "text/plain", Map.of("remoteEtag", "etag"), "proxy", "upstream");

    assertEquals("etag", restored.blob().attributes().get("remoteEtag"));
    assertEquals("sha256:shared", restored.blob().attributes().get("dockerDigest"));
    assertNotNull(restored.blob().attributes().get("sha512"));
    verify(recovered.assetDao).updateBlobAttributes(eq(5L), any());
    verify(recovered.storage).delete(uploaded);
  }

  @Test
  void mergesChecksumsIntoConcurrentInsertWinnerWithoutLosingAttributes() {
    Fixture fixture = fixture();
    stubUploadedBlob(fixture);
    doReturn(blob(2L, "shared").withAttributes(Map.of("dockerDigest", "sha256:shared")))
        .when(fixture.assetDao).insertBlobOrFindExisting(any());
    when(fixture.componentDao.upsertReturningId(any())).thenReturn(22L);
    when(fixture.assetDao.tryInsertAsset(any())).thenReturn(OptionalLong.of(11L));

    RawAssetWriter.Stored stored = fixture.writer.write(
        runtime(), fixture.storage, 1L, PATH,
        new ByteArrayInputStream("body".getBytes(StandardCharsets.UTF_8)),
        "text/plain", Map.of("remoteEtag", "etag"), "proxy", "upstream");

    assertEquals(Map.of("dockerDigest", "sha256:shared", "remoteEtag", "etag",
        "sha512", stored.digests().sha512()), stored.blob().attributes());
    verify(fixture.assetDao).updateBlobAttributes(2L, stored.blob().attributes());
  }

  private static Stream<Arguments> keepAttributeCases() {
    return Stream.of(
        Arguments.of(Map.of(), Map.of(), false),
        Arguments.of(Map.of(), Map.of("remoteEtag", "etag-1"), true),
        Arguments.of(Map.of("expectedSize", 4), Map.of("expectedSize", 4L), false),
        Arguments.of(Map.of("expectedSize", 4L), Map.of("expectedSize", 4), false),
        Arguments.of(Map.of("expectedSize", 3), Map.of("expectedSize", 4L), true),
        Arguments.of(Map.of("expectedSize", 4), Map.of("expectedSize", 4_294_967_300L), true),
        Arguments.of(Map.of("expectedSize", "4"), Map.of("expectedSize", 4L), true),
        Arguments.of(Map.of("expectedSize", 4.5), Map.of("expectedSize", 4L), true),
        Arguments.of(Map.of("expectedSize", 4, "requestedRef", "main"),
            Map.of("expectedSize", 4L, "requestedRef", "release"), true));
  }

  @ParameterizedTest
  @MethodSource("keepAttributeCases")
  void keepOnlyWritesAndEvictsChangedAttributes(
      Map<String, Object> persisted, Map<String, Object> incoming, boolean changed) {
    byte[] body = "body".getBytes(StandardCharsets.UTF_8);
    var priorAttributes = new LinkedHashMap<>(persisted);
    priorAttributes.put("path", PATH);
    AssetRecord prior = new AssetRecord(
        11L, 1L, 22L, 5L, RepositoryFormat.RAW, PATH, new byte[32], "package.har",
        "RAW", "text/plain", (long) body.length, null, Instant.EPOCH, priorAttributes);
    Fixture fixture = fixture();
    stubUploadedBlob(fixture);
    when(fixture.assetDao.findAssetByPath(1L, PATH)).thenReturn(Optional.of(prior));
    when(fixture.assetDao.findBlobById(5L)).thenReturn(Optional.of(blob(5L, "existing")));

    fixture.writer.writeVerifiedWithComponentAtBrowsePathIfAbsent(
        runtime(), fixture.storage, 1L, PATH, new ByteArrayInputStream(body),
        "text/plain", Map.of(), incoming, "alice", "127.0.0.1",
        persistedComponent(22L), PATH, (long) body.length, null, null).discardBody();

    if (changed) {
      var expected = new LinkedHashMap<>(incoming);
      expected.put("path", PATH);
      verify(fixture.assetDao).updateAssetAttributes(11L, expected);
      verify(fixture.cache).evictAfterCommit(1L, PATH);
    } else {
      verify(fixture.assetDao, never()).updateAssetAttributes(anyLong(), any());
      verify(fixture.cache, never()).evictAfterCommit(anyLong(), anyString());
    }
  }

  @Test
  void cleansUploadedBlobWhenMetadataPersistenceFails() {
    Fixture fixture = fixture();
    BlobReference uploaded = new BlobReference("bucket", "uploaded", "sha256", 4L);
    when(fixture.assetDao.findReusableBlobBySha256(eq(1L), anyString(), eq(4L)))
        .thenReturn(Optional.empty());
    when(fixture.storage.putFile(eq("raw"), eq(PATH), any(Path.class), anyString()))
        .thenReturn(uploaded);
    when(fixture.assetDao.findAssetByPath(1L, PATH)).thenReturn(Optional.empty());
    when(fixture.assetDao.insertBlobOrFindExisting(any()))
        .thenThrow(new IllegalStateException("database unavailable"));
    when(fixture.assetDao.hasLiveBlobForObjectKeyHash(eq(1L), any())).thenReturn(false);

    assertThrows(IllegalStateException.class, () -> fixture.writer.write(
        runtime(), fixture.storage, 1L, PATH,
        new ByteArrayInputStream("body".getBytes(StandardCharsets.UTF_8)),
        "text/plain", Map.of(), "alice", "127.0.0.1"));

    verify(fixture.storage).delete(uploaded);
  }

  @ParameterizedTest
  @CsvSource({"true,false,true", "true,true,false", "false,false,false"})
  void cleansFileUploadOnlyAfterOuterRollbackWhenUnreferenced(
      boolean rollback, boolean referenced, boolean deleted, @TempDir Path tempDir) throws Exception {
    Fixture fixture = fixture();
    stubUploadedBlob(fixture);
    when(fixture.assetDao.tryInsertAsset(any())).thenReturn(OptionalLong.of(11L));
    Path file = Files.writeString(tempDir.resolve("package.har"), "body");
    TransactionSynchronizationManager.setActualTransactionActive(true);
    TransactionSynchronizationManager.initSynchronization();
    try {
      RawAssetWriter.Stored stored = fixture.writer.writeFileAtBrowsePathIfAbsent(
          runtime(), fixture.storage, 1L, PATH, file, "application/octet-stream",
          Map.of(), "alice", "127.0.0.1", null, PATH);
      assertTrue(stored.created());
      verify(fixture.storage, never()).delete(any());
      when(fixture.assetDao.hasLiveBlobForObjectKeyHash(eq(1L), any())).thenReturn(referenced);
      var callbacks = TransactionSynchronizationManager.getSynchronizations();
      assertEquals(1, callbacks.size());
      callbacks.forEach(callback -> callback.afterCompletion(rollback
          ? TransactionSynchronization.STATUS_ROLLED_BACK : TransactionSynchronization.STATUS_COMMITTED));
      if (deleted) {
        verify(fixture.storage).delete(any(BlobReference.class));
      } else {
        verify(fixture.storage, never()).delete(any());
      }
      assertTrue(Files.exists(file));
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
  }

  @Test
  void doesNotDeleteReusedBlobOnOuterRollback(@TempDir Path tempDir) throws Exception {
    Fixture fixture = fixture();
    AssetBlobRecord shared = blob(5L, "shared");
    when(fixture.assetDao.findReusableBlobBySha256(eq(1L), anyString(), eq(4L)))
        .thenReturn(Optional.of(shared));
    when(fixture.assetDao.tryInsertAsset(any())).thenReturn(OptionalLong.of(11L));
    Path file = Files.writeString(tempDir.resolve("package.har"), "body");
    TransactionSynchronizationManager.setActualTransactionActive(true);
    TransactionSynchronizationManager.initSynchronization();
    try {
      fixture.writer.writeFileAtBrowsePathIfAbsent(
          runtime(), fixture.storage, 1L, PATH, file, "application/octet-stream",
          Map.of(), "alice", null, null, PATH);
      assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty());
      verifyNoInteractions(fixture.storage);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
  }

  @Test
  void writesUnindexedAssetWithoutCreatingAComponent() {
    Fixture fixture = fixture();
    stubUploadedBlob(fixture);
    when(fixture.assetDao.findAssetByPath(1L, PATH)).thenReturn(Optional.empty());
    when(fixture.assetDao.tryInsertAsset(any())).thenReturn(OptionalLong.of(11L));

    RawAssetWriter.Stored stored = fixture.writer.writeUnindexed(
        runtime(), fixture.storage, 1L, PATH,
        new ByteArrayInputStream("body".getBytes(StandardCharsets.UTF_8)),
        "text/plain", Map.of(), "terraform", null, false);

    assertEquals(null, stored.asset().componentId());
    verifyNoInteractions(fixture.componentDao);
    verify(fixture.browseNodeDao).upsertPathAncestors(1L, PATH, 11L, null);
  }

  @Test
  void writesHiddenProtocolStateWithoutCreatingAComponentOrBrowseNode() {
    Fixture fixture = fixture();
    stubUploadedBlob(fixture);
    when(fixture.assetDao.findAssetByPath(1L, PATH)).thenReturn(Optional.empty());
    when(fixture.assetDao.tryInsertAsset(any())).thenReturn(OptionalLong.of(11L));

    RawAssetWriter.Stored stored = fixture.writer.writeHidden(
        runtime(), fixture.storage, 1L, PATH,
        new ByteArrayInputStream("body".getBytes(StandardCharsets.UTF_8)),
        "text/plain", Map.of(), "conan", null, false);

    assertEquals(null, stored.asset().componentId());
    verifyNoInteractions(fixture.componentDao, fixture.browseNodeDao);
  }

  @Test
  void writesAssetAgainstAnExplicitLogicalComponent() {
    Fixture fixture = fixture();
    stubUploadedBlob(fixture);
    when(fixture.assetDao.findAssetByPath(1L, PATH)).thenReturn(Optional.empty());
    when(fixture.assetDao.tryInsertAsset(any())).thenReturn(OptionalLong.of(11L));
    when(fixture.componentDao.upsertReturningId(any())).thenReturn(77L);
    ComponentRecord component = new ComponentRecord(
        null, 1L, RepositoryFormat.RAW, "docs", "logical", "1.0.0", "logical",
        new byte[32], Map.of("browsePath", "docs/logical/1.0.0"), Instant.now());

    RawAssetWriter.Stored stored = fixture.writer.writeWithComponent(
        runtime(), fixture.storage, 1L, PATH,
        new ByteArrayInputStream("body".getBytes(StandardCharsets.UTF_8)),
        "text/plain", Map.of(), "terraform", null, component, false);

    assertEquals(77L, stored.asset().componentId());
    verify(fixture.componentDao).upsertReturningId(component);
    ArgumentCaptor<AssetRecord> inserted = ArgumentCaptor.forClass(AssetRecord.class);
    verify(fixture.assetDao).tryInsertAsset(inserted.capture());
    assertEquals(77L, inserted.getValue().componentId());
    verify(fixture.browseNodeDao).upsertPathAncestors(1L, PATH, 11L, 77L);
  }

  @Test
  void indexesProxyAssetAtLogicalBrowsePathWithoutChangingItsStoragePath() {
    Fixture fixture = fixture();
    stubUploadedBlob(fixture);
    when(fixture.assetDao.findAssetByPath(1L, PATH)).thenReturn(Optional.empty());
    when(fixture.assetDao.tryInsertAsset(any())).thenReturn(OptionalLong.of(11L));
    when(fixture.componentDao.upsertReturningId(any())).thenReturn(77L);
    String browsePath = "noarch/demo/1.0/demo-1.0-py312_0.conda";
    ComponentRecord component = new ComponentRecord(
        null, 1L, RepositoryFormat.RAW, "noarch", "demo", "1.0", "conda-package",
        new byte[32], Map.of("browsePath", browsePath), Instant.now());

    RawAssetWriter.Stored stored = fixture.writer.writeWithComponentAtBrowsePath(
        runtime(), fixture.storage, 1L, PATH,
        new ByteArrayInputStream("body".getBytes(StandardCharsets.UTF_8)),
        "application/octet-stream", Map.of(), "proxy", null, component, browsePath, false);

    assertEquals(PATH, stored.asset().path());
    verify(fixture.browseNodeDao).upsertPathAncestors(1L, browsePath, 11L, 77L);
    verify(fixture.browseNodeDao, never()).upsertPathAncestors(1L, PATH, 11L, 77L);
  }

  @Test
  void writesFileAtAProtocolPathAndIndexesOnlyItsLogicalBrowsePath(@TempDir Path tempDir)
      throws Exception {
    Fixture fixture = fixture();
    stubUploadedBlob(fixture);
    when(fixture.assetDao.findAssetByPath(1L, PATH)).thenReturn(Optional.empty());
    when(fixture.assetDao.tryInsertAsset(any())).thenReturn(OptionalLong.of(11L));
    when(fixture.componentDao.upsertReturningId(any())).thenReturn(77L);
    Path file = Files.writeString(tempDir.resolve("collection.tar.gz"), "body");
    ComponentRecord component = new ComponentRecord(
        null, 1L, RepositoryFormat.RAW, "acme", "tools", "1.0.0", "logical",
        new byte[32], Map.of(), Instant.now());

    RawAssetWriter.Stored stored = fixture.writer.writeFileAtBrowsePath(
        runtime(), fixture.storage, 1L, PATH, file, "application/octet-stream", Map.of(),
        "ansible", "127.0.0.1", component, "acme/tools/1.0.0/acme-tools-1.0.0.tar.gz");

    assertEquals(PATH, stored.asset().path());
    verify(fixture.browseNodeDao).upsertPathAncestors(
        1L, "acme/tools/1.0.0/acme-tools-1.0.0.tar.gz", 11L, 77L);
    verify(fixture.browseNodeDao, never()).upsertPathAncestors(1L, PATH, 11L, 77L);
  }

  @Test
  void linksAnExistingRepositoryBlobWithoutUploadingOrHashingItAgain() {
    Fixture fixture = fixture();
    AssetBlobRecord existingBlob = blob(5L, "staging");
    when(fixture.assetDao.findReusableBlobBySha256(1L, "sha256", 4L))
        .thenReturn(Optional.of(existingBlob));
    when(fixture.assetDao.findAssetByPath(1L, PATH)).thenReturn(Optional.empty());
    when(fixture.componentDao.upsertReturningId(any())).thenReturn(77L);
    when(fixture.assetDao.tryInsertAsset(any())).thenReturn(OptionalLong.of(11L));
    ComponentRecord component = new ComponentRecord(
        null, 1L, RepositoryFormat.RAW, "acme", "tools", "1.0.0", "logical",
        new byte[32], Map.of(), Instant.now());

    RawAssetWriter.Stored stored = fixture.writer.linkExistingBlobAtBrowsePathIfAbsent(
        runtime(), fixture.storage, 1L, PATH, existingBlob, "application/octet-stream",
        "ansible", "127.0.0.1", component,
        "acme/tools/1.0.0/acme-tools-1.0.0.tar.gz");

    assertTrue(stored.created());
    assertEquals(existingBlob, stored.blob());
    assertEquals("sha256", stored.digests().sha256());
    verifyNoInteractions(fixture.storage);
    verify(fixture.browseNodeDao).upsertPathAncestors(
        1L, "acme/tools/1.0.0/acme-tools-1.0.0.tar.gz", 11L, 77L);
  }

  @Test
  void rejectsLinkingABlobOutsideTheRepositoryBlobStore() {
    Fixture fixture = fixture();

    assertThrows(IllegalArgumentException.class,
        () -> fixture.writer.linkExistingBlobAtBrowsePathIfAbsent(
            runtime(), fixture.storage, 1L, PATH, null, "application/octet-stream",
            "ansible", null, null, PATH));
    assertThrows(IllegalArgumentException.class,
        () -> fixture.writer.linkExistingBlobAtBrowsePathIfAbsent(
            runtime(), fixture.storage, 1L, PATH,
            new AssetBlobRecord(
                5L, 2L, "blob://bucket/staging", null, "staging", null,
                "sha1", "sha256", "md5", 4L, "application/octet-stream", "ansible", null,
                Instant.EPOCH, Instant.EPOCH, Map.of()),
            "application/octet-stream", "ansible", null, null, PATH));
  }

  @Test
  void publishesVerifiedImmutableContentAgainstAnExistingComponent() throws Exception {
    Fixture fixture = fixture();
    stubUploadedBlob(fixture);
    when(fixture.assetDao.findAssetByPath(1L, PATH)).thenReturn(Optional.empty());
    when(fixture.assetDao.tryInsertAsset(any())).thenReturn(OptionalLong.of(11L));
    byte[] body = "body".getBytes(StandardCharsets.UTF_8);
    ComponentRecord component = persistedComponent(77L);

    RawAssetWriter.Stored stored = fixture.writer.writeVerifiedWithComponentAtBrowsePathIfAbsent(
        runtime(), fixture.storage, 1L, PATH, new ByteArrayInputStream(body),
        "text/plain", Map.of("upstream", "huggingface"), Map.of("fileKind", "OTHER"),
        "proxy", null, component, "logical/model/body",
        (long) body.length, sha256(body), gitOid(body));

    assertTrue(stored.created());
    assertEquals(77L, stored.asset().componentId());
    assertEquals("OTHER", stored.asset().attributes().get("fileKind"));
    assertEquals("huggingface", stored.blob().attributes().get("upstream"));
    assertNotNull(stored.responseFile());
    assertEquals("body", new String(stored.openBody().readAllBytes(), StandardCharsets.UTF_8));
    verifyNoInteractions(fixture.componentDao);
    verify(fixture.browseNodeDao).upsertPathAncestors(
        1L, "logical/model/body", 11L, 77L);
  }

  @Test
  void immutablePublishReturnsConcurrentWinnerAndRefreshesItsAttributes() throws Exception {
    Fixture fixture = fixture();
    stubUploadedBlob(fixture);
    AssetRecord winner = asset(12L, 44L);
    AssetBlobRecord winnerBlob = blob(44L, "winner");
    when(fixture.assetDao.findAssetByPath(1L, PATH)).thenReturn(Optional.of(winner));
    when(fixture.assetDao.findBlobById(44L)).thenReturn(Optional.of(winnerBlob));
    byte[] body = "body".getBytes(StandardCharsets.UTF_8);

    RawAssetWriter.Stored stored = fixture.writer.writeVerifiedWithComponentAtBrowsePathIfAbsent(
        runtime(), fixture.storage, 1L, PATH, new ByteArrayInputStream(body),
        "text/plain", Map.of(), Map.of("fileKind", "OTHER"), "proxy", null,
        persistedComponent(77L), "logical/model/body", (long) body.length, sha256(body), null);

    assertFalse(stored.created());
    assertEquals(12L, stored.asset().id());
    assertEquals("OTHER", stored.asset().attributes().get("fileKind"));
    verify(fixture.assetDao).updateAssetAttributes(
        12L, Map.of("path", PATH, "fileKind", "OTHER"));
  }

  @Test
  void immutablePublishRejectsSizeHashGitOidAndComponentMismatches() throws Exception {
    byte[] body = "body".getBytes(StandardCharsets.UTF_8);
    assertVerifiedFailure(body, 5L, sha256(body), null, persistedComponent(77L));
    assertVerifiedFailure(body, 4L, "a".repeat(64), null, persistedComponent(77L));
    assertVerifiedFailure(body, 4L, sha256(body), "a".repeat(40), persistedComponent(77L));
    assertVerifiedFailure(body, 4L, sha256(body), "abc", persistedComponent(77L));
    assertVerifiedFailure(body, 4L, sha256(body), null,
        new ComponentRecord(
            77L, 2L, RepositoryFormat.RAW, "docs", "logical", "1.0.0", "logical",
            new byte[32], Map.of(), Instant.now()));
  }

  @Test
  void deleteMissingAssetIsNoOp() {
    Fixture fixture = fixture();

    assertEquals(0, fixture.writer.deleteAsset(runtime(), fixture.storage, "missing"));

    verifyNoInteractions(fixture.componentDao, fixture.browseNodeDao, fixture.cache);
  }

  @Test
  void deletesAssetMetadataAndUnreferencedBlob() {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime();
    AssetRecord asset = new AssetRecord(
        11L, runtime.id(), 22L, 33L, RepositoryFormat.RAW, "docs/file.txt", null,
        "file.txt", "raw", "text/plain", 4L, null, Instant.EPOCH, Map.of());
    when(fixture.assetDao.findAssetByPath(runtime.id(), "docs/file.txt"))
        .thenReturn(Optional.of(asset));
    when(fixture.assetDao.deleteAssetById(11L)).thenReturn(1);

    assertEquals(1, fixture.writer.deleteAsset(
        runtime, fixture.storage, "docs/file.txt"));

    verify(fixture.browseNodeDao).deleteByAssetId(11L);
    verify(fixture.assetDao).deleteAssetById(11L);
    verify(fixture.assetDao).markBlobDeletedIfUnreferenced(33L, "asset unlinked");
    verify(fixture.componentDao).deleteIfNoAssets(22L);
    verify(fixture.cache).evictAfterCommit(runtime.id(), "docs/file.txt");
  }

  @Test
  void deletesByIdOnlyWhenAssetBelongsToRawRepository() {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime();
    AssetRecord asset = new AssetRecord(
        11L, runtime.id(), 22L, 33L, RepositoryFormat.RAW, "docs/file.txt", null,
        "file.txt", "raw", "text/plain", 4L, null, Instant.EPOCH, Map.of());
    when(fixture.assetDao.findAssetById(11L)).thenReturn(Optional.of(asset));
    when(fixture.assetDao.deleteAssetById(11L)).thenReturn(1, 0);

    assertEquals(1, fixture.writer.deleteAssetById(runtime, 11L));
    assertEquals(0, fixture.writer.deleteAssetById(runtime, 11L));

    verify(fixture.assetDao, org.mockito.Mockito.times(2)).deleteAssetById(11L);
    verify(fixture.assetDao).markBlobDeletedIfUnreferenced(33L, "asset unlinked");
    verify(fixture.componentDao).deleteIfNoAssets(22L);
    verify(fixture.cache).evictAfterCommit(runtime.id(), "docs/file.txt");
  }

  private static Fixture fixture() {
    AssetDao assetDao = mock(AssetDao.class);
    ComponentDao componentDao = mock(ComponentDao.class);
    BrowseNodeDao browseNodeDao = mock(BrowseNodeDao.class);
    AssetMetadataCache cache = mock(AssetMetadataCache.class);
    BlobStorage storage = mock(BlobStorage.class);
    return new Fixture(
        assetDao,
        componentDao,
        browseNodeDao,
        cache,
        storage,
        new RawAssetWriter(assetDao, componentDao, browseNodeDao, cache, null));
  }

  @Test
  void stagedBlobIsPersistedWithoutLiveRows() {
    Fixture fixture = fixture();
    stubUploadedBlob(fixture);

    AssetBlobRecord blob = fixture.writer.storeStagedBlob(runtime(), fixture.storage, 1L, PATH,
        new ByteArrayInputStream("body".getBytes(StandardCharsets.UTF_8)), "text/plain",
        Map.of("stagingItem", "7"), "alice", "127.0.0.1");

    assertNotNull(blob);
    assertEquals(2L, blob.id());
    // The whole point of a staged write: no asset, component or browse row is created.
    verify(fixture.assetDao, never()).tryInsertAsset(any());
    verifyNoInteractions(fixture.componentDao);
    verifyNoInteractions(fixture.browseNodeDao);
    verify(fixture.assetDao, never()).hasLiveBlobForObjectKeyHash(anyLong(), any());
    verify(fixture.storage, never()).delete(any());
  }

  @Test
  void stagedFileBlobIsPersistedWithoutLiveRows(@TempDir Path directory) throws Exception {
    Fixture fixture = fixture();
    when(fixture.storage.putFile(eq("raw"), anyString(), any(Path.class), anyString()))
        .thenAnswer(invocation -> new BlobReference(
            "bucket", invocation.getArgument(1), invocation.getArgument(3), 4L));
    when(fixture.assetDao.insertBlobOrFindExisting(any()))
        .thenAnswer(invocation -> ((AssetBlobRecord) invocation.getArgument(0)).withId(2L));
    Path file = Files.writeString(directory.resolve("content.apk"), "body");

    AssetBlobRecord blob = fixture.writer.storeStagedBlobFile(runtime(), fixture.storage, 1L, PATH,
        file, "application/octet-stream", Map.of(), "alice", "127.0.0.1");

    assertNotNull(blob);
    verify(fixture.assetDao, never()).tryInsertAsset(any());
    verifyNoInteractions(fixture.componentDao);
    verifyNoInteractions(fixture.browseNodeDao);
  }

  @Test
  void aFailedStagedPersistReleasesTheUploadedBlob() {
    Fixture fixture = fixture();
    stubUploadedBlob(fixture);
    when(fixture.assetDao.findReusableBlobBySha256(anyLong(), anyString(), anyLong()))
        .thenReturn(Optional.empty());
    org.mockito.Mockito.doThrow(new IllegalStateException("insert failed"))
        .when(fixture.assetDao).insertBlobOrFindExisting(any());
    when(fixture.assetDao.hasLiveBlobForObjectKeyHash(anyLong(), any())).thenReturn(false);

    assertThrows(IllegalStateException.class, () -> fixture.writer.storeStagedBlob(
        runtime(), fixture.storage, 1L, PATH,
        new ByteArrayInputStream("body".getBytes(StandardCharsets.UTF_8)), "text/plain",
        Map.of(), "alice", "127.0.0.1"));

    // The upload is not left orphaned in the object store.
    verify(fixture.storage).delete(any());
  }

  private static void stubUploadedBlob(Fixture fixture) {
    when(fixture.assetDao.findReusableBlobBySha256(eq(1L), anyString(), anyLong()))
        .thenReturn(Optional.empty());
    when(fixture.storage.putFile(eq("raw"), anyString(), any(Path.class), anyString()))
        .thenAnswer(invocation -> new BlobReference(
            "bucket", invocation.getArgument(1), invocation.getArgument(3), 4L));
    when(fixture.assetDao.insertBlobOrFindExisting(any()))
        .thenAnswer(invocation -> ((AssetBlobRecord) invocation.getArgument(0)).withId(2L));
  }

  private static void assertVerifiedFailure(
      byte[] body,
      Long expectedSize,
      String expectedSha256,
      String expectedGitOid,
      ComponentRecord component) {
    Fixture fixture = fixture();
    stubUploadedBlob(fixture);
    when(fixture.assetDao.findAssetByPath(1L, PATH)).thenReturn(Optional.empty());
    when(fixture.assetDao.tryInsertAsset(any())).thenReturn(OptionalLong.of(11L));

    assertThrows(IllegalArgumentException.class, () ->
        fixture.writer.writeVerifiedWithComponentAtBrowsePathIfAbsent(
            runtime(), fixture.storage, 1L, PATH, new ByteArrayInputStream(body),
            "text/plain", Map.of(), Map.of(), "proxy", null, component, PATH,
            expectedSize, expectedSha256, expectedGitOid));
  }

  private static ComponentRecord persistedComponent(long id) {
    return new ComponentRecord(
        id, 1L, RepositoryFormat.RAW, "docs", "logical", "1.0.0", "logical",
        new byte[32], Map.of(), Instant.now());
  }

  private static String sha256(byte[] value) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
  }

  private static String gitOid(byte[] value) throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-1");
    digest.update(("blob " + value.length + "\0").getBytes(StandardCharsets.UTF_8));
    digest.update(value);
    return HexFormat.of().formatHex(digest.digest());
  }

  private static RepositoryRuntime runtime() {
    return new RepositoryRuntime(
        1L, "raw", RepositoryFormat.RAW, RepositoryType.HOSTED, "raw", true, 1L,
        "ALLOW", null, null, true, null, 60, 60, true, "ATTACHMENT", List.of());
  }

  private static AssetRecord asset(long id, long blobId) {
    return new AssetRecord(
        id, 1L, 22L, blobId, RepositoryFormat.RAW, PATH, null,
        "file.txt", "raw", "text/plain", 4L, null, Instant.EPOCH, Map.of());
  }

  private static AssetBlobRecord blob(long id, String objectKey) {
    return new AssetBlobRecord(
        id, 1L, "blob://bucket/" + objectKey, null, objectKey, null,
        "sha1", "sha256", "md5", 4L, "text/plain", "user", "127.0.0.1",
        Instant.EPOCH, Instant.EPOCH, Map.of());
  }

  private record Fixture(
      AssetDao assetDao,
      ComponentDao componentDao,
      BrowseNodeDao browseNodeDao,
      AssetMetadataCache cache,
      BlobStorage storage,
      RawAssetWriter writer) {
  }
}
