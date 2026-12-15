package com.github.klboke.kkrepo.server.securityscan;

import static com.github.klboke.kkrepo.server.securityscan.SecurityScanRequests.badRequest;
import static com.github.klboke.kkrepo.server.securityscan.SecurityScanRequests.blank;
import static com.github.klboke.kkrepo.server.securityscan.SecurityScanRequests.conflict;
import static com.github.klboke.kkrepo.server.securityscan.SecurityScanRequests.cursorPage;
import static com.github.klboke.kkrepo.server.securityscan.SecurityScanRequests.limit;
import static com.github.klboke.kkrepo.server.securityscan.SecurityScanRequests.normalizedQuery;
import static com.github.klboke.kkrepo.server.securityscan.SecurityScanRequests.notFound;
import static com.github.klboke.kkrepo.server.securityscan.SecurityScanRequests.trim;

import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.FindingPackageScope;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.FindingQuery;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanFinding;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanPolicy;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanRunSubject;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanWaiver;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.CursorPage;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.PackageWaiverCommand;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.PackageWaiverContext;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.PackageWaiverRepository;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.PackageWaiverResult;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.WaiverCommand;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.WaiverView;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Waiver queries and mutations invoked within the management service transaction boundaries. */
final class SecurityScanWaivers {
  private static final int WAIVER_MATCH_PAGE_SIZE = 256;

  private final SecurityScanDao scans;
  private final RepositoryDao repositories;
  private final AssetDao assets;
  private final SecurityManagementService security;
  private final SecurityScanAccess scanAccess;

  SecurityScanWaivers(SecurityScanDao scans, RepositoryDao repositories, AssetDao assets,
      SecurityManagementService security, SecurityScanAccess scanAccess) {
    this.scans = scans;
    this.repositories = repositories;
    this.assets = assets;
    this.security = security;
    this.scanAccess = scanAccess;
  }

  WaiverViews views(AuthenticatedSubject actor, List<RepositoryRecord> repositories) {
    return new WaiverViews(actor, repositories);
  }

  /** Request-local metadata and authorization reuse; delete endpoints still recheck authority. */
  final class WaiverViews {
    private final AuthenticatedSubject actor;
    private final Map<Long, RepositoryRecord> repositoryRows = new LinkedHashMap<>();
    private final Map<Long, Boolean> administration = new LinkedHashMap<>();
    private final Map<Long, String> findingLabels = new LinkedHashMap<>();
    private final boolean canDelete;
    private final boolean canDeleteGlobal;

    private WaiverViews(AuthenticatedSubject actor, List<RepositoryRecord> rows) {
      this.actor = actor;
      rows.forEach(repository -> repositoryRows.put(repository.id(), repository));
      canDelete = security.decide(actor.permissionSubject(), "nexus:security-scanning-waivers:delete").allowed();
      canDeleteGlobal = canDelete && scanAccess.hasScanPermission(actor, "update");
    }

    WaiverView view(ScanWaiver waiver, Instant now) {
      AssetRecord asset = waiver.assetId() == null ? null : assets.findAssetById(waiver.assetId()).orElse(null);
      Long repositoryId = waiver.repositoryId() != null ? waiver.repositoryId()
          : (asset == null ? null : asset.repositoryId());
      RepositoryRecord repository = repositoryId == null ? null : repositoryRows.get(repositoryId);
      String repositoryName = repository == null ? null : repository.name();
      String exception = !blank(waiver.advisorySelector())
          ? waiver.advisorySelector()
          : !blank(waiver.packageSelector())
              ? waiver.packageSelector()
              : waiver.findingId() == null
                  ? null
                  : findingLabels.computeIfAbsent(waiver.findingId(), id -> scans.findFinding(id)
                      .map(ScanFinding::advisoryId).orElse("Finding #" + id));
      return new WaiverView(
          waiver.id(),
          SecurityScanWaiverMatcher.isActive(waiver, now),
          waiver.scopeType(),
          waiver.repositoryId(),
          repositoryName,
          waiver.assetId(),
          asset == null ? null : asset.path(),
          waiver.advisorySelector(),
          waiver.packageSelector(),
          exception,
          waiver.reason(),
          waiver.policyId(),
          waiver.policyRevision(),
          waiver.createdBy(),
          waiver.approvedBy(),
          waiver.expiresAt(),
          waiver.createdAt(),
          canDelete && (repositoryId == null ? canDeleteGlobal
              : repository != null && administration.computeIfAbsent(repositoryId,
                  id -> scanAccess.canAdministerRepository(actor, repository))));
    }
  }

  static boolean isSubjectWaived(
      ScanFinding finding,
      ScanRunSubject subject,
      List<ScanWaiver> waivers,
      Instant evaluatedAt) {
    return waivers.stream()
        .filter(SecurityScanWaiverMatcher::isApproved)
        .filter(waiver -> SecurityScanWaiverMatcher.isActive(waiver, evaluatedAt))
        .filter(waiver -> SecurityScanWaiverMatcher.matchesSubject(waiver, subject))
        .anyMatch(waiver -> SecurityScanWaiverMatcher.matchesFinding(waiver, finding));
  }

  CursorPage<WaiverView> waiverPage(
      AuthenticatedSubject actor,
      Long repositoryId,
      String query,
      long afterId,
      int requestedLimit) {
    String normalizedQuery = normalizedQuery(query);
    int safeLimit = limit(requestedLimit);
    List<ScanWaiver> waivers;
    WaiverViews waiverViews;
    if (repositoryId != null) {
      waiverViews = new WaiverViews(actor, List.of(scanAccess.requireVisibleRepository(actor, repositoryId)));
      waivers = scans.listWaivers(
              repositoryId, normalizedQuery, afterId, safeLimit + 1)
          .stream()
          .filter(waiver -> {
            Long effectiveRepositoryId = effectiveWaiverRepositoryId(waiver);
            return effectiveRepositoryId == null || effectiveRepositoryId.equals(repositoryId);
          })
          .limit(safeLimit + 1L)
          .toList();
    } else {
      scanAccess.requireGlobalRead(actor);
      List<RepositoryRecord> repositoryRows = repositories.list();
      waiverViews = new WaiverViews(actor, repositoryRows);
      Set<Long> visible = repositoryRows.stream().filter(repository -> scanAccess.canBrowse(actor, repository))
          .map(RepositoryRecord::id).collect(java.util.stream.Collectors.toSet());
      waivers = collectVisibleWaivers(
          normalizedQuery, afterId, safeLimit + 1, visible);
    }
    Instant now = Instant.now();
    CursorPage<ScanWaiver> rawPage =
        cursorPage(waivers, safeLimit, waiver -> waiver.id());
    return new CursorPage<>(
        rawPage.items().stream().map(waiver -> waiverViews.view(waiver, now)).toList(),
        rawPage.nextAfter());
  }

  private List<ScanWaiver> collectVisibleWaivers(
      String query, long afterId, int desiredItems, Set<Long> visibleRepositoryIds) {
    List<ScanWaiver> visibleWaivers = new ArrayList<>(desiredItems);
    long cursor = Math.max(0, afterId);
    int batchSize = Math.min(1000, Math.max(100, desiredItems));
    while (visibleWaivers.size() < desiredItems) {
      List<ScanWaiver> batch = scans.listWaivers(null, query, cursor, batchSize);
      if (batch.isEmpty()) break;
      for (ScanWaiver waiver : batch) {
        Long effectiveRepositoryId = effectiveWaiverRepositoryId(waiver);
        if (effectiveRepositoryId == null
            || visibleRepositoryIds.contains(effectiveRepositoryId)) {
          visibleWaivers.add(waiver);
          if (visibleWaivers.size() == desiredItems) break;
        }
      }
      if (visibleWaivers.size() == desiredItems || batch.size() < batchSize) break;
      long nextCursor = batch.getLast().id();
      if (nextCursor <= cursor) break;
      cursor = nextCursor;
    }
    return List.copyOf(visibleWaivers);
  }

  void forEachWaiverPageForFindings(
      List<ScanFinding> findings, Consumer<List<ScanWaiver>> consumer) {
    if (findings == null || findings.isEmpty()) {
      return;
    }
    List<Long> findingIds = findings.stream()
        .map(ScanFinding::id)
        .filter(java.util.Objects::nonNull)
        .distinct()
        .toList();
    List<String> advisorySelectors = findings.stream()
        .flatMap(finding -> java.util.stream.Stream.concat(
            java.util.stream.Stream.of(finding.advisoryId()),
            finding.aliases().stream()))
        .filter(value -> value != null && !value.isBlank())
        .distinct()
        .toList();
    List<String> packageSelectors = findings.stream()
        .flatMap(finding -> java.util.stream.Stream.of(
            finding.packageUrl(), finding.packageName()))
        .filter(value -> value != null && !value.isBlank())
        .distinct()
        .toList();
    List<Long> runIds =
        findings.stream().map(ScanFinding::scanRunId).distinct().toList();
    long cursor = 0;
    while (true) {
      List<ScanWaiver> page = scans.listWaiversForFindings(
          findingIds,
          runIds,
          advisorySelectors,
          packageSelectors,
          cursor,
          WAIVER_MATCH_PAGE_SIZE);
      if (page.isEmpty()) {
        return;
      }
      consumer.accept(page);
      Long nextCursor = page.getLast().id();
      if (page.size() < WAIVER_MATCH_PAGE_SIZE
          || nextCursor == null
          || nextCursor <= cursor) {
        return;
      }
      cursor = nextCursor;
    }
  }

  private List<ScanWaiver> loadActiveWaivers(
      long repositoryId, long assetId, Instant evaluatedAt) {
    List<ScanWaiver> waivers = new ArrayList<>();
    long cursor = 0;
    while (true) {
      List<ScanWaiver> page =
          scans.listActiveWaivers(repositoryId, assetId, evaluatedAt, cursor, 1000);
      if (page.isEmpty()) break;
      waivers.addAll(page);
      long nextCursor = page.getLast().id();
      if (page.size() < 1000 || nextCursor <= cursor) break;
      cursor = nextCursor;
    }
    return List.copyOf(waivers);
  }

  private Long effectiveWaiverRepositoryId(ScanWaiver waiver) {
    if (waiver.repositoryId() != null) return waiver.repositoryId();
    if (waiver.assetId() == null) return null;
    return assets.findAssetById(waiver.assetId())
        .map(AssetRecord::repositoryId)
        .orElse(null);
  }

  ScanWaiver createWaiver(AuthenticatedSubject actor, WaiverCommand command) {
    scanAccess.requireWaiverPermission(actor, "create");
    if (command == null || blank(command.reason())) throw badRequest("Waiver reason is required");
    String reason = command.reason().trim();
    requireWaiverFieldLength(
        reason, "Waiver reason", SecurityScanDao.MAX_WAIVER_REASON_LENGTH);
    String requestedAdvisorySelector = trim(command.advisorySelector());
    String requestedPackageSelector = trim(command.packageSelector());
    requireWaiverFieldLength(
        requestedAdvisorySelector,
        "Advisory selector",
        SecurityScanDao.MAX_WAIVER_ADVISORY_SELECTOR_LENGTH);
    requireWaiverFieldLength(
        requestedPackageSelector,
        "Package selector",
        SecurityScanDao.MAX_WAIVER_PACKAGE_SELECTOR_LENGTH);
    if (command.findingId() == null
        && requestedAdvisorySelector == null
        && requestedPackageSelector == null) {
      throw badRequest("A finding, advisory, or package selector is required");
    }
    if (command.assetId() != null && command.repositoryId() == null) {
      throw badRequest("Asset waivers require a repository context");
    }
    if (command.findingId() == null
        && command.repositoryId() == null
        && command.assetId() == null) {
      scanAccess.requireGlobalWrite(actor);
    }
    ScanFinding selectedFinding = null;
    ScanRunSubject selectedSubject = null;
    RepositoryRecord scopedRepository = command.repositoryId() == null
        ? null
        : scanAccess.requireRepositoryAdmin(actor, command.repositoryId());
    AssetRecord scopedAsset = command.assetId() == null
        ? null
        : assets.findAssetById(command.assetId())
            .orElseThrow(() -> badRequest("Unknown waiver asset"));
    if (command.findingId() != null) {
      if (scopedRepository == null || scopedAsset == null) {
        throw badRequest("Finding waivers require a repository and artifact");
      }
      selectedFinding = scans.findFindingForUpdate(command.findingId())
          .orElseThrow(() -> badRequest("Unknown waiver finding"));
      if (!scans.runSubjectExists(
          selectedFinding.scanRunId(), command.repositoryId(), command.assetId())) {
        throw badRequest("Waiver finding is not associated with the selected artifact");
      }
      if (!scanAccess.isAssetInRepositoryContext(scopedRepository, scopedAsset)) {
        throw badRequest("Waiver asset does not belong to the repository context");
      }
      selectedSubject = new ScanRunSubject(
          selectedFinding.scanRunId(),
          command.repositoryId(),
          command.assetId(),
          0,
          0,
          null);
    } else if (scopedAsset != null) {
      if (scopedRepository == null
          || !scanAccess.isAssetInRepositoryContext(scopedRepository, scopedAsset)) {
        throw badRequest("Waiver asset does not belong to the repository context");
      }
    }
    requireValidWaiverPolicy(command);
    Instant now = Instant.now();
    if (command.expiresAt() != null && !command.expiresAt().isAfter(now)) {
      throw badRequest("Waiver expiration must be in the future");
    }
    if (selectedFinding != null
        && isSubjectWaived(
            selectedFinding,
            selectedSubject,
            loadActiveWaivers(command.repositoryId(), command.assetId(), now),
            now)) {
      throw conflict("Finding is already waived for this repository artifact");
    }
    String scopeType = command.findingId() != null
        ? "FINDING"
        : command.assetId() != null
            ? "ASSET"
            : command.repositoryId() != null ? "REPOSITORY" : "GLOBAL";
    String advisorySelector = selectedFinding == null
        ? requestedAdvisorySelector
        : trim(selectedFinding.advisoryId());
    String packageSelector = selectedFinding == null
        ? requestedPackageSelector
        : !blank(selectedFinding.packageUrl())
            ? trim(selectedFinding.packageUrl())
            : trim(selectedFinding.packageName());
    requireWaiverFieldLength(
        advisorySelector,
        "Advisory selector",
        SecurityScanDao.MAX_WAIVER_ADVISORY_SELECTOR_LENGTH);
    requireWaiverFieldLength(
        packageSelector,
        "Package selector",
        SecurityScanDao.MAX_WAIVER_PACKAGE_SELECTOR_LENGTH);
    ScanWaiver created = scans.createWaiver(new ScanWaiver(
        null,
        scopeType,
        command.repositoryId(),
        command.assetId(),
        command.findingId(),
        advisorySelector,
        packageSelector,
        command.selector(),
        reason,
        command.policyId(),
        command.policyRevision(),
        actor.userId(),
        actor.userId(),
        command.expiresAt(),
        now,
        now));
    scans.invalidatePolicyStatesForWaiver(created);
    return created;
  }

  private void requireValidWaiverPolicy(WaiverCommand command) {
    if (command.policyRevision() != null && command.policyId() == null) {
      throw badRequest("Waiver policy revision requires a policy ID");
    }
    if (command.policyId() == null) {
      return;
    }
    ScanPolicy policy = scans.findPolicy(command.policyId())
        .orElseThrow(() -> badRequest("Unknown waiver policy"));
    if (command.policyRevision() != null
        && command.policyRevision().longValue() != policy.revision()) {
      throw badRequest("Waiver policy revision does not belong to the selected policy");
    }
  }

  ScanWaiver deleteWaiver(AuthenticatedSubject actor, long waiverId) {
    scanAccess.requireWaiverPermission(actor, "delete");
    ScanWaiver waiver = scans.findWaiver(waiverId)
        .orElseThrow(() -> notFound("Waiver not found"));
    Long effectiveRepositoryId = effectiveWaiverRepositoryId(waiver);
    if (effectiveRepositoryId == null) {
      scanAccess.requireGlobalWrite(actor);
    } else {
      scanAccess.requireRepositoryAdmin(actor, effectiveRepositoryId);
    }
    if (!scans.deleteWaiver(waiverId)) throw notFound("Waiver not found");
    scans.invalidatePolicyStatesForWaiver(waiver);
    return waiver;
  }

  // One waiver is created per distinct package URL; a package version rarely has more than one.
  private static final int MAX_PACKAGE_WAIVER_URLS = 20;
  // Bounds the waivers one package waiver deletes and the confirmed set the caller sends.
  private static final int MAX_REPLACED_PACKAGE_WAIVERS = 999;
  private static final int PACKAGE_WAIVER_PAGE_SIZE = 1000;

  /**
   * Describes a package waiver for one scope before it is created: the repositories the actor
   * may scope it to, the exact package URLs it will select, and the existing waivers it would
   * replace. Without an explicit scope, the first administered repository is chosen.
   * Only waivers of repositories the actor may browse are listed.
   */
  PackageWaiverContext packageWaiverContext(
      AuthenticatedSubject actor,
      String packageName,
      String installedVersion,
      Long repositoryId,
      boolean allRepositories) {
    scanAccess.requireWaiverPermission(actor, "create");
    String name = requirePackageName(packageName);
    String version = installedVersion == null ? "" : installedVersion;
    List<RepositoryRecord> repositoryRows = repositories.list();
    List<FindingPackageScope> scopes = packageScopes(actor, repositoryRows, name, version, null);
    Set<Long> packageRepositoryIds = scopes.stream()
        .map(FindingPackageScope::repositoryId)
        .collect(java.util.stream.Collectors.toSet());
    List<PackageWaiverRepository> administered = repositoryRows.stream()
        .filter(repository -> packageRepositoryIds.contains(repository.id()))
        .filter(repository -> scanAccess.canAdministerRepository(actor, repository))
        .sorted(Comparator.comparing(RepositoryRecord::name))
        .map(repository -> new PackageWaiverRepository(repository.id(), repository.name()))
        .toList();
    boolean canWaiveGlobally = scanAccess.hasScanPermission(actor, "update");
    Long scopeRepositoryId;
    if (allRepositories) {
      scanAccess.requireGlobalWrite(actor);
      scopeRepositoryId = null;
    } else if (repositoryId != null) {
      if (administered.stream().noneMatch(repository -> repository.id() == repositoryId)) {
        throw notFound("Package has no findings in an administered repository with this ID");
      }
      scopeRepositoryId = repositoryId;
    } else if (!administered.isEmpty()) {
      scopeRepositoryId = administered.getFirst().id();
    } else if (canWaiveGlobally) {
      scopeRepositoryId = null;
    } else {
      throw new ResponseStatusException(
          HttpStatus.FORBIDDEN, "No repository you administer contains this package");
    }
    List<String> packageUrls = packageUrls(scopes, scopeRepositoryId);
    List<ScanWaiver> replaced = packageUrls.isEmpty()
        ? List.of()
        : replaceablePackageWaivers(
            actor, repositoryRows, name, version, packageUrls, scopeRepositoryId);
    WaiverViews views = new WaiverViews(actor, repositoryRows);
    Instant now = Instant.now();
    return new PackageWaiverContext(
        name,
        version,
        administered,
        canWaiveGlobally,
        scopeRepositoryId,
        packageUrls,
        scopes.stream().anyMatch(scope -> blank(scope.packageUrl())
            && (scopeRepositoryId == null || scope.repositoryId() == scopeRepositoryId)),
        replaced.stream().map(waiver -> views.view(waiver, now)).toList());
  }

  /**
   * Replaces every waiver tied to a package version within one scope by one waiver per exact
   * package URL. The confirmed {@code replaceWaiverIds}, and {@code packageUrls} when given,
   * must equal what is found inside the transaction, so a concurrent change on any replica
   * fails with 409 instead of deleting waivers or waiving package URLs the caller never saw.
   * Requests that pass those checks at the same time are told apart at the end: invalidating
   * policy states takes the shared waiver revision row until commit, so waiver writers on every
   * replica pass that point one at a time, and under READ COMMITTED the final check sees what
   * the previous one committed. The first one commits; the others fail with 409.
   */
  PackageWaiverResult createPackageWaiver(
      AuthenticatedSubject actor, PackageWaiverCommand command) {
    scanAccess.requireWaiverPermission(actor, "create");
    if (command == null || blank(command.reason())) throw badRequest("Waiver reason is required");
    String name = requirePackageName(command.packageName());
    String version = command.installedVersion() == null ? "" : command.installedVersion();
    String reason = command.reason().trim();
    requireWaiverFieldLength(reason, "Waiver reason", SecurityScanDao.MAX_WAIVER_REASON_LENGTH);
    Instant now = Instant.now();
    if (command.expiresAt() != null && !command.expiresAt().isAfter(now)) {
      throw badRequest("Waiver expiration must be in the future");
    }
    if (command.repositoryId() == null) {
      scanAccess.requireGlobalWrite(actor);
    } else {
      // The package URLs of the scope are resolved and returned, so, like the preview, an
      // explicit scope needs browse access; repository administration does not grant it.
      scanAccess.requireVisibleRepository(actor, command.repositoryId());
      scanAccess.requireRepositoryAdmin(actor, command.repositoryId());
    }
    List<RepositoryRecord> repositoryRows = repositories.list();
    List<String> packageUrls = packageUrls(
        packageScopes(actor, repositoryRows, name, version, command.repositoryId()),
        command.repositoryId());
    if (packageUrls.isEmpty()) {
      throw conflict("This package has no findings with a package URL in the selected scope");
    }
    if (command.packageUrls() != null
        && !new HashSet<>(command.packageUrls()).equals(new HashSet<>(packageUrls))) {
      throw conflict("Package URLs of this package changed. Review them and confirm again.");
    }
    if (packageUrls.size() > MAX_PACKAGE_WAIVER_URLS) {
      throw badRequest("This package version has too many package URLs to waive at once");
    }
    packageUrls.forEach(url -> requireWaiverFieldLength(
        url, "Package selector", SecurityScanDao.MAX_WAIVER_PACKAGE_SELECTOR_LENGTH));
    List<ScanWaiver> replaced = replaceablePackageWaivers(
        actor, repositoryRows, name, version, packageUrls, command.repositoryId());
    Set<Long> confirmed = new HashSet<>(
        command.replaceWaiverIds() == null ? List.of() : command.replaceWaiverIds());
    if (confirmed.contains(null)) throw badRequest("Waiver IDs to replace must not be null");
    if (!confirmed.equals(waiverIds(replaced))) {
      throw conflict("Waivers for this package changed. Review them and confirm again.");
    }
    if (!replaced.isEmpty()) scanAccess.requireWaiverPermission(actor, "delete");
    for (ScanWaiver waiver : replaced) {
      Long effectiveRepositoryId = effectiveWaiverRepositoryId(waiver);
      if (effectiveRepositoryId == null) {
        scanAccess.requireGlobalWrite(actor);
      } else {
        scanAccess.requireRepositoryAdmin(actor, effectiveRepositoryId);
      }
    }
    // Like single waiver operations, every waiver row is taken before the shared waiver
    // revision row, so a concurrent single delete cannot deadlock with this replacement.
    for (ScanWaiver waiver : replaced) {
      if (!scans.deleteWaiver(waiver.id())) {
        throw conflict("Waivers for this package changed. Review them and confirm again.");
      }
    }
    replaced.forEach(scans::invalidatePolicyStatesForWaiver);
    String scopeType = command.repositoryId() == null ? "GLOBAL" : "REPOSITORY";
    List<ScanWaiver> created = new ArrayList<>(packageUrls.size());
    for (String packageUrl : packageUrls) {
      ScanWaiver waiver = scans.createWaiver(new ScanWaiver(
          null,
          scopeType,
          command.repositoryId(),
          null,
          null,
          null,
          packageUrl,
          Map.of(),
          reason,
          null,
          null,
          actor.userId(),
          actor.userId(),
          command.expiresAt(),
          now,
          now));
      created.add(waiver);
    }
    created.forEach(scans::invalidatePolicyStatesForWaiver);
    // The waiver revision row is now held until commit. A request that passed the checks above
    // at the same time has either committed, so its waivers are visible here, or is waiting
    // for this row and will see these.
    List<ScanWaiver> present = replaceablePackageWaivers(
        actor, repositoryRows, name, version, packageUrls, command.repositoryId());
    if (!waiverIds(present).equals(waiverIds(created))) {
      throw conflict("Waivers for this package changed. Review them and confirm again.");
    }
    return new PackageWaiverResult(created, replaced);
  }

  private static Set<Long> waiverIds(List<ScanWaiver> waivers) {
    return waivers.stream().map(ScanWaiver::id).collect(java.util.stream.Collectors.toSet());
  }

  /**
   * Waivers that a package waiver replaces: those tied to the package URLs within the scope, in
   * repositories the actor may browse, plus repository-less ones. Like the waiver list, waivers
   * of repositories hidden from the actor are neither disclosed nor replaced; scan
   * administration does not grant repository browse access. Every page is read and the limit
   * counts only replaceable waivers, so waivers that stay untouched never block the caller.
   */
  private List<ScanWaiver> replaceablePackageWaivers(
      AuthenticatedSubject actor,
      List<RepositoryRecord> repositoryRows,
      String packageName,
      String installedVersion,
      List<String> packageUrls,
      Long repositoryId) {
    Set<Long> visible = repositoryRows.stream()
        .filter(repository -> scanAccess.canBrowse(actor, repository))
        .map(RepositoryRecord::id)
        .collect(java.util.stream.Collectors.toSet());
    List<ScanWaiver> replaceable = new ArrayList<>();
    long afterId = 0;
    while (true) {
      List<ScanWaiver> page = scans.listPackageWaivers(
          packageName, installedVersion, packageUrls, repositoryId, afterId,
          PACKAGE_WAIVER_PAGE_SIZE);
      for (ScanWaiver waiver : page) {
        Long effectiveRepositoryId = effectiveWaiverRepositoryId(waiver);
        if (effectiveRepositoryId != null && !visible.contains(effectiveRepositoryId)) continue;
        if (replaceable.size() == MAX_REPLACED_PACKAGE_WAIVERS) {
          throw badRequest("Too many existing waivers to replace at once; narrow the scope first");
        }
        replaceable.add(waiver);
      }
      if (page.size() < PACKAGE_WAIVER_PAGE_SIZE) return replaceable;
      afterId = page.getLast().id();
    }
  }

  private static String requirePackageName(String packageName) {
    if (blank(packageName)) throw badRequest("Package name is required");
    return packageName;
  }

  private static final int PACKAGE_SCOPE_PAGE_SIZE = 1000;

  /**
   * Every package scope over visible repositories, or over one repository context. The
   * repository choices and package URLs derive from this set, so it is read to the end.
   */
  private List<FindingPackageScope> packageScopes(
      AuthenticatedSubject actor,
      List<RepositoryRecord> repositoryRows,
      String packageName,
      String installedVersion,
      Long repositoryId) {
    List<Long> scope = repositoryId != null
        ? List.of(repositoryId)
        : repositoryRows.stream()
            .filter(repository -> scanAccess.canBrowse(actor, repository))
            .map(RepositoryRecord::id)
            .toList();
    FindingQuery query = new FindingQuery(
        scope, null, null, null, null, false, null, packageName, installedVersion,
        null, null, null, null);
    List<FindingPackageScope> scopes = new ArrayList<>();
    FindingPackageScope after = null;
    while (true) {
      List<FindingPackageScope> page =
          scans.listFindingPackageScopes(query, after, PACKAGE_SCOPE_PAGE_SIZE);
      scopes.addAll(page);
      if (page.size() < PACKAGE_SCOPE_PAGE_SIZE) return scopes;
      after = page.getLast();
    }
  }

  private static List<String> packageUrls(List<FindingPackageScope> scopes, Long repositoryId) {
    return scopes.stream()
        .filter(scope -> repositoryId == null || scope.repositoryId() == repositoryId)
        .map(FindingPackageScope::packageUrl)
        .filter(url -> !blank(url))
        .distinct()
        .sorted()
        .toList();
  }

  private static void requireWaiverFieldLength(
      String value, String field, int maxLength) {
    if (value != null && value.length() > maxLength) {
      throw badRequest(field + " must be at most " + maxLength + " characters");
    }
  }
}
