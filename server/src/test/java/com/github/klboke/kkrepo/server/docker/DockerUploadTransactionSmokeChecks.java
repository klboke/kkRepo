package com.github.klboke.kkrepo.server.docker;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.core.*;
import com.github.klboke.kkrepo.persistence.jdbc.api.*;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.*;
import com.github.klboke.kkrepo.protocol.docker.*;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.transaction.TransientTransactionRetry;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import javax.sql.DataSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Both database smoke jobs run the actual DAOs, transaction manager and blob publication path. */
public final class DockerUploadTransactionSmokeChecks {
  public record Persistence(PersistenceStores stores, PlatformTransactionManager manager) {}

  public static void verify(HikariDataSource source, Function<DataSource, Persistence> factory) throws Exception {
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(source.getJdbcUrl());
    config.setUsername(source.getUsername());
    config.setPassword(source.getPassword());
    config.setMaximumPoolSize(1);
    config.setMinimumIdle(0);
    config.setConnectionTimeout(1000);
    config.setLeakDetectionThreshold(2000);
    config.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
    try (var pool = new HikariDataSource(config)) {
      var persistence = factory.apply(pool);
      var fixture = new Fixture(pool, persistence);
      fixture.verifySlowIo();
      fixture.verifyLostAppend(false);
      fixture.verifyLostAppend(true);
      fixture.verifyCancelledCompletion();
      fixture.verifyWholePutFencesConcurrentChanges();
      fixture.verifyFinalChunkFencesConcurrentChanges();
      fixture.verifyFinalChunkRetry();
      fixture.verifyChangedCompletion();
      fixture.verifyConcurrentCompletion(true);
      fixture.verifyConcurrentCompletion(false);
      fixture.verifyReusableBlobCompletion();
      fixture.verifyDeletedReuseFallback(false);
      fixture.verifyDeletedReuseFallback(true);
      fixture.verifyRollbackAndRetry();
      fixture.verifySinglePatchRollbackAndRetry();
      fixture.verifyInvalidDigest();
      fixture.verifyOuterTransactionRejected();
    }
  }

  private static final class Fixture {
    final HikariDataSource pool;
    final PersistenceStores stores;
    final TransientTransactionRetry transactions;
    final RepositoryRuntime runtime;
    final DockerBlobStore blobs;
    final DockerUploadService first;
    final DockerUploadService second;
    final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    final AtomicReference<Consumer<String>> intercept = new AtomicReference<>(ignored -> {});
    final AtomicInteger puts = new AtomicInteger();

    Fixture(HikariDataSource pool, Persistence persistence) throws Exception {
      this.pool = pool;
      stores = persistence.stores();
      transactions = new TransientTransactionRetry(persistence.manager(), 3, 0);
      long store = stores.blobStores().insert(new BlobStoreRecord(null, "docker-slow-storage", "file",
          null, null, null, null, Map.of()));
      long repository = stores.repositories().insert(new RepositoryRecord(null, "docker-slow-upload",
          RepositoryFormat.DOCKER, RepositoryType.HOSTED, "docker-hosted", true, store, null,
          null, null, null, null, false, Map.of()));
      runtime = new RepositoryRuntime(repository, "docker-slow-upload", RepositoryFormat.DOCKER,
          RepositoryType.HOSTED, "docker-hosted", true, store, "ALLOW", null, null, true,
          null, null, null, List.of());
      BlobStorage storage = mock(BlobStorage.class);
      when(storage.putFile(anyString(), anyString(), any(Path.class), anyString())).thenAnswer(call -> {
        io("chunk");
        byte[] bytes = Files.readAllBytes(call.getArgument(2));
        return save(bytes, call.getArgument(3));
      });
      when(storage.put(anyString(), anyString(), any(InputStream.class), anyLong(), anyString())).thenAnswer(call -> {
        io("blob"); puts.incrementAndGet();
        return save(((InputStream) call.getArgument(2)).readAllBytes(), call.getArgument(4));
      });
      when(storage.get(any())).thenAnswer(call -> {
        io("read");
        byte[] bytes = objects.get(((BlobReference) call.getArgument(0)).objectKey());
        return bytes == null ? Optional.empty() : Optional.of(new ByteArrayInputStream(bytes) {
          @Override public synchronized int read(byte[] b, int off, int len) { io("read-body"); return super.read(b, off, len); }
        });
      });
      doAnswer(call -> { io("delete"); objects.remove(((BlobReference) call.getArgument(0)).objectKey()); return null; })
          .when(storage).delete(any());
      var registry = mock(BlobStorageRegistry.class);
      when(registry.forBlobStoreId(store)).thenReturn(storage);
      blobs = new DockerBlobStore(stores.assets(), registry, mock(AssetMetadataCache.class), transactions);
      first = service(stores.dockerUploads(), persistence.manager());
      second = service(stores.dockerUploads(), persistence.manager());
    }

    DockerUploadService service(DockerUploadDao dao, PlatformTransactionManager manager) {
      var target = new DockerUploadService(dao, blobs, null, 3600, null, transactions);
      var proxy = new ProxyFactory(target);
      proxy.setProxyTargetClass(true);
      proxy.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
      return (DockerUploadService) proxy.getProxy();
    }

    void io(String operation) {
      assertFalse(TransactionSynchronizationManager.isActualTransactionActive(), operation + " must not hold a transaction");
      assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections(), operation + " must not borrow a connection");
      intercept.get().accept(operation);
    }

    BlobReference save(byte[] bytes, String hash) {
      String key = UUID.randomUUID().toString();
      objects.put(key, bytes);
      return new BlobReference("test", key, hash, bytes.length);
    }

    String start() { return first.start(runtime, "test/image", null, null, null, "test", "127.0.0.1").uuid(); }
    void append(DockerUploadService service, String id, String data) {
      service.append(runtime, id, input(data), (long) data.length(), null);
    }
    DockerUploadService.CompleteResult complete(DockerUploadService service, String id, String data) {
      return service.complete(runtime, id, input(""), 0L, null, digest(data), "test", "127.0.0.1");
    }

    void verifySlowIo() throws Exception {
      String id = start();
      // A multi-chunk upload still needs a final storage write.
      append(first, id, "slow-");
      append(second, id, "final");
      var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("com.zaxxer.hikari.pool.ProxyLeakTask");
      var logs = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
      logs.start(); logger.addAppender(logs);
      try {
        blocked("blob", () -> complete(first, id, "slow-final"), () -> {
          // Hold storage longer than the real Hikari threshold while another request uses the only connection.
          try (var connection = pool.getConnection(); var query = connection.createStatement()) {
            assertTrue(query.execute("SELECT 1"));
          }
          Thread.sleep(2200);
          assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
        }, null);
        assertTrue(logs.list.stream().noneMatch(event -> event.getFormattedMessage().contains("Connection leak detection triggered")));
      } finally { logger.detachAppender(logs); logs.stop(); }
      assertEquals("COMPLETED", stores.dockerUploads().findSession(id).orElseThrow().status());
    }

    void verifyLostAppend(boolean emptyWinner) throws Exception {
      String id = start();
      int before = objects.size();
      blocked("chunk", () -> { append(first, id, "loser"); return null; },
          () -> append(second, id, emptyWinner ? "" : "winner"), DockerErrorCode.BLOB_UPLOAD_INVALID);
      assertEquals(1, stores.dockerUploads().listChunks(id).size());
      assertEquals(emptyWinner ? 0 : 6, stores.dockerUploads().findSession(id).orElseThrow().nextOffset());
      assertEquals(before + 1, objects.size(), "losing staged chunk must be discarded");
    }

    void verifyCancelledCompletion() throws Exception {
      String id = start(); append(first, id, "cancelled");
      int before = objects.size();
      blocked("read-body", () -> complete(first, id, "cancelled"),
          () -> second.cancel(runtime, id), DockerErrorCode.BLOB_UPLOAD_UNKNOWN);
      assertNotNull(stores.dockerUploads().listChunks(id).getFirst().blobRef());
      assertEquals("CANCELLED", stores.dockerUploads().findSession(id).orElseThrow().status());
      assertTrue(blobs.findBlob(runtime, digest("cancelled")).isEmpty());
      assertEquals(before, objects.size());
    }

    void verifyWholePutFencesConcurrentChanges() throws Exception {
      String cancelled = start();
      int before = objects.size();
      blocked("blob", () -> first.complete(runtime, cancelled, input("whole"), 5L, null, digest("whole"),
          "test", "127.0.0.1"), () -> second.cancel(runtime, cancelled), DockerErrorCode.BLOB_UPLOAD_UNKNOWN);
      assertEquals(before, objects.size());
      String changed = start();
      blocked("blob", () -> first.complete(runtime, changed, input("whole"), 5L, null, digest("whole"),
          "test", "127.0.0.1"), () -> append(second, changed, ""), DockerErrorCode.BLOB_UPLOAD_INVALID);
      assertEquals(1, stores.dockerUploads().listChunks(changed).size());
      assertEquals(before + 1, objects.size(), "only the winning zero-byte chunk may survive");
      assertTrue(blobs.findBlob(runtime, digest("whole")).isEmpty());
    }

    void verifyFinalChunkFencesConcurrentChanges() throws Exception {
      String cancelled = start();
      append(first, cancelled, "old-");
      int before = objects.size();
      blocked("read-body", () -> first.complete(runtime, cancelled, input("end"), 3L, "4-6",
          digest("old-end"), "test", "127.0.0.1"), () -> second.cancel(runtime, cancelled),
          DockerErrorCode.BLOB_UPLOAD_UNKNOWN);
      assertEquals(before, objects.size(), "cancelled PUT must discard the unpublished blob");
      assertTrue(blobs.findBlob(runtime, digest("old-end")).isEmpty());

      String changed = start();
      append(first, changed, "new-");
      blocked("read-body", () -> first.complete(runtime, changed, input("end"), 3L, "4-6",
          digest("new-end"), "test", "127.0.0.1"), () -> append(second, changed, ""),
          DockerErrorCode.BLOB_UPLOAD_INVALID);
      assertEquals(before + 2, objects.size(), "only the two PATCH objects may survive");
      assertTrue(blobs.findBlob(runtime, digest("new-end")).isEmpty());
      assertEquals(4L, stores.dockerUploads().findSession(changed).orElseThrow().nextOffset());
    }

    void verifyFinalChunkRetry() {
      String id = start();
      append(first, id, "a");
      append(second, id, "bc");
      var chunks = stores.dockerUploads().listChunks(id);
      int before = objects.size();
      var digest = digest("abcdef");
      var truncated = assertThrows(DockerProtocolException.class, () -> first.complete(runtime, id,
          input("de"), 3L, "3-5", digest, "test", "127.0.0.1"));
      assertEquals(DockerErrorCode.SIZE_INVALID, truncated.code());
      var error = assertThrows(DockerProtocolException.class, () -> first.complete(runtime, id,
          input("bad"), 3L, "3-5", digest, "test", "127.0.0.1"));
      assertEquals(DockerErrorCode.DIGEST_INVALID, error.code());
      assertEquals(3L, stores.dockerUploads().findSession(id).orElseThrow().nextOffset());
      assertEquals(chunks, stores.dockerUploads().listChunks(id));
      assertEquals(before, objects.size());
      assertTrue(blobs.findBlob(runtime, digest).isEmpty());

      second.complete(runtime, id, input("def"), 3L, "3-5", digest, "test", "127.0.0.1");
      var completed = stores.dockerUploads().findSession(id).orElseThrow();
      assertEquals("COMPLETED", completed.status());
      assertEquals(6L, completed.nextOffset());
      assertEquals(chunks, stores.dockerUploads().listChunks(id), "only PATCH chunks need cleanup");
      assertEquals(before + 1, objects.size(), "the final PUT should write just the assembled blob");
      var blob = blobs.findBlob(runtime, digest).orElseThrow().blob();
      assertArrayEquals("abcdef".getBytes(java.nio.charset.StandardCharsets.UTF_8), objects.get(blob.objectKey()));
    }

    void verifyChangedCompletion() throws Exception {
      String id = start(); append(first, id, "changing");
      blocked("read-body", () -> complete(first, id, "changing"),
          () -> append(second, id, "tail"), DockerErrorCode.BLOB_UPLOAD_INVALID);
      assertEquals(12, stores.dockerUploads().findSession(id).orElseThrow().nextOffset());
      assertTrue(blobs.findBlob(runtime, digest("changing")).isEmpty());
      complete(second, id, "changingtail");
    }

    void verifyConcurrentCompletion(boolean singlePatch) throws Exception {
      String id = start();
      String data = singlePatch ? "race-single" : "race-multi";
      if (singlePatch) {
        append(first, id, data);
      } else {
        append(first, id, "race-");
        append(first, id, "multi");
      }
      var chunk = stores.dockerUploads().listChunks(id).getFirst();
      int before = objects.size();
      blocked(singlePatch ? "read-body" : "blob", () -> complete(first, id, data),
          () -> complete(second, id, data), DockerErrorCode.BLOB_UPLOAD_UNKNOWN);
      var winner = blobs.findBlob(runtime, digest(data)).orElseThrow().blob();
      assertArrayEquals(data.getBytes(java.nio.charset.StandardCharsets.UTF_8), objects.get(winner.objectKey()));
      if (singlePatch) {
        assertEquals(chunk.objectKey(), winner.objectKey());
        assertNull(stores.dockerUploads().listChunks(id).getFirst().blobRef());
        assertEquals(before, objects.size());
      } else {
        assertEquals(before + 1, objects.size(), "cleanup must preserve the winner's object");
      }
    }

    void verifyReusableBlobCompletion() throws Exception {
      String original = start(); append(first, original, "reusable");
      complete(first, original, "reusable");
      var originalBlob = blobs.findBlob(runtime, digest("reusable")).orElseThrow().blob();
      int priorPuts = puts.get();

      String reused = start(); append(second, reused, "reusable");
      complete(second, reused, "reusable");
      assertEquals("COMPLETED", stores.dockerUploads().findSession(reused).orElseThrow().status());
      assertEquals(originalBlob.id(), blobs.findBlob(runtime, digest("reusable")).orElseThrow().blob().id());
      assertNotNull(stores.dockerUploads().listChunks(reused).getFirst().blobRef(),
          "the redundant PATCH object must remain eligible for cleanup");
      assertEquals(priorPuts, puts.get(), "reuse must verify uploaded chunks without writing another final blob");

      String cancelled = start(); append(first, cancelled, "reusable");
      int before = objects.size();
      // Even without a final storage PUT, reuse must revalidate the session after reading/verifying bytes.
      blocked("read-body", () -> complete(first, cancelled, "reusable"),
          () -> second.cancel(runtime, cancelled), DockerErrorCode.BLOB_UPLOAD_UNKNOWN);
      assertEquals("CANCELLED", stores.dockerUploads().findSession(cancelled).orElseThrow().status());
      assertEquals(priorPuts, puts.get());
      assertEquals(before, objects.size(), "a rejected reuse must preserve the published blob and its chunks");
      assertTrue(objects.containsKey(originalBlob.objectKey()));

      String invalid = start(); append(first, invalid, "tampered");
      var failure = assertThrows(DockerProtocolException.class, () -> complete(first, invalid, "reusable"));
      assertEquals(DockerErrorCode.DIGEST_INVALID, failure.code());
      assertEquals("STARTED", stores.dockerUploads().findSession(invalid).orElseThrow().status());
      assertEquals(originalBlob.id(), blobs.findBlob(runtime, digest("reusable")).orElseThrow().blob().id());
      assertEquals(priorPuts, puts.get(), "reuse must reject invalid bytes before publishing metadata");
    }

    void verifyDeletedReuseFallback(boolean collectBeforePublication) throws Exception {
      String data = collectBeforePublication ? "collected-reuse" : "soft-deleted-reuse";
      String original = start(); append(first, original, data); complete(first, original, data);
      var oldBlob = blobs.findBlob(runtime, digest(data)).orElseThrow().blob();
      String replacement = start();
      int priorPuts = puts.get();
      var body = new ByteArrayInputStream(data.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
        @Override public synchronized int read(byte[] bytes, int offset, int length) {
          io("direct-body");
          return super.read(bytes, offset, length);
        }
      };
      blocked("direct-body", () -> first.complete(runtime, replacement, body, (long) data.length(),
          null, digest(data), "test", "127.0.0.1"), () -> {
        transactions.execute("Delete original blob during verification", () -> blobs.deleteBlob(runtime, digest(data)));
        assertTrue(stores.assets().findReusableBlobBySha256(runtime.blobStoreId(), digest(data).hex(), data.length()).isEmpty());
        if (collectBeforePublication) collectDeletedBlob(oldBlob);
      }, null);

      var published = blobs.findBlob(runtime, digest(data)).orElseThrow().blob();
      assertNotEquals(oldBlob.id(), published.id(), "completion must never rebind the soft-deleted row");
      assertNotEquals(oldBlob.objectKey(), published.objectKey());
      assertEquals(priorPuts + 1, puts.get(), "deleted reuse must fall back to one new object write outside the transaction");
      var session = stores.dockerUploads().findSession(replacement).orElseThrow();
      assertEquals("COMPLETED", session.status());
      assertEquals(data.length(), session.nextOffset());
      assertTrue(stores.dockerUploads().listChunks(replacement).isEmpty(),
          "whole PUT must never stage a chunk, including after failed reuse");
      if (!collectBeforePublication) collectDeletedBlob(oldBlob);
      assertArrayEquals(data.getBytes(java.nio.charset.StandardCharsets.UTF_8), objects.get(published.objectKey()),
          "collecting the old object must not destroy the completed upload");
    }

    void collectDeletedBlob(AssetBlobRecord blob) {
      // Exercise GC's deleted-row lock/removal contract while simulating its physical object deletion.
      transactions.execute("Collect original blob", () -> {
        assertTrue(stores.assets().lockDeletedBlobById(blob.id()).isPresent());
        objects.remove(blob.objectKey());
        assertEquals(1, stores.assets().hardDeleteBlobByIdIfDeleted(blob.id()));
        return null;
      });
    }

    void verifyRollbackAndRetry() {
      String id = start();
      var dao = spy(stores.dockerUploads());
      doThrow(new org.springframework.dao.DataIntegrityViolationException("forced publication failure"))
          .when(dao).completeSession(eq(id), anyString(), anyString(), eq(8L));
      var failing = new DockerUploadService(dao, blobs, null, 3600, null, transactions);
      int before = objects.size();
      assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () -> failing.complete(runtime, id,
          input("rollback"), 8L, null, digest("rollback"), "test", "127.0.0.1"));
      assertTrue(stores.dockerUploads().listChunks(id).isEmpty());
      assertEquals(0, stores.dockerUploads().findSession(id).orElseThrow().nextOffset());
      assertTrue(blobs.findBlob(runtime, digest("rollback")).isEmpty());
      assertEquals(before, objects.size(), "failed publication must clean the unpublished object");
      doThrow(new org.springframework.dao.CannotAcquireLockException("transient publication failure"))
          .doCallRealMethod().when(dao).completeSession(eq(id), anyString(), anyString(), eq(8L));
      int priorPuts = puts.get();
      failing.complete(runtime, id, input("rollback"), 8L, null, digest("rollback"), "test", "127.0.0.1");
      assertEquals(1, puts.get() - priorPuts, "transaction retries must not replay storage I/O");
      assertEquals("COMPLETED", stores.dockerUploads().findSession(id).orElseThrow().status());
    }

    void verifySinglePatchRollbackAndRetry() {
      String id = start();
      String data = "retry-patch";
      append(first, id, data);
      var staged = stores.dockerUploads().listChunks(id).getFirst();
      int priorPuts = puts.get();
      var dao = spy(stores.dockerUploads());
      doThrow(new org.springframework.dao.DataIntegrityViolationException("fail after releasing the chunk"))
          .when(dao).completeSession(eq(id), anyString(), anyString(), eq((long) data.length()));
      var failing = new DockerUploadService(dao, blobs, null, 3600, null, transactions);

      assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () -> complete(failing, id, data));
      assertEquals("STARTED", stores.dockerUploads().findSession(id).orElseThrow().status());
      assertEquals(staged, stores.dockerUploads().listChunks(id).getFirst());
      assertTrue(blobs.findBlob(runtime, digest(data)).isEmpty());
      assertTrue(objects.containsKey(staged.objectKey()));

      complete(second, id, data);
      assertEquals(staged.objectKey(), blobs.findBlob(runtime, digest(data)).orElseThrow().blob().objectKey());
      assertNull(stores.dockerUploads().listChunks(id).getFirst().blobRef());
      assertEquals(priorPuts, puts.get(), "retry must reuse the verified PATCH object");
    }

    void verifyInvalidDigest() {
      String id = start(); int before = objects.size();
      assertThrows(DockerProtocolException.class, () -> first.complete(runtime, id, input("bad"), 3L,
          null, digest("different"), "test", "127.0.0.1"));
      assertEquals(0, stores.dockerUploads().findSession(id).orElseThrow().nextOffset());
      assertTrue(stores.dockerUploads().listChunks(id).isEmpty());
      assertEquals(before, objects.size());
    }

    void verifyOuterTransactionRejected() {
      String id = start();
      assertThrows(IllegalStateException.class, () -> transactions.execute("outer", () -> {
        append(first, id, "forbidden"); return null;
      }));
      assertThrows(IllegalStateException.class, () -> transactions.execute("outer", () -> complete(first, id, "")));
    }

    void blocked(String operation, Callable<?> request, CheckedRunnable competing, DockerErrorCode expected) throws Exception {
      var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var once = new AtomicBoolean();
      intercept.set(current -> {
        if (operation.equals(current) && once.compareAndSet(false, true)) {
          entered.countDown();
          try { assertTrue(release.await(15, TimeUnit.SECONDS)); }
          catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
        }
      });
      try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
        var task = executor.submit(request);
        try { assertTrue(entered.await(10, TimeUnit.SECONDS)); competing.run(); }
        finally { release.countDown(); }
        if (expected == null) task.get(10, TimeUnit.SECONDS);
        else {
          var failure = assertThrows(ExecutionException.class, () -> task.get(10, TimeUnit.SECONDS));
          assertInstanceOf(DockerProtocolException.class, failure.getCause());
          assertEquals(expected, ((DockerProtocolException) failure.getCause()).code());
        }
      } finally { intercept.set(ignored -> {}); }
    }
  }

  @FunctionalInterface private interface CheckedRunnable { void run() throws Exception; }
  private static ByteArrayInputStream input(String value) { return new ByteArrayInputStream(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
  private static DockerDigest digest(String value) {
    try { return DockerDigest.parse("sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)))); }
    catch (Exception failure) { throw new IllegalStateException(failure); }
  }
}
