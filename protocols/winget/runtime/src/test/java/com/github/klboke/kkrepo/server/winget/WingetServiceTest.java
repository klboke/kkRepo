package com.github.klboke.kkrepo.server.winget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.protocol.winget.WingetException;
import com.github.klboke.kkrepo.protocol.winget.WingetManifest;
import com.github.klboke.kkrepo.protocol.winget.WingetManifestParser;
import com.github.klboke.kkrepo.protocol.winget.WingetSearchRequest;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Group semantics of the WinGet facade: a group is a read-only overlay of its members, the first
 * member wins on the (version, channel) identity, and a broken member must not take the group down.
 */
class WingetServiceTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final WingetManifestParser parser = new WingetManifestParser();
  private final FakeWingetDao dao = new FakeWingetDao();
  private final WingetHostedService hosted = new WingetHostedService(dao, mapper);
  private final WingetService service =
      new WingetService(hosted, new WingetProxyService(dao, hosted, null, mapper));

  @Test
  void groupManifestMergesMemberVersionsWithFirstMemberPrecedence() {
    publish(1L, "Contoso.Tool", "1.0.0", "3.0.0");
    publish(2L, "Contoso.Tool", "1.0.0", "2.0.0");

    WingetManifest merged = service.manifest(group(1L, 2L), "Contoso.Tool", null, null);

    assertEquals("Contoso.Tool", merged.packageIdentifier());
    assertEquals(List.of("1.0.0", "2.0.0", "3.0.0"), merged.versions().stream()
        .map(version -> version.packageVersion())
        .toList());
  }

  @Test
  void groupManifestSkipsMembersThatDoNotHostThePackage() {
    publish(1L, "Contoso.Tool", "1.0.0");
    publish(2L, "Fabrikam.Other", "1.0.0");

    WingetManifest merged = service.manifest(group(1L, 2L), "Contoso.Tool", null, null);

    assertEquals(1, merged.versions().size());
    assertEquals("1.0.0", merged.versions().getFirst().packageVersion());
  }

  @Test
  void groupManifestFailsWithNotFoundOnlyWhenEveryMemberMisses() {
    publish(1L, "Contoso.Tool", "1.0.0");

    WingetException missing = assertThrows(WingetException.class,
        () -> service.manifest(group(1L, 2L), "Fabrikam.Other", null, null));

    assertEquals(404, missing.status());
  }

  @Test
  void groupSearchMergesDuplicatePackagesAndKeepsTheFirstMembersName() throws Exception {
    publish(1L, "Contoso.Tool", "1.0.0");
    publish(2L, "Contoso.Tool", "1.0.0", "2.0.0");
    publish(2L, "Fabrikam.Other", "5.0.0");

    WingetSearchPage page = service.search(group(1L, 2L), request(10), null, 0, 10);

    assertEquals(List.of("Contoso.Tool", "Fabrikam.Other"), page.packages().stream()
        .map(pkg -> pkg.packageIdentifier())
        .toList());
    assertEquals(List.of("1.0.0", "2.0.0"),
        page.packages().getFirst().versions().stream()
            .map(version -> version.packageVersion())
            .toList());
    assertNull(page.nextOffset());
  }

  @Test
  void groupSearchTruncatesToTheRequestedLimit() throws Exception {
    for (int i = 0; i < 5; i++) {
      publish(1L, "Contoso.Tool" + i, "1.0.0");
    }

    WingetSearchPage page = service.search(group(1L), request(3), null, 0, 3);

    assertEquals(3, page.packages().size());
  }

  @Test
  void groupSearchFollowsMemberPagesWhenMaximumResultsIsOmitted() throws Exception {
    // 21 packages on one hosted member: the group must follow the member's continuation cursor
    // instead of stopping after the first 20-package page.
    for (int i = 0; i < 21; i++) {
      publish(1L, "Contoso.Tool" + i, "1.0.0");
    }

    WingetSearchPage page = service.search(group(1L), request(), null, 0, null);

    assertEquals(21, page.packages().size());
    assertEquals(21, page.packages().stream()
        .map(pkg -> pkg.packageIdentifier()).distinct().count());
    assertNull(page.nextOffset());
  }

  @Test
  void groupSearchKeepsWorkingWhenAMemberThrows() throws Exception {
    publish(1L, "Contoso.Tool", "1.0.0");

    // A proxy member without a remote URL fails inside its own service; the group must skip it.
    RepositoryRuntime brokenProxy = runtime(9L, RepositoryType.PROXY, null);
    RepositoryRuntime group = new RepositoryRuntime(99L, "winget-group", RepositoryFormat.WINGET,
        RepositoryType.GROUP, "winget-group", true, null, null, null, null, true, null, 60, 30,
        true, null, List.of(runtime(1L, RepositoryType.HOSTED, "ALLOW"), brokenProxy));

    WingetSearchPage page = service.search(group, request(10), null, 0, 10);

    assertEquals(1, page.packages().size());
    assertEquals("Contoso.Tool", page.packages().getFirst().packageIdentifier());
  }

  @Test
  void writesAreRejectedOnProxyAndGroupRepositories() {
    WingetManifest manifest = manifest("Contoso.Tool", "1.0.0");

    assertEquals(405, assertThrows(WingetException.class,
        () -> service.publish(runtime(2L, RepositoryType.PROXY, null), manifest)).status());
    assertEquals(405, assertThrows(WingetException.class,
        () -> service.replace(group(1L), manifest)).status());
    assertEquals(405, assertThrows(WingetException.class,
        () -> service.delete(group(1L), "Contoso.Tool", null, null)).status());
  }

  @Test
  void hostedWritesGoThroughTheHostedService() {
    publish(1L, "Contoso.Tool", "1.0.0");

    assertEquals(1, dao.rows.size());
    assertEquals(1L, dao.rows.getFirst().repositoryId());
  }

  private void publish(long repositoryId, String identifier, String... versions) {
    hosted.publish(runtime(repositoryId, RepositoryType.HOSTED, "ALLOW"), manifest(identifier, versions));
  }

  private static RepositoryRuntime group(long... repositoryIds) {
    List<RepositoryRuntime> members = java.util.Arrays.stream(repositoryIds)
        .mapToObj(id -> runtime(id, RepositoryType.HOSTED, "ALLOW"))
        .toList();
    return new RepositoryRuntime(99L, "winget-group", RepositoryFormat.WINGET,
        RepositoryType.GROUP, "winget-group", true, null, null, null, null, true, null, 60, 30,
        true, null, members);
  }

  private WingetSearchRequest request(int maximumResults) throws Exception {
    return WingetSearchRequest.parse(
        mapper.readTree("{\"MaximumResults\":" + maximumResults + "}"));
  }

  /** A search request with no MaximumResults: unbounded total, page size 20. */
  private WingetSearchRequest request() throws Exception {
    return WingetSearchRequest.parse(mapper.readTree("{}"));
  }

  private static RepositoryRuntime runtime(long id, RepositoryType type, String writePolicy) {
    return new RepositoryRuntime(id, "winget-" + id, RepositoryFormat.WINGET, type,
        "winget-" + type.name().toLowerCase(), true, 1L, writePolicy, null, null, true, null,
        60, 30, true, null, List.of());
  }

  private WingetManifest manifest(String identifier, String... versions) {
    String publisher = identifier.substring(0, identifier.indexOf('.'));
    StringBuilder body = new StringBuilder("{\"PackageIdentifier\":\"" + identifier + "\",\"Versions\":[");
    for (int i = 0; i < versions.length; i++) {
      if (i > 0) {
        body.append(',');
      }
      body.append("""
          {"PackageIdentifier":"%s","PackageVersion":"%s",
           "DefaultLocale":{"PackageLocale":"en-US","Publisher":"%s","PackageName":"%s Tool"},
           "Installers":[{"InstallerType":"msi"}]}
          """.formatted(identifier, versions[i], publisher, publisher));
    }
    body.append("]}");
    try {
      return parser.parse(mapper.readTree(body.toString()));
    } catch (Exception invalid) {
      throw new IllegalStateException(invalid);
    }
  }
}
