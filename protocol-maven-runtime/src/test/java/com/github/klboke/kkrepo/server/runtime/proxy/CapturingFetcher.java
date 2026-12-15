package com.github.klboke.kkrepo.server.runtime.proxy;

import java.io.IOException;

public final class CapturingFetcher extends HttpRemoteFetcher {
  private final HttpRemoteFetcher.Result result;
  public HttpRemoteFetcher.Request request;
  public int calls;

  public CapturingFetcher(HttpRemoteFetcher.Result result) {
    super(null);
    this.result = result;
  }

  @Override
  public void setOutboundBlock(RepositoryOutboundBlock block) {
    super.setOutboundBlock(block);
  }

  @Override
  public HttpRemoteFetcher.Result fetch(HttpRemoteFetcher.Request req) throws IOException {
    checkOutbound(req);
    calls++;
    request = req;
    return result;
  }
}
