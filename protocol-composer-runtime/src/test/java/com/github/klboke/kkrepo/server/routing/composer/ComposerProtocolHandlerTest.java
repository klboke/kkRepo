package com.github.klboke.kkrepo.server.routing.composer;

import static com.github.klboke.kkrepo.server.support.ProtocolRequests.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.http.HttpMethod.*;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.server.composer.ComposerGroupService;
import com.github.klboke.kkrepo.server.composer.ComposerHostedService;
import com.github.klboke.kkrepo.server.composer.ComposerProxyService;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRequestAttributes;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import org.junit.jupiter.api.Test;

class ComposerProtocolHandlerTest {
  private final ComposerHostedService hosted = mock(ComposerHostedService.class);
  private final ComposerProxyService proxy = mock(ComposerProxyService.class);
  private final ComposerGroupService group = mock(ComposerGroupService.class);
  private final ComposerProtocolHandler handler = new ComposerProtocolHandler(hosted, proxy, group, http());

  @Test
  void forwardsFiltersAndDoesNotDecodeCanonicalDistPathsTwice() throws Exception {
    var local = repository(RepositoryFormat.COMPOSER, RepositoryType.HOSTED);
    var dist = request(local, GET, "vendor/pkg/1.0.0/pkg%252B1.zip");
    String path = "vendor/pkg/1.0.0/pkg%2B1.zip";
    servlet(dist).setAttribute(RepositoryRequestAttributes.NORMALIZED_REPOSITORY_PATH, path);
    when(hosted.get(eq(local), argThat(p -> path.equals(p.distPath())), eq(BASE_URL), isNull(), eq(false)))
        .thenReturn(content("archive"));
    assertEquals("archive", body(handler.handle(dist)));

    var remote = repository(RepositoryFormat.COMPOSER, RepositoryType.PROXY);
    var head = request(remote, HEAD, "packages.json");
    when(proxy.get(eq(remote), any(), eq(BASE_URL), isNull(), eq(true)))
        .thenReturn(RepositoryResponse.noBody(200, 12, "application/json", null, null));
    var response = handler.handle(head);
    assertEquals(12, response.getHeaders().getContentLength());
    assertNull(response.getBody());

    var combined = repository(RepositoryFormat.COMPOSER, RepositoryType.GROUP);
    var get = request(combined, GET, "packages.json");
    servlet(get).setParameter("filter", "vendor/*");
    when(group.get(eq(combined), any(), eq(BASE_URL), eq("vendor/*"), eq(false))).thenReturn(content("group"));
    assertEquals("group", body(handler.handle(get)));
  }

  @Test
  void rejectsMutationsWithoutAccessingServices() {
    var repo = repository(RepositoryFormat.COMPOSER, RepositoryType.HOSTED);
    for (var method : java.util.List.of(POST, PUT, DELETE)) {
      assertThrows(RepositoryExceptions.MethodNotAllowed.class,
          () -> handler.handle(request(repo, method, "packages.json")));
    }
    verifyNoInteractions(hosted, proxy, group);
  }
}
