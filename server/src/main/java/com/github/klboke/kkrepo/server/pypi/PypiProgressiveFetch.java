package com.github.klboke.kkrepo.server.pypi;

import com.github.klboke.kkrepo.server.proxy.ProgressiveProxyService;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher;
import java.io.IOException;

/** Adapts a shared progressive transfer to the protocol's response and buffered fallback. */
public final class PypiProgressiveFetch {
  private PypiProgressiveFetch() {}

  public static PypiResponse fetch(ProgressiveProxyService service, HttpRemoteFetcher fetcher,
      HttpRemoteFetcher.Request request, String path, RepositoryRuntime runtime, boolean eligible,
      String expectedSha256, ProgressiveProxyService.Validator validator, HttpRemoteFetcher.ResultHandler<PypiResponse> buffered)
      throws IOException {
    if (service == null || !eligible) return fetcher.fetchWithBodyRetry(request, path, buffered);
    return service.fetch(fetcher::fetch,
        (req, handler) -> fetcher.fetchWithBodyRetry(req, path, handler),
        request, path, runtime, expectedSha256, validator, buffered,
        transfer -> {
          PypiResponse response = PypiResponse.ok(transfer.body(), transfer.length(),
              transfer.contentType(), transfer.headers().get("ETag"), transfer.lastModified()).withStatus(transfer.status());
          transfer.headers().forEach((name, value) -> {
            if (!"ETag".equalsIgnoreCase(name)) response.withHeader(name, value);
          });
          return response;
        }, response -> { if (response.hasBody()) response.body().close(); });
  }
}
