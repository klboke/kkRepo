package com.github.klboke.kkrepo.protocol.npm;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class NpmVersionsTest {
  @ParameterizedTest
  @CsvSource({
      "1.0.0, 1.0.0-zzz",
      "1.0.0, 3.0.0-beta.1",
      "1.2.0+build-tag, 1.3.0-rc.1",
      "10.0.0, 9.9.9",
      "1.10.0, 1.9.0",
      "1.0.10, 1.0.9",
      "1.0.0-beta.11, 1.0.0-beta.2",
      "1.0.0-alpha.1, 1.0.0-alpha",
      "1.0.0-alpha.x, 1.0.0-alpha.10",
      "1.0.0-rc2, 1.0.0-rc10",
      "1.0.0-a, 1.0.0-Z",
      "1.0.0-2, 1.0.0-1",
      "1.0.0-18446744073709551616, 1.0.0-9999999999999999999",
      "1.0.0-01a, 1.0.0-1",
      "1.0.0-rc.1+foo.02, 1.0.0-rc.0"
  })
  void prefersStableThenComparesSemVerInEitherPublicationOrder(String higher, String lower) {
    assertEquals(Optional.of(higher), NpmVersions.latestAfterDeletion(List.of(lower, higher)));
    assertEquals(Optional.of(higher), NpmVersions.latestAfterDeletion(List.of(higher, lower)));
  }

  @Test
  void equalPrecedenceKeepsTheFirstStoredKeyWithItsBuildMetadata() {
    assertEquals(Optional.of("1.0.0+first"),
        NpmVersions.latestAfterDeletion(List.of("1.0.0+first", "1.0.0+second")));
  }

  @Test
  void ignoresInvalidOrUnrepresentableKeysInStoredMetadata() {
    assertEquals(Optional.empty(), NpmVersions.latestAfterDeletion(
        List.of("legacy", ".1.2", "1.2", "-1.0.0", "v2.0.0", "2..0", "2.01.0", "2.1.x", "2.0.0-01", "1.0.0-rc.",
            "1.0.0-rc_1", "1.0.0-é", "2147483648.0.0", "1.0.0-" + "x".repeat(251))));
    assertEquals(Optional.of("1.0.0-beta"),
        NpmVersions.latestAfterDeletion(List.of("legacy", "1.0.0-beta", "9.9.9+")));
  }
}
