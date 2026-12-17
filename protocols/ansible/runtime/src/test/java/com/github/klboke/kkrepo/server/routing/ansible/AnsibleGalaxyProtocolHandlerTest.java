package com.github.klboke.kkrepo.server.routing.ansible;

import static com.github.klboke.kkrepo.server.support.ProtocolRequests.BASE_URL;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.body;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.content;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.http;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.repository;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.request;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.servlet;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.server.ansible.AnsibleGalaxyExceptions;
import com.github.klboke.kkrepo.server.ansible.AnsibleGalaxyMultipartReader;
import com.github.klboke.kkrepo.server.ansible.AnsibleGalaxyService;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;

class AnsibleGalaxyProtocolHandlerTest {
  private final AnsibleGalaxyService service = mock(AnsibleGalaxyService.class);
  private final AnsibleGalaxyMultipartReader multipart = mock(AnsibleGalaxyMultipartReader.class);
  private final AnsibleGalaxyProtocolHandler handler = new AnsibleGalaxyProtocolHandler(service, multipart, http());

  @Test
  void keepsRangesSpecificToBinaryResponses() throws Exception {
    var runtime = repository(RepositoryFormat.ANSIBLEGALAXY, RepositoryType.GROUP);
    String path = "api/v3/artifacts/acme-tools-1.0.0.tar.gz";
    var get = request(runtime, HttpMethod.GET, path);
    servlet(get).addHeader(HttpHeaders.RANGE, "bytes=1-2");
    when(service.get(runtime, path, null, BASE_URL, false, "anonymous"))
        .thenReturn(content("abc").withContentType("application/octet-stream"));
    var archive = handler.handle(get);
    assertEquals(206, archive.getStatusCode().value());
    assertEquals("bc", body(archive));

    var metadata = request(runtime, HttpMethod.GET, "api/v3/collections/");
    servlet(metadata).setQueryString("limit=1");
    servlet(metadata).addHeader(HttpHeaders.RANGE, "bytes=1-2");
    when(service.get(runtime, "api/v3/collections/", "limit=1", BASE_URL, false, "anonymous"))
        .thenReturn(content("{\"data\":[]}"));
    var page = handler.handle(metadata);
    assertEquals(200, page.getStatusCode().value());
    assertEquals("{\"data\":[]}", body(page));
  }

  @Test
  void rejectsUnsupportedRequestsBeforeReadingAnUpload() {
    var runtime = repository(RepositoryFormat.ANSIBLEGALAXY, RepositoryType.PROXY);
    String path = "api/v3/artifacts/collections/";
    assertThrows(AnsibleGalaxyExceptions.NotFound.class,
        () -> handler.handle(request(runtime, HttpMethod.POST, path)));
    assertThrows(AnsibleGalaxyExceptions.MethodNotAllowed.class,
        () -> handler.handle(request(runtime, HttpMethod.DELETE, path)));
    assertThrows(RepositoryExceptions.MethodNotAllowed.class,
        () -> handler.handle(request(runtime, HttpMethod.PATCH, path)));
    verifyNoInteractions(service, multipart);
  }
}
