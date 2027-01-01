package com.github.klboke.kkrepo.server.routing.maven;

import static com.github.klboke.kkrepo.server.support.ProtocolRequests.body;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.content;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.http;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.repository;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.request;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.servlet;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.server.config.RepositoryUrlPrefix;
import com.github.klboke.kkrepo.server.maven.MavenGroupService;
import com.github.klboke.kkrepo.server.maven.MavenHostedService;
import com.github.klboke.kkrepo.server.maven.MavenProxyService;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.staging.ContentView;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;

class MavenProtocolHandlerTest {
  private static final String ARTIFACT = "org/demo/demo/1.0/demo-1.0.jar";
  private final MavenHostedService hosted = mock(MavenHostedService.class);
  private final MavenProxyService proxy = mock(MavenProxyService.class);
  private final MavenGroupService group = mock(MavenGroupService.class);
  private final MavenProtocolHandler handler = new MavenProtocolHandler(hosted, proxy, group, http());

  @Test
  void servesArtifactRangesButKeepsMetadataWhole() throws Exception {
    var upstream = repository(RepositoryFormat.MAVEN2, RepositoryType.PROXY);
    var get = request(upstream, HttpMethod.GET, ARTIFACT);
    servlet(get).addHeader(HttpHeaders.RANGE, "bytes=1-2");
    when(proxy.get(eq(upstream), argThat(path -> ARTIFACT.equals(path.path())), eq(false)))
        .thenReturn(content("abcd").withContentType("application/java-archive"));
    var partial = handler.handle(get);
    assertEquals(206, partial.getStatusCode().value());
    assertEquals("bc", body(partial));

    var aggregate = repository(RepositoryFormat.MAVEN2, RepositoryType.GROUP);
    String metadata = "org/demo/demo/maven-metadata.xml";
    var xml = request(aggregate, HttpMethod.GET, metadata);
    servlet(xml).addHeader(HttpHeaders.RANGE, "bytes=1-2");
    when(group.get(eq(aggregate), argThat(path -> metadata.equals(path.path())), eq(false)))
        .thenReturn(content("<metadata/>").withContentType("application/xml"));
    var whole = handler.handle(xml);
    assertEquals(200, whole.getStatusCode().value());
    assertEquals("<metadata/>", body(whole));
    verifyNoInteractions(hosted);
  }

  @Test
  void forwardsMetadataOnlyHeadRequestsAndRendersDirectoriesWithoutCallingServices() throws Exception {
    var repo = repository(RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    var directory = handler.handle(request(repo, HttpMethod.GET, "org/demo/"));
    var head = handler.handle(request(repo, HttpMethod.HEAD, "org/demo/"));
    assertEquals(directory.getHeaders().getContentLength(), head.getHeaders().getContentLength());
    assertNull(head.getBody());
    verifyNoInteractions(hosted, proxy, group);
    when(hosted.get(eq(repo), any(), eq(true), eq(ContentView.LIVE)))
        .thenReturn(RepositoryResponse.noBody(200, 42, "application/java-archive", null, null));
    var artifact = handler.handle(request(repo, HttpMethod.HEAD, ARTIFACT));
    assertEquals(42, artifact.getHeaders().getContentLength());
    assertNull(artifact.getBody());
  }

  @Test
  void honorsTheServletPrefixAndForwardsTheIdentityAndWriteStatus() throws Exception {
    var repo = repository(RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    var servlet = servlet(request(repo, HttpMethod.PUT, ARTIFACT));
    new RepositoryUrlPrefix("/pkg/maven").onStartup(servlet.getServletContext());
    servlet.setContextPath("/ctx");
    servlet.setRequestURI("/ctx/pkg/maven/repo/" + ARTIFACT);
    servlet.setContent(new byte[] {1, 2});
    servlet.setAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE,
        new AuthenticatedSubject("LOCAL", "alice", "realm", null, null));
    servlet.setRemoteAddr("192.0.2.1");
    var put = new RepositoryProtocolRequest(repo, repo.name(), ARTIFACT, HttpMethod.PUT, servlet,
        "application/java-archive", null);
    when(hosted.put(eq(repo), argThat(path -> ARTIFACT.equals(path.path())), any(),
        eq("application/java-archive"), eq("alice"), eq("192.0.2.1")))
        .thenReturn(RepositoryResponse.noBody(201));
    assertEquals(201, handler.handle(put).getStatusCode().value());

    when(hosted.delete(eq(repo), argThat(path -> ARTIFACT.equals(path.path()))))
        .thenReturn(RepositoryResponse.noBody(204));
    assertEquals(204, handler.handle(request(repo, HttpMethod.DELETE, ARTIFACT)).getStatusCode().value());
  }

  @Test
  void rejectsMissingAndMismatchedPathsAndUnsupportedMethodsBeforeDispatch() {
    var repo = repository(RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    var bad = request(repo, HttpMethod.GET, ARTIFACT);
    servlet(bad).setRequestURI("/repository/other/" + ARTIFACT);
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> handler.handle(bad));
    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> handler.handle(request(repo, HttpMethod.PUT, "")));
    for (var method : List.of(HttpMethod.POST, HttpMethod.PATCH)) {
      assertThrows(RepositoryExceptions.MethodNotAllowed.class,
          () -> handler.handle(request(repo, method, ARTIFACT)));
    }
    verifyNoInteractions(hosted, proxy, group);
  }
}
