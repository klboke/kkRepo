package com.github.klboke.kkrepo.server.routing.go;

import static com.github.klboke.kkrepo.server.support.ProtocolRequests.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.http.HttpMethod.*;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.server.goartifact.GoGroupService;
import com.github.klboke.kkrepo.server.goartifact.GoHostedService;
import com.github.klboke.kkrepo.server.goartifact.GoProxyService;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRequestAttributes;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;

class GoProtocolHandlerTest {
  private static final String PATH = "example.com/acme/demo/@v/list";
  private final GoHostedService hosted = mock(GoHostedService.class);
  private final GoProxyService proxy = mock(GoProxyService.class);
  private final GoGroupService group = mock(GoGroupService.class);
  private final GoProtocolHandler handler = new GoProtocolHandler(hosted, proxy, group, http());

  @Test
  void dispatchesTheCanonicalPathAndPreservesHeadLength() throws Exception {
    var remote = repository(RepositoryFormat.GO, RepositoryType.PROXY);
    var combined = repository(RepositoryFormat.GO, RepositoryType.GROUP);
    var get = request(remote, GET, "alias");
    servlet(get).setAttribute(RepositoryRequestAttributes.NORMALIZED_REPOSITORY_PATH, PATH);
    when(proxy.get(remote, PATH, false)).thenReturn(content("v1.0.0"));
    when(group.get(combined, PATH, true)).thenReturn(RepositoryResponse.noBody(200, 54, "text/plain", null, null));
    assertEquals("v1.0.0", body(handler.handle(get)));
    var head = handler.handle(request(combined, HEAD, PATH));
    assertNull(head.getBody());
    assertEquals(54, head.getHeaders().getContentLength());
    verifyNoInteractions(hosted);
  }

  @Test
  void handlesTheRepositoryRootAndRejectsUnsupportedWritesWithoutOpeningAnAsset() throws Exception {
    var local = repository(RepositoryFormat.GO, RepositoryType.HOSTED);
    assertTrue(body(handler.handle(request(local, GET, ""))).contains("repo"));
    assertNull(handler.handle(request(local, HEAD, "")).getBody());
    for (var method : List.of(POST, DELETE)) {
      assertThrows(RepositoryExceptions.MethodNotAllowed.class, () -> handler.handle(request(local, method, PATH)));
    }
    verifyNoInteractions(hosted, proxy, group);
  }

  @Test
  void forwardsTheHostedArchiveAndClientAddress() throws Exception {
    var local = repository(RepositoryFormat.GO, RepositoryType.HOSTED);
    var put = request(local, PUT, "v1.0.0.zip");
    servlet(put).setContent(new byte[] {1, 2});
    servlet(put).setAttribute(ClientAddress.ATTRIBUTE, "192.0.2.10");
    when(hosted.publish(eq(local), eq("v1.0.0.zip"), any(), eq("anonymous"), eq("192.0.2.10")))
        .thenAnswer(call -> {
          assertArrayEquals(new byte[] {1, 2}, call.<InputStream>getArgument(2).readAllBytes());
          return null;
        });
    assertEquals(201, handler.handle(put).getStatusCode().value());
    verify(hosted).publish(eq(local), eq("v1.0.0.zip"), any(), eq("anonymous"), eq("192.0.2.10"));
  }
}
