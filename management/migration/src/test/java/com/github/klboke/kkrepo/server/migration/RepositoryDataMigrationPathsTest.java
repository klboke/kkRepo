package com.github.klboke.kkrepo.server.migration;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.protocol.maven.path.HashType;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPathParser;
import org.junit.jupiter.api.Test;

class RepositoryDataMigrationPathsTest {
  private static final MavenPathParser MAVEN_PATH_PARSER = new MavenPathParser();

  @Test
  void discoverySkipsOnlyMavenChecksumSidecars() {
    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.MAVEN2, "com/acme/app/1.0/app-1.0.jar.md5"));
    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.MAVEN2, "com/acme/app/1.0/app-1.0.jar.sha1"));
    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.MAVEN2, "com/acme/app/1.0/app-1.0.jar.sha256"));
    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.MAVEN2, "com/acme/app/1.0/app-1.0.jar.sha512"));

    assertTrue(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.MAVEN2, "com/acme/app/1.0/app-1.0.jar"));
    assertTrue(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.MAVEN2, "com/acme/app/maven-metadata.xml"));
    assertTrue(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.NPM, "left-pad/-/left-pad-1.0.0.tgz.sha1"));
  }

  @Test
  void laterRunsCopyIndexesAgainButNotPackages() {
    for (String path : new String[] {"com/acme/app/maven-metadata.xml", "com/acme/app/1-SNAPSHOT/maven-metadata.xml"}) {
      assertTrue(RepositoryDataMigrationPaths.requiresRefresh(RepositoryFormat.MAVEN2, path));
    }
    for (String path : new String[] {"repodata/repomd.xml", "el9/repodata/repomd.xml"}) {
      assertTrue(RepositoryDataMigrationPaths.requiresRefresh(RepositoryFormat.YUM, path));
    }
    assertTrue(RepositoryDataMigrationPaths.requiresRefresh(RepositoryFormat.NPM, "left-pad"));
    assertFalse(RepositoryDataMigrationPaths.requiresRefresh(RepositoryFormat.NPM, "left-pad/-/left-pad-1.0.0.tgz"));
    assertFalse(RepositoryDataMigrationPaths.requiresRefresh(RepositoryFormat.MAVEN2, "com/acme/app/1.0/app-1.0.jar"));
    assertFalse(RepositoryDataMigrationPaths.requiresRefresh(RepositoryFormat.YUM, "el9/app-1.0-1.noarch.rpm"));
  }

  @Test
  void onlyBareDigestsWithLowercaseSuffixesCanBeGeneratedForYum() {
    String xml = "org/acme/dist/maven-metadata.xml";
    var lengths = java.util.Map.of(HashType.MD5, 32L, HashType.SHA1, 40L, HashType.SHA256, 64L, HashType.SHA512, 128L);
    lengths.forEach((type, length) -> {
      String path = xml + "." + type.ext();
      var checksum = RepositoryDataMigrationPaths.yumMetadataChecksum(RepositoryFormat.YUM, path);
      assertEquals(new RepositoryDataMigrationPaths.YumMetadataChecksum(xml, type), checksum);
      assertNull(RepositoryDataMigrationPaths.yumMetadataChecksum(RepositoryFormat.MAVEN2, path));
      assertNull(RepositoryDataMigrationPaths.yumMetadataChecksum(RepositoryFormat.YUM,
          xml + "." + type.ext().toUpperCase(java.util.Locale.ROOT)));
      assertNull(RepositoryDataMigrationPaths.yumMetadataChecksum(RepositoryFormat.YUM,
          "org/acme/dist/dist-1.0.rpm." + type.ext()));
      int digits = length.intValue();
      for (String bare : new String[] {"a".repeat(digits), "F".repeat(digits), "0".repeat(digits)}) {
        assertTrue(checksum.isBareDigest(bare.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
      }
      for (String other : new String[] {"", "a".repeat(digits - 1), "a".repeat(digits - 1) + "\n",
          "a".repeat(digits) + "\n", "g".repeat(digits)}) {
        assertFalse(checksum.isBareDigest(other.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
      }
    });
    assertNull(RepositoryDataMigrationPaths.yumMetadataChecksum(RepositoryFormat.YUM, xml));
    assertTrue(RepositoryDataMigrationPaths.isYumMavenMetadataDocument(RepositoryFormat.YUM, xml));
    assertFalse(RepositoryDataMigrationPaths.isYumMavenMetadataDocument(RepositoryFormat.YUM, "a/my-maven-metadata.xml"));
  }

  @Test
  void yumRefreshesMetadataAndItsDirectChecksumFiles() {
    for (String xml : new String[] {"maven-metadata.xml", "org/acme/dist/maven-metadata.xml"}) {
      assertTrue(RepositoryDataMigrationPaths.requiresRefresh(RepositoryFormat.YUM, xml));
      for (String suffix : new String[] {".md5", ".sha1", ".sha256", ".sha512", ".SHA256"}) {
        String checksum = xml + suffix;
        assertTrue(RepositoryDataMigrationPaths.shouldDiscoverAsset(RepositoryFormat.YUM, checksum));
        assertTrue(RepositoryDataMigrationPaths.requiresRefresh(RepositoryFormat.YUM, checksum));
        assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(RepositoryFormat.MAVEN2, checksum));
      }
    }
    for (String other : new String[] {"pkg.rpm.sha1", "org/other-maven-metadata.xml.sha1",
        "org/maven-metadata.xml.asc", "org/maven-metadata.xml.sha1.md5", "org/maven-metadata.xml/child"}) {
      assertFalse(RepositoryDataMigrationPaths.requiresRefresh(RepositoryFormat.YUM, other), other);
    }
  }

  @Test
  void dockerDiscoveryOnlyKeepsMigratableManifestAndBlobAssets() {
    assertTrue(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.DOCKER, "v2/team/app/manifests/latest"));
    assertTrue(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.DOCKER, "v2/team/app/blobs/sha256:"
            + "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"));
    assertTrue(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.DOCKER, "v2/blobs/sha256:"
            + "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"));

    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.DOCKER, "v2/team/app/tags/list"));
    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.DOCKER, "v2/team/app/search?q=app"));
  }

  @Test
  void pubDiscoveryKeepsPackageMetadataAndArchiveAssetsOnly() {
    assertTrue(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.PUB, "api/packages/example_package"));
    assertTrue(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.PUB, "packages/example_package/versions/1.0.0.tar.gz"));
    assertTrue(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.PUB, "api/archives/example_package-1.0.0-beta.1.tar.gz"));
    assertTrue(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.PUB, "example_package/1.0.0/example_package-1.0.0.tar.gz"));
    assertTrue(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.PUB, "example_package/1.0.0-beta.1/example_package-1.0.0-beta.1.tar.gz"));

    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.PUB, "api/packages/example_package/versions/1.0.0"));
    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.PUB, "example_package/1.0.0/version.json"));
    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.PUB, "example_package/1.0.0/other_package-1.0.0.tar.gz"));
    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.PUB, "api/packages/versions/new"));
    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.PUB, "api/package-names"));
  }

  @Test
  void swiftDiscoveryKeepsOnlyValidSourceArchives() {
    assertTrue(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.SWIFT, "Acme/Demo/1.2.3.zip"));
    assertTrue(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.SWIFT, "/Acme/Demo/2.0.0-beta.1+build.7.zip"));

    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.SWIFT, "Acme/Demo/1.2.3"));
    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.SWIFT, "Acme/Demo/1.2.3/Package.swift"));
    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.SWIFT, "Acme/Demo/1.2.zip"));
    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.SWIFT, "Acme/Demo/1.2.3.ZIP"));
    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.SWIFT, "Acme/../1.2.3.zip"));
    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.SWIFT, "Acme/Demo/1.2.3.zip/"));
    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.SWIFT, null));
  }

  @Test
  void ansibleDiscoveryKeepsOnlyCanonicalCollectionArchives() {
    assertTrue(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.ANSIBLEGALAXY,
        "api/v3/plugin/ansible/content/published/collections/artifacts/acme-tools-1.2.3.tar.gz"));
    assertTrue(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.ANSIBLEGALAXY, "acme/tools/1.2.3/acme-tools-1.2.3.tar.gz"));

    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.ANSIBLEGALAXY, "api/v3/collections/acme/tools/versions/1.2.3/"));
    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.ANSIBLEGALAXY, "acme-tools-latest.tar.gz"));
  }

  @Test
  void huggingFaceDiscoveryKeepsOnlyCommitPinnedResolveAssets() {
    String commit = "0123456789abcdef0123456789abcdef01234567";

    assertTrue(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.HUGGINGFACE, "openai/gpt-oss/resolve/" + commit + "/config.json"));
    assertTrue(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.HUGGINGFACE, "legacy-model/resolve/" + commit + "/weights/model.bin"));

    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.HUGGINGFACE, "openai/gpt-oss/resolve/main/config.json"));
    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.HUGGINGFACE, "api/models/openai/gpt-oss"));
    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.HUGGINGFACE, "openai/gpt-oss/resolve/" + commit + "/../secret"));
  }

  @Test
  void rDiscoveryKeepsOnlyCanonicalSourcePackages() {
    assertTrue(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.R, "src/contrib/demo_1.2-3.tar.gz"));
    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.R, "src/contrib/PACKAGES.gz"));
    assertFalse(RepositoryDataMigrationPaths.shouldDiscoverAsset(
        RepositoryFormat.R, "bin/windows/contrib/4.6/demo_1.2-3.zip"));
  }

  @Test
  void checksumGenerationRunsForMavenNonChecksumContent() {
    assertTrue(RepositoryDataMigrationPaths.shouldGenerateMavenChecksumSiblings(
        MAVEN_PATH_PARSER.parsePath("com/acme/app/1.0/app-1.0.jar")));
    assertTrue(RepositoryDataMigrationPaths.shouldGenerateMavenChecksumSiblings(
        MAVEN_PATH_PARSER.parsePath("com/acme/app/maven-metadata.xml")));

    assertFalse(RepositoryDataMigrationPaths.shouldGenerateMavenChecksumSiblings(
        MAVEN_PATH_PARSER.parsePath("com/acme/app/1.0/app-1.0.jar.sha1")));
    assertTrue(RepositoryDataMigrationPaths.shouldGenerateMavenChecksumSiblings(
        MAVEN_PATH_PARSER.parsePath("com/acme/app/1.0/app-1.0.jar.asc")));
  }

  @Test
  void checksumSuffixMatchIsCaseInsensitive() {
    assertTrue(RepositoryDataMigrationPaths.isMavenChecksumPath("a/b/c.JAR.SHA512"));
  }
}
