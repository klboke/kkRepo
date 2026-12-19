package com.github.klboke.kkrepo.server.routing.cargo;

import static com.github.klboke.kkrepo.server.support.ProtocolRequests.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.http.HttpMethod.*;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.protocol.cargo.CargoPath;
import com.github.klboke.kkrepo.server.cargo.CargoExceptions;
import com.github.klboke.kkrepo.server.cargo.CargoGroupService;
import com.github.klboke.kkrepo.server.cargo.CargoHostedService;
import com.github.klboke.kkrepo.server.cargo.CargoProxyService;
import com.github.klboke.kkrepo.server.cargo.CargoSearchQuery;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class CargoProtocolHandlerTest {
  private final CargoHostedService hosted = mock(CargoHostedService.class);
  private final CargoProxyService proxy = mock(CargoProxyService.class);
  private final CargoGroupService group = mock(CargoGroupService.class);
  private final CargoProtocolHandler handler = new CargoProtocolHandler(hosted, proxy, group, http());
  private final RepositoryRuntime local = repository(RepositoryFormat.CARGO, RepositoryType.HOSTED);

  @Test
  void searchBoundsAndDefaultsSurviveGetAndHeadDispatch() throws Exception {
    var aggregate = repository(RepositoryFormat.CARGO, RepositoryType.GROUP);
    var query = request(aggregate, GET, "api/v1/crates");
    servlet(query).setParameter("q", " demo ");
    servlet(query).setParameter("per_page", "10000");
    servlet(query).setParameter("page", "-4");
    when(group.get(eq(aggregate), argThat(p -> p.kind() == CargoPath.Kind.SEARCH), eq(BASE_URL),
        eq(new CargoSearchQuery("demo", 100, 1)), eq(false))).thenReturn(content("group"));
    assertEquals("group", body(handler.handle(query)));

    var remote = repository(RepositoryFormat.CARGO, RepositoryType.PROXY);
    var head = request(remote, HEAD, "api/v1/crates");
    servlet(head).setParameter("per_page", "bad");
    servlet(head).setParameter("page", "2");
    when(proxy.get(eq(remote), any(), eq(BASE_URL), eq(new CargoSearchQuery("", 10, 2)), eq(true)))
        .thenReturn(RepositoryResponse.noBody(200, 51, "application/json", null, null));
    var response = handler.handle(head);
    assertNull(response.getBody());
    assertEquals(51, response.getHeaders().getContentLength());

    when(hosted.get(eq(local), any(), eq(BASE_URL), eq(new CargoSearchQuery("", 10, 1)), eq(false)))
        .thenReturn(content("local"));
    assertEquals("local", body(handler.handle(request(local, GET, "api/v1/crates"))));
  }

  @Test
  void publishAndYankResponsesAreMaterializedBeforeReturning() throws Exception {
    var publish = request(local, PUT, "api/v1/crates/new");
    servlet(publish).setContent(new byte[] {1, 2});
    servlet(publish).setAttribute(ClientAddress.ATTRIBUTE, "192.0.2.9");
    when(hosted.publish(eq(local), any(), eq("anonymous"), eq("192.0.2.9"))).thenAnswer(call -> {
      assertArrayEquals(new byte[] {1, 2}, call.<InputStream>getArgument(1).readAllBytes());
      return content("{}");
    });
    assertArrayEquals("{}".getBytes(StandardCharsets.UTF_8), (byte[]) handler.handle(publish).getBody());
    var prefix = "api/v1/crates/demo/1.0.0/";
    when(hosted.yank(local, "demo", "1.0.0", false)).thenReturn(content("true"));
    when(hosted.yank(local, "demo", "1.0.0", true)).thenReturn(content("false"));
    assertEquals(4, handler.handle(request(local, PUT, prefix + "unyank")).getHeaders().getContentLength());
    assertEquals(5, handler.handle(request(local, DELETE, prefix + "yank")).getHeaders().getContentLength());
    assertThrows(CargoExceptions.MethodNotAllowed.class, () -> handler.handle(request(local, PUT, prefix + "yank")));
    assertThrows(CargoExceptions.MethodNotAllowed.class, () -> handler.handle(request(local, DELETE, prefix + "unyank")));
    assertThrows(RepositoryExceptions.MethodNotAllowed.class, () -> handler.handle(request(local, POST, "")));
  }
}
