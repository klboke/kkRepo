package com.github.klboke.kkrepo.server.docker;

import com.github.klboke.kkrepo.server.proxy.ProgressiveProxyService;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher;
import java.io.IOException;

/** Adapts a shared progressive transfer to the protocol's response and buffered fallback. */
public final class DockerProgressiveFetch {
  private DockerProgressiveFetch() {}

  public static DockerResponse fetch(
      ProgressiveProxyService service, ProgressiveProxyService.RemoteFetch remote, HttpRemoteFetcher.Request request,
      String path, RepositoryRuntime runtime, boolean eligible, String digest,
      HttpRemoteFetcher.ResultHandler<DockerResponse> buffered)
      throws IOException {
    ProgressiveProxyService.BufferedFetch<DockerResponse> fallback = (req, handler) -> {
      try (var result = remote.fetch(req)) { return handler.handle(result); }
    };
    if (service == null || !eligible) return fallback.fetch(request, buffered);
    return service.fetch(remote, fallback, request, path, runtime, digest, null, buffered, transfer -> {
      var response = DockerResponse.body(
          transfer.status(), transfer::body, transfer.length(), transfer.contentType(), transfer.lastModified());
      transfer.headers().forEach(response::withHeader);
      return response.withHeader("Docker-Content-Digest", "sha256:" + digest);
    }, ignored -> {
      // The cache writer returns a lazy blob supplier. Calling body() here would open a new storage read.
    });
  }
}
