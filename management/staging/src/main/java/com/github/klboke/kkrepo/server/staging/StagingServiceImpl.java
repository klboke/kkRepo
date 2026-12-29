package com.github.klboke.kkrepo.server.staging;

import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.core.WritePolicy;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BlobReferenceDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityAuditDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingManifestRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingReportRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingRepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingSessionRecord;
import com.github.klboke.kkrepo.server.blob.BlobReferenceCodec;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import com.github.klboke.kkrepo.staging.StagingBlobSource;
import com.github.klboke.kkrepo.staging.StagingComponents;
import com.github.klboke.kkrepo.staging.StagingContentAdapter;
import com.github.klboke.kkrepo.staging.StagingService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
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
  private static final Set<String> ACTIVE_FOR_READ = Set.of(
      StagingDao.SESSION_OPEN,
      StagingDao.SESSION_FROZEN);
  private static final Set<String> WRITABLE = Set.of(StagingDao.SESSION_OPEN);

  private final StagingDao staging;
  private final RepositoryDao repositories;
  private final AssetDao assets;
  private final BlobReferenceDao blobReferences;
  private final RepositoryRuntimeRegistry runtimes;
  private final RawHostedService rawHosted;
  private final BlobStorageRegistry blobStorageRegistry;
  private final SecurityAuditDao audit;
  private final SecurityManagementService security;
  private final TransactionTemplate transaction;
  private final Map<RepositoryFormat, StagingContentAdapter> contentAdapters;
  private final int maxItems;

  public StagingServiceImpl(
      StagingDao staging,
      RepositoryDao repositories,
      AssetDao assets,
      BlobReferenceDao blobReferences,
      RepositoryRuntimeRegistry runtimes,
      RawHostedService rawHosted,
      BlobStorageRegistry blobStorageRegistry,
      SecurityAuditDao audit,
      SecurityManagementService security,
      List<StagingContentAdapter> contentAdapters,
      org.springframework.transaction.PlatformTransactionManager transactionManager,
      @Value("${kkrepo.staging.max-items:1000}") int maxItems) {
    this.staging = staging;
    this.repositories = repositories;
    this.assets = assets;
    this.blobReferences = blobReferences;
    this.runtimes = runtimes;
    this.rawHosted = rawHosted;
    this.blobStorageRegistry = blobStorageRegistry;
    this.audit = audit;
    this.security = security;
    this.transaction = new TransactionTemplate(transactionManager);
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
        memberships.values().stream().flatMap(List::stream).toList());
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
   * every item's recorded expected live content with the repository: a path whose live content
   * changed since it was staged fails the freeze with 409 and names the path, and the session
   * stays OPEN so the file can be re-staged. Live content that already equals the staged file is
   * not a conflict.
   */
  @Transactional
  public StagingSessionView freeze(long sessionId, PermissionSubject actor, String remoteAddr) {
    StagingSessionRecord session = lockOwnedSession(sessionId, actor);
    requireState(session, Set.of(StagingDao.SESSION_OPEN),
        "Only an OPEN staging session can be frozen");
    requireNotExpired(session);
    List<StagingItemRecord> items = staging.listItems(session.id());
    if (items.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Staging session has no items");
    }
    if (items.size() > maxItems) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "Staging session has " + items.size() + " items; the configured limit is " + maxItems);
    }
    List<Long> repositoryIds = items.stream().map(StagingItemRecord::repositoryId).distinct().toList();
    List<Long> locked = staging.lockRepositories(repositoryIds);
    if (locked.size() != new LinkedHashSet<>(repositoryIds).size()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "A staging target repository no longer exists: "
              + missing(repositoryIds, locked));
    }
    for (StagingItemRecord item : items) {
      String drift = expectedLiveDriftAtFreeze(item.repositoryId(), item);
      if (drift != null) {
        throw new ResponseStatusException(HttpStatus.CONFLICT,
            "Live content changed after staging: " + item.logicalPath() + " (" + drift + ")");
      }
    }
    String manifestText = manifestText(items);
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
    return runPreflight(session);
  }

  /**
   * Promotes the frozen session in one database transaction.
   *
   * <p>The transaction locks the session, takes a shared lock on every target repository in
   * ascending id order, verifies the manifest still matches the item rows, runs every promotion
   * check again, then binds the staged blobs to the live assets and records the report. One
   * conflict rejects the whole promotion: the transaction rolls back, the session stays FROZEN and
   * a failure report is stored so a temporary failure can be retried.
   */
  public StagingReport promote(long sessionId, PermissionSubject actor, String remoteAddr) {
    try {
      return transaction.execute(status ->
          promoteInTransaction(sessionId, actor, remoteAddr));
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
    List<StagingItemRecord> items = staging.listItems(session.id());
    if (items.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Staging session has no items");
    }
    StagingManifestRecord manifest = staging.lockManifestBySession(session.id())
        .orElseThrow(() -> new ResponseStatusException(
            HttpStatus.CONFLICT, "Staging session has no frozen manifest"));
    if (!manifest.manifestSha256().equals(sha256Hex(manifestText(items)))) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "Staging items no longer match the frozen manifest");
    }
    // Shared locks: deletion and settings changes wait, normal uploads to other paths do not.
    List<Long> repositoryIds = items.stream().map(StagingItemRecord::repositoryId).distinct().toList();
    List<Long> locked = staging.lockRepositoriesShared(repositoryIds);
    if (locked.size() != new LinkedHashSet<>(repositoryIds).size()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "A staging target repository no longer exists: " + missing(repositoryIds, locked));
    }
    Map<Long, RepositoryRuntime> runtimeById = new LinkedHashMap<>();
    for (Long repositoryId : new LinkedHashSet<>(repositoryIds)) {
      RepositoryRecord record = repositories.findById(repositoryId)
          .orElseThrow(() -> new ResponseStatusException(
              HttpStatus.CONFLICT, "Repository " + repositoryId + " no longer exists"));
      requireStagingRepository(record);
      runtimeById.put(repositoryId, runtimes.resolve(record).orElseThrow(
          () -> new ResponseStatusException(
              HttpStatus.CONFLICT, "Repository " + record.name() + " is not available")));
    }
    List<ItemValidation> validations = validate(session, items, actor);
    List<ItemValidation> conflicts = validations.stream()
        .filter(validation -> validation.status().equals(StagingDao.ITEM_CONFLICT))
        .toList();
    if (!conflicts.isEmpty()) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "Promotion conflicts: " + conflictSummary(conflicts));
    }
    List<Map<String, Object>> results = new ArrayList<>();
    for (StagingItemRecord item : items) {
      RepositoryRuntime runtime = runtimeById.get(item.repositoryId());
      Optional<AssetRecord> previous = assets.findAssetByPath(
          item.repositoryId(), item.logicalPath());
      AssetBlobRecord previousBlob = previous.isEmpty() || previous.get().assetBlobId() == null
          ? null : assets.findBlobById(previous.get().assetBlobId()).orElse(null);
      String result = applyItem(runtime, item, actor);
      blobReferences.releaseOwner(BLOB_OWNER_TYPE, item.id());
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("repositoryId", item.repositoryId());
      row.put("repository", runtime.name());
      row.put("path", item.logicalPath());
      row.put("action", item.action());
      row.put("result", result);
      row.put("sha256", item.sha256());
      row.put("size", item.size());
      row.put("stagedAttributes", item.attributes());
      if (previousBlob != null) {
        row.put("previousAssetBlobId", previousBlob.id());
        row.put("previousBlobStoreId", previousBlob.blobStoreId());
        row.put("previousSha256", previousBlob.sha256());
        row.put("previousSize", previousBlob.size());
        row.put("previousContentType", previousBlob.contentType());
      }
      results.add(row);
    }
    Instant finishedAt = Instant.now();
    Map<String, Object> report = reportBody(session.id(), true, manifest.manifestSha256(), results, null);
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
        Map.of("reportId", reportId, "items", items.size()));
    return new StagingReport(
        true, StagingDao.REPORT_PROMOTION, manifest.manifestSha256(), List.copyOf(results), null);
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
    Object items = report.get("items");
    List<Map<String, Object>> rows = items instanceof List<?> list
        ? list.stream()
            .filter(Map.class::isInstance)
            .map(row -> {
              @SuppressWarnings("unchecked")
              Map<String, Object> casted = (Map<String, Object>) row;
              return casted;
            })
            .toList()
        : List.of();
    Object error = report.get("error");
    return new StagingReport(
        record.successful(),
        record.kind(),
        record.manifestSha256(),
        rows,
        error == null ? null : String.valueOf(error));
  }

  // ---------------------------------------------------------------------------------------------
  // Staged content
  // ---------------------------------------------------------------------------------------------

  @Transactional(readOnly = true)
  public Optional<RepositoryResponse> getStagedContent(
      RepositoryRuntime runtime,
      String sessionKey,
      String rawPath,
      boolean headOnly,
      PermissionSubject actor,
      String repositoryBaseUrl) {
    StagingSessionRecord session = findSessionByKey(sessionKey, false);
    return getStagedContent(runtime, session, rawPath, headOnly, actor, repositoryBaseUrl);
  }

  /**
   * Reads through a session view. If the session holds the path, the staged bytes are returned -
   * they are exactly what promotion will publish at that URL. Otherwise the caller falls back to
   * live content; generated metadata (Maven {@code maven-metadata.xml}) is rebuilt from live and
   * staged versions.
   */
  @Transactional(readOnly = true)
  public Optional<RepositoryResponse> getStagedContent(
      RepositoryRuntime runtime,
      StagingSessionRecord session,
      String rawPath,
      boolean headOnly,
      PermissionSubject actor,
      String repositoryBaseUrl) {
    requireSessionReadable(session, runtime, actor);
    StagingContentAdapter adapter = adapterFor(runtime.format());
    String path;
    if (adapter != null) {
      Optional<String> normalized = adapter.normalizePath(rawPath);
      if (normalized.isEmpty()) {
        return Optional.empty();
      }
      path = normalized.get();
    } else if (runtime.format() == RepositoryFormat.RAW) {
      if (rawPath == null || rawPath.isBlank() || rawPath.endsWith("/")) {
        return Optional.empty();
      }
      path = RawHostedService.normalizeAssetPath(rawPath);
    } else {
      throw new RepositoryExceptions.MethodNotAllowed(
          "Staging reads are not supported for " + runtime.format().id() + " repositories");
    }
    if (adapter != null && adapter.generatedMetadataPreferred(runtime, rawPath)) {
      Optional<RepositoryResponse> generated = adapter.generatedMetadata(
          runtime, session.id(), rawPath, headOnly, repositoryBaseUrl);
      if (generated.isPresent()) {
        return generated;
      }
    }
    Optional<StagingItemRecord> staged = staging.findItem(
        session.id(), runtime.id(), PersistenceHashes.pathHash(path));
    if (staged.isEmpty()) {
      return adapter == null
          ? Optional.empty()
          : adapter.generatedMetadata(runtime, session.id(), rawPath, headOnly, repositoryBaseUrl);
    }
    StagingItemRecord item = staged.get();
    AssetBlobRecord blob = item.assetBlobId() == null
        ? null
        : assets.findBlobById(item.assetBlobId()).orElse(null);
    if (blob == null) {
      throw new RepositoryExceptions.NotFoundException("Staged blob is missing for " + path);
    }
    return Optional.of(stagedResponse(runtime, item, blob, path, headOnly));
  }

  /** Returns the staged item/blob identity without materializing a protocol response. */
  @Transactional(readOnly = true)
  public Optional<StagedContent> findStagedContent(
      RepositoryRuntime runtime,
      String sessionKey,
      String rawPath,
      PermissionSubject actor) {
    StagingSessionRecord session = findSessionByKey(sessionKey, false);
    requireSessionReadable(session, runtime, actor);
    StagingContentAdapter adapter = adapterFor(runtime.format());
    if (adapter == null) {
      return Optional.empty();
    }
    Optional<String> normalized = adapter.normalizePath(rawPath);
    if (normalized.isEmpty()) {
      return Optional.empty();
    }
    Optional<StagingItemRecord> staged = staging.findItem(
        session.id(), runtime.id(), PersistenceHashes.pathHash(normalized.get()));
    if (staged.isEmpty()) {
      return Optional.empty();
    }
    StagingItemRecord item = staged.get();
    AssetBlobRecord blob = item.assetBlobId() == null
        ? null
        : assets.findBlobById(item.assetBlobId()).orElse(null);
    return Optional.of(new StagedContent(item, blob));
  }

  /** Reads a small staged payload, used by protocol boundaries that need raw bytes. */
  public byte[] readStagedBody(AssetBlobRecord blob) {
    if (blob == null) {
      throw new RepositoryExceptions.NotFoundException("Staged blob is missing");
    }
    BlobReference reference = BlobReferenceCodec.reference(
        blob.blobRef(), blob.objectKey(), blob.sha256(), blob.size());
    try (InputStream body = blobStorageRegistry.forBlobStoreId(blob.blobStoreId())
        .get(reference)
        .orElseThrow(() -> new RepositoryExceptions.NotFoundException(blob.objectKey()))) {
      return body.readAllBytes();
    } catch (IOException error) {
      throw new java.io.UncheckedIOException(error);
    }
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
    if (adapter == null && runtime.format() != RepositoryFormat.RAW) {
      throw new RepositoryExceptions.MethodNotAllowed(
          "Staging writes are not supported for " + runtime.format().id() + " repositories");
    }
    requireItemBudgetAtAdmission(session, runtime, adapter, rawPath);
    StagingContentAdapter.StagedUpload upload;
    if (adapter == null) {
      try (InputStream body = request.getInputStream()) {
        upload = stageRaw(
            runtime, rawPath, body, request.getContentType(), actorUserId(actor), remoteAddr);
      }
    } else {
      upload = adapter.stageRequest(
              runtime, rawPath, request, actorUserId(actor), remoteAddr)
          .orElseGet(() -> {
            try (InputStream body = request.getInputStream()) {
              return adapter.stage(
                  runtime, rawPath, body, request.getContentType(), actorUserId(actor), remoteAddr);
            } catch (IOException error) {
              throw new java.io.UncheckedIOException(error);
            }
          });
    }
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
      StagingContentAdapter adapter,
      String rawPath) {
    if (rawPath == null || staging.countItems(session.id()) < maxItems) {
      return;
    }
    Optional<String> path = adapter == null
        ? Optional.of(RawHostedService.normalizeAssetPath(rawPath))
        : adapter.normalizePath(rawPath);
    if (path.isEmpty()) {
      return;
    }
    if (staging.findItem(session.id(), runtime.id(), PersistenceHashes.pathHash(path.get())).isEmpty()) {
      throw itemBudgetExceeded();
    }
  }

  private ResponseStatusException itemBudgetExceeded() {
    return new ResponseStatusException(
        HttpStatus.CONFLICT,
        "Staging session reached the configured limit of " + maxItems + " items");
  }

  private StagingContentAdapter.StagedUpload stageRaw(
      RepositoryRuntime runtime,
      String rawPath,
      InputStream body,
      String contentType,
      String actor,
      String remoteAddr) {
    String path = RawHostedService.normalizeAssetPath(rawPath);
    AssetBlobRecord blob = rawHosted.storeStagedBlob(
        runtime, path, body, contentType, Map.of(), actor, remoteAddr);
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put(StagingComponents.ATTRIBUTE,
        StagingComponents.encode(rawComponent(runtime, path)));
    return new StagingContentAdapter.StagedUpload(blob, path, contentType, attributes);
  }

  private StagingWriteResult persistStagedUpload(
      StagingSessionRecord session,
      RepositoryRuntime runtime,
      StagingContentAdapter.StagedUpload upload,
      PermissionSubject actor,
      String remoteAddr) {
    String path = upload.logicalPath();
    WritePolicy policy = WritePolicy.parse(runtime.writePolicy());
    Optional<AssetRecord> live = assets.findAssetByPath(runtime.id(), path);
    if (policy == WritePolicy.DENY) {
      throw new RepositoryExceptions.WritePolicyDenied("Write policy DENY forbids writing " + path);
    }
    if (policy == WritePolicy.ALLOW_ONCE && live.isPresent()) {
      throw new RepositoryExceptions.WritePolicyDenied(
          "Write policy ALLOW_ONCE forbids overwriting " + path);
    }
    AssetBlobRecord blob = upload.blob();
    Map<String, Object> attributes = new LinkedHashMap<>();
    if (upload.attributes() != null) {
      attributes.putAll(upload.attributes());
    }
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
        upload.contentType() == null || upload.contentType().isBlank()
            ? blob.contentType() : upload.contentType(),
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
      OptionalLong inserted = staging.tryInsertItem(candidate);
      if (inserted.isPresent()) {
        itemId = inserted.getAsLong();
      } else {
        StagingItemRecord winner = staging.findItem(
                session.id(), runtime.id(), PersistenceHashes.pathHash(path))
            .orElseThrow(() -> new IllegalStateException("Staged item insert lost without a winner"));
        itemId = winner.id();
        releaseItemBlob(winner);
        staging.updateItem(withId(candidate, itemId));
      }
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
    String path;
    if (adapter != null) {
      path = adapter.normalizePath(rawPath).orElseThrow(
          () -> new RepositoryExceptions.BadRequestException(
              "Staging delete requires a concrete content path"));
    } else if (runtime.format() == RepositoryFormat.RAW) {
      path = RawHostedService.normalizeAssetPath(rawPath);
    } else {
      throw new RepositoryExceptions.MethodNotAllowed(
          "Staging deletes are not supported for " + runtime.format().id() + " repositories");
    }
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

  private StagingReport runPreflight(StagingSessionRecord session) {
    List<StagingItemRecord> items = staging.listItems(session.id());
    if (items.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Staging session has no items");
    }
    if (items.size() > maxItems) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT,
          "Staging session has " + items.size() + " items; the configured limit is " + maxItems);
    }
    List<ItemValidation> validations = validate(session, items, null);
    List<Map<String, Object>> results = new ArrayList<>();
    List<ItemValidation> conflicts = new ArrayList<>();
    for (ItemValidation validation : validations) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("repositoryId", validation.item().repositoryId());
      row.put("path", validation.item().logicalPath());
      row.put("action", validation.item().action());
      row.put("status", validation.status());
      if (validation.message() != null) {
        row.put("message", validation.message());
      }
      results.add(row);
      if (validation.status().equals(StagingDao.ITEM_CONFLICT)) {
        conflicts.add(validation);
      }
    }
    String manifestText = manifestText(items);
    boolean promotable = conflicts.isEmpty();
    Map<String, Object> report = reportBody(
        session.id(), promotable, sha256Hex(manifestText), results,
        promotable ? null : conflictSummary(conflicts));
    staging.insertReport(new StagingReportRecord(
        null, session.id(), StagingDao.REPORT_PREFLIGHT, promotable,
        sha256Hex(manifestText), report, Instant.now()));
    return new StagingReport(promotable, StagingDao.REPORT_PREFLIGHT,
        sha256Hex(manifestText), List.copyOf(results), promotable ? null : conflictSummary(conflicts));
  }

  /**
   * The promotion checks, in manifest order. Every rule that can force a conflict runs here; a
   * later phase that only inspects must pass {@code promoter} as {@code null} to skip the
   * per-author rights recheck (preflight reports the state, promotion decides).
   */
  private List<ItemValidation> validate(
      StagingSessionRecord session, List<StagingItemRecord> items, PermissionSubject promoter) {
    Map<Long, RepositoryRecord> repositoryCache = new LinkedHashMap<>();
    List<ItemValidation> results = new ArrayList<>();
    for (StagingItemRecord item : items.stream()
        .sorted(Comparator.comparingLong(StagingItemRecord::repositoryId)
            .thenComparing(StagingItemRecord::logicalPath))
        .toList()) {
      RepositoryRecord repository = repositoryCache.computeIfAbsent(
          item.repositoryId(), id -> repositories.findById(id).orElse(null));
      if (repository == null) {
        results.add(new ItemValidation(item, StagingDao.ITEM_CONFLICT,
            "Target repository no longer exists"));
        continue;
      }
      if (!staging.hasRepository(session.id(), repository.id())) {
        results.add(new ItemValidation(item, StagingDao.ITEM_CONFLICT,
            "Repository is not part of this staging session"));
        continue;
      }
      try {
        requireStagingRepository(repository);
      } catch (ResponseStatusException error) {
        results.add(new ItemValidation(item, StagingDao.ITEM_CONFLICT,
            error.getReason() == null ? "Repository is not a supported staging target"
                : error.getReason()));
        continue;
      }
      if (!repository.online()) {
        results.add(new ItemValidation(item, StagingDao.ITEM_CONFLICT,
            "Repository is offline"));
        continue;
      }
      WritePolicy policy = WritePolicy.parse(repository.writePolicy());
      if (policy == WritePolicy.DENY) {
        results.add(new ItemValidation(item, StagingDao.ITEM_CONFLICT,
            "Repository write policy is DENY"));
        continue;
      }
      if (repository.blobStoreId() == null) {
        results.add(new ItemValidation(item, StagingDao.ITEM_CONFLICT,
            "Repository has no blob store"));
        continue;
      }
      // The author must still be able to publish the file at promotion time: the user must still
      // exist and be active, and must still hold add-or-edit rights on the path, including
      // content selectors. A session never gives anyone extra rights.
      if (promoter != null && !authorMayPublish(repository, item)) {
        results.add(new ItemValidation(item, StagingDao.ITEM_CONFLICT,
            "The user who staged this file no longer has the right to publish it"));
        continue;
      }
      Optional<AssetRecord> live = assets.findAssetByPath(repository.id(), item.logicalPath());
      Optional<AssetBlobRecord> blob = item.assetBlobId() == null
          ? Optional.empty()
          : assets.lockLiveBlobById(item.assetBlobId());
      if (blob.isEmpty()) {
        results.add(new ItemValidation(item, StagingDao.ITEM_CONFLICT,
            "Staged blob is no longer available"));
        continue;
      }
      String mismatch = blobMismatch(blob.get(), item);
      if (mismatch != null) {
        results.add(new ItemValidation(item, StagingDao.ITEM_CONFLICT, mismatch));
        continue;
      }
      if (repository.blobStoreId() != blob.get().blobStoreId()) {
        results.add(new ItemValidation(item, StagingDao.ITEM_CONFLICT,
            "Repository blob store changed after the content was staged"));
        continue;
      }
      StagingContentAdapter adapter = adapterFor(item.format());
      if (adapter != null) {
        String error = adapter.validateItem(repository, item, live.orElse(null));
        if (error != null) {
          results.add(new ItemValidation(item, StagingDao.ITEM_CONFLICT, error));
          continue;
        }
      }
      if (item.action().equals(StagingDao.ITEM_ADD) && live.isPresent()) {
        Optional<AssetBlobRecord> liveBlob = live.get().assetBlobId() == null
            ? Optional.empty()
            : assets.findBlobById(live.get().assetBlobId());
        if (liveBlob.isPresent()
            && java.util.Objects.equals(liveBlob.get().sha256(), item.sha256())) {
          results.add(new ItemValidation(item, StagingDao.ITEM_VALIDATED, null));
        } else {
          results.add(new ItemValidation(item, StagingDao.ITEM_CONFLICT,
              "A different live asset already exists at this path"));
        }
        continue;
      }
      if (item.action().equals(StagingDao.ITEM_REPLACE)
          && policy == WritePolicy.ALLOW_ONCE && live.isPresent()) {
        results.add(new ItemValidation(item, StagingDao.ITEM_CONFLICT,
            "Write policy ALLOW_ONCE forbids replacing a live asset"));
        continue;
      }
      if (item.action().equals(StagingDao.ITEM_REPLACE)) {
        String drift = expectedLiveIdentityDrift(repository.id(), item, "replacement");
        if (drift != null) {
          results.add(new ItemValidation(item, StagingDao.ITEM_CONFLICT, drift));
          continue;
        }
      }
      results.add(new ItemValidation(item, StagingDao.ITEM_VALIDATED, null));
    }
    return results;
  }

  /**
   * Freeze-time comparison of an item's recorded expected live content with the repository. Unlike
   * the promotion-time drift check this does not lock the live asset row; the exclusive repository
   * lock the freeze holds already serializes it against normal uploads.
   */
  private String expectedLiveDriftAtFreeze(long repositoryId, StagingItemRecord item) {
    if (item.expectedSha256() == null && item.expectedSize() == null) {
      return null;
    }
    Optional<AssetRecord> live = assets.findAssetByPath(repositoryId, item.logicalPath());
    if (live.isEmpty()) {
      // The expected content is already gone: a replacement would re-add the staged content
      // without overwriting anything newer.
      return null;
    }
    AssetBlobRecord liveBlob = live.get().assetBlobId() == null
        ? null
        : assets.findBlobById(live.get().assetBlobId()).orElse(null);
    if (liveBlob == null) {
      return "the live blob is no longer available";
    }
    if (item.expectedSha256() != null
        && !item.expectedSha256().equalsIgnoreCase(
            liveBlob.sha256() == null ? "" : liveBlob.sha256())) {
      return "the live file has different bytes now";
    }
    if (item.expectedSize() != null && item.expectedSize() != liveBlob.size()) {
      return "the live file has different bytes now";
    }
    return null;
  }

  /**
   * Detects live drift for staged REPLACE items that captured the live asset identity when they
   * were staged.
   *
   * <p>The check locks the live asset row inside the caller's transaction, so a concurrent normal
   * upload at the same path serializes behind the promotion instead of interleaving with the
   * mutation, and the promotion fails as a whole on drift.
   */
  private String expectedLiveIdentityDrift(
      long repositoryId, StagingItemRecord item, String label) {
    if (item.expectedSha256() == null && item.expectedSize() == null) {
      return null;
    }
    Optional<AssetRecord> live =
        assets.findAssetByPathForUpdate(repositoryId, item.logicalPath());
    if (live.isEmpty()) {
      // The expected content is already gone: a replacement would re-add staged content
      // without overwriting anything newer.
      return "The live asset at this path was removed after it was staged";
    }
    AssetBlobRecord liveBlob = live.get().assetBlobId() == null
        ? null
        : assets.findBlobById(live.get().assetBlobId()).orElse(null);
    if (liveBlob == null) {
      return "The live blob at this path is no longer available";
    }
    if (item.expectedSha256() != null
        && !item.expectedSha256().equalsIgnoreCase(
            liveBlob.sha256() == null ? "" : liveBlob.sha256())) {
      return "Newer live content exists at this path; re-stage the " + label;
    }
    if (item.expectedSize() != null && item.expectedSize() != liveBlob.size()) {
      return "Newer live content exists at this path; re-stage the " + label;
    }
    return null;
  }

  /**
   * Rechecks the staging author's publication rights at promotion time.
   *
   * <p>The author must still exist, be active and hold add-or-edit rights on the exact path,
   * including content selectors. Rights are evaluated with the same decision service the request
   * path uses, so a user who lost the right between staging and promotion fails the promotion.
   */
  private boolean authorMayPublish(RepositoryRecord repository, StagingItemRecord item) {
    Map<String, Object> attributes = item.attributes() == null ? Map.of() : item.attributes();
    String source = stringAttribute(attributes, "stagedBySource");
    String userId = stringAttribute(attributes, "stagedBy");
    if (userId == null || userId.isBlank()) {
      return false;
    }
    if (security.findUser(source == null ? "Local" : source, userId).isEmpty()) {
      return false;
    }
    PermissionSubject author = new PermissionSubject(
        source == null ? "Local" : source, userId, Set.of(), null);
    for (PermissionAction action : List.of(PermissionAction.ADD, PermissionAction.EDIT)) {
      if (security.decide(author, new RepositoryPermission(
          repository.name(), repository.format(), item.logicalPath(), action)).allowed()) {
        return true;
      }
    }
    return false;
  }

  private static String stringAttribute(Map<String, Object> attributes, String key) {
    Object value = attributes.get(key);
    return value == null ? null : String.valueOf(value);
  }

  // ---------------------------------------------------------------------------------------------
  // Promotion apply
  // ---------------------------------------------------------------------------------------------

  private String applyItem(
      RepositoryRuntime runtime,
      StagingItemRecord item,
      PermissionSubject actor) {
    String createdBy = actorUserId(actor);
    StagingContentAdapter adapter = adapterFor(item.format());
    AssetBlobRecord blob = assets.lockLiveBlobById(item.assetBlobId())
        .orElseThrow(() -> new ResponseStatusException(
            HttpStatus.CONFLICT, "Staged blob is no longer available for " + item.logicalPath()));
    requireBlobMatchesItem(blob, item);
    if (item.action().equals(StagingDao.ITEM_REPLACE)) {
      // Atomic recheck against the row-locked live asset immediately before the mutation.
      String drift = expectedLiveIdentityDrift(runtime.id(), item, "replacement");
      if (drift != null) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, drift);
      }
    }
    if (adapter != null) {
      Optional<String> promoted = adapter.promote(
          runtime, item, blob, blobSource(blob), createdBy, "staging");
      if (promoted.isPresent()) {
        return promoted.get();
      }
    }
    Optional<ComponentRecord> encoded = StagingComponents.decode(
        item.repositoryId(), item.format(), item.attributes(), Instant.now());
    ComponentRecord component = encoded.orElseGet(() -> rawComponent(runtime, item.logicalPath()));
    if (item.action().equals(StagingDao.ITEM_ADD)) {
      boolean inserted = rawHosted.linkInternalBlobWithComponentAtBrowsePathIfAbsent(
          runtime, item.logicalPath(), blob, item.contentType(), createdBy, "staging",
          component, item.logicalPath());
      if (inserted) {
        return "added";
      }
      Optional<AssetRecord> live = assets.findAssetByPath(runtime.id(), item.logicalPath());
      if (live.isPresent() && live.get().assetBlobId() != null) {
        Optional<AssetBlobRecord> liveBlob = assets.findBlobById(live.get().assetBlobId());
        if (liveBlob.isPresent()
            && java.util.Objects.equals(liveBlob.get().sha256(), item.sha256())) {
          return "unchanged";
        }
      }
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "Live asset appeared at " + runtime.name() + "/" + item.logicalPath());
    }
    if (WritePolicy.parse(runtime.writePolicy()) == WritePolicy.ALLOW_ONCE
        && assets.findAssetByPath(runtime.id(), item.logicalPath()).isPresent()) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT,
          "Write policy ALLOW_ONCE forbids replacing " + runtime.name() + "/" + item.logicalPath());
    }
    rawHosted.linkInternalBlobWithComponentAtBrowsePath(
        runtime, item.logicalPath(), blob, item.contentType(), createdBy, "staging",
        component, item.logicalPath());
    return "replaced";
  }

  /**
   * Records the failure of a promotion attempt without touching live content: the session stays
   * FROZEN with an error report, so a temporary failure can be retried.
   */
  private void recordPromotionFailure(
      long sessionId, RuntimeException error, PermissionSubject actor, String remoteAddr) {
    try {
      transaction.executeWithoutResult(status -> {
        StagingSessionRecord session = staging.lockSession(sessionId).orElse(null);
        if (session == null
            || session.state().equals(StagingDao.SESSION_PROMOTED)
            || session.state().equals(StagingDao.SESSION_CANCELLED)) {
          return;
        }
        String message = error.getMessage() == null
            ? error.getClass().getSimpleName() : error.getMessage();
        Map<String, Object> report = reportBody(sessionId, false, null, List.of(), message);
        staging.insertReport(new StagingReportRecord(
            null, sessionId, StagingDao.REPORT_PROMOTION, false, null, report, Instant.now()));
        audit(actor, remoteAddr, "staging-promote", session, "failed", Map.of("error", message));
      });
    } catch (RuntimeException ignored) {
      // The original promotion error remains the primary result.
    }
  }

  private void requireBlobMatchesItem(AssetBlobRecord blob, StagingItemRecord item) {
    String mismatch = blobMismatch(blob, item);
    if (mismatch != null) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, mismatch);
    }
  }

  private static String blobMismatch(AssetBlobRecord blob, StagingItemRecord item) {
    if (item.sha256() != null
        && !item.sha256().equalsIgnoreCase(blob.sha256() == null ? "" : blob.sha256())) {
      return "Staged checksum no longer matches its blob";
    }
    if (item.size() != null && item.size() != blob.size()) {
      return "Staged size no longer matches its blob";
    }
    return null;
  }

  // ---------------------------------------------------------------------------------------------
  // Manifest
  // ---------------------------------------------------------------------------------------------

  /**
   * The canonical manifest text: one line per file, sorted by repository ID and path, holding the
   * repository identity, the action, the staged content identity and the expected live content.
   * Freeze stores it verbatim; promotion re-derives the same text from the item rows to prove the
   * two still agree. Fields are separated by the ASCII unit separator and escaped, so PostgreSQL
   * (which rejects NUL in text) stores the same bytes MySQL does.
   */
  private static String manifestText(List<StagingItemRecord> items) {
    StringBuilder manifest = new StringBuilder();
    for (StagingItemRecord item : items.stream()
        .sorted(Comparator.comparingLong(StagingItemRecord::repositoryId)
            .thenComparing(StagingItemRecord::logicalPath))
        .toList()) {
      manifest.append("item").append('\u001F')
          .append(field(item.repositoryId())).append('\u001F')
          .append(field(item.format() == null ? "" : item.format().id())).append('\u001F')
          .append(field(item.logicalPath())).append('\u001F')
          .append(field(item.action())).append('\u001F')
          .append(field(item.assetBlobId())).append('\u001F')
          .append(field(item.sha256())).append('\u001F')
          .append(field(item.size())).append('\u001F')
          .append(field(item.contentType())).append('\u001F')
          .append("expected=").append(field(item.expectedSha256() == null
              ? "absent" : item.expectedSha256()))
          .append(item.expectedSize() == null ? "" : "@" + field(item.expectedSize()))
          .append('\n');
    }
    return manifest.toString();
  }

  private static String field(Object value) {
    String text = value == null ? "" : String.valueOf(value);
    return text.replace("\\", "\\\\")
        .replace("\u0000", "\\0")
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
        repositoryNames(memberships),
        staging.countItems(session.id()));
  }

  private Map<Long, String> repositoryNames(List<StagingRepositoryRecord> memberships) {
    if (memberships.isEmpty()) {
      return Map.of();
    }
    return repositories.findByIds(memberships.stream()
            .map(StagingRepositoryRecord::repositoryId)
            .distinct()
            .toList())
        .stream()
        .collect(java.util.stream.Collectors.toMap(
            RepositoryRecord::id, RepositoryRecord::name, (left, right) -> left));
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

  /** Applies the session-URL rules for a read: 404 unknown session, 409 every other refusal. */
  private void requireSessionReadable(
      StagingSessionRecord session, RepositoryRuntime runtime, PermissionSubject actor) {
    requireOwnerOrAdmin(session, actor);
    requireNotExpired(session);
    if (!ACTIVE_FOR_READ.contains(session.state())) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "Staging session is " + session.state()
              + "; use the normal repository URL");
    }
    if (!staging.hasRepository(session.id(), runtime.id())) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "Repository is not part of this staging session");
    }
    if (runtime.format() != RepositoryFormat.RAW && adapterFor(runtime.format()) == null) {
      throw new RepositoryExceptions.MethodNotAllowed(
          "Staging reads are not supported for " + runtime.format().id() + " repositories");
    }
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
    if (runtime.format() != RepositoryFormat.RAW && adapterFor(runtime.format()) == null) {
      throw new RepositoryExceptions.MethodNotAllowed(
          "Staging writes are not supported for " + runtime.format().id() + " repositories");
    }
    if (!runtime.isHosted()) {
      throw new RepositoryExceptions.MethodNotAllowed("Staging writes require a hosted repository");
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
              HttpStatus.BAD_REQUEST, "Repository not found: " + name));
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
    boolean supported = repository.format() == RepositoryFormat.RAW
        || (repository.format() == RepositoryFormat.MAVEN2
            && contentAdapters.containsKey(RepositoryFormat.MAVEN2)
            && "RELEASE".equalsIgnoreCase(repository.versionPolicy() == null
                ? "" : repository.versionPolicy().trim()));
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

  private ComponentRecord rawComponent(RepositoryRuntime runtime, String path) {
    int slash = path.lastIndexOf('/');
    String group = slash <= 0 ? "/" : "/" + path.substring(0, slash);
    return new ComponentRecord(
        null,
        runtime.id(),
        runtime.format(),
        group,
        path,
        null,
        runtime.format().id(),
        PersistenceHashes.componentCoordinateHash(group, path, null),
        Map.of("path", path),
        Instant.now());
  }

  private RepositoryResponse stagedResponse(
      RepositoryRuntime runtime,
      StagingItemRecord item,
      AssetBlobRecord blob,
      String path,
      boolean headOnly) {
    String etag = blob.sha1();
    if (headOnly) {
      return RepositoryResponse.noBody(200, blob.size(), item.contentType(), etag, item.updatedAt());
    }
    BlobReference reference = BlobReferenceCodec.reference(
        blob.blobRef(), blob.objectKey(), blob.sha256(), blob.size());
    RepositoryResponse response = RepositoryResponse.ok(
        () -> blobStorageRegistry.forBlobStoreId(blob.blobStoreId()).get(reference)
            .orElseThrow(() -> new RepositoryExceptions.NotFoundException(path)),
        blob.size(),
        item.contentType(),
        etag,
        item.updatedAt());
    if (runtime.format() == RepositoryFormat.RAW) {
      response = response.withHeader("Content-Disposition",
          runtime.rawContentDispositionOrDefault().toLowerCase(Locale.ROOT));
    }
    return response;
  }

  private StagingBlobSource blobSource(AssetBlobRecord blob) {
    BlobReference reference = BlobReferenceCodec.reference(
        blob.blobRef(), blob.objectKey(), blob.sha256(), blob.size());
    return () -> blobStorageRegistry.forBlobStoreId(blob.blobStoreId()).get(reference)
        .orElseThrow(() -> new RepositoryExceptions.NotFoundException(blob.objectKey()));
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

  private static String sha256Hex(String value) {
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
      boolean promotable,
      String manifestSha256,
      List<Map<String, Object>> items,
      String error) {
    Map<String, Object> report = new LinkedHashMap<>();
    report.put("sessionId", sessionId);
    report.put("promotable", promotable);
    report.put("manifestSha256", manifestSha256);
    report.put("items", items);
    if (error != null) {
      report.put("error", error);
    }
    return report;
  }

  private static String conflictSummary(List<ItemValidation> conflicts) {
    return conflicts.stream()
        .limit(5)
        .map(conflict -> conflict.item().repositoryId() + ":" + conflict.item().logicalPath()
                + " (" + conflict.message() + ")")
        .reduce((left, right) -> left + "; " + right)
        .orElse("no conflicts");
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

  // ---------------------------------------------------------------------------------------------
  // API records
  // ---------------------------------------------------------------------------------------------

  private record ItemValidation(StagingItemRecord item, String status, String message) {
  }
}
