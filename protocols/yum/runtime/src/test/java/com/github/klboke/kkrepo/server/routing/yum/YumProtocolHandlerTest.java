package com.github.klboke.kkrepo.server.routing.yum;

import static com.github.klboke.kkrepo.server.support.ProtocolRequests.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.http.HttpMethod.GET;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.server.yum.YumService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

class YumProtocolHandlerTest {
  @Test
  void servesByteRangesForPackagesButNotForRepositoryMetadata() throws Exception {
    var yum = mock(YumService.class);
    var handler = new YumProtocolHandler(yum, http());
    var repo = repository(RepositoryFormat.YUM, RepositoryType.HOSTED);
    for (String path : new String[] {"Packages/demo-1-1.noarch.rpm", "repodata/repomd.xml"}) {
      when(yum.get(repo, path, false)).thenReturn(content("0123456789"));
      var request = request(repo, GET, path);
      servlet(request).addHeader(HttpHeaders.RANGE, "bytes=4-");
      var response = handler.handle(request);
      boolean rpm = path.endsWith(".rpm");
      assertEquals(rpm ? 206 : 200, response.getStatusCode().value());
      assertEquals(rpm ? "456789" : "0123456789", body(response));
      assertEquals(rpm ? "bytes 4-9/10" : null, response.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE));
    }
  }
}
