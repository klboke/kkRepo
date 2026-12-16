package com.github.klboke.kkrepo.server.runtime.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import org.junit.jupiter.api.Test;

class RemoteUrlBuilderTest {

  @Test
  void colonsInTheFirstSegmentRemainRepositoryRelative() {
    for (String path : new String[] {"FreeBSD:14:amd64", "FreeBSD%3A14:amd64",
        "FreeBSD%3A14%3Aamd64"}) {
      assertEquals("https://pkg.example/base/FreeBSD%3A14%3Aamd64/quarterly/meta.txz",
          RemoteUrlBuilder.repositoryPathString("https://pkg.example/base/",
              path + "/quarterly/meta.txz"));
    }
    assertEquals("https://pkg.example/base/14%3Aamd64/meta.txz",
        RemoteUrlBuilder.repositoryPathString("https://pkg.example/base/", "14:amd64/meta.txz"));
    assertEquals("https://pkg.example/base/%3Aamd64/meta.txz",
        RemoteUrlBuilder.repositoryPathString("https://pkg.example/base/", ":amd64/meta.txz"));
  }

  @Test
  void pathCannotOverrideConfiguredRemoteHost() {
    assertEquals(
        "https://repo.example.com/base/http%3A/evil.example/pkg.jar",
        RemoteUrlBuilder.repositoryPathString(
            "https://repo.example.com/base/",
            "http://evil.example/pkg.jar"));

    assertEquals(
        "https://repo.example.com/base/%2F%2Fevil.example/pkg.jar",
        RemoteUrlBuilder.repositoryPathString(
            "https://repo.example.com/base/",
            "//evil.example/pkg.jar"));
  }

  @Test
  void dotSegmentsRemainLiteralPathSegments() {
    assertEquals(
        "https://repo.example.com/base/%2E%2E/secret/%2E/file.txt",
        RemoteUrlBuilder.repositoryPathString(
            "https://repo.example.com/base/",
            "../secret/./file.txt"));
  }

  @Test
  void queryIsAppendedAfterSafePathResolution() {
    assertEquals(
        "https://repo.example.com/npm/-/v1/search?text=left+pad&size=20",
        RemoteUrlBuilder.repositoryPathWithQueryString(
            "https://repo.example.com/npm",
            "-/v1/search",
            "text=left+pad&size=20"));
  }

  @Test
  void existingPercentEscapesStayEncodedForProtocolCompatibility() {
    assertEquals(
        "https://registry.npmjs.org/@scope%2Fname",
        RemoteUrlBuilder.repositoryPathString(
            "https://registry.npmjs.org",
            "@scope%2Fname"));
  }

  @Test
  void decodedPathsAreEncodedExactlyOnce() {
    Map.of(
        "com/acme/1.0+build.7/app.jar", "com/acme/1.0+build.7/app.jar",
        "com/acme/1.0%2Bbuild.7/app.jar", "com/acme/1.0%252Bbuild.7/app.jar",
        "com/acme/a%b#c?d e.jar", "com/acme/a%25b%23c%3Fd%20e.jar",
        "com/acme/\u00e9\ud83d\ude80.jar", "com/acme/%C3%A9%F0%9F%9A%80.jar",
        "http://evil.example/../app.jar", "http%3A/evil.example/%2E%2E/app.jar",
        "//evil.example/app.jar", "%2F%2Fevil.example/app.jar")
        .forEach((decoded, encoded) -> assertEquals(
            "https://repo.example.com/base/" + encoded,
            RemoteUrlBuilder.decodedRepositoryPathString("https://repo.example.com/base", decoded)));
  }

  @Test
  void protocolPathCharactersStayReadable() {
    assertEquals(
        "https://registry.example.com/v2/library/alpine/manifests/sha256:abcdef",
        RemoteUrlBuilder.repositoryPathString(
            "https://registry.example.com/v2",
            "library/alpine/manifests/sha256:abcdef"));
  }
}
