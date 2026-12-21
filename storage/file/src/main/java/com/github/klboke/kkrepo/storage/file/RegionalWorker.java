package com.github.klboke.kkrepo.storage.file;

import com.github.klboke.kkrepo.core.BlobReference;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/** Local sidecar owns transfer, verification and atomic installation of immutable objects. */
final class RegionalWorker {
  private final HttpClient client = HttpClient.newBuilder()
      .proxy(HttpClient.Builder.NO_PROXY)
      .connectTimeout(Duration.ofSeconds(2)).version(HttpClient.Version.HTTP_1_1).build();
  private final URI endpoint;
  private final String token;

  RegionalWorker(int port, String token) {
    if (port < 1 || port > 65535 || token == null || token.isBlank()) {
      throw new IllegalArgumentException("Regional storage requires a local worker port and token");
    }
    endpoint = URI.create("http://127.0.0.1:" + port);
    this.token = token;
  }

  // A negative result is an explicit origin miss. Never translate transport errors to a miss.
  long call(String operation, String store, BlobReference reference) {
    String form = "store=" + URLEncoder.encode(store, StandardCharsets.UTF_8)
        + "&key=" + URLEncoder.encode(reference.objectKey(), StandardCharsets.UTF_8)
        + "&size=" + reference.size();
    var request = HttpRequest.newBuilder(endpoint.resolve("/" + operation))
        .timeout(Duration.ofMinutes(5))
        .header("Authorization", "Bearer " + token)
        .header("Content-Type", "application/x-www-form-urlencoded")
        .POST(HttpRequest.BodyPublishers.ofString(form)).build();
    try {
      var response = client.send(request, HttpResponse.BodyHandlers.discarding());
      if (response.statusCode() == 404 && operation.equals("stat")) {
        return -1;
      }
      if (response.statusCode() == 204) {
        long size = response.headers().firstValueAsLong("X-Object-Size").orElse(-1);
        if (size >= 0) return size;
      }
      throw new RegionalStorageUnavailable("Regional worker rejected " + operation + " (" + response.statusCode() + ")");
    } catch (IOException e) {
      throw new RegionalStorageUnavailable("Regional worker I/O failure", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new RegionalStorageUnavailable("Regional worker interrupted", e);
    }
  }
}
