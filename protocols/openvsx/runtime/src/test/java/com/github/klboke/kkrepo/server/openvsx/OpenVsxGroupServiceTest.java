package com.github.klboke.kkrepo.server.openvsx;

import static com.github.klboke.kkrepo.server.openvsx.OpenVsxTestFixtures.component;
import static com.github.klboke.kkrepo.server.openvsx.OpenVsxTestFixtures.group;
import static com.github.klboke.kkrepo.server.openvsx.OpenVsxTestFixtures.hosted;
import static com.github.klboke.kkrepo.server.openvsx.OpenVsxTestFixtures.path;
import static com.github.klboke.kkrepo.server.openvsx.OpenVsxTestFixtures.proxy;
import static com.github.klboke.kkrepo.server.openvsx.OpenVsxTestFixtures.query;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.protocol.openvsx.OpenVsxPath;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class OpenVsxGroupServiceTest {
  private static final String BASE = "https://repo.test";
  private static final String REPOSITORY = "demo";

  private final OpenVsxHostedService hosted = mock(OpenVsxHostedService.class);
  private final OpenVsxProxyService proxy = mock(OpenVsxProxyService.class);
  private final ObjectMapper objectMapper = new ObjectMapper();
  private final OpenVsxGroupService service =
      new OpenVsxGroupService(hosted, proxy, new OpenVsxMetadata(objectMapper));

  @Test
  void rootAndRegistryVersionAreServedForGetAndHead() throws Exception {
    RepositoryRuntime group = group(1L, REPOSITORY, List.of());

    RepositoryResponse root =
        service.get(group, path(OpenVsxPath.Kind.ROOT), query(), BASE, REPOSITORY, false);
    assertTrue(new String(root.body().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
        .contains("Open VSX group repository"));

    RepositoryResponse head =
        service.get(group, path(OpenVsxPath.Kind.ROOT), query(), BASE, REPOSITORY, true);
    assertFalse(head.hasBody());

    RepositoryResponse registry = service.get(
        group, path(OpenVsxPath.Kind.REGISTRY_VERSION), query(), BASE, REPOSITORY, false);
    assertEquals("kkrepo-openvsx-1",
        objectMapper.readValue(registry.body(), Map.class).get("version"));
  }

  @Test
  void metadataRoutesMergeMemberViewsWithFirstMemberWinning() throws Exception {
    RepositoryRuntime hostedMember = hosted(2L, "hosted");
    RepositoryRuntime proxyMember = proxy(3L, "upstream", "https://open-vsx.org/");
    RepositoryRuntime group = group(1L, REPOSITORY, List.of(hostedMember, proxyMember));
    when(hosted.views(hostedMember, "acme", "demo")).thenReturn(List.of(view("1.0.0")));
    when(proxy.extensionViews(proxyMember, "acme", "demo"))
        .thenReturn(List.of(view("1.0.0"), view("2.0.0")));

    RepositoryResponse extension = service.get(
        group, path(OpenVsxPath.Kind.EXTENSION, "acme", "demo"), query(), BASE, REPOSITORY,
        false);
    Map<?, ?> json = objectMapper.readValue(extension.body(), Map.class);
    assertEquals("2.0.0", json.get("version"));
    assertEquals(2, ((Map<?, ?>) json.get("allVersions")).size());

    RepositoryResponse version = service.get(group,
        path(OpenVsxPath.Kind.EXTENSION_VERSION, "acme", "demo", "1.0.0", null, null, null),
        query(), BASE, REPOSITORY, false);
    assertEquals("1.0.0", objectMapper.readValue(version.body(), Map.class).get("version"));

    RepositoryResponse versions = service.get(group,
        path(OpenVsxPath.Kind.PLATFORM_VERSIONS, "acme", "demo"), query(), BASE, REPOSITORY,
        false);
    assertEquals(2, objectMapper.readValue(versions.body(), Map.class).get("totalSize"));

    RepositoryResponse references = service.get(group,
        path(OpenVsxPath.Kind.VERSION_REFERENCES, "acme", "demo"), query(), BASE, REPOSITORY,
        false);
    assertEquals(2, objectMapper.readValue(references.body(), Map.class).get("totalSize"));
  }

  @Test
  void missingExtensionsAreNotFound() {
    RepositoryRuntime group = group(1L, REPOSITORY, List.of());
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> service.get(
        group, path(OpenVsxPath.Kind.EXTENSION, "acme", "demo"), query(), BASE, REPOSITORY,
        false));
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> service.get(group,
        path(OpenVsxPath.Kind.EXTENSION_VERSION, "acme", "demo", "1.0.0", null, null, null),
        query(), BASE, REPOSITORY, false));
  }

  @Test
  void namespaceListsEveryMergedMemberView() throws Exception {
    RepositoryRuntime hostedMember = hosted(2L, "hosted");
    RepositoryRuntime proxyMember = proxy(3L, "upstream", "https://open-vsx.org/");
    RepositoryRuntime group = group(1L, REPOSITORY, List.of(hostedMember, proxyMember));
    when(hosted.views(hostedMember)).thenReturn(List.of(view("1.0.0")));
    when(proxy.allViews(proxyMember))
        .thenReturn(List.of(OpenVsxExtensionView.fromComponent(
            component("acme", "other", "1.0.0"))));

    RepositoryResponse response = service.get(
        group, path(OpenVsxPath.Kind.NAMESPACE, "acme", null), query(), BASE, REPOSITORY, false);

    Map<?, ?> json = objectMapper.readValue(response.body(), Map.class);
    // A hosted publication has no namespace-ownership evidence, so the namespace is unverified.
    assertEquals(false, json.get("verified"));
    assertEquals(2, ((Map<?, ?>) json.get("extensions")).size());
  }

  @Test
  void searchAndQueryFilterTheMergedViews() throws Exception {
    RepositoryRuntime hostedMember = hosted(2L, "hosted");
    RepositoryRuntime group = group(1L, REPOSITORY, List.of(hostedMember));
    when(hosted.views(hostedMember)).thenReturn(List.of(
        view("1.0.0"),
        OpenVsxExtensionView.fromComponent(component("acme", "other", "2.0.0"))));

    RepositoryResponse search = service.get(group, path(OpenVsxPath.Kind.SEARCH),
        query("demo", null, null), BASE, REPOSITORY, false);
    assertEquals(1, ((List<?>) objectMapper.readValue(search.body(), Map.class)
        .get("extensions")).size());

    RepositoryResponse queryResponse = service.get(group, path(OpenVsxPath.Kind.QUERY),
        query(), BASE, REPOSITORY, false);
    assertEquals(2, ((List<?>) objectMapper.readValue(queryResponse.body(), Map.class)
        .get("extensions")).size());

    RepositoryResponse vscodeQuery = service.get(group, path(OpenVsxPath.Kind.VSCODE_QUERY),
        query(), BASE, REPOSITORY, false);
    assertTrue(objectMapper.readValue(vscodeQuery.body(), Map.class).containsKey("results"));
  }

  @Test
  void vscodeLatestAndReviewsAreProjected() throws Exception {
    RepositoryRuntime hostedMember = hosted(2L, "hosted");
    RepositoryRuntime group = group(1L, REPOSITORY, List.of(hostedMember));
    when(hosted.views(hostedMember, "acme", "demo")).thenReturn(List.of(view("1.0.0")));

    RepositoryResponse latest = service.get(group,
        path(OpenVsxPath.Kind.VSCODE_LATEST, "acme", "demo"), query(), BASE, REPOSITORY, false);
    Map<?, ?> gallery = objectMapper.readValue(latest.body(), Map.class);
    assertEquals("demo", gallery.get("extensionName"));
    assertEquals("1.0.0",
        ((Map<?, ?>) ((List<?>) gallery.get("versions")).getFirst()).get("version"));

    RepositoryResponse reviews = service.get(group, path(OpenVsxPath.Kind.REVIEWS), query(),
        BASE, REPOSITORY, false);
    assertEquals(0, objectMapper.readValue(reviews.body(), Map.class).get("totalSize"));
  }

  @Test
  void fileRoutingResolvesTheExactPlatformBuildBeforeTheUniversalFallback() throws Exception {
    RepositoryRuntime universalMember = hosted(2L, "universal-member");
    RepositoryRuntime exactMember = hosted(3L, "exact-member");
    RepositoryRuntime group = group(1L, REPOSITORY, List.of(universalMember, exactMember));
    when(hosted.views(universalMember, "acme", "demo")).thenReturn(List.of(
        OpenVsxExtensionView.fromComponent(component("acme", "demo", "1.0.0"))));
    when(hosted.views(exactMember, "acme", "demo")).thenReturn(List.of(
        OpenVsxExtensionView.fromComponent(component("acme", "demo", "1.0.0", "linux-x64", Map.of())),
        OpenVsxExtensionView.fromComponent(component("acme", "demo", "1.0.0", "win32-x64", Map.of()))));
    byte[] linuxBytes = {1, 2, 3};
    byte[] winBytes = {4, 5, 6};
    when(hosted.get(eq(exactMember), any(), any(), any(), any(), anyBoolean())).thenReturn(
        RepositoryResponse.ok(new ByteArrayInputStream(linuxBytes), linuxBytes.length,
            "application/octet-stream", null, null),
        RepositoryResponse.ok(new ByteArrayInputStream(winBytes), winBytes.length,
            "application/octet-stream", null, null));

    OpenVsxPath asset = path(OpenVsxPath.Kind.VSCODE_ASSET, "acme", "demo", "1.0.0", null, null,
        "Microsoft.VisualStudio.Services.VSIXPackage");

    // Each platform URL is served by the member that holds the exact build, byte for byte.
    assertArrayEquals(linuxBytes, service.get(group, asset,
        OpenVsxTestFixtures.query(null, null, "linux-x64"), BASE, REPOSITORY, false)
        .body().readAllBytes());
    assertArrayEquals(winBytes, service.get(group, asset,
        OpenVsxTestFixtures.query(null, null, "win32-x64"), BASE, REPOSITORY, false)
        .body().readAllBytes());

    // The first member's universal fallback was never used for a platform request.
    verify(hosted, never()).get(eq(universalMember), any(), any(), any(), any(), anyBoolean());
    verify(hosted, times(2)).get(
        eq(exactMember), any(), any(), any(), any(), anyBoolean());
  }

  @Test
  void firstGroupReadResolvesTheHistoricalVersionThroughTheProxy() throws Exception {
    RepositoryRuntime proxyMember = proxy(3L, "upstream", "https://open-vsx.org/");
    RepositoryRuntime group = group(1L, REPOSITORY, List.of(proxyMember));
    // The cold proxy resolves 1.0.0 through its own upstream metadata (like a direct proxy read).
    when(proxy.resolveVersionViews(proxyMember, "third", "example", "1.0.0", null))
        .thenReturn(List.of(OpenVsxExtensionView.fromComponent(
            component("third", "example", "1.0.0", null,
                Map.of("description", "First release", "engines", Map.of("vscode", "^1.70.0"))))));

    RepositoryResponse version = service.get(group,
        path(OpenVsxPath.Kind.EXTENSION_VERSION, "third", "example", "1.0.0", null, null, null),
        query(), BASE, REPOSITORY, false);

    Map<?, ?> json = objectMapper.readValue(version.body(), Map.class);
    assertEquals("1.0.0", json.get("version"));
    assertEquals("First release", json.get("description"));
    verify(proxy).resolveVersionViews(proxyMember, "third", "example", "1.0.0", null);
    verify(proxy, never()).extensionViews(any(), any(), any());
  }

  @Test
  void unknownKindsAndNonGroupsAreRejected() {
    RepositoryRuntime group = group(1L, REPOSITORY, List.of());
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> service.get(
        group, path(OpenVsxPath.Kind.UNKNOWN), query(), BASE, REPOSITORY, false));

    RepositoryRuntime hostedRuntime = hosted(2L, "hosted");
    assertThrows(RepositoryExceptions.MethodNotAllowed.class, () -> service.get(
        hostedRuntime, path(OpenVsxPath.Kind.ROOT), query(), BASE, REPOSITORY, false));
  }

  @Test
  void itemLookupUsesTheMergedMemberViews() throws Exception {
    RepositoryRuntime hostedMember = hosted(2L, "hosted");
    RepositoryRuntime group = group(1L, REPOSITORY, List.of(hostedMember));
    when(hosted.views(hostedMember, "acme", "demo")).thenReturn(List.of(view("1.0.0")));

    RepositoryResponse item =
        service.getItem(group, "acme", "demo", query(), BASE, REPOSITORY, false);
    assertEquals("acme.demo", objectMapper.readValue(item.body(), Map.class).get("itemName"));

    when(hosted.views(hostedMember, "acme", "demo")).thenReturn(List.of());
    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> service.getItem(group, "acme", "demo", query(), BASE, REPOSITORY, false));
  }

  @Test
  void fileRoutingFallsThroughMembersAndRecursesIntoNestedGroups() {
    RepositoryRuntime hostedMissing = hosted(2L, "hosted-missing");
    RepositoryRuntime nestedMember = hosted(4L, "nested-member");
    RepositoryRuntime nested = group(3L, "nested", List.of(nestedMember));
    RepositoryRuntime group = group(1L, REPOSITORY, List.of(hostedMissing, nested));
    RepositoryResponse expected = RepositoryResponse.noBody(200);
    when(hosted.get(eq(hostedMissing), any(), any(), any(), any(), anyBoolean()))
        .thenThrow(new RepositoryExceptions.NotFoundException("missing"));
    when(hosted.get(eq(nestedMember), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(expected);

    RepositoryResponse response = service.get(group,
        path(OpenVsxPath.Kind.FILE, "acme", "demo", "1.0.0", null, null, null), query(), BASE,
        REPOSITORY, false);

    assertSame(expected, response);
  }

  @Test
  void fileRoutingDetectsCyclesAndReportsTheLastUpstreamFailure() {
    List<RepositoryRuntime> members = new ArrayList<>();
    RepositoryRuntime cyclic = group(1L, REPOSITORY, members);
    members.add(cyclic);
    assertThrows(RepositoryExceptions.BadUpstreamException.class, () -> service.get(cyclic,
        path(OpenVsxPath.Kind.FILE, "acme", "demo", "1.0.0", null, null, null), query(), BASE,
        REPOSITORY, false));

    RepositoryRuntime broken = proxy(2L, "broken", "https://open-vsx.org/");
    RepositoryRuntime group = group(3L, REPOSITORY, List.of(broken));
    when(proxy.get(eq(broken), any(), any(), any(), any(), anyBoolean()))
        .thenThrow(new RepositoryExceptions.BadUpstreamException("upstream down"));
    RepositoryExceptions.BadUpstreamException error =
        assertThrows(RepositoryExceptions.BadUpstreamException.class, () -> service.get(group,
            path(OpenVsxPath.Kind.FILE, "acme", "demo", "1.0.0", null, null, null), query(),
            BASE, REPOSITORY, false));
    assertEquals("upstream down", error.getMessage());

    RepositoryRuntime empty = group(4L, REPOSITORY, List.of());
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> service.get(empty,
        path(OpenVsxPath.Kind.FILE, "acme", "demo", "1.0.0", null, null, null), query(), BASE,
        REPOSITORY, false));
  }

  @Test
  void searchAppliesTheCategoryFilterToMergedMemberViews() throws Exception {
    RepositoryRuntime hostedMember = hosted(2L, "hosted");
    RepositoryRuntime group = group(1L, REPOSITORY, List.of(hostedMember));
    when(hosted.views(hostedMember)).thenReturn(List.of(
        OpenVsxExtensionView.fromComponent(component("acme", "demo", "1.0.0", null,
            Map.of("categories", List.of("Other")))),
        OpenVsxExtensionView.fromComponent(component("acme", "other", "2.0.0", null,
            Map.of("categories", List.of("Other"))))));

    RepositoryResponse response = service.get(group, path(OpenVsxPath.Kind.SEARCH),
        query(null, "Programming Languages", null), BASE, REPOSITORY, false);

    assertEquals(0, ((List<?>) objectMapper.readValue(response.body(), Map.class)
        .get("extensions")).size());
  }

  @Test
  void vsixPackageAssetRoutesThroughTheMatchingMember() {
    RepositoryRuntime hostedMember = hosted(2L, "hosted");
    RepositoryRuntime group = group(1L, REPOSITORY, List.of(hostedMember));
    RepositoryResponse expected = RepositoryResponse.noBody(200);
    when(hosted.get(eq(hostedMember), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(expected);

    RepositoryResponse response = service.get(group,
        path(OpenVsxPath.Kind.VSCODE_ASSET, "acme", "demo", "1.0.0", null, null,
            "Microsoft.VisualStudio.Services.VSIXPackage"), query(), BASE, REPOSITORY, false);

    assertSame(expected, response);
    org.mockito.Mockito.verify(hosted).get(eq(hostedMember), any(), any(), any(), any(),
        anyBoolean());
  }

  @Test
  void ineligibleAndFailingMembersAreSkipped() throws Exception {
    RepositoryRuntime offline =
        OpenVsxTestFixtures.runtime(2L, "offline", RepositoryType.HOSTED, false, "ALLOW", null,
            List.of());
    RepositoryRuntime foreignFormat = new RepositoryRuntime(
        3L, "foreign", RepositoryFormat.RAW, RepositoryType.HOSTED, "raw", true, 1L, "ALLOW",
        null, null, true, null, 60, 30, true, null, List.of());
    RepositoryRuntime failing = hosted(4L, "failing");
    RepositoryRuntime working = hosted(5L, "working");
    RepositoryRuntime group =
        group(1L, REPOSITORY, List.of(offline, foreignFormat, failing, working));
    when(hosted.views(failing)).thenThrow(new RepositoryExceptions.BadUpstreamException("down"));
    when(hosted.views(working)).thenReturn(List.of(view("1.0.0")));

    RepositoryResponse response = service.get(
        group, path(OpenVsxPath.Kind.NAMESPACE, "acme", null), query(), BASE, REPOSITORY, false);

    assertEquals(false, objectMapper.readValue(response.body(), Map.class).get("verified"));
  }

  private static OpenVsxExtensionView view(String version) {
    return OpenVsxExtensionView.fromComponent(component("acme", "demo", version));
  }

  @Test
  void anUnavailableOwnerIsNotReplacedByAnotherBuild() {
    RepositoryRuntime universal = hosted(2L, "universal");
    RepositoryRuntime exact = proxy(3L, "exact", "https://open-vsx.org/");
    RepositoryRuntime copy = hosted(4L, "copy");
    RepositoryRuntime group = group(1L, REPOSITORY, List.of(universal, exact, copy));
    OpenVsxExtensionView linux = OpenVsxExtensionView.fromComponent(
        component("acme", "demo", "1.0.0", "linux-x64", Map.of()));
    when(hosted.views(universal, "acme", "demo")).thenReturn(List.of(view("1.0.0")));
    when(proxy.resolveVersionViews(exact, "acme", "demo", "1.0.0", "linux-x64"))
        .thenReturn(List.of(linux));
    when(proxy.get(eq(exact), any(), any(), any(), any(), anyBoolean()))
        .thenThrow(new RepositoryExceptions.BadUpstreamException("upstream down"));
    OpenVsxPath file = path(
        OpenVsxPath.Kind.PLATFORM_FILE, "acme", "demo", "1.0.0", "linux-x64", null, null);

    assertThrows(RepositoryExceptions.BadUpstreamException.class,
        () -> service.get(group, file, query(), BASE, REPOSITORY, false));
    verify(hosted, never()).get(eq(universal), any(), any(), any(), any(), anyBoolean());

    // Another member with the same build can answer.
    RepositoryResponse expected = RepositoryResponse.noBody(200);
    when(hosted.views(copy, "acme", "demo")).thenReturn(List.of(linux));
    when(hosted.get(eq(copy), any(), any(), any(), any(), anyBoolean())).thenReturn(expected);
    assertSame(expected, service.get(group, file, query(), BASE, REPOSITORY, false));
  }

  @Test
  void aFailingMemberDoesNotHideTheVersionsOfTheOthers() throws Exception {
    RepositoryRuntime failing = proxy(2L, "failing", "https://open-vsx.org/");
    RepositoryRuntime working = hosted(3L, "working");
    when(proxy.extensionViews(failing, "acme", "demo"))
        .thenThrow(new RepositoryExceptions.BadUpstreamException("down"));
    when(hosted.views(working, "acme", "demo")).thenReturn(List.of(view("1.0.0")));

    RepositoryResponse response = service.get(group(1L, REPOSITORY, List.of(failing, working)),
        path(OpenVsxPath.Kind.EXTENSION, "acme", "demo"), query(), BASE, REPOSITORY, false);

    assertEquals("1.0.0", objectMapper.readValue(response.body(), Map.class).get("version"));
  }
}
