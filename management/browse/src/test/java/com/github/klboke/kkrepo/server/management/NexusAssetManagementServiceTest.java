package com.github.klboke.kkrepo.server.management;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao.AssetWithBlob;
import com.github.klboke.kkrepo.persistence.jdbc.api.BlobStoreDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.BlobStoreRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.management.NexusAssetManagementService.AssetNotFoundException;
import com.github.klboke.kkrepo.server.management.NexusAssetManagementService.AssetPage;
import com.github.klboke.kkrepo.server.management.NexusAssetManagementService.InvalidSearchRequestException;
import com.github.klboke.kkrepo.server.management.NexusAssetManagementService.UnsupportedAssetDeleteException;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

class NexusAssetManagementServiceTest {
  private RepositoryDao repositoryDao;
  private AssetDao assetDao;
  private ComponentDao componentDao;
  private BlobStoreDao blobStoreDao;
  private RepositoryRuntimeRegistry runtimeRegistry;
  private RawHostedService rawHostedService;
  private NexusAssetAuthorizer authorizer;
  private NexusAssetIdCodec codec;
  private NexusAssetManagementService service;
  private MockHttpServletRequest request;

  @BeforeEach
  void setUp() {
    repositoryDao = mock(RepositoryDao.class);
    assetDao = mock(AssetDao.class);
    componentDao = mock(ComponentDao.class);
    blobStoreDao = mock(BlobStoreDao.class);
    runtimeRegistry = mock(RepositoryRuntimeRegistry.class);
    rawHostedService = mock(RawHostedService.class);
    authorizer = mock(NexusAssetAuthorizer.class);
    codec = new NexusAssetIdCodec();
    ForwardedHeaderPolicy forwarded = mock(ForwardedHeaderPolicy.class);
    service = new NexusAssetManagementService(
        repositoryDao, assetDao, componentDao, blobStoreDao, runtimeRegistry, rawHostedService,
        authorizer, codec, forwarded, new NexusComponentSearchBackend(componentDao, assetDao));
    request = new MockHttpServletRequest("GET", "/service/rest/v1/search/assets");
    request.setContextPath("/kkrepo");
    when(forwarded.serverBaseUrl(request)).thenReturn("https://packages.example.test");
    when(authorizer.repositoryActionAllowed(
        eq(request), any(RepositoryRecord.class), anyString(), eq(PermissionAction.BROWSE)))
        .thenReturn(true);
  }

  @Test
  void missingRepositoryReturnsNexusEmptyPageWithoutAssetEnumeration() {
    when(repositoryDao.findByName("missing")).thenReturn(Optional.empty());

    var page = service.search("missing", null, null, request);

    assertEquals(List.of(), page.items());
    assertNull(page.continuationToken());
    verify(authorizer).requireSearch(request);
    verifyNoInteractions(assetDao);
  }

  @Test
  void searchPermissionIsRequiredBeforeRepositoryLookup() {
    doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN, "missing search permission"))
        .when(authorizer).requireSearch(request);

    ResponseStatusException failure = assertThrows(
        ResponseStatusException.class,
        () -> service.search("raw-hosted", null, null, request));

    assertEquals(HttpStatus.FORBIDDEN, failure.getStatusCode());
    verifyNoInteractions(repositoryDao, assetDao);
  }

  @Test
  void groupRepositorySearchFailsClearlyInsteadOfReturningIncompleteAssets() {
    RepositoryRecord repository = repository(RepositoryFormat.MAVEN2, RepositoryType.GROUP);
    when(repositoryDao.findByName(repository.name())).thenReturn(Optional.of(repository));

    NexusAssetManagementService.InvalidSearchRequestException failure = assertThrows(
        NexusAssetManagementService.InvalidSearchRequestException.class,
        () -> service.search(repository.name(), null, null, request));

    assertEquals("Asset search does not support group repositories", failure.getMessage());
    verifyNoInteractions(assetDao);
  }

  @Test
  void emptyPageAlwaysSerializesNullContinuationToken() throws Exception {
    ObjectMapper mapper = new ObjectMapper()
        .setSerializationInclusion(JsonInclude.Include.NON_NULL);

    assertEquals(
        "{\"items\":[],\"continuationToken\":null}",
        mapper.writeValueAsString(
            new NexusAssetManagementService.AssetPage(List.of(), null)));
  }

  @Test
  void nameSearchUsesMavenComponentNameRatherThanAssetStoragePath() {
    RepositoryRecord repository = repository(RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    AssetWithBlob stored = stored(
        12L, repository, 92L, "com/acme/tool/1.0/tool-1.0.jar");
    when(repositoryDao.findByName(repository.name())).thenReturn(Optional.of(repository));
    when(assetDao.listAssetWithBlobPageByComponentName(repository.id(), "tool", 0, 51))
        .thenReturn(List.of(stored));

    var page = service.search(repository.name(), "tool", null, request);

    assertEquals(1, page.items().size());
    assertEquals(stored.asset().path(), page.items().getFirst().path());
    assertNull(page.continuationToken());
    verify(assetDao, never()).findAssetByPath(repository.id(), "tool");
  }

  @Test
  void listUsesTheSearchShapeAndDetailAddsTheBlobStore() {
    RepositoryRecord repository = repository(RepositoryFormat.RAW, RepositoryType.HOSTED);
    AssetWithBlob stored = stored(12L, repository, 92L, "com/acme/tool/tool.zip");
    when(repositoryDao.findByName(repository.name())).thenReturn(Optional.of(repository));
    when(assetDao.listAssetWithBlobPageByComponentName(
        repository.id(), stored.asset().path(), 0, 51)).thenReturn(List.of(stored));
    when(assetDao.findAssetWithBlobById(12L)).thenReturn(Optional.of(stored));
    when(blobStoreDao.findById(1L)).thenReturn(Optional.of(new BlobStoreRecord(
        1L, "default", "FILE", null, null, null, null, Map.of())));

    var page = service.search(repository.name(), stored.asset().path(), null, request);
    var item = page.items().getFirst();
    var detail = service.get(item.id(), request);
    var detailJson = new ObjectMapper()
        .registerModule(new JavaTimeModule())
        .valueToTree(detail);
    assertEquals(false, detailJson.has("formatAttributes"));

    var itemJson = new ObjectMapper()
        .registerModule(new JavaTimeModule())
        .valueToTree(item);
    assertEquals(false, itemJson.has("blobStoreName"));
    assertEquals("application/zip", item.contentType());
    assertEquals(4L, item.fileSize());
    assertEquals("compat-test", item.uploader());
    assertEquals(Instant.EPOCH, item.lastModified());
    assertEquals(true, itemJson.path("raw").isObject());
    assertEquals(stored.asset().path(), item.path());
    assertEquals("raw", item.format());
    assertEquals(Map.of("sha1", "sha1", "sha256", "sha256", "md5", "md5"), item.checksum());
    assertEquals(
        "https://packages.example.test/kkrepo/repository/raw-hosted/com/acme/tool/tool.zip",
        item.downloadUrl());
    assertEquals("application/zip", detail.contentType());
    assertEquals(Instant.EPOCH, detail.lastModified());
    assertNull(detail.lastDownloaded());
    assertEquals(Instant.EPOCH, detail.blobCreated());
    assertEquals("default", detail.blobStoreName());
    assertEquals(4L, detail.fileSize());
    assertEquals("compat-test", detail.uploader());
    assertEquals("127.0.0.1", detail.uploaderIp());
    assertEquals(Map.of("raw", Map.of()), detail.formatSpecificAttributes());
    assertEquals(true, detailJson.path("raw").isObject());
    verify(authorizer).requireRepositoryAction(
        request, repository, stored.asset().path(), PermissionAction.READ);
  }

  @Test
  void listReadsComponentFormatAttributesOncePerPage() {
    RepositoryRecord repository = new RepositoryRecord(
        8L, "npm-hosted", RepositoryFormat.NPM, RepositoryType.HOSTED, "npm-hosted",
        true, 1L, null, null, null, null, "ALLOW", true, Map.of());
    AssetWithBlob tarball = stored(12L, repository, 92L, "left-pad/-/left-pad-1.3.0.tgz");
    AssetWithBlob other = stored(13L, repository, 93L, "is-odd/-/is-odd-1.0.0.tgz");
    AssetWithBlob metadata = stored(14L, repository, null, "left-pad");
    when(repositoryDao.findByName(repository.name())).thenReturn(Optional.of(repository));
    when(assetDao.listAssetWithBlobPage(repository.id(), 0, 51)).thenReturn(List.of(tarball, other, metadata));
    when(componentDao.findAttributesByIds(List.of(92L, 93L)))
        .thenReturn(Map.of(92L, Map.of("name", "left-pad"), 93L, Map.of()));

    var page = service.search(repository.name(), null, null, request);

    assertEquals(
        List.of(Map.of("npm", Map.of("name", "left-pad")), Map.of("npm", Map.of()), Map.of("npm", Map.of())),
        page.items().stream().map(item -> item.formatSpecificAttributes()).toList());
    verify(componentDao).findAttributesByIds(List.of(92L, 93L));
    verify(componentDao, never()).findById(anyLong());
  }

  @Test
  void mavenDetailIncludesCoordinateAttributes() {
    RepositoryRecord repository = repository(RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    AssetWithBlob stored = stored(
        21L, repository, 93L, "com/acme/tool/1.0/tool-1.0-tests.jar");
    ComponentRecord component = new ComponentRecord(
        93L, repository.id(), RepositoryFormat.MAVEN2, "com.acme", "tool", "1.0",
        "artifact", null, Map.of(), Instant.EPOCH);
    when(repositoryDao.findByName(repository.name())).thenReturn(Optional.of(repository));
    when(assetDao.findAssetWithBlobById(21L)).thenReturn(Optional.of(stored));
    when(componentDao.findById(93L)).thenReturn(Optional.of(component));
    when(blobStoreDao.findById(1L)).thenReturn(Optional.of(new BlobStoreRecord(
        1L, "default", "FILE", null, null, null, null, Map.of())));

    var detail = service.get(codec.encodeAssetId(repository.name(), 21L), request);

    assertEquals(Map.of(
        "maven2", Map.of(
            "extension", "jar",
            "groupId", "com.acme",
            "artifactId", "tool",
            "version", "1.0",
            "classifier", "tests")), detail.formatSpecificAttributes());
  }

  @Test
  void keysetPaginationIsStableAndContinuationIsRepositoryBound() {
    RepositoryRecord repository = repository(RepositoryFormat.RAW, RepositoryType.HOSTED);
    when(repositoryDao.findByName(repository.name())).thenReturn(Optional.of(repository));
    List<AssetWithBlob> firstPage = storedRange(repository, 1, 51, "files/");
    when(assetDao.listAssetWithBlobPage(repository.id(), 0, 51)).thenReturn(firstPage);

    var page = service.search(repository.name(), null, null, request);

    assertEquals(50, page.items().size());
    assertEquals(50L, codec.decodeContinuation(page.continuationToken()).lastAssetId());
    when(assetDao.listAssetWithBlobPage(repository.id(), 50L, 51)).thenReturn(List.of());
    assertEquals(
        List.of(),
        service.search(repository.name(), null, page.continuationToken(), request).items());
    assertThrows(
        NexusAssetManagementService.InvalidSearchRequestException.class,
        () -> service.search(
            repository.name(), null, codec.encodeContinuation(99L, 50L), request));
  }

  @Test
  void selectorFilteringAtPhysicalEndDoesNotEmitAnEmptyContinuationPage() {
    RepositoryRecord repository = repository(RepositoryFormat.RAW, RepositoryType.HOSTED);
    when(repositoryDao.findByName(repository.name())).thenReturn(Optional.of(repository));
    List<AssetWithBlob> stored = new ArrayList<>();
    for (long id = 1; id <= 51; id++) {
      stored.add(stored(id, repository, null,
          (id == 1 ? "secret/" : "public/") + id + ".zip"));
    }
    when(assetDao.listAssetWithBlobPage(repository.id(), 0, 51)).thenReturn(stored);
    when(assetDao.listAssetWithBlobPage(repository.id(), 51, 51)).thenReturn(List.of());
    when(authorizer.repositoryActionAllowed(
        eq(request), eq(repository), anyString(), eq(PermissionAction.BROWSE)))
        .thenAnswer(invocation -> !invocation.<String>getArgument(2).startsWith("secret/"));

    var page = service.search(repository.name(), null, null, request);

    assertEquals(50, page.items().size());
    assertNull(page.continuationToken());
  }

  @Test
  void negativeSelectorFilteringFetchesUntilPageIsFullWithoutLeakingDeniedPaths() {
    RepositoryRecord repository = repository(RepositoryFormat.RAW, RepositoryType.HOSTED);
    when(repositoryDao.findByName(repository.name())).thenReturn(Optional.of(repository));
    List<AssetWithBlob> first = new ArrayList<>();
    for (long id = 1; id <= 51; id++) {
      first.add(stored(id, repository, null,
          (id <= 40 ? "secret/" : "public/") + id + ".zip"));
    }
    when(assetDao.listAssetWithBlobPage(repository.id(), 0, 51)).thenReturn(first);
    when(assetDao.listAssetWithBlobPage(repository.id(), 51, 51))
        .thenReturn(storedRange(repository, 52, 102, "public/"));
    when(authorizer.repositoryActionAllowed(
        eq(request), eq(repository), anyString(), eq(PermissionAction.BROWSE)))
        .thenAnswer(invocation -> !invocation.<String>getArgument(2).startsWith("secret/"));

    var page = service.search(repository.name(), null, null, request);

    assertEquals(50, page.items().size());
    assertEquals(true, page.items().stream().noneMatch(item -> item.path().startsWith("secret/")));
    assertEquals(90L, codec.decodeContinuation(page.continuationToken()).lastAssetId());
    verify(assetDao).listAssetWithBlobPage(repository.id(), 51, 51);
  }

  @Test
  void positiveSelectorFilteringUsesEachCandidatePathAcrossKeysetPages() {
    RepositoryRecord repository = repository(RepositoryFormat.RAW, RepositoryType.HOSTED);
    when(repositoryDao.findByName(repository.name())).thenReturn(Optional.of(repository));
    List<AssetWithBlob> first = new ArrayList<>();
    for (long id = 1; id <= 51; id++) {
      first.add(stored(id, repository, null,
          (id == 51 ? "team-a/" : "team-b/") + id + ".zip"));
    }
    when(assetDao.listAssetWithBlobPage(repository.id(), 0, 51)).thenReturn(first);
    when(assetDao.listAssetWithBlobPage(repository.id(), 51, 51))
        .thenReturn(storedRange(repository, 52, 102, "team-a/"));
    when(authorizer.repositoryActionAllowed(
        eq(request), eq(repository), anyString(), eq(PermissionAction.BROWSE)))
        .thenAnswer(invocation -> invocation.<String>getArgument(2).startsWith("team-a/"));

    var page = service.search(repository.name(), null, null, request);

    assertEquals(50, page.items().size());
    assertEquals(true, page.items().stream().allMatch(item -> item.path().startsWith("team-a/")));
    assertEquals(100L, codec.decodeContinuation(page.continuationToken()).lastAssetId());
  }

  @Test
  void deleteUsesExactRawAssetAndRejectsOtherFormats() {
    RepositoryRecord raw = repository(RepositoryFormat.RAW, RepositoryType.HOSTED);
    AssetWithBlob stored = stored(12L, raw, null, "tool.zip");
    RepositoryRuntime runtime = runtime(raw);
    when(repositoryDao.findByName(raw.name())).thenReturn(Optional.of(raw));
    when(assetDao.findAssetById(12L)).thenReturn(Optional.of(stored.asset()));
    when(runtimeRegistry.resolve(raw.name())).thenReturn(Optional.of(runtime));
    when(rawHostedService.deleteById(runtime, 12L)).thenReturn(RepositoryResponse.noBody(204));

    assertEquals(204, service.delete(codec.encodeAssetId(raw.name(), 12L), request));
    verify(rawHostedService).deleteById(runtime, 12L);
    verify(authorizer).requireRepositoryAction(
        request, raw, "tool.zip", PermissionAction.DELETE);

    RepositoryRecord pypi = repository(RepositoryFormat.PYPI, RepositoryType.HOSTED);
    AssetRecord pypiAsset = stored(21L, pypi, null, "a.whl").asset();
    when(repositoryDao.findByName(pypi.name())).thenReturn(Optional.of(pypi));
    when(assetDao.findAssetById(21L)).thenReturn(Optional.of(pypiAsset));
    assertThrows(UnsupportedAssetDeleteException.class,
        () -> service.delete(codec.encodeAssetId(pypi.name(), 21L), request));
  }

  @Test
  void deleteOfAPackageAssetUsesTheProtocolDeletionAfterThePermissionCheck() {
    var deletion = mock(com.github.klboke.kkrepo.server.browse.RepositoryContentDeletionService.class);
    service.setContentDeletion(deletion);
    when(authorizer.requireUserId(request)).thenReturn("cleaner");
    for (var format : List.of(RepositoryFormat.MAVEN2, RepositoryFormat.YUM, RepositoryFormat.NPM)) {
      boolean npm = format == RepositoryFormat.NPM;
      RepositoryRecord hosted = repository(format, RepositoryType.HOSTED);
      String id = codec.encodeAssetId(hosted.name(), 21L);
      when(repositoryDao.findByName(hosted.name())).thenReturn(Optional.of(hosted));
      when(assetDao.findAssetById(21L)).thenReturn(
          Optional.of(stored(21L, hosted, npm ? 7L : null, "a/file").asset()));
      when(deletion.deleteAsset(hosted.name(), 21L, "a/file", "cleaner")).thenReturn(1, 0);
      assertEquals(204, service.delete(id, request));
      assertEquals(404, service.delete(id, request), "the path has a newer asset");

      doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN)).when(authorizer)
          .requireRepositoryAction(request, hosted, "a/file", PermissionAction.DELETE);
      org.mockito.Mockito.clearInvocations(deletion);
      assertThrows(ResponseStatusException.class, () -> service.delete(id, request));
      verifyNoInteractions(deletion);
    }
    // The packument has no component of its own. Its versions must be deleted instead.
    RepositoryRecord npm = repository(RepositoryFormat.NPM, RepositoryType.HOSTED);
    when(repositoryDao.findByName(npm.name())).thenReturn(Optional.of(npm));
    when(assetDao.findAssetById(22L)).thenReturn(Optional.of(stored(22L, npm, null, "a").asset()));
    assertThrows(UnsupportedAssetDeleteException.class,
        () -> service.delete(codec.encodeAssetId(npm.name(), 22L), request));

    RepositoryRecord pypi = repository(RepositoryFormat.PYPI, RepositoryType.HOSTED);
    when(repositoryDao.findByName(pypi.name())).thenReturn(Optional.of(pypi));
    when(assetDao.findAssetById(23L)).thenReturn(Optional.of(stored(23L, pypi, 7L, "a.whl").asset()));
    assertThrows(UnsupportedAssetDeleteException.class,
        () -> service.delete(codec.encodeAssetId(pypi.name(), 23L), request));
    verifyNoInteractions(deletion);
  }

  @Test
  void writePolicyDenyRefusesTheDeletionInEachFormat() {
    var deletion = mock(com.github.klboke.kkrepo.server.browse.RepositoryContentDeletionService.class);
    var gitLfs = mock(com.github.klboke.kkrepo.server.gitlfs.GitLfsHostedService.class);
    service.setContentDeletion(deletion);
    service.setGitLfsHostedService(gitLfs);
    for (var format : List.of(RepositoryFormat.RAW, RepositoryFormat.GITLFS, RepositoryFormat.MAVEN2,
        RepositoryFormat.NPM, RepositoryFormat.YUM)) {
      RepositoryRecord readOnly = new RepositoryRecord(7L, "read-only", format, RepositoryType.HOSTED,
          format.id() + "-hosted", true, 1L, null, null, null, null, "DENY", true, Map.of());
      when(repositoryDao.findByName(readOnly.name())).thenReturn(Optional.of(readOnly));
      when(assetDao.findAssetById(24L)).thenReturn(Optional.of(stored(24L, readOnly, 7L, "a/file").asset()));

      assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
          () -> service.delete(codec.encodeAssetId(readOnly.name(), 24L), request)).getStatusCode(), format.id());
    }
    verifyNoInteractions(deletion, gitLfs, rawHostedService);
  }

  @Test
  void groupListsTheAssetsOfItsMembersPageByPageUnderItsOwnName() {
    RepositoryRecord group = member(40L, "all", RepositoryType.GROUP);
    RepositoryRecord nested = member(41L, "nested", RepositoryType.GROUP);
    RepositoryRecord first = member(42L, "first", RepositoryType.HOSTED);
    RepositoryRecord second = member(43L, "second", RepositoryType.PROXY);
    when(repositoryDao.findByName("all")).thenReturn(Optional.of(group));
    // The first member is also in the nested group, and the nested group contains its parent.
    when(repositoryDao.listMembers(40L)).thenReturn(List.of(first, nested));
    when(repositoryDao.listMembers(41L)).thenReturn(List.of(group, first, second));
    when(authorizer.repositoryBrowseModes(request, List.of(group))).thenReturn(Map.of(40L,
        com.github.klboke.kkrepo.server.security.SecurityManagementService.RepositoryAccessMode.FULL));
    when(authorizer.repositoryActionAllowed(eq(request), eq(group), anyString(), eq(PermissionAction.BROWSE)))
        .thenAnswer(call -> !call.<String>getArgument(2).startsWith("hidden"));
    Map<Long, List<AssetWithBlob>> assets = Map.of(
        42L, java.util.stream.LongStream.rangeClosed(1, 70)
            .mapToObj(id -> stored(id, first, null, (id == 3 ? "hidden/" : "g/") + id)).toList(),
        // The IDs of the second member are lower than the cursor of the first one.
        43L, java.util.stream.LongStream.rangeClosed(1, 2)
            .mapToObj(id -> stored(id, second, null, "p/" + id)).toList());
    when(assetDao.listAssetWithBlobPage(anyLong(), anyLong(), anyInt())).thenAnswer(call ->
        assets.get(call.<Long>getArgument(0)).stream()
            .filter(row -> row.asset().id() > call.<Long>getArgument(1))
            .limit(call.<Integer>getArgument(2)).toList());

    List<String> paths = new java.util.ArrayList<>();
    List<Integer> sizes = new java.util.ArrayList<>();
    String token = null;
    do {
      AssetPage page = service.list("all", token, request);
      sizes.add(page.items().size());
      page.items().forEach(item -> {
        assertEquals("all", item.repository());
        assertTrue(item.downloadUrl().contains("/repository/all/"), item.downloadUrl());
        paths.add(item.path());
      });
      token = page.continuationToken();
    } while (token != null);

    assertEquals(List.of(50, 21), sizes);
    assertEquals(71, new java.util.HashSet<>(paths).size());
    assertTrue(paths.stream().noneMatch(path -> path.contains("hidden")));
    assertTrue(paths.getLast().endsWith("p/2"), paths.getLast());
    assertThrows(InvalidSearchRequestException.class,
        () -> service.list("all", codec.encodeContinuation(99L, 1L), request));
  }

  @Test
  void idFromAGroupListingReadsTheAssetButCannotDeleteItFromTheMember() {
    RepositoryRecord group = member(40L, "all", RepositoryType.GROUP);
    RepositoryRecord hosted = member(42L, "first", RepositoryType.HOSTED);
    var deletion = mock(com.github.klboke.kkrepo.server.browse.RepositoryContentDeletionService.class);
    service.setContentDeletion(deletion);
    when(repositoryDao.findByName("all")).thenReturn(Optional.of(group));
    when(repositoryDao.listMembers(40L)).thenReturn(List.of(hosted));
    AssetWithBlob stored = stored(5L, hosted, null, "g/5");
    when(assetDao.findAssetWithBlobById(5L)).thenReturn(Optional.of(stored));
    when(assetDao.findAssetById(5L)).thenReturn(Optional.of(stored.asset()));
    String id = codec.encodeAssetId("all", 5L);

    assertEquals("all", service.get(id, request).repository());
    assertThrows(UnsupportedAssetDeleteException.class, () -> service.delete(id, request));
    verifyNoInteractions(deletion);

    when(repositoryDao.listMembers(40L)).thenReturn(List.of());
    assertThrows(AssetNotFoundException.class, () -> service.get(id, request));
  }

  @Test
  void detailThroughAGroupHasTheFormatAttributesOfTheMemberComponent() {
    RepositoryRecord group = new RepositoryRecord(40L, "all", RepositoryFormat.NPM, RepositoryType.GROUP,
        "npm-group", true, 1L, null, null, null, null, "ALLOW", true, Map.of());
    RepositoryRecord hosted = new RepositoryRecord(42L, "first", RepositoryFormat.NPM, RepositoryType.HOSTED,
        "npm-hosted", true, 1L, null, null, null, null, "ALLOW", true, Map.of());
    when(repositoryDao.findByName("all")).thenReturn(Optional.of(group));
    when(repositoryDao.listMembers(40L)).thenReturn(List.of(hosted));
    AssetWithBlob tarball = stored(5L, hosted, 7L, "demo/-/demo-1.0.0.tgz");
    when(assetDao.findAssetWithBlobById(5L)).thenReturn(Optional.of(tarball));
    when(componentDao.findById(7L)).thenReturn(Optional.of(new ComponentRecord(7L, 42L, RepositoryFormat.NPM,
        null, "demo", "1.0.0", "package", new byte[] {1}, Map.of("license", "MIT"), java.time.Instant.EPOCH)));

    assertEquals(Map.of("npm", Map.of("license", "MIT")),
        service.get(codec.encodeAssetId("all", 5L), request).formatAttributes());
  }

  @Test
  void listAsksForALoginBeforeItLooksUpTheRepositoryName() {
    when(authorizer.requireUserId(request)).thenThrow(
        new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.UNAUTHORIZED));

    assertThrows(org.springframework.web.server.ResponseStatusException.class,
        () -> service.list("unknown", null, request));
    verifyNoInteractions(repositoryDao);
  }

  private static RepositoryRecord member(long id, String name, RepositoryType type) {
    return new RepositoryRecord(id, name, RepositoryFormat.MAVEN2, type, "maven2-" + type, true, 1L,
        null, null, null, null, "ALLOW", true, Map.of());
  }

  @Test
  void listNeedsBrowseOnTheRepositoryAndNotTheSearchPermission() {
    RepositoryRecord hosted = repository(RepositoryFormat.YUM, RepositoryType.HOSTED);
    when(repositoryDao.findByName(hosted.name())).thenReturn(Optional.of(hosted));
    var mode = com.github.klboke.kkrepo.server.security.SecurityManagementService.RepositoryAccessMode.FULL;
    when(authorizer.repositoryBrowseModes(request, List.of(hosted))).thenReturn(Map.of(hosted.id(), mode));
    assertEquals(List.of(), service.list(hosted.name(), null, request).items());
    verify(authorizer, never()).requireSearch(any());

    var denied = com.github.klboke.kkrepo.server.security.SecurityManagementService.RepositoryAccessMode.DENIED;
    when(authorizer.repositoryBrowseModes(request, List.of(hosted))).thenReturn(Map.of(hosted.id(), denied));
    assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
        () -> service.list(hosted.name(), null, request)).getStatusCode());
    assertThrows(AssetNotFoundException.class, () -> service.list("missing", null, request));
  }

  @Test
  void hiddenAssetIsNotFoundForBothGetAndDeleteBeforeCheckingTheAction() {
    RepositoryRecord raw = repository(RepositoryFormat.RAW, RepositoryType.HOSTED);
    AssetWithBlob stored = stored(12L, raw, null, "private/file.zip");
    String id = codec.encodeAssetId(raw.name(), 12L);
    when(repositoryDao.findByName(raw.name())).thenReturn(Optional.of(raw));
    when(assetDao.findAssetWithBlobById(12L)).thenReturn(Optional.of(stored));
    when(assetDao.findAssetById(12L)).thenReturn(Optional.of(stored.asset()));
    when(authorizer.assetHiddenFromAnonymous(request, raw, "private/file.zip")).thenReturn(true);

    assertThrows(AssetNotFoundException.class, () -> service.get(id, request));
    assertThrows(AssetNotFoundException.class, () -> service.delete(id, request));

    verify(authorizer).checkAssetRepositoryAccess(request, raw, PermissionAction.READ);
    verify(authorizer).checkAssetRepositoryAccess(request, raw, PermissionAction.DELETE);
    verify(authorizer, never()).requireRepositoryAction(eq(request), eq(raw), eq("private/file.zip"), any());
    verifyNoInteractions(rawHostedService);
  }

  @Test
  void gitLfsDeletionRequiresDeletePermissionAndUsesTheFencedMetadataPath() {
    RepositoryRecord repository = repository(RepositoryFormat.GITLFS, RepositoryType.HOSTED);
    String oid = "a".repeat(64);
    var gitLfs = mock(com.github.klboke.kkrepo.server.gitlfs.GitLfsHostedService.class);
    service.setGitLfsHostedService(gitLfs);
    when(repositoryDao.findByName(repository.name())).thenReturn(Optional.of(repository));
    when(assetDao.findAssetById(12L)).thenReturn(Optional.of(stored(12L, repository, null, oid).asset()));
    when(gitLfs.deleteById(repository.id(), 12L)).thenReturn(204);
    assertEquals(204, service.delete(codec.encodeAssetId(repository.name(), 12L), request));
    verify(authorizer).requireRepositoryAction(request, repository, oid, PermissionAction.DELETE);
    verifyNoInteractions(rawHostedService);
    doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN)).when(authorizer)
        .requireRepositoryAction(request, repository, oid, PermissionAction.DELETE);
    assertThrows(ResponseStatusException.class,
        () -> service.delete(codec.encodeAssetId(repository.name(), 12L), request));
    verify(gitLfs).deleteById(repository.id(), 12L);
  }

  @Test
  void validIdCannotCrossRepositoryBoundary() {
    RepositoryRecord repository = repository(RepositoryFormat.RAW, RepositoryType.HOSTED);
    RepositoryRecord other = new RepositoryRecord(
        9L, "other", RepositoryFormat.RAW, RepositoryType.HOSTED, "raw-hosted",
        true, 1L, null, null, null, null, "ALLOW", true, Map.of());
    when(repositoryDao.findByName(repository.name())).thenReturn(Optional.of(repository));
    when(assetDao.findAssetWithBlobById(77L))
        .thenReturn(Optional.of(stored(77L, other, null, "secret.zip")));

    assertThrows(AssetNotFoundException.class,
        () -> service.get(codec.encodeAssetId(repository.name(), 77L), request));
  }

  @Test
  void componentSearchRequiresAnExistingNonGroupRepository() {
    assertThrows(InvalidSearchRequestException.class,
        () -> service.components("  ", null, request));
    assertThrows(InvalidSearchRequestException.class,
        () -> service.components(null, null, request));
    assertThrows(AssetNotFoundException.class,
        () -> service.components("missing", null, request));

    RepositoryRecord group = repository(RepositoryFormat.MAVEN2, RepositoryType.GROUP);
    when(repositoryDao.findByName(group.name())).thenReturn(Optional.of(group));
    assertThrows(InvalidSearchRequestException.class,
        () -> service.components(group.name(), null, request));
    verify(componentDao, never()).listByRepositoryId(any(Long.class));
  }

  @Test
  void componentSearchRejectsATokenFromAnotherRepository() {
    RepositoryRecord hosted = repository(RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    when(repositoryDao.findByName(hosted.name())).thenReturn(Optional.of(hosted));
    String foreign = codec.encodeContinuation(hosted.id() + 1, 5L);

    assertThrows(InvalidSearchRequestException.class,
        () -> service.components(hosted.name(), foreign, request));
  }

  @Test
  void componentSearchKeepsOnlyComponentsWithVisibleAssets() {
    RepositoryRecord hosted = repository(RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    when(repositoryDao.findByName(hosted.name())).thenReturn(Optional.of(hosted));
    when(componentDao.listByRepositoryId(hosted.id())).thenReturn(List.of(
        component(10L, hosted, "com.acme", "tool", "1.0"),
        component(11L, hosted, "com.acme", "hidden", "1.0"),
        component(12L, hosted, "com.acme", "tool", "2.0")));
    when(assetDao.listAssetsByComponent(10L)).thenReturn(List.of(asset(1L, hosted, 10L, "a/1.0/t.jar")));
    when(assetDao.listAssetsByComponent(11L)).thenReturn(List.of());
    when(assetDao.listAssetsByComponent(12L)).thenReturn(List.of(asset(2L, hosted, 12L, "a/2.0/t.jar")));

    NexusAssetManagementService.ComponentPage page =
        service.components(hosted.name(), null, request);

    assertEquals(2, page.items().size());
    assertEquals(List.of("1.0", "2.0"), page.items().stream()
        .map(NexusAssetManagementService.ComponentSummaryView::version).toList());
    assertEquals(hosted.name(), page.items().getFirst().repository());
    assertEquals(1, page.items().getFirst().assets().size());
    assertNull(page.continuationToken());
  }

  @Test
  void componentSearchPagesByComponentIdAndResumesFromTheToken() {
    RepositoryRecord hosted = repository(RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    when(repositoryDao.findByName(hosted.name())).thenReturn(Optional.of(hosted));
    List<ComponentRecord> components = new ArrayList<>();
    for (long id = 1; id <= NexusAssetManagementService.PAGE_SIZE + 1; id++) {
      components.add(component(id, hosted, "com.acme", "tool-" + id, "1.0"));
    }
    when(componentDao.listByRepositoryId(hosted.id())).thenReturn(components);
    when(assetDao.listAssetsByComponent(any(Long.class))).thenAnswer(call ->
        List.of(asset(call.<Long>getArgument(0), hosted, call.getArgument(0),
            "a/" + call.getArgument(0) + ".jar")));

    NexusAssetManagementService.ComponentPage first =
        service.components(hosted.name(), null, request);
    assertEquals(NexusAssetManagementService.PAGE_SIZE, first.items().size());
    assertNotNull(first.continuationToken());

    NexusAssetManagementService.ComponentPage second =
        service.components(hosted.name(), first.continuationToken(), request);
    assertEquals(1, second.items().size());
    assertEquals("1.0", second.items().getFirst().version());
    assertNull(second.continuationToken());
  }

  private static ComponentRecord component(
      long id, RepositoryRecord repository, String namespace, String name, String version) {
    return new ComponentRecord(
        id, repository.id(), repository.format(), namespace, name, version,
        "artifact", null, Map.of(), Instant.EPOCH);
  }

  private static AssetRecord asset(
      long id, RepositoryRecord repository, long componentId, String path) {
    return new AssetRecord(
        id, repository.id(), componentId, id + 100, repository.format(), path, null,
        path.substring(path.lastIndexOf('/') + 1), "ARTIFACT", "application/zip", 4L,
        null, Instant.EPOCH, Map.of());
  }

  private static RepositoryRecord repository(RepositoryFormat format, RepositoryType type) {
    String name = format == RepositoryFormat.RAW ? "raw-hosted" : "maven-releases";
    return new RepositoryRecord(
        7L, name, format, type, format.id() + "-" + type.name().toLowerCase(),
        true, 1L, null, null, null, null, "ALLOW", true, Map.of());
  }

  private static List<AssetWithBlob> storedRange(
      RepositoryRecord repository, long first, long last, String prefix) {
    List<AssetWithBlob> stored = new ArrayList<>();
    for (long id = first; id <= last; id++) {
      stored.add(stored(id, repository, null, prefix + id + ".zip"));
    }
    return stored;
  }

  private static AssetWithBlob stored(
      long id, RepositoryRecord repository, Long componentId, String path) {
    AssetRecord asset = new AssetRecord(
        id, repository.id(), componentId, id + 100, repository.format(), path, null,
        path.substring(path.lastIndexOf('/') + 1), "ARTIFACT", "application/zip", 4L,
        null, Instant.EPOCH, Map.of());
    AssetBlobRecord blob = new AssetBlobRecord(
        id + 100, 1L, "blob", null, path, null, "sha1", "sha256", "md5", 4L,
        "application/zip", "compat-test", "127.0.0.1", Instant.EPOCH, Instant.EPOCH, Map.of());
    return new AssetWithBlob(asset, blob);
  }

  private static RepositoryRuntime runtime(RepositoryRecord repository) {
    return new RepositoryRuntime(
        repository.id(), repository.name(), repository.format(), repository.type(),
        repository.recipeName(), true, repository.blobStoreId(), "ALLOW", null, null,
        true, null, 60, 60, true, "ATTACHMENT", List.of());
  }

  @Test
  void aComponentIsReadableOnlyWithItsRepositoryAndVisibleAssets() {
    RepositoryRecord repository = repository(RepositoryFormat.RAW, RepositoryType.HOSTED);
    AssetWithBlob stored = stored(12L, repository, 92L, "tool/tool.zip");
    ComponentRecord component = mock(ComponentRecord.class);
    when(component.id()).thenReturn(33L);
    when(component.name()).thenReturn("tool");
    when(component.repositoryId()).thenReturn(repository.id());
    when(repositoryDao.findByName(repository.name())).thenReturn(Optional.of(repository));
    when(componentDao.findById(33L)).thenReturn(Optional.of(component));
    when(assetDao.listAssetsByComponent(33L)).thenReturn(List.of(stored.asset()));
    String id = new NexusComponentIdCodec().encode(repository.name(), 33L);

    var view = service.getComponent(id, request);
    assertEquals(id, view.id());
    assertEquals("tool/tool.zip", view.assets().getFirst().path());
    verify(authorizer).requireRepositoryAction(request, repository, null, PermissionAction.READ);

    // Nothing is disclosed when the caller may not browse any asset of the component.
    when(authorizer.repositoryActionAllowed(
        eq(request), any(RepositoryRecord.class), anyString(), eq(PermissionAction.BROWSE)))
        .thenReturn(false);
    assertThrows(AssetNotFoundException.class, () -> service.getComponent(id, request));

    when(component.repositoryId()).thenReturn(repository.id() + 1);
    assertThrows(AssetNotFoundException.class, () -> service.getComponent(id, request));
    assertThrows(AssetNotFoundException.class, () -> service.getComponent("forged", request));
    assertThrows(AssetNotFoundException.class, () -> service.getComponent(
        new NexusComponentIdCodec().encode("unknown", 33L), request));
  }
}
