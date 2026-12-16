package com.github.klboke.kkrepo.server.routing.swift;

import static com.github.klboke.kkrepo.server.support.ProtocolRequests.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.http.HttpMethod.*;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.swift.SwiftExceptions;
import com.github.klboke.kkrepo.server.swift.SwiftService;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Part;
import java.util.Collection;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class SwiftProtocolHandlerTest {
  private static final String PATH = "Acme/Demo/1.2.3";
  private final RepositoryRuntime local = repository(RepositoryFormat.SWIFT, RepositoryType.HOSTED);
  private final SwiftService swift = mock(SwiftService.class);
  private final SwiftProtocolHandler handler = new SwiftProtocolHandler(swift, http());

  @Test
  void onlyLoginAcceptsPostAndNeverCachesTheResult() throws Exception {
    when(swift.login(local)).thenReturn(RepositoryResponse.noBody(200));
    var response = handler.handle(request(local, POST, "login"));
    assertEquals(200, response.getStatusCode().value());
    assertEquals("1", response.getHeaders().getFirst("Content-Version"));
    assertEquals("no-store", response.getHeaders().getCacheControl());
    var withQuery = request(local, POST, "login");
    servlet(withQuery).setQueryString("q=true");
    assertThrows(SwiftExceptions.MethodNotAllowed.class, () -> handler.handle(withQuery));
    assertThrows(SwiftExceptions.MethodNotAllowed.class, () -> handler.handle(request(local, POST, PATH)));
    assertThrows(SwiftExceptions.MethodNotAllowed.class, () -> handler.handle(request(local, DELETE, PATH)));
    assertThrows(RepositoryExceptions.MethodNotAllowed.class, () -> handler.handle(request(local, PATCH, PATH)));
    verify(swift).login(local);
    verifyNoMoreInteractions(swift);
  }

  @Test
  void mapsMultipartFailuresAfterPublishPreflight() {
    assertThrows(SwiftExceptions.ContentTooLarge.class, () -> handler.handle(brokenUpload(true)));
    assertThrows(SwiftExceptions.BadRequest.class, () -> handler.handle(brokenUpload(false)));
    verify(swift, times(2)).validatePublishRequest(local, PATH, null, null);
    verifyNoMoreInteractions(swift);
  }

  private RepositoryProtocolRequest brokenUpload(boolean tooLarge) {
    var servlet = new MockHttpServletRequest("PUT", "/repository/repo/" + PATH) {
      @Override
      public Collection<Part> getParts() throws ServletException {
        if (tooLarge) throw new IllegalStateException("size limit exceeded");
        throw new ServletException("invalid multipart request");
      }
    };
    return new RepositoryProtocolRequest(local, local.name(), PATH, PUT, servlet, "multipart/form-data", null);
  }
}
