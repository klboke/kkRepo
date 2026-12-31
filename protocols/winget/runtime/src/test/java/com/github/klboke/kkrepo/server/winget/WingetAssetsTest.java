package com.github.klboke.kkrepo.server.winget;

import static com.github.klboke.kkrepo.protocol.winget.WingetProtocol.*;
import static com.github.klboke.kkrepo.server.winget.WingetRuntimeTest.manifest;
import static com.github.klboke.kkrepo.server.winget.WingetRuntimeTest.repo;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.server.coordination.FencedLeaseManager.Lease;
import com.github.klboke.kkrepo.auth.AccessDecisionService;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BlobReferenceDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityAuditDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.protocol.winget.WingetInstaller;
import com.github.klboke.kkrepo.protocol.winget.WingetResource;
import com.github.klboke.kkrepo.protocol.winget.WingetSearch;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.cache.NexusCacheType;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheController;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryReadPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class WingetAssetsTest {
  private final Lease lease = mock(Lease.class);
  private static final String ID = "Vendor.App";
  private static final String JSON = ID + "/1.0/manifest.json";
  private static final String MSI = ID + "/1.0/tool.msi";
  private static final byte[] PAYLOAD = {1, 2, 3, 4};

  private final RepositoryRuntime hosted = repo(1, RepositoryType.HOSTED);
  private final RepositoryRuntime remote = repo(2, RepositoryType.PROXY);
  private final RepositoryDao repositories = mock(RepositoryDao.class);
  private final ComponentDao components = mock(ComponentDao.class);
  private final AssetDao assets = mock(AssetDao.class);
  private final BlobReferenceDao blobReferences = mock(BlobReferenceDao.class);
  private final RawHostedService files = mock(RawHostedService.class);
  private final RawHostedService.PreparedFile file = mock(RawHostedService.PreparedFile.class);
  private final BlobStorage storage = mock(BlobStorage.class);
  private final RepositoryReadPolicy reads = mock(RepositoryReadPolicy.class);
  private final NexusLikeCacheController cache = mock(NexusLikeCacheController.class);
  private final AssetMetadataCache metadata = mock(AssetMetadataCache.class);
  private final BlobStorageRegistry stores = mock(BlobStorageRegistry.class);
  private final WingetAssets store = new WingetAssets(components, assets, blobReferences, repositories, files, stores,
      reads, cache, metadata);
  private final AccessDecisionService allow = (subject, permission) -> AccessDecision.allow();
  private final AuthenticatedSubject alice = new AuthenticatedSubject("default", "alice", "default", null,
      new PermissionSubject("default", "alice", Set.of(), null));
  private final ObjectNode document = manifest(ID);
  private final Map<String, ComponentRecord> versions = new LinkedHashMap<>();
  private final Map<String, Long> componentIds = new HashMap<>();
  private final Map<String, AssetRecord> paths = new LinkedHashMap<>();
  private final Map<Long, AssetBlobRecord> blobs = new HashMap<>();
  private final Map<String, byte[]> bodies = new HashMap<>();
  private long sequence;

  @BeforeEach
  void configure(@TempDir Path directory) throws Exception {
    String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(PAYLOAD));
    ((ObjectNode) document.at("/Versions/0/Installers/0")).put("InstallerSha256", sha);
    when(stores.forBlobStoreId(1)).thenReturn(storage);
    when(storage.stagingDirectory()).thenReturn(Optional.of(directory));
    when(storage.get(any(BlobReference.class))).thenAnswer(i -> Optional.ofNullable(
        bodies.get(i.<BlobReference>getArgument(0).objectKey())).map(ByteArrayInputStream::new));
    when(assets.findBlobsByIds(any())).thenReturn(blobs);
    when(blobReferences.retain(anyString(), anyLong(), anyLong())).thenReturn(true);
    when(assets.findBlobById(anyLong())).thenAnswer(i -> Optional.ofNullable(blobs.get(i.getArgument(0))));
    when(assets.findAssetByPath(anyLong(), anyString())).thenAnswer(i ->
        Optional.ofNullable(paths.get(i.getArgument(1))));
    when(assets.findAssetsByPaths(anyLong(), any())).thenCallRealMethod();
    when(assets.listAssetsByComponent(anyLong())).thenAnswer(i -> paths.values().stream()
        .filter(row -> row.componentId().equals(i.getArgument(0))).toList());
    doAnswer(i -> {
      var row = paths.values().stream().filter(a -> a.id().equals(i.getArgument(0))).findFirst().orElseThrow();
      row.attributes().putAll(i.getArgument(1));
      return null;
    }).when(assets).updateAssetAttributes(anyLong(), anyMap());
    when(components.listByName(anyLong(), eq(key(ID)))).thenAnswer(i -> List.copyOf(versions.values()));
    when(components.findByNameAndVersion(anyLong(), eq(key(ID)), anyString())).thenAnswer(i ->
        Optional.ofNullable(versions.get(i.getArgument(2))));
    when(files.putInternalWithComponent(any(), anyString(), any(), eq("application/json"),
        anyMap(), anyString(), nullable(String.class), any())).thenAnswer(i -> {
          ComponentRecord component = i.getArgument(7);
          put(component, i.getArgument(1), i.<InputStream>getArgument(2).readAllBytes(), null);
          versions.put(component.version(), new ComponentRecord(componentIds.get(component.version()),
              component.repositoryId(), component.format(), component.namespace(), component.name(),
              component.version(), component.kind(), component.coordinateHash(), component.attributes(),
              component.lastUpdatedAt()));
          return RepositoryResponse.created();
        });
    when(files.deleteInternal(any(), anyString())).thenAnswer(i -> {
      paths.remove(i.getArgument(1));
      return RepositoryResponse.noBody(204);
    });
    when(files.prepareInternalFile(any(), anyString(), any())).thenAnswer(i -> {
      assertArrayEquals(PAYLOAD, Files.readAllBytes(i.getArgument(2)));
      return file;
    });
    when(file.publish(any(), anyString(), anyString(), nullable(String.class), any(), anyString(), anyBoolean()))
        .thenAnswer(i -> {
          String path = i.getArgument(1);
          assertEquals(path, i.<String>getArgument(5));
          if (paths.containsKey(path) && !i.<Boolean>getArgument(6)) return false;
          put(i.getArgument(4), path, PAYLOAD, sha);
          return true;
        });
    for (var repository : List.of(hosted, remote)) {
      var row = mock(RepositoryRecord.class);
      when(row.id()).thenReturn(repository.id());
      when(row.name()).thenReturn(repository.name());
      when(row.format()).thenReturn(RepositoryFormat.WINGET);
      when(row.type()).thenReturn(repository.type());
      when(row.writePolicy()).thenReturn("ALLOW");
      when(row.online()).thenReturn(true);
      when(row.blobStoreId()).thenReturn(1L);
      when(row.attributes()).thenReturn(Map.of("sourceIdentifier", "fixture"));
      when(repositories.lockByName(repository.name())).thenReturn(Optional.of(row));
      when(repositories.findByName(repository.name())).thenReturn(Optional.of(row));
      when(cache.currentDurableToken(repository.id(), NexusCacheType.METADATA)).thenReturn("metadata");
      when(cache.currentDurableToken(repository.id(), NexusCacheType.CONTENT)).thenReturn("content");
    }
  }

  private void put(ComponentRecord component, String path, byte[] body, String sha) {
    long id = ++sequence;
    String name = path.substring(path.lastIndexOf('/') + 1);
    bodies.put(path, body);
    blobs.put(id, new AssetBlobRecord(id, 1, "blob://store/" + path, null, path, null, null,
        sha, null, body.length, null, null, null, null, null, Map.of()));
    long componentId = componentIds.computeIfAbsent(component.version(), ignored -> id);
    paths.put(path, new AssetRecord(id, component.repositoryId(), componentId, id,
        RepositoryFormat.WINGET, path, null, name, "winget", null,
        (long) body.length, null, null, new LinkedHashMap<>()));
  }

  private WingetHostedService publisher(AccessDecisionService access) {
    return publisher(access, new WingetAuthentication(hosted.name(), "api://example", "packages.read"));
  }

  private WingetHostedService publisher(AccessDecisionService access, WingetAuthentication auth) {
    var tx = mock(PlatformTransactionManager.class);
    when(tx.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    return new WingetHostedService(repositories, store, access, tx, mock(SecurityAuditDao.class), auth);
  }

  private void addVersion() {
    document.withArray("Versions").add(((ObjectNode) document.at("/Versions/0")).deepCopy()
        .put("PackageVersion", "2.0"));
  }

  @Test
  void replacingExistingVersionsPersistsSearchFieldsAndOrder() {
    addVersion();
    store.replace(hosted, ID, null, document, "alice", null);
    var firstId = versions.get("1.0").id();
    var secondId = versions.get("2.0").id();
    var changed = document.deepCopy();
    var items = changed.withArray("Versions");
    items.add(items.remove(0));
    var locale = (ObjectNode) items.at("/1/DefaultLocale");
    locale.put("PackageName", "Replacement").putArray("Tags").add("updated");
    store.replace(hosted, ID, document, changed, "alice", null);
    verify(components).updateAttributes(eq(firstId), argThat(fields ->
        fields.get("position").equals(1) && fields.get("packageName").equals("Replacement")
            && fields.get("keywords").toString().contains("updated")
            && fields.get("fieldKeywords").toString().contains("|Tag=updated|")
            && fields.get("projection").toString().contains("Replacement")), any());
    verify(components).updateAttributes(eq(secondId), argThat(fields -> fields.get("position").equals(0)), any());
  }

  @Test
  void fieldSpecificCandidatesAvoidCrossFieldHitsAndKeepOlderRows() {
    store.replace(hosted, ID, null, document, "alice", null);
    var row = versions.get("1.0");
    when(components.listCleanupPage(1, null, Integer.MAX_VALUE)).thenReturn(List.of(row));
    when(components.listCandidateNames(eq(1L), isNull(), nullable(String.class), anyList(), anyBoolean(), eq(2)))
        .thenCallRealMethod();
    var tag = new ComponentDao.CandidateWord("msi", "|Tag=msi|");
    var installer = new ComponentDao.CandidateWord("msi", "|HasInstallerType=msi|");
    var both = List.of(tag, installer);
    assertTrue(components.listCandidateNames(1, null, null, both, false, 2).isEmpty());
    assertEquals(List.of(key(ID)), components.listCandidateNames(1, null, "vendor.", both, true, 2));
    row.attributes().remove("fieldKeywords");
    assertEquals(List.of(key(ID)), components.listCandidateNames(1, null, null, both, false, 2));
    row.attributes().remove("keywords");
    assertEquals(List.of(key(ID)), components.listCandidateNames(1, null, null, both, false, 2));
  }

  @Test
  void familiesKeepEveryVersionAcrossBatchBoundariesAndPreserveDeclaredOrder() {
    assertEquals("fixture", store.sourceIdentifier(hosted));
    when(metadata.currentRepositoryVersion(1)).thenReturn(7L);
    assertEquals("metadata:7", store.generation(hosted));
    addVersion();
    store.replace(hosted, ID, null, document, "alice", null);
    assertEquals(Set.of(JSON, ID + "/2.0/manifest.json"), paths.keySet());
    var first = versions.get("1.0");
    var second = versions.get("2.0");
    assertEquals("vendor.app", first.name());
    assertTrue(first.attributes().get("keywords").toString().contains("example"));
    assertFalse(first.attributes().get("projection").toString().contains("InstallerUrl"));
    when(components.listByName(1, key(ID))).thenReturn(List.of(second, first));
    var words = List.of(new ComponentDao.CandidateWord("example", null));
    when(components.listCandidateNames(1, null, null, words, false, 2)).thenReturn(List.of(key(ID)));
    when(components.listByNames(1, List.of(key(ID)), 2)).thenReturn(List.of(first, second));
    var terms = new WingetSearch.Candidates(null, List.of(new WingetSearch.Word("example", null)), false);
    var filter = new WingetAssets.Filter("metadata:7", terms);
    var page = store.scan(1, "", null, false, 1, filter);
    assertEquals(1, page.size());
    assertEquals(2, page.getFirst().data().at("/Summary/Versions").size());
    assertEquals("1.0", page.getFirst().data().at("/Summary/Versions/0/PackageVersion").asText());
    assertEquals(page, store.scan(1, "", null, false, 1, filter));
    verify(components).listCandidateNames(1, null, null, words, false, 2);
    verify(components).listByNames(1, List.of(key(ID)), 2);
    assertTrue(store.scan(1, "", null, false, 1,
        new WingetAssets.Filter("metadata:7",
            new WingetSearch.Candidates(null, List.of(new WingetSearch.Word("absent", null)), false))).isEmpty());
    assertFalse(store.scan(1, "", null, false, 1, new WingetAssets.Filter("metadata:8", terms)).isEmpty());
    verify(components, times(2)).listCandidateNames(1, null, null, words, false, 2);
    assertFalse(store.scan(1, "", key(ID), true, 1, null).getFirst().data().has("Summary"));
    assertEquals(document, store.document(1, ID, null, false));
    verifyNoInteractions(reads);
    assertEquals("2.0", store.document(1, ID, "2.0", true).at("/Versions/0/PackageVersion").asText());
    verify(reads).beforeReadFromRepository(2L, 2L, 1L);
    store.replace(hosted, ID, document, document.deepCopy(), "alice", null);
    assertEquals(2, sequence);
    bodies.remove(JSON);
    assertEquals(502, assertThrows(Failure.class, () -> store.document(1, ID, "1.0", true)).status);
    blobs.clear();
    assertEquals(503, assertThrows(Failure.class, () -> store.document(1, ID, null, true)).status);
  }

  @Test
  void creatingTheFirstVersionRetiresThePackagePlaceholderAndDeletingTheLastRemovesTheManifest() {
    var empty = object().put("PackageIdentifier", ID);
    empty.putArray("Versions");
    store.replace(hosted, ID, null, empty, "alice", null);
    assertEquals(Set.of(ID + "/package.json"), paths.keySet());
    store.replace(hosted, ID, empty, document, "alice", null);
    assertEquals(Set.of(JSON), paths.keySet());
    store.replace(hosted, ID, document, null, "alice", null);
    assertTrue(paths.isEmpty());
    assertNull(store.document(1, ID, null, true));
  }

  @Test
  void uploadRequiresMatchingDigestsAndFileGrantsAndKeepsOnlyReferencedBytes() throws Exception {
    var input = new MockMultipartFile("winget.installer", PAYLOAD);
    var bad = new MockMultipartFile("winget.installer", new byte[] { 0 });
    var publisher = publisher(allow);
    assertEquals(400, assertThrows(Failure.class, () ->
        publisher.upload(hosted, document, List.of(bad), alice, null)).status);
    assertEquals(400, assertThrows(Failure.class, () ->
        publisher.upload(hosted, document, List.of(input, input), alice, null)).status);
    var denied = publisher((subject, permission) -> permission.pathPattern().equals(MSI)
        ? AccessDecision.deny("file denied") : AccessDecision.allow());
    assertEquals(403, assertThrows(Failure.class, () ->
        denied.upload(hosted, document, List.of(input), alice, null)).status);
    assertTrue(paths.isEmpty());
    verify(file).close();
    assertEquals(List.of(JSON, MSI), publisher.upload(hosted, document, List.of(input), alice, null));
    assertEquals(paths.get(JSON).componentId(), paths.get(MSI).componentId());
    assertEquals(409, assertThrows(Failure.class, () ->
        store.attach(hosted, MSI, file, "alice", null, false)).status);
    verify(file, times(2)).close();
    var original = store.document(1, ID, null, false);
    var edit = original.deepCopy();
    ((ObjectNode) edit.at("/Versions/0/DefaultLocale")).put("PackageName", "New name");
    store.replace(hosted, ID, original, edit, "alice", null);
    assertTrue(paths.containsKey(MSI));
    var changed = edit.deepCopy();
    ((ObjectNode) changed.at("/Versions/0/Installers/0")).put("InstallerSha256", "b".repeat(64));
    store.replace(hosted, ID, edit, changed, "alice", null);
    assertEquals(Set.of(JSON), paths.keySet());
  }

  @Test
  void changingTheSetOfArchitecturesRebindsTheSameBlobInBothDirections() throws Exception {
    var publisher = publisher(allow);
    publisher.upload(hosted, document, List.of(new MockMultipartFile("winget.installer", PAYLOAD)), alice, null);
    Long original = paths.get(MSI).assetBlobId();
    when(files.linkInternalBlobWithComponentAtBrowsePath(eq(hosted), anyString(), eq(blobs.get(original)),
        nullable(String.class), eq("alice"), isNull(), any(), anyString())).thenAnswer(i -> {
          String path = i.getArgument(1);
          assertEquals(path, i.<String>getArgument(7));
          assertTrue(paths.values().stream().anyMatch(asset -> original.equals(asset.assetBlobId())));
          ComponentRecord component = i.getArgument(6);
          paths.put(path, new AssetRecord(++sequence, hosted.id(), component.id(), original,
              RepositoryFormat.WINGET, path, null, path.substring(path.lastIndexOf('/') + 1),
              "winget", null, (long) PAYLOAD.length, null, null, new LinkedHashMap<>()));
          return RepositoryResponse.created();
        });
    var both = document.deepCopy();
    var arm = ((ObjectNode) both.at("/Versions/0/Installers/0")).deepCopy()
        .put("Architecture", "arm64").put("InstallerUrl", "https://upstream.example/arm64/tool.msi")
        .put("InstallerSha256", "b".repeat(64));
    ((ObjectNode) both.at("/Versions/0")).withArray("Installers").add(arm);
    store.replace(hosted, ID, document, both, "alice", null);
    var entries = WingetInstaller.files(both);
    String prefixed = entries.getFirst().path();
    assertEquals(Set.of(JSON, prefixed), paths.keySet());
    assertEquals(original, paths.get(prefixed).assetBlobId());
    put(versions.get("1.0"), entries.getLast().path(), new byte[] {5}, entries.getLast().sha256());
    store.replace(hosted, ID, both, document, "alice", null);
    assertEquals(Set.of(JSON, MSI), paths.keySet());
    assertEquals(original, paths.get(MSI).assetBlobId());
  }

  @Test
  void swapsProtectBothBlobsBeforeReplacingEitherDestination() {
    var first = (ObjectNode) document.at("/Versions/0/Installers/0");
    var second = first.deepCopy().put("Architecture", "arm64").put("InstallerSha256", "b".repeat(64))
        .put("InstallerUrl", "https://upstream.example/dist/other.msi");
    ((ObjectNode) document.at("/Versions/0")).withArray("Installers").add(second);
    store.replace(hosted, ID, null, document, "alice", null);
    var component = versions.get("1.0");
    String other = ID + "/1.0/other.msi";
    put(component, MSI, PAYLOAD, first.get("InstallerSha256").asText());
    put(component, other, new byte[] {5}, second.get("InstallerSha256").asText());
    var a = blobs.get(paths.get(MSI).assetBlobId());
    var b = blobs.get(paths.get(other).assetBlobId());
    var swap = document.deepCopy();
    ((ObjectNode) swap.at("/Versions/0/Installers/0")).set("InstallerUrl", second.get("InstallerUrl"));
    ((ObjectNode) swap.at("/Versions/0/Installers/1")).set("InstallerUrl", first.get("InstallerUrl"));
    store.replace(hosted, ID, document, swap, "alice", null);

    var order = inOrder(blobReferences, files);
    order.verify(blobReferences).retain("winget-rebind", component.id(), a.id());
    order.verify(blobReferences).retain("winget-rebind", component.id(), b.id());
    order.verify(files).linkInternalBlobWithComponentAtBrowsePath(
        hosted, other, a, a.contentType(), "alice", null, component, other);
    order.verify(files).linkInternalBlobWithComponentAtBrowsePath(
        hosted, MSI, b, b.contentType(), "alice", null, component, MSI);
    order.verify(blobReferences).release("winget-rebind", component.id(), a.id());
    order.verify(blobReferences).release("winget-rebind", component.id(), b.id());
    verify(files, never()).deleteInternal(any(), anyString());
  }

  @Test
  void aRetiredSourceStopsTheRenameBeforeAnyPathChanges() throws Exception {
    publisher(allow).upload(hosted, document, List.of(new MockMultipartFile("winget.installer", PAYLOAD)), alice, null);
    var next = document.deepCopy();
    ((ObjectNode) next.at("/Versions/0/Installers/0")).put("InstallerUrl", "https://upstream.example/new.msi");
    when(blobReferences.retain(anyString(), anyLong(), anyLong())).thenReturn(false);
    clearInvocations(files);
    assertEquals(409, assertThrows(Failure.class, () ->
        store.replace(hosted, ID, document, next, "alice", null)).status);
    verifyNoInteractions(files);
    assertEquals(Set.of(MSI, JSON), paths.keySet());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aSharedFileKeepsEachInstallerOriginAfterRoundTripAndReordering(boolean entra) throws Exception {
    var auth = new WingetAuthentication(entra ? hosted.name() : "", "api://example", "packages.read");
    var publisher = publisher(allow, auth);
    var x64 = (ObjectNode) document.at("/Versions/0/Installers/0");
    var arm = x64.deepCopy().put("Architecture", "arm64")
        .put("InstallerUrl", "https://upstream.example/arm64/tool.msi");
    ((ObjectNode) document.at("/Versions/0")).withArray("Installers").add(arm);
    publisher.upload(hosted, document, List.of(new MockMultipartFile("winget.installer", PAYLOAD)), alice, null);
    var registry = mock(RepositoryRuntimeRegistry.class);
    when(registry.resolveFreshById(hosted.id())).thenReturn(Optional.of(hosted));
    var service = new WingetService(registry, store, publisher, null, allow, null, null,
        new WingetInstallerMirrors(repositories, "", "", auth), auth);
    String base = "https://packages.example/repository/" + hosted.name();
    String path = "packageManifests/" + ID;
    var response = (ObjectNode) service.manifest(hosted, alice, ID, null, null, base).get("Data");
    var items = ((ObjectNode) response.at("/Versions/0")).withArray("Installers");
    assertEquals(items.get(0).get("InstallerUrl"), items.get(1).get("InstallerUrl"));
    assertEquals(entra, items.get(0).has("Authentication"));
    assertNotEquals(items.get(0).get("InstallerIdentifier"), items.get(1).get("InstallerIdentifier"));
    publisher.write(hosted, WingetResource.parse(path), path, response.deepCopy(), alice, null);
    assertEquals(document, store.document(1, ID, null, false));
    items.add(items.remove(0));
    publisher.write(hosted, WingetResource.parse(path), path, response, alice, null);
    assertNotNull(paths.remove(MSI));
    var external = service.manifest(hosted, alice, ID, null, null, base).at("/Data/Versions/0/Installers");
    assertEquals(arm, external.get(0));
    assertEquals(x64, external.get(1));
  }

  @Test
  void roundTripRetainsThePublisherUrlAndLocalFileButRespectsExternalAuthentication() throws Exception {
    var publisher = publisher(allow);
    publisher.upload(hosted, document, List.of(new MockMultipartFile("winget.installer", PAYLOAD)), alice, null);
    var registry = mock(RepositoryRuntimeRegistry.class);
    when(registry.resolveFreshById(hosted.id())).thenReturn(Optional.of(hosted));
    var auth = new WingetAuthentication(hosted.name(), "api://example", "packages.read");
    var service = new WingetService(registry, store, publisher, null, allow, null, null,
        new WingetInstallerMirrors(repositories, "", "", auth), auth);
    String base = "https://packages.example/context/repository/" + hosted.name();
    var response = (ObjectNode) service.manifest(hosted, alice, ID, null, null, base).get("Data");
    var item = (ObjectNode) response.at("/Versions/0/Installers/0");
    assertEquals(base + "/" + MSI, item.path("InstallerUrl").asText());
    assertEquals("microsoftEntraId", item.at("/Authentication/AuthenticationType").asText());
    String path = "packageManifests/" + ID;
    Long original = paths.get(MSI).assetBlobId();
    publisher.write(hosted, WingetResource.parse(path), path, response.deepCopy(), alice, null);
    assertEquals(document, store.document(1, ID, null, false));
    assertEquals(original, paths.get(MSI).assetBlobId());
    item.put("InstallerUrl", "https://publisher.example/private/tool.msi");
    publisher.write(hosted, WingetResource.parse(path), path, response, alice, null);
    assertEquals(response, store.document(1, ID, null, false));
    assertFalse(paths.containsKey(MSI));
  }

  @Test
  void oldBytesAtTheSamePathCannotBackANewManifest() throws Exception {
    var publisher = publisher(allow);
    publisher.upload(hosted, document, List.of(new MockMultipartFile("winget.installer", PAYLOAD)), alice, null);
    var next = manifest(ID);
    assertTrue(store.availableInstallers(hosted, WingetInstaller.files(next)).isEmpty());
    paths.remove(JSON);
    store.replace(hosted, ID, null, next, "alice", null);
    assertEquals(Set.of(JSON), paths.keySet());
    assertTrue(store.availableInstallers(hosted, WingetInstaller.files(next)).isEmpty());
  }

  @Test
  void hotManifestBytesStillRequirePolicyAndCannotLeakRewritesAcrossRequests() throws Exception {
    var batch = new WingetAssets.Cached(document, "v1", 60, Long.MAX_VALUE);
    store.publish(lease, remote, "metadata", ID, null, null, "all", batch);
    var response = store.cached(2, ID, null, null, "all").data();
    ((ObjectNode) response.at("/Versions/0/Installers/0")).put("InstallerUrl", "https://local/rewritten");
    assertEquals(document, store.currentVersion(remote, ID, "1.0"));
    verify(storage, never()).get(any(BlobReference.class));
    verify(reads, times(2)).beforeReadFromRepository(anyLong(), anyLong(), anyLong());
    paths.get(JSON).attributes().put("batch", "new");
    assertEquals(document, store.currentVersion(remote, ID, "1.0"));
    assertEquals(document, store.currentVersion(remote, ID, "1.0"));
    verify(storage).get(any(BlobReference.class));
    paths.remove(JSON);
    assertNull(store.currentVersion(remote, ID, "1.0"));
  }

  @Test
  void lostLeaseCannotPublishEvenIfGenerationStillMatches() {
    doThrow(new Failure(503, "lease lost")).when(lease).assertHeld();
    var batch = new WingetAssets.Cached(document, null, 60, Long.MAX_VALUE);
    assertEquals(503, assertThrows(Failure.class,
        () -> store.publish(lease, remote, "metadata", ID, null, null, "all", batch)).status);
    assertTrue(paths.isEmpty());
  }

  @Test
  void proxyAcceptsOnlyACompleteBatchAndSeparatesMarketResponses() {
    addVersion();
    var batch = new WingetAssets.Cached(document, "v1", 60, System.currentTimeMillis() + 60000);
    assertNull(store.cached(2, ID, null, null, "all"));
    store.publish(lease, remote, "obsolete", ID, null, null, "all", batch);
    assertTrue(paths.isEmpty());
    store.publish(lease, remote, "metadata", ID, null, null, "all", batch);
    assertEquals(batch, store.cached(2, ID, null, null, "all"));
    assertNull(store.cached(2, ID, "1.0", null, "all"));
    assertNull(store.cached(2, ID, null, null, "different"));
    assertNull(store.cached(2, ID, null, "US", "all"));
    store.publish(lease, remote, "metadata", ID, null, "US", "market", batch);
    assertEquals(batch, store.cached(2, ID, null, "US", "market"));
    assertEquals(4, paths.size());
    paths.get(JSON).attributes().put("batch", "other-batch");
    assertNull(store.cached(2, ID, null, null, "all"));
    store.publish(lease, remote, "metadata", ID, null, null, "all", new WingetAssets.Cached(null, null, 0, 0));
    assertEquals(2, paths.size());
    assertEquals(batch, store.cached(2, ID, null, "US", "market"));
  }

  @Test
  void proxyMarketUsesOnlyMatchingCurrentVersionsAndTheirOriginalFileNames() {
    var us = (ObjectNode) document.at("/Versions/0/Installers/0");
    us.putObject("Markets").putArray("AllowedMarkets").add("US");
    addVersion(); // The same US file also appears without a sibling in version 2.0.
    var projected = document.deepCopy();
    var gb = us.deepCopy().put("InstallerUrl", "https://upstream.example/gb/tool.msi")
        .put("InstallerSha256", "a".repeat(64));
    gb.putObject("Markets").putArray("AllowedMarkets").add("GB");
    ((ObjectNode) document.at("/Versions/0")).withArray("Installers").add(gb);
    var selected = WingetInstaller.files(projected);
    assertTrue(store.marketInstallers(remote, selected).isEmpty());
    store.publish(lease, remote, "metadata", ID, null, null, "all",
        new WingetAssets.Cached(document, null, 60, Long.MAX_VALUE));
    var registry = mock(RepositoryRuntimeRegistry.class);
    var group = repo(3, RepositoryType.GROUP, remote);
    var proxy = mock(WingetProxyService.class);
    var auth = new WingetAuthentication(group.name(), "api://example", "packages.read");
    var service = new WingetService(registry, store, null, proxy, allow, null, null,
        new WingetInstallerMirrors(repositories, "", "", auth), auth);
    when(registry.resolveFreshById(remote.id())).thenReturn(Optional.of(remote));
    when(registry.resolveFreshById(group.id())).thenReturn(Optional.of(group));
    when(proxy.manifest(remote, "metadata", ID, null, "US")).thenAnswer(i -> projected.deepCopy());
    String hash = us.get("InstallerSha256").asText();
    for (var entry : List.of(remote, group)) {
      String base = "https://repo.example/repository/" + entry.name();
      String suffix = entry.isGroup() ? "?sha256=" + hash : "";
      var result = service.manifest(entry, alice, ID, null, "US", base);
      var first = result.at("/Data/Versions/0/Installers");
      assertEquals(1, first.size());
      assertEquals(base + "/" + ID + "/1.0/" + hash + "-tool.msi" + suffix, first.at("/0/InstallerUrl").asText());
      assertEquals(entry.isGroup(), first.get(0).has("Authentication"));
      assertEquals(base + "/" + ID + "/2.0/tool.msi" + suffix,
          result.at("/Data/Versions/1/Installers/0/InstallerUrl").asText());
    }
    var different = projected.deepCopy();
    ((ObjectNode) different.at("/Versions/0/Installers/0")).put("InstallerUrl", gb.get("InstallerUrl").asText());
    ((ObjectNode) different.at("/Versions/1/Installers/0")).put("InstallerSha256", "a".repeat(64));
    assertTrue(store.marketInstallers(remote, WingetInstaller.files(different)).isEmpty());
    paths.get(JSON).attributes().put("expires", 0L);
    assertEquals(List.of(selected.getLast()), store.marketInstallers(remote, selected));
    paths.get(ID + "/2.0/manifest.json").attributes().put("generation", "obsolete");
    assertTrue(store.marketInstallers(remote, selected).isEmpty());
    assertEquals(document, store.document(2, ID, null, false));
  }

  @Test
  void proxyInstallerRechecksTheBindingAndContentGenerationBeforePublication() throws Exception {
    var batch = new WingetAssets.Cached(document, null, 60, System.currentTimeMillis() + 60000);
    var entry = WingetInstaller.files(document).getFirst();
    assertNull(store.currentVersion(remote, ID, "1.0"));
    store.publish(lease, remote, "metadata", ID, null, null, "all", batch);
    assertEquals(document, store.currentVersion(remote, ID, "1.0"));
    assertEquals(List.of(entry), store.availableInstallers(remote, List.of(entry)));
    var disabled = spy(remote);
    when(disabled.metadataMaxAgeMinutesOrDefault()).thenReturn(0);
    assertNull(store.currentVersion(disabled, ID, "1.0"));
    assertEquals(409, assertThrows(Failure.class, () -> store.cacheFile(lease, remote, "old", entry, file, 60)).status);
    var replaced = WingetInstaller.files(manifest(ID)).getFirst();
    assertEquals(409, assertThrows(Failure.class, () -> store.cacheFile(lease, remote, "content", replaced, file, 60)).status);
    var http = mock(HttpRemoteFetcher.class);
    var proxy = new WingetProxyService(http, store, null, null, null, WingetRuntimeTest.fills());
    when(files.getInternalVerified(eq(remote), eq(MSI), anyBoolean(), eq(entry.sha256()))).thenReturn(RepositoryResponse.noBody(200));
    when(http.fetch(any())).thenReturn(
        response(new byte[] { 5 }, "max-age=30"), response(PAYLOAD, "no-store"),
        response(PAYLOAD, "private"), response(PAYLOAD, "max-age=30"));
    assertEquals(502, assertThrows(Failure.class, () -> proxy.installer(remote, entry, false)).status);
    assertEquals(200, proxy.installer(remote, entry, true).status());
    var ephemeral = proxy.installer(remote, entry, false);
    assertEquals("no-store", ephemeral.headers().get("Cache-Control"));
    try (InputStream body = ephemeral.body()) {
      assertArrayEquals(PAYLOAD, body.readAllBytes());
    }
    verifyNoInteractions(file);
    assertEquals(200, proxy.installer(remote, entry, false).status());
    assertTrue(store.freshFile(remote, entry, "content"));
    assertFalse(store.freshFile(remote, entry, "old"));
    assertFalse(store.freshFile(remote, replaced, "content"));
    store.cacheFile(lease, remote, "content", entry, file, 60);
    assertEquals(200, proxy.installer(remote, entry, true).status());
    verify(file).publish(eq(remote), eq(MSI), eq("proxy"), isNull(), any(), eq(MSI), eq(true));
    verify(http, times(4)).fetch(any());
    paths.get(MSI).attributes().put("expires", 0);
    assertFalse(store.freshFile(remote, entry, "content"));
    paths.get(JSON).attributes().put("expires", 0);
    assertNull(store.currentVersion(remote, ID, "1.0"));
    assertTrue(store.availableInstallers(remote, List.of(entry)).isEmpty());
  }

  private static HttpRemoteFetcher.Result response(byte[] content, String cacheControl) {
    return new HttpRemoteFetcher.Result(200, Map.of("Cache-Control", cacheControl), new ByteArrayInputStream(content));
  }

  @Test
  void marketSelectionPreservesTheUploadedFileNameAndEntryAuthentication() throws Exception {
    var publisher = publisher(allow);
    var x64 = (ObjectNode) document.at("/Versions/0/Installers/0");
    x64.putObject("Markets").putArray("AllowedMarkets").add("US");
    String otherUrl = "https://upstream.example/arm64/tool.msi";
    var arm = x64.deepCopy().put("Architecture", "arm64").put("InstallerUrl", otherUrl)
        .put("InstallerSha256", "b".repeat(64));
    arm.putObject("Markets").putArray("AllowedMarkets").add("GB");
    ((ObjectNode) document.at("/Versions/0")).withArray("Installers").add(arm);
    String path = ID + "/1.0/" + x64.get("InstallerSha256").asText() + "-tool.msi";
    assertEquals(List.of(JSON, path), publisher.upload(hosted, document,
        List.of(new MockMultipartFile("winget.installer", PAYLOAD)), alice, null));
    var group = repo(3, RepositoryType.GROUP, hosted);
    var registry = mock(RepositoryRuntimeRegistry.class);
    var auth = new WingetAuthentication(group.name(), "api://example", "packages.read");
    var service = new WingetService(registry, store, publisher, null, allow, null, null,
        new WingetInstallerMirrors(repositories, "", "", auth), auth);
    String digest = x64.get("InstallerSha256").asText();
    when(files.getInternalVerified(hosted, path, false, digest)).thenReturn(RepositoryResponse.noBody(200));
    for (var entry : List.of(hosted, group)) {
      when(registry.resolveFreshById(entry.id())).thenReturn(Optional.of(entry));
      String base = "https://packages.example/repository/" + entry.name();
      var us = service.manifest(entry, alice, ID, "1.0", "US", base).at("/Data/Versions/0/Installers");
      assertEquals(1, us.size());
      assertEquals(base + "/" + path + (entry.isGroup() ? "?sha256=" + digest : ""),
          us.get(0).get("InstallerUrl").asText());
      assertEquals(entry.isGroup(), us.get(0).has("Authentication"));
      assertEquals(200, service.file(entry, alice, path, false).status());
      var gb = service.manifest(entry, alice, ID, null, "GB", base).at("/Data/Versions/0/Installers");
      assertEquals(1, gb.size());
      assertEquals(otherUrl, gb.get(0).get("InstallerUrl").asText());
      assertFalse(gb.get(0).has("Authentication"));
      assertNull(service.manifest(entry, alice, ID, null, "FR", base));
    }
    assertEquals(document, store.document(1, ID, null, false));
  }

  @Test
  void groupAdvertisesAuthenticationOnLocalDownloadsAndChecksManifestReadPermission() throws Exception {
    var publisher = publisher(allow);
    publisher.upload(hosted, document, List.of(new MockMultipartFile("winget.installer", PAYLOAD)), alice, null);
    var registry = mock(RepositoryRuntimeRegistry.class);
    var group = repo(3, RepositoryType.GROUP, hosted);
    when(registry.resolveFreshById(group.id())).thenReturn(Optional.of(group));
    var auth = new WingetAuthentication(group.name(), "api://example", "packages.read");
    var mirrors = new WingetInstallerMirrors(repositories, "", "", auth);
    var service = new WingetService(registry, store, publisher, null, allow, null, null, mirrors, auth);
    String base = "https://packages.example/repository/" + group.name();
    var result = service.manifest(group, alice, ID, "1.0", null, base).at("/Data/Versions/0/Installers/0");
    String digest = result.path("InstallerSha256").asText();
    assertEquals(base + "/" + MSI + "?sha256=" + digest, result.get("InstallerUrl").asText());
    assertEquals("microsoftEntraId", result.at("/Authentication/AuthenticationType").asText());
    assertFalse(publisher.manifest(1, ID, null, null).at("/Versions/0/Installers/0").has("Authentication"));
    when(files.getInternalVerified(hosted, MSI, false, digest)).thenReturn(RepositoryResponse.noBody(200));
    when(files.getInternal(hosted, JSON, true)).thenReturn(RepositoryResponse.noBody(200));
    assertEquals(200, service.file(group, alice, MSI, false).status());
    assertEquals(200, service.file(group, alice, JSON, true).status());
    verify(files).getInternalVerified(hosted, MSI, false, digest);
    verify(files).getInternal(hosted, JSON, true);
    var denied = new WingetService(registry, store, publisher, null,
        (subject, permission) -> AccessDecision.deny("private"), null, null, mirrors, auth);
    assertEquals(403, assertThrows(Failure.class, () -> denied.file(group, alice, MSI, true)).status);
    for (String path : List.of("bad", ID + "/other", ID + "/1.0/bad", ID + "/1.0/other.exe")) {
      assertEquals(404, assertThrows(Failure.class, () -> service.file(group, alice, path, false)).status);
    }
    assertEquals(404, assertThrows(Failure.class, () -> publisher.read(1,
        WingetResource.parse("packages/vendor.app"))).status);
  }
}
