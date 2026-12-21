package com.github.klboke.kkrepo.storage.file;

import static org.junit.jupiter.api.Assertions.*;

import com.github.klboke.kkrepo.core.BlobIntegrityException;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.storage.file.config.FileStorageProperties;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RegionalFileStorageTest {
  @TempDir Path root;
  private final FileStorageProperties props = new FileStorageProperties();
  private final ConcurrentLinkedQueue<String> calls = new ConcurrentLinkedQueue<>();
  private final byte[] payload = "verified".getBytes(StandardCharsets.UTF_8);
  private String digest;
  private HttpServer server;
  private BlobStorage storage;
  private volatile int response = 204;
  private volatile long length = payload.length;

  @BeforeEach
  void start() throws Exception {
    digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      try (exchange) {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        if (!"POST".equals(exchange.getRequestMethod())
            || !"Bearer local-only".equals(exchange.getRequestHeaders().getFirst("Authorization"))
            || !body.startsWith("store=default&key=repositories%2F")) {
          exchange.sendResponseHeaders(403, -1);
          return;
        }
        calls.add(exchange.getRequestURI().getPath());
        exchange.getResponseHeaders().set("X-Object-Size", Long.toString(length));
        exchange.sendResponseHeaders(response, -1);
      }
    });
    server.start();
    props.setBaseDir(root.toString());
    props.setRegionalPort(server.getAddress().getPort());
    props.setRegionalToken("local-only");
    var factory = new FileBlobStorageFactory(props);
    storage = factory.forStore(factory.configFor(1, "default", "default"));
  }

  @AfterEach
  void stop() {
    if (server != null) server.stop(0);
  }

  @Test
  void writesWithKnownDigestAndCleansUpInvalidStagingFiles() throws Exception {
    var ref = storage.put("raw", "test", new ByteArrayInputStream(payload), payload.length, digest);
    assertEquals("/publish", calls.remove());
    try (var stream = storage.get(ref).orElseThrow()) {
      assertArrayEquals(payload, stream.readAllBytes());
    }
    assertThrows(UncheckedIOException.class,
        () -> storage.put("raw", "bad", new ByteArrayInputStream(payload), payload.length + 1, null));
    try (var staging = Files.list(storage.stagingDirectory().orElseThrow())) {
      assertEquals(0, staging.count());
    }
  }

  @Test
  void surfacesAnUnavailableWorkerAndPreservesInterrupts() {
    var ref = storage.prepareVerifiedUpload("raw", digest, payload.length);
    Thread.currentThread().interrupt();
    try {
      assertThrows(RegionalStorageUnavailable.class, () -> storage.stat(ref));
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
    server.stop(0);
    server = null;
    assertThrows(RegionalStorageUnavailable.class, () -> storage.stat(ref));
  }

  @Test
  void plainFileStorageIsUnchangedAndRegionalModeFailsClosedIfMisconfigured() {
    var plain = new FileBlobStorageFactory(new FileStorageProperties());
    assertInstanceOf(FileBlobStorage.class, plain.forStore(plain.configFor(1, "a", "elsewhere")));
    var factory = new FileBlobStorageFactory(props);
    assertThrows(IllegalArgumentException.class,
        () -> factory.forStore(factory.configFor(1, "default", "other")));
    props.setRegionalToken("");
    assertThrows(IllegalArgumentException.class, () -> new FileBlobStorageFactory(props));
  }

  @Test
  void handlesUnknownSizeAndDigestAndServesRanges() throws Exception {
    var ref = storage.put("raw", "test", new ByteArrayInputStream(payload), -1, null);
    assertEquals(digest, ref.sha256());
    assertEquals(payload.length, ref.size());
    assertEquals("/publish", calls.remove());
    try (var stream = storage.getRange(ref, 1, 3).orElseThrow()) {
      assertArrayEquals("eri".getBytes(StandardCharsets.UTF_8), stream.readAllBytes());
    }
    assertEquals("/fetch", calls.remove());
    assertTrue(storage.stat(ref).isPresent());
    assertEquals("/stat", calls.remove());
    storage.delete(ref);
    assertEquals("/delete", calls.remove());
  }

  @Test
  void onlyStatCanReportAnExplicitMiss() {
    var ref = storage.prepareVerifiedUpload("raw", digest, payload.length);
    response = 404;
    assertFalse(storage.exists(ref));
    assertTrue(storage.stat(ref).isEmpty());
    assertThrows(RegionalStorageUnavailable.class, () -> storage.get(ref));
    response = 503;
    assertThrows(RegionalStorageUnavailable.class, () -> storage.exists(ref));
    assertThrows(RegionalStorageUnavailable.class, () -> storage.delete(ref));
    response = 204;
    length++;
    assertThrows(RegionalStorageUnavailable.class, () -> storage.get(ref));
  }

  @Test
  void verifiedWritesDiscardOnlyTheirOwnFailedAttempt() throws Exception {
    var ok = storage.prepareVerifiedUpload("raw", digest, payload.length);
    storage.uploadVerified(ok, new ByteArrayInputStream(payload), ignored -> {});
    assertEquals("/publish", calls.remove());
    var bad = storage.prepareVerifiedUpload("raw", "0".repeat(64), payload.length);
    assertThrows(BlobIntegrityException.class,
        () -> storage.uploadVerified(bad, new ByteArrayInputStream(payload), ignored -> {}));
    assertTrue(calls.isEmpty());
    for (int code : new int[]{503, 204}) {
      response = code;
      length = payload.length - 1;
      var attempt = storage.prepareVerifiedUpload("raw", digest, payload.length);
      assertThrows(RegionalStorageUnavailable.class,
          () -> storage.uploadVerified(attempt, new ByteArrayInputStream(payload), ignored -> {}));
      assertFalse(Files.exists(root.resolve("default").resolve(attempt.objectKey())));
      assertArrayEquals(payload, Files.readAllBytes(root.resolve("default").resolve(ok.objectKey())));
    }
  }
}
