package com.github.klboke.kkrepo.server.staging;

import com.github.klboke.kkrepo.auth.PermissionAction;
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
import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import com.github.klboke.kkrepo.server.transaction.TransientTransactionRetry;
import com.github.klboke.kkrepo.staging.ContentView;
import com.github.klboke.kkrepo.staging.StagingContentAdapter;
import com.github.klboke.kkrepo.staging.StagingService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * Multi-repository staging sessions, first release: Raw hosted and Maven hosted with the
 * {@code RELEASE} version policy.
 *
 * <p>Staged content never enters the live asset tables. Blobs are content-addressed and retained
 * through {@code blob_reference} with owner type {@value #BLOB_OWNER_TYPE}. Freeze writes the
 * immutable manifest in the same transaction as the state change; preflight stores a report and
 * changes no state; promotion is one database transaction that publishes the manifest exactly as
 * frozen, or nothing at all.
 *
 * <p>Session state, revisions, items, manifests and reports live only in the shared database, so
 * every replica observes the same session.
 */
@Service
public class StagingServiceImpl implements StagingService {
  public static final String BLOB_OWNER_TYPE = StagingDao.ITEM_BLOB_OWNER_TYPE;
  /** Temporary ownership held between storing an upload body and recording its staging item. */
  public static final String UPLOAD_BLOB_OWNER_TYPE = "staging_upload";
  /** Permission that allows promoting a session; owners still need it to promote their own. */
  public static final String PROMOTE_PERMISSION = "nexus:staging:promote";
  public static final String ADMIN_PERMISSION = "nexus:staging:admin";
  private static final SecureRandom UPLOAD_OWNERS = new SecureRandom();
  private static final Pattern SESSION_NAME =
      Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_.-]{0,199}$");
  private static final Set<String> ACTIVE = Set.of(
      StagingDao.SESSION_OPEN,
      StagingDao.SESSION_FROZEN);
  private static final Set<String> WRITABLE = Set.of(StagingDao.SESSION_OPEN);
  private static final String ADDED = "added";
  private static final String REPLACED = "replaced";
  private static final String UNCHANGED = "unchanged";
  /** Action reported for a file that is accepted but not staged, because the server generates it. */
  static final String GENERATED = "GENERATED";

  private final StagingDao staging;
  private final RepositoryDao repositories;
  private final AssetDao assets;
  private final BlobReferenceDao blobReferences;
  private final RepositoryRuntimeRegistry runtimes;
  private final SecurityAuditDao audit;
  private final SecurityManagementService security;
  private final TransactionTemplate transaction;
  private final TransientTransactionRetry transactionRetry;
  private final Map<RepositoryFormat, StagingContentAdapter> contentAdapters;
  private final int maxItems;

  public StagingServiceImpl(
      StagingDao staging,
      RepositoryDao repositories,
      AssetDao assets,
      BlobReferenceDao blobReferences,
      RepositoryRuntimeRegistry runtimes,
      SecurityAuditDao audit,
      SecurityManagementService security,
      List<StagingContentAdapter> contentAdapters,
      org.springframework.transaction.PlatformTransactionManager transactionManager,
      TransientTransactionRetry transactionRetry,
      @Value("${kkrepo.staging.max-items:1000}") int maxItems) {
    this.staging = staging;
    this.repositories = repositories;
    this.assets = assets;
    this.blobReferences = blobReferences;
    this.runtimes = runtimes;
    this.audit = audit;
    this.security = security;
    this.transaction = new TransactionTemplate(transactionManager);
    this.transactionRetry = transactionRetry;
    this.contentAdapters = (contentAdapters == null ? List.<StagingContentAdapter>of() : contentAdapters)
        .stream()
        .filter(java.util.Objects::nonNull)
        .collect(java.util.stream.Collectors.toUnmodifiableMap(
            adapter -> formatOf(adapter), adapter -> adapter, (left, right) -> left));
    this.maxItems = Math.max(1, maxItems);
  }

  // ---------------------------------------------------------------------------------------------
  // Session lifecycle
  // ---------------------------------------------------------------------------------------------

  /**
   * Creates an OPEN session.
   *
   * <p>The target repository rows are locked in ascending id order before the session is inserted,
   * so creation cannot race a repository deletion into a half-registered session; a repository
   * deleted in between makes the whole create fail with 404 and nothing is created.
   */
  @Transactional
  public StagingSessionView create(
      CreateSessionRequest request, PermissionSubject actor, String remoteAddr) {
    String name = request == null ? null : request.name();
    if (name == null || !SESSION_NAME.matcher(name.trim()).matches()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid staging session name");
    }
    name = name.trim();
    if (staging.findSessionByName(name).isPresent()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Staging session name already exists");
    }
    List<String> repositoryNames = request == null || request.repositories() == null
        ? List.of()
        : request.repositories().stream()
            .filter(value -> value != null && !value.isBlank())
            .map(String::trim)
            .distinct()
            .toList();
    List<RepositoryRecord> targets = resolveStagingRepositories(repositoryNames);
    Instant now = Instant.now();
    Instant expiresAt = request.expiresAt() == null
        ? now.plus(request.retentionDays() == null ? 7 : Math.max(1, request.retentionDays()),
            ChronoUnit.DAYS)
        : request.expiresAt();
    if (!expiresAt.isAfter(now)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Staging expiry must be in the future");
    }
    Map<String, Object> sessionAttributes = new LinkedHashMap<>();
    if (request != null && request.attributes() != null) {
      request.attributes().forEach((key, value) -> {
        if (key != null && value != null) {
          sessionAttributes.put(key, value);
        }
      });
    }
    List<Long> targetIds = targets.stream().map(RepositoryRecord::id).toList();
    List<Long> locked = staging.lockRepositories(targetIds);
    if (locked.size() != new LinkedHashSet<>(targetIds).size()) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND,
          "Repository no longer exists: " + missing(targetIds, locked));
    }
    long id = staging.insertSession(new StagingSessionRecord(
        null,
        name,
        StagingDao.SESSION_OPEN,
        0,
        actorSource(actor),
        actorUserId(actor),
        now,
        now,
        null,
        null,
        expiresAt,
        Map.copyOf(sessionAttributes)));
    for (RepositoryRecord target : targets) {
      staging.addRepository(id, target.id(), target.format().id());
    }
    StagingSessionRecord session = staging.findSessionById(id).orElseThrow();
    audit(actor, remoteAddr, "staging-create", session,
        "created", Map.of("repositories", repositoryNames));
    return view(session);
  }

  @Transactional
  public StagingSessionView addRepository(
      long sessionId, String repositoryName, PermissionSubject actor, String remoteAddr) {
    StagingSessionRecord session = lockOwnedSession(sessionId, actor);
    requireState(session, Set.of(StagingDao.SESSION_OPEN),
        "Repositories can only be added while a staging session is OPEN");
    RepositoryRecord repository = repositories.findByName(repositoryName)
        .orElseThrow(() -> new ResponseStatusException(
            HttpStatus.NOT_FOUND, "Repository not found: " + repositoryName));
    requireStagingRepository(repository);
    // The membership row is written while the repository row is locked, so a deletion that
    // already took the lock either finishes first (this add fails with 404) or sees the
    // membership afterwards and refuses with 409.
    List<Long> locked = staging.lockRepositories(List.of(repository.id()));
    if (locked.isEmpty()) {
      throw new ResponseStatusException(
          HttpStatus.NOT_FOUND, "Repository not found: " + repositoryName);
    }
    staging.addRepository(session.id(), repository.id(), repository.format().id());
    audit(actor, remoteAddr, "staging-repository-add", session,
        "added", Map.of("repository", repository.name()));
    return view(staging.findSessionById(session.id()).orElseThrow());
  }

  @Transactional
  public StagingSessionView removeRepository(
      long sessionId, long repositoryId, PermissionSubject actor, String remoteAddr) {
    StagingSessionRecord session = lockOwnedSession(sessionId, actor);
    requireState(session, Set.of(StagingDao.SESSION_OPEN),
        "Repositories can only be removed while a staging session is OPEN");
    boolean hasItems = staging.listItems(session.id()).stream()
        .anyMatch(item -> item.repositoryId() == repositoryId);
    if (hasItems) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "Remove staged items before removing their repository");
    }
    if (!staging.removeRepository(session.id(), repositoryId)) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Repository is not part of the session");
    }
    audit(actor, remoteAddr, "staging-repository-remove", session,
        "removed", Map.of("repositoryId", repositoryId));
    return view(staging.findSessionById(session.id()).orElseThrow());
  }

  @Transactional(readOnly = true)
  public StagingSessionView get(long sessionId, PermissionSubject actor) {
    StagingSessionRecord session = findSession(sessionId);
    requireOwnerOrAdmin(session, actor);
    return view(session);
  }

  @Transactional(readOnly = true)
  public List<StagingSessionView> list(String state, int limit, PermissionSubject actor) {
    boolean admin = isAdmin(actor);
    List<StagingSessionRecord> sessions = staging.listSessions(state, limit).stream()
        .filter(session -> admin || owns(session, actor))
        .toList();
    if (sessions.isEmpty()) {
      return List.of();
    }
    // The admin page lists up to a hundred sessions. Resolving memberships, repository names and
    // item counters per session turns that page into hundreds of queries, so all three lookups are
    // grouped into one query each.
    List<Long> sessionIds = sessions.stream().map(StagingSessionRecord::id).toList();
    Map<Long, List<StagingRepositoryRecord>> memberships =
        staging.listRepositoriesBySessionIds(sessionIds).stream()
            .collect(java.util.stream.Collectors.groupingBy(
                StagingRepositoryRecord::sessionId,
                java.util.stream.Collectors.toList()));
    Map<Long, String> repositoryNames = repositoryNames(
        memberships.values().stream().flatMap(List::stream)
            .map(StagingRepositoryRecord::repositoryId).distinct().toList());
    Map<Long, Long> itemCounts = staging.countItemsBySessionIds(sessionIds);
    return sessions.stream()
        .map(session -> sessionView(
            session,
            memberships.getOrDefault(session.id(), List.of()),
            repositoryNames,
            itemCounts.getOrDefault(session.id(), 0L)))
        .toList();
  }

  @Transactional(readOnly = true)
  public List<StagingItemView> items(long sessionId, PermissionSubject actor) {
    StagingSessionRecord session = findSession(sessionId);
    requireOwnerOrAdmin(session, actor);
    return staging.listItems(session.id()).stream().map(StagingItemView::of).toList();
  }

  /**
   * Freezes the session.
   *
   * <p>The manifest is written in the same transaction as the state change. Freeze first compares
   * the live content recorded when each file was staged with the repository. If it appeared, changed
   * or disappeared since, the freeze fails with 409 and names every such path, and the session stays
   * OPEN so the files can be staged again. Live content that already equals the staged file is not a
   * conflict.
   */
  @Transactional
  public StagingSessionView freeze(long sessionId, PermissionSubject actor, String remoteAddr) {
    StagingSessionRecord session = lockOwnedSession(sessionId, actor);
    requireState(session, Set.of(StagingDao.SESSION_OPEN),
        "Only an OPEN staging session can be frozen");
    requireNotExpired(session);
    List<StagingItemRecord> items = boundedItems(session);
    if (items.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Staging session has no items");
    }
    List<Long> repositoryIds = items.stream().map(StagingItemRecord::repositoryId).distinct().toList();
    List<Long> locked = staging.lockRepositories(repositoryIds);
    if (locked.size() != new LinkedHashSet<>(repositoryIds).size()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "A staging target repository no longer exists: "
              + missing(repositoryIds, locked));
    }
    Map<Long, String> names = repositoryNames(repositoryIds);
    List<String> changed = items.stream()
        .filter(item -> result(item, live(item, false)) == null)
        .map(item -> names.get(item.repositoryId()) + "/" + item.logicalPath())
        .toList();
    if (!changed.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "Live content changed after staging: " + String.join(", ", changed));
    }
    String manifestText = manifestText(items, names);
    String manifestSha256 = sha256Hex(manifestText);
    if (staging.findManifestBySession(session.id()).isEmpty()) {
      staging.insertManifest(new StagingManifestRecord(
          null, session.id(), manifestSha256, manifestText, items.size(), Instant.now()));
    }
    if (!staging.transitionSession(
        session.id(), session.revision(), Set.of(StagingDao.SESSION_OPEN),
        StagingDao.SESSION_FROZEN, Instant.now(), null)) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "Staging session changed concurrently; retry");
    }
    audit(actor, remoteAddr, "staging-freeze", session, "frozen",
        Map.of("items", items.size(), "manifestSha256", manifestSha256));
    return view(staging.findSessionById(session.id()).orElseThrow());
  }

  @Transactional(readOnly = true)
  public Optional<StagingManifestRecord> manifest(long sessionId, PermissionSubject actor) {
    StagingSessionRecord session = findSession(sessionId);
    requireOwnerOrAdmin(session, actor);
    return staging.findManifestBySession(session.id());
  }

  /**
   * Preflight runs the promotion checks without changing content or state and stores a report.
   */
  @Transactional
  public StagingReport preflight(long sessionId, PermissionSubject actor, String remoteAddr) {
    StagingSessionRecord session = lockOwnedSession(sessionId, actor);
    requireState(session, Set.of(StagingDao.SESSION_FROZEN),
        "Freeze a staging session before preflighting it; current state is " + session.state());
    requireNotExpired(session);
    StagingManifestRecord manifest = requireManifest(session);
    List<Check> checks = check(session, manifest, boundedItems(session), false);
    List<Map<String, Object>> rows = checks.stream().map(Check::row).toList();
    String conflicts = conflictSummary(checks);
    List<Map<String, Object>> generated = generated(checks);
    staging.insertReport(new StagingReportRecord(
        null, session.id(), StagingDao.REPORT_PREFLIGHT, conflicts == null,
        manifest.manifestSha256(),
        reportBody(session.id(), manifest.manifestSha256(), rows, generated, conflicts),
        Instant.now()));
    return new StagingReport(conflicts == null, StagingDao.REPORT_PREFLIGHT,
        manifest.manifestSha256(), rows, generated, conflicts);
  }

  /**
   * Promotes the frozen session in one database transaction.
   *
   * <p>The transaction locks the session, takes a shared lock on every target repository in
   * ascending id order, verifies the manifest still matches the item rows, runs every promotion
   * check again, then binds the staged blobs to the live assets and records the report. One
   * conflict rejects the whole promotion: the transaction rolls back, the session stays FROZEN and
   * a failure report is stored so a temporary failure can be retried.
   *
   * <p>A normal upload locks the blob before the asset, promotion the other way round, so the
   * database may end one of the two as a deadlock victim. Both replay their whole transaction.
   */
  public StagingReport promote(long sessionId, PermissionSubject actor, String remoteAddr) {
    try {
      return transactionRetry.retryTransaction("Promote staging session " + sessionId,
          () -> transaction.execute(status ->
              promoteInTransaction(sessionId, actor, remoteAddr)));
    } catch (RuntimeException error) {
      recordPromotionFailure(sessionId, error, actor, remoteAddr);
      throw error;
    }
  }

  StagingReport promoteInTransaction(
      long sessionId, PermissionSubject actor, String remoteAddr) {
    StagingSessionRecord session = staging.lockSession(sessionId)
        .orElseThrow(() -> new ResponseStatusException(
            HttpStatus.NOT_FOUND, "Staging session not found"));
    requireOwnerOrAdmin(session, actor);
    if (!canPromote(actor)) {
      throw new ResponseStatusException(
          HttpStatus.FORBIDDEN, "Staging promotion permission required");
    }
    requireState(session, Set.of(StagingDao.SESSION_FROZEN),
        "Only a FROZEN staging session can be promoted; current state is " + session.state());
    requireNotExpired(session);
    List<StagingItemRecord> items = boundedItems(session);
    // Shared locks: deletion and settings changes are kept out, normal uploads to other paths are not.
    staging.lockRepositoriesShared(
        items.stream().map(StagingItemRecord::repositoryId).distinct().toList());
    StagingManifestRecord manifest = requireManifest(session);
    List<Check> checks = check(session, manifest, items, true);
    String conflicts = conflictSummary(checks);
    if (conflicts != null) {
      throw new PromotionConflict(
          "Promotion conflicts: " + conflicts, checks.stream().map(Check::row).toList());
    }
    List<Map<String, Object>> results = new ArrayList<>();
    Map<RepositoryRuntime, List<StagingItemRecord>> published = new LinkedHashMap<>();
    Set<String> authors = new java.util.TreeSet<>();
    for (Check check : checks) {
      Check applied = apply(check);
      StagingItemRecord item = applied.item();
      blobReferences.releaseOwner(BLOB_OWNER_TYPE, item.id());
      authors.add(author(item).source() + "/" + author(item).userId());
      results.add(applied.row());
      if (!UNCHANGED.equals(applied.result())) {
        published.computeIfAbsent(applied.runtime(), key -> new ArrayList<>()).add(item);
      }
    }
    published.forEach((runtime, files) -> adapterFor(runtime.format()).published(runtime, files));
    List<Map<String, Object>> generated = generated(checks);
    Instant finishedAt = Instant.now();
    Map<String, Object> report =
        reportBody(session.id(), manifest.manifestSha256(), results, generated, null);
    long reportId = staging.insertReport(new StagingReportRecord(
        null, session.id(), StagingDao.REPORT_PROMOTION, true,
        manifest.manifestSha256(), report, finishedAt));
    if (!staging.transitionSession(
        session.id(), session.revision(), Set.of(StagingDao.SESSION_FROZEN),
        StagingDao.SESSION_PROMOTED, null, finishedAt)) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "Staging session changed during promotion");
    }
    // Like cancellation and expiry, promotion releases the item and membership rows: the manifest
    // and report remain, so the finished session keeps its history and never blocks a repository
    // deletion through the RESTRICT foreign keys.
    staging.deleteItems(session.id());
    staging.removeRepositories(session.id());
    audit(actor, remoteAddr, "staging-promote", session, "promoted",
        Map.of("reportId", reportId, "items", items.size(), "authors", authors));
    return new StagingReport(true, StagingDao.REPORT_PROMOTION, manifest.manifestSha256(),
        List.copyOf(results), generated, null);
  }

  /**
   * Cancels the session before publication: staged blobs are released, item and membership rows
   * are removed, and the manifest and reports remain as history.
   */
  @Transactional
  public StagingSessionView cancel(long sessionId, PermissionSubject actor, String remoteAddr) {
    StagingSessionRecord session = lockOwnedSession(sessionId, actor);
    if (session.state().equals(StagingDao.SESSION_PROMOTED)
        || session.state().equals(StagingDao.SESSION_CANCELLED)) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "Staging session cannot be cancelled from " + session.state());
    }
    for (StagingItemRecord item : staging.listItems(session.id())) {
      blobReferences.releaseOwner(BLOB_OWNER_TYPE, item.id());
    }
    staging.deleteItems(session.id());
    staging.removeRepositories(session.id());
    if (!staging.transitionSession(
        session.id(), session.revision(),
        Set.of(StagingDao.SESSION_OPEN, StagingDao.SESSION_FROZEN),
        StagingDao.SESSION_CANCELLED, null, Instant.now())) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "Staging session changed concurrently; retry");
    }
    audit(actor, remoteAddr, "staging-cancel", session, "cancelled", Map.of());
    return view(staging.findSessionById(session.id()).orElseThrow());
  }

  /** Cancels one expired session; safe to call repeatedly from any replica. */
  @Transactional
  public boolean expire(long sessionId) {
    StagingSessionRecord session = staging.lockSession(sessionId).orElse(null);
    if (session == null
        || session.expiresAt() == null
        || session.expiresAt().isAfter(Instant.now())
        || !Set.of(StagingDao.SESSION_OPEN, StagingDao.SESSION_FROZEN).contains(session.state())) {
      return false;
    }
    for (StagingItemRecord item : staging.listItems(session.id())) {
      blobReferences.releaseOwner(BLOB_OWNER_TYPE, item.id());
    }
    staging.deleteItems(session.id());
    staging.removeRepositories(session.id());
    if (!staging.transitionSession(
        session.id(), session.revision(),
        Set.of(StagingDao.SESSION_OPEN, StagingDao.SESSION_FROZEN),
        StagingDao.SESSION_CANCELLED, null, Instant.now())) {
      return false;
    }
    audit(null, null, "staging-expire", session, "expired", Map.of());
    return true;
  }

  @Transactional(readOnly = true)
  public StagingReport report(long sessionId, PermissionSubject actor) {
    StagingSessionRecord session = findSession(sessionId);
    requireOwnerOrAdmin(session, actor);
    StagingReportRecord record = staging.findLatestReport(session.id())
        .orElseThrow(() -> new ResponseStatusException(
            HttpStatus.NOT_FOUND, "No report for this session yet"));
    return toReport(record);
  }

  private static StagingReport toReport(StagingReportRecord record) {
    Map<String, Object> report = record.report() == null ? Map.of() : record.report();
    Object error = report.get("error");
    return new StagingReport(
        record.successful(),
        record.kind(),
        record.manifestSha256(),
        rows(report.get("items")),
        rows(report.get("generated")),
        error == null ? null : String.valueOf(error));
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> rows(Object value) {
    return value instanceof List<?> list ? (List<Map<String, Object>>) list : List.of();
  }

  // ---------------------------------------------------------------------------------------------
  // Staged content
  // ---------------------------------------------------------------------------------------------

  /**
   * The files of an authorized session over live content. Every lookup reads the session state
   * again in the same query, so a session that ends during the request never falls back to live
   * content for one of its files.
   */
  public ContentView contentView(StagingSessionRecord session) {
    return new ContentView() {
      @Override
      public Optional<CachedAssetMetadata> find(long repositoryId, String path) {
        StagingItemRecord item = staging.findStagedPath(
                session.id(), repositoryId, PersistenceHashes.pathHash(path))
            .filter(staged -> ACTIVE.contains(staged.sessionState()))
            .orElseThrow(() -> new ResponseStatusException(
                HttpStatus.CONFLICT, "The staging session ended; use the normal repository URL"))
            .item();
        if (item == null) return Optional.empty();
        AssetBlobRecord blob = item.assetBlobId() == null
            ? null : assets.findBlobById(item.assetBlobId()).orElse(null);
        if (blob == null) {
          throw new ResponseStatusException(HttpStatus.CONFLICT, "Staged blob is missing for " + path);
        }
        return Optional.of(CachedAssetMetadata.of(new AssetRecord(
            NO_ASSET, repositoryId, null, blob.id(), item.format(), path, item.logicalPathHash(),
            path.substring(path.lastIndexOf('/') + 1), null, item.contentType(), item.size(), null,
            item.updatedAt(), Map.of()), blob));
      }

      @Override
      public List<StagingItemRecord> items(long repositoryId) {
        return staging.listItems(session.id()).stream()
            .filter(item -> item.repositoryId() == repositoryId)
            .toList();
      }
    };
  }

  /**
   * Stages an upload body received over the session URL.
   *
   * <p>The body is stored and hashed before the session row lock is taken, so a slow client never
   * holds the lock; a temporary blob reference keeps the stored blob alive until the item row
   * takes over the ownership inside the locked transaction.
   */
  public StagingWriteResult putRequest(
      RepositoryRuntime runtime,
      String sessionKey,
      String rawPath,
      HttpServletRequest request,
      PermissionSubject actor,
      String remoteAddr) throws IOException {
    StagingSessionRecord session = findSessionByKey(sessionKey, false);
    requireSessionWritable(session, runtime, actor);
    StagingContentAdapter adapter = adapterFor(runtime.format());
    requireItemBudgetAtAdmission(session, runtime, adapter.normalizePath(rawPath));
    Optional<StagingContentAdapter.StagedUpload> stored;
    try (InputStream body = request.getInputStream()) {
      stored = adapter.stage(
          runtime, rawPath, body, request.getContentType(), actorUserId(actor), remoteAddr);
    }
    if (stored.isEmpty()) {
      return new StagingWriteResult(session.id(), 0, GENERATED, null, 0);
    }
    StagingContentAdapter.StagedUpload upload = stored.get();
    return persistUploadedContent(sessionKey, runtime, upload, actor, remoteAddr);
  }

  private StagingWriteResult persistUploadedContent(
      String sessionKey,
      RepositoryRuntime runtime,
      StagingContentAdapter.StagedUpload upload,
      PermissionSubject actor,
      String remoteAddr) {
    long uploadOwner = UPLOAD_OWNERS.nextLong() & Long.MAX_VALUE;
    if (upload.blob() == null || upload.blob().id() == null
        || !blobReferences.retain(UPLOAD_BLOB_OWNER_TYPE, uploadOwner, upload.blob().id())) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "Staged blob is no longer available; retry the upload");
    }
    boolean handedOver = false;
    try {
      StagingWriteResult result = transaction.execute(status -> {
        StagingSessionRecord locked = lockSessionByKey(sessionKey);
        requireSessionWritable(locked, runtime, actor);
        StagingWriteResult written = persistStagedUpload(locked, runtime, upload, actor, remoteAddr);
        blobReferences.release(UPLOAD_BLOB_OWNER_TYPE, uploadOwner, upload.blob().id());
        return written;
      });
      handedOver = true;
      return result;
    } finally {
      if (!handedOver) {
        blobReferences.release(UPLOAD_BLOB_OWNER_TYPE, uploadOwner, upload.blob().id());
      }
    }
  }

  /**
   * Rejects an upload that would add a new item to a full session before its body is received.
   * The authoritative check stays inside the locked transaction.
   */
  private void requireItemBudgetAtAdmission(
      StagingSessionRecord session,
      RepositoryRuntime runtime,
      String path) {
    if (staging.countItems(session.id()) >= maxItems
        && staging.findItem(session.id(), runtime.id(), PersistenceHashes.pathHash(path)).isEmpty()) {
      throw itemBudgetExceeded();
    }
  }

  private ResponseStatusException itemBudgetExceeded() {
    return new ResponseStatusException(
        HttpStatus.CONFLICT,
        "Staging session reached the configured limit of " + maxItems + " items");
  }

  private StagingWriteResult persistStagedUpload(
      StagingSessionRecord session,
      RepositoryRuntime runtime,
      StagingContentAdapter.StagedUpload upload,
      PermissionSubject actor,
      String remoteAddr) {
    String path = upload.logicalPath();
    Optional<AssetRecord> live = assets.findAssetByPath(runtime.id(), path);
    String refusal = adapterFor(runtime.format()).refusal(runtime, path, live.isPresent());
    if (refusal != null) {
      throw new RepositoryExceptions.WritePolicyDenied(refusal);
    }
    AssetBlobRecord blob = upload.blob();
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("stagedBySource", actorSource(actor));
    attributes.put("stagedBy", actorUserId(actor));
    Optional<StagingItemRecord> existing = staging.findItem(
        session.id(), runtime.id(), PersistenceHashes.pathHash(path));
    if (existing.isEmpty() && staging.countItems(session.id()) >= maxItems) {
      throw itemBudgetExceeded();
    }
    String action = live.isPresent()
        ? StagingDao.ITEM_REPLACE
        : StagingDao.ITEM_ADD;
    // A replacement publishes against the live asset that existed when it was staged; its
    // content-addressed identity is rechecked atomically with the promotion mutation below so
    // newer live content can never be overwritten silently.
    AssetBlobRecord expectedLiveBlob = live.isEmpty() || live.get().assetBlobId() == null
        ? null
        : assets.findBlobById(live.get().assetBlobId()).orElse(null);
    Instant now = Instant.now();
    StagingItemRecord candidate = new StagingItemRecord(
        existing.map(StagingItemRecord::id).orElse(null),
        session.id(),
        runtime.id(),
        runtime.format(),
        path,
        PersistenceHashes.pathHash(path),
        action,
        StagingDao.ITEM_STAGED,
        blob.blobStoreId(),
        blob.id(),
        upload.contentType(),
        blob.size(),
        blob.sha256(),
        blob.md5(),
        blob.sha1(),
        path,
        expectedLiveBlob == null ? null : expectedLiveBlob.sha256(),
        expectedLiveBlob == null ? null : expectedLiveBlob.size(),
        attributes,
        now,
        now);
    long itemId;
    if (existing.isEmpty()) {
      // The session row is locked, so no other upload can insert this path.
      itemId = staging.tryInsertItem(candidate).orElseThrow();
    } else {
      itemId = existing.get().id();
      releaseItemBlob(existing.get());
      staging.updateItem(withId(candidate, itemId));
    }
    if (!blobReferences.retain(BLOB_OWNER_TYPE, itemId, blob.id())) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "Staged blob is no longer available; retry the upload");
    }
    audit(actor, remoteAddr, "staging-write", session,
        "staged", Map.of(
            "repository", runtime.name(),
            "path", path,
            "action", action,
            "sha256", blob.sha256()));
    return new StagingWriteResult(session.id(), itemId, action, blob.sha256(), blob.size());
  }

  /**
   * Removes a staged file from the session. A session DELETE only removes a staged file: a path
   * the session does not hold - including a live file that was never staged - returns 409, because
   * staged deletion of live files is a follow-up.
   */
  @Transactional
  public int deleteStaged(
      RepositoryRuntime runtime,
      String sessionKey,
      String rawPath,
      PermissionSubject actor,
      String remoteAddr) {
    StagingSessionRecord session = lockSessionByKey(sessionKey);
    requireSessionWritable(session, runtime, actor);
    StagingContentAdapter adapter = adapterFor(runtime.format());
    String path = adapter.normalizePath(rawPath);
    Optional<StagingItemRecord> existing = staging.findItem(
        session.id(), runtime.id(), PersistenceHashes.pathHash(path));
    if (existing.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "The session does not hold this path; staged deletion of live files is a follow-up");
    }
    releaseItemBlob(existing.get());
    staging.deleteItem(existing.get().id());
    audit(actor, remoteAddr, "staging-delete", session,
        "unstaged", Map.of("repository", runtime.name(), "path", path));
    return 1;
  }

  // ---------------------------------------------------------------------------------------------
  // Validation
  // ---------------------------------------------------------------------------------------------

  /** The staged files in manifest order. */
  private List<StagingItemRecord> boundedItems(StagingSessionRecord session) {
    List<StagingItemRecord> items = staging.listItems(session.id()).stream()
        .sorted(Comparator.comparingLong(StagingItemRecord::repositoryId)
            .thenComparing(StagingItemRecord::logicalPath))
        .toList();
    if (items.size() > maxItems) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "Staging session has " + items.size() + " items; the configured limit is " + maxItems);
    }
    return items;
  }

  private StagingManifestRecord requireManifest(StagingSessionRecord session) {
    return staging.lockManifestBySession(session.id())
        .filter(manifest -> manifest.manifestSha256().equals(sha256Hex(manifest.manifest())))
        .orElseThrow(() -> new ResponseStatusException(
            HttpStatus.CONFLICT, "Staging session has no valid frozen manifest"));
  }

  /**
   * The promotion checks, in manifest order. Promotion passes {@code lock} to keep the compared
   * live rows unchanged until it commits: a normal upload to one of these paths then waits, and is
   * applied after the release instead of being overwritten by it.
   */
  private List<Check> check(
      StagingSessionRecord session,
      StagingManifestRecord manifest,
      List<StagingItemRecord> items,
      boolean lock) {
    Map<Long, RepositoryRecord> targets = new LinkedHashMap<>();
    repositories.findByIds(items.stream().map(StagingItemRecord::repositoryId).distinct().toList())
        .forEach(repository -> targets.put(repository.id(), repository));
    Map<String, StagingItemRecord> rows = new LinkedHashMap<>();
    for (StagingItemRecord item : items) {
      RepositoryRecord target = targets.get(item.repositoryId());
      rows.put(manifestLine(item, target == null ? null : target.name()), item);
    }
    Set<Long> members = staging.listRepositories(session.id()).stream()
        .map(StagingRepositoryRecord::repositoryId)
        .collect(java.util.stream.Collectors.toSet());
    Set<Long> denied = deniedItems(items, targets);
    List<Check> checks = new ArrayList<>();
    for (String line : manifest.manifest().lines().toList()) {
      StagingItemRecord item = rows.remove(line);
      if (item == null) {
        String[] fields = line.split("\u001F");
        checks.add(new Check(Long.parseLong(fields[1]), fields[2], fields[4], fields[5], null, null,
            null, null, "The staged file is missing or no longer matches the frozen manifest"));
      } else {
        checks.add(check(item, targets.get(item.repositoryId()),
            members.contains(item.repositoryId()), denied.contains(item.id()), lock));
      }
    }
    for (StagingItemRecord item : rows.values()) {
      checks.add(conflict(item, targets.get(item.repositoryId()), null,
          "The staged file is not part of the frozen manifest"));
    }
    return checks;
  }

  private Check check(
      StagingItemRecord item, RepositoryRecord repository, boolean member, boolean denied,
      boolean lock) {
    if (repository == null || !member) {
      return conflict(item, repository, null, "Repository is not part of this staging session");
    }
    try {
      requireStagingRepository(repository);
    } catch (ResponseStatusException unsupported) {
      return conflict(item, repository, null, unsupported.getReason());
    }
    RepositoryRuntime runtime = runtimes.resolve(repository).orElse(null);
    if (runtime == null || !repository.online()) {
      return conflict(item, repository, null, "Repository is offline");
    }
    if (denied) {
      return conflict(item, repository, null,
          "The user who staged this file no longer has the right to publish it");
    }
    AssetBlobRecord blob = item.assetBlobId() == null
        ? null : assets.lockLiveBlobById(item.assetBlobId()).orElse(null);
    if (blob == null || !sameContent(blob, item.sha256(), item.size())) {
      return conflict(item, repository, null,
          "The staged blob is missing or does not match the manifest");
    }
    if (!java.util.Objects.equals(repository.blobStoreId(), blob.blobStoreId())) {
      return conflict(item, repository, null,
          "Repository blob store changed after the content was staged");
    }
    Live live = live(item, lock);
    String result = result(item, live);
    if (result == null) {
      return conflict(item, repository, live.blob(), liveConflict(item, live));
    }
    // An unchanged file is not written, so only a policy that refuses every write matters.
    String refusal = adapterFor(item.format())
        .refusal(runtime, item.logicalPath(), REPLACED.equals(result));
    if (refusal != null) {
      return conflict(item, repository, live.blob(), refusal);
    }
    return new Check(item.repositoryId(), repository.name(), item.logicalPath(), item.action(),
        item, runtime, live.blob(), result, null);
  }

  private static Check conflict(
      StagingItemRecord item, RepositoryRecord repository, AssetBlobRecord live, String message) {
    return new Check(item.repositoryId(), repository == null ? null : repository.name(),
        item.logicalPath(), item.action(), item, null, live, null, message);
  }

  private Live live(StagingItemRecord item, boolean lock) {
    Optional<AssetRecord> asset = lock
        ? assets.findAssetByPathForUpdate(item.repositoryId(), item.logicalPath())
        : assets.findAssetByPath(item.repositoryId(), item.logicalPath());
    return new Live(asset.isPresent(), asset.map(AssetRecord::assetBlobId)
        .flatMap(assets::findBlobById).orElse(null));
  }

  /**
   * What promotion does with one file: added, replaced or unchanged. Null means that the live
   * content is neither the staged file nor the content that was live when it was staged.
   */
  private static String result(StagingItemRecord item, Live live) {
    if (live.blob() != null && sameContent(live.blob(), item.sha256(), item.size())) {
      return UNCHANGED;
    }
    if (StagingDao.ITEM_ADD.equals(item.action())) {
      return live.exists() ? null : ADDED;
    }
    return live.blob() != null && item.expectedSha256() != null
        && sameContent(live.blob(), item.expectedSha256(), item.expectedSize()) ? REPLACED : null;
  }

  private static boolean sameContent(AssetBlobRecord blob, String sha256, Long size) {
    return blob.sha256() != null && blob.sha256().equalsIgnoreCase(sha256)
        && size != null && size == blob.size();
  }

  private static String liveConflict(StagingItemRecord item, Live live) {
    if (!live.exists()) return "The live file was removed after it was staged";
    return StagingDao.ITEM_ADD.equals(item.action())
        ? "A different live file already exists at this path"
        : "The live file changed after it was staged";
  }

  /**
   * Returns the items whose author may no longer publish them. The author must still exist, be
   * active and hold the permission that {@code RepositorySecurityFilter} and the component upload
   * require for these formats: EDIT on the path, for a new file as well as for a replacement.
   */
  private Set<Long> deniedItems(
      List<StagingItemRecord> items, Map<Long, RepositoryRecord> targets) {
    Set<Long> denied = new HashSet<>();
    items.stream().collect(java.util.stream.Collectors.groupingBy(StagingServiceImpl::author))
        .forEach((author, files) -> {
          boolean active = author.userId() != null
              && security.findUser(author.source(), author.userId())
                  .filter(user -> "active".equalsIgnoreCase(user.status())).isPresent();
          Map<Long, RepositoryPermission> required = new LinkedHashMap<>();
          for (StagingItemRecord item : files) {
            RepositoryRecord target = targets.get(item.repositoryId());
            if (!active) {
              denied.add(item.id());
            } else if (target != null) {
              required.put(item.id(), new RepositoryPermission(
                  target.name(), target.format(), item.logicalPath(), PermissionAction.EDIT));
            }
          }
          if (required.isEmpty()) return;
          var decisions = security.decideAllFresh(author, required.values());
          required.forEach((id, permission) -> {
            var decision = decisions.get(permission);
            if (decision == null || !decision.allowed()) denied.add(id);
          });
        });
    return denied;
  }

  private static PermissionSubject author(StagingItemRecord item) {
    return new PermissionSubject(
        stringAttribute(item.attributes(), "stagedBySource"),
        stringAttribute(item.attributes(), "stagedBy"), Set.of(), null);
  }

  private static String stringAttribute(Map<String, Object> attributes, String key) {
    Object value = attributes.get(key);
    return value == null ? null : String.valueOf(value);
  }

  // ---------------------------------------------------------------------------------------------
  // Promotion apply
  // ---------------------------------------------------------------------------------------------

  /** Binds one checked file. An addition may still lose against a live upload that just committed. */
  private Check apply(Check check) {
    if (UNCHANGED.equals(check.result())) return check;
    StagingItemRecord item = check.item();
    AssetBlobRecord blob = assets.findBlobById(item.assetBlobId()).orElseThrow();
    boolean replace = REPLACED.equals(check.result());
    if (adapterFor(item.format()).publish(check.runtime(), item, blob, replace)) return check;
    Live live = live(item, true);
    if (UNCHANGED.equals(result(item, live))) {
      return new Check(check.repositoryId(), check.repository(), check.path(), check.action(), item,
          check.runtime(), live.blob(), UNCHANGED, null);
    }
    Check lost = new Check(check.repositoryId(), check.repository(), check.path(), check.action(),
        item, null, live.blob(), null, liveConflict(item, live));
    throw new PromotionConflict(
        "Promotion conflicts: " + conflictSummary(List.of(lost)), List.of(lost.row()));
  }

  /** Files that the repositories generate from the published files. */
  private List<Map<String, Object>> generated(List<Check> checks) {
    Map<Check, List<StagingItemRecord>> byRepository = new java.util.TreeMap<>(
        Comparator.comparingLong(Check::repositoryId));
    for (Check check : checks) {
      if (check.result() != null && !UNCHANGED.equals(check.result())) {
        byRepository.computeIfAbsent(check, key -> new ArrayList<>()).add(check.item());
      }
    }
    List<Map<String, Object>> rows = new ArrayList<>();
    byRepository.forEach((target, items) -> adapterFor(target.runtime().format())
        .generatedPaths(items).forEach(path -> rows.add(Map.of(
            "repositoryId", target.repositoryId(), "repository", target.repository(),
            "path", path))));
    return rows;
  }

  /**
   * Records the failure of a promotion attempt without touching live content: the session stays
   * FROZEN with an error report, so a temporary failure can be retried.
   */
  private void recordPromotionFailure(
      long sessionId, RuntimeException error, PermissionSubject actor, String remoteAddr) {
    if (error instanceof ResponseStatusException refused
        && Set.of(HttpStatus.FORBIDDEN, HttpStatus.NOT_FOUND).contains(refused.getStatusCode())) {
      // Someone who may not promote the session must not write into its reports either.
      return;
    }
    try {
      transaction.executeWithoutResult(status -> {
        StagingSessionRecord session = staging.lockSession(sessionId).orElse(null);
        if (session == null
            || session.state().equals(StagingDao.SESSION_PROMOTED)
            || session.state().equals(StagingDao.SESSION_CANCELLED)) {
          return;
        }
        String message = error instanceof ResponseStatusException refused
            ? refused.getReason() : String.valueOf(error);
        List<Map<String, Object>> rows = error instanceof PromotionConflict conflict
            ? conflict.rows : List.of();
        Map<String, Object> report = reportBody(sessionId, null, rows, List.of(), message);
        staging.insertReport(new StagingReportRecord(
            null, sessionId, StagingDao.REPORT_PROMOTION, false, null, report, Instant.now()));
        audit(actor, remoteAddr, "staging-promote", session, "failed", Map.of("error", message));
      });
    } catch (RuntimeException ignored) {
      // The original promotion error remains the primary result.
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Manifest
  // ---------------------------------------------------------------------------------------------

  /**
   * The canonical manifest text: one line per file, in the order of the items, holding the
   * repository, the action, the staged content and the expected live content. Freeze stores it
   * verbatim; promotion reads it back and compares it with the lines of the item rows. Fields are
   * separated by the ASCII unit separator and escaped, so PostgreSQL (which rejects NUL in text)
   * stores the same bytes MySQL does.
   */
  static String manifestText(List<StagingItemRecord> items, Map<Long, String> repositoryNames) {
    StringBuilder manifest = new StringBuilder();
    for (StagingItemRecord item : items) {
      manifest.append(manifestLine(item, repositoryNames.get(item.repositoryId()))).append('\n');
    }
    return manifest.toString();
  }

  private static String manifestLine(StagingItemRecord item, String repositoryName) {
    return String.join("\u001F",
        "item",
        field(item.repositoryId()),
        field(repositoryName),
        field(item.format().id()),
        field(item.logicalPath()),
        field(item.action()),
        field(item.assetBlobId()),
        field(item.sha256()),
        field(item.size()),
        field(item.contentType()),
        "expected=" + (item.expectedSha256() == null
            ? "absent" : field(item.expectedSha256()) + "@" + field(item.expectedSize())));
  }

  private static String field(Object value) {
    String text = value == null ? "" : String.valueOf(value);
    return text.replace("\\", "\\\\")
        .replace("\u0000", "\\0")
        .replace("\r", "\\r")
        .replace("\n", "\\n")
        .replace("\u001F", "\\u001F");
  }

  // ---------------------------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------------------------

  private StagingSessionView view(StagingSessionRecord session) {
    List<StagingRepositoryRecord> memberships = staging.listRepositories(session.id());
    return sessionView(
        session,
        memberships,
        repositoryNames(memberships.stream().map(StagingRepositoryRecord::repositoryId).toList()),
        staging.countItems(session.id()));
  }

  private Map<Long, String> repositoryNames(List<Long> repositoryIds) {
    if (repositoryIds.isEmpty()) {
      return Map.of();
    }
    return repositories.findByIds(repositoryIds).stream()
        .collect(java.util.stream.Collectors.toMap(RepositoryRecord::id, RepositoryRecord::name));
  }

  private static StagingSessionView sessionView(
      StagingSessionRecord session,
      List<StagingRepositoryRecord> memberships,
      Map<Long, String> repositoryNames,
      long itemCount) {
    List<StagingRepositoryView> repositoryViews = memberships.stream()
        .map(repo -> new StagingRepositoryView(
            repo.repositoryId(),
            repositoryNames.get(repo.repositoryId()),
            repo.format() == null ? null : repo.format().id()))
        .toList();
    // Counters are aggregated in the database: listing every item just to call size() would
    // materialize up to max-items rows per session for each admin list request.
    return new StagingSessionView(session, repositoryViews, itemCount);
  }

  private void requireSessionWritable(
      StagingSessionRecord session, RepositoryRuntime runtime, PermissionSubject actor) {
    requireOwnerOrAdmin(session, actor);
    requireState(session, WRITABLE, "Staging session is not OPEN");
    requireNotExpired(session);
    if (!staging.hasRepository(session.id(), runtime.id())) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "Repository is not part of this staging session");
    }
  }

  private StagingSessionRecord lockOwnedSession(long sessionId, PermissionSubject actor) {
    StagingSessionRecord session = staging.lockSession(sessionId)
        .orElseThrow(() -> new ResponseStatusException(
            HttpStatus.NOT_FOUND, "Staging session not found"));
    requireOwnerOrAdmin(session, actor);
    return session;
  }

  private StagingSessionRecord findSession(long sessionId) {
    return staging.findSessionById(sessionId)
        .orElseThrow(() -> new ResponseStatusException(
            HttpStatus.NOT_FOUND, "Staging session not found"));
  }

  /** Resolves a session by numeric id or by name; 404 when unknown. */
  public StagingSessionRecord findSessionByKey(String key, boolean lock) {
    if (key == null || key.isBlank()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing staging session");
    }
    String value = key.trim();
    try {
      long id = Long.parseLong(value);
      Optional<StagingSessionRecord> found = lock
          ? staging.lockSession(id)
          : staging.findSessionById(id);
      return found.orElseThrow(() -> new ResponseStatusException(
          HttpStatus.NOT_FOUND, "Staging session not found"));
    } catch (NumberFormatException ignored) {
      Optional<StagingSessionRecord> found = lock
          ? staging.lockSessionByName(value)
          : staging.findSessionByName(value);
      return found.orElseThrow(() -> new ResponseStatusException(
          HttpStatus.NOT_FOUND, "Staging session not found"));
    }
  }

  private StagingSessionRecord lockSessionByKey(String key) {
    return findSessionByKey(key, true);
  }

  private void requireOwnerOrAdmin(StagingSessionRecord session, PermissionSubject actor) {
    if (!owns(session, actor) && !isAdmin(actor)) {
      throw new ResponseStatusException(
          HttpStatus.FORBIDDEN, "Staging session belongs to another user");
    }
  }

  private boolean owns(StagingSessionRecord session, PermissionSubject actor) {
    return actor != null
        && java.util.Objects.equals(session.ownerSource(), actor.source())
        && java.util.Objects.equals(session.ownerUserId(), actor.userId());
  }

  private boolean isAdmin(PermissionSubject actor) {
    return actor != null && security.decide(actor, ADMIN_PERMISSION).allowed();
  }

  /** Owners may promote their own session, but still need the promotion permission. */
  private boolean canPromote(PermissionSubject actor) {
    return actor != null && security.decide(actor, PROMOTE_PERMISSION).allowed();
  }

  private static void requireState(
      StagingSessionRecord session, Set<String> states, String message) {
    if (!states.contains(session.state())) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
  }

  private static void requireNotExpired(StagingSessionRecord session) {
    if (session.expiresAt() != null && !session.expiresAt().isAfter(Instant.now())) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Staging session has expired");
    }
  }

  private List<RepositoryRecord> resolveStagingRepositories(List<String> names) {
    List<RepositoryRecord> targets = new ArrayList<>();
    for (String name : names) {
      RepositoryRecord repository = repositories.findByName(name)
          .orElseThrow(() -> new ResponseStatusException(
              HttpStatus.NOT_FOUND, "Repository not found: " + name));
      requireStagingRepository(repository);
      targets.add(repository);
    }
    return targets;
  }

  /** Only hosted Raw repositories and hosted Maven RELEASE repositories are staging targets. */
  private void requireStagingRepository(RepositoryRecord repository) {
    if (repository.type() != RepositoryType.HOSTED) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST,
          "Staging requires hosted repositories: " + repository.name());
    }
    boolean supported = contentAdapters.containsKey(repository.format())
        && (repository.format() != RepositoryFormat.MAVEN2
            || "RELEASE".equalsIgnoreCase(repository.versionPolicy()));
    if (!supported) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST,
          "The first release stages Raw hosted and Maven hosted (RELEASE) repositories: "
              + repository.name());
    }
  }

  private StagingContentAdapter adapterFor(RepositoryFormat format) {
    return contentAdapters.get(format);
  }

  private static RepositoryFormat formatOf(StagingContentAdapter adapter) {
    for (RepositoryFormat format : RepositoryFormat.values()) {
      if (adapter.supports(format)) {
        return format;
      }
    }
    throw new IllegalStateException(
        "Staging adapter supports no repository format: " + adapter.getClass().getName());
  }

  private void releaseItemBlob(StagingItemRecord item) {
    if (item.id() != null && item.assetBlobId() != null) {
      blobReferences.releaseOwner(BLOB_OWNER_TYPE, item.id());
    }
  }

  private static StagingItemRecord withId(StagingItemRecord item, long id) {
    return new StagingItemRecord(
        id, item.sessionId(), item.repositoryId(), item.format(), item.logicalPath(),
        item.logicalPathHash(), item.action(), item.status(), item.blobStoreId(),
        item.assetBlobId(), item.contentType(), item.size(), item.sha256(), item.md5(),
        item.sha1(), item.sourcePath(), item.expectedSha256(), item.expectedSize(),
        item.attributes(), item.createdAt(), item.updatedAt());
  }

  private static String missing(Collection<Long> wanted, Collection<Long> locked) {
    LinkedHashSet<Long> remaining = new LinkedHashSet<>(wanted);
    remaining.removeAll(new LinkedHashSet<>(locked));
    return remaining.stream().map(String::valueOf)
        .reduce((left, right) -> left + ", " + right).orElse("unknown");
  }

  static String sha256Hex(String value) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      return java.util.HexFormat.of().formatHex(
          digest.digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }

  private static Map<String, Object> reportBody(
      long sessionId,
      String manifestSha256,
      List<Map<String, Object>> items,
      List<Map<String, Object>> generated,
      String error) {
    Map<String, Object> report = new LinkedHashMap<>();
    report.put("sessionId", sessionId);
    report.put("promotable", error == null);
    report.put("manifestSha256", manifestSha256);
    report.put("items", items);
    report.put("generated", generated);
    if (error != null) {
      report.put("error", error);
    }
    return report;
  }

  /** The first conflicts, for the error message. The report rows hold all of them. */
  private static String conflictSummary(List<Check> checks) {
    return checks.stream()
        .filter(check -> check.result() == null)
        .limit(5)
        .map(check -> check.repository() + "/" + check.path() + " (" + check.message() + ")")
        .reduce((left, right) -> left + "; " + right)
        .orElse(null);
  }

  private void audit(
      PermissionSubject actor,
      String remoteAddr,
      String permission,
      StagingSessionRecord session,
      String outcome,
      Map<String, Object> details) {
    try {
      Map<String, Object> payload = new LinkedHashMap<>(details);
      payload.put("sessionId", session.id());
      payload.put("sessionName", session.name());
      payload.put("revision", session.revision());
      audit.insert(new SecurityAuditDao.AuditLogRecord(
          java.time.LocalDateTime.now(),
          actorSource(actor),
          actorUserId(actor),
          null,
          null,
          remoteAddr,
          "INTERNAL",
          "/internal/staging/sessions/" + session.id(),
          permission,
          outcome.equals("failed") ? 500 : 200,
          outcome.toUpperCase(Locale.ROOT),
          payload));
    } catch (RuntimeException ignored) {
      // Staging correctness never depends on the audit sink.
    }
  }

  private static String actorSource(PermissionSubject actor) {
    return actor == null || actor.source() == null ? "anonymous" : actor.source();
  }

  private static String actorUserId(PermissionSubject actor) {
    return actor == null || actor.userId() == null ? "anonymous" : actor.userId();
  }

  /** Live content of one path. */
  private record Live(boolean exists, AssetBlobRecord blob) {
  }

  /** One manifest entry with the outcome of the promotion checks; a null result is a conflict. */
  private record Check(
      long repositoryId,
      String repository,
      String path,
      String action,
      StagingItemRecord item,
      RepositoryRuntime runtime,
      AssetBlobRecord live,
      String result,
      String message) {
    private Map<String, Object> row() {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("repositoryId", repositoryId);
      row.put("repository", repository);
      row.put("path", path);
      row.put("action", action);
      row.put("result", result == null ? "conflict" : result);
      if (message != null) {
        row.put("message", message);
      }
      if (item != null) {
        row.put("sha256", item.sha256());
        row.put("size", item.size());
        row.put("contentType", item.contentType());
      }
      if (live != null) {
        row.put("previousAssetBlobId", live.id());
        row.put("previousBlobStoreId", live.blobStoreId());
        row.put("previousSha256", live.sha256());
        row.put("previousSize", live.size());
        row.put("previousContentType", live.contentType());
      }
      return row;
    }
  }

  /** Rejects a promotion as a whole and carries one row per file into the failure report. */
  private static final class PromotionConflict extends ResponseStatusException {
    private final transient List<Map<String, Object>> rows;

    private PromotionConflict(String reason, List<Map<String, Object>> rows) {
      super(HttpStatus.CONFLICT, reason);
      this.rows = rows;
    }
  }
}
