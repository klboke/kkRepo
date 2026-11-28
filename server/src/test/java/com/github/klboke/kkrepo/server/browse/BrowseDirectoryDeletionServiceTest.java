package com.github.klboke.kkrepo.server.browse;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.*;
import com.github.klboke.kkrepo.persistence.jdbc.api.BrowseNodeDao.*;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.*;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerManifestRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerTagRecord;
import com.github.klboke.kkrepo.server.browse.BrowseDirectoryDeletionService.*;
import com.github.klboke.kkrepo.server.browse.RepositoryContentDeletionService.CleanupDeleteSubject;
import com.github.klboke.kkrepo.server.cleanup.CleanupSubjectScanner;
import com.github.klboke.kkrepo.server.cleanup.CleanupSubjectScanner.Subject;
import java.time.Instant;
import java.util.*;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

class BrowseDirectoryDeletionServiceTest {
  final RepositoryDao repositories = mock(RepositoryDao.class);
  final BrowseNodeDao nodes = mock(BrowseNodeDao.class);
  final AssetDao assets = mock(AssetDao.class);
  final ComponentDao components = mock(ComponentDao.class);
  final CleanupSubjectScanner scanner = mock(CleanupSubjectScanner.class);
  final RepositoryContentDeletionService deletion = mock(RepositoryContentDeletionService.class);
  final BrowseDirectoryDeletionService service = new BrowseDirectoryDeletionService(
      repositories, nodes, assets, components, scanner, deletion);
  RepositoryRecord repository;
  Map<Long, AssetRecord> content = new LinkedHashMap<>();

  void setup(RepositoryFormat format, String path) {
    repository = new RepositoryRecord(1L, "hosted", format, RepositoryType.HOSTED,
        "raw-hosted", true, 1L, null, null, null, null, "ALLOW", true, Map.of());
    when(repositories.findByName("hosted")).thenAnswer(call -> Optional.of(repository));
    String stored = format == RepositoryFormat.PYPI ? "packages/" + path : path;
    when(nodes.findNode(1, stored)).thenAnswer(call -> Optional.of(new BrowseChild(
        1, stored, path, 0, content.values().stream().filter(a -> a.path().equals(stored))
            .map(AssetRecord::id).findFirst().orElse(null), null, null, null, null, null, true, true)));
    when(nodes.listDeletionChildren(eq(1L), anyList(), anyInt())).thenReturn(List.of());
    when(nodes.listDeletionChildren(eq(1L), eq(List.of(1L)), anyInt())).thenAnswer(call ->
        content.values().stream().filter(row -> row.path().startsWith(stored + "/"))
            .map(row -> new DeletionNode(row.id(), row.path(), row.id())).toList());
    when(assets.findAssetsByIds(anyCollection())).thenAnswer(call -> {
      Collection<Long> ids = call.getArgument(0);
      var selected = new LinkedHashMap<Long, AssetRecord>();
      content.forEach((id, row) -> { if (ids.contains(id)) selected.put(id, row); });
      return selected;
    });
    when(assets.findAssetsByPaths(eq(1L), anyCollection())).thenAnswer(call -> {
      Collection<String> paths = call.getArgument(1);
      var selected = new LinkedHashMap<String, AssetRecord>();
      content.values().forEach(row -> { if (paths.contains(row.path())) selected.put(row.path(), row); });
      return selected;
    });
    when(assets.findAssetByIdForUpdate(anyLong())).thenAnswer(call -> Optional.ofNullable(content.get(call.getArgument(0))));
    when(deletion.deleteBatchForCleanup(eq("hosted"), anyList(), eq("admin"))).thenAnswer(call ->
        ((List<?>) call.getArgument(1)).stream().map(x -> 1).toList());
  }

  AssetRecord asset(long id, String path, Long component) {
    return new AssetRecord(id, 1, component, id + 100, repository.format(), path, new byte[0],
        path.substring(path.lastIndexOf('/') + 1), path.endsWith("root.json") ? "package-root" : "artifact", "application/octet-stream", 17L,
        null, Instant.parse("2026-10-12T00:00:00Z"), Map.of());
  }

  AssetRecord npmRoot(long id, String path) {
    var row = asset(id, path, null);
    return new AssetRecord(row.id(), row.repositoryId(), null, row.assetBlobId(), row.format(),
        path, row.pathHash(), row.name(), "package-root", row.contentType(), row.size(),
        row.lastDownloadedAt(), row.lastUpdatedAt(), row.attributes());
  }

  Command command(Preview preview) {
    return new Command(preview.path(), preview.path(), preview.selectionToken());
  }

  @Test void rawPreviewDeletesOnlyConfirmedIdsAndLocksBeforeDeleting() {
    setup(RepositoryFormat.RAW, "releases/1.0");
    content.put(10L, asset(10, "releases/1.0/a.txt", null));
    content.put(11L, asset(11, "releases/1.0/b.txt", null));
    Preview preview = service.preview("hosted", "releases/1.0");
    assertEquals(2, preview.assetCount());
    assertEquals(34, preview.estimatedBytes());
    assertEquals(0, preview.metadataAssetCount());
    assertEquals(2, service.delete("hosted", command(preview), "admin").deletedAssets());
    var order = inOrder(assets, deletion);
    order.verify(assets).findAssetByIdForUpdate(10);
    order.verify(assets).findAssetByIdForUpdate(11);
    order.verify(deletion).deleteBatchForCleanup("hosted", List.of(
        new CleanupDeleteSubject("ASSET", 10, "releases/1.0/a.txt"),
        new CleanupDeleteSubject("ASSET", 11, "releases/1.0/b.txt")), "admin");
    verify(assets, never()).listAssetsByPrefix(anyLong(), anyString());
  }

  @Test void changedBlobBindingInvalidatesThePreview() {
    setup(RepositoryFormat.RAW, "release");
    content.put(10L, asset(10, "release/a", null));
    Preview preview = service.preview("hosted", "release");
    var old = content.get(10L);
    content.put(10L, new AssetRecord(old.id(), 1, null, 999L, old.format(), old.path(), old.pathHash(),
        old.name(), old.kind(), old.contentType(), old.size(), null, old.lastUpdatedAt(), Map.of()));
    assertStatus(409, () -> service.delete("hosted", command(preview), "admin"));
    verifyNoInteractions(deletion);
  }

  @Test void additionBeforeExecutionRequiresNewPreview() {
    setup(RepositoryFormat.RAW, "release");
    content.put(10L, asset(10, "release/a", null));
    Preview preview = service.preview("hosted", "release");
    content.put(11L, asset(11, "release/b", null));
    assertStatus(409, () -> service.delete("hosted", command(preview), "admin"));
    verifyNoInteractions(deletion);
  }

  @Test void anotherReplicaAddingContentDuringLockWaitIsRetainedNotDeleted() {
    setup(RepositoryFormat.RAW, "release");
    content.put(10L, asset(10, "release/a", null));
    Preview preview = service.preview("hosted", "release");
    when(assets.findAssetByIdForUpdate(10)).thenAnswer(call -> {
      content.put(11L, asset(11, "release/new", null));
      return Optional.of(content.get(10L));
    });
    var result = service.delete("hosted", command(preview), "admin");
    assertTrue(result.complete());
    verify(deletion).deleteBatchForCleanup("hosted", List.of(
        new CleanupDeleteSubject("ASSET", 10, "release/a")), "admin");
  }

  @Test void missingAssetDuringLockWaitIsRejected() {
    setup(RepositoryFormat.RAW, "release");
    content.put(10L, asset(10, "release/a", null));
    Preview preview = service.preview("hosted", "release");
    when(assets.findAssetByIdForUpdate(10)).thenReturn(Optional.empty());
    assertStatus(409, () -> service.delete("hosted", command(preview), "admin"));
    verifyNoInteractions(deletion);
  }

  @Test void packageDeletionUsesCompleteProtocolSubjectsAndSeparatesGeneratedMetadata() {
    setup(RepositoryFormat.NPM, "@scope/pkg");
    content.put(10L, asset(10, "@scope/pkg/-/pkg-1.tgz", 50L));
    content.put(11L, npmRoot(11, "@scope/pkg"));
    Subject subject = subject(50, List.of(10L));
    when(scanner.resolve(repository, "COMPONENT", 50, content.get(10L).path())).thenReturn(Optional.of(subject));
    when(scanner.resolveLocked(repository, "COMPONENT", 50, subject.deletePath())).thenReturn(Optional.of(subject));
    Preview preview = service.preview("hosted", "@scope/pkg");
    assertEquals(1, preview.assetCount());
    assertEquals(1, preview.componentCount());
    assertEquals(1, preview.metadataAssetCount());
    service.delete("hosted", command(preview), "admin");
    verify(deletion).deleteBatchForCleanup("hosted", List.of(
        new CleanupDeleteSubject("COMPONENT", 50, subject.deletePath())), "admin");
  }

  @Test void partialComponentNeverExpandsBeyondTheReviewedDirectory() {
    setup(RepositoryFormat.NUGET, "flat/package");
    content.put(10L, asset(10, "flat/package/a.nupkg", 50L));
    when(scanner.resolve(repository, "COMPONENT", 50, content.get(10L).path()))
        .thenReturn(Optional.of(subject(50, List.of(10L, 99L))));
    assertStatus(400, () -> service.preview("hosted", "flat/package"));
    verifyNoInteractions(deletion);
  }

  @ParameterizedTest @ValueSource(strings = {"demo", "simple", "packages"})
  void pypiPreviewUsesPublicPathsAndProjectedTree(String name) {
    setup(RepositoryFormat.PYPI, name);
    content.put(10L, asset(10, "packages/" + name + "/demo.whl", 50L));
    when(scanner.resolve(repository, "COMPONENT", 50, content.get(10L).path()))
        .thenReturn(Optional.of(subject(50, List.of(10L))));
    assertEquals(name + "/demo.whl", service.preview("hosted", name).items().getFirst().path());
    verify(nodes).findNode(1, "packages/" + name);
  }

  @Test void truncatedPreviewAndEmptyMetadataOnlyDirectoriesCannotBeExecuted() {
    service.setLimits(500, 1000, 15_000);
    setup(RepositoryFormat.RAW, "release");
    IntStream.rangeClosed(10, 510).forEach(i -> content.put((long) i, asset(i, "release/" + i, null)));
    assertStatus(400, () -> service.preview("hosted", "release"));
    content.clear();
    assertStatus(400, () -> service.preview("hosted", "release"));
    when(nodes.listDeletionChildren(eq(1L), eq(List.of(1L)), anyInt())).thenReturn(
        IntStream.range(10, 1010).mapToObj(i -> new DeletionNode(i, "release/" + i, null)).toList());
    assertStatus(400, () -> service.preview("hosted", "release"));
    verifyNoInteractions(deletion);
  }

  @Test void tokenAndTypedPathAreBothRequired() {
    setup(RepositoryFormat.RAW, "release");
    content.put(10L, asset(10, "release/a", null));
    assertStatus(400, () -> service.delete("hosted", null, "admin"));
    assertStatus(400, () -> service.delete("hosted", new Command("release", "Release", "x"), "admin"));
    assertStatus(409, () -> service.delete("hosted", new Command("release", "release", null), "admin"));
    verifyNoInteractions(deletion);
  }

  @Test void disallowsProxyGroupUnsupportedFormatAndOfflineRepositories() {
    setup(RepositoryFormat.RAW, "release");
    for (RepositoryType type : List.of(RepositoryType.PROXY, RepositoryType.GROUP)) {
      repository = new RepositoryRecord(1L, "hosted", RepositoryFormat.RAW, type,
          "raw", true, 1L, null, null, null, null, "ALLOW", true, Map.of());
      assertStatus(400, () -> service.preview("hosted", "release"));
    }
    for (RepositoryFormat format : List.of(RepositoryFormat.CONAN, RepositoryFormat.HELM)) {
      setup(format, "release");
      assertStatus(400, () -> service.preview("hosted", "release"));
    }
    repository = new RepositoryRecord(1L, "hosted", RepositoryFormat.RAW, RepositoryType.HOSTED,
        "raw", false, 1L, null, null, null, null, "ALLOW", true, Map.of());
    assertStatus(400, () -> service.preview("hosted", "release"));
  }

  @ParameterizedTest @ValueSource(strings = {"", "/", "/dir", "dir/", "..", "dir/../other", "dir//other", "dir\\other", " dir", "dir\n"})
  void rejectsRootAndNoncanonicalPaths(String path) {
    assertStatus(400, () -> service.preview("hosted", path));
    verifyNoInteractions(repositories, deletion);
  }

  @Test void foreignTreeNodeOrAssetIsRejected() {
    setup(RepositoryFormat.RAW, "release");
    when(nodes.listDeletionChildren(eq(1L), eq(List.of(1L)), anyInt()))
        .thenReturn(List.of(new DeletionNode(2, "release-old/file", 10L)));
    assertStatus(409, () -> service.preview("hosted", "release"));
    verifyNoInteractions(deletion);
  }

  @Test void partialComponentIsRejectedBeforeLoadingUnboundedAssets() {
    setup(RepositoryFormat.NPM, "scope");
    content.put(10L, asset(10, "scope/a.tgz", 50L));
    // Only the component's own selected ids are excluded, never the whole directory selection.
    when(assets.hasComponentAssetsOutside(50L, List.of(10L))).thenReturn(true);
    assertStatus(400, () -> service.preview("hosted", "scope"));
    verifyNoInteractions(scanner, deletion);
  }

  @Test void packagesFromDifferentFamiliesAreNotSentToOneProtocolBatch() {
    setup(RepositoryFormat.NPM, "scope");
    for (long id : List.of(10L, 11L)) {
      content.put(id, asset(id, "scope/pkg" + id + "/pkg.tgz", id + 40));
      Subject subject = new Subject(id + 40, "COMPONENT", "component:" + id, new byte[0],
          "family:" + id, "pkg", "pkg@1", "1", content.get(id).path(), null,
          Instant.now(), 1, 17, List.of(id), "v1", 0);
      when(scanner.resolve(repository, "COMPONENT", id + 40, content.get(id).path())).thenReturn(Optional.of(subject));
      when(scanner.resolveLocked(repository, "COMPONENT", id + 40, subject.deletePath())).thenReturn(Optional.of(subject));
    }
    var preview = service.preview("hosted", "scope");
    assertEquals(2, service.delete("hosted", command(preview), "admin").deletedAssets());
    verify(deletion, times(2)).deleteBatchForCleanup(eq("hosted"), argThat(batch -> batch.size() == 1), eq("admin"));
  }

  @Test void generatedMetadataIsLockedAndChangesInvalidateThePreview() {
    setup(RepositoryFormat.NPM, "scope");
    content.put(10L, asset(10, "scope/a.tgz", 50L));
    content.put(11L, asset(11, "scope/root.json", null));
    var subject = subject(50, List.of(10L));
    when(scanner.resolve(repository, "COMPONENT", 50, content.get(10L).path())).thenReturn(Optional.of(subject));
    when(scanner.resolveLocked(repository, "COMPONENT", 50, subject.deletePath())).thenReturn(Optional.of(subject));
    var preview = service.preview("hosted", "scope");
    when(assets.findAssetByIdForUpdate(11)).thenReturn(Optional.of(asset(11, "scope/replaced", null)));
    assertStatus(409, () -> service.delete("hosted", command(preview), "admin"));
    verifyNoInteractions(deletion);
  }

  @Test void disappearedPackageOrChangedComponentTokenIsRejected() {
    setup(RepositoryFormat.NPM, "scope");
    content.put(10L, asset(10, "scope/a.tgz", 50L));
    var subject = subject(50, List.of(10L));
    when(scanner.resolve(repository, "COMPONENT", 50, content.get(10L).path())).thenReturn(Optional.of(subject));
    var preview = service.preview("hosted", "scope");
    assertStatus(409, () -> service.delete("hosted", command(preview), "admin"));
    var changed = new Subject(50, "COMPONENT", subject.key(), new byte[0], "family", "pkg", "pkg@1", "1",
        subject.deletePath(), null, Instant.now(), 1, 17, List.of(10L), "content-v2", 0);
    when(scanner.resolveLocked(repository, "COMPONENT", 50, subject.deletePath())).thenReturn(Optional.of(changed));
    assertStatus(409, () -> service.delete("hosted", command(preview), "admin"));
    verifyNoInteractions(deletion);
  }

  @Test void unknownPackageIdentityAndInvalidAdapterResultsFailClosed() {
    setup(RepositoryFormat.NPM, "scope");
    content.put(10L, asset(10, "scope/a.tgz", null));
    assertStatus(400, () -> service.preview("hosted", "scope"));
    setup(RepositoryFormat.RAW, "release");
    content.clear();
    content.put(10L, asset(10, "release/a", null));
    var preview = service.preview("hosted", "release");
    when(deletion.deleteBatchForCleanup(anyString(), anyList(), anyString())).thenReturn(List.of());
    assertThrows(IllegalStateException.class, () -> service.delete("hosted", command(preview), "admin"));
  }

  @Test void missingDirectoryRepositoryAndInconsistentTreeCannotBeDeleted() {
    assertStatus(404, () -> service.preview("missing", "release"));
    setup(RepositoryFormat.RAW, "release");
    assertStatus(404, () -> service.preview("hosted", "absent"));
    when(nodes.listDeletionChildren(eq(1L), eq(List.of(1L)), anyInt()))
        .thenReturn(List.of(new DeletionNode(2, "release/file", 10L)));
    assertStatus(409, () -> service.preview("hosted", "release"));
    verifyNoInteractions(deletion);
  }

  @Test void npmTarballDirectoryFingerprintsAndLocksItsExternalPackument() {
    setup(RepositoryFormat.NPM, "@scope/pkg/-");
    content.put(10L, asset(10, "@scope/pkg/-/pkg-1.tgz", 50L));
    content.put(11L, npmRoot(11, "@scope/pkg"));
    var subject = subject(50, List.of(10L));
    when(scanner.resolve(repository, "COMPONENT", 50, content.get(10L).path())).thenReturn(Optional.of(subject));
    when(scanner.resolveLocked(repository, "COMPONENT", 50, subject.deletePath())).thenReturn(Optional.of(subject));
    var preview = service.preview("hosted", "@scope/pkg/-");
    assertEquals(1, preview.assetCount());
    assertEquals(1, preview.metadataAssetCount());
    assertTrue(preview.items().stream().anyMatch(item -> item.path().equals("@scope/pkg")
        && item.action().equals("PROTOCOL_METADATA")));
    service.delete("hosted", command(preview), "admin");
    var order = inOrder(assets, scanner, deletion);
    order.verify(assets).findAssetByIdForUpdate(11);
    order.verify(scanner).resolveLocked(repository, "COMPONENT", 50, subject.deletePath());
    order.verify(deletion).deleteBatchForCleanup(eq("hosted"), anyList(), eq("admin"));
    clearInvocations(deletion);
    var before = content.get(11L);
    content.put(11L, new AssetRecord(before.id(), 1, null, 999L, before.format(), before.path(),
        before.pathHash(), before.name(), before.kind(), before.contentType(), before.size(), null,
        before.lastUpdatedAt(), before.attributes()));
    assertStatus(409, () -> service.delete("hosted", command(preview), "admin"));
    verifyNoInteractions(deletion);
  }

  @Test void npmCannotDeleteWithoutValidPackumentOrExceedTheBudgetWithDependencies() {
    service.setLimits(500, 1000, 15_000);
    setup(RepositoryFormat.NPM, "pkg/-");
    content.put(10L, asset(10, "pkg/-/pkg-1.tgz", 50L));
    assertStatus(400, () -> service.preview("hosted", "pkg/-"));
    content.put(11L, asset(11, "pkg", null));
    assertStatus(400, () -> service.preview("hosted", "pkg/-"));
    content.clear();
    IntStream.range(10, 510).forEach(i -> content.put((long) i, asset(i, "pkg/-/pkg-" + i + ".tgz", 50L)));
    content.put(510L, npmRoot(510, "pkg"));
    assertStatus(400, () -> service.preview("hosted", "pkg/-"));
    verifyNoInteractions(scanner, deletion);
  }

  @Test void directAssetsLockTheirComponentsInOrderBeforeLockingAnyAsset() {
    setup(RepositoryFormat.MAVEN2, "org/example");
    content.put(10L, asset(10, "org/example/a.jar", 60L));
    content.put(11L, asset(11, "org/example/b.jar", 50L));
    for (long id : List.of(50L, 60L)) {
      when(components.findByIdForUpdate(id)).thenReturn(Optional.of(new ComponentRecord(
          id, 1, RepositoryFormat.MAVEN2, "org", "example", "1", "jar", new byte[0], Map.of(), Instant.now())));
    }
    var preview = service.preview("hosted", "org/example");
    service.delete("hosted", command(preview), "admin");
    var order = inOrder(components, assets, deletion);
    order.verify(components).findByIdForUpdate(50);
    order.verify(components).findByIdForUpdate(60);
    order.verify(assets).findAssetByIdForUpdate(10);
    order.verify(assets).findAssetByIdForUpdate(11);
    order.verify(deletion).deleteBatchForCleanup(eq("hosted"), anyList(), eq("admin"));
    clearInvocations(deletion, assets);
    when(components.findByIdForUpdate(50)).thenReturn(Optional.empty());
    assertStatus(409, () -> service.delete("hosted", command(preview), "admin"));
    verify(assets, never()).findAssetByIdForUpdate(anyLong());
    verifyNoInteractions(deletion);
  }

  @Test void largeDirectoryIsDeletedInBoundedBatchesWithItsSummary() {
    setup(RepositoryFormat.MAVEN2, "com/acme/lib");
    long id = 10;
    for (int version = 1; version <= 3; version++) {
      for (int file = 0; file < 400; file++, id++) {
        content.put(id, asset(id, "com/acme/lib/" + version + ".0-SNAPSHOT/lib-" + file + ".jar", null));
      }
    }
    content.put(id, asset(id, "com/acme/lib/maven-metadata.xml", null));
    Preview preview = service.preview("hosted", "com/acme/lib");
    assertEquals(1201, preview.assetCount());
    assertEquals(1201, preview.itemCount());
    assertEquals(BrowseDirectoryDeletionService.PREVIEW_ITEMS, preview.items().size());
    assertEquals(3, preview.batchCount());
    assertEquals(List.of("1.0-SNAPSHOT/", "2.0-SNAPSHOT/", "3.0-SNAPSHOT/", ""),
        preview.groups().stream().map(Group::name).toList());
    assertEquals(400, preview.groups().getFirst().assetCount());
    assertEquals(400 * 17, preview.groups().getFirst().estimatedBytes());
    when(deletion.deleteBatchForCleanup(eq("hosted"), anyList(), eq("admin"))).thenAnswer(call -> {
      List<CleanupDeleteSubject> batch = call.getArgument(1);
      batch.forEach(subject -> content.remove(subject.subjectId()));
      return batch.stream().map(x -> 1).toList();
    });
    var result = service.delete("hosted", command(preview), "admin");
    assertTrue(result.complete());
    assertEquals(1201, result.deletedAssets());
    ArgumentCaptor<List<CleanupDeleteSubject>> batches = ArgumentCaptor.captor();
    verify(deletion, times(3)).deleteBatchForCleanup(eq("hosted"), batches.capture(), eq("admin"));
    assertTrue(batches.getAllValues().stream()
        .allMatch(batch -> batch.size() <= BrowseDirectoryDeletionService.BATCH_ASSETS));
    assertEquals("com/acme/lib/maven-metadata.xml", batches.getAllValues().getLast().getLast().path(),
        "content is deleted before regenerated metadata");
  }

  @Test void spentBudgetReturnsContinuationThatResumesOnlyTheReviewedContent() {
    var clock = new long[] {0};
    service.setClock(() -> clock[0]);
    service.setLimits(20_000, 50_000, 1);
    setup(RepositoryFormat.RAW, "release");
    for (long id = 10; id < 1210; id++) content.put(id, asset(id, "release/f" + id, null));
    when(deletion.deleteBatchForCleanup(eq("hosted"), anyList(), eq("admin"))).thenAnswer(call -> {
      List<CleanupDeleteSubject> batch = call.getArgument(1);
      batch.forEach(subject -> content.remove(subject.subjectId()));
      clock[0] += 10_000_000;
      return batch.stream().map(x -> 1).toList();
    });
    Preview preview = service.preview("hosted", "release");
    var first = service.delete("hosted", command(preview), "admin");
    assertFalse(first.complete());
    assertEquals(500, first.deletedAssets());
    assertEquals(700, first.remainingAssets());
    assertNotNull(first.continuationToken());
    assertNotEquals(preview.selectionToken(), first.continuationToken());
    var second = service.delete("hosted", new Command("release", "release", first.continuationToken()), "admin");
    assertFalse(second.complete());
    // Content uploaded between requests was never reviewed: the old continuation is rejected.
    content.put(5000L, asset(5000, "release/new", null));
    assertStatus(409, () -> service.delete("hosted",
        new Command("release", "release", second.continuationToken()), "admin"));
    content.remove(5000L);
    var last = service.delete("hosted", new Command("release", "release", second.continuationToken()), "admin");
    assertTrue(last.complete());
    assertTrue(content.isEmpty());
  }

  @Test void contentAddedDuringARunEndsItWithoutAContinuation() {
    var clock = new long[] {0};
    service.setClock(() -> clock[0]);
    service.setLimits(20_000, 50_000, 1);
    setup(RepositoryFormat.RAW, "release");
    for (long id = 10; id < 1010; id++) content.put(id, asset(id, "release/f" + id, null));
    when(deletion.deleteBatchForCleanup(eq("hosted"), anyList(), eq("admin"))).thenAnswer(call -> {
      List<CleanupDeleteSubject> batch = call.getArgument(1);
      batch.forEach(subject -> content.remove(subject.subjectId()));
      content.put(5000L, asset(5000, "release/uploaded-meanwhile", null));
      clock[0] += 10_000_000;
      return batch.stream().map(x -> 1).toList();
    });
    var result = service.delete("hosted", command(service.preview("hosted", "release")), "admin");
    assertFalse(result.complete());
    assertNull(result.continuationToken());
    assertTrue(content.containsKey(5000L));
  }

  @Test void laterBatchConflictReportsCommittedProgress() {
    setup(RepositoryFormat.RAW, "release");
    for (long id = 10; id < 610; id++) content.put(id, asset(id, "release/f" + id, null));
    Preview preview = service.preview("hosted", "release");
    when(assets.findAssetByIdForUpdate(99L)).thenReturn(Optional.empty()); // "release/f99" sorts last
    var failure = assertThrows(ResponseStatusException.class,
        () -> service.delete("hosted", command(preview), "admin"));
    assertEquals(409, failure.getStatusCode().value());
    assertTrue(failure.getReason().startsWith("Deleted 500 files"), failure.getReason());
  }

  @Test void regeneratedMavenMetadataNeitherBlocksBatchesNorContinuations() {
    setup(RepositoryFormat.MAVEN2, "com/acme/lib");
    content.put(10L, asset(10, "com/acme/lib/1.0-SNAPSHOT/lib.jar", null));
    content.put(11L, asset(11, "com/acme/lib/maven-metadata.xml", null));
    Preview preview = service.preview("hosted", "com/acme/lib");
    // The metadata rebuild worker removed the artifact metadata after the review.
    when(assets.findAssetByIdForUpdate(11L)).thenReturn(Optional.empty());
    var result = service.delete("hosted", command(preview), "admin");
    assertTrue(result.complete());
    verify(deletion).deleteBatchForCleanup("hosted", List.of(
        new CleanupDeleteSubject("ASSET", 10, "com/acme/lib/1.0-SNAPSHOT/lib.jar")), "admin");
  }
  AssetRecord yumMetadata(long id, String path, Object generated) {
    var row = asset(id, path, null);
    return new AssetRecord(row.id(), row.repositoryId(), null, row.assetBlobId(), row.format(), path,
        row.pathHash(), row.name(), row.kind(), row.contentType(), row.size(), null, row.lastUpdatedAt(),
        generated == null ? Map.of() : Map.of("yumGeneratedMetadata", generated));
  }

  @Test void yumIndexRebuildBetweenBatchesNeitherStopsTheRunNorItsContinuation() {
    var clock = new long[] {0};
    service.setClock(() -> clock[0]);
    service.setLimits(20_000, 50_000, 1);
    setup(RepositoryFormat.YUM, "el9");
    for (long id = 10; id < 1110; id++) content.put(id, asset(id, "el9/Packages/p" + id + ".rpm", null));
    content.put(2000L, yumMetadata(2000, "el9/repodata/repomd.xml", true));
    content.put(2001L, yumMetadata(2001, "el9/repodata/aaa-primary.xml.gz", true));
    var rebuilds = new long[] {3000};
    when(deletion.deleteBatchForCleanup(eq("hosted"), anyList(), eq("admin"))).thenAnswer(call -> {
      List<CleanupDeleteSubject> batch = call.getArgument(1);
      batch.forEach(subject -> content.remove(subject.subjectId()));
      // The queued index rebuild replaces the hash-named file and rewrites repomd.xml.
      content.keySet().removeIf(id -> id >= 2001);
      long id = rebuilds[0]++;
      content.put(id, yumMetadata(id, "el9/repodata/" + id + "-primary.xml.gz", true));
      var repomd = content.get(2000L);
      if (repomd != null) content.put(2000L, new AssetRecord(2000L, 1, null, id, repomd.format(), repomd.path(),
          repomd.pathHash(), repomd.name(), repomd.kind(), repomd.contentType(), repomd.size(), null,
          repomd.lastUpdatedAt(), repomd.attributes()));
      clock[0] += 10_000_000;
      return batch.stream().map(x -> 1).toList();
    });
    Preview preview = service.preview("hosted", "el9");
    assertEquals(3, preview.batchCount());
    var result = service.delete("hosted", command(preview), "admin");
    for (int request = 0; !result.complete() && request < 5; request++) {
      assertNotNull(result.continuationToken(), "regenerated repodata must not end the run");
      result = service.delete("hosted", new Command("el9", "el9", result.continuationToken()), "admin");
    }
    assertTrue(result.complete());
    assertTrue(content.values().stream().noneMatch(row -> row.path().endsWith(".rpm")));
  }

  @Test void uploadedYumRepodataIsStillHeldToThePreview() {
    setup(RepositoryFormat.YUM, "el9");
    content.put(10L, asset(10, "el9/Packages/a.rpm", null));
    for (Object provenance : new Object[] {null, false}) {
      content.put(11L, yumMetadata(11, "el9/repodata/comps.xml", provenance));
      Preview preview = service.preview("hosted", "el9");
      when(assets.findAssetByIdForUpdate(11L)).thenReturn(Optional.empty());
      assertStatus(409, () -> service.delete("hosted", command(preview), "admin"));
    }
    verifyNoInteractions(deletion);
  }

  final DockerRegistryDao docker = mock(DockerRegistryDao.class);
  final Map<String, List<DockerManifestRecord>> images = new TreeMap<>();
  final Map<Long, List<DockerTagRecord>> tags = new HashMap<>();

  void setupDocker(RepositoryType type) {
    repository = new RepositoryRecord(1L, "hosted", RepositoryFormat.DOCKER, type,
        "docker-" + type.name().toLowerCase(), true, 1L, null, null, null, null, "ALLOW", true, Map.of());
    when(repositories.findByName("hosted")).thenAnswer(call -> Optional.of(repository));
    service.setDockerRegistry(docker);
    // The SQL prefix uses LIKE; "team_x" proves exact prefix filtering happens in Java too.
    when(docker.listBrowseImages(eq(1L), anyString())).thenAnswer(call -> images.keySet().stream()
        .map(name -> new DockerRegistryDao.BrowseImageRow(name, null, null, null)).toList());
    when(docker.listLiveManifests(eq(1L), anyString(), anyInt())).thenAnswer(call ->
        List.copyOf(images.getOrDefault((String) call.getArgument(1), List.of())));
    when(docker.listTagsForManifests(anyCollection())).thenAnswer(call -> {
      Map<Long, List<DockerTagRecord>> selected = new HashMap<>();
      for (Object id : (Collection<?>) call.getArgument(0)) {
        if (tags.containsKey((Long) id)) selected.put((Long) id, tags.get((Long) id));
      }
      return selected;
    });
    when(docker.findManifestByDigestForUpdate(eq(1L), anyString(), anyString())).thenAnswer(call ->
        images.getOrDefault((String) call.getArgument(1), List.of()).stream()
            .filter(row -> row.digest().equals(call.getArgument(2))).findFirst());
    when(docker.listTagsForManifestForUpdate(anyLong())).thenAnswer(call ->
        tags.getOrDefault((Long) call.getArgument(0), List.of()));
    when(deletion.deleteBatchForCleanup(eq("hosted"), anyList(), eq("admin"))).thenAnswer(call ->
        ((List<?>) call.getArgument(1)).stream().map(x -> 1).toList());
  }

  DockerManifestRecord manifest(long id, String image, String mediaType, String subjectDigest) {
    var row = new DockerManifestRecord(id, 1, image, new byte[0], "sha256", "sha256:" + id, new byte[0],
        mediaType, null, subjectDigest, null, id + 100, 10 * id, "admin", null, null, Map.of(),
        Instant.parse("2026-10-12T00:00:00Z"), Instant.parse("2026-10-12T00:00:00Z"));
    images.computeIfAbsent(image, ignored -> new ArrayList<>()).add(row);
    return row;
  }

  void tag(DockerManifestRecord manifest, String name) {
    tags.computeIfAbsent(manifest.id(), ignored -> new ArrayList<>()).add(new DockerTagRecord(
        manifest.id() * 10 + tags.size(), 1, manifest.imageName(), new byte[0], name, new byte[0],
        manifest.id(), manifest.digest(), "admin", null, Instant.parse("2026-10-12T00:00:00Z"),
        Instant.parse("2026-10-12T00:00:00Z")));
  }

  @Test void dockerImageDeletionRemovesEveryManifestAndTagIndexesFirst() {
    setupDocker(RepositoryType.HOSTED);
    var amd64 = manifest(1, "team/app", "application/vnd.oci.image.manifest.v1+json", null);
    var index = manifest(2, "team/app", "application/vnd.oci.image.index.v1+json", null);
    var signature = manifest(3, "team/app", "application/vnd.oci.image.manifest.v1+json", "sha256:2");
    var other = manifest(4, "team/app", "application/vnd.docker.distribution.manifest.v2+json", null);
    tag(index, "1.0");
    tag(index, "latest");
    tag(other, "0.9");
    manifest(9, "team_x/kept", "application/vnd.oci.image.manifest.v1+json", null);
    Preview preview = service.preview("hosted", "team/app");
    assertEquals("docker", preview.format());
    assertEquals(1, preview.componentCount());
    assertEquals(4, preview.assetCount());
    assertEquals(3, preview.tagCount());
    assertEquals(4 + 3, preview.itemCount());
    assertTrue(preview.items().stream().anyMatch(item -> item.path().equals("team/app/manifests/latest")
        && item.action().equals("TAG")));
    assertEquals(List.of("team/app"), preview.groups().stream().map(Group::name).toList());
    assertEquals(3, preview.groups().getFirst().tagCount());
    var result = service.delete("hosted", command(preview), "admin");
    assertTrue(result.complete());
    assertEquals(4, result.deletedAssets());
    var order = inOrder(docker, deletion);
    order.verify(docker).lockRepositoryForMutation(1L);
    order.verify(docker).findManifestByDigestForUpdate(1L, "team/app", signature.digest());
    order.verify(deletion).deleteBatchForCleanup("hosted", List.of(
        new CleanupDeleteSubject("DOCKER_MANIFEST", signature.assetId(), "team/app@" + signature.digest()),
        new CleanupDeleteSubject("DOCKER_MANIFEST", index.assetId(), "team/app@" + index.digest()),
        new CleanupDeleteSubject("DOCKER_MANIFEST", amd64.assetId(), "team/app@" + amd64.digest()),
        new CleanupDeleteSubject("DOCKER_MANIFEST", other.assetId(), "team/app@" + other.digest())), "admin");
    verifyNoInteractions(nodes, scanner);
  }

  @Test void dockerNamespaceSelectsNestedImagesButManifestFolderSelectsOneImage() {
    setupDocker(RepositoryType.PROXY);
    manifest(1, "team", "application/vnd.oci.image.manifest.v1+json", null);
    manifest(2, "team/app", "application/vnd.oci.image.manifest.v1+json", null);
    manifest(3, "team/app/worker", "application/vnd.oci.image.manifest.v1+json", null);
    manifest(4, "teamwork", "application/vnd.oci.image.manifest.v1+json", null);
    var namespace = service.preview("hosted", "team");
    assertEquals(List.of("team", "team/app", "team/app/worker"),
        namespace.groups().stream().map(Group::name).toList());
    var manifests = service.preview("hosted", "team/app/manifests");
    assertEquals(List.of("team/app"), manifests.groups().stream().map(Group::name).toList());
    assertEquals(1, manifests.assetCount());
    assertStatus(404, () -> service.preview("hosted", "absent"));
  }

  @Test void dockerTagPushedAfterReviewInvalidatesThePreview() {
    setupDocker(RepositoryType.HOSTED);
    var app = manifest(1, "app", "application/vnd.oci.image.manifest.v1+json", null);
    Preview preview = service.preview("hosted", "app");
    tag(app, "pushed-after-review");
    assertStatus(409, () -> service.delete("hosted", command(preview), "admin"));
    verifyNoInteractions(deletion);
  }

  @Test void dockerTagPushedDuringLockWaitFailsTheBatch() {
    setupDocker(RepositoryType.HOSTED);
    var app = manifest(1, "app", "application/vnd.oci.image.manifest.v1+json", null);
    Preview preview = service.preview("hosted", "app");
    when(docker.listTagsForManifestForUpdate(app.id())).thenAnswer(call -> {
      tag(app, "raced");
      return tags.get(app.id());
    });
    assertStatus(409, () -> service.delete("hosted", command(preview), "admin"));
    verifyNoInteractions(deletion);
  }

  @Test void dockerMessagesSpeakOfManifestsNotFiles() {
    setupDocker(RepositoryType.HOSTED);
    for (int id = 1; id <= 501; id++) manifest(id, "app", "application/vnd.oci.image.manifest.v1+json", null);
    Preview preview = service.preview("hosted", "app");
    when(docker.findManifestByDigestForUpdate(1L, "app", "sha256:501")).thenReturn(Optional.empty());
    var failure = assertThrows(ResponseStatusException.class,
        () -> service.delete("hosted", command(preview), "admin"));
    assertEquals(409, failure.getStatusCode().value());
    assertTrue(failure.getReason().startsWith("Deleted 500 manifests, then stopped"), failure.getReason());
    service.setLimits(100, 50_000, 15_000);
    var tooLarge = assertThrows(ResponseStatusException.class, () -> service.preview("hosted", "app"));
    assertTrue(tooLarge.getReason().contains("100 manifests"), tooLarge.getReason());
  }

  /** One request deletes one 500-manifest batch; the mock registry forgets what was deleted. */
  void dockerOneBatchPerRequest(long[] clock) {
    service.setClock(() -> clock[0]);
    service.setLimits(20_000, 50_000, 1);
    when(deletion.deleteBatchForCleanup(eq("hosted"), anyList(), eq("admin"))).thenAnswer(call -> {
      List<CleanupDeleteSubject> batch = call.getArgument(1);
      Set<Long> assetIds = new HashSet<>();
      batch.forEach(subject -> assetIds.add(subject.subjectId()));
      images.values().forEach(rows -> rows.removeIf(row -> assetIds.contains(row.assetId())));
      clock[0] += 10_000_000;
      return batch.stream().map(x -> 1).toList();
    });
  }

  @Test void dockerImageLargerThanOneRequestResumesOnlyTheReviewedManifests() {
    setupDocker(RepositoryType.HOSTED);
    for (int id = 1; id <= 1100; id++) manifest(id, "app", "application/vnd.oci.image.manifest.v1+json", null);
    dockerOneBatchPerRequest(new long[] {0});
    Preview preview = service.preview("hosted", "app");
    assertEquals(3, preview.batchCount());
    var first = service.delete("hosted", command(preview), "admin");
    assertFalse(first.complete());
    assertEquals(500, first.deletedAssets());
    assertEquals(600, first.remainingAssets());
    assertNotNull(first.continuationToken());
    // A tag pushed between requests onto a manifest that is still waiting was never reviewed.
    var waiting = images.get("app").getLast();
    tag(waiting, "pushed-between-requests");
    assertStatus(409, () -> service.delete("hosted", new Command("app", "app", first.continuationToken()), "admin"));
    tags.clear();
    var second = service.delete("hosted", new Command("app", "app", first.continuationToken()), "admin");
    assertFalse(second.complete());
    var last = service.delete("hosted", new Command("app", "app", second.continuationToken()), "admin");
    assertTrue(last.complete());
    assertTrue(images.get("app").isEmpty());
  }

  @Test void dockerTagPushedDuringARunEndsItWithoutAContinuation() {
    setupDocker(RepositoryType.HOSTED);
    for (int id = 1; id <= 600; id++) manifest(id, "app", "application/vnd.oci.image.manifest.v1+json", null);
    dockerOneBatchPerRequest(new long[] {0});
    Preview preview = service.preview("hosted", "app");
    // Pushed while the first batch runs, onto a manifest of the second batch.
    var waiting = images.get("app").getLast();
    when(docker.listTagsForManifestForUpdate(1L)).thenAnswer(call -> {
      tag(waiting, "pushed-during-run");
      return List.of();
    });
    var result = service.delete("hosted", command(preview), "admin");
    assertFalse(result.complete());
    assertEquals(500, result.deletedAssets());
    assertEquals(100, result.remainingAssets());
    assertNull(result.continuationToken());
    assertTrue(images.get("app").contains(waiting));
  }

  @Test void committedBatchesAreReportedWhenTheRestCanNoLongerBePlanned() {
    var clock = new long[] {0};
    service.setClock(() -> clock[0]);
    service.setLimits(20_000, 50_000, 1);
    setup(RepositoryFormat.RAW, "release");
    for (long id = 10; id < 1010; id++) content.put(id, asset(id, "release/f" + id, null));
    when(deletion.deleteBatchForCleanup(eq("hosted"), anyList(), eq("admin"))).thenAnswer(call -> {
      List<CleanupDeleteSubject> batch = call.getArgument(1);
      batch.forEach(subject -> content.remove(subject.subjectId()));
      // An administrator takes the repository offline while the run is in progress.
      repository = new RepositoryRecord(1L, "hosted", RepositoryFormat.RAW, RepositoryType.HOSTED,
          "raw", false, 1L, null, null, null, null, "ALLOW", true, Map.of());
      clock[0] += 10_000_000;
      return batch.stream().map(x -> 1).toList();
    });
    var result = service.delete("hosted", command(service.preview("hosted", "release")), "admin");
    assertFalse(result.complete());
    assertEquals(500, result.deletedAssets());
    assertNull(result.continuationToken());
    assertEquals(500, content.size());
  }

  @Test void dockerGroupsAreRejected() {
    setupDocker(RepositoryType.GROUP);
    manifest(1, "app", "application/vnd.oci.image.manifest.v1+json", null);
    assertStatus(400, () -> service.preview("hosted", "app"));
  }

  Subject subject(long id, List<Long> assetIds) {
    return new Subject(id, "COMPONENT", "component:" + id, new byte[0], "family", "pkg", "pkg@1", "1",
        "@scope/pkg/-/pkg-1.tgz", null, Instant.now(), assetIds.size(), 17,
        assetIds, "content-v1", 0);
  }

  void assertStatus(int expected, org.junit.jupiter.api.function.Executable action) {
    assertEquals(expected, assertThrows(ResponseStatusException.class, action).getStatusCode().value());
  }
}
