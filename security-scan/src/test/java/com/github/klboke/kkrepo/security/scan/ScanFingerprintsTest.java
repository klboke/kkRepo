package com.github.klboke.kkrepo.security.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.github.klboke.kkrepo.security.scan.ScanEnums.Severity;
import com.github.klboke.kkrepo.security.scan.ScanEnums.SubjectKind;
import com.github.klboke.kkrepo.security.scan.ScanEnums.TargetClassification;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ScanFingerprintsTest {
  @Test
  void catalogFingerprintIsStableAndContentSensitive() {
    ScanSubject subject = new ScanSubject(
        SubjectKind.ASSET_BLOB, 1, 2L, 3L, "sha256:" + "a".repeat(64), "a".repeat(64),
        42, "MAVEN", "artifact", "application/java-archive",
        TargetClassification.PACKAGE, List.of(), Map.of());
    String first = ScanFingerprints.catalog(subject, "syft", "1.0", "config-a");
    String second = ScanFingerprints.catalog(subject, "syft", "1.0", "config-a");
    String changed = ScanFingerprints.catalog(subject, "syft", "1.1", "config-a");

    assertEquals(first, second);
    assertNotEquals(first, changed);
    assertEquals(64, first.length());
  }

  @Test
  void condaCatalogModeHasADistinctContentFingerprint() {
    ScanSubject generic = new ScanSubject(
        SubjectKind.ASSET_BLOB, 1, 2L, 3L, "sha256:" + "a".repeat(64), "a".repeat(64),
        42, "RAW", "file", "application/octet-stream",
        TargetClassification.PACKAGE, List.of(), Map.of());
    ScanSubject conda = new ScanSubject(
        SubjectKind.CONDA_PACKAGE, 1, 2L, 3L, "sha256:" + "a".repeat(64), "a".repeat(64),
        42, "CONDA", "package", "application/octet-stream",
        TargetClassification.PACKAGE, List.of(), Map.of());

    assertNotEquals(
        ScanFingerprints.catalog(generic, "syft", "1", "config"),
        ScanFingerprints.catalog(conda, "syft", "1", "config"));
  }

  @Test
  void lengthPrefixPreventsAmbiguousInputs() {
    assertNotEquals(
        ScanFingerprints.sha256("ab", "c"),
        ScanFingerprints.sha256("a", "bc"));
  }

  @Test
  void newMatchesCannotReuseAPreLocationProjection() {
    var at = Instant.parse("2026-07-29T00:00:00Z");
    String legacy = ScanFingerprints.sha256(
        "sbom", "true", "grype", "1", "db", at.toString(), "config", "", "");
    assertNotEquals(legacy, ScanFingerprints.match("sbom", true, "grype", "1", "db", at, "config"));
  }

  @Test
  void preservesThePublishedFindingFingerprintAcrossTheAdapterOptimization() {
    var row = evidence(Severity.HIGH, List.of("2"), List.of("GHSA-B", "GHSA-A", "GHSA-B"));
    // Captured from the pre-batching projection (finding-projection-v2).
    assertEquals("116f4651e1ab161c15d9f91e96a7e07a6b7424d72c87305d670cd45bae315ab4",
        ScanFingerprints.finding(row));
  }

  @Test
  void duplicateKeysCannotHidePolicyOrWaiverEvidence() {
    var base = evidence(Severity.LOW, List.of(), List.of("GHSA-A", "GHSA-B"));
    var reordered = evidence(Severity.LOW, List.of(), List.of("GHSA-B", "GHSA-A"));
    var high = evidence(Severity.HIGH, List.of(), base.aliases());
    var fixable = evidence(Severity.HIGH, List.of("2"), base.aliases());
    var otherAlias = evidence(Severity.HIGH, List.of("2"), List.of("GHSA-C"));
    var input = List.of(base, reordered, high, fixable, otherAlias);
    var projection = FindingProjection.collect(input);
    var adapter = FindingProjection.forAdapter(input, finding -> finding);

    var expected = List.of(base, high, fixable, otherAlias);
    assertEquals(expected, List.copyOf(projection.byKey().values()));
    assertEquals(expected, List.copyOf(adapter.byKey().values()));
  }

  private static ScannerContract.Finding evidence(
      Severity severity, List<String> fixes, List<String> aliases) {
    return new ScannerContract.Finding(
        "same-key", "CVE-1", aliases, "fixture", null, "demo", "1", fixes, severity, "fixture",
        null, null, null, null, null, List.of("app.jar"), "active");
  }

  @Test
  void matchFingerprintIncludesTheOciPlatformOutcome() {
    String complete = ScanFingerprints.match(
        "a".repeat(64),
        true,
        "grype",
        "1",
        "db",
        Instant.parse("2026-07-29T00:00:00Z"),
        "config",
        List.of("linux/amd64", "linux/arm64"),
        List.of());
    String partial = ScanFingerprints.match(
        "a".repeat(64),
        true,
        "grype",
        "1",
        "db",
        Instant.parse("2026-07-29T00:00:00Z"),
        "config",
        List.of("linux/amd64"),
        List.of("linux/arm64"));

    assertNotEquals(complete, partial);
  }

  @Test
  void matchFingerprintIncludesTheVulnerabilityDatabaseBuildTime() {
    String older = ScanFingerprints.match(
        "a".repeat(64),
        true,
        "grype",
        "1",
        "schema-v6",
        Instant.parse("2026-07-28T00:00:00Z"),
        "config");
    String newer = ScanFingerprints.match(
        "a".repeat(64),
        true,
        "grype",
        "1",
        "schema-v6",
        Instant.parse("2026-07-29T00:00:00Z"),
        "config");

    assertNotEquals(older, newer);
  }

  @Test
  void matchFingerprintUsesThePersistedDatabaseTimestampPrecision() {
    String persisted = ScanFingerprints.match(
        "a".repeat(64),
        true,
        "grype",
        "1",
        "schema-v6",
        Instant.parse("2026-07-29T00:00:00.123Z"),
        "config");
    String wire = ScanFingerprints.match(
        "a".repeat(64),
        true,
        "grype",
        "1",
        "schema-v6",
        Instant.parse("2026-07-29T00:00:00.123456789Z"),
        "config");

    assertEquals(persisted, wire);
  }

  @Test
  void catalogFingerprintIncludesTheOciPlatformOutcome() {
    ScanSubject subject = new ScanSubject(
        SubjectKind.OCI_MANIFEST, 1, 2L, 3L, "sha256:" + "a".repeat(64), "a".repeat(64),
        42, "DOCKER", "manifest", "application/vnd.oci.image.manifest.v1+json",
        TargetClassification.OCI_IMAGE, List.of("linux/amd64", "linux/arm64"), Map.of());
    String complete = ScanFingerprints.catalog(
        subject,
        "syft",
        "1",
        "config",
        List.of("linux/amd64", "linux/arm64"),
        List.of());
    String partial = ScanFingerprints.catalog(
        subject,
        "syft",
        "1",
        "config",
        List.of("linux/amd64"),
        List.of("linux/arm64"));

    assertNotEquals(complete, partial);
  }
}
