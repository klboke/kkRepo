package com.github.klboke.kkrepo.server.maven;

import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.http.SingleRangePartialFetchSupport;
import com.github.klboke.kkrepo.server.http.SingleRangePartialFetchSupport.ResponseAdapter;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.time.Instant;
import java.util.Map;
import org.springframework.http.HttpHeaders;

/**
 * Single-range partial fetch support for Maven content routes. Metadata routes do not call this
 * helper because Nexus intentionally does not attach PartialFetchHandler there.
 */
public final class MavenPartialFetchSupport {
  private static final SingleRangePartialFetchSupport<RepositoryResponse> SUPPORT =
      new SingleRangePartialFetchSupport<>();
  private static final ResponseAdapter<RepositoryResponse> ADAPTER = new ResponseAdapter<>() {
    @Override
    public int status(RepositoryResponse response) {
      return response.status();
    }

    @Override
    public boolean hasBody(RepositoryResponse response) {
      return response.hasBody();
    }

    @Override
    public InputStream body(RepositoryResponse response) {
      return response.body();
    }

    @Override
    public long contentLength(RepositoryResponse response) {
      return response.contentLength();
    }

    @Override
    public String contentType(RepositoryResponse response) {
      return response.contentType();
    }

    @Override
    public String etag(RepositoryResponse response) {
      return response.etag();
    }

    @Override
    public Instant lastModified(RepositoryResponse response) {
      return response.lastModified();
    }

    @Override
    public Map<String, String> headers(RepositoryResponse response) {
      return response.headers();
    }

    @Override
    public RepositoryResponse ok(
        InputStream body, long contentLength, String contentType, String etag, Instant lastModified) {
      return RepositoryResponse.ok(body, contentLength, contentType, etag, lastModified);
    }

    @Override
    public RepositoryResponse noBody(int status) {
      return RepositoryResponse.noBody(status);
    }

    @Override
    public RepositoryResponse withStatus(RepositoryResponse response, int status) {
      return response.withStatus(status);
    }

    @Override
    public RepositoryResponse withHeader(RepositoryResponse response, String name, String value) {
      return response.withHeader(name, value);
    }

    @Override
    public void closeBodyIfOpen(RepositoryResponse response) {
      response.closeBodyIfOpen();
    }
  };

  public RepositoryResponse apply(HttpServletRequest request, RepositoryResponse response) {
    if (com.github.klboke.kkrepo.server.proxy.ProgressiveProxyService.rangeHandled(request)) return response;
    return apply(
        request.getMethod(),
        request.getHeader(HttpHeaders.RANGE),
        request.getHeader(HttpHeaders.IF_RANGE),
        response);
  }

  RepositoryResponse apply(String method, String rangeHeader, String ifRangeHeader, RepositoryResponse response) {
    return SUPPORT.apply(method, rangeHeader, ifRangeHeader, response, ADAPTER);
  }
}
