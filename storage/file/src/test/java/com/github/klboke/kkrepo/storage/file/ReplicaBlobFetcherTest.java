package com.github.klboke.kkrepo.storage.file;

import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ReplicaBlobFetcherTest {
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
