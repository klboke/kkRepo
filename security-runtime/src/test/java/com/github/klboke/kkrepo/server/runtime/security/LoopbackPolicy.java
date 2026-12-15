package com.github.klboke.kkrepo.server.runtime.security;

import java.net.InetAddress;

/** Keeps fixture DNS deterministic without exposing a resolver hook in the production API. */
public final class LoopbackPolicy {
  private LoopbackPolicy() {}

  public static OutboundRequestPolicy pinned() {
    return new OutboundRequestPolicy(true, "", host -> new InetAddress[] {
        InetAddress.getByAddress(host, new byte[] {127, 0, 0, 1})});
  }
}
