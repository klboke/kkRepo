package com.github.klboke.kkrepo.server.winget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.protocol.winget.WingetException;
import com.github.klboke.kkrepo.protocol.winget.WingetManifest;
import com.github.klboke.kkrepo.protocol.winget.WingetPackage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Wire helpers for the upstream reference API: envelope handling and body limits. */
class WingetJsonTest {
  private final ObjectMapper mapper = new ObjectMapper();

  @Test
  void dataUnwrapsTheUpstreamEnvelopeAndToleratesItsAbsence() throws Exception {
    assertEquals("payload", WingetJson.data(mapper.readTree("{\"Data\":\"payload\"}")).asText());
    assertEquals("bare", WingetJson.data(mapper.readTree("\"bare\"")).asText());
    assertEquals(null, WingetJson.data(null));
  }

  @Test
  void manifestRejectsBodiesThatAreNotAManifestObject() throws Exception {
    WingetException missing = assertThrows(WingetException.class,
        () -> WingetJson.manifest(mapper.readTree("{\"Data\":[]}"), mapper));
    assertEquals(502, missing.status());

    WingetException nullBody = assertThrows(WingetException.class,
        () -> WingetJson.manifest(null, mapper));
    assertEquals(502, nullBody.status());
  }

  @Test
  void packagesSkipsEntriesWithoutIdentityOrVersion() throws Exception {
    List<WingetPackage> packages = WingetJson.packages(mapper.readTree("""
        {"Data":[
          {"PackageIdentifier":"Contoso.Tool","PackageName":"Tool","Publisher":"Contoso",
           "Versions":[{"PackageVersion":"1.0.0","Channel":"beta",
                        "PackageFamilyNames":["a","","b"],"ProductCodes":[],"UpgradeCodes":null},
                       {"PackageVersion":"  "}]},
          {"PackageName":"Missing identifier","Publisher":"Nobody"},
          {"PackageIdentifier":"  ","Publisher":"Blank"}
        ]}
        """));

    assertEquals(1, packages.size());
    WingetPackage tool = packages.getFirst();
    assertEquals("Contoso.Tool", tool.packageIdentifier());
    assertEquals("Tool", tool.packageName());
    assertEquals(List.of("1.0.0"), tool.versions().stream()
        .map(version -> version.packageVersion())
        .toList());
    assertEquals("beta", tool.versions().getFirst().channel());
    // Blank strings are dropped instead of being offered as empty identifiers.
    assertEquals(List.of("a", "b"), tool.versions().getFirst().packageFamilyNames());
  }

  @Test
  void packagesRequiresAnArrayEnvelope() throws Exception {
    WingetException error = assertThrows(WingetException.class,
        () -> WingetJson.packages(mapper.readTree("{\"Data\":{\"PackageIdentifier\":\"x\"}}")));
    assertEquals(502, error.status());
  }

  @Test
  void readBodyAcceptsTheLimitAndRejectsAnythingLarger() throws IOException {
    byte[] exact = new byte[64 * 1024];
    assertEquals(exact.length, WingetJson.readBody(new ByteArrayInputStream(exact)).length);

    InputStream oversized = new InputStream() {
      private long remaining = WingetJson.MAX_BODY_BYTES + 1L;

      @Override
      public int read() {
        return remaining-- > 0 ? 'x' : -1;
      }

      @Override
      public int read(byte[] buffer, int offset, int length) {
        if (remaining <= 0) {
          return -1;
        }
        int count = (int) Math.min(length, remaining);
        java.util.Arrays.fill(buffer, offset, offset + count, (byte) 'x');
        remaining -= count;
        return count;
      }
    };

    WingetException tooLarge = assertThrows(WingetException.class, () -> WingetJson.readBody(oversized));
    assertEquals(413, tooLarge.status());
    assertTrue(tooLarge.getMessage().contains("exceeds"));
  }

  @Test
  void readBodyKeepsUtf8PayloadsIntact() throws IOException {
    byte[] body = "{\"Query\":\"café\"}".getBytes(StandardCharsets.UTF_8);
    assertEquals("{\"Query\":\"café\"}", new String(WingetJson.readBody(new ByteArrayInputStream(body)),
        StandardCharsets.UTF_8));
  }

  @Test
  void manifestParsesTheFirstEnvelopeObject() throws Exception {
    WingetManifest manifest = WingetJson.manifest(mapper.readTree("""
        {"Data":{"PackageIdentifier":"Contoso.Tool","Versions":[
          {"PackageIdentifier":"Contoso.Tool","PackageVersion":"1.0.0",
           "DefaultLocale":{"PackageLocale":"en-US","Publisher":"Contoso","PackageName":"Tool","ShortDescription":"Contoso tool for tests"},
           "Installers":[{"InstallerType":"msi","Architecture":"x64","InstallerUrl":"https://contoso.example/setup.msi","InstallerSha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"}]}]}}
        """), mapper);

    assertEquals("Contoso.Tool", manifest.packageIdentifier());
    assertEquals(1, manifest.versions().size());
  }
}
