package com.github.klboke.kkrepo.server.routing.yum;

import static com.github.klboke.kkrepo.server.support.ProtocolRequests.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.http.HttpMethod.GET;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.server.yum.YumService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpHeaders;

class YumProtocolHandlerTest {
  @ParameterizedTest
  @CsvSource({
      "Packages/demo-1-1.noarch.rpm, true",
      "Packages/demo-1-1.noarch.RPM, true",
      "Packages/demo-1-1.src.srpm, true",
      "Packages/demo-1-1.noarch.drpm, true",
      "Packages/demo-1-1.noarch.rpm.sha256, false",
      "Packages/demo-1-1.noarch.rpm.asc, false",
      "repodata/repomd.xml, false"
  })
  void servesByteRangesOnlyForPackages(String path, boolean partial) throws Exception {
    var yum = mock(YumService.class);
    var handler = new YumProtocolHandler(yum, http());
    var repo = repository(RepositoryFormat.YUM, RepositoryType.HOSTED);
    when(yum.get(repo, path, false)).thenReturn(content("0123456789"));
    var request = request(repo, GET, path);
    servlet(request).addHeader(HttpHeaders.RANGE, "bytes=4-");

    var response = handler.handle(request);
    assertEquals(partial ? 206 : 200, response.getStatusCode().value());
    assertEquals(partial ? "456789" : "0123456789", body(response));
    assertEquals(partial ? "bytes 4-9/10" : null, response.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE));
  }
}
