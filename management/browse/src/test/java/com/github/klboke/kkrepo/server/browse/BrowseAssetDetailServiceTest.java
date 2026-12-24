package com.github.klboke.kkrepo.server.browse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.BlobObjectMetadata;
import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.AnsibleGalaxyRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.AptRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.AlpineRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BrowseNodeDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ConanRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.CondaRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.RRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SwiftRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.TerraformRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerManifestRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerManifestReferenceRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerTagRecord;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.support.dao.AssetDaoAdapter;
import com.github.klboke.kkrepo.server.support.dao.DockerRegistryDaoAdapter;
import com.github.klboke.kkrepo.server.support.dao.RepositoryDaoAdapter;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class BrowseAssetDetailServiceTest {

  @Test
  void alpineAttributesExposeOnlyTheActualDownloadTime() {
    var repo = repository(80L, "alpine-proxy", RepositoryFormat.ALPINE, RepositoryType.PROXY);
    String path = "v3.24/community/x86_64/adw-gtk3-6.5-r0.apk";
    for (Instant downloaded : new Instant[] {null, Instant.parse("2026-12-16T00:00:00Z")}) {
      var asset = new AssetRecord(81L, repo.id(), null, 83L, RepositoryFormat.ALPINE,
          path, PersistenceHashes.pathHash(path), "adw-gtk3-6.5-r0.apk", "apk",
          "application/octet-stream", 41L, downloaded, Instant.EPOCH, Map.of());
      var assets = new StubAssetDao(
          Map.of(key(repo.id(), path), asset), Map.of(83L, blob(83L, 41L)));
      var service = new BrowseAssetDetailService(new StubRepositoryDao(), assets, null, new ObjectMapper());
      var detail = service.detail(repo, path, null);
      assertEquals(downloaded, detail.lastDownloadedAt());
      assertEquals(Instant.EPOCH, detail.lastUpdatedAt());
    }
  }

  @Test
  void hostedRIndexDetailsFollowThePublishedPointerWithoutExposingTheSnapshotPath() {
    RepositoryRecord repository = repository(80L, "cran-hosted", RepositoryFormat.R, RepositoryType.HOSTED);
    String namespace = "src/contrib";
    String path = namespace + "/PACKAGES.gz";
    String hidden = ".r/snapshots/hash/7/PACKAGES.gz";
    AssetRecord asset = new AssetRecord(81L, repository.id(), null, 83L, RepositoryFormat.R,
        hidden, PersistenceHashes.pathHash(hidden), "PACKAGES.gz", "r-index", "application/x-gzip",
        41L, null, Instant.EPOCH, Map.of());
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(repository.id(), hidden), asset), Map.of(83L, blob(83L, 41L)));
    var service = new BrowseAssetDetailService(new StubRepositoryDao(), assets, null, new ObjectMapper());
    RRegistryDao registry = mock(RRegistryDao.class);
    service.setRRegistryDao(registry);

    assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
        () -> service.detail(repository, path, null)).getStatusCode());
    when(registry.findPublishedSnapshot(repository.id(), namespace)).thenReturn(Optional.of(
        new RRegistryDao.Snapshot(repository.id(), namespace, 7, 1, Map.of(path, hidden), "sha", Instant.EPOCH)));
    var detail = service.detail(repository, path, repository.name());
    assertEquals(path, detail.path());
    assertEquals("/repository/cran-hosted/" + path, detail.downloadUrl());
    assertEquals(41L, detail.size());
    assertEquals(Map.of("namespace", namespace, "generated", true), detail.r());
    assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
        () -> service.detail(repository, hidden, null)).getStatusCode());
    assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
        () -> service.detail(repository, path, "other-hosted")).getStatusCode());
  }

  @Test
  void rDetailExposesDurablePackageIdentityAndControlFields() {
    RepositoryRecord repository = repository(
        80L, "cran-hosted", RepositoryFormat.R, RepositoryType.HOSTED);
    String path = "src/contrib/demo_1.2.3.tar.gz";
    AssetRecord archive = new AssetRecord(
        81L, repository.id(), 82L, 83L, RepositoryFormat.R,
        path, PersistenceHashes.pathHash(path), archiveName(path),
        "r-source-package", "application/x-gzip", 512L,
        null, Instant.EPOCH, Map.of());
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(repository.id(), path), archive), Map.of(83L, blob(83L, 512L)));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(), assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])), new ObjectMapper());
    assertTrue(service.detail(repository, path, null).r().isEmpty());

    RRegistryDao r = mock(RRegistryDao.class);
    when(r.findPackageByPath(repository.id(), path)).thenReturn(Optional.of(
        rPackage(repository.id(), archive.id(), archive.componentId(), path)));
    service.setRRegistryDao(r);

    Map<String, Object> detail = service.detail(repository, path, null).r();

    assertEquals("src/contrib", detail.get("namespace"));
    assertEquals("demo", detail.get("package"));
    assertEquals("1.2.3", detail.get("version"));
    assertEquals("demo_1.2.3.tar.gz", detail.get("filename"));
    assertEquals("a".repeat(32), detail.get("md5"));
    assertEquals("b".repeat(64), detail.get("sha256"));
    assertEquals(512L, detail.get("size"));
    assertEquals(RRegistryDao.SOURCE_HOSTED, detail.get("source_kind"));
    assertEquals(repository.name(), detail.get("source_repository"));
    assertEquals(7L, detail.get("revision"));
    assertEquals(Instant.EPOCH, detail.get("indexed_at"));
    assertEquals("MIT", detail.get("license"));
    assertEquals("R (>= 4.3)", detail.get("depends"));
    assertEquals("methods", detail.get("imports"));
    assertEquals("Rcpp", detail.get("linkingto"));
    assertEquals("testthat", detail.get("suggests"));
    assertEquals("parallel", detail.get("enhances"));
    assertEquals("yes", detail.get("needscompilation"));
  }

  @ParameterizedTest
  @CsvSource({
      "src/contrib,.tar.gz",
      "bin/windows/contrib/4.5,.zip",
      "bin/macosx/big-sur-arm64/contrib/4.5,.tgz",
      "bin/linux/noble-x86_64/4.5/src/contrib,.tar.gz"})
  void rGroupDetailResolvesNexusBrowseProjectionToCanonicalPackagePath(
      String namespace, String extension) {
    RepositoryRecord group = repository(
        84L, "cran-group", RepositoryFormat.R, RepositoryType.GROUP);
    RepositoryRecord hosted = repository(
        85L, "cran-hosted", RepositoryFormat.R, RepositoryType.HOSTED);
    String browsePath = namespace + "/demo/1.2.3/demo_1.2.3" + extension;
    String storagePath = namespace + "/demo_1.2.3" + extension;
    AssetRecord archive = new AssetRecord(
        86L, hosted.id(), 87L, 88L, RepositoryFormat.R,
        storagePath, PersistenceHashes.pathHash(storagePath), archiveName(storagePath),
        "r-source-package", "application/x-gzip", 512L,
        null, Instant.EPOCH, Map.of());
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(hosted.id(), storagePath), archive), Map.of(88L, blob(88L, 512L)));
    RepositoryDao repositories = new StubRepositoryDao() {
      @Override
      public List<RepositoryRecord> listMembers(long repositoryId) {
        return repositoryId == group.id() ? List.of(hosted) : List.of();
      }
    };
    BrowseNodeDao browse = mock(BrowseNodeDao.class);
    when(browse.findNode(hosted.id(), browsePath)).thenReturn(Optional.of(
        new BrowseNodeDao.BrowseChild(
            1L, browsePath, archive.name(), 4, archive.id(), archive.componentId(),
            archive.size(), archive.contentType(), "a".repeat(40), Instant.EPOCH, false, true)));
    RRegistryDao r = mock(RRegistryDao.class);
    when(r.findPackageByPath(hosted.id(), storagePath)).thenReturn(Optional.of(
        rPackage(hosted.id(), archive.id(), archive.componentId(), storagePath)));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        repositories, assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])), new ObjectMapper());
    service.setBrowseNodeDao(browse);
    service.setRRegistryDao(r);

    BrowseAssetDetailService.BrowseAssetDetail detail =
        service.detail(group, browsePath, hosted.name());

    assertEquals(group.name(), detail.repository());
    assertEquals(hosted.name(), detail.sourceRepository());
    assertEquals(browsePath, detail.path());
    assertEquals("/repository/cran-group/" + storagePath, detail.downloadUrl());
    assertEquals("demo", detail.r().get("package"));
    assertEquals(namespace, detail.r().get("namespace"));
    assertEquals(List.of(key(hosted.id(), storagePath)), assets.pathLookups);
    assertEquals("/repository/cran-hosted/" + storagePath,
        service.detail(hosted, browsePath, null).downloadUrl());
  }

  @Test
  void helmGroupDetailAcceptsATransitiveSourceRepository() {
    RepositoryRecord group = repository(
        90L, "helm-group", RepositoryFormat.HELM, RepositoryType.GROUP);
    RepositoryRecord nested = repository(
        91L, "helm-nested", RepositoryFormat.HELM, RepositoryType.GROUP);
    RepositoryRecord hosted = repository(
        92L, "helm-hosted", RepositoryFormat.HELM, RepositoryType.HOSTED);
    String path = "demo-1.0.0.tgz";
    AssetRecord chart = new AssetRecord(
        93L, hosted.id(), 94L, 95L, RepositoryFormat.HELM,
        path, PersistenceHashes.pathHash(path), path,
        "chart", "application/gzip", 512L, null, Instant.EPOCH, Map.of());
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(hosted.id(), path), chart), Map.of(95L, blob(95L, 512L)));
    RepositoryDao repositories = mock(RepositoryDao.class);
    when(repositories.listMembers(group.id())).thenReturn(List.of(nested));
    when(repositories.listMembers(nested.id())).thenReturn(List.of(hosted, group));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        repositories,
        assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])),
        new ObjectMapper());

    BrowseAssetDetailService.BrowseAssetDetail detail =
        service.detail(group, path, hosted.name());

    assertEquals(group.name(), detail.repository());
    assertEquals(hosted.name(), detail.sourceRepository());
    assertEquals(path, detail.path());
  }

  @Test
  void rDetailFailsClosedForMissingOrConflictingRegistryState() {
    RepositoryRecord repository = repository(
        84L, "cran-hosted", RepositoryFormat.R, RepositoryType.HOSTED);
    String path = "src/contrib/demo_1.2.3.tar.gz";
    AssetRecord archive = new AssetRecord(
        85L, repository.id(), 86L, 87L, RepositoryFormat.R,
        path, PersistenceHashes.pathHash(path), archiveName(path),
        "r-source-package", "application/x-gzip", 512L,
        null, Instant.EPOCH, Map.of());
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(repository.id(), path), archive), Map.of(87L, blob(87L, 512L)));
    RRegistryDao r = mock(RRegistryDao.class);
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(), assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])), new ObjectMapper());
    service.setRRegistryDao(r);

    ResponseStatusException missing = assertThrows(
        ResponseStatusException.class, () -> service.detail(repository, path, null));
    assertEquals(HttpStatus.NOT_FOUND, missing.getStatusCode());

    when(r.findPackageByPath(repository.id(), path)).thenReturn(Optional.of(
        rPackage(repository.id(), 999L, archive.componentId(), path)));
    ResponseStatusException conflict = assertThrows(
        ResponseStatusException.class, () -> service.detail(repository, path, null));
    assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
  }

  @Test
  void alpineDetailMapsProjectedPathAndExposesRegistryIdentity() {
    RepositoryRecord repository = repository(
        65L, "alpine-hosted", RepositoryFormat.ALPINE, RepositoryType.HOSTED);
    String publicPath = "v3.23/main/x86_64/demo/1-r0/demo-1-r0.apk";
    String storagePath = "v3.23/main/x86_64/demo-1-r0.apk";
    AssetRecord archive = new AssetRecord(
        66L, repository.id(), 67L, 68L, RepositoryFormat.ALPINE,
        storagePath, PersistenceHashes.pathHash(storagePath), archiveName(storagePath),
        "alpine-apk-v2", "application/vnd.alpine.apk", 512L,
        null, Instant.EPOCH, Map.of());
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(repository.id(), storagePath), archive), Map.of(68L, blob(68L, 512L)));
    AlpineRegistryDao alpine = mock(AlpineRegistryDao.class);
    AlpineRegistryDao.PackageRecord record = alpinePackage(
        repository.id(), archive.id(), archive.componentId(), storagePath);
    when(alpine.findPackage(
        repository.id(), "v3.23/main/x86_64", "main", "demo", "1-r0", "x86_64"))
        .thenReturn(Optional.of(record));
    when(alpine.findPackageByPath(repository.id(), storagePath)).thenReturn(Optional.of(record));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(), assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])), new ObjectMapper());
    service.setAlpineRegistryDao(alpine);

    BrowseAssetDetailService.BrowseAssetDetail detail =
        service.detail(repository, publicPath, null);

    assertEquals(publicPath, detail.path());
    assertEquals(storagePath, assets.pathLookups.getFirst().split("\\|", 2)[1]);
    assertEquals("v3.23/main/x86_64", detail.alpine().get("namespace"));
    assertEquals("v3.23", detail.alpine().get("distribution"));
    assertEquals("main", detail.alpine().get("channel"));
    assertEquals("x86_64", detail.alpine().get("repository_architecture"));
    assertEquals("noarch", detail.alpine().get("package_architecture"));
    assertEquals("demo", detail.alpine().get("package"));
    assertEquals("1-r0", detail.alpine().get("version"));
    assertEquals("identity", detail.alpine().get("identity"));
    assertEquals("demo package", detail.alpine().get("description"));
    assertEquals("https://example.invalid/demo", detail.alpine().get("url"));
    assertEquals("MIT", detail.alpine().get("license"));
    assertEquals("demo", detail.alpine().get("origin"));
    assertEquals("admin@example.invalid", detail.alpine().get("maintainer"));
    assertEquals("musl", detail.alpine().get("depends"));
    assertEquals("cmd:demo", detail.alpine().get("provides"));
    assertEquals("busybox", detail.alpine().get("install_if"));
    assertEquals(AlpineRegistryDao.SOURCE_HOSTED, detail.alpine().get("source_kind"));
    assertEquals(repository.name(), detail.alpine().get("source_repository"));
  }

  @Test
  void alpineDetailFallsBackWithoutRegistryAndFailsClosedForMissingOrConflictingState() {
    RepositoryRecord repository = repository(
        69L, "alpine-hosted", RepositoryFormat.ALPINE, RepositoryType.HOSTED);
    String path = "v3.23/main/x86_64/demo-1-r0.apk";
    AssetRecord archive = new AssetRecord(
        70L, repository.id(), null, 71L, RepositoryFormat.ALPINE,
        path, PersistenceHashes.pathHash(path), archiveName(path),
        "alpine-apk-v2", "application/vnd.alpine.apk", 10L,
        null, Instant.EPOCH, Map.of());
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(repository.id(), path), archive), Map.of(71L, blob(71L, 10L)));
    BrowseAssetDetailService unavailable = new BrowseAssetDetailService(
        new StubRepositoryDao(), assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])), new ObjectMapper());
    assertTrue(unavailable.detail(repository, path, null).alpine().isEmpty());

    AlpineRegistryDao alpine = mock(AlpineRegistryDao.class);
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(), assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])), new ObjectMapper());
    service.setAlpineRegistryDao(alpine);
    ResponseStatusException missing = assertThrows(
        ResponseStatusException.class, () -> service.detail(repository, path, null));
    assertEquals(HttpStatus.NOT_FOUND, missing.getStatusCode());

    when(alpine.findPackageByPath(repository.id(), path)).thenReturn(Optional.of(
        alpinePackage(repository.id(), 999L, null, path)));
    ResponseStatusException conflict = assertThrows(
        ResponseStatusException.class, () -> service.detail(repository, path, null));
    assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
  }

  @Test
  void alpineBrowseProjectionKeepsOriginalPathWhenCoordinateIsInvalidOrFilenameDiffers() {
    RepositoryRecord repository = repository(
        72L, "alpine-hosted", RepositoryFormat.ALPINE, RepositoryType.HOSTED);
    String invalid = "v3.23//x86_64/demo/1-r0/demo-1-r0.apk";
    String mismatch = "v3.23/main/x86_64/demo/1-r0/wrong.apk";
    AssetRecord invalidAsset = new AssetRecord(
        73L, repository.id(), null, 74L, RepositoryFormat.ALPINE,
        invalid, PersistenceHashes.pathHash(invalid), archiveName(invalid),
        "alpine-apk-v2", "application/vnd.alpine.apk", 10L,
        null, Instant.EPOCH, Map.of());
    AssetRecord mismatchAsset = new AssetRecord(
        75L, repository.id(), null, 76L, RepositoryFormat.ALPINE,
        mismatch, PersistenceHashes.pathHash(mismatch), archiveName(mismatch),
        "alpine-apk-v2", "application/vnd.alpine.apk", 10L,
        null, Instant.EPOCH, Map.of());
    StubAssetDao assets = new StubAssetDao(
        Map.of(
            key(repository.id(), invalid), invalidAsset,
            key(repository.id(), mismatch), mismatchAsset),
        Map.of(74L, blob(74L, 10L), 76L, blob(76L, 10L)));
    AlpineRegistryDao alpine = mock(AlpineRegistryDao.class);
    when(alpine.findPackage(
        repository.id(), "v3.23/main/x86_64", "main", "demo", "1-r0", "x86_64"))
        .thenReturn(Optional.of(alpinePackage(
            repository.id(), 999L, null, "v3.23/main/x86_64/demo-1-r0.apk")));
    when(alpine.findPackageByPath(repository.id(), invalid)).thenReturn(Optional.of(
        alpinePackage(repository.id(), invalidAsset.id(), null, invalid)));
    when(alpine.findPackageByPath(repository.id(), mismatch)).thenReturn(Optional.of(
        alpinePackage(repository.id(), mismatchAsset.id(), null, mismatch)));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(), assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])), new ObjectMapper());
    service.setAlpineRegistryDao(alpine);

    assertEquals(invalid, service.detail(repository, invalid, null).path());
    assertEquals(mismatch, service.detail(repository, mismatch, null).path());
  }

  @Test
  void conanDetailResolvesTheWriteTimeBrowseProjectionAndTypedClientRoute() {
    RepositoryRecord repository = repository(
        70L, "conan-hosted", RepositoryFormat.CONAN, RepositoryType.HOSTED);
    String browsePath = "acme/demo/1.0/stable#rrev/conanfile.py";
    String storagePath =
        "conans/demo/1.0/acme/stable/revisions/rrev/files/conanfile.py";
    AssetRecord asset = new AssetRecord(
        71L, repository.id(), 72L, 73L, RepositoryFormat.CONAN, storagePath,
        PersistenceHashes.pathHash(storagePath), "conanfile.py", "conan-recipe",
        "text/x-python", 128L, null, Instant.EPOCH, Map.of());
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(repository.id(), storagePath), asset), Map.of(73L, blob(73L, 128L)));
    BrowseNodeDao browse = mock(BrowseNodeDao.class);
    when(browse.findNode(repository.id(), browsePath)).thenReturn(Optional.of(
        new BrowseNodeDao.BrowseChild(
            1L, browsePath, "conanfile.py", 6, asset.id(), asset.componentId(),
            asset.size(), asset.contentType(), "a".repeat(40), Instant.EPOCH, false, true)));
    ConanRegistryDao conan = mock(ConanRegistryDao.class);
    ConanRegistryDao.RevisionFile file = new ConanRegistryDao.RevisionFile(
        1L, ConanRegistryDao.OWNER_RECIPE, 2L, "conanfile.py", asset.id(),
        "b".repeat(32), "a".repeat(40), "c".repeat(64), 128L, "text/x-python",
        null, Instant.EPOCH, Instant.EPOCH);
    when(conan.findFileByAssetId(asset.id())).thenReturn(Optional.of(
        new ConanRegistryDao.AssetFile(
            file,
            new ConanRegistryDao.RecipeCoordinate(
                repository.id(), "demo", "1.0", "acme", "stable"),
            "rrev", null, null)));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(), assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])), new ObjectMapper());
    service.setBrowseNodeDao(browse);
    service.setConanRegistryDao(conan);

    BrowseAssetDetailService.BrowseAssetDetail detail =
        service.detail(repository, browsePath, null);

    assertEquals(browsePath, detail.path());
    assertEquals("conanfile.py", detail.name());
    assertEquals(
        "/repository/conan-hosted/v2/conans/demo/1.0/acme/stable/revisions/rrev/files/"
            + "conanfile.py",
        detail.downloadUrl());
    assertEquals(List.of(key(repository.id(), storagePath)), assets.pathLookups);
  }

  @Test
  void conanGroupDetailUsesTheSelectedSourceProjectionWithoutPathRemapping() {
    RepositoryRecord group = repository(
        75L, "conan-group", RepositoryFormat.CONAN, RepositoryType.GROUP);
    RepositoryRecord hosted = repository(
        76L, "conan-hosted", RepositoryFormat.CONAN, RepositoryType.HOSTED);
    String browsePath = "acme/demo/1.0/stable#rrev/conanfile.py";
    String storagePath =
        "conans/demo/1.0/acme/stable/revisions/rrev/files/conanfile.py";
    AssetRecord asset = new AssetRecord(
        77L, hosted.id(), 78L, 79L, RepositoryFormat.CONAN, storagePath,
        PersistenceHashes.pathHash(storagePath), "conanfile.py", "conan-recipe",
        "text/x-python", 128L, null, Instant.EPOCH, Map.of());
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(hosted.id(), storagePath), asset), Map.of(79L, blob(79L, 128L)));
    RepositoryDao repositories = new StubRepositoryDao() {
      @Override
      public List<RepositoryRecord> listMembers(long repositoryId) {
        return repositoryId == group.id() ? List.of(hosted) : List.of();
      }
    };
    BrowseNodeDao browse = mock(BrowseNodeDao.class);
    when(browse.findNode(hosted.id(), browsePath)).thenReturn(Optional.of(
        new BrowseNodeDao.BrowseChild(
            1L, browsePath, "conanfile.py", 6, asset.id(), asset.componentId(),
            asset.size(), asset.contentType(), "a".repeat(40), Instant.EPOCH, false, true)));
    ConanRegistryDao conan = mock(ConanRegistryDao.class);
    ConanRegistryDao.RevisionFile file = new ConanRegistryDao.RevisionFile(
        1L, ConanRegistryDao.OWNER_RECIPE, 2L, "conanfile.py", asset.id(),
        "b".repeat(32), "a".repeat(40), "c".repeat(64), 128L, "text/x-python",
        null, Instant.EPOCH, Instant.EPOCH);
    when(conan.findFileByAssetId(asset.id())).thenReturn(Optional.of(
        new ConanRegistryDao.AssetFile(
            file, new ConanRegistryDao.RecipeCoordinate(
                hosted.id(), "demo", "1.0", "acme", "stable"),
            "rrev", null, null)));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        repositories, assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])), new ObjectMapper());
    service.setBrowseNodeDao(browse);
    service.setConanRegistryDao(conan);

    BrowseAssetDetailService.BrowseAssetDetail detail =
        service.detail(group, browsePath, hosted.name());

    assertEquals(group.name(), detail.repository());
    assertEquals(hosted.name(), detail.sourceRepository());
    assertEquals(browsePath, detail.path());
    assertEquals(List.of(key(hosted.id(), storagePath)), assets.pathLookups);
  }

  @Test
  void conanDetailFailsClosedWithoutProjectionOrTypedIdentity() {
    RepositoryRecord repository = repository(
        74L, "conan-hosted", RepositoryFormat.CONAN, RepositoryType.HOSTED);
    StubAssetDao assets = new StubAssetDao(Map.of(), Map.of());
    BrowseAssetDetailService unavailable = new BrowseAssetDetailService(
        new StubRepositoryDao(), assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])), new ObjectMapper());
    ResponseStatusException projectionMissing = assertThrows(
        ResponseStatusException.class,
        () -> unavailable.detail(repository, "browse/file", null));
    assertEquals(HttpStatus.CONFLICT, projectionMissing.getStatusCode());

    BrowseNodeDao browse = mock(BrowseNodeDao.class);
    BrowseAssetDetailService missing = new BrowseAssetDetailService(
        new StubRepositoryDao(), assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])), new ObjectMapper());
    missing.setBrowseNodeDao(browse);
    assertEquals(HttpStatus.NOT_FOUND, assertThrows(
        ResponseStatusException.class,
        () -> missing.detail(repository, "browse/file", null)).getStatusCode());
  }

  @Test
  void aptDetailMapsProjectedPathAndExposesRegistryIdentity() {
    RepositoryRecord repository = repository(
        55L, "apt-hosted", RepositoryFormat.APT, RepositoryType.HOSTED);
    String publicPath = "stable/main/demo/1.2.3/amd64/demo_1.2.3_amd64.deb";
    String storagePath = "pool/d/demo/demo_1.2.3_amd64.deb";
    AssetRecord archive = new AssetRecord(
        56L, repository.id(), 57L, 58L, RepositoryFormat.APT,
        storagePath, PersistenceHashes.pathHash(storagePath), archiveName(storagePath),
        "apt-package", "application/vnd.debian.binary-package", 512L,
        null, Instant.EPOCH, Map.of());
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(repository.id(), storagePath), archive), Map.of(58L, blob(58L, 512L)));
    AptRegistryDao apt = mock(AptRegistryDao.class);
    AptRegistryDao.PackageRecord record = aptPackage(
        repository.id(), archive.id(), archive.componentId(), storagePath);
    when(apt.findPackage(repository.id(), "stable", "main", "demo", "1.2.3", "amd64"))
        .thenReturn(Optional.of(record));
    when(apt.findPackageByPath(repository.id(), storagePath)).thenReturn(Optional.of(record));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(), assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])), new ObjectMapper());
    service.setAptRegistryDao(apt);

    BrowseAssetDetailService.BrowseAssetDetail detail =
        service.detail(repository, publicPath, null);

    assertEquals(publicPath, detail.path());
    assertEquals(storagePath, assets.pathLookups.getFirst().split("\\|", 2)[1]);
    assertEquals("stable", detail.apt().get("distribution"));
    assertEquals("main", detail.apt().get("component"));
    assertEquals("amd64", detail.apt().get("architecture"));
    assertEquals("demo", detail.apt().get("package"));
    assertEquals("1.2.3", detail.apt().get("version"));
    assertEquals("demo", detail.apt().get("source_package"));
    assertEquals("admin@example.invalid", detail.apt().get("maintainer"));
    assertEquals("demo package", detail.apt().get("description"));
    assertEquals("libc6", detail.apt().get("depends"));
    assertEquals(AptRegistryDao.SOURCE_HOSTED, detail.apt().get("source_kind"));
    assertEquals(repository.name(), detail.apt().get("source_repository"));
  }

  @Test
  void aptDetailFallsBackWithoutRegistryAndFailsClosedForMissingOrConflictingState() {
    RepositoryRecord repository = repository(
        59L, "apt-hosted", RepositoryFormat.APT, RepositoryType.HOSTED);
    String path = "pool/d/demo/demo_1.2.3_amd64.deb";
    AssetRecord archive = new AssetRecord(
        60L, repository.id(), null, 61L, RepositoryFormat.APT,
        path, PersistenceHashes.pathHash(path), archiveName(path),
        "apt-package", "application/vnd.debian.binary-package", 10L,
        null, Instant.EPOCH, Map.of());
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(repository.id(), path), archive), Map.of(61L, blob(61L, 10L)));
    BrowseAssetDetailService unavailable = new BrowseAssetDetailService(
        new StubRepositoryDao(), assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])), new ObjectMapper());
    assertTrue(unavailable.detail(repository, path, null).apt().isEmpty());

    AptRegistryDao apt = mock(AptRegistryDao.class);
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(), assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])), new ObjectMapper());
    service.setAptRegistryDao(apt);
    ResponseStatusException missing = assertThrows(
        ResponseStatusException.class, () -> service.detail(repository, path, null));
    assertEquals(HttpStatus.NOT_FOUND, missing.getStatusCode());

    when(apt.findPackageByPath(repository.id(), path)).thenReturn(Optional.of(
        aptPackage(repository.id(), 999L, null, path)));
    ResponseStatusException conflict = assertThrows(
        ResponseStatusException.class, () -> service.detail(repository, path, null));
    assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
  }

  @Test
  void ansibleCollectionDetailResolvesPublicPathAndShowsBoundedRegistryMetadata() {
    RepositoryRecord repository = repository(
        1L, "ansible-hosted", RepositoryFormat.ANSIBLEGALAXY, RepositoryType.HOSTED);
    String publicPath = "acme/tools/1.2.3/acme-tools-1.2.3.tar.gz";
    String storagePath =
        "api/v3/plugin/ansible/content/published/collections/artifacts/acme-tools-1.2.3.tar.gz";
    AssetRecord archive = new AssetRecord(
        10L, repository.id(), 20L, 100L, RepositoryFormat.ANSIBLEGALAXY,
        storagePath, PersistenceHashes.pathHash(storagePath), "acme-tools-1.2.3.tar.gz",
        "ansible-collection", "application/octet-stream", 512L, null,
        Instant.parse("2026-07-21T00:00:00Z"), Map.of());
    AssetBlobRecord blob = blob(100L, 512L);
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(repository.id(), storagePath), archive), Map.of(blob.id(), blob));
    AnsibleGalaxyRegistryDao registry = mock(AnsibleGalaxyRegistryDao.class);
    AnsibleGalaxyRegistryDao.CollectionVersion version = ansibleVersion(repository.id());
    when(registry.findVersionByArtifactFilename(repository.id(), archive.name()))
        .thenReturn(Optional.of(version));
    when(registry.listSignatures(version.id())).thenReturn(List.of(
        new AnsibleGalaxyRegistryDao.Signature(
            1L, version.id(), null, "b".repeat(64), "ABCD", "HOSTED", Instant.now())));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(), assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])), new ObjectMapper());
    service.setAnsibleGalaxyRegistryDao(registry);

    BrowseAssetDetailService.BrowseAssetDetail detail =
        service.detail(repository, publicPath, null);

    assertEquals(publicPath, detail.path());
    assertEquals("acme-tools-1.2.3.tar.gz", detail.name());
    assertEquals("acme", detail.ansible().get("namespace"));
    assertEquals("tools", detail.ansible().get("name"));
    assertEquals("1.2.3", detail.ansible().get("version"));
    assertEquals("signed", detail.ansible().get("signature_status"));
    assertEquals(1, detail.ansible().get("signature_count"));
    assertEquals(Map.of("acme.base", ">=1.0.0"), detail.ansible().get("dependencies"));
    assertEquals(List.of(key(repository.id(), storagePath)), assets.pathLookups);
  }

  @Test
  void ansibleCollectionDetailRejectsAPathWhoseCoordinatesDoNotMatchTheArtifact() {
    RepositoryRecord repository = repository(
        1L, "ansible-hosted", RepositoryFormat.ANSIBLEGALAXY, RepositoryType.HOSTED);
    String storagePath =
        "api/v3/plugin/ansible/content/published/collections/artifacts/acme-tools-1.2.3.tar.gz";
    AssetRecord archive = new AssetRecord(
        10L, repository.id(), 20L, 100L, RepositoryFormat.ANSIBLEGALAXY,
        storagePath, PersistenceHashes.pathHash(storagePath), "acme-tools-1.2.3.tar.gz",
        "ansible-collection", "application/octet-stream", 512L, null,
        Instant.parse("2026-07-21T00:00:00Z"), Map.of());
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(repository.id(), storagePath), archive), Map.of());
    AnsibleGalaxyRegistryDao registry = mock(AnsibleGalaxyRegistryDao.class);
    when(registry.findVersionByArtifactFilename(repository.id(), archive.name()))
        .thenReturn(Optional.of(ansibleVersion(repository.id())));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(), assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])), new ObjectMapper());
    service.setAnsibleGalaxyRegistryDao(registry);

    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> service.detail(
            repository, "allowed/prefix/9.9.9/acme-tools-1.2.3.tar.gz", null));

    assertEquals(HttpStatus.NOT_FOUND, error.getStatusCode());
    assertTrue(error.getReason().contains("does not match"));
    verify(registry, never()).listSignatures(30L);
    assertEquals(List.of(key(repository.id(), storagePath)), assets.pathLookups);
  }

  @Test
  void ansibleCollectionDetailFailsClosedWhenTheRegistryIdentityIsUnavailable() {
    RepositoryRecord repository = repository(
        1L, "ansible-hosted", RepositoryFormat.ANSIBLEGALAXY, RepositoryType.HOSTED);
    String publicPath = "acme/tools/1.2.3/acme-tools-1.2.3.tar.gz";
    String storagePath =
        "api/v3/plugin/ansible/content/published/collections/artifacts/acme-tools-1.2.3.tar.gz";
    AssetRecord archive = new AssetRecord(
        10L, repository.id(), 20L, 100L, RepositoryFormat.ANSIBLEGALAXY,
        storagePath, PersistenceHashes.pathHash(storagePath), "acme-tools-1.2.3.tar.gz",
        "ansible-collection", "application/octet-stream", 512L, null,
        Instant.parse("2026-07-21T00:00:00Z"), Map.of());
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(repository.id(), storagePath), archive), Map.of());
    BrowseAssetDetailService missingRegistry = new BrowseAssetDetailService(
        new StubRepositoryDao(), assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])), new ObjectMapper());

    ResponseStatusException unavailable = assertThrows(ResponseStatusException.class,
        () -> missingRegistry.detail(repository, publicPath, null));

    assertEquals(HttpStatus.NOT_FOUND, unavailable.getStatusCode());
    assertTrue(unavailable.getReason().contains("identity not found"));

    AnsibleGalaxyRegistryDao emptyRegistry = mock(AnsibleGalaxyRegistryDao.class);
    BrowseAssetDetailService missingIdentity = new BrowseAssetDetailService(
        new StubRepositoryDao(), assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])), new ObjectMapper());
    missingIdentity.setAnsibleGalaxyRegistryDao(emptyRegistry);

    ResponseStatusException absent = assertThrows(ResponseStatusException.class,
        () -> missingIdentity.detail(repository, publicPath, null));

    assertEquals(HttpStatus.NOT_FOUND, absent.getStatusCode());
    assertTrue(absent.getReason().contains("identity not found"));
  }

  @Test
  void ansibleGroupDetailTraversesNestedMembersAndKeepsSourceIdentity() {
    RepositoryRecord group = repository(
        10L, "ansible-group", RepositoryFormat.ANSIBLEGALAXY, RepositoryType.GROUP);
    RepositoryRecord nested = repository(
        11L, "ansible-nested", RepositoryFormat.ANSIBLEGALAXY, RepositoryType.GROUP);
    RepositoryRecord hosted = repository(
        12L, "ansible-hosted", RepositoryFormat.ANSIBLEGALAXY, RepositoryType.HOSTED);
    String publicPath = "acme/tools/1.2.3/acme-tools-1.2.3.tar.gz";
    String storagePath =
        "api/v3/plugin/ansible/content/published/collections/artifacts/acme-tools-1.2.3.tar.gz";
    AssetRecord archive = new AssetRecord(
        10L, hosted.id(), 20L, 100L, RepositoryFormat.ANSIBLEGALAXY,
        storagePath, PersistenceHashes.pathHash(storagePath), "acme-tools-1.2.3.tar.gz",
        "ansible-collection", "application/octet-stream", 512L, null,
        Instant.parse("2026-07-21T00:00:00Z"), Map.of());
    AssetBlobRecord blob = blob(100L, 512L);
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(hosted.id(), storagePath), archive), Map.of(blob.id(), blob));
    RepositoryDao repositories = mock(RepositoryDao.class);
    when(repositories.listMembers(group.id())).thenReturn(List.of(nested));
    when(repositories.listMembers(nested.id())).thenReturn(List.of(hosted, group));
    AnsibleGalaxyRegistryDao registry = mock(AnsibleGalaxyRegistryDao.class);
    when(registry.findVersionByArtifactFilename(hosted.id(), archive.name()))
        .thenReturn(Optional.of(ansibleVersion(hosted.id())));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        repositories, assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])), new ObjectMapper());
    service.setAnsibleGalaxyRegistryDao(registry);

    BrowseAssetDetailService.BrowseAssetDetail detail =
        service.detail(group, publicPath, hosted.name());

    assertEquals(group.name(), detail.repository());
    assertEquals(hosted.name(), detail.sourceRepository());
    assertEquals(hosted.name(), detail.ansible().get("source_repository"));
    assertEquals("unsigned", detail.ansible().get("signature_status"));
  }

  @Test
  void composerInternalRouteDetailIsNotExposedAsDownloadableAsset() {
    RepositoryRecord repository = repository(
        1L, "composer-proxy", RepositoryFormat.COMPOSER, RepositoryType.PROXY);
    StubAssetDao assets = new StubAssetDao(Map.of(), Map.of());
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(),
        assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])),
        new ObjectMapper());

    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> service.detail(repository, "_composer/routes/token.json", null));

    assertEquals(HttpStatus.NOT_FOUND, error.getStatusCode());
    assertEquals(List.of(), assets.pathLookups);
  }

  @Test
  void terraformInternalRouteDetailIsNotExposedAsDownloadableAsset() {
    RepositoryRecord repository = repository(
        1L, "terraform-proxy", RepositoryFormat.TERRAFORM, RepositoryType.PROXY);
    StubAssetDao assets = new StubAssetDao(Map.of(), Map.of());
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(),
        assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])),
        new ObjectMapper());

    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> service.detail(repository, ".terraform/routes/token.json", null));

    assertEquals(HttpStatus.NOT_FOUND, error.getStatusCode());
    assertEquals(List.of(), assets.pathLookups);
  }

  @Test
  void swiftInternalSignatureDetailIsNotExposedAsDownloadableAsset() {
    RepositoryRecord repository = repository(
        1L, "swift-hosted", RepositoryFormat.SWIFT, RepositoryType.HOSTED);
    StubAssetDao assets = new StubAssetDao(Map.of(), Map.of());
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(),
        assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])),
        new ObjectMapper());

    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> service.detail(repository, ".swift/signatures/acme/library/1.2.3/source.cms", null));

    assertEquals(HttpStatus.NOT_FOUND, error.getStatusCode());
    assertEquals(List.of(), assets.pathLookups);
  }

  @Test
  void swiftBrowseOnlyManifestDetailShowsFileInfoWithoutDownload() {
    RepositoryRecord repository = repository(
        1L, "swift-hosted", RepositoryFormat.SWIFT, RepositoryType.HOSTED);
    String actualPath = "Alamofire/Alamofire/5.12.0/Package@swift-6.0.swift";
    AssetRecord manifest = new AssetRecord(
        10L,
        repository.id(),
        null,
        null,
        RepositoryFormat.SWIFT,
        actualPath,
        PersistenceHashes.pathHash(actualPath),
        "Package@swift-6.0.swift",
        "swift-manifest",
        "text/x-swift",
        128L,
        null,
        Instant.parse("2026-07-17T00:00:00Z"),
        Map.of());
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(repository.id(), actualPath), manifest),
        Map.of());
    SwiftRegistryDao swift = mock(SwiftRegistryDao.class);
    Instant updatedAt = Instant.parse("2026-07-17T00:00:00Z");
    SwiftRegistryDao.Release release = new SwiftRegistryDao.Release(
        50L,
        repository.id(),
        20L,
        "alamofire",
        "Alamofire",
        "alamofire",
        "Alamofire",
        "5.12.0",
        updatedAt,
        "{}",
        "a".repeat(64),
        11L,
        null,
        null,
        null,
        "GITHUB_PROXY",
        7L,
        SwiftRegistryDao.RELEASE_READY,
        updatedAt,
        updatedAt);
    when(swift.findRelease(repository.id(), "alamofire", "alamofire", "5.12.0"))
        .thenReturn(Optional.of(release));
    when(swift.listManifests(release.id())).thenReturn(List.of(
        new SwiftRegistryDao.Manifest(
            release.id(), "Package@swift-6.0.swift", "6.0", manifest.id(), "b".repeat(64))));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(),
        assets,
        null,
        null,
        swift,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])),
        new ObjectMapper());

    BrowseAssetDetailService.BrowseAssetDetail detail = service.detail(
        repository,
        "Alamofire/Alamofire/5.12.0/swift_manifests/Package@swift-6.0.swift",
        null);

    assertEquals("Package@swift-6.0.swift", detail.name());
    assertEquals(128L, detail.size());
    assertEquals("text/x-swift", detail.contentType());
    assertEquals(null, detail.downloadUrl());
    assertEquals("b".repeat(64), detail.checksum().get("sha256"));
    assertEquals("manifest", detail.swift().get("asset_kind"));
    assertEquals("Package@swift-6.0.swift", detail.swift().get("manifest_filename"));
    assertEquals("6.0", detail.swift().get("swift_tools_version"));
    assertTrue((Boolean) detail.content().get("generated"));
    assertTrue((Boolean) detail.provenance().get("dynamic"));
    assertEquals(List.of(), assets.pathLookups);
  }

  @Test
  void composerProxyDetailInfersPackageCoordinatesFromNexusPathForUsage() {
    RepositoryRecord repository = repository(
        1L, "composer-proxy", RepositoryFormat.COMPOSER, RepositoryType.PROXY);
    String path = "company/example/1.2.3/company-example-1.2.3.zip";
    AssetRecord archive = new AssetRecord(
        10L,
        repository.id(),
        null,
        100L,
        RepositoryFormat.COMPOSER,
        path,
        PersistenceHashes.pathHash(path),
        "company-example-1.2.3.zip",
        "composer-dist",
        "application/zip",
        1024L,
        null,
        Instant.parse("2026-07-12T00:00:00Z"),
        Map.of());
    AssetBlobRecord blob = blob(100L, 1024L);
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(repository.id(), path), archive),
        Map.of(blob.id(), blob));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(),
        assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])),
        new ObjectMapper());

    BrowseAssetDetailService.BrowseAssetDetail detail = service.detail(repository, path, null);

    assertEquals("DIST", detail.composer().get("asset_kind"));
    assertEquals("company/example", detail.composer().get("package_name"));
    assertEquals("1.2.3", detail.composer().get("version"));
  }

  @Test
  void huggingFaceModelFileDetailExposesImmutableModelIdentity() {
    RepositoryRecord repository = repository(
        80L, "huggingface-proxy", RepositoryFormat.HUGGINGFACE, RepositoryType.PROXY);
    String commit = "a".repeat(40);
    String path = "org/model/resolve/" + commit + "/model.safetensors";
    String browsePath = "org/model/" + commit + "/model.safetensors";
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("huggingfaceRole", "model-file");
    attributes.put("repoId", "org/model");
    attributes.put("commit", commit);
    attributes.put("requestedRef", "main");
    attributes.put("filePath", "model.safetensors");
    attributes.put("fileKind", "SAFETENSORS");
    attributes.put("lfsSha256", "b".repeat(64));
    attributes.put("expectedSize", 1024L);
    attributes.put("library", "transformers");
    attributes.put("pipeline", "text-classification");
    attributes.put("license", "apache-2.0");
    attributes.put("private", false);
    attributes.put("gated", false);
    AssetRecord model = new AssetRecord(
        81L, repository.id(), 82L, 83L, RepositoryFormat.HUGGINGFACE,
        path, PersistenceHashes.pathHash(path), "model.safetensors",
        "huggingface-model-file", "application/octet-stream", 1024L,
        null, Instant.EPOCH, attributes);
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(repository.id(), path), model), Map.of(83L, blob(83L, 1024L)));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(), assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])), new ObjectMapper());
    BrowseNodeDao browse = mock(BrowseNodeDao.class);
    when(browse.findNode(repository.id(), browsePath)).thenReturn(Optional.of(
        new BrowseNodeDao.BrowseChild(
            1L, browsePath, "model.safetensors", 3, model.id(), model.componentId(),
            model.size(), model.contentType(), "c".repeat(40), Instant.EPOCH, false, true)));
    service.setBrowseNodeDao(browse);

    BrowseAssetDetailService.BrowseAssetDetail detail =
        service.detail(repository, browsePath, null);

    assertEquals(browsePath, detail.path());
    assertEquals("/repository/huggingface-proxy/" + path, detail.downloadUrl());
    assertEquals("org/model", detail.huggingface().get("repoId"));
    assertEquals(commit, detail.huggingface().get("commit"));
    assertEquals("main", detail.huggingface().get("requestedRef"));
    assertEquals("model.safetensors", detail.huggingface().get("filePath"));
    assertEquals("SAFETENSORS", detail.huggingface().get("fileKind"));
    assertEquals("b".repeat(64), detail.huggingface().get("lfsSha256"));
    assertEquals(1024L, detail.huggingface().get("expectedSize"));
    assertEquals("transformers", detail.huggingface().get("library"));
    assertEquals("text-classification", detail.huggingface().get("pipeline"));
    assertEquals("apache-2.0", detail.huggingface().get("license"));
    assertEquals(false, detail.huggingface().get("private"));
    assertEquals(false, detail.huggingface().get("gated"));
    assertEquals("READY", detail.huggingface().get("cacheState"));
  }

  @Test
  void composerHostedDetailUsesAssetUploaderWhenBlobWasReused() {
    RepositoryRecord repository = repository(
        1L, "composer-hosted", RepositoryFormat.COMPOSER, RepositoryType.HOSTED);
    String path = "company/example/1.2.3/company-example-1.2.3.zip";
    AssetRecord archive = new AssetRecord(
        10L,
        repository.id(),
        null,
        100L,
        RepositoryFormat.COMPOSER,
        path,
        PersistenceHashes.pathHash(path),
        "company-example-1.2.3.zip",
        "composer-dist",
        "application/zip",
        1024L,
        null,
        Instant.parse("2026-07-12T00:00:00Z"),
        Map.of("createdBy", "admin", "createdByIp", "127.0.0.1"));
    AssetBlobRecord reusedBlob = new AssetBlobRecord(
        100L,
        1L,
        "s3://bucket/composer/company-example-1.2.3.zip",
        PersistenceHashes.pathHash("s3://bucket/composer/company-example-1.2.3.zip"),
        "composer/company-example-1.2.3.zip",
        PersistenceHashes.pathHash("composer/company-example-1.2.3.zip"),
        "sha1",
        "sha256",
        "md5",
        1024L,
        "application/zip",
        "system",
        null,
        Instant.parse("2026-07-11T00:00:00Z"),
        Instant.parse("2026-07-11T00:00:00Z"),
        Map.of());
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(repository.id(), path), archive),
        Map.of(reusedBlob.id(), reusedBlob));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(),
        assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])),
        new ObjectMapper());

    BrowseAssetDetailService.BrowseAssetDetail detail = service.detail(repository, path, null);

    assertEquals("admin", detail.uploader());
    assertEquals("127.0.0.1", detail.uploaderIp());
  }

  @Test
  void npmTarballWithoutRootDocumentFallsBackToTarballPackageJson() throws IOException {
    RepositoryRecord repository = repository(1L, "npm-hosted", RepositoryFormat.NPM, RepositoryType.HOSTED);
    String tarballPath = "demo/-/demo-1.0.0.tgz";
    byte[] tarballBytes = tarball("""
        {"name":"demo","version":"1.0.0","license":"MIT","keywords":["browse","fallback"]}
        """);
    AssetRecord tarball = asset(10L, repository.id(), 100L, tarballPath);
    AssetBlobRecord blob = blob(100L, tarballBytes.length);
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(repository.id(), tarballPath), tarball),
        Map.of(blob.id(), blob));
    StubBlobStorage storage = new StubBlobStorage(tarballBytes);
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(),
        assets,
        new StubBlobStorageRegistry(storage),
        new ObjectMapper());

    BrowseAssetDetailService.BrowseAssetDetail detail = service.detail(repository, tarballPath, null);

    assertEquals("TARBALL", detail.npm().get("asset_kind"));
    assertEquals("MIT", detail.npm().get("license"));
    assertEquals("browse fallback", detail.npm().get("keywords"));
    assertEquals("demo", detail.npm().get("name"));
    assertEquals("1.0.0", detail.npm().get("version"));
    assertEquals(1, storage.gets);
    assertEquals(List.of(key(repository.id(), tarballPath), key(repository.id(), "demo")), assets.pathLookups);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"demo", "simple", "packages"})
  void pypiPublicPathDownloadUrlUsesPackagesProtocolPath(String project) {
    RepositoryRecord repository = repository(1L, "pypi-hosted", RepositoryFormat.PYPI, RepositoryType.HOSTED);
    String publicPath = project + "/1.0.0/demo-1.0.0-py3-none-any.whl";
    String storagePath = "packages/" + publicPath;
    AssetRecord wheel = asset(10L, repository.id(), 100L, storagePath, RepositoryFormat.PYPI);
    AssetBlobRecord blob = blob(100L, 952L);
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(repository.id(), storagePath), wheel),
        Map.of(blob.id(), blob));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(),
        assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])),
        new ObjectMapper());

    BrowseAssetDetailService.BrowseAssetDetail detail = service.detail(repository, publicPath, null);

    assertEquals("/repository/pypi-hosted/" + storagePath, detail.downloadUrl());
    assertEquals(List.of(key(repository.id(), storagePath)), assets.pathLookups);
  }

  @Test
  void terraformPublicProviderPathsResolveToRevisionedStorageAssets() {
    RepositoryRecord repository = repository(
        1L, "terraform-hosted", RepositoryFormat.TERRAFORM, RepositoryType.HOSTED);
    String base = "v1/providers/acme/demo/1.0.10";
    String filename = "terraform-provider-demo_1.0.10_linux_amd64.zip";
    String archivePath = base + "/package/linux/" + filename;
    String sumsPath = base + "/metadata-r2/terraform-provider-demo_1.0.10_SHA256SUMS";
    String signaturePath = sumsPath + ".sig";
    AssetRecord archive = asset(
        10L, repository.id(), 100L, archivePath, RepositoryFormat.TERRAFORM);
    AssetRecord sums = asset(
        11L, repository.id(), 101L, sumsPath, RepositoryFormat.TERRAFORM);
    AssetRecord signature = asset(
        12L, repository.id(), 102L, signaturePath, RepositoryFormat.TERRAFORM);
    StubAssetDao assets = new StubAssetDao(
        Map.of(
            key(repository.id(), archivePath), archive,
            key(repository.id(), sumsPath), sums,
            key(repository.id(), signaturePath), signature),
        Map.of(
            100L, blob(100L, 1024L),
            101L, blob(101L, 128L),
            102L, blob(102L, 287L)));
    TerraformRegistryDao terraform = mock(TerraformRegistryDao.class);
    when(terraform.listProviderPlatforms(repository.id(), "acme", "demo", "1.0.10"))
        .thenReturn(List.of(new TerraformRegistryDao.ProviderPlatform(
            repository.id(), "acme", "demo", "1.0.10", "linux", "amd64",
            filename, archivePath, "sha256", "5.0", 2,
            Instant.parse("2026-07-16T02:30:42Z"))));
    when(terraform.findProviderState(repository.id(), "acme", "demo", "1.0.10"))
        .thenReturn(Optional.of(new TerraformRegistryDao.ProviderState(
            repository.id(), "acme", "demo", "1.0.10", 2,
            sumsPath, signaturePath, 1, Instant.parse("2026-07-16T02:30:42Z"))));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(),
        assets,
        null,
        terraform,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])),
        new ObjectMapper());

    String publicArchive = base + "/download/linux/amd64/" + filename;
    BrowseAssetDetailService.BrowseAssetDetail archiveDetail =
        service.detail(repository, publicArchive, null);
    assertEquals(publicArchive, archiveDetail.path());
    assertEquals(filename, archiveDetail.name());
    assertEquals("/repository/terraform-hosted/" + publicArchive, archiveDetail.downloadUrl());

    String publicSums = base + "/download/linux/amd64/SHA256SUMS";
    BrowseAssetDetailService.BrowseAssetDetail sumsDetail =
        service.detail(repository, publicSums, null);
    assertEquals(publicSums, sumsDetail.path());
    assertEquals("SHA256SUMS", sumsDetail.name());
    assertEquals("/repository/terraform-hosted/" + publicSums, sumsDetail.downloadUrl());
    assertTrue(assets.pathLookups.contains(key(repository.id(), archivePath)));
    assertTrue(assets.pathLookups.contains(key(repository.id(), sumsPath)));

    String versionsPath = "v1/providers/acme/demo/versions.json";
    BrowseAssetDetailService.BrowseAssetDetail versionsDetail =
        service.detail(repository, versionsPath, null);
    assertEquals(versionsPath, versionsDetail.path());
    assertEquals("versions.json", versionsDetail.name());
    assertEquals("application/json", versionsDetail.contentType());
    assertEquals("/repository/terraform-hosted/" + versionsPath, versionsDetail.downloadUrl());
    assertTrue((Boolean) versionsDetail.content().get("generated"));
    assertTrue((Boolean) versionsDetail.provenance().get("dynamic"));
  }

  @Test
  void swiftArchiveDetailExposesReleaseIdentityChecksumSigningAndRepositoryUrls() {
    RepositoryRecord repository = repository(
        1L, "swift-hosted", RepositoryFormat.SWIFT, RepositoryType.HOSTED);
    String path = "Acme/Library/1.2.3.zip";
    AssetRecord archive = new AssetRecord(
        10L,
        repository.id(),
        20L,
        100L,
        RepositoryFormat.SWIFT,
        path,
        PersistenceHashes.pathHash(path),
        "1.2.3.zip",
        "swift-source-archive",
        "application/zip",
        1024L,
        null,
        Instant.parse("2026-07-16T00:00:00Z"),
        Map.of("swiftKind", "source-archive"));
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(repository.id(), path), archive),
        Map.of(100L, blob(100L, 1024L)));
    SwiftRegistryDao swift = mock(SwiftRegistryDao.class);
    SwiftRegistryDao.Release release = new SwiftRegistryDao.Release(
        50L,
        repository.id(),
        20L,
        "acme",
        "Acme",
        "library",
        "Library",
        "1.2.3",
        Instant.parse("2026-07-16T00:00:00Z"),
        "{}",
        "a".repeat(64),
        archive.id(),
        "cms-1.0.0",
        11L,
        null,
        "HOSTED",
        7L,
        SwiftRegistryDao.RELEASE_READY,
        Instant.parse("2026-07-16T00:00:00Z"),
        Instant.parse("2026-07-16T00:00:00Z"));
    when(swift.findRelease(repository.id(), "acme", "library", "1.2.3"))
        .thenReturn(Optional.of(release));
    when(swift.listManifests(release.id())).thenReturn(List.of(
        new SwiftRegistryDao.Manifest(release.id(), "Package.swift", "", 12L, "b".repeat(64)),
        new SwiftRegistryDao.Manifest(
            release.id(), "Package@swift-5.9.swift", "5.9", 13L, "c".repeat(64))));
    when(swift.listRepositoryUrls(release.id())).thenReturn(List.of(
        new SwiftRegistryDao.RepositoryUrl(
            1L, release.id(), repository.id(), "acme", "library",
            "https://github.com/acme/library", "https://github.com/Acme/Library")));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(),
        assets,
        null,
        null,
        swift,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])),
        new ObjectMapper());

    BrowseAssetDetailService.BrowseAssetDetail detail = service.detail(repository, path, null);

    assertEquals("Acme", detail.swift().get("scope"));
    assertEquals("Library", detail.swift().get("name"));
    assertEquals("1.2.3", detail.swift().get("version"));
    assertEquals("source-archive", detail.swift().get("asset_kind"));
    assertEquals("a".repeat(64), detail.swift().get("archive_sha256"));
    assertEquals("HOSTED", detail.swift().get("source_kind"));
    assertEquals("signed", detail.swift().get("signature_status"));
    assertEquals("cms-1.0.0", detail.swift().get("signature_format"));
    assertEquals(List.of("5.9"), detail.swift().get("swift_tools_versions"));
    assertEquals(
        List.of("https://github.com/Acme/Library"), detail.swift().get("repository_urls"));
  }

  @Test
  void swiftReleaseMetadataDetailUsesResolvedGroupMemberWithoutStoredAsset() {
    RepositoryRecord group = repository(
        1L, "swift-group", RepositoryFormat.SWIFT, RepositoryType.GROUP);
    RepositoryRecord stale = repository(
        2L, "swift-hosted", RepositoryFormat.SWIFT, RepositoryType.HOSTED);
    RepositoryRecord source = repository(
        3L, "swift-proxy", RepositoryFormat.SWIFT, RepositoryType.PROXY);
    String path = "Alamofire/Alamofire/5.12.0";
    Instant updatedAt = Instant.parse("2026-07-17T05:27:58Z");
    SwiftRegistryDao.Release release = new SwiftRegistryDao.Release(
        50L,
        source.id(),
        20L,
        "alamofire",
        "Alamofire",
        "alamofire",
        "Alamofire",
        "5.12.0",
        updatedAt,
        "{}",
        "a".repeat(64),
        10L,
        null,
        null,
        null,
        "GITHUB_PROXY",
        7L,
        SwiftRegistryDao.RELEASE_READY,
        updatedAt,
        updatedAt);
    RepositoryDao repositories = mock(RepositoryDao.class);
    when(repositories.listMembers(group.id())).thenReturn(List.of(stale, source));
    SwiftRegistryDao swift = mock(SwiftRegistryDao.class);
    when(swift.findRelease(stale.id(), "alamofire", "alamofire", "5.12.0"))
        .thenReturn(Optional.empty());
    when(swift.findRelease(source.id(), "alamofire", "alamofire", "5.12.0"))
        .thenReturn(Optional.of(release));
    when(swift.listManifests(release.id())).thenReturn(List.of(
        new SwiftRegistryDao.Manifest(release.id(), "Package.swift", "", 12L, "b".repeat(64)),
        new SwiftRegistryDao.Manifest(
            release.id(), "Package@swift-6.0.swift", "6.0", 13L, "c".repeat(64)),
        new SwiftRegistryDao.Manifest(
            release.id(), "Package@swift-6.1.swift", "6.1", 14L, "d".repeat(64))));
    when(swift.listRepositoryUrls(release.id())).thenReturn(List.of(
        new SwiftRegistryDao.RepositoryUrl(
            1L,
            release.id(),
            source.id(),
            "alamofire",
            "alamofire",
            "https://github.com/alamofire/alamofire",
            "https://github.com/alamofire/alamofire")));
    StubAssetDao assets = new StubAssetDao(Map.of(), Map.of());
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        repositories,
        assets,
        null,
        null,
        swift,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])),
        new ObjectMapper());

    BrowseAssetDetailService.BrowseAssetDetail detail = service.detail(group, path, null);

    assertEquals(group.name(), detail.repository());
    assertEquals(source.name(), detail.sourceRepository());
    assertEquals(path, detail.path());
    assertEquals("5.12.0", detail.name());
    assertEquals("text/plain", detail.contentType());
    assertEquals(updatedAt, detail.lastUpdatedAt());
    assertEquals("/repository/swift-group/" + path, detail.downloadUrl());
    assertEquals("release-metadata", detail.swift().get("asset_kind"));
    assertEquals("GITHUB_PROXY", detail.swift().get("source_kind"));
    assertEquals(source.name(), detail.swift().get("source_repository"));
    assertEquals(List.of("6.0", "6.1"), detail.swift().get("swift_tools_versions"));
    assertEquals(
        List.of("https://github.com/alamofire/alamofire"),
        detail.swift().get("repository_urls"));
    assertTrue((Boolean) detail.content().get("generated"));
    assertTrue((Boolean) detail.provenance().get("dynamic"));
    assertEquals(List.of(), assets.pathLookups);
  }

  @Test
  void swiftReleaseMetadataDetailPreservesSemverEndingInZip() {
    RepositoryRecord repository = repository(
        1L, "swift-hosted", RepositoryFormat.SWIFT, RepositoryType.HOSTED);
    String version = "1.2.3+linux.zip";
    String path = "Acme/Library/" + version;
    SwiftRegistryDao swift = mock(SwiftRegistryDao.class);
    Instant updatedAt = Instant.parse("2026-07-16T00:00:00Z");
    SwiftRegistryDao.Release release = new SwiftRegistryDao.Release(
        50L,
        repository.id(),
        20L,
        "acme",
        "Acme",
        "library",
        "Library",
        version,
        updatedAt,
        "{}",
        "a".repeat(64),
        10L,
        null,
        null,
        null,
        "HOSTED",
        7L,
        SwiftRegistryDao.RELEASE_READY,
        updatedAt,
        updatedAt);
    when(swift.findRelease(repository.id(), "acme", "library", version))
        .thenReturn(Optional.of(release));
    StubAssetDao assets = new StubAssetDao(Map.of(), Map.of());
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(),
        assets,
        null,
        null,
        swift,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])),
        new ObjectMapper());

    BrowseAssetDetailService.BrowseAssetDetail detail = service.detail(repository, path, null);

    assertEquals(version, detail.swift().get("version"));
    assertEquals("release-metadata", detail.swift().get("asset_kind"));
    assertEquals(List.of(), assets.pathLookups);
  }

  @Test
  void swiftReleaseMetadataDetailStopsAtGroupTombstone() {
    RepositoryRecord group = repository(
        1L, "swift-group", RepositoryFormat.SWIFT, RepositoryType.GROUP);
    RepositoryRecord deleted = repository(
        2L, "swift-deleted", RepositoryFormat.SWIFT, RepositoryType.HOSTED);
    RepositoryRecord later = repository(
        3L, "swift-later", RepositoryFormat.SWIFT, RepositoryType.HOSTED);
    String path = "Alamofire/Alamofire/5.12.0";
    RepositoryDao repositories = mock(RepositoryDao.class);
    when(repositories.listMembers(group.id())).thenReturn(List.of(deleted, later));
    SwiftRegistryDao swift = mock(SwiftRegistryDao.class);
    when(swift.findTombstone(deleted.id(), "alamofire", "alamofire", "5.12.0"))
        .thenReturn(Optional.of(new SwiftRegistryDao.Tombstone(
            deleted.id(),
            "alamofire",
            "alamofire",
            "5.12.0",
            "deleted",
            8L,
            Instant.parse("2026-07-17T05:27:58Z"))));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        repositories,
        new StubAssetDao(Map.of(), Map.of()),
        null,
        null,
        swift,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])),
        new ObjectMapper());

    ResponseStatusException error = assertThrows(
        ResponseStatusException.class, () -> service.detail(group, path, null));

    assertEquals(HttpStatus.NOT_FOUND, error.getStatusCode());
    verify(swift, never()).findRelease(later.id(), "alamofire", "alamofire", "5.12.0");
  }

  @Test
  void swiftManifestDetailPreservesSemverEndingInZip() {
    RepositoryRecord repository = repository(
        1L, "swift-hosted", RepositoryFormat.SWIFT, RepositoryType.HOSTED);
    String version = "1.2.3+linux.zip";
    String path = "Acme/Library/" + version + "/Package.swift";
    AssetRecord manifest = new AssetRecord(
        10L,
        repository.id(),
        20L,
        100L,
        RepositoryFormat.SWIFT,
        path,
        PersistenceHashes.pathHash(path),
        "Package.swift",
        "swift-manifest",
        "text/x-swift",
        128L,
        null,
        Instant.parse("2026-07-16T00:00:00Z"),
        Map.of("swiftKind", "manifest"));
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(repository.id(), path), manifest),
        Map.of(100L, blob(100L, 128L)));
    SwiftRegistryDao swift = mock(SwiftRegistryDao.class);
    when(swift.findRelease(repository.id(), "acme", "library", version))
        .thenReturn(Optional.empty());
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(),
        assets,
        null,
        null,
        swift,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])),
        new ObjectMapper());

    BrowseAssetDetailService.BrowseAssetDetail detail = service.detail(repository, path, null);

    assertEquals(version, detail.swift().get("version"));
    verify(swift).findRelease(repository.id(), "acme", "library", version);
  }

  @Test
  void swiftManifestDetailStopsAtGroupTombstone() {
    RepositoryRecord group = repository(
        1L, "swift-group", RepositoryFormat.SWIFT, RepositoryType.GROUP);
    RepositoryRecord deleted = repository(
        2L, "swift-deleted", RepositoryFormat.SWIFT, RepositoryType.HOSTED);
    RepositoryRecord later = repository(
        3L, "swift-later", RepositoryFormat.SWIFT, RepositoryType.HOSTED);
    String path = "Alamofire/Alamofire/5.12.0/swift_manifests/Package.swift";
    RepositoryDao repositories = mock(RepositoryDao.class);
    when(repositories.listMembers(group.id())).thenReturn(List.of(deleted, later));
    SwiftRegistryDao swift = mock(SwiftRegistryDao.class);
    when(swift.findTombstone(deleted.id(), "alamofire", "alamofire", "5.12.0"))
        .thenReturn(Optional.of(new SwiftRegistryDao.Tombstone(
            deleted.id(),
            "alamofire",
            "alamofire",
            "5.12.0",
            "deleted",
            8L,
            Instant.parse("2026-07-17T05:27:58Z"))));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        repositories,
        new StubAssetDao(Map.of(), Map.of()),
        null,
        null,
        swift,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])),
        new ObjectMapper());

    ResponseStatusException error = assertThrows(
        ResponseStatusException.class, () -> service.detail(group, path, null));

    assertEquals(HttpStatus.NOT_FOUND, error.getStatusCode());
    verify(swift, never()).findRelease(later.id(), "alamofire", "alamofire", "5.12.0");
  }

  @Test
  void swiftArchiveDetailStopsAtGroupTombstoneBeforePhysicalAssetFallback() {
    RepositoryRecord group = repository(
        1L, "swift-group", RepositoryFormat.SWIFT, RepositoryType.GROUP);
    RepositoryRecord deleted = repository(
        2L, "swift-deleted", RepositoryFormat.SWIFT, RepositoryType.HOSTED);
    RepositoryRecord later = repository(
        3L, "swift-later", RepositoryFormat.SWIFT, RepositoryType.HOSTED);
    String path = "Alamofire/Alamofire/5.12.0.zip";
    RepositoryDao repositories = mock(RepositoryDao.class);
    when(repositories.listMembers(group.id())).thenReturn(List.of(deleted, later));
    SwiftRegistryDao swift = mock(SwiftRegistryDao.class);
    when(swift.findTombstone(deleted.id(), "alamofire", "alamofire", "5.12.0"))
        .thenReturn(Optional.of(new SwiftRegistryDao.Tombstone(
            deleted.id(),
            "alamofire",
            "alamofire",
            "5.12.0",
            "deleted",
            8L,
            Instant.parse("2026-07-17T05:27:58Z"))));
    AssetRecord archive = new AssetRecord(
        10L,
        later.id(),
        null,
        100L,
        RepositoryFormat.SWIFT,
        path,
        PersistenceHashes.pathHash(path),
        "5.12.0.zip",
        "swift-source-archive",
        "application/zip",
        128L,
        null,
        Instant.parse("2026-07-17T00:00:00Z"),
        Map.of("swiftKind", "source-archive"));
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(later.id(), path), archive),
        Map.of(100L, blob(100L, 128L)));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        repositories,
        assets,
        null,
        null,
        swift,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])),
        new ObjectMapper());

    ResponseStatusException error = assertThrows(
        ResponseStatusException.class, () -> service.detail(group, path, null));

    assertEquals(HttpStatus.NOT_FOUND, error.getStatusCode());
    assertEquals(List.of(), assets.pathLookups);
  }

  @Test
  void pubArchiveDetailExposesStoredPubMetadata() {
    RepositoryRecord repository = repository(1L, "pub-hosted", RepositoryFormat.PUB, RepositoryType.HOSTED);
    String path = "packages/example_package/versions/1.0.0.tar.gz";
    Map<String, Object> pubAttributes = new LinkedHashMap<>();
    pubAttributes.put("packageName", "example_package");
    pubAttributes.put("version", "1.0.0");
    pubAttributes.put("archiveSha256", "a".repeat(64));
    pubAttributes.put("archiveSize", 512L);
    pubAttributes.put("publishedAt", "2026-07-08T00:00:00Z");
    pubAttributes.put("publishSource", "pub-client");
    pubAttributes.put("publishedBy", "alice");
    pubAttributes.put("publishApiKeyId", 42L);
    pubAttributes.put("uploadSessionId", "session-1");
    pubAttributes.put("sourceClient", "Dart pub 3.9.0");
    pubAttributes.put("pubspec", Map.of(
        "name", "example_package",
        "version", "1.0.0",
        "description", "Demo package",
        "environment", Map.of("sdk", "^3.0.0")));
    AssetRecord archive = new AssetRecord(
        10L,
        repository.id(),
        null,
        100L,
        RepositoryFormat.PUB,
        path,
        PersistenceHashes.pathHash(path),
        "1.0.0.tar.gz",
        "archive",
        "application/octet-stream",
        512L,
        null,
        Instant.parse("2026-07-08T00:00:00Z"),
        pubAttributes);
    AssetBlobRecord blob = blob(100L, 512L);
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(repository.id(), path), archive),
        Map.of(blob.id(), blob));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(),
        assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])),
        new ObjectMapper());

    BrowseAssetDetailService.BrowseAssetDetail detail = service.detail(repository, path, null);

    assertEquals("archive", detail.pub().get("asset_kind"));
    assertEquals("example_package", detail.pub().get("package_name"));
    assertEquals("1.0.0", detail.pub().get("version"));
    assertEquals("a".repeat(64), detail.pub().get("archive_sha256"));
    assertEquals(512L, detail.pub().get("archive_size_bytes"));
    assertEquals("pub-client", detail.pub().get("publish_source"));
    assertEquals("alice", detail.pub().get("published_by"));
    assertEquals(42L, detail.pub().get("publish_api_key_id"));
    assertEquals("session-1", detail.pub().get("upload_session_id"));
    assertEquals("Dart pub 3.9.0", detail.pub().get("source_client"));
    assertEquals("Demo package", detail.pub().get("description"));
    assertEquals(Map.of("sdk", "^3.0.0"), detail.pub().get("environment"));
    assertEquals("/repository/pub-hosted/" + path, detail.downloadUrl());
  }

  @Test
  void cargoDynamicConfigDetailDoesNotRequireStoredAssetBlob() {
    RepositoryRecord repository = repository(1L, "cargo-hosted", RepositoryFormat.CARGO, RepositoryType.HOSTED);
    StubAssetDao assets = new StubAssetDao(Map.of(), Map.of());
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(),
        assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])),
        new ObjectMapper());

    BrowseAssetDetailService.BrowseAssetDetail detail = service.detail(repository, "config.json", null);

    assertEquals("cargo-hosted", detail.repository());
    assertEquals("config.json", detail.path());
    assertEquals("config.json", detail.name());
    assertEquals("application/json", detail.contentType());
    assertEquals("/repository/cargo-hosted/config.json", detail.downloadUrl());
    assertEquals("kkrepo", detail.uploader());
    assertTrue((Boolean) detail.content().get("generated"));
    assertTrue((Boolean) detail.provenance().get("dynamic"));
    assertEquals(List.of(), assets.pathLookups);
  }

  @Test
  void dockerAssetDetailExposesDockerMetadata() {
    RepositoryRecord repository = repository(1L, "docker-hosted", RepositoryFormat.DOCKER, RepositoryType.HOSTED);
    String digest = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    String path = "docker/manifests/library/alpine/sha256/" + digest.substring("sha256:".length());
    AssetRecord manifest = new AssetRecord(
        10L,
        repository.id(),
        null,
        100L,
        RepositoryFormat.DOCKER,
        path,
        PersistenceHashes.pathHash(path),
        "library/alpine@" + digest,
        "MANIFEST",
        "application/vnd.oci.image.manifest.v1+json",
        1024L,
        null,
        Instant.parse("2026-05-27T00:00:00Z"),
        Map.of("docker", Map.of(
            "imageName", "library/alpine",
            "reference", "latest",
            "digest", digest,
            "mediaType", "application/vnd.oci.image.manifest.v1+json")));
    AssetBlobRecord blob = blob(100L, 1024L);
    String configDigest = "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    String layerOne = "sha256:cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc";
    String layerTwo = "sha256:dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd";
    String referrerDigest = "sha256:eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee";
    AssetRecord cachedLayer = dockerBlobAsset(20L, repository.id(), 200L, layerOne);
    AssetBlobRecord layerBlob = dockerBlob(200L, layerOne, 4096L);
    StubAssetDao assets = new StubAssetDao(
        Map.of(
            key(repository.id(), path), manifest,
            key(repository.id(), cachedLayer.path()), cachedLayer),
        Map.of(
            blob.id(), blob,
            layerBlob.id(), layerBlob));
    DockerManifestRecord manifestRecord = dockerManifest(50L, repository.id(), manifest.id(), "library/alpine", digest,
        "application/vnd.oci.image.manifest.v1+json", 1024L);
    DockerManifestRecord referrerRecord = dockerManifest(51L, repository.id(), 11L, "library/alpine", referrerDigest,
        "application/vnd.oci.image.manifest.v1+json", 321L);
    StubDockerRegistryDao docker = new StubDockerRegistryDao(
        List.of(manifestRecord, referrerRecord),
        Map.of(manifestRecord.id(), List.of(
            reference(manifestRecord, "CONFIG", configDigest, 512L, Map.of()),
            reference(manifestRecord, "LAYER", layerOne, 4096L, Map.of()),
            reference(manifestRecord, "LAYER", layerTwo, 8192L, Map.of()))),
        Map.of(manifestRecord.id(), List.of(tag(manifestRecord, "latest"))),
        Map.of(digest, List.of(referrerRecord)));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(),
        assets,
        docker,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])),
        new ObjectMapper());

    BrowseAssetDetailService.BrowseAssetDetail detail = service.detail(repository, path, null);

    assertEquals("MANIFEST", detail.docker().get("asset_kind"));
    assertEquals("library/alpine", detail.docker().get("image_name"));
    assertEquals("latest", detail.docker().get("reference"));
    assertEquals(digest, detail.docker().get("digest"));
    assertEquals("application/vnd.oci.image.manifest.v1+json", detail.docker().get("media_type"));
    assertEquals(1024L, detail.docker().get("manifest_size_bytes"));
    assertEquals(2, detail.docker().get("layer_count"));
    assertEquals(12288L, detail.docker().get("layer_size_bytes"));
    assertEquals(1, detail.docker().get("cached_layer_count"));
    assertEquals(4096L, detail.docker().get("cached_layer_size_bytes"));
    assertEquals(12800L, detail.docker().get("referenced_size_bytes"));
    assertEquals(List.of("latest"), detail.docker().get("tags"));
    assertEquals(1, detail.docker().get("referrer_count"));
    assertEquals(1, ((List<?>) detail.docker().get("config_descriptors")).size());
    assertEquals(2, ((List<?>) detail.docker().get("layer_descriptors")).size());
    assertEquals(1, ((List<?>) detail.docker().get("referrers")).size());
  }

  @Test
  @SuppressWarnings("unchecked")
  void dockerIndexDetailSeparatesAttestationsFromRunnablePlatforms() {
    RepositoryRecord repository = repository(1L, "docker-proxy", RepositoryFormat.DOCKER, RepositoryType.PROXY);
    String indexDigest = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    String childDigest = "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    String armDigest = "sha256:cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc";
    String layerDigest = "sha256:dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd";
    String unknownDigest = "sha256:" + "e".repeat(64);
    String attestationDigest = "sha256:" + "f".repeat(64);
    String unmatchedAttestationDigest = "sha256:" + "1".repeat(64);
    String missingSubjectDigest = "sha256:" + "2".repeat(64);
    Map<String, Object> unknownPlatform = Map.of("os", "unknown", "architecture", "unknown");
    String path = "docker/manifests/library/redis/sha256/" + indexDigest.substring("sha256:".length());
    AssetRecord indexAsset = dockerManifestAsset(
        10L,
        repository.id(),
        100L,
        "library/redis",
        indexDigest,
        "application/vnd.oci.image.index.v1+json",
        2048L);
    AssetRecord childAsset = dockerManifestAsset(
        11L,
        repository.id(),
        101L,
        "library/redis",
        childDigest,
        "application/vnd.oci.image.manifest.v1+json",
        700L);
    AssetRecord attestationAsset = dockerManifestAsset(
        12L, repository.id(), 102L, "library/redis", attestationDigest,
        "application/vnd.oci.image.manifest.v1+json", 512L);
    AssetRecord layerAsset = dockerBlobAsset(20L, repository.id(), 200L, layerDigest);
    AssetBlobRecord indexBlob = dockerManifestBlob(100L, indexDigest, 2048L, "application/vnd.oci.image.index.v1+json");
    AssetBlobRecord childBlob = dockerManifestBlob(101L, childDigest, 700L, "application/vnd.oci.image.manifest.v1+json");
    AssetBlobRecord attestationBlob = dockerManifestBlob(
        102L, attestationDigest, 512L, "application/vnd.oci.image.manifest.v1+json");
    AssetBlobRecord layerBlob = dockerBlob(200L, layerDigest, 8192L);
    StubAssetDao assets = new StubAssetDao(
        Map.of(
            key(repository.id(), indexAsset.path()), indexAsset,
            key(repository.id(), childAsset.path()), childAsset,
            key(repository.id(), attestationAsset.path()), attestationAsset,
            key(repository.id(), layerAsset.path()), layerAsset),
        Map.of(
            indexBlob.id(), indexBlob,
            childBlob.id(), childBlob,
            attestationBlob.id(), attestationBlob,
            layerBlob.id(), layerBlob));
    DockerManifestRecord indexRecord = dockerManifest(
        50L, repository.id(), indexAsset.id(), "library/redis", indexDigest,
        "application/vnd.oci.image.index.v1+json", 2048L);
    DockerManifestRecord childRecord = dockerManifest(
        51L, repository.id(), childAsset.id(), "library/redis", childDigest,
        "application/vnd.oci.image.manifest.v1+json", 700L);
    DockerManifestRecord attestationRecord = dockerManifest(
        52L, repository.id(), attestationAsset.id(), "library/redis", attestationDigest,
        "application/vnd.oci.image.manifest.v1+json", 512L);
    StubDockerRegistryDao docker = new StubDockerRegistryDao(
        List.of(indexRecord, childRecord, attestationRecord),
        Map.of(
            indexRecord.id(), List.of(
                reference(indexRecord, "MANIFEST", attestationDigest, 512L, unknownPlatform, Map.of(
                    "vnd.docker.reference.type", "attestation-manifest",
                    "vnd.docker.reference.digest", childDigest)),
                reference(indexRecord, "MANIFEST", childDigest, 700L, Map.of(
                    "os", "linux", "architecture", "amd64")),
                reference(indexRecord, "MANIFEST", armDigest, 701L, Map.of(
                    "os", "linux", "architecture", "arm64", "variant", "v8")),
                reference(indexRecord, "MANIFEST", unknownDigest, 512L, unknownPlatform),
                reference(indexRecord, "MANIFEST", unmatchedAttestationDigest, 512L, unknownPlatform, Map.of(
                    "vnd.docker.reference.type", "attestation-manifest",
                    "vnd.docker.reference.digest", missingSubjectDigest))),
            childRecord.id(), List.of(
                reference(childRecord, "CONFIG",
                    "sha256:ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff",
                    256L,
                    Map.of()),
                reference(childRecord, "LAYER", layerDigest, 8192L, Map.of())),
            attestationRecord.id(), List.of(reference(attestationRecord, "LAYER", layerDigest, 8192L, Map.of()))));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(),
        assets,
        docker,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])),
        new ObjectMapper());

    BrowseAssetDetailService.BrowseAssetDetail detail = service.detail(repository, path, null);

    assertEquals("library/redis", detail.docker().get("image_name"));
    assertEquals(indexDigest, detail.docker().get("digest"));
    assertEquals(2048L, detail.docker().get("manifest_size_bytes"));
    assertEquals(5, detail.docker().get("manifest_descriptor_count"));
    assertEquals(2, detail.docker().get("platform_count"));
    assertEquals("linux/amd64, linux/arm64/v8", detail.docker().get("platform_summary"));
    assertEquals(1, detail.docker().get("cached_platform_count"));
    assertEquals(8192L, detail.docker().get("cached_image_size_bytes"));
    assertEquals("linux/amd64", detail.docker().get("cached_image_platform"));
    List<Map<String, Object>> platforms = (List<Map<String, Object>>) detail.docker().get("platforms");
    assertEquals(2, platforms.size());
    assertEquals("linux/amd64", platforms.get(0).get("platform"));
    assertEquals(8192L, platforms.get(0).get("cached_image_size_bytes"));
    assertEquals("linux/arm64/v8", platforms.get(1).get("platform"));
    List<Map<String, Object>> manifestDescriptors =
        (List<Map<String, Object>>) detail.docker().get("manifest_descriptors");
    assertEquals(5, manifestDescriptors.size());
    assertEquals(unknownDigest, manifestDescriptors.get(3).get("digest"));
    assertEquals("unknown/unknown", manifestDescriptors.get(3).get("platform"));
    List<Map<String, Object>> attestations = (List<Map<String, Object>>) detail.docker().get("attestations");
    assertEquals(2, attestations.size());
    assertEquals(attestationDigest, attestations.getFirst().get("digest"));
    assertEquals(childDigest, attestations.getFirst().get("subject_digest"));
    assertEquals("linux/amd64", attestations.getFirst().get("subject_platform"));
    assertEquals(missingSubjectDigest, attestations.get(1).get("subject_digest"));
    assertEquals(null, attestations.get(1).get("subject_platform"));
  }

  @Test
  void condaDetailMapsProjectedPathAndExposesRegistryIdentity() {
    RepositoryRecord repository = repository(
        60L, "conda-hosted", RepositoryFormat.CONDA, RepositoryType.HOSTED);
    String publicPath = "main/linux-64/demo/1.2.3/demo-1.2.3-py312_0.conda";
    String storagePath = "main/linux-64/demo-1.2.3-py312_0.conda";
    AssetRecord archive = new AssetRecord(
        61L, repository.id(), 62L, 63L, RepositoryFormat.CONDA,
        storagePath, PersistenceHashes.pathHash(storagePath),
        "demo-1.2.3-py312_0.conda", "package", "application/vnd.conda.package.v2",
        512L, null, Instant.EPOCH, Map.of());
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(repository.id(), storagePath), archive), Map.of(63L, blob(63L, 512L)));
    CondaRegistryDao conda = mock(CondaRegistryDao.class);
    CondaRegistryDao.PackageRecord record = new CondaRegistryDao.PackageRecord(
        64L, repository.id(), "main", "linux-64", archive.name(),
        "demo", "1.2.3", "py312_0", 0L, "conda",
        Map.of(
            "depends", List.of("python >=3.12"),
            "constrains", List.of("openssl >=3"),
            "license", "BSD-3-Clause",
            "noarch", false),
        "fingerprint", "a".repeat(32), "b".repeat(64), 512L,
        archive.id(), archive.componentId(), CondaRegistryDao.SOURCE_HOSTED, 7L,
        Instant.EPOCH, Instant.EPOCH);
    when(conda.findPackage(repository.id(), "main", "linux-64", archive.name()))
        .thenReturn(Optional.of(record));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        new StubRepositoryDao(), assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])), new ObjectMapper());
    service.setCondaRegistryDao(conda);

    BrowseAssetDetailService.BrowseAssetDetail detail =
        service.detail(repository, publicPath, null);

    assertEquals(publicPath, detail.path());
    assertEquals(storagePath, assets.pathLookups.getFirst().split("\\|", 2)[1]);
    assertEquals("main", detail.conda().get("channel"));
    assertEquals("linux-64", detail.conda().get("subdir"));
    assertEquals("demo", detail.conda().get("name"));
    assertEquals("1.2.3", detail.conda().get("version"));
    assertEquals("py312_0", detail.conda().get("build"));
    assertEquals(0L, detail.conda().get("build_number"));
    assertEquals("conda", detail.conda().get("archive_format"));
    assertEquals(CondaRegistryDao.SOURCE_HOSTED, detail.conda().get("source_kind"));
    assertEquals(repository.name(), detail.conda().get("source_repository"));
    assertEquals(List.of("python >=3.12"), detail.conda().get("depends"));
    assertEquals("BSD-3-Clause", detail.conda().get("license"));
  }

  @Test
  void condaDetailFailsClosedForMissingOrConflictingRegistryIdentity() {
    RepositoryRecord repository = repository(
        65L, "conda-hosted", RepositoryFormat.CONDA, RepositoryType.HOSTED);
    String publicPath = "main/noarch/demo/1.0/demo-1.0-0.tar.bz2";
    String storagePath = "main/noarch/demo-1.0-0.tar.bz2";
    AssetRecord archive = new AssetRecord(
        66L, repository.id(), null, 67L, RepositoryFormat.CONDA,
        storagePath, PersistenceHashes.pathHash(storagePath), archiveName(storagePath),
        "package", "application/x-tar", 10L, null, Instant.EPOCH, Map.of());
    StubAssetDao assets = new StubAssetDao(
        Map.of(
            key(repository.id(), storagePath), archive,
            key(repository.id(), "main/noarch/not-a-package"), new AssetRecord(
                68L, repository.id(), null, 67L, RepositoryFormat.CONDA,
                "main/noarch/not-a-package", PersistenceHashes.pathHash("main/noarch/not-a-package"),
                "not-a-package", "package", "application/octet-stream", 10L, null,
                Instant.EPOCH, Map.of())),
        Map.of(67L, blob(67L, 10L)));

    BrowseAssetDetailService unavailable = new BrowseAssetDetailService(
        new StubRepositoryDao(), assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])), new ObjectMapper());
    assertTrue(unavailable.detail(repository, publicPath, null).conda().isEmpty());

    CondaRegistryDao conda = mock(CondaRegistryDao.class);
    BrowseAssetDetailService missing = new BrowseAssetDetailService(
        new StubRepositoryDao(), assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])), new ObjectMapper());
    missing.setCondaRegistryDao(conda);
    ResponseStatusException noRecord = assertThrows(
        ResponseStatusException.class, () -> missing.detail(repository, publicPath, null));
    assertEquals(HttpStatus.NOT_FOUND, noRecord.getStatusCode());
    ResponseStatusException noCoordinate = assertThrows(
        ResponseStatusException.class,
        () -> missing.detail(repository, "main/noarch/not-a-package", null));
    assertEquals(HttpStatus.NOT_FOUND, noCoordinate.getStatusCode());

    when(conda.findPackage(repository.id(), "main", "noarch", archive.name()))
        .thenReturn(Optional.of(new CondaRegistryDao.PackageRecord(
            69L, repository.id(), "main", "noarch", archive.name(), "demo", "1.0", "0",
            0L, "tar.bz2", Map.of(), "fingerprint", null, "b".repeat(64), 10L,
            999L, null, CondaRegistryDao.SOURCE_HOSTED, 1L, Instant.EPOCH, Instant.EPOCH)));
    ResponseStatusException conflict = assertThrows(
        ResponseStatusException.class, () -> missing.detail(repository, publicPath, null));
    assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
  }

  @Test
  void condaGroupDetailTraversesNestedSources() {
    RepositoryRecord group = repository(
        70L, "conda-group", RepositoryFormat.CONDA, RepositoryType.GROUP);
    RepositoryRecord nested = repository(
        71L, "conda-nested", RepositoryFormat.CONDA, RepositoryType.GROUP);
    RepositoryRecord hosted = repository(
        72L, "conda-hosted", RepositoryFormat.CONDA, RepositoryType.HOSTED);
    String publicPath = "main/noarch/demo/1.0/demo-1.0-0.conda";
    String storagePath = "main/noarch/demo-1.0-0.conda";
    AssetRecord archive = new AssetRecord(
        73L, hosted.id(), null, 74L, RepositoryFormat.CONDA, storagePath,
        PersistenceHashes.pathHash(storagePath), archiveName(storagePath), "package",
        "application/vnd.conda.package.v2", 10L, null, Instant.EPOCH, Map.of());
    StubAssetDao assets = new StubAssetDao(
        Map.of(key(hosted.id(), storagePath), archive), Map.of(74L, blob(74L, 10L)));
    RepositoryDao repositories = mock(RepositoryDao.class);
    when(repositories.listMembers(group.id())).thenReturn(List.of(nested));
    when(repositories.listMembers(nested.id())).thenReturn(List.of(hosted, group));
    CondaRegistryDao conda = mock(CondaRegistryDao.class);
    when(conda.findPackage(hosted.id(), "main", "noarch", archive.name()))
        .thenReturn(Optional.of(new CondaRegistryDao.PackageRecord(
            75L, hosted.id(), "main", "noarch", archive.name(), "demo", "1.0", "0", 0L,
            "conda", Map.of(), "fingerprint", null, "b".repeat(64), 10L,
            archive.id(), null, CondaRegistryDao.SOURCE_HOSTED, 1L,
            Instant.EPOCH, Instant.EPOCH)));
    BrowseAssetDetailService service = new BrowseAssetDetailService(
        repositories, assets,
        new StubBlobStorageRegistry(new StubBlobStorage(new byte[0])), new ObjectMapper());
    service.setCondaRegistryDao(conda);

    BrowseAssetDetailService.BrowseAssetDetail detail =
        service.detail(group, publicPath, hosted.name());

    assertEquals(group.name(), detail.repository());
    assertEquals(hosted.name(), detail.sourceRepository());
  }

  private static AnsibleGalaxyRegistryDao.CollectionVersion ansibleVersion(long repositoryId) {
    Instant now = Instant.parse("2026-07-21T00:00:00Z");
    return new AnsibleGalaxyRegistryDao.CollectionVersion(
        30L, repositoryId, 20L, 10L,
        "acme", "acme", "tools", "tools", "1.2.3", "1.2.3",
        "acme-tools-1.2.3.tar.gz", "a".repeat(64), 512L,
        Map.of(
            "authors", List.of("kkRepo"),
            "tags", List.of("automation"),
            "license", "Apache-2.0",
            "description", "fixture"),
        Map.of("acme.base", ">=1.0.0"), ">=2.15", "HOSTED", 1L,
        AnsibleGalaxyRegistryDao.VERSION_READY, now, now, now);
  }

  private static AptRegistryDao.PackageRecord aptPackage(
      long repositoryId, Long assetId, Long componentId, String path) {
    return new AptRegistryDao.PackageRecord(
        1L, repositoryId, "stable", "main", "amd64", "demo", "1.2.3", "demo",
        archiveName(path), path,
        Map.of(
            "Package", "demo",
            "Version", "1.2.3",
            "Architecture", "amd64",
            "Section", "utils",
            "Priority", "optional",
            "Maintainer", "admin@example.invalid",
            "Description", "demo package",
            "Depends", "libc6"),
        "a".repeat(32), "b".repeat(40), "c".repeat(64), 512L,
        assetId, componentId, AptRegistryDao.SOURCE_HOSTED, 7L,
        Instant.EPOCH, Instant.EPOCH, Instant.EPOCH);
  }

  private static AlpineRegistryDao.PackageRecord alpinePackage(
      long repositoryId, Long assetId, Long componentId, String path) {
    return new AlpineRegistryDao.PackageRecord(
        1L, repositoryId, "v3.23/main/x86_64", "main", "x86_64", "demo", "1-r0",
        "noarch", archiveName(path), path,
        Map.of(
            "T", "demo package",
            "U", "https://example.invalid/demo",
            "L", "MIT",
            "o", "demo",
            "m", "admin@example.invalid",
            "D", "musl",
            "p", "cmd:demo",
            "i", "busybox"),
        "identity", "a".repeat(64), "b".repeat(64), 512L,
        assetId, componentId, AlpineRegistryDao.SOURCE_HOSTED, 7L,
        Instant.EPOCH, Instant.EPOCH, Instant.EPOCH);
  }

  private static RRegistryDao.PackageRecord rPackage(
      long repositoryId, Long assetId, Long componentId, String path) {
    String namespace = path.substring(0, path.lastIndexOf('/'));
    String packageType = "src/contrib".equals(namespace) ? "source" : "binary";
    return new RRegistryDao.PackageRecord(
        1L, repositoryId, namespace, packageType, packageType, "demo", "1.2.3",
        "r1|0000000001.0000000002.0000000003".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
        packageType, archiveName(path), path,
        Map.of(
            "Package", "demo",
            "Version", "1.2.3",
            "License", "MIT",
            "Depends", "R (>= 4.3)",
            "Imports", "methods",
            "LinkingTo", "Rcpp",
            "Suggests", "testthat",
            "Enhances", "parallel",
            "NeedsCompilation", "yes"),
        "a".repeat(32), "b".repeat(64), "b".repeat(64), 512L,
        assetId, componentId, RRegistryDao.SOURCE_HOSTED, 7L,
        Instant.EPOCH, Instant.EPOCH, Instant.EPOCH);
  }

  private static String archiveName(String path) {
    return path.substring(path.lastIndexOf('/') + 1);
  }

  private static RepositoryRecord repository(
      long id,
      String name,
      RepositoryFormat format,
      RepositoryType type) {
    return new RepositoryRecord(
        id,
        name,
        format,
        type,
        format.name().toLowerCase(Locale.ROOT) + "-" + type.name().toLowerCase(Locale.ROOT),
        true,
        1L,
        null,
        null,
        null,
        null,
        null,
        true,
        Map.of());
  }

  private static AssetRecord asset(long id, long repositoryId, long blobId, String path) {
    return asset(id, repositoryId, blobId, path, RepositoryFormat.NPM);
  }

  private static AssetRecord asset(
      long id,
      long repositoryId,
      long blobId,
      String path,
      RepositoryFormat format) {
    return new AssetRecord(
        id,
        repositoryId,
        null,
        blobId,
        format,
        path,
        PersistenceHashes.pathHash(path),
        path.substring(path.lastIndexOf('/') + 1),
        "tarball",
        "application/x-tgz",
        1024L,
        null,
        Instant.parse("2026-05-27T00:00:00Z"),
        Map.of("version", "1.0.0"));
  }

  private static AssetRecord dockerManifestAsset(
      long id,
      long repositoryId,
      long blobId,
      String imageName,
      String digest,
      String mediaType,
      long size) {
    String path = "docker/manifests/" + imageName + "/sha256/" + digest.substring("sha256:".length());
    return new AssetRecord(
        id,
        repositoryId,
        null,
        blobId,
        RepositoryFormat.DOCKER,
        path,
        PersistenceHashes.pathHash(path),
        imageName + "@" + digest,
        "MANIFEST",
        mediaType,
        size,
        null,
        Instant.parse("2026-05-27T00:00:00Z"),
        Map.of("docker", Map.of(
            "imageName", imageName,
            "digest", digest,
            "mediaType", mediaType)));
  }

  private static AssetRecord dockerBlobAsset(long id, long repositoryId, long blobId, String digest) {
    String path = "docker/blobs/sha256/" + digest.substring("sha256:".length(), "sha256:".length() + 2)
        + "/" + digest.substring("sha256:".length());
    return new AssetRecord(
        id,
        repositoryId,
        null,
        blobId,
        RepositoryFormat.DOCKER,
        path,
        PersistenceHashes.pathHash(path),
        digest,
        "BLOB",
        "application/octet-stream",
        1024L,
        null,
        Instant.parse("2026-05-27T00:00:00Z"),
        Map.of("docker", Map.of("digest", digest, "kind", "blob")));
  }

  private static AssetBlobRecord blob(long id, long size) {
    return new AssetBlobRecord(
        id,
        1L,
        "s3://bucket/npm/demo/-/demo-1.0.0.tgz",
        PersistenceHashes.pathHash("s3://bucket/npm/demo/-/demo-1.0.0.tgz"),
        "npm/demo/-/demo-1.0.0.tgz",
        PersistenceHashes.pathHash("npm/demo/-/demo-1.0.0.tgz"),
        "sha1",
        "sha256",
        "md5",
        size,
        "application/x-tgz",
        "alice",
        "127.0.0.1",
        Instant.parse("2026-05-27T00:00:00Z"),
        Instant.parse("2026-05-27T00:00:00Z"),
        Map.of());
  }

  private static AssetBlobRecord dockerManifestBlob(long id, String digest, long size, String contentType) {
    return new AssetBlobRecord(
        id,
        1L,
        "s3://bucket/docker/manifests/" + digest,
        PersistenceHashes.pathHash("s3://bucket/docker/manifests/" + digest),
        "docker/manifests/" + digest,
        PersistenceHashes.pathHash("docker/manifests/" + digest),
        null,
        digest.substring("sha256:".length()),
        null,
        size,
        contentType,
        "proxy",
        "https://registry-1.docker.io",
        Instant.parse("2026-05-27T00:00:00Z"),
        Instant.parse("2026-05-27T00:00:00Z"),
        Map.of("dockerDigest", digest));
  }

  private static AssetBlobRecord dockerBlob(long id, String digest, long size) {
    return new AssetBlobRecord(
        id,
        1L,
        "s3://bucket/docker/blobs/" + digest,
        PersistenceHashes.pathHash("s3://bucket/docker/blobs/" + digest),
        "docker/blobs/" + digest,
        PersistenceHashes.pathHash("docker/blobs/" + digest),
        null,
        digest.substring("sha256:".length()),
        null,
        size,
        "application/octet-stream",
        "proxy",
        "https://registry-1.docker.io",
        Instant.parse("2026-05-27T00:00:00Z"),
        Instant.parse("2026-05-27T00:00:00Z"),
        Map.of("dockerDigest", digest));
  }

  private static DockerManifestRecord dockerManifest(
      long id,
      long repositoryId,
      long assetId,
      String imageName,
      String digest,
      String mediaType,
      long size) {
    return new DockerManifestRecord(
        id,
        repositoryId,
        imageName,
        PersistenceHashes.sha256(imageName),
        "sha256",
        digest,
        PersistenceHashes.sha256(digest),
        mediaType,
        null,
        null,
        null,
        assetId,
        size,
        "proxy",
        "https://registry-1.docker.io",
        null,
        Map.of("rawBytesDigest", digest),
        Instant.parse("2026-05-27T00:00:00Z"),
        Instant.parse("2026-05-27T00:00:00Z"));
  }

  private static DockerManifestReferenceRecord reference(
      DockerManifestRecord manifest,
      String kind,
      String digest,
      long size,
      Map<String, Object> platform) {
    return reference(manifest, kind, digest, size, platform, Map.of());
  }

  private static DockerManifestReferenceRecord reference(
      DockerManifestRecord manifest,
      String kind,
      String digest,
      long size,
      Map<String, Object> platform,
      Map<String, Object> annotations) {
    return new DockerManifestReferenceRecord(
        null,
        manifest.id(),
        manifest.repositoryId(),
        manifest.imageName(),
        digest,
        PersistenceHashes.sha256(digest),
        kind,
        "application/vnd.oci.image.manifest.v1+json",
        size,
        platform,
        annotations);
  }

  private static DockerTagRecord tag(DockerManifestRecord manifest, String tag) {
    return new DockerTagRecord(
        null,
        manifest.repositoryId(),
        manifest.imageName(),
        PersistenceHashes.sha256(manifest.imageName()),
        tag,
        PersistenceHashes.sha256(tag),
        manifest.id(),
        manifest.digest(),
        manifest.pushedBy(),
        manifest.pushedByIp(),
        Instant.parse("2026-05-27T00:00:00Z"),
        Instant.parse("2026-05-27T00:00:00Z"));
  }

  private static String key(long repositoryId, String path) {
    return repositoryId + "|" + path;
  }

  private static byte[] tarball(String packageJson) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (GzipCompressorOutputStream gzip = new GzipCompressorOutputStream(bytes);
         TarArchiveOutputStream tar = new TarArchiveOutputStream(gzip)) {
      byte[] packageJsonBytes = packageJson.getBytes(java.nio.charset.StandardCharsets.UTF_8);
      TarArchiveEntry entry = new TarArchiveEntry("package/package.json");
      entry.setSize(packageJsonBytes.length);
      tar.putArchiveEntry(entry);
      tar.write(packageJsonBytes);
      tar.closeArchiveEntry();
    }
    return bytes.toByteArray();
  }

  private static class StubRepositoryDao extends RepositoryDaoAdapter {
    private StubRepositoryDao() {
      super(null, null);
    }
  }

  private static class StubAssetDao extends AssetDaoAdapter {
    private final Map<String, AssetRecord> assetsByPath;
    private final Map<Long, AssetBlobRecord> blobsById;
    private final Map<String, AssetRecord> dockerBlobAssetsBySha256;
    private final ArrayList<String> pathLookups = new ArrayList<>();

    private StubAssetDao(Map<String, AssetRecord> assetsByPath, Map<Long, AssetBlobRecord> blobsById) {
      super(null, null);
      this.assetsByPath = assetsByPath;
      this.blobsById = blobsById;
      this.dockerBlobAssetsBySha256 = assetsByPath.values().stream()
          .filter(asset -> asset.format() == RepositoryFormat.DOCKER)
          .filter(asset -> "BLOB".equals(asset.kind()))
          .collect(Collectors.toMap(
              asset -> asset.repositoryId() + "|" + dockerSha256(asset),
              asset -> asset,
              (left, right) -> left));
    }

    @Override
    public Optional<AssetRecord> findAssetByPath(long repositoryId, String path) {
      pathLookups.add(key(repositoryId, path));
      return Optional.ofNullable(assetsByPath.get(key(repositoryId, path)));
    }

    @Override
    public Optional<AssetBlobRecord> findBlobById(long assetBlobId) {
      return Optional.ofNullable(blobsById.get(assetBlobId));
    }

    @Override
    public List<AssetRecord> listAssetsByPrefix(long repositoryId, String pathPrefix) {
      return assetsByPath.values().stream()
          .filter(asset -> asset.repositoryId() == repositoryId)
          .filter(asset -> asset.path().startsWith(pathPrefix))
          .toList();
    }

    @Override
    public Optional<AssetRecord> findAssetById(long assetId) {
      return assetsByPath.values().stream()
          .filter(asset -> asset.id() == assetId)
          .findFirst();
    }

    @Override
    public Optional<AssetRecord> findDockerBlobAssetBySha256(long repositoryId, String sha256) {
      return Optional.ofNullable(dockerBlobAssetsBySha256.get(repositoryId + "|" + sha256));
    }
  }

  private static String dockerSha256(AssetRecord asset) {
    if (asset.name() != null && asset.name().startsWith("sha256:")) {
      return asset.name().substring("sha256:".length());
    }
    String marker = "/sha256/";
    int index = asset.path().lastIndexOf(marker);
    return index < 0 ? asset.path() : asset.path().substring(index + marker.length());
  }

  private static class StubDockerRegistryDao extends DockerRegistryDaoAdapter {
    private final List<DockerManifestRecord> manifests;
    private final Map<Long, List<DockerManifestReferenceRecord>> referencesByManifestId;
    private final Map<Long, List<DockerTagRecord>> tagsByManifestId;
    private final Map<String, List<DockerManifestRecord>> referrersBySubjectDigest;

    private StubDockerRegistryDao(
        List<DockerManifestRecord> manifests,
        Map<Long, List<DockerManifestReferenceRecord>> referencesByManifestId) {
      this(manifests, referencesByManifestId, Map.of(), Map.of());
    }

    private StubDockerRegistryDao(
        List<DockerManifestRecord> manifests,
        Map<Long, List<DockerManifestReferenceRecord>> referencesByManifestId,
        Map<Long, List<DockerTagRecord>> tagsByManifestId,
        Map<String, List<DockerManifestRecord>> referrersBySubjectDigest) {
      super();
      this.manifests = manifests;
      this.referencesByManifestId = referencesByManifestId;
      this.tagsByManifestId = tagsByManifestId;
      this.referrersBySubjectDigest = referrersBySubjectDigest;
    }

    @Override
    public Optional<DockerManifestRecord> findManifestByDigest(
        long repositoryId,
        String imageName,
        String digest) {
      return manifests.stream()
          .filter(manifest -> manifest.repositoryId() == repositoryId)
          .filter(manifest -> manifest.imageName().equals(imageName))
          .filter(manifest -> manifest.digest().equals(digest))
          .findFirst();
    }

    @Override
    public Optional<DockerManifestRecord> findBrowseManifestByReferencePath(long repositoryId, String path) {
      String normalized = path;
      if (normalized.startsWith("docker/manifests/")) {
        normalized = normalized.substring("docker/manifests/".length());
      }
      int marker = normalized.lastIndexOf("/sha256/");
      if (marker < 0) {
        return Optional.empty();
      }
      String imageName = normalized.substring(0, marker);
      String digest = "sha256:" + normalized.substring(marker + "/sha256/".length());
      return findManifestByDigest(repositoryId, imageName, digest);
    }

    @Override
    public List<DockerManifestReferenceRecord> listReferences(long manifestId) {
      return referencesByManifestId.getOrDefault(manifestId, List.of());
    }

    @Override
    public List<DockerTagRecord> listTagsForManifest(long manifestId) {
      return tagsByManifestId.getOrDefault(manifestId, List.of());
    }

    @Override
    public List<DockerManifestRecord> listReferrers(
        long repositoryId,
        String subjectDigest,
        String artifactType) {
      return referrersBySubjectDigest.getOrDefault(subjectDigest, List.of()).stream()
          .filter(manifest -> manifest.repositoryId() == repositoryId)
          .toList();
    }
  }

  private static class StubBlobStorageRegistry extends BlobStorageRegistry {
    private final BlobStorage storage;

    private StubBlobStorageRegistry(BlobStorage storage) {
      super(null, java.util.List.of(), false, null, null);
      this.storage = storage;
    }

    @Override
    public BlobStorage forBlobStoreId(long blobStoreId) {
      return storage;
    }
  }

  private static class StubBlobStorage implements BlobStorage {
    private final byte[] content;
    private int gets;

    private StubBlobStorage(byte[] content) {
      this.content = content;
    }

    @Override
    public BlobReference put(String repository, String logicalPath, InputStream content, long size, String sha256) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Optional<InputStream> get(BlobReference reference) {
      gets++;
      return Optional.of(new ByteArrayInputStream(content));
    }

    @Override
    public boolean exists(BlobReference reference) {
      return true;
    }

    @Override
    public Optional<BlobObjectMetadata> stat(BlobReference reference) {
      return Optional.empty();
    }

    @Override
    public void delete(BlobReference reference) {
      throw new UnsupportedOperationException();
    }
  }
}
