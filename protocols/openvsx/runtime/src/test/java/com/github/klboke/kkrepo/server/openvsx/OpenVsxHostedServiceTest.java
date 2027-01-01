package com.github.klboke.kkrepo.server.openvsx;

import static com.github.klboke.kkrepo.server.openvsx.OpenVsxTestFixtures.component;
import static com.github.klboke.kkrepo.server.openvsx.OpenVsxTestFixtures.hosted;
import static com.github.klboke.kkrepo.server.openvsx.OpenVsxTestFixtures.path;
import static com.github.klboke.kkrepo.server.openvsx.OpenVsxTestFixtures.proxy;
import static com.github.klboke.kkrepo.server.openvsx.OpenVsxTestFixtures.query;
import static com.github.klboke.kkrepo.server.openvsx.OpenVsxTestFixtures.runtime;
import static com.github.klboke.kkrepo.server.openvsx.OpenVsxTestFixtures.vsix;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.protocol.openvsx.OpenVsxPath;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.openvsx.OpenVsxProtocolHandler;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletRequest;

class OpenVsxHostedServiceTest {
  private static final String BASE = "https://repo.test";
  private static final String REPOSITORY = "demo";
  private static final String PACKAGE_JSON =
      "{\"publisher\":\"acme\",\"name\":\"demo\",\"version\":\"1.2.3\"}";

  private final ComponentDao components = mock(ComponentDao.class);
  private final OpenVsxAssetSupport assets = mock(OpenVsxAssetSupport.class);
  private final ObjectMapper objectMapper = new ObjectMapper();
  private final OpenVsxMetadata metadata = new OpenVsxMetadata(objectMapper);
  private final OpenVsxVsixInspector inspector = new OpenVsxVsixInspector(objectMapper);
  private final OpenVsxHostedService service =
      new OpenVsxHostedService(components, assets, inspector, metadata, 1024 * 1024);
  private final RepositoryRuntime hosted = hosted(1L, REPOSITORY);

  @Test
  void rootAndRegistryVersionAreServedForGetAndHead() throws Exception {
    RepositoryResponse root =
        service.get(hosted, path(OpenVsxPath.Kind.ROOT), query(), BASE, REPOSITORY, false);
    assertEquals(200, root.status());
    assertEquals("text/plain", root.contentType());
    assertTrue(new String(root.body().readAllBytes(), StandardCharsets.UTF_8)
        .contains("Open VSX repository"));

    RepositoryResponse head =
        service.get(hosted, path(OpenVsxPath.Kind.ROOT), query(), BASE, REPOSITORY, true);
    assertEquals(200, head.status());
    assertFalse(head.hasBody());

    RepositoryResponse registry = service.get(
        hosted, path(OpenVsxPath.Kind.REGISTRY_VERSION), query(), BASE, REPOSITORY, false);
    Map<?, ?> json = objectMapper.readValue(registry.body(), Map.class);
    assertEquals("kkrepo-openvsx-1", json.get("version"));
    assertEquals(1024 * 1024, ((Number) json.get("maxExtensionSize")).intValue());
  }

  @Test
  void namespaceListsOnlyMatchingHostedExtensions() throws Exception {
    when(components.listByRepositoryId(1L)).thenReturn(List.of(
        component("acme", "demo", "1.2.0"),
        component("other", "tool", "1.0.0")));

    RepositoryResponse response = service.get(
        hosted, path(OpenVsxPath.Kind.NAMESPACE, "acme", null), query(), BASE, REPOSITORY, false);

    Map<?, ?> json = objectMapper.readValue(response.body(), Map.class);
    assertEquals("acme", json.get("name"));
    // A hosted publication carries no namespace-ownership evidence.
    assertEquals(false, json.get("verified"));
    assertTrue(((Map<?, ?>) json.get("extensions")).containsKey("demo"));
    assertFalse(((Map<?, ?>) json.get("extensions")).containsKey("tool"));
  }

  @Test
  void extensionMetadataSelectsTheLatestVersion() throws Exception {
    when(components.listByName(1L, "demo")).thenReturn(List.of(
        component("acme", "demo", "1.0.0"),
        component("acme", "demo", "1.2.0")));

    RepositoryResponse response = service.get(
        hosted, path(OpenVsxPath.Kind.EXTENSION, "acme", "demo"), query(), BASE, REPOSITORY, false);

    Map<?, ?> json = objectMapper.readValue(response.body(), Map.class);
    assertEquals("1.2.0", json.get("version"));
    assertEquals(2, ((Map<?, ?>) json.get("allVersions")).size());
  }

  @Test
  void extensionVersionAndVersionsListingResolveTheRequestedView() throws Exception {
    when(components.listByName(1L, "demo")).thenReturn(List.of(
        component("acme", "demo", "1.0.0"),
        component("acme", "demo", "1.2.0")));

    RepositoryResponse version = service.get(hosted,
        path(OpenVsxPath.Kind.EXTENSION_VERSION, "acme", "demo", "1.0.0", null, null, null),
        query(), BASE, REPOSITORY, false);
    assertEquals("1.0.0", objectMapper.readValue(version.body(), Map.class).get("version"));

    RepositoryResponse versions = service.get(hosted,
        path(OpenVsxPath.Kind.EXTENSION_VERSIONS, "acme", "demo"), query(), BASE, REPOSITORY,
        false);
    Map<?, ?> json = objectMapper.readValue(versions.body(), Map.class);
    assertEquals(2, json.get("totalSize"));
    assertEquals(2, ((Map<?, ?>) json.get("versions")).size());

    RepositoryResponse references = service.get(hosted,
        path(OpenVsxPath.Kind.VERSION_REFERENCES, "acme", "demo"), query(), BASE, REPOSITORY,
        false);
    assertEquals(2, objectMapper.readValue(references.body(), Map.class).get("totalSize"));
  }

  @Test
  void missingExtensionOrVersionIsNotFound() {
    when(components.listByName(1L, "demo")).thenReturn(List.of());

    assertThrows(RepositoryExceptions.NotFoundException.class, () -> service.get(
        hosted, path(OpenVsxPath.Kind.EXTENSION, "acme", "demo"), query(), BASE, REPOSITORY,
        false));
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> service.get(hosted,
        path(OpenVsxPath.Kind.EXTENSION_VERSION, "acme", "demo", "9.9.9", null, null, null),
        query(), BASE, REPOSITORY, false));
  }

  @Test
  void searchAndQueryApplyTheTextAndCategoryFilters() throws Exception {
    when(components.listByRepositoryId(1L)).thenReturn(List.of(
        component("acme", "demo", "1.0.0", null,
            Map.of("displayName", "Demo", "categories", List.of("Testing"))),
        component("acme", "other", "2.0.0", null,
            Map.of("description", "Unrelated", "categories", List.of("Other")))));

    RepositoryResponse search = service.get(hosted, path(OpenVsxPath.Kind.SEARCH),
        query("demo", "Testing", null), BASE, REPOSITORY, false);
    Map<?, ?> searchJson = objectMapper.readValue(search.body(), Map.class);
    assertEquals(1, ((List<?>) searchJson.get("extensions")).size());

    RepositoryResponse queryResponse = service.get(hosted, path(OpenVsxPath.Kind.QUERY),
        query("unrelated", null, null), BASE, REPOSITORY, false);
    Map<?, ?> queryJson = objectMapper.readValue(queryResponse.body(), Map.class);
    assertEquals(1, ((List<?>) queryJson.get("extensions")).size());

    RepositoryResponse vscodeQuery = service.get(hosted, path(OpenVsxPath.Kind.VSCODE_QUERY),
        query(), BASE, REPOSITORY, false);
    assertTrue(objectMapper.readValue(vscodeQuery.body(), Map.class).containsKey("results"));
  }

  @Test
  void vscodeLatestAndReviewsAreProjected() throws Exception {
    when(components.listByName(1L, "demo")).thenReturn(List.of(component("acme", "demo", "1.0.0")));

    RepositoryResponse latest = service.get(hosted,
        path(OpenVsxPath.Kind.VSCODE_LATEST, "acme", "demo"), query(), BASE, REPOSITORY, false);
    Map<?, ?> gallery = objectMapper.readValue(latest.body(), Map.class);
    assertEquals("demo", gallery.get("extensionName"));
    assertEquals("1.0.0",
        ((Map<?, ?>) ((List<?>) gallery.get("versions")).getFirst()).get("version"));

    RepositoryResponse reviews = service.get(hosted, path(OpenVsxPath.Kind.REVIEWS), query(),
        BASE, REPOSITORY, false);
    Map<?, ?> json = objectMapper.readValue(reviews.body(), Map.class);
    assertEquals(0, json.get("totalSize"));
    assertEquals(List.of(), json.get("reviews"));
  }

  @Test
  void fileRoutesServeOrExtractFromTheStoredVsix() {
    ComponentRecord component = component("acme", "demo", "1.0.0");
    when(components.listByName(1L, "demo")).thenReturn(List.of(component));
    when(assets.serve(eq(hosted), any(), eq(false))).thenReturn(RepositoryResponse.noBody(200));
    when(assets.extract(eq(hosted), any(), any(), eq(false)))
        .thenReturn(RepositoryResponse.noBody(200));

    service.get(hosted,
        path(OpenVsxPath.Kind.FILE, "acme", "demo", "1.0.0", null, null, null), query(), BASE,
        REPOSITORY, false);
    service.get(hosted,
        path(OpenVsxPath.Kind.FILE, "acme", "demo", "1.0.0", null, "extension/README.md", null),
        query(), BASE, REPOSITORY, false);
    service.get(hosted,
        path(OpenVsxPath.Kind.VSCODE_VSPACKAGE, "acme", "demo", "1.0.0", null, null, null),
        query(), BASE, REPOSITORY, false);
    service.get(hosted,
        path(OpenVsxPath.Kind.VSCODE_ASSET, "acme", "demo", "1.0.0", null, null,
            "Microsoft.VisualStudio.Code.Manifest"), query(), BASE, REPOSITORY, false);
    service.get(hosted,
        path(OpenVsxPath.Kind.VSCODE_UNPKG, "acme", "demo", "1.0.0", null,
            "extension/CHANGELOG.md", null), query(), BASE, REPOSITORY, false);

    verify(assets, org.mockito.Mockito.times(2)).serve(eq(hosted), any(), eq(false));
    verify(assets).extract(eq(hosted), any(), eq("extension/README.md"), eq(false));
    verify(assets).extract(eq(hosted), any(), eq("extension/package.json"), eq(false));
    verify(assets).extract(eq(hosted), any(), eq("extension/CHANGELOG.md"), eq(false));
  }

  @Test
  void unknownKindsAndIneligibleRepositoriesAreRejected() {
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> service.get(
        hosted, path(OpenVsxPath.Kind.UNKNOWN), query(), BASE, REPOSITORY, false));

    RepositoryRuntime proxy = proxy(2L, "upstream", "https://open-vsx.org/");
    assertThrows(RepositoryExceptions.MethodNotAllowed.class, () -> service.get(
        proxy, path(OpenVsxPath.Kind.ROOT), query(), BASE, REPOSITORY, false));

    RepositoryRuntime offline =
        runtime(3L, "offline", RepositoryType.HOSTED, false, "ALLOW", null, List.of());
    assertThrows(RepositoryExceptions.BadUpstreamException.class, () -> service.get(
        offline, path(OpenVsxPath.Kind.ROOT), query(), BASE, REPOSITORY, false));
  }

  @Test
  void itemLookupReturnsTheSelectedExtensionOrNotFound() throws Exception {
    when(components.listByName(1L, "demo")).thenReturn(List.of(component("acme", "demo", "1.0.0")));

    RepositoryResponse item = service.getItem(hosted, "acme", "demo", query(), BASE, REPOSITORY,
        false);
    assertEquals("acme.demo", objectMapper.readValue(item.body(), Map.class).get("itemName"));

    when(components.listByName(1L, "demo")).thenReturn(List.of());
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> service.getItem(
        hosted, "acme", "demo", query(), BASE, REPOSITORY, false));
  }

  @Test
  void deletionHonoursTheWritePolicyAndAssetPresence() {
    RepositoryRuntime deny =
        runtime(4L, "deny", RepositoryType.HOSTED, true, "DENY", null, List.of());
    assertThrows(RepositoryExceptions.WritePolicyDenied.class,
        () -> service.delete(deny, "acme/demo/1.0.0/demo-1.0.0.vsix", true));

    when(assets.find(hosted, "acme/demo/1.0.0/demo-1.0.0.vsix")).thenReturn(Optional.empty());
    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> service.delete(hosted, "acme/demo/1.0.0/demo-1.0.0.vsix", true));

    when(assets.find(hosted, "acme/demo/1.0.0/demo-1.0.0.vsix"))
        .thenReturn(Optional.of(asset("acme/demo/1.0.0/demo-1.0.0.vsix")));
    RepositoryResponse response =
        service.delete(hosted, "acme/demo/1.0.0/demo-1.0.0.vsix", true);
    assertEquals(204, response.status());
    verify(assets).delete(hosted, "acme/demo/1.0.0/demo-1.0.0.vsix");
  }

  @Test
  void deleteExtensionResolvesTheVersionFirst() {
    when(components.listByName(1L, "demo")).thenReturn(List.of(component("acme", "demo", "1.0.0")));
    when(assets.find(hosted, "acme/demo/1.0.0/demo-1.0.0.vsix"))
        .thenReturn(Optional.of(asset("acme/demo/1.0.0/demo-1.0.0.vsix")));

    assertEquals(204,
        service.deleteExtension(hosted, "acme", "demo", "1.0.0", null, "demo-1.0.0.vsix", true)
            .status());
  }

  @Test
  void publishStoresTheVsixAndReturnsCreatedWithoutMetadata() throws Exception {
    when(components.findByCoordinateHash(eq(1L), any())).thenReturn(Optional.empty());
    when(components.listByName(1L, "demo")).thenReturn(List.of());
    when(assets.storeHosted(eq(hosted), any(), any(),
        eq("acme/demo/1.2.3/acme.demo-1.2.3.vsix"), any(), any(), anyLong(), eq("alice"),
        eq("127.0.0.1"))).thenReturn(true);

    OpenVsxHostedService.Published published = service.publish(hosted,
        new ByteArrayInputStream(vsix(PACKAGE_JSON)), "alice", "127.0.0.1", BASE, REPOSITORY);

    assertEquals(201, published.response().status());
    assertEquals("acme/demo/1.2.3/acme.demo-1.2.3.vsix", published.path());
  }

  @Test
  void publishAdvertisesTheLocationWhenTheExtensionIsVisible() throws Exception {
    when(components.findByCoordinateHash(eq(1L), any())).thenReturn(Optional.empty());
    when(components.listByName(1L, "demo"))
        .thenReturn(List.of(component("acme", "demo", "1.2.3")));
    when(assets.storeHosted(eq(hosted), any(), any(), any(), any(), any(), anyLong(), any(), any()))
        .thenReturn(true);

    OpenVsxHostedService.Published published = service.publish(hosted,
        new ByteArrayInputStream(vsix(PACKAGE_JSON)), "alice", "127.0.0.1", BASE, REPOSITORY);

    assertEquals(201, published.response().status());
    assertEquals(BASE + "/" + REPOSITORY + "/api/acme/demo/1.2.3",
        published.response().headers().get("Location"));
  }

  @Test
  void publishRejectsDuplicatesAndLosingTheStorageRace() throws Exception {
    when(components.findByCoordinateHash(eq(1L), any()))
        .thenReturn(Optional.of(component("acme", "demo", "1.2.3")));
    RepositoryExceptions.BadRequestException duplicate = assertThrows(
        RepositoryExceptions.BadRequestException.class, () -> service.publish(hosted,
            new ByteArrayInputStream(vsix(PACKAGE_JSON)), "alice", "127.0.0.1", BASE, REPOSITORY));
    // ovsx publish --skip-duplicate tests the end of the message.
    assertTrue(duplicate.getMessage().endsWith("is already published."));

    when(components.findByCoordinateHash(eq(1L), any())).thenReturn(Optional.empty());
    when(assets.storeHosted(eq(hosted), any(), any(), any(), any(), any(), anyLong(), any(), any()))
        .thenReturn(false);
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> service.publish(hosted,
        new ByteArrayInputStream(vsix(PACKAGE_JSON)), "alice", "127.0.0.1", BASE, REPOSITORY));
  }

  @Test
  void publishRejectsOversizedAndUnreadableUploads() throws Exception {
    OpenVsxHostedService tiny =
        new OpenVsxHostedService(components, assets, inspector, metadata, 1);
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> tiny.publish(hosted,
        new ByteArrayInputStream(vsix(PACKAGE_JSON)), "alice", "127.0.0.1", BASE, REPOSITORY));

    InputStream unreadable = new InputStream() {
      @Override
      public int read() throws IOException {
        throw new IOException("broken upload");
      }
    };
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> service.publish(hosted,
        unreadable, "alice", "127.0.0.1", BASE, REPOSITORY));
  }

  @Test
  void publishHonoursRepositoryEligibilityAndWritePolicy() throws Exception {
    RepositoryRuntime proxy = proxy(2L, "upstream", "https://open-vsx.org/");
    assertThrows(RepositoryExceptions.MethodNotAllowed.class, () -> service.publish(proxy,
        new ByteArrayInputStream(vsix(PACKAGE_JSON)), "alice", "127.0.0.1", BASE, REPOSITORY));

    RepositoryRuntime offline =
        runtime(3L, "offline", RepositoryType.HOSTED, false, "ALLOW", null, List.of());
    assertThrows(RepositoryExceptions.BadUpstreamException.class, () -> service.publish(offline,
        new ByteArrayInputStream(vsix(PACKAGE_JSON)), "alice", "127.0.0.1", BASE, REPOSITORY));

    RepositoryRuntime deny =
        runtime(4L, "deny", RepositoryType.HOSTED, true, "DENY", null, List.of());
    assertThrows(RepositoryExceptions.WritePolicyDenied.class, () -> service.publish(deny,
        new ByteArrayInputStream(vsix(PACKAGE_JSON)), "alice", "127.0.0.1", BASE, REPOSITORY));
  }

  @Test
  void publishRemovesTheStoredAssetWhenTheResponseCannotBeBuilt() throws Exception {
    OpenVsxMetadata failing = mock(OpenVsxMetadata.class);
    when(failing.extensionJson(any(), any(), any(), any(), any()))
        .thenThrow(new IllegalStateException("cannot project"));
    OpenVsxHostedService failingService =
        new OpenVsxHostedService(components, assets, inspector, failing, 1024);
    when(components.findByCoordinateHash(eq(1L), any())).thenReturn(Optional.empty());
    when(components.listByName(1L, "demo"))
        .thenReturn(List.of(component("acme", "demo", "1.2.3")));
    when(assets.storeHosted(eq(hosted), any(), any(), any(), any(), any(), anyLong(), any(), any()))
        .thenReturn(true);
    org.mockito.Mockito.doThrow(new IllegalArgumentException("cannot delete"))
        .when(assets).delete(any(), any());

    // A failing cleanup does not hide the first failure.
    assertEquals("cannot project", assertThrows(IllegalStateException.class,
        () -> failingService.publish(hosted, new ByteArrayInputStream(vsix(PACKAGE_JSON)), "alice",
            "127.0.0.1", BASE, REPOSITORY)).getMessage());
    verify(assets).delete(hosted, "acme/demo/1.2.3/acme.demo-1.2.3.vsix");
  }

  @Test
  void vsixPackageAssetAndExplicitVspackageServeTheSamePublishedBytes() throws Exception {
    ComponentRecord component = component("acme", "demo", "1.2.3");
    when(components.listByName(1L, "demo")).thenReturn(List.of(component));
    byte[] published = vsix(PACKAGE_JSON);
    when(assets.serve(eq(hosted), eq("acme/demo/1.2.3/demo-1.2.3.vsix"), eq(false)))
        .thenAnswer(invocation -> RepositoryResponse.ok(
            new ByteArrayInputStream(published), published.length, "application/octet-stream",
            null, null));

    RepositoryResponse packageAsset = service.get(hosted,
        path(OpenVsxPath.Kind.VSCODE_ASSET, "acme", "demo", "1.2.3", null, null,
            "Microsoft.VisualStudio.Services.VSIXPackage"), query(), BASE, REPOSITORY, false);
    RepositoryResponse vspackage = service.get(hosted,
        path(OpenVsxPath.Kind.VSCODE_VSPACKAGE, "acme", "demo", "1.2.3", null, null, null),
        query(), BASE, REPOSITORY, false);

    assertArrayEquals(published, packageAsset.body().readAllBytes());
    assertArrayEquals(published, vspackage.body().readAllBytes());
    verify(assets, times(2)).serve(eq(hosted), eq("acme/demo/1.2.3/demo-1.2.3.vsix"), eq(false));
    verify(assets, never()).extract(eq(hosted), any(), any(), eq(false));
  }

  @Test
  void deletingAMissingFileOrEmbeddedMemberLeavesThePackage() throws Exception {
    ComponentRecord component = component("acme", "demo", "1.0.0");
    when(components.listByName(1L, "demo")).thenReturn(List.of(component));
    when(assets.find(hosted, "acme/demo/1.0.0/demo-1.0.0.vsix"))
        .thenReturn(Optional.of(asset("acme/demo/1.0.0/demo-1.0.0.vsix")));
    OpenVsxProtocolHandler handler = new OpenVsxProtocolHandler(
        service, mock(OpenVsxProxyService.class), mock(OpenVsxGroupService.class),
        new ForwardedHeaderPolicy(""), objectMapper);

    for (String file : List.of("not-a-real-file.txt", "extension/package.json")) {
      assertThrows(RepositoryExceptions.NotFoundException.class,
          () -> handler.handle(deleteRequest(
              hosted, "api/acme/demo/1.0.0/file/" + file)));
    }
    verify(assets, never()).delete(any(), any());

    org.springframework.http.ResponseEntity<?> deleted = handler.handle(deleteRequest(
        hosted, "api/acme/demo/1.0.0/file/demo-1.0.0.vsix"));
    assertEquals(204, deleted.getStatusCode().value());
    verify(assets).delete(hosted, "acme/demo/1.0.0/demo-1.0.0.vsix");
  }

  @Test
  void vsceTargetPlatformsFromTheManifestPublishAsDistinctStoragePaths() throws Exception {
    when(components.findByCoordinateHash(eq(1L), any())).thenReturn(Optional.empty());
    when(components.listByName(1L, "platform")).thenReturn(List.of());
    when(assets.storeHosted(eq(hosted), any(), any(), any(), any(), any(), anyLong(), any(),
        any())).thenReturn(true);

    byte[] linux = vsixWithManifest("linux-x64");
    byte[] windows = vsixWithManifest("win32-x64");
    service.publish(hosted, new ByteArrayInputStream(linux), "alice", "127.0.0.1", BASE,
        REPOSITORY);
    service.publish(hosted, new ByteArrayInputStream(windows), "alice", "127.0.0.1", BASE,
        REPOSITORY);

    ArgumentCaptor<String> paths = ArgumentCaptor.forClass(String.class);
    verify(assets, times(2)).storeHosted(eq(hosted), any(), any(), paths.capture(), any(), any(),
        anyLong(), any(), any());
    assertEquals(List.of(
        "acme/platform/1.0.0/acme.platform-1.0.0-linux-x64.vsix",
        "acme/platform/1.0.0/acme.platform-1.0.0-win32-x64.vsix"), paths.getAllValues());
  }

  @Test
  void pinnedHistoricalDownloadStaysOnTheRequestedPlatform() throws Exception {
    Map<String, byte[]> stored = new java.util.LinkedHashMap<>();
    when(components.findByCoordinateHash(eq(1L), any())).thenReturn(Optional.empty());
    when(assets.storeHosted(eq(hosted), any(), any(), any(), any(), any(), anyLong(), any(), any()))
        .thenAnswer(invocation -> {
          byte[] archive = java.nio.file.Files.readAllBytes(
              (java.nio.file.Path) invocation.getArgument(2));
          stored.put((String) invocation.getArgument(3), archive);
          return true;
        });
    byte[] linux = vsixWithManifest("linux-x64");
    byte[] windows = vsixWithManifest("win32-x64");
    service.publish(hosted, new ByteArrayInputStream(linux), "alice", "127.0.0.1", BASE,
        REPOSITORY);
    service.publish(hosted, new ByteArrayInputStream(windows), "alice", "127.0.0.1", BASE,
        REPOSITORY);

    when(components.listByName(1L, "platform")).thenReturn(List.of(
        platformComponent("linux-x64"), platformComponent("win32-x64")));
    when(assets.serve(eq(hosted), any(), eq(false))).thenAnswer(invocation -> {
      byte[] archive = stored.get((String) invocation.getArgument(1));
      return RepositoryResponse.ok(new ByteArrayInputStream(archive), archive.length,
          "application/octet-stream", null, null);
    });

    Map<?, ?> json = objectMapper.readValue(service.get(hosted,
        path(OpenVsxPath.Kind.PLATFORM_VERSION, "acme", "platform", "1.0.0", "linux-x64",
            null, null),
        query(), BASE, REPOSITORY, false).body(), Map.class);
    // The historical link of a Linux request points at the Linux archive.
    assertEquals(BASE + "/" + REPOSITORY + "/api/acme/platform/linux-x64/1.0.0",
        ((Map<?, ?>) json.get("allVersions")).get("1.0.0"));

    // ...and the pinned download returns the Linux bytes, byte for byte.
    assertArrayEquals(linux, service.get(hosted,
        path(OpenVsxPath.Kind.PLATFORM_FILE, "acme", "platform", "1.0.0", "linux-x64",
            "acme.platform-1.0.0-linux-x64.vsix", null),
        query(), BASE, REPOSITORY, false).body().readAllBytes());
    assertArrayEquals(windows, service.get(hosted,
        path(OpenVsxPath.Kind.PLATFORM_FILE, "acme", "platform", "1.0.0", "win32-x64",
            "acme.platform-1.0.0-win32-x64.vsix", null),
        query(), BASE, REPOSITORY, false).body().readAllBytes());
  }

  /** Component projection whose storage path matches the real published layout. */
  private static ComponentRecord platformComponent(String targetPlatform) {
    ComponentRecord base = component("acme", "platform", "1.0.0", targetPlatform, Map.of());
    Map<String, Object> attributes = new java.util.LinkedHashMap<>(base.attributes());
    attributes.put("openvsxFileName", "acme.platform-1.0.0-" + targetPlatform + ".vsix");
    attributes.put("openvsxPath",
        "acme/platform/1.0.0/acme.platform-1.0.0-" + targetPlatform + ".vsix");
    return new ComponentRecord(base.id(), base.repositoryId(), base.format(), base.namespace(),
        base.name(), base.version(), base.kind(), base.coordinateHash(), attributes,
        base.lastUpdatedAt());
  }

  private static RepositoryProtocolRequest deleteRequest(
      RepositoryRuntime runtime, String path) {
    MockHttpServletRequest servlet = new MockHttpServletRequest(
        "DELETE", "/repository/demo/" + path);
    return new RepositoryProtocolRequest(
        runtime, runtime.name(), path, HttpMethod.DELETE, servlet, null, null);
  }

  private static byte[] vsixWithManifest(String targetPlatform) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
      zip.putNextEntry(new ZipEntry("extension/package.json"));
      zip.write(("{\"publisher\":\"acme\",\"name\":\"platform\",\"version\":\"1.0.0\"}")
          .getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
      zip.putNextEntry(new ZipEntry("extension.vsixmanifest"));
      zip.write(("""
          <?xml version="1.0" encoding="utf-8"?>
          <PackageManifest Version="2.0.0"
              xmlns="http://schemas.microsoft.com/developer/vsx-schema/2011">
            <Metadata>
              <Identity Language="en-US" Id="platform" Version="1.0.0" Publisher="acme"
                  TargetPlatform="%s" />
            </Metadata>
          </PackageManifest>
          """).formatted(targetPlatform).getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
    }
    return bytes.toByteArray();
  }

  private static AssetRecord asset(String path) {
    return new AssetRecord(1L, 1L, 1L, 1L,
        com.github.klboke.kkrepo.core.RepositoryFormat.OPENVSX, path, new byte[] {1}, "demo.vsix",
        "file", "application/octet-stream", 10L, null, java.time.Instant.EPOCH, Map.of());
  }

  @Test
  void publishLocationNamesThePublishedPlatform() throws Exception {
    when(components.findByCoordinateHash(eq(1L), any())).thenReturn(Optional.empty());
    when(components.listByName(1L, "platform")).thenReturn(List.of(
        component("acme", "platform", "1.0.0", "linux-x64", Map.of()),
        component("acme", "platform", "1.0.0", "win32-x64", Map.of())));
    when(assets.storeHosted(eq(hosted), any(), any(), any(), any(), any(), anyLong(), any(), any()))
        .thenReturn(true);

    OpenVsxHostedService.Published published = service.publish(hosted,
        new ByteArrayInputStream(vsixWithManifest("win32-x64")), "alice", "127.0.0.1", BASE,
        REPOSITORY);

    assertEquals(BASE + "/" + REPOSITORY + "/api/acme/platform/win32-x64/1.0.0",
        published.response().headers().get("Location"));
  }

  @Test
  void deletionDoesNotAcceptAVersionAlias() {
    when(components.listByName(1L, "demo")).thenReturn(List.of(component("acme", "demo", "1.0.0")));

    assertThrows(RepositoryExceptions.NotFoundException.class, () -> service.deleteExtension(
        hosted, "acme", "demo", "latest", null, "demo-1.0.0.vsix", true));
    verify(assets, never()).delete(any(), any());
  }
}
