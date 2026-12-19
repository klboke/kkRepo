package com.github.klboke.kkrepo.storage.file;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.storage.file.config.FileStorageProperties;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReplicaBlobFetcherTest {
  @Test
  void onlyReplicaMissesRequestAFileAndRequireLocalCompletion(@TempDir Path root) throws Exception {
    var worker = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var requests = new AtomicInteger();
    worker.createContext("/fetch", exchange -> {
      try (exchange) {
        exchange.getRequestBody().readAllBytes();
        if (requests.incrementAndGet() == 2) {
          Files.writeString(root.resolve("key"), "data");
        }
        exchange.sendResponseHeaders(204, -1);
      }
    });
    String url = "http://127.0.0.1:" + worker.getAddress().getPort() + "/fetch";
    var config = new FileBlobStoreConfig(7, "disk", "default", root);
    var ref = new BlobReference("disk", "key", "", 4);
    var factory = new FileBlobStorageFactory(new FileStorageProperties());
    worker.start();
    try {
      factory.configureReplica(false, url, "secret");
      assertFalse(factory.forStore(config).exists(ref));
      factory.configureReplica(true, "", "");
      assertFalse(factory.forStore(config).exists(ref));
      assertEquals(0, requests.get());

      factory.configureReplica(true, url, "secret");
      var reader = factory.forStore(config);
      assertThrows(ReplicaBlobFetcher.Unavailable.class, () -> reader.get(ref));
      try (var stream = reader.get(ref).orElseThrow()) {
        assertEquals("data", new String(stream.readAllBytes(), StandardCharsets.UTF_8));
      }
      assertTrue(reader.exists(ref));
      assertEquals(2, requests.get());
    } finally {
      worker.stop(0);
    }
  }

  @Test
  void interruptedFetchPreservesCancellation() {
    var fetcher = new ReplicaBlobFetcher("http://127.0.0.1:1/fetch", "secret");
    try {
      Thread.currentThread().interrupt();
      assertThrows(ReplicaBlobFetcher.Unavailable.class, () -> fetcher.fetch(1, "key"));
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void requiresAuthenticationAndExplicitSuccessForTheRequestedObject() throws Exception {
    var worker = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    worker.createContext("/fetch", exchange -> {
      try (exchange) {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        boolean valid = "POST".equals(exchange.getRequestMethod())
            && "Bearer secret".equals(exchange.getRequestHeaders().getFirst("Authorization"))
            && "store=7&key=path%2Fname+%26+value".equals(body);
        exchange.sendResponseHeaders(valid ? 204 : 503, -1);
      }
    });
    worker.start();
    String url = "http://127.0.0.1:" + worker.getAddress().getPort() + "/fetch";
    var fetcher = new ReplicaBlobFetcher(url, "secret");
    try {
      assertThrows(IllegalArgumentException.class, () -> new ReplicaBlobFetcher(url, " "));
      fetcher.fetch(7, "path/name & value");
      assertThrows(ReplicaBlobFetcher.Unavailable.class, () -> fetcher.fetch(8, "missing"));
    } finally {
      worker.stop(0);
    }
    assertThrows(ReplicaBlobFetcher.Unavailable.class, () -> fetcher.fetch(7, "path/name & value"));
  }
}
