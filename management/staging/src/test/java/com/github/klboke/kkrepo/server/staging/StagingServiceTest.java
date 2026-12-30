package com.github.klboke.kkrepo.server.staging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BlobReferenceDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityAuditDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingManifestRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingReportRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingRepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingSessionRecord;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import com.github.klboke.kkrepo.server.security.SecurityPayloads.UserView;
import com.github.klboke.kkrepo.server.transaction.TransientTransactionRetry;
import com.github.klboke.kkrepo.staging.StagingContentAdapter;
import com.github.klboke.kkrepo.staging.StagingService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Unit tests of the hosted staging core. They pin input validation, the freeze conflict rule, the
 * report model and the failure semantics; the end-to-end guarantees are proven over real HTTP and
 * real databases by the server module runtime tests.
 */
class StagingServiceTest {
  private static final PermissionSubject ALICE =
      new PermissionSubject("Local", "alice", Set.of(), null);
  private static final String SHA = "a".repeat(64);

  // ---------------------------------------------------------------------------------------------
  // Creation
  // ---------------------------------------------------------------------------------------------

  @Test
  void creationLocksTargetRepositoriesBeforeInsertingTheSession() {
    Fixture fixture = new Fixture();
    when(fixture.staging.findSessionByName("release-1")).thenReturn(Optional.empty());
    when(fixture.repositories.findByName("raw")).thenReturn(Optional.of(fixture.repository));
    when(fixture.staging.lockRepositories(anyCollection())).thenReturn(List.of(1L));
    when(fixture.staging.insertSession(any())).thenReturn(1L);

    fixture.service.create(
        new StagingService.CreateSessionRequest("release-1", List.of("raw"), null, null, Map.of()),
        ALICE, "127.0.0.1");

    ArgumentCaptor<StagingSessionRecord> inserted =
        ArgumentCaptor.forClass(StagingSessionRecord.class);
    var inOrder = org.mockito.Mockito.inOrder(fixture.staging);
    inOrder.verify(fixture.staging).lockRepositories(List.of(1L));
    inOrder.verify(fixture.staging).insertSession(inserted.capture());
    inOrder.verify(fixture.staging).addRepository(1L, 1L, "raw");
    assertEquals(StagingDao.SESSION_OPEN, inserted.getValue().state());
  }

  @Test
  void creationFailsWhenATargetRepositoryWasDeletedConcurrently() {
    Fixture fixture = new Fixture();
    when(fixture.staging.findSessionByName("release-1")).thenReturn(Optional.empty());
    when(fixture.repositories.findByName("raw")).thenReturn(Optional.of(fixture.repository));
    // The deletion won the race: the locked read no longer finds the row.
    when(fixture.staging.lockRepositories(anyCollection())).thenReturn(List.of());

    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> fixture.service.create(
            new StagingService.CreateSessionRequest(
                "release-1", List.of("raw"), null, null, Map.of()),
            ALICE, "127.0.0.1"));

    assertEquals(HttpStatus.NOT_FOUND, error.getStatusCode());
    verify(fixture.staging, never()).insertSession(any());
  }

  @Test
  void creationRefusesTargetsTheFirstReleaseDoesNotStage() {
    Fixture fixture = new Fixture();
    RepositoryRecord snapshotMaven = new RepositoryRecord(
        2L, "maven-snap", RepositoryFormat.MAVEN2, RepositoryType.HOSTED, "maven-hosted", true,
        1L, null, null, "SNAPSHOT", null, "ALLOW", true, Map.of());
    RepositoryRecord proxy = new RepositoryRecord(
        3L, "npm-up", RepositoryFormat.NPM, RepositoryType.PROXY, "npm-proxy", true,
        1L, null, null, "https://registry.npmjs.org", null, "ALLOW", true, Map.of());
    when(fixture.staging.findSessionByName(anyString())).thenReturn(Optional.empty());
    when(fixture.repositories.findByName("maven-snap")).thenReturn(Optional.of(snapshotMaven));
    when(fixture.repositories.findByName("npm-up")).thenReturn(Optional.of(proxy));

    assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
        () -> fixture.service.create(
            new StagingService.CreateSessionRequest(
                "release-1", List.of("maven-snap"), null, null, Map.of()),
            ALICE, "127.0.0.1")).getStatusCode());
    assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
        () -> fixture.service.create(
            new StagingService.CreateSessionRequest(
                "release-1", List.of("npm-up"), null, null, Map.of()),
            ALICE, "127.0.0.1")).getStatusCode());
    verify(fixture.staging, never()).insertSession(any());
  }

  @Test
  void creationAcceptsMavenHostedReleaseTargets() {
    Fixture fixture = new Fixture();
    RepositoryRecord releaseMaven = new RepositoryRecord(
        2L, "maven-rel", RepositoryFormat.MAVEN2, RepositoryType.HOSTED, "maven-hosted", true,
        1L, null, null, "RELEASE", null, "ALLOW", true, Map.of());
    when(fixture.staging.findSessionByName("libs")).thenReturn(Optional.empty());
    when(fixture.repositories.findByName("maven-rel")).thenReturn(Optional.of(releaseMaven));
    when(fixture.staging.lockRepositories(anyCollection())).thenReturn(List.of(2L));
    when(fixture.staging.insertSession(any())).thenReturn(1L);

    fixture.service.create(
        new StagingService.CreateSessionRequest("libs", List.of("maven-rel"), null, null, Map.of()),
        ALICE, "127.0.0.1");

    verify(fixture.staging).addRepository(1L, 2L, "maven2");
  }

  // ---------------------------------------------------------------------------------------------
  // Freeze
  // ---------------------------------------------------------------------------------------------

  @Test
  void freezeWritesTheManifestInTheSameTransactionAsTheStateChange() {
    Fixture fixture = new Fixture();
    fixture.session.set(fixture.session(StagingDao.SESSION_OPEN, 0));
    StagingItemRecord item = fixture.item(StagingDao.ITEM_ADD, null, null);
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockRepositories(anyCollection())).thenReturn(List.of(1L));
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin")).thenReturn(Optional.empty());
    when(fixture.staging.findManifestBySession(1L)).thenReturn(Optional.empty());
    when(fixture.staging.insertManifest(any())).thenReturn(9L);

    fixture.service.freeze(1L, ALICE, "127.0.0.1");

    assertEquals(StagingDao.SESSION_FROZEN, fixture.session.get().state());
    ArgumentCaptor<StagingManifestRecord> manifest =
        ArgumentCaptor.forClass(StagingManifestRecord.class);
    verify(fixture.staging).insertManifest(manifest.capture());
    assertEquals(StagingServiceImpl.sha256Hex(StagingServiceImpl.manifestText(List.of(item), Map.of(1L, "raw"))), manifest.getValue().manifestSha256());
    assertTrue(manifest.getValue().manifest().contains("docs/a.bin"));
    assertEquals(1, manifest.getValue().itemCount());
  }

  @Test
  void freezeReturns409AndNamesThePathWhenLiveContentChangedAfterStaging() {
    Fixture fixture = new Fixture();
    fixture.session.set(fixture.session(StagingDao.SESSION_OPEN, 0));
    // Staged as a replacement of "b"; the live file now has different bytes.
    StagingItemRecord item = fixture.item(StagingDao.ITEM_REPLACE, SHA, 5L);
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockRepositories(anyCollection())).thenReturn(List.of(1L));
    AssetRecord live = fixture.liveAsset("c".repeat(64), 6L);
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin")).thenReturn(Optional.of(live));

    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> fixture.service.freeze(1L, ALICE, "127.0.0.1"));

    assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
    assertTrue(error.getReason().contains("docs/a.bin"));
    assertEquals(StagingDao.SESSION_OPEN, fixture.session.get().state());
    verify(fixture.staging, never()).insertManifest(any());
  }

  @Test
  void freezeAcceptsLiveContentThatAlreadyEqualsTheStagedBytes() {
    Fixture fixture = new Fixture();
    fixture.session.set(fixture.session(StagingDao.SESSION_OPEN, 0));
    StagingItemRecord item = fixture.item(StagingDao.ITEM_ADD, SHA, 5L);
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockRepositories(anyCollection())).thenReturn(List.of(1L));
    AssetRecord live = fixture.liveAsset(SHA, 5L);
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin")).thenReturn(Optional.of(live));
    when(fixture.staging.findManifestBySession(1L)).thenReturn(Optional.empty());

    fixture.service.freeze(1L, ALICE, "127.0.0.1");

    assertEquals(StagingDao.SESSION_FROZEN, fixture.session.get().state());
  }

  @Test
  void freezeRefusesAnEmptySession() {
    Fixture fixture = new Fixture();
    fixture.session.set(fixture.session(StagingDao.SESSION_OPEN, 0));
    when(fixture.staging.listItems(1L)).thenReturn(List.of());

    assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
        () -> fixture.service.freeze(1L, ALICE, "127.0.0.1")).getStatusCode());
    assertEquals(StagingDao.SESSION_OPEN, fixture.session.get().state());
  }

  // ---------------------------------------------------------------------------------------------
  // Preflight
  // ---------------------------------------------------------------------------------------------

  @Test
  void preflightRequiresAFrozenSessionAndChangesNoState() {
    Fixture fixture = new Fixture();
    fixture.session.set(fixture.session(StagingDao.SESSION_OPEN, 0));

    assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
        () -> fixture.service.preflight(1L, ALICE, "127.0.0.1")).getStatusCode());

    fixture.session.set(fixture.session(StagingDao.SESSION_FROZEN, 1));
    StagingItemRecord item = fixture.item(StagingDao.ITEM_ADD, null, null);
    fixture.frozenManifest(List.of(item));
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.assets.lockLiveBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, SHA, 5L)));
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin")).thenReturn(Optional.empty());

    StagingService.StagingReport report = fixture.service.preflight(1L, ALICE, "127.0.0.1");

    assertTrue(report.successful());
    assertEquals(StagingDao.REPORT_PREFLIGHT, report.kind());
    // Preflight stores a report and changes no state.
    assertEquals(StagingDao.SESSION_FROZEN, fixture.session.get().state());
    verify(fixture.staging).insertReport(any());
  }

  @Test
  void preflightReportsAnAddConflictWhenADifferentLiveAssetOwnsThePath() {
    Fixture fixture = new Fixture();
    fixture.session.set(fixture.session(StagingDao.SESSION_FROZEN, 1));
    StagingItemRecord item = fixture.item(StagingDao.ITEM_ADD, SHA, 5L);
    fixture.frozenManifest(List.of(item));
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.assets.lockLiveBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, SHA, 5L)));
    AssetRecord live = fixture.liveAsset("b".repeat(64), 5L);
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin")).thenReturn(Optional.of(live));

    StagingService.StagingReport report = fixture.service.preflight(1L, ALICE, "127.0.0.1");

    assertFalse(report.successful());
    assertTrue(report.error().contains("different live file"));
  }

  // ---------------------------------------------------------------------------------------------
  // Promotion
  // ---------------------------------------------------------------------------------------------

  @Test
  void promotionAppliesTheStagedAddAndReleasesTheStagingBlobReference() {
    Fixture fixture = new Fixture();
    fixture.session.set(fixture.session(StagingDao.SESSION_FROZEN, 1));
    StagingItemRecord item = fixture.item(StagingDao.ITEM_ADD, null, null);
    fixture.frozenManifest(List.of(item));
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockRepositoriesShared(anyCollection())).thenReturn(List.of(1L));
    when(fixture.assets.lockLiveBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, SHA, 5L)));
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin")).thenReturn(Optional.empty());

    StagingService.StagingReport report = fixture.service.promote(1L, ALICE, "127.0.0.1");

    assertTrue(report.successful());
    assertEquals(StagingDao.REPORT_PROMOTION, report.kind());
    assertEquals("added", report.items().get(0).get("result"));
    assertEquals(StagingDao.SESSION_PROMOTED, fixture.session.get().state());
    verify(fixture.raw).publish(fixture.runtime, item, fixture.blob(11L, SHA, 5L), false);
    verify(fixture.raw).published(fixture.runtime, List.of(item));
    verify(fixture.blobReferences).releaseOwner(StagingServiceImpl.BLOB_OWNER_TYPE, item.id());
    verify(fixture.staging).deleteItems(1L);
    verify(fixture.staging).removeRepositories(1L);
  }

  @Test
  void promotionReportsIdenticalLiveContentAsUnchangedWithoutTouchingTheLiveRow() {
    Fixture fixture = new Fixture();
    fixture.session.set(fixture.session(StagingDao.SESSION_FROZEN, 1));
    StagingItemRecord item = fixture.item(StagingDao.ITEM_ADD, SHA, 5L);
    fixture.frozenManifest(List.of(item));
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockRepositoriesShared(anyCollection())).thenReturn(List.of(1L));
    when(fixture.assets.lockLiveBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, SHA, 5L)));
    AssetRecord live = fixture.liveAsset(SHA, 5L);
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin")).thenReturn(Optional.of(live));

    StagingService.StagingReport report = fixture.service.promote(1L, ALICE, "127.0.0.1");

    assertTrue(report.successful());
    assertEquals("unchanged", report.items().get(0).get("result"));
    verify(fixture.raw, never()).publish(any(), any(), any(), anyBoolean());
    verify(fixture.staging).deleteItems(1L);
    verify(fixture.staging).removeRepositories(1L);
  }

  @Test
  void promotionTakesSharedRepositoryLocksSoNormalUploadsContinue() {
    Fixture fixture = new Fixture();
    fixture.session.set(fixture.session(StagingDao.SESSION_FROZEN, 1));
    StagingItemRecord item = fixture.item(StagingDao.ITEM_ADD, null, null);
    fixture.frozenManifest(List.of(item));
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockRepositoriesShared(anyCollection())).thenReturn(List.of(1L));
    when(fixture.assets.lockLiveBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, SHA, 5L)));
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin")).thenReturn(Optional.empty());

    fixture.service.promote(1L, ALICE, "127.0.0.1");

    verify(fixture.staging).lockRepositoriesShared(List.of(1L));
    verify(fixture.staging, never()).lockRepositories(anyCollection());
  }

  @Test
  void promotionRefusesAStaleManifestAndLeavesTheSessionFrozen() {
    Fixture fixture = new Fixture();
    fixture.session.set(fixture.session(StagingDao.SESSION_FROZEN, 1));
    StagingItemRecord item = fixture.item(StagingDao.ITEM_ADD, null, null);
    // The manifest was written for a different item list than the one on disk now.
    when(fixture.staging.lockManifestBySession(1L)).thenReturn(Optional.of(
        new StagingManifestRecord(9L, 1L, "f".repeat(64), "item\u0000stale", 1, Instant.now())));
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));

    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));

    assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
    assertEquals(StagingDao.SESSION_FROZEN, fixture.session.get().state());
  }

  @Test
  void promotionStaysFrozenWithAFailureReportWhenAConflictIsFound() {
    Fixture fixture = new Fixture();
    fixture.session.set(fixture.session(StagingDao.SESSION_FROZEN, 1));
    StagingItemRecord item = fixture.item(StagingDao.ITEM_ADD, SHA, 5L);
    fixture.frozenManifest(List.of(item));
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockRepositoriesShared(anyCollection())).thenReturn(List.of(1L));
    when(fixture.assets.lockLiveBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, SHA, 5L)));
    // An ADD whose path is owned by different live content is a conflict.
    AssetRecord live = fixture.liveAsset("b".repeat(64), 5L);
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin")).thenReturn(Optional.of(live));

    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));

    assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
    assertEquals(StagingDao.SESSION_FROZEN, fixture.session.get().state());
    ArgumentCaptor<StagingReportRecord> report =
        ArgumentCaptor.forClass(StagingReportRecord.class);
    verify(fixture.staging).insertReport(report.capture());
    assertEquals(StagingDao.REPORT_PROMOTION, report.getValue().kind());
    assertFalse(report.getValue().successful());
  }

  @Test
  void promotionRechecksEachUploaderRightsAtPromotionTime() {
    Fixture fixture = new Fixture();
    fixture.session.set(fixture.session(StagingDao.SESSION_FROZEN, 1));
    StagingItemRecord item = fixture.item(StagingDao.ITEM_ADD, null, null);
    fixture.frozenManifest(List.of(item));
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockRepositoriesShared(anyCollection())).thenReturn(List.of(1L));
    // The author was disabled after staging: no user row, so no right to publish.
    when(fixture.security.findUser("Local", "alice")).thenReturn(Optional.empty());

    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));

    assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
    assertTrue(String.valueOf(error.getReason()).contains("no longer has the right"),
        "reason was: " + error.getReason());
    assertEquals(StagingDao.SESSION_FROZEN, fixture.session.get().state());
    verify(fixture.raw, never()).publish(any(), any(), any(), anyBoolean());
  }

  @Test
  void promotionNamesTheFrozenFileWhoseRowIsMissing() {
    Fixture fixture = new Fixture();
    fixture.session.set(fixture.session(StagingDao.SESSION_FROZEN, 1));
    fixture.frozenManifest(List.of(fixture.item(StagingDao.ITEM_ADD, null, null)));
    when(fixture.staging.listItems(1L)).thenReturn(List.of());

    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));

    assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
    assertTrue(error.getReason().contains("raw/docs/a.bin"), error.getReason());
    ArgumentCaptor<StagingReportRecord> report = ArgumentCaptor.forClass(StagingReportRecord.class);
    verify(fixture.staging).insertReport(report.capture());
    Map<?, ?> row = (Map<?, ?>) ((List<?>) report.getValue().report().get("items")).get(0);
    assertEquals("docs/a.bin", row.get("path"));
    assertEquals("ADD", row.get("action"));
    assertEquals("conflict", row.get("result"));
  }

  @Test
  void promotionRefusesARowThatTheManifestDoesNotHold() {
    Fixture fixture = new Fixture();
    fixture.session.set(fixture.session(StagingDao.SESSION_FROZEN, 1));
    fixture.frozenManifest(List.of());
    when(fixture.staging.listItems(1L))
        .thenReturn(List.of(fixture.item(StagingDao.ITEM_ADD, null, null)));

    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));

    assertTrue(error.getReason().contains("not part of the frozen manifest"), error.getReason());
    verify(fixture.raw, never()).publish(any(), any(), any(), anyBoolean());
  }

  /** The live upload commits between the check of an absent path and the insert. */
  @Test
  void anAdditionThatLosesTheInsertIsUnchangedOrAConflictButNeverOverwrites() {
    for (String winner : List.of(SHA, "b".repeat(64))) {
      Fixture fixture = new Fixture();
      fixture.session.set(fixture.session(StagingDao.SESSION_FROZEN, 1));
      StagingItemRecord item = fixture.item(StagingDao.ITEM_ADD, null, null);
      fixture.frozenManifest(List.of(item));
      when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
      when(fixture.assets.lockLiveBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, SHA, 5L)));
      AssetRecord live = fixture.liveAsset(winner, 5L);
      when(fixture.assets.findAssetByPath(1L, "docs/a.bin"))
          .thenReturn(Optional.empty(), Optional.of(live));
      when(fixture.raw.publish(any(), any(), any(), eq(false))).thenReturn(false);

      if (winner.equals(SHA)) {
        var report = fixture.service.promote(1L, ALICE, "127.0.0.1");
        assertEquals("unchanged", report.items().get(0).get("result"));
      } else {
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
            () -> fixture.service.promote(1L, ALICE, "127.0.0.1")).getStatusCode());
        assertEquals(StagingDao.SESSION_FROZEN, fixture.session.get().state());
      }
      verify(fixture.raw, never()).publish(any(), any(), any(), eq(true));
    }
  }

  @Test
  void preflightNamesTheReasonWhyAFrozenFileCannotBePublished() {
    Map<String, java.util.function.Consumer<Fixture>> changes = Map.of(
        "not part of this staging session",
        fixture -> when(fixture.staging.listRepositories(1L)).thenReturn(List.of()),
        "The first release stages",
        fixture -> when(fixture.repositories.findByIds(any())).thenReturn(List.of(new RepositoryRecord(
            1L, "raw", RepositoryFormat.NPM, RepositoryType.HOSTED, "npm-hosted", true,
            1L, null, null, null, null, "ALLOW", true, Map.of()))),
        "staged blob is missing",
        fixture -> when(fixture.assets.lockLiveBlobById(11L)).thenReturn(Optional.empty()),
        "changed after it was staged",
        fixture -> {
          AssetRecord live = fixture.liveAsset("c".repeat(64), 5L);
          when(fixture.assets.findAssetByPath(1L, "docs/a.bin")).thenReturn(Optional.of(live));
        });
    changes.forEach((reason, change) -> {
      Fixture fixture = new Fixture();
      fixture.session.set(fixture.session(StagingDao.SESSION_FROZEN, 1));
      StagingItemRecord item = fixture.item(StagingDao.ITEM_REPLACE, "b".repeat(64), 5L);
      fixture.frozenManifest(List.of(item));
      when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
      when(fixture.assets.lockLiveBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, SHA, 5L)));
      change.accept(fixture);

      StagingService.StagingReport report = fixture.service.preflight(1L, ALICE, "127.0.0.1");

      assertFalse(report.successful());
      assertTrue(report.error().contains(reason), report.error());
    });
  }

  @Test
  void theManifestKeepsOneLinePerFileWhateverItsPathHolds() {
    StagingItemRecord item = new Fixture().item(StagingDao.ITEM_ADD, null, null);
    StagingItemRecord odd = new StagingItemRecord(
        item.id(), 1L, 1L, item.format(), "a\nb\r\u001Fc\\d", item.logicalPathHash(), item.action(),
        item.status(), 1L, 11L, item.contentType(), 5L, SHA, item.md5(), item.sha1(), "a", null, null,
        item.attributes(), item.createdAt(), item.updatedAt());

    String manifest = StagingServiceImpl.manifestText(List.of(odd, item), Map.of(1L, "raw"));

    assertEquals(2, manifest.lines().count());
    assertTrue(manifest.contains("a\\nb\\r\\u001Fc\\\\d"), manifest);
  }

  @Test
  void promotionRequiresThePromotionPermissionEvenForTheOwner() {
    Fixture fixture = new Fixture();
    fixture.session.set(fixture.session(StagingDao.SESSION_FROZEN, 1));
    when(fixture.security.decide(eq(ALICE), eq(StagingServiceImpl.PROMOTE_PERMISSION)))
        .thenReturn(AccessDecision.deny("missing permission"));

    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));

    assertEquals(HttpStatus.FORBIDDEN, error.getStatusCode());
    verify(fixture.staging, never()).lockRepositoriesShared(anyCollection());
  }

  // ---------------------------------------------------------------------------------------------
  // Staged writes and deletes
  // ---------------------------------------------------------------------------------------------

  @Test
  void stagedUploadCapturesTheExpectedLiveIdentityForReplacements() {
    Fixture fixture = new Fixture();
    fixture.session.set(fixture.session(StagingDao.SESSION_OPEN, 0));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.findItem(eq(1L), eq(1L), any())).thenReturn(Optional.empty());
    when(fixture.staging.countItems(1L)).thenReturn(0L);
    AssetRecord live = fixture.liveAsset("b".repeat(64), 5L);
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin")).thenReturn(Optional.of(live));
    when(fixture.raw.stage(
        any(), eq("docs/a.bin"), any(), eq("text/plain"), eq("alice"), eq("127.0.0.1")))
        .thenReturn(Optional.of(new StagingContentAdapter.StagedUpload(
            fixture.blob(30L, "e".repeat(64), 4L), "docs/a.bin", "text/plain")));
    when(fixture.blobReferences.retain(anyString(), anyLong(), anyLong())).thenReturn(true);
    when(fixture.staging.tryInsertItem(any())).thenReturn(OptionalLong.of(3L));
    MockHttpServletRequest request = new MockHttpServletRequest("PUT", "/staging/1/repository/raw/docs/a.bin");
    request.setContent("body".getBytes(StandardCharsets.UTF_8));
    request.setContentType("text/plain");

    StagingService.StagingWriteResult result;
    try {
      result = fixture.service.putRequest(
          fixture.runtime, "1", "docs/a.bin", request, ALICE, "127.0.0.1");
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }

    assertEquals(StagingDao.ITEM_REPLACE, result.action());
    ArgumentCaptor<StagingItemRecord> stored = ArgumentCaptor.forClass(StagingItemRecord.class);
    verify(fixture.staging).tryInsertItem(stored.capture());
    assertEquals("b".repeat(64), stored.getValue().expectedSha256());
    assertEquals(5L, stored.getValue().expectedSize());
    assertEquals("alice", stored.getValue().attributes().get("stagedBy"));
  }

  /** Garbage collection may win against an upload that reused a stored blob. */
  @Test
  void anUploadWhoseBlobWasCollectedIsRefused() {
    Fixture fixture = new Fixture();
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.raw.stage(any(), any(), any(), any(), any(), any()))
        .thenReturn(Optional.of(new StagingContentAdapter.StagedUpload(
            fixture.blob(30L, SHA, 5L), "docs/a.bin", "text/plain")));
    when(fixture.staging.tryInsertItem(any())).thenReturn(OptionalLong.of(3L));
    for (boolean collectedLater : List.of(false, true)) {
      when(fixture.blobReferences.retain(anyString(), anyLong(), anyLong()))
          .thenReturn(collectedLater, false);
      assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
          () -> fixture.service.putRequest(fixture.runtime, "1", "docs/a.bin",
              new MockHttpServletRequest("PUT", "/"), ALICE, "127.0.0.1")).getStatusCode());
    }
    // The second upload held the temporary reference, and gave it back.
    verify(fixture.blobReferences).release(
        eq(StagingServiceImpl.UPLOAD_BLOB_OWNER_TYPE), anyLong(), eq(30L));
  }

  @Test
  void stagedUploadBeyondTheItemBudgetIsRefusedWithoutStoringAnything() {
    Fixture fixture = new Fixture();
    fixture.session.set(fixture.session(StagingDao.SESSION_OPEN, 0));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.countItems(1L)).thenReturn(100L);
    when(fixture.staging.findItem(eq(1L), eq(1L), any())).thenReturn(Optional.empty());

    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> {
          try {
            fixture.service.putRequest(
                fixture.runtime, "1", "docs/a.bin", new MockHttpServletRequest("PUT", "/"),
                ALICE, "127.0.0.1");
          } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
          }
        });

    assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
    verify(fixture.raw, never()).stage(any(), anyString(), any(), any(), any(), any());
  }

  @Test
  void sessionDeleteRemovesOnlyAStagedFileAndRefusesLivePaths() {
    Fixture fixture = new Fixture();
    fixture.session.set(fixture.session(StagingDao.SESSION_OPEN, 0));
    StagingItemRecord item = fixture.item(StagingDao.ITEM_ADD, null, null);
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.findItem(eq(1L), eq(1L), any())).thenReturn(Optional.of(item));

    fixture.service.deleteStaged(fixture.runtime, "1", "docs/a.bin", ALICE, "127.0.0.1");

    verify(fixture.blobReferences).releaseOwner(StagingServiceImpl.BLOB_OWNER_TYPE, item.id());
    verify(fixture.staging).deleteItem(item.id());

    when(fixture.staging.findItem(eq(1L), eq(1L), any())).thenReturn(Optional.empty());
    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> fixture.service.deleteStaged(fixture.runtime, "1", "live.bin", ALICE, "127.0.0.1"));
    assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
    verify(fixture.staging, never()).deleteItem(0L);
  }

  // ---------------------------------------------------------------------------------------------
  // Cancellation and expiry
  // ---------------------------------------------------------------------------------------------

  @Test
  void cancelReleasesBlobsRemovesTheWorkingRowsAndKeepsTheHistory() {
    Fixture fixture = new Fixture();
    fixture.session.set(fixture.session(StagingDao.SESSION_FROZEN, 1));
    StagingItemRecord item = fixture.item(StagingDao.ITEM_ADD, null, null);
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.findManifestBySession(1L))
        .thenReturn(Optional.of(new StagingManifestRecord(
            9L, 1L, "f".repeat(64), "manifest", 1, Instant.now())));

    fixture.service.cancel(1L, ALICE, "127.0.0.1");

    assertEquals(StagingDao.SESSION_CANCELLED, fixture.session.get().state());
    verify(fixture.blobReferences).releaseOwner(StagingServiceImpl.BLOB_OWNER_TYPE, item.id());
    verify(fixture.staging).deleteItems(1L);
    verify(fixture.staging).removeRepositories(1L);
  }

  @Test
  void expiryCancelsAnExpiredSessionWithoutPublishingAnything() {
    Fixture fixture = new Fixture();
    fixture.session.set(fixture.session(StagingDao.SESSION_FROZEN, 1));
    fixture.session.set(fixture.expired(fixture.session(StagingDao.SESSION_FROZEN, 1)));
    StagingItemRecord item = fixture.item(StagingDao.ITEM_ADD, null, null);
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));

    assertTrue(fixture.service.expire(1L));

    assertEquals(StagingDao.SESSION_CANCELLED, fixture.session.get().state());
    verify(fixture.blobReferences).releaseOwner(StagingServiceImpl.BLOB_OWNER_TYPE, item.id());
    verify(fixture.staging).deleteItems(1L);
    verify(fixture.staging).removeRepositories(1L);
  }

  // ---------------------------------------------------------------------------------------------
  // Harness
  // ---------------------------------------------------------------------------------------------

  private static final class Fixture {
    final StagingDao staging = mock(StagingDao.class);
    final RepositoryDao repositories = mock(RepositoryDao.class);
    final AssetDao assets = mock(AssetDao.class);
    final BlobReferenceDao blobReferences = mock(BlobReferenceDao.class);
    final RepositoryRuntimeRegistry runtimes = mock(RepositoryRuntimeRegistry.class);
    final StagingContentAdapter raw = mock(StagingContentAdapter.class);
    final SecurityAuditDao audit = mock(SecurityAuditDao.class);
    final SecurityManagementService security = mock(SecurityManagementService.class);
    final RepositoryRecord repository = new RepositoryRecord(
        1L, "raw", RepositoryFormat.RAW, RepositoryType.HOSTED, "raw-hosted", true,
        1L, null, null, null, null, "ALLOW", true, Map.of());
    final RepositoryRuntime runtime = mock(RepositoryRuntime.class);
    final AtomicReference<StagingSessionRecord> session =
        new AtomicReference<>(session(StagingDao.SESSION_OPEN, 0));
    final StagingServiceImpl service;

    Fixture() {
      when(staging.lockSession(anyLong())).thenAnswer(invocation -> Optional.of(session.get()));
      when(staging.findSessionById(anyLong()))
          .thenAnswer(invocation -> Optional.of(session.get()));
      when(staging.lockSessionByName(anyString()))
          .thenAnswer(invocation -> Optional.of(session.get()));
      when(staging.findSessionByName(anyString()))
          .thenAnswer(invocation -> Optional.of(session.get()));
      when(staging.transitionSession(anyLong(), anyLong(), any(), any(), any(), any()))
          .thenAnswer(invocation -> {
            long id = invocation.getArgument(0);
            long revision = invocation.getArgument(1);
            java.util.Collection<String> allowed = invocation.getArgument(2);
            String next = invocation.getArgument(3);
            StagingSessionRecord current = session.get();
            if (current.id() != id || current.revision() != revision
                || !allowed.contains(current.state())) {
              return false;
            }
            session.set(new StagingSessionRecord(
                current.id(), current.name(), next, current.revision() + 1,
                current.ownerSource(), current.ownerUserId(), current.createdAt(),
                current.openedAt(), invocation.getArgument(4), invocation.getArgument(5),
                current.expiresAt(), current.attributes()));
            return true;
          });
      when(runtime.id()).thenReturn(1L);
      when(runtime.name()).thenReturn("raw");
      when(runtime.format()).thenReturn(RepositoryFormat.RAW);
      when(runtime.type()).thenReturn(RepositoryType.HOSTED);
      when(runtime.isHosted()).thenReturn(true);
      when(runtime.writePolicy()).thenReturn("ALLOW");
      when(security.decide(any(PermissionSubject.class), anyString()))
          .thenReturn(AccessDecision.deny("no staging rights"));
      // Owners hold the promotion permission unless a test revokes it explicitly.
      when(security.decide(eq(ALICE), eq(StagingServiceImpl.PROMOTE_PERMISSION)))
          .thenReturn(AccessDecision.allow());
      when(repositories.findById(1L)).thenReturn(Optional.of(repository));
      when(runtimes.resolve(repository)).thenReturn(Optional.of(runtime));
      when(repositories.findByIds(any())).thenReturn(List.of(repository));
      when(staging.listRepositories(1L)).thenReturn(List.of(
          new StagingRepositoryRecord(1L, 1L, RepositoryFormat.RAW, Instant.EPOCH)));
      when(assets.findAssetByPathForUpdate(anyLong(), anyString())).thenAnswer(invocation ->
          assets.findAssetByPath(invocation.getArgument(0), invocation.getArgument(1)));
      when(assets.findBlobById(11L)).thenReturn(Optional.of(blob(11L, SHA, 5L)));
      UserView user = mock(UserView.class);
      when(user.status()).thenReturn("active");
      when(security.findUser("Local", "alice")).thenReturn(Optional.of(user));
      when(security.decideAllFresh(any(), any())).thenAnswer(invocation -> {
        java.util.Collection<RepositoryPermission> asked = invocation.getArgument(1);
        return asked.stream().collect(java.util.stream.Collectors.toMap(
            permission -> permission, permission -> AccessDecision.allow()));
      });
      when(raw.supports(RepositoryFormat.RAW)).thenReturn(true);
      when(raw.normalizePath(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
      when(raw.publish(any(), any(), any(), anyBoolean())).thenReturn(true);
      StagingContentAdapter maven = mock(StagingContentAdapter.class);
      when(maven.supports(RepositoryFormat.MAVEN2)).thenReturn(true);
      PlatformTransactionManager transactions = new NoOpTransactionManager();
      service = new StagingServiceImpl(
          staging, repositories, assets, blobReferences, runtimes, audit, security,
          List.of(raw, maven), transactions, new TransientTransactionRetry(transactions, 1, 0), 100);
    }

    void frozenManifest(List<StagingItemRecord> items) {
      String text = StagingServiceImpl.manifestText(items, Map.of(1L, "raw"));
      when(staging.lockManifestBySession(1L)).thenReturn(Optional.of(
          new StagingManifestRecord(9L, 1L, StagingServiceImpl.sha256Hex(text), text, items.size(), Instant.now())));
    }

    StagingItemRecord item(String action, String expectedSha, Long expectedSize) {
      return new StagingItemRecord(
          3L, 1L, 1L, RepositoryFormat.RAW, "docs/a.bin", PersistenceHashes.pathHash("docs/a.bin"),
          action, StagingDao.ITEM_STAGED, 1L, 11L, "text/plain", 5L, SHA, "c".repeat(32),
          "d".repeat(40), "docs/a.bin", expectedSha, expectedSize,
          Map.of("stagedBySource", "Local", "stagedBy", "alice"), Instant.now(), Instant.now());
    }

    AssetBlobRecord blob(long id, String sha, long size) {
      Instant now = Instant.EPOCH;
      return new AssetBlobRecord(
          id, 1L, "blob-" + id, null, "objects/" + id, null,
          "d".repeat(40), sha, "c".repeat(32), size, "text/plain", "alice",
          "127.0.0.1", now, now, Map.of());
    }

    AssetRecord liveAsset(String sha, long size) {
      when(assets.findBlobById(20L)).thenReturn(Optional.of(blob(20L, sha, size)));
      return new AssetRecord(
          20L, 1L, null, 20L, RepositoryFormat.RAW, "docs/a.bin", null, "docs/a.bin", "raw",
          "text/plain", size, null, Instant.EPOCH, Map.of());
    }

    StagingSessionRecord session(String state, long revision) {
      Instant now = Instant.now();
      return new StagingSessionRecord(
          1L, "release-1", state, revision, "Local", "alice", now, now, null, null,
          now.plusSeconds(3600), Map.of());
    }

    StagingSessionRecord expired(StagingSessionRecord current) {
      return new StagingSessionRecord(
          current.id(), current.name(), current.state(), current.revision(),
          current.ownerSource(), current.ownerUserId(), current.createdAt(), current.openedAt(),
          current.frozenAt(), current.finishedAt(), Instant.now().minusSeconds(10),
          current.attributes());
    }

  }

  /** Minimal platform transaction manager: no database, real propagation semantics. */
  private static final class NoOpTransactionManager extends AbstractPlatformTransactionManager {
    @Override
    protected Object doGetTransaction() {
      return new Object();
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {
    }

    @Override
    protected void doCommit(DefaultTransactionStatus status) {
    }

    @Override
    protected void doRollback(DefaultTransactionStatus status) {
    }
  }
}
