package com.github.klboke.kkrepo.storage.file;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

public final class ReplicaBlobFetcher {
  private final HttpClient client = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(2)).version(HttpClient.Version.HTTP_1_1).build();
  private final URI endpoint;
  private final String token;

  ReplicaBlobFetcher(String endpoint, String token) {
    if (token.isBlank()) {
      throw new IllegalArgumentException("Replica fetch endpoint requires an access token");
    }
    this.endpoint = URI.create(endpoint);
    this.token = token;
  }

  void fetch(long storeId, String key) {
    String form = "store=" + storeId + "&key=" + URLEncoder.encode(key, StandardCharsets.UTF_8);
    var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(32))
        .header("Authorization", "Bearer " + token)
        .header("Content-Type", "application/x-www-form-urlencoded")
        .POST(HttpRequest.BodyPublishers.ofString(form)).build();
    try {
      if (client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() != 204) {
        throw new Unavailable();
      }
    } catch (IOException e) {
      throw new Unavailable();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new Unavailable();
    }
  }

  public static final class Unavailable extends RuntimeException {}
}
