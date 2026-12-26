package com.github.klboke.kkrepo.server.staging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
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

  @Test
  void postPublicationsAreStagedWhenTheFormatSupportsThem() throws Exception {
    when(staging.supportsPublication(runtime.format(), "docs/a.bin")).thenReturn(true);
    when(staging.putRequest(any(), eq("7"), eq("docs/a.bin"), any(), any(), any()))
        .thenReturn(new StagingService.StagingWriteResult(7L, 3L, "ADD", "sha", 3L));

    var response = support.dispatch(runtime, "docs/a.bin", request("POST"));

    assertEquals(201, response.orElseThrow().getStatusCode().value());
  }

  @Test
  void stagedReadsFallThroughWhenNothingIsStaged() throws Exception {
    when(staging.getStagedContent(any(), any(), any(), anyBoolean(), any(), any()))
        .thenReturn(Optional.empty());

    assertTrue(support.dispatch(runtime, "docs/a.bin", request("GET")).isEmpty());
  }

  @Test
  void stagedReadsServeHeadStreamingAndEmptyBodies() throws Exception {
    byte[] body = {1, 2, 3};
    when(staging.getStagedContent(
        eq(runtime), eq("7"), eq("docs/a.bin"), eq(true), eq(ALICE), any()))
        .thenReturn(Optional.of(
            RepositoryResponse.noBody(200, body.length, "text/plain", "etag", Instant.EPOCH)));

    var head = support.dispatch(runtime, "docs/a.bin", request("HEAD")).orElseThrow();

    assertEquals(200, head.getStatusCode().value());

    when(staging.getStagedContent(
        eq(runtime), eq("7"), eq("docs/a.bin"), eq(false), eq(ALICE), any()))
        .thenReturn(Optional.of(RepositoryResponse.ok(
            new ByteArrayInputStream(body), body.length, "text/plain", "etag", Instant.EPOCH)));
    MockHttpServletRequest conditional = request("GET");
    conditional.addHeader("If-None-Match", "etag");

    var notModified = support.dispatch(runtime, "docs/a.bin", conditional).orElseThrow();

    assertEquals(304, notModified.getStatusCode().value());

    var streamed = support.dispatch(runtime, "docs/a.bin", request("GET")).orElseThrow();
    java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
    ((org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody)
        streamed.getBody()).writeTo(output);

    assertTrue(java.util.Arrays.equals(body, output.toByteArray()));

    when(staging.getStagedContent(
        eq(runtime), eq("7"), eq("docs/b.bin"), eq(false), eq(ALICE), any()))
        .thenReturn(Optional.of(RepositoryResponse.noBody(200)));

    var empty = support.dispatch(runtime, "docs/b.bin", request("GET")).orElseThrow();

    assertEquals(null, empty.getBody());
  }

  @Test
  void anUnparseableContentTypeIsKeptVerbatim() throws Exception {
    when(staging.getStagedContent(
        eq(runtime), eq("7"), eq("docs/a.bin"), eq(true), eq(ALICE), any()))
        .thenReturn(Optional.of(
            RepositoryResponse.noBody(200, 3, "not-a-media-type", "etag", Instant.EPOCH)));

    var response = support.dispatch(runtime, "docs/a.bin", request("HEAD")).orElseThrow();

    assertEquals("not-a-media-type", response.getHeaders().getFirst("Content-Type"));
  }

  @Test
  void requestsWithoutAnAuthenticatedSubjectPassANullSubject() throws Exception {
    MockHttpServletRequest request =
        new MockHttpServletRequest("GET", "/repository/raw/docs/a.bin");
    request.addHeader(StagingService.HEADER, "7");
    when(staging.getStagedContent(
        eq(runtime), eq("7"), eq("docs/a.bin"), eq(false),
        org.mockito.ArgumentMatchers.isNull(), any()))
        .thenReturn(Optional.empty());

    assertTrue(support.dispatch(runtime, "docs/a.bin", request).isEmpty());
  }

  @Test
  void repositoryBaseUrlUsesTheForwardedPolicy() throws Exception {
    ForwardedHeaderPolicy policy = mock(ForwardedHeaderPolicy.class);
    when(policy.serverBaseUrl(any())).thenReturn("https://repo.example.com");
    StagingHttpSupport withPolicy = new StagingHttpSupport(staging, policy);
    when(staging.getStagedContent(any(), any(), any(), anyBoolean(), any(), any()))
        .thenReturn(Optional.empty());

    withPolicy.dispatch(runtime, "docs/a.bin", request("GET"));

    org.mockito.ArgumentCaptor<String> base =
        org.mockito.ArgumentCaptor.forClass(String.class);
    verify(staging).getStagedContent(
        eq(runtime), eq("7"), eq("docs/a.bin"), eq(false), eq(ALICE), base.capture());
    assertTrue(base.getValue().startsWith("https://repo.example.com"));
  }

  @Test
  void repositoryBaseUrlIncludesANonDefaultRequestPort() throws Exception {
    when(staging.getStagedContent(any(), any(), any(), anyBoolean(), any(), any()))
        .thenReturn(Optional.empty());
    MockHttpServletRequest request = request("GET");
    request.setServerPort(8080);

    support.dispatch(runtime, "docs/a.bin", request);

    org.mockito.ArgumentCaptor<String> base =
        org.mockito.ArgumentCaptor.forClass(String.class);
    verify(staging).getStagedContent(
        eq(runtime), eq("7"), eq("docs/a.bin"), eq(false), eq(ALICE), base.capture());
    assertTrue(base.getValue().contains(":8080"));
  }

  @Test
  void stagedGroupReadsServeTheStagedMemberAndHideRemovedMembers() throws Exception {
    RepositoryRuntime group = mock(RepositoryRuntime.class);
    RepositoryRuntime hosted = mock(RepositoryRuntime.class);
    when(group.isGroup()).thenReturn(true);
    when(staging.stagedGroup(group, "7", ALICE)).thenReturn(
        new StagingService.StagedGroup(List.of(hosted), false));
    when(staging.getStagedContentForGroupMember(
        eq(hosted), eq("7"), eq("docs/a.bin"), eq(false), eq(ALICE), any()))
        .thenReturn(Optional.of(RepositoryResponse.ok(
            new ByteArrayInputStream(new byte[] {1}), 1, "text/plain", "etag", Instant.EPOCH)));
    when(staging.liveGroupMemberRead(hosted, "docs/a.bin", false))
        .thenReturn(Optional.empty());

    var response = support.dispatch(group, "docs/a.bin", request("GET")).orElseThrow();

    assertEquals(200, response.getStatusCode().value());
    verify(staging, org.mockito.Mockito.never())
        .getStagedContent(eq(group), any(), any(), anyBoolean(), any(), any());

    when(staging.stagedGroup(group, "7", ALICE)).thenReturn(
        new StagingService.StagedGroup(List.of(), true));
    var removedOnly = support.dispatch(group, "docs/b.bin", request("GET")).orElseThrow();
    assertEquals(404, removedOnly.getStatusCode().value());
  }

  @Test
  void stagedGroupReadsHideStagedDeletesAndFallBackToLiveRawMembers() throws Exception {
    RepositoryRuntime group = mock(RepositoryRuntime.class);
    RepositoryRuntime first = mock(RepositoryRuntime.class);
    RepositoryRuntime second = mock(RepositoryRuntime.class);
    when(group.isGroup()).thenReturn(true);
    when(staging.stagedGroup(group, "7", ALICE))
        .thenReturn(new StagingService.StagedGroup(List.of(first, second), false));
    when(staging.getStagedContentForGroupMember(
        eq(first), eq("7"), eq("docs/a.bin"), eq(false), eq(ALICE), any()))
        .thenReturn(Optional.of(RepositoryResponse.noBody(404)));
    when(staging.getStagedContentForGroupMember(
        eq(second), eq("7"), eq("docs/a.bin"), eq(false), eq(ALICE), any()))
        .thenReturn(Optional.empty());
    when(staging.liveGroupMemberRead(second, "docs/a.bin", false))
        .thenReturn(Optional.of(RepositoryResponse.ok(
            new ByteArrayInputStream(new byte[] {1}), 1, "text/plain", "etag", Instant.EPOCH)));

    var response = support.dispatch(group, "docs/a.bin", request("GET")).orElseThrow();
    assertEquals(200, response.getStatusCode().value());

    when(staging.getStagedContentForGroupMember(
        eq(first), eq("7"), eq("docs/a.bin"), eq(true), eq(ALICE), any()))
        .thenReturn(Optional.of(RepositoryResponse.noBody(
            200, 1, "text/plain", "etag", Instant.EPOCH)));
    var head = support.dispatch(group, "docs/a.bin", request("HEAD")).orElseThrow();
    assertEquals(200, head.getStatusCode().value());

    when(staging.getStagedContentForGroupMember(
        eq(first), eq("7"), eq("docs/gone.bin"), eq(false), eq(ALICE), any()))
        .thenReturn(Optional.of(RepositoryResponse.noBody(404)));
    var onlyDeleted = support.dispatch(group, "docs/gone.bin", request("GET")).orElseThrow();
    assertEquals(404, onlyDeleted.getStatusCode().value());

    when(staging.liveGroupMemberRead(first, "docs/live.bin", true))
        .thenReturn(Optional.of(RepositoryResponse.noBody(
            200, 1, "text/plain", "etag", Instant.EPOCH)));
    var liveHead = support.dispatch(group, "docs/live.bin", request("HEAD")).orElseThrow();
    assertEquals(200, liveHead.getStatusCode().value());

    when(staging.stagedGroup(group, "7", ALICE)).thenReturn(
        new StagingService.StagedGroup(List.of(), false));
    assertTrue(support.dispatch(group, "docs/none.bin", request("GET")).isEmpty());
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
