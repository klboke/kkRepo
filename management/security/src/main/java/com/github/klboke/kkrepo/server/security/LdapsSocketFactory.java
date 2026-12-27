package com.github.klboke.kkrepo.server.security;

import javax.net.SocketFactory;

public final class LdapsSocketFactory {
  private static volatile SocketFactory trusted;

  private LdapsSocketFactory() {
  }

  static void use(SocketFactory factory) {
    trusted = factory;
  }

  public static SocketFactory getDefault() {
    return trusted;
  }
}
