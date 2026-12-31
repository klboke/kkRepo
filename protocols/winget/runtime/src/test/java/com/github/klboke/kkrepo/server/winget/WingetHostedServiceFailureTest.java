package com.github.klboke.kkrepo.server.winget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.WingetDao;
import com.github.klboke.kkrepo.protocol.winget.WingetException;
import com.github.klboke.kkrepo.protocol.winget.WingetManifest;
import com.github.klboke.kkrepo.protocol.winget.WingetManifestParser;
import com.github.klboke.kkrepo.protocol.winget.WingetSearchRequest;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

/** Persistence edge cases of the hosted WinGet service. */
class WingetHostedServiceFailureTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final WingetManifestParser parser = new WingetManifestParser();
  private final FakeWingetDao dao = new FakeWingetDao();
  private final WingetHostedService service = new WingetHostedService(dao, mapper);
  private final RepositoryRuntime runtime = runtime();

  @Test
  void channelMismatchAndCorruptedRowsAreReported() {
    dao.rows.add(new WingetDao.ManifestRecord(1L, 1L, "Contoso.Tool", "1.0.0", "beta", "en-US",
        "Tool", "Contoso", "tool", "contoso tool", "{\"oops\"", "{\"oops\"}", "sha", Instant.now()));

    WingetException missing = assertThrows(WingetException.class,
        () -> service.manifest(runtime, "Contoso.Tool", null, "stable"));
    assertEquals(404, missing.status());
    assertThrows(IllegalStateException.class,
        () -> service.manifest(runtime, "Contoso.Tool", null, null));
    assertThrows(IllegalStateException.class, () -> service.index(dao.rows.getFirst()));
    assertThrows(IllegalStateException.class, () -> service.version(dao.rows.getFirst()));
  }

  @Test
  void duplicateInsertRaceIsReportedAsAConflict() throws Exception {
    WingetDao racing = mock(WingetDao.class);
    when(racing.find(anyLong(), any(), any(), any())).thenReturn(Optional.empty());
    doThrow(new DuplicateKeyException("race")).when(racing).insert(any());
    WingetHostedService racingService = new WingetHostedService(racing, mapper);

    WingetException conflict = assertThrows(WingetException.class,
        () -> racingService.publish(runtime, manifest("Contoso.Tool", "1.0.0")));

    assertEquals(409, conflict.status());
  }

  @Test
  void searchWithAnOffsetPastTheEndIsExhausted() throws Exception {
    service.publish(runtime, manifest("Contoso.Tool", "1.0.0"));
    WingetSearchRequest request = WingetSearchRequest.parse(mapper.readTree("{}"));

    WingetSearchPage page = service.search(runtime, request, 10, 10);

    assertTrue(page.packages().isEmpty());
    assertNull(page.next());
  }

  private static RepositoryRuntime runtime() {
    return new RepositoryRuntime(
        1L, "winget", RepositoryFormat.WINGET, RepositoryType.HOSTED, "winget-hosted",
        true, 1L, "ALLOW", null, null, true, null, 60, 30, true, null, List.of());
  }

  private WingetManifest manifest(String identifier, String... versions) throws Exception {
    String publisher = identifier.substring(0, identifier.indexOf('.'));
    StringBuilder body = new StringBuilder(
        "{\"PackageIdentifier\":\"" + identifier + "\",\"Versions\":[");
    for (int i = 0; i < versions.length; i++) {
      if (i > 0) body.append(',');
      body.append("""
          {"PackageIdentifier":"%s","PackageVersion":"%s",
           "DefaultLocale":{"PackageLocale":"en-US","Publisher":"%s","PackageName":"%s Tool","ShortDescription":"Contoso tool for tests"},
           "Installers":[{"InstallerType":"msi","Architecture":"x64","InstallerUrl":"https://contoso.example/setup.msi","InstallerSha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"}]}
          """.formatted(identifier, versions[i], publisher, publisher));
    }
    return parser.parse(mapper.readTree(body.append("]}").toString()));
  }
}
