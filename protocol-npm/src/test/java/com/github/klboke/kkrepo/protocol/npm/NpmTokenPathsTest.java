package com.github.klboke.kkrepo.protocol.npm;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class NpmTokenPathsTest {
  @Test
  void encodedNpmTokenPathsAreRecognized() {
    assertTrue(NpmTokenPaths.isLoginPath("-/user/org.couchdb.user%3Aalice"));
    assertTrue(NpmTokenPaths.isWebLoginPath("-/v1/login"));
    assertTrue(NpmTokenPaths.isWebLoginPath("/-/v1/login"));
    assertFalse(NpmTokenPaths.isWebLoginPath("-/v1/login/callback"));
    assertTrue(NpmTokenPaths.isTokenPath("-/v1/login"));
    assertTrue(NpmTokenPaths.isLogoutPath("-/user/token/NpmToken.generated-token"));
    assertTrue(NpmTokenPaths.isLogoutPath("-/user/token/opaque%2Ftoken%2Bvalue"));
    assertFalse(NpmTokenPaths.isLoginPath("-/user/org.couchdb.user%GGalice"));
    assertFalse(NpmTokenPaths.isWebLoginPath("-/v1/%256cogin"));
  }
}
