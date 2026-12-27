package com.github.klboke.kkrepo.server.winget;

/** The upstream REST source explicitly answered that the package does not exist (404 or 204). */
final class WingetUpstreamAbsent extends RuntimeException {
  WingetUpstreamAbsent() {
    super(null, null, false, false);
  }
}
