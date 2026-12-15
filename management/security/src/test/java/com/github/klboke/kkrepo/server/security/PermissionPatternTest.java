package com.github.klboke.kkrepo.server.security;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PermissionPatternTest {
  @Test
  void contentSelectorsUseTheirOwnFormatAndActionPositions() {
    String grant = "nexus:repository-content-selector:docs:MAVEN2:releases:read,create";
    assertTrue(PermissionPattern.wildcardMatches(grant,
        "nexus:repository-content-selector:docs:maven2:releases:add"));
    assertFalse(PermissionPattern.wildcardMatches(grant,
        "nexus:repository-content-selector:docs:npm:releases:add"));
    assertFalse(PermissionPattern.wildcardMatches(grant,
        "nexus:repository-content-selector:docs:maven2:releases:*"));
    assertTrue(PermissionPattern.wildcardMatches(
        "nexus:repository-view:maven2:releases:*", "nexus:repository-view:maven2:releases:*"));
  }
}
