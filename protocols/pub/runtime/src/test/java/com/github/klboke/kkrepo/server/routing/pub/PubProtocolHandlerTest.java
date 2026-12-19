package com.github.klboke.kkrepo.server.routing.pub;

import static com.github.klboke.kkrepo.server.support.ProtocolRequests.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.http.HttpMethod.*;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.server.pub.PubExceptions;
import com.github.klboke.kkrepo.server.pub.PubGroupService;
import com.github.klboke.kkrepo.server.pub.PubHostedService;
import com.github.klboke.kkrepo.server.pub.PubProxyService;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Part;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockPart;
import org.springframework.test.util.ReflectionTestUtils;

class PubProtocolHandlerTest {
  private static final String UPLOAD = "api/packages/versions/upload/session";
  private final PubHostedService hosted = mock(PubHostedService.class);
  private final PubProxyService proxy = mock(PubProxyService.class);
  private final PubGroupService group = mock(PubGroupService.class);
  private final PubProtocolHandler handler = new PubProtocolHandler(hosted, proxy, group, http());
  private final RepositoryRuntime local = repository(RepositoryFormat.PUB, RepositoryType.HOSTED);

  @Test
  void replicaRejectsGetAndHeadPublishRoutesBeforeOpeningASession() {
    ReflectionTestUtils.setField(handler, "readOnly", true);
    for (var method : new org.springframework.http.HttpMethod[]{GET, HEAD}) {
      for (String path : new String[]{"api/packages/versions/new", "api/packages/versions/finalize/session"}) {
        assertThrows(PubExceptions.MethodNotAllowed.class, () -> handler.handle(request(local, method, path)));
      }
    }
    verifyNoInteractions(hosted, proxy, group);
  }

  @Test
  void routesMetadataByRepositoryTypeAndKeepsHeadBodyless() throws Exception {
    var remote = repository(RepositoryFormat.PUB, RepositoryType.PROXY);
    var combined = repository(RepositoryFormat.PUB, RepositoryType.GROUP);
    when(hosted.get(eq(local), any(), eq(BASE_URL), eq(false))).thenReturn(content("local"));
    when(proxy.get(eq(remote), any(), eq(BASE_URL), eq(true)))
        .thenReturn(RepositoryResponse.noBody(200, 25, "application/json", null, null));
    when(group.get(eq(combined), any(), eq(BASE_URL), eq(false))).thenReturn(content("combined"));
    String path = "api/packages/demo";
    assertEquals("local", body(handler.handle(request(local, GET, path))));
    assertEquals("combined", body(handler.handle(request(combined, GET, path))));
    var head = handler.handle(request(remote, HEAD, path));
    assertEquals(25, head.getHeaders().getContentLength());
    assertNull(head.getBody());
    assertThrows(PubExceptions.PubNotFoundException.class, () -> handler.handle(request(remote, POST, UPLOAD)));
    assertThrows(PubExceptions.MethodNotAllowed.class, () -> handler.handle(request(local, POST, path)));
    assertThrows(RepositoryExceptions.MethodNotAllowed.class, () -> handler.handle(request(local, DELETE, path)));
  }

  @Test
  void uploadPrefersNamedFileAndPreservesFieldsAndPublisher() throws Exception {
    var context = request(local, POST, UPLOAD);
    var form = servlet(context);
    form.setAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE, new AuthenticatedSubject("Local", "alice", null, 17L, null));
    form.addPart(new MockPart("other", "other.tar.gz", new byte[] {1}));
    form.addPart(new MockPart("field", "测试".getBytes(StandardCharsets.UTF_8)));
    var file = new MockPart("file", "preferred.tar.gz", new byte[] {2});
    form.addPart(file);
    when(hosted.upload(local, "session", Map.of("field", "测试"), file, BASE_URL, "alice", 17L))
        .thenReturn(RepositoryResponse.noBody(303));
    assertEquals(303, handler.handle(context).getStatusCode().value());
  }

  @Test
  void fallsBackToFirstNonEmptyFileAndMapsReadFailures() throws Exception {
    var context = request(local, POST, UPLOAD);
    var form = servlet(context);
    form.addPart(new MockPart("file", "empty.tar.gz", new byte[0]));
    assertThrows(PubExceptions.BadRequestException.class, () -> handler.handle(context));
    var first = new MockPart("first", "first.tar.gz", new byte[] {1});
    form.addPart(first);
    form.addPart(new MockPart("second", "second.tar.gz", new byte[] {2}));
    when(hosted.upload(local, "session", Map.of(), first, BASE_URL, "anonymous", null))
        .thenReturn(RepositoryResponse.noBody(303)).thenThrow(new IOException("read error"));
    assertEquals(303, handler.handle(context).getStatusCode().value());
    var error = assertThrows(PubExceptions.BadRequestException.class, () -> handler.handle(context));
    assertEquals("Failed reading Pub multipart upload", error.getMessage());
  }

  @Test
  void distinguishesMalformedUploadsFromUnreadableFormFields() throws Exception {
    var invalid = new MockHttpServletRequest("POST", "/repository/repo/" + UPLOAD) {
      @Override
      public Collection<Part> getParts() throws ServletException {
        throw new ServletException("invalid form");
      }
    };
    var context = new RepositoryProtocolRequest(local, "repo", UPLOAD, POST, invalid, null, null);
    var error = assertThrows(PubExceptions.BadRequestException.class, () -> handler.handle(context));
    assertEquals("Invalid Pub multipart upload", error.getMessage());

    var upload = request(local, POST, UPLOAD);
    var field = mock(Part.class);
    when(field.getName()).thenReturn("field");
    when(field.getInputStream()).thenThrow(new IOException("unreadable"));
    servlet(upload).addPart(new MockPart("file", "demo.tar.gz", new byte[] {1}));
    servlet(upload).addPart(field);
    assertThrows(RepositoryExceptions.InvalidMultipartFields.class, () -> handler.handle(upload));
    verifyNoInteractions(hosted);
  }
}
