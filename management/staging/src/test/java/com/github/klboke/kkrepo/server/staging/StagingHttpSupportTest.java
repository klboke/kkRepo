package com.github.klboke.kkrepo.server.staging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.staging.StagingService;
import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class StagingHttpSupportTest {
  private static final PermissionSubject ALICE =
      new PermissionSubject("Local", "alice", java.util.Set.of(), null);

  private final RepositoryRuntime runtime = runtime();
  private final StagingServiceImpl staging = mock(StagingServiceImpl.class);
  private final StagingHttpSupport support = new StagingHttpSupport(staging);

  @Test
  void requestsWithoutASelectorFallThroughToTheHandler() throws Exception {
    MockHttpServletRequest request =
        new MockHttpServletRequest("GET", "/repository/raw/docs/a.bin");

    assertTrue(support.dispatch(runtime, "docs/a.bin", request).isEmpty());
    verifyNoInteractions(staging);
  }

  @Test
  void stagedReadsServeTheContentAndHonourConditionalHead() throws Exception {
    byte[] body = {1, 2, 3};
    when(staging.getStagedContent(
        eq(runtime), eq("7"), eq("docs/a.bin"), eq(false), eq(ALICE), any()))
        .thenReturn(Optional.of(RepositoryResponse.ok(
            new ByteArrayInputStream(body), body.length, "text/plain", "etag", Instant.EPOCH)));

    var response = support.dispatch(runtime, "docs/a.bin", request("GET"));

    assertEquals(200, response.orElseThrow().getStatusCode().value());

    when(staging.getStagedContent(
        eq(runtime), eq("7"), eq("docs/a.bin"), eq(true), eq(ALICE), any()))
        .thenReturn(Optional.of(
            RepositoryResponse.noBody(200, body.length, "text/plain", "etag", Instant.EPOCH)));
    MockHttpServletRequest conditional = request("HEAD");
    conditional.addHeader("If-None-Match", "etag");

    var notModified = support.dispatch(runtime, "docs/a.bin", conditional);

    assertEquals(304, notModified.orElseThrow().getStatusCode().value());
  }

  @Test
  void stagedWritesReturnCreatedAndDeletesMapToTheirStatus() throws Exception {
    when(staging.putRequest(any(), eq("7"), eq("docs/a.bin"), any(), any(), any()))
        .thenReturn(new StagingService.StagingWriteResult(7L, 3L, "ADD", "sha", 3L));

    var put = support.dispatch(runtime, "docs/a.bin", request("PUT")).orElseThrow();

    assertEquals(201, put.getStatusCode().value());
    assertEquals("ADD", put.getHeaders().getFirst("X-KkRepo-Staging-Action"));

    when(staging.deleteRaw(any(), eq("7"), eq("docs/a.bin"), any(), any())).thenReturn(0);
    assertEquals(404,
        support.dispatch(runtime, "docs/a.bin", request("DELETE")).orElseThrow()
            .getStatusCode().value());

    when(staging.deleteRaw(any(), eq("7"), eq("docs/a.bin"), any(), any())).thenReturn(1);
    assertEquals(204,
        support.dispatch(runtime, "docs/a.bin", request("DELETE")).orElseThrow()
            .getStatusCode().value());
  }

  @Test
  void unsupportedStagingMethodsAreRejected() {
    assertThrows(RepositoryExceptions.MethodNotAllowed.class,
        () -> support.dispatch(runtime, "docs/a.bin", request("POST")));
    assertThrows(RepositoryExceptions.MethodNotAllowed.class,
        () -> support.dispatch(runtime, "docs/a.bin", request("PATCH")));
  }

  private static MockHttpServletRequest request(String method) {
    MockHttpServletRequest request =
        new MockHttpServletRequest(method, "/repository/raw/docs/a.bin");
    request.addHeader(StagingService.HEADER, "7");
    request.setAttribute(
        AuthenticatedSubject.REQUEST_ATTRIBUTE,
        new AuthenticatedSubject("Local", "alice", "local", null, ALICE));
    return request;
  }

  private static RepositoryRuntime runtime() {
    RepositoryRuntime runtime = mock(RepositoryRuntime.class);
    when(runtime.name()).thenReturn("raw");
    when(runtime.format()).thenReturn(RepositoryFormat.RAW);
    when(runtime.id()).thenReturn(1L);
    return runtime;
  }
}
