package com.github.klboke.kkrepo.server.goartifact;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class GoPathTest {
  @Test
  void parsesLatestListAndVersionedPaths() {
    GoPath latest = GoPath.parse("/example.com/acme/demo/@latest");
    GoPath list = GoPath.parse("example.com/acme/demo/@v/list");
    GoPath info = GoPath.parse("example.com/acme/demo/@v/v1.2.3.info");
    GoPath module = GoPath.parse("example.com/acme/demo/@v/v1.2.3.mod");
    GoPath archive = GoPath.parse("example.com/acme/demo/@v/v1.2.3.zip");

    assertEquals(GoAssetKind.LATEST, latest.kind());
    assertEquals(GoAssetKind.LIST, list.kind());
    assertEquals("v1.2.3", info.version());
    assertEquals(GoAssetKind.MODULE, module.kind());
    assertEquals("v1.2.3.zip", archive.fileName());
    assertTrue(archive.hasComponent());
    assertFalse(list.hasComponent());
  }

  @Test
  void parsesGopkgInAndIncompatibleModulePaths() {
    for (String module : new String[] {
        "gopkg.in/yaml.v2", "gopkg.in/go-playground/validator.v8", "gopkg.in/validator.v2"}) {
      assertEquals(module, GoPath.parse(module + "/@latest").module());
      assertEquals(module, GoPath.parse(module + "/@v/list").module());
    }
    assertEquals("v2.4.0", GoPath.parse("gopkg.in/yaml.v2/@v/v2.4.0.mod").version());
    for (String extension : new String[] {"info", "mod", "zip"}) {
      GoPath parsed = GoPath.parse("gopkg.in/go-playground/validator.v8/@v/v8.18.2." + extension);
      assertEquals("gopkg.in/go-playground/validator.v8", parsed.module());
      assertEquals("v8.18.2", parsed.version());
      assertEquals(GoAssetKind.fromExtension(extension), parsed.kind());
    }
    assertEquals("gopkg.in/go-playground/validator.v9",
        GoPath.parse("gopkg.in/go-playground/validator.v9/@v/v9.31.0.zip").module());
    assertEquals("gopkg.in/DataDog/dd-trace-go.v1",
        GoPath.parse("gopkg.in/!data!dog/dd-trace-go.v1/@v/v1.74.8.mod").module());
    assertEquals("v20.10.24+incompatible",
        GoPath.parse("github.com/docker/docker/@v/v20.10.24+incompatible.info").version());
    assertEquals("gopkg.in/go-playground/validator.v8/@v/v8.18.2.zip",
        GoPath.versioned("gopkg.in/go-playground/validator.v8", "v8.18.2", GoAssetKind.PACKAGE)
            .path());

    assertThrows(IllegalArgumentException.class,
        () -> GoPath.parse("gopkg.in/go-playground/validator.v8/@v/v9.0.0.mod"));
  }

  @Test
  void exposesProtocolContentTypesAndMetadataKinds() {
    assertEquals("application/zip",
        GoPath.parse("example.com/demo/@v/v1.0.0.zip").contentType());
    assertEquals("text/plain",
        GoPath.parse("example.com/demo/@v/list").contentType());
    assertEquals("application/json",
        GoPath.parse("example.com/demo/@v/list").proxyContentType());
    assertEquals("text/plain",
        GoPath.parse("example.com/demo/@v/v1.0.0.info").proxyContentType());
    assertEquals("text/plain",
        GoPath.parse("example.com/demo/@latest").contentType());
    assertEquals("application/json",
        GoPath.parse("example.com/demo/@v/v1.0.0.info").contentType());
    assertEquals("text/plain",
        GoPath.parse("example.com/demo/@v/v1.0.0.mod").contentType());
    assertFalse(GoPath.parse("example.com/demo/@v/v1.0.0.zip").metadata());
    assertTrue(GoPath.parse("example.com/demo/@latest").metadata());
  }

  @Test
  void rejectsMalformedAndUnsupportedPaths() {
    assertThrows(IllegalArgumentException.class, () -> GoPath.parse(null));
    assertThrows(IllegalArgumentException.class, () -> GoPath.parse("example.com/demo/"));
    assertThrows(IllegalArgumentException.class, () -> GoPath.parse("example.com/demo"));
    assertThrows(IllegalArgumentException.class,
        () -> GoPath.parse("example.com/demo/@v/version"));
    assertThrows(IllegalArgumentException.class,
        () -> GoPath.parse("example.com/demo/@v/v1.0.0.txt"));
    assertThrows(IllegalArgumentException.class,
        () -> GoPath.parse("example.com/@v/demo/@v/v1.0.0.mod"));
    assertThrows(IllegalArgumentException.class,
        () -> GoPath.parse("example.com/!A/demo/@v/list"));
    assertThrows(IllegalArgumentException.class,
        () -> GoPath.versioned("example.com/demo", "v1.0.0", GoAssetKind.LIST));
    assertThrows(IllegalStateException.class, GoAssetKind.LATEST::extension);
  }

  @Test
  void decodesEscapedCoordinatesAndBuildsCanonicalPaths() {
    GoPath parsed = GoPath.parse("example.com/!acme/!demo/@v/v1.2.3-!r!c1.mod");
    assertEquals("example.com/Acme/Demo", parsed.module());
    assertEquals("v1.2.3-RC1", parsed.version());
    assertEquals(
        "example.com/!acme/!demo/@v/v1.2.3-!r!c1.zip",
        GoPath.versioned(
            "example.com/Acme/Demo", "v1.2.3-RC1", GoAssetKind.PACKAGE).path());
    assertEquals("application/zip",
        GoPath.versioned("example.com/demo", "v1.0.0", GoAssetKind.PACKAGE)
            .proxyContentType());
  }
}
