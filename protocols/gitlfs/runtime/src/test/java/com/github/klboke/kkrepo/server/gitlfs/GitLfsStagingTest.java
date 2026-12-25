package com.github.klboke.kkrepo.server.gitlfs;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.protocol.gitlfs.GitLfsException;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.staging.StagingService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class GitLfsStagingTest {
  private final RawHostedService hosted = mock(RawHostedService.class);
  private final StagingService staging = mock(StagingService.class);
  private final GitLfsStagingService service = new GitLfsStagingService(hosted, staging);
  private final GitLfsHostedService gitLfsHosted = mock(GitLfsHostedService.class);
  private final AssetDao assets = mock(AssetDao.class);
  private final GitLfsStagingContentAdapter adapter =
      new GitLfsStagingContentAdapter(gitLfsHosted, assets);
  private final RepositoryRuntime runtime = new RepositoryRuntime(
      1L, "lfs-hosted", RepositoryFormat.GITLFS, RepositoryType.HOSTED, "lfs-hosted",
      true, 1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());
  private final String oid = "a".repeat(64);

  @Test
  void stagesTheObjectOnlyAfterDigestVerification() throws Exception {
    when(hosted.storeStagedBlob(any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(blob(oid, 3L));
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setContent(new byte[] {1, 2, 3});
    request.setContentType("application/octet-stream");
    service.put(runtime, oid, "staging-1", request, subject(), "127.0.0.1");
    verify(staging).stageExternalBlob(
        eq(runtime), eq("staging-1"), eq("lfs/" + oid), eq(1L),
        eq("application/octet-stream"), any(), any(), eq("127.0.0.1"));
  }

  @Test
  void rejectsADigestMismatch() {
    when(hosted.storeStagedBlob(any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(blob("b".repeat(64), 3L));
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setContent(new byte[] {1, 2, 3});
    assertThrows(GitLfsException.class,
        () -> service.put(runtime, oid, "staging-1", request, subject(), "127.0.0.1"));
  }

  @Test
  void adapterPromotesObjectsAndRejectsExistingOnes() {
    StagingItemRecord item = new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.GITLFS, "lfs/" + oid, new byte[32], "ADD", "STAGED",
        1L, 1L, "application/octet-stream", 3L, oid, "3".repeat(32), "1".repeat(40),
        null, null, null, Map.of("gitLfsOid", oid), Instant.now(), Instant.now());
    assertEquals("published", adapter.promote(
        runtime, item, () -> new java.io.ByteArrayInputStream(new byte[] {1, 2, 3}),
        "alice", "127.0.0.1").orElseThrow());
    RepositoryRecord repository = new RepositoryRecord(
        1L, "lfs-hosted", RepositoryFormat.GITLFS, RepositoryType.HOSTED, "lfs-hosted",
        true, 1L, null, null, null, null, "ALLOW", true, Map.of());
    when(assets.findAssetByPath(1L, oid)).thenReturn(Optional.of(mock(AssetRecord.class)));
    assertTrue(adapter.validateItem(repository, item, null) != null);
  }

  private static AuthenticatedSubject subject() {
    return new AuthenticatedSubject(
        "Local", "alice", null, null,
        new com.github.klboke.kkrepo.auth.PermissionSubject("Local", "alice",
            java.util.Set.of(), null));
  }

  private static AssetBlobRecord blob(String sha256, long size) {
    Instant now = Instant.now();
    return new AssetBlobRecord(
        1L, 1L, "blob", new byte[32], "objects/blob", new byte[32], "1".repeat(40),
        sha256, "3".repeat(32), size, "application/octet-stream", "alice", "127.0.0.1",
        now, now, Map.of());
  }

  @Test
  void rejectsMalformedUploadsBeforeReadingTheBody() {
    MockHttpServletRequest unknownLength = new MockHttpServletRequest();
    assertEquals(411, assertThrows(GitLfsException.class, () -> service.put(
        runtime, oid, "staging-1", unknownLength, subject(), "127.0.0.1")).status());
    assertEquals(422, assertThrows(GitLfsException.class, () -> service.put(
        runtime, "not-an-oid", "staging-1", unknownLength, subject(), "127.0.0.1")).status());
    org.mockito.Mockito.verifyNoInteractions(hosted, staging);
  }

  @Test
  void onlyBatchUploadsCanStageLfsObjects() {
    assertEquals("lfs/" + oid, adapter.normalizePath("/lfs/" + oid).orElseThrow());
    for (String path : new String[] {null, "lfs/", "other/" + oid, "lfs/../" + oid}) {
      assertTrue(adapter.normalizePath(path).isEmpty());
    }
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> adapter.stage(
        runtime, "lfs/" + oid, new java.io.ByteArrayInputStream(new byte[] {1}), null,
        "alice", "127.0.0.1"));
    assertThrows(RepositoryExceptions.MethodNotAllowed.class,
        () -> adapter.delete(runtime, "lfs/" + oid));
  }

  @Test
  void promotionNeedsTheObjectIdAndAReadableBlob() {
    RepositoryRecord repository = mock(RepositoryRecord.class);
    assertTrue(adapter.validateItem(repository, item("DELETE", Map.of("gitLfsOid", oid)), null)
        .contains("deletions"));
    assertNull(adapter.validateItem(repository, item("ADD", Map.of("gitLfsOid", oid)), null));
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> adapter.promote(
        runtime, item("ADD", Map.of()), () -> new java.io.ByteArrayInputStream(new byte[] {1}),
        "alice", "127.0.0.1"));
    org.mockito.Mockito.verifyNoInteractions(gitLfsHosted);
    assertThrows(java.io.UncheckedIOException.class, () -> adapter.promote(
        runtime, item("ADD", Map.of("gitLfsOid", oid)), () -> brokenStream(), "alice", "127.0.0.1"));
  }

  private StagingItemRecord item(String action, Map<String, Object> attributes) {
    return new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.GITLFS, "lfs/" + oid, new byte[32], action, "STAGED",
        1L, 1L, "application/octet-stream", 3L, oid, "3".repeat(32), "1".repeat(40),
        null, null, null, attributes, Instant.now(), Instant.now());
  }

  /** A blob whose object-store connection breaks while the replay finishes reading it. */
  private static java.io.InputStream brokenStream() {
    return new java.io.ByteArrayInputStream(new byte[] {1}) {
      @Override
      public void close() throws java.io.IOException {
        throw new java.io.IOException("connection reset");
      }
    };
  }
}
