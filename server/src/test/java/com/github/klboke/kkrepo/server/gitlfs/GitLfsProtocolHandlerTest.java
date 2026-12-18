package com.github.klboke.kkrepo.server.gitlfs;

import com.github.klboke.kkrepo.staging.StagingCredentialBinding;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.*;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.*;
import com.github.klboke.kkrepo.protocol.gitlfs.GitLfsException;
import com.github.klboke.kkrepo.server.RepositoryProtocolController;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.routing.*;
import com.github.klboke.kkrepo.server.routing.gitlfs.GitLfsProtocolHandler;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.securityscan.ArtifactDownloadPolicy;
import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class GitLfsProtocolHandlerTest {
  private static final String OID = "a".repeat(64);
  private static final String URL = "/repository/lfs/" + OID;
  private final GitLfsHostedService service = mock(GitLfsHostedService.class);
  private final BlobStorageRegistry stores = mock(BlobStorageRegistry.class);
  private final BlobStorage storage = mock(BlobStorage.class);
  private final ArtifactDownloadPolicy policy = mock(ArtifactDownloadPolicy.class);
  private final GitLfsStagingService staging = mock(GitLfsStagingService.class);
  private MockMvc mvc;

  @BeforeEach void setup() throws Exception {
    var runtime = new RepositoryRuntime(1, "lfs", RepositoryFormat.GITLFS, RepositoryType.HOSTED,
        "gitlfs-hosted", true, 1L, "ALLOW", null, null, false, null, null, null, null, null, List.of());
    var handler = new GitLfsProtocolHandler(service, stores, policy, new ObjectMapper());
    handler.setStagingService(staging);
    var dispatcher = mock(RepositoryProtocolDispatcher.class);
    org.mockito.stubbing.Answer<org.springframework.http.ResponseEntity<?>> dispatch = call -> {
      jakarta.servlet.http.HttpServletRequest request = call.getArgument(1);
      return handler.handle(new RepositoryProtocolRequest(runtime, "lfs",
          request.getRequestURI().substring("/repository/lfs/".length()),
          call.getArgument(2), request, null, null));
    };
    when(dispatcher.dispatchRead(eq("lfs"), any(), any())).thenAnswer(dispatch);
    when(dispatcher.dispatch(eq("lfs"), any(), any(), isNull())).thenAnswer(dispatch);
    mvc = MockMvcBuilders.standaloneSetup(new RepositoryProtocolController(dispatcher)).build();
    Instant time = Instant.parse("2026-01-01T00:00:00Z");
    var asset = new AssetRecord(3L, 1, 1L, 2L, RepositoryFormat.GITLFS, OID, new byte[32],
        OID, "gitlfs", "application/octet-stream", 6L, null, time, Map.of());
    var blob = new AssetBlobRecord(2L, 1, "blob://bucket/key", new byte[32], "key", new byte[32],
        "etag-sha1", OID, "md5", 6, "application/octet-stream", "alice", null, time, time, Map.of());
    when(service.asset(1, OID)).thenReturn(asset);
    when(service.blob(asset)).thenReturn(blob);
    when(stores.forBlobStoreId(1)).thenReturn(storage);
    when(storage.get(any())).thenAnswer(call -> Optional.of(new ByteArrayInputStream("abcdef".getBytes())));
    when(storage.getRange(any(), eq(1L), eq(3L))).thenAnswer(call -> Optional.of(new ByteArrayInputStream("bcd".getBytes())));
  }

  private org.springframework.mock.web.MockHttpServletResponse perform(
      org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request) throws Exception {
    var result = mvc.perform(request).andReturn();
    if (result.getRequest().isAsyncStarted()) result = mvc.perform(asyncDispatch(result)).andReturn();
    return result.getResponse();
  }
  @Test void getUsesControllerStreamingContractAndRangeOpensOnlyRequestedBytes() throws Exception {
    var full = perform(get(URL));
    assertEquals(200, full.getStatus());
    assertEquals("abcdef", full.getContentAsString());
    var partial = perform(get(URL).header("Range", "bytes=1-3"));
    assertEquals(206, partial.getStatus());
    assertEquals("bytes 1-3/6", partial.getHeader("Content-Range"));
    assertEquals("bcd", partial.getContentAsString());
    verify(storage).getRange(any(), eq(1L), eq(3L));
    verify(policy, times(2)).beforeReadFromRepository(3, 2, 1);
  }
  @Test void headAndConditionalGetStillCheckPolicyWithoutOpeningBytes() throws Exception {
    var head = perform(head(URL));
    assertEquals(200, head.getStatus());
    assertEquals("6", head.getHeader("Content-Length"));
    assertEquals(304, perform(get(URL).header("If-None-Match", "\"etag-sha1\"")).getStatus());
    verify(policy, times(2)).beforeReadFromRepository(3, 2, 1);
    verifyNoInteractions(storage);
  }
  @Test void missingObjectReturnsLfsJsonThroughTypedGetController() throws Exception {
    when(service.asset(1, OID)).thenThrow(new GitLfsException(404, "Not found"));
    var missing = perform(get(URL));
    assertEquals(404, missing.getStatus());
    assertEquals("application/vnd.git-lfs+json", missing.getContentType());
    assertEquals("Not found", new ObjectMapper().readTree(missing.getContentAsString()).path("message").asText());
  }
  @Test void invalidRangeIs416AndIfRangeMismatchFallsBackToFullObject() throws Exception {
    var invalid = perform(get(URL).header("Range", "bytes=10-12"));
    assertEquals(416, invalid.getStatus());
    assertEquals("bytes */6", invalid.getHeader("Content-Range"));
    var result = perform(get(URL).header("Range", "bytes=1-3").header("If-Range", "\"old\""));
    assertEquals(200, result.getStatus());
    assertEquals("abcdef", result.getContentAsString());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"GET, /verify", "HEAD, /verify", "PUT, /verify",
      "DELETE, /verify", "POST, ''", "DELETE, ''"})
  void unsupportedMethodsAdvertiseTheMethodsOfTheTargetRoute(String method, String suffix) throws Exception {
    var response = perform(request(HttpMethod.valueOf(method), URL + suffix));
    assertEquals(405, response.getStatus());
    assertEquals(suffix.isEmpty() ? "GET,HEAD,PUT" : "POST", response.getHeader("Allow"));
    if (method.equals("HEAD")) assertEquals(0, response.getContentAsByteArray().length);
    else assertTrue(response.getContentAsString().contains("message"));
    verifyNoInteractions(service, storage, policy);
  }

  @Test void querySelectorStagesLfsUploadsInsteadOfPublishingLive() throws Exception {
    var subject = subject();
    var response = perform(put(URL + "?stagingSession=7")
        .requestAttr(com.github.klboke.kkrepo.server.security.AuthenticatedSubject.REQUEST_ATTRIBUTE, subject)
        .content(new byte[] {1, 2, 3}));
    assertEquals(200, response.getStatus());
    verify(staging).put(eq(lfsRepository()), eq(OID), eq("7"), any(), eq(subject), any());
    verify(service, never()).put(any(), any(), any());
  }

  @Test void boundStagingCredentialStagesLfsUploadsWithoutAnyHeader() throws Exception {
    var subject = subject();
    var response = perform(put(URL)
        .requestAttr(com.github.klboke.kkrepo.server.security.AuthenticatedSubject.REQUEST_ATTRIBUTE, subject)
        .requestAttr(com.github.klboke.kkrepo.staging.StagingCredentialBinding.SESSION_ATTRIBUTE, "7")
        .content(new byte[] {1, 2, 3}));
    assertEquals(200, response.getStatus());
    verify(staging).put(eq(lfsRepository()), eq(OID), eq("7"), any(), eq(subject), any());
    verify(service, never()).put(any(), any(), any());
  }

  @Test void withoutASelectorTheUploadStaysOnTheLiveService() throws Exception {
    var response = perform(put(URL).content(new byte[] {1, 2, 3}));
    assertEquals(200, response.getStatus());
    verify(service).put(eq(lfsRepository()), eq(OID), any());
    verifyNoInteractions(staging);
  }

  @Test void conflictingSelectorsKeepTheGitLfsErrorFormat() throws Exception {
    var response = perform(put(URL + "?stagingSession=8")
        .header("X-KkRepo-Staging", "7")
        .content(new byte[] {1, 2, 3}));
    assertEquals(400, response.getStatus());
    assertEquals("application/vnd.git-lfs+json", response.getContentType());
    verifyNoInteractions(staging, service);
  }

  private static com.github.klboke.kkrepo.server.security.AuthenticatedSubject subject() {
    return new com.github.klboke.kkrepo.server.security.AuthenticatedSubject(
        "Local", "alice", "local", null,
        new com.github.klboke.kkrepo.auth.PermissionSubject("Local", "alice", Set.of(), null));
  }

  private static com.github.klboke.kkrepo.server.runtime.RepositoryRuntime lfsRepository() {
    return new com.github.klboke.kkrepo.server.runtime.RepositoryRuntime(
        1, "lfs", com.github.klboke.kkrepo.core.RepositoryFormat.GITLFS,
        com.github.klboke.kkrepo.core.RepositoryType.HOSTED, "gitlfs-hosted", true, 1L, "ALLOW",
        null, null, false, null, null, null, null, null, java.util.List.of());
  }
}
