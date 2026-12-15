package com.github.klboke.kkrepo.server.securityscan;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BrowseNodeDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.AssetSecurityState;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.CompletionOrder;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.FindingGroup;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.FindingGroupBy;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.FindingGroupCursor;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.FindingPackageScope;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.FindingQuery;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.RepositoryScanConfig;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanCandidate;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanFinding;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanPolicy;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanProfile;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanRun;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanRunSubject;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanRunSubjectAsset;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanSummary;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanTask;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanWaiver;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.Sbom;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.TaskDraft;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerManifestRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerTagRecord;
import com.github.klboke.kkrepo.security.scan.ScanEnums.EnforcementMode;
import com.github.klboke.kkrepo.security.scan.ScanEnums.PolicyAction;
import com.github.klboke.kkrepo.security.scan.ScanEnums.RequestReason;
import com.github.klboke.kkrepo.security.scan.ScanEnums.ScanStage;
import com.github.klboke.kkrepo.security.scan.ScanEnums.Severity;
import com.github.klboke.kkrepo.security.scan.ScanEnums.SubjectKind;
import com.github.klboke.kkrepo.security.scan.ScanEnums.TaskStatus;
import com.github.klboke.kkrepo.security.scan.ScanTaskPriorities;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.LongFunction;
import java.util.function.Function;
import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Permission-filtered management facade. It never returns task leases or scanner credentials. */
@Service
public class SecurityScanManagementService {
  private static final int MAX_QUERY_LENGTH = 200;
  private static final int MAX_POLICY_NAME_LENGTH = 128;
  private static final int REPOSITORY_SEARCH_BATCH_SIZE = 256;
  private static final int WAIVER_MATCH_PAGE_SIZE = 256;
  private static final int FINDING_ARTIFACT_PREVIEW_LIMIT = 3;

  private final SecurityScanDao scans;
  private final RepositoryDao repositories;
  private final AssetDao assets;
  private final BrowseNodeDao browseNodes;
  private final DockerRegistryDao docker;
  private final SecurityManagementService security;
  private final SecurityScanDocumentStore documents;
  private final SecurityScanDocumentPersistence documentPersistence;
  private final SecurityScanningProperties properties;
  private final SecurityScanRepositoryScope repositoryScope;
  private SecurityScanCandidateClassifier classifier;

  public SecurityScanManagementService(
      SecurityScanDao scans,
      RepositoryDao repositories,
      AssetDao assets,
      BrowseNodeDao browseNodes,
      DockerRegistryDao docker,
      SecurityManagementService security,
      SecurityScanDocumentStore documents,
      SecurityScanDocumentPersistence documentPersistence,
      SecurityScanningProperties properties,
      SecurityScanRepositoryScope repositoryScope) {
    this.scans = scans;
    this.repositories = repositories;
    this.assets = assets;
    this.browseNodes = browseNodes;
    this.docker = docker;
    this.security = security;
    this.documents = documents;
    this.documentPersistence = documentPersistence;
    this.properties = properties;
    this.repositoryScope = repositoryScope;
  }

  @Autowired(required = false)
  void setCandidateClassifier(SecurityScanCandidateClassifier classifier) {
    this.classifier = classifier;
  }

  public boolean deploymentEnabled() {
    return properties.isEnabled();
  }

  public Overview overview(AuthenticatedSubject actor) {
    List<RepositoryRecord> visible = visibleRepositories(actor);
    ScanSummary aggregate =
        scans.summary(visible.stream().map(RepositoryRecord::id).sorted().toList());
    Instant now = Instant.now();
    SecurityScanDao.ScannerSnapshot scannerObservation =
        scans.latestScannerSnapshot().orElse(null);
    SecurityScanDao.ScannerSnapshot matchingScanner = properties.isEnabled()
        ? scans.latestReadyScannerSnapshot(
                SecurityScannerStatus.maximumProvenanceTimestamp(now))
            .orElse(scannerObservation)
        : scannerObservation;
    SecurityScannerStatus scannerStatus = properties.isEnabled()
        ? SecurityScannerStatus.evaluate(scannerObservation, properties, now)
        : SecurityScannerStatus.disabled();
    return new Overview(
        properties.isEnabled(),
        scannerObservation,
        matchingScanner,
        scannerStatus,
        aggregate,
        visible.size());
  }

  public List<RepositoryView> repositoryViews(AuthenticatedSubject actor) {
    return repositoryViews(actor, visibleRepositories(actor));
  }

  private List<RepositoryView> repositoryViews(
      AuthenticatedSubject actor, List<RepositoryRecord> repositoryRows) {
    boolean canUpdate = hasScanPermission(actor, "update");
    List<ScanProfile> profiles = scans.listProfiles();
    Map<Long, String> profileNames = new LinkedHashMap<>();
    for (ScanProfile profile : profiles) {
      if (profile.id() != null) profileNames.put(profile.id(), profile.name());
    }
    Map<Long, ScanPolicy> policies = new LinkedHashMap<>();
    for (ScanPolicy policy : scans.listPolicies()) {
      if (policy.id() != null) policies.put(policy.id(), policy);
    }
    Map<Long, RepositoryScanConfig> configurations = new LinkedHashMap<>();
    for (RepositoryScanConfig config : scans.findRepositoryConfigs(
        repositoryRows.stream().map(RepositoryRecord::id).toList())) {
      configurations.put(config.repositoryId(), config);
    }
    return repositoryRows.stream()
        .map(repository -> {
          RepositoryScanConfig config = configurations.get(repository.id());
          if (config == null) config = defaultConfig(repository.id(), profiles);
          ScanPolicy policy = config.policyId() == null ? null : policies.get(config.policyId());
          return new RepositoryView(
              repository.id(),
              repository.name(),
              repository.format().name(),
              repository.type().name(),
              profileNames.get(config.profileId()),
              policy == null ? null : policy.name(),
              config,
              SecurityScanResultValidity.resolve(config, policy),
              policy == null || policy.enabled(),
              canUpdate && canAdministerRepository(actor, repository));
        })
        .toList();
  }

  public CursorPage<RepositoryView> repositoryPage(
      AuthenticatedSubject actor, String query, long afterId, int requestedLimit) {
    String normalizedQuery = normalizedQuery(query);
    int safeLimit = limit(requestedLimit);
    List<RepositoryRecord> candidates = visibleRepositories(actor).stream()
        .filter(repository -> repository.id() > Math.max(0, afterId))
        .sorted(Comparator.comparingLong(RepositoryRecord::id))
        .toList();
    List<RepositoryView> matches = new ArrayList<>(safeLimit + 1);
    int batchSize = normalizedQuery == null
        ? safeLimit + 1 : REPOSITORY_SEARCH_BATCH_SIZE;
    for (int offset = 0; offset < candidates.size() && matches.size() <= safeLimit;
        offset += batchSize) {
      List<RepositoryRecord> batch = candidates.subList(
          offset, Math.min(candidates.size(), offset + batchSize));
      for (RepositoryView view : repositoryViews(actor, batch)) {
        if (matchesRepositoryQuery(view, normalizedQuery)) {
          matches.add(view);
          if (matches.size() > safeLimit) break;
        }
      }
    }
    return cursorPage(matches, safeLimit, RepositoryView::id);
  }

  public List<TaskView> tasks(
      AuthenticatedSubject actor,
      Long repositoryId,
      TaskStatus status,
      long afterId,
      int limit) {
    return taskPage(actor, repositoryId, status, null, afterId, limit).items();
  }

  public CursorPage<TaskView> taskPage(
      AuthenticatedSubject actor,
      Long repositoryId,
      TaskStatus status,
      String query,
      long afterId,
      int requestedLimit) {
    return taskPage(actor, repositoryId, status, query, afterId, requestedLimit, null, null, null);
  }

  public CursorPage<TaskView> taskPage(
      AuthenticatedSubject actor,
      Long repositoryId,
      TaskStatus status,
      String query,
      long afterId,
      int requestedLimit, String sort, String direction, String cursor) {
    CompletionOrder completion = ScanCompletionPagination.parse(
        "finished_at", sort, direction, cursor, afterId);
    String normalizedQuery = normalizedQuery(query);
    int safeLimit = limit(requestedLimit);
    List<RepositoryRecord> repositoryRows = repositories.list();
    Map<Long, RepositoryRecord> repositoriesById = new LinkedHashMap<>();
    repositoryRows.forEach(repository -> repositoriesById.put(repository.id(), repository));
    List<RepositoryRecord> visible = repositoryRows.stream()
        .filter(repository -> canBrowse(actor, repository))
        .sorted(Comparator.comparing(RepositoryRecord::name)).toList();
    List<ScanTask> rows;
    if (repositoryId == null) {
      rows = scans.listTasksByRepositories(
          visible.stream().map(RepositoryRecord::id).toList(),
          status,
          normalizedQuery,
          afterId,
          safeLimit + 1, completion);
    } else {
      RepositoryRecord context = requireVisibleRepository(actor, repositoryId);
      rows = context.type() == RepositoryType.GROUP
          ? scans.listTasksByRepositories(
              List.of(repositoryId), status, normalizedQuery, afterId, safeLimit + 1, completion)
          : scans.listTasks(
              repositoryId, status, normalizedQuery, afterId, safeLimit + 1, completion);
    }
    Map<Long, String> repositoryNames = new LinkedHashMap<>();
    repositoryRows.forEach(repository -> repositoryNames.put(repository.id(), repository.name()));
    List<Long> assetIds = rows.stream().map(ScanTask::assetId)
        .filter(java.util.Objects::nonNull).distinct().toList();
    Map<Long, AssetRecord> assetsById = assetIds.isEmpty()
        ? Map.of() : assets.findAssetsByIds(assetIds);
    Map<Long, String> browsePaths = assetIds.isEmpty()
        ? Map.of() : browseNodes.findPathsByAssetIds(assetIds);
    Map<Long, String> dockerPaths = assetIds.isEmpty() ? Map.of() : dockerBrowsePaths(assetIds);
    // Request-local memoization only; group membership is read from shared persistence each request.
    Map<Long, List<Long>> groupSources = new LinkedHashMap<>();
    List<TaskView> views = new ArrayList<>(rows.size());
    boolean canUpdate = hasScanPermission(actor, "update");
    // Authorization hints are request-local; mutation endpoints recheck permissions.
    Map<Long, Boolean> administration = new LinkedHashMap<>();
    List<RepositoryRecord> indirectSources = canUpdate ? rows.stream()
        .map(ScanTask::repositoryId).distinct().map(repositoriesById::get)
        .filter(java.util.Objects::nonNull)
        .filter(source -> !administration.computeIfAbsent(source.id(),
            id -> canAdministerRepository(actor, source))).toList() : List.of();
    Map<Long, List<RepositoryScanConfig>> effectiveConfigs = indirectSources.isEmpty()
        ? Map.of() : repositoryScope.effectiveConfigsForSources(indirectSources);
    Map<String, Boolean> taskAdministration = new LinkedHashMap<>();
    for (ScanTask task : rows) {
      AssetRecord asset = task.assetId() == null ? null : assetsById.get(task.assetId());
      if (asset != null && asset.repositoryId() != task.repositoryId()) asset = null;
      String browseRepository = null;
      if (asset != null) {
        browseRepository = taskBrowseRepository(visible, repositoryId, asset, groupSources);
      }
      views.add(TaskView.from(
          task, repositoryNames.get(task.repositoryId()),
          asset == null ? null : asset.path(),
          asset == null ? null : findingBrowsePath(
              asset, browsePaths.get(asset.id()), dockerPaths.get(asset.id())),
          browseRepository,
          canUpdate && taskAdministration.computeIfAbsent(
              task.repositoryId() + ":" + task.profileId(), ignored ->
                  Boolean.TRUE.equals(administration.get(task.repositoryId()))
                      || effectiveConfigs.getOrDefault(task.repositoryId(), List.of()).stream()
                          .filter(config -> config.profileId() == task.profileId())
                          .map(config -> repositoriesById.get(config.repositoryId()))
                          .filter(java.util.Objects::nonNull)
                          .anyMatch(context -> administration.computeIfAbsent(context.id(),
                              id -> canAdministerRepository(actor, context)))),
          canUpdate && asset != null && Boolean.TRUE.equals(administration.get(task.repositoryId()))));
    }
    return completion == null ? cursorPage(views, safeLimit, TaskView::id)
        : ScanCompletionPagination.page(views, safeLimit, TaskView::id,
            TaskView::finishedAt, "finished_at", completion);
  }

  private String taskBrowseRepository(
      List<RepositoryRecord> visible,
      Long requestedRepositoryId,
      AssetRecord asset,
      Map<Long, List<Long>> groupSources) {
    // Preserve a selected group context, otherwise prefer a directly visible source repository.
    List<RepositoryRecord> candidates = new ArrayList<>(visible);
    candidates.sort(Comparator.comparingInt(repository ->
        repository.id().equals(requestedRepositoryId) ? 0
            : repository.id() == asset.repositoryId() ? 1 : 2));
    return candidates.stream()
        .filter(repository -> repository.id() == asset.repositoryId()
            || (repository.type() == RepositoryType.GROUP
                && groupSources.computeIfAbsent(
                    repository.id(), repositoryScope::sourceRepositoryIds)
                    .contains(asset.repositoryId())))
        .map(RepositoryRecord::name)
        .findFirst().orElse(null);
  }

  public List<RunView> runs(
      AuthenticatedSubject actor, Long repositoryId, long afterId, int limit) {
    return runPage(actor, repositoryId, null, afterId, limit).items();
  }

  public CursorPage<RunView> runPage(
      AuthenticatedSubject actor,
      Long repositoryId,
      String query,
      long afterId,
      int requestedLimit) {
    return runPage(actor, repositoryId, query, afterId, requestedLimit, null, null, null);
  }

  public CursorPage<RunView> runPage(
      AuthenticatedSubject actor,
      Long repositoryId,
      String query,
      long afterId,
      int requestedLimit, String sort, String direction, String cursor) {
    CompletionOrder completion = ScanCompletionPagination.parse(
        "completed_at", sort, direction, cursor, afterId);
    String normalizedQuery = normalizedQuery(query);
    int safeLimit = limit(requestedLimit);
    List<ScanRun> rows;
    if (repositoryId == null) {
      rows = scans.listRunsByRepositories(
          visibleRepositoryIds(actor).stream().toList(),
          normalizedQuery,
          afterId,
          safeLimit + 1, completion);
    } else {
      requireVisibleRepository(actor, repositoryId);
      rows = scans.listRuns(repositoryId, normalizedQuery, afterId, safeLimit + 1, completion);
    }
    List<RunView> views = rows.stream().map(RunView::from).toList();
    return completion == null ? cursorPage(views, safeLimit, RunView::id)
        : ScanCompletionPagination.page(views, safeLimit, RunView::id,
            RunView::completedAt, "completed_at", completion);
  }

  public List<FindingView> findings(
      AuthenticatedSubject actor,
      Long repositoryId,
      Long runId,
      Severity severity,
      long afterId,
      int limit) {
    return findingPage(
        actor, repositoryId, runId, severity, null, afterId, limit).items();
  }

  public CursorPage<FindingView> findingPage(
      AuthenticatedSubject actor,
      Long repositoryId,
      Long runId,
      Severity severity,
      String query,
      long afterId,
      int requestedLimit) {
    return findingPage(actor, repositoryId, runId, severity, query, afterId, requestedLimit, false);
  }

  public CursorPage<FindingView> findingPage(
      AuthenticatedSubject actor,
      Long repositoryId,
      Long runId,
      Severity severity,
      String query,
      long afterId,
      int requestedLimit,
      boolean currentOnly) {
    return findingPage(actor, repositoryId, runId, severity, query, afterId, requestedLimit,
        currentOnly, FindingFilter.NONE);
  }

  /**
   * Lists finding rows. Non-empty {@code filter}s narrow the rows to findings that keep a
   * matching, and optionally unwaived, visible artifact association; the per-row waiver and
   * artifact summaries still describe every visible association of the finding.
   */
  public CursorPage<FindingView> findingPage(
      AuthenticatedSubject actor,
      Long repositoryId,
      Long runId,
      Severity severity,
      String query,
      long afterId,
      int requestedLimit,
      boolean currentOnly,
      FindingFilter filter) {
    if (runId != null) requireVisibleRun(actor, runId);
    List<RepositoryRecord> repositoryRows = repositories.list();
    Map<Long, RepositoryRecord> repositoriesById = new LinkedHashMap<>();
    Map<Long, String> visibleRepositoryNames = new LinkedHashMap<>();
    for (RepositoryRecord repository : repositoryRows) {
      repositoriesById.put(repository.id(), repository);
      if (canBrowse(actor, repository)) {
        visibleRepositoryNames.put(repository.id(), repository.name());
      }
    }
    String normalizedQuery = normalizedQuery(query);
    int safeLimit = limit(requestedLimit);
    List<ScanFinding> candidates;
    if (filter != null && !filter.isEmpty()) {
      if (repositoryId != null && !visibleRepositoryNames.containsKey(repositoryId)) {
        throw notFound("Repository not found");
      }
      candidates = scans.listFindings(
          filter.query(visibleRepositoryNames.keySet().stream().toList(), repositoryId, runId,
              severity, normalizedQuery, currentOnly, Instant.now()),
          afterId,
          safeLimit + 1);
    } else if (repositoryId == null) {
      candidates = currentOnly ? scans.listFindingsByRepositories(
          visibleRepositoryNames.keySet().stream().toList(),
          runId, severity, normalizedQuery, afterId, safeLimit + 1, true)
          : scans.listFindingsByRepositories(
          visibleRepositoryNames.keySet().stream().toList(),
          runId,
          severity,
          normalizedQuery,
          afterId,
          safeLimit + 1);
    } else {
      if (!visibleRepositoryNames.containsKey(repositoryId)) {
        throw notFound("Repository not found");
      }
      candidates = currentOnly ? scans.listFindings(
          repositoryId, runId, severity, normalizedQuery, afterId, safeLimit + 1, true)
          : scans.listFindings(
          repositoryId, runId, severity, normalizedQuery, afterId, safeLimit + 1);
    }
    CursorPage<ScanFinding> rawPage =
        cursorPage(candidates, safeLimit, ScanFinding::id);
    if (rawPage.items().isEmpty()) {
      return new CursorPage<>(List.of(), rawPage.nextAfter());
    }
    Set<Long> visibleRepositoryIds = visibleRepositoryNames.keySet();
    Instant now = Instant.now();
    boolean canApproveWaiver = security.decide(
        actor.permissionSubject(), "nexus:security-scanning-waivers:create").allowed();
    Map<Long, Boolean> waiverRepositoryAdministration = new LinkedHashMap<>();
    // Shared group membership is read once per context within this request, never cached across requests.
    Map<Long, Set<Long>> waiverGroupSources = new LinkedHashMap<>();
    Map<Long, List<ScanFinding>> findingsByRun = new LinkedHashMap<>();
    Map<Long, FindingAccumulator> accumulators = new LinkedHashMap<>();
    for (ScanFinding finding : rawPage.items()) {
      findingsByRun.computeIfAbsent(finding.scanRunId(), ignored -> new ArrayList<>())
          .add(finding);
      accumulators.put(finding.id(), new FindingAccumulator());
    }
    findingsByRun.forEach((scanRunId, runFindings) -> {
      BiConsumer<ScanRunSubject, Long> acceptSubject = (subject, sourceId) -> {
        if (!visibleRepositoryIds.contains(subject.repositoryId())) return;
        String repositoryName = visibleRepositoryNames.get(subject.repositoryId());
        RepositoryRecord context = repositoriesById.get(subject.repositoryId());
        boolean administrable = canApproveWaiver && sourceId != null
            && waiverRepositoryAdministration.computeIfAbsent(subject.repositoryId(),
                id -> canAdministerRepository(actor, context))
            && (context.id().equals(sourceId) || (context.type() == RepositoryType.GROUP
                && waiverGroupSources.computeIfAbsent(context.id(),
                    id -> Set.copyOf(repositoryScope.sourceRepositoryIds(id))).contains(sourceId)));
        for (ScanFinding finding : runFindings) {
          accumulators.get(finding.id()).acceptSubject(repositoryName, administrable);
        }
      };
      if (canApproveWaiver) {
        forEachSubjectPage(
            (afterRepository, afterAsset) -> scans.listRunSubjectAssets(
                scanRunId, afterRepository, afterAsset, 1000, currentOnly),
            ScanRunSubjectAsset::subject,
            page -> page.forEach(row -> acceptSubject.accept(row.subject(), row.sourceRepositoryId())));
      } else {
        forEachRunSubject(scanRunId, currentOnly, subject -> acceptSubject.accept(subject, null));
      }
    });
    Map<Long, FindingArtifactSummary> artifactSummariesByRun = new LinkedHashMap<>();
    findingsByRun.keySet().forEach(scanRunId -> artifactSummariesByRun.put(
        scanRunId,
        findingArtifactSummary(scanRunId, visibleRepositoryNames, repositoriesById, currentOnly)));
    forEachWaiverPageForFindings(rawPage.items(), waiverPage -> {
      Map<Long, PageWaiverMatches> pageMatches = new LinkedHashMap<>();
      rawPage.items().forEach(
          finding -> pageMatches.put(finding.id(), new PageWaiverMatches()));
      findingsByRun.forEach((scanRunId, runFindings) -> {
        int[] visibleSubjectIndex = {0};
        forEachRunSubject(scanRunId, currentOnly, subject -> {
          if (!visibleRepositoryIds.contains(subject.repositoryId())) {
            return;
          }
          int subjectIndex = visibleSubjectIndex[0]++;
          for (ScanFinding finding : runFindings) {
            accumulators.get(finding.id()).acceptWaiverPage(
                subjectIndex,
                subject,
                finding,
                waiverPage,
                now,
                pageMatches.get(finding.id()));
          }
        });
      });
      pageMatches.forEach((findingId, matches) ->
          accumulators.get(findingId).acceptWaiverCounts(matches));
    });
    List<FindingView> views = rawPage.items().stream()
        .map(finding -> {
          FindingArtifactSummary summary = artifactSummariesByRun.getOrDefault(
              finding.scanRunId(), new FindingArtifactSummary(List.of(), 0));
          return accumulators.get(finding.id()).view(
              finding, summary.items(), summary.totalCount());
        })
        .toList();
    return new CursorPage<>(views, rawPage.nextAfter());
  }

  /**
   * Pages finding groups over the caller's visible repositories, worst severity first. Counts
   * cover all matching findings, not only one page of finding rows.
   */
  public CursorPage<FindingGroupView> findingGroupPage(
      AuthenticatedSubject actor,
      FindingGroupBy groupBy,
      Long repositoryId,
      Severity severity,
      String query,
      String cursor,
      int requestedLimit,
      boolean currentOnly,
      FindingFilter filter) {
    if (groupBy == null) throw badRequest("groupBy is required");
    // Groups aggregate every matching association before the first page can be returned, so
    // they are limited to current findings, whose number is bounded by the stored artifacts.
    if (!currentOnly) throw badRequest("Findings can only be grouped with currentOnly=true");
    List<Long> visibleRepositoryIds = repositories.list().stream()
        .filter(repository -> canBrowse(actor, repository))
        .map(RepositoryRecord::id)
        .toList();
    if (repositoryId != null && !visibleRepositoryIds.contains(repositoryId)) {
      throw notFound("Repository not found");
    }
    FindingGroupCursor after = FindingGroupPagination.decode(groupBy, cursor);
    int safeLimit = limit(requestedLimit);
    FindingFilter effective = filter == null ? FindingFilter.NONE : filter;
    List<FindingGroup> groups = scans.listFindingGroups(
        effective.query(visibleRepositoryIds, repositoryId, null, severity,
            normalizedQuery(query), true, Instant.now()),
        groupBy,
        after,
        safeLimit + 1);
    List<FindingGroupView> items = groups.stream()
        .limit(safeLimit)
        .map(FindingGroupView::from)
        .toList();
    String nextCursor = groups.size() > safeLimit
        ? FindingGroupPagination.encode(groupBy, groups.get(safeLimit - 1).cursor(groupBy))
        : null;
    return new CursorPage<>(items, null, nextCursor);
  }

  public FindingArtifactPage findingArtifacts(
      AuthenticatedSubject actor,
      long findingId,
      long afterRepositoryId,
      long afterAssetId,
      int requestedLimit) {
    return findingArtifacts(actor, findingId, afterRepositoryId, afterAssetId, requestedLimit, false);
  }

  public FindingArtifactPage findingArtifacts(
      AuthenticatedSubject actor,
      long findingId,
      long afterRepositoryId,
      long afterAssetId,
      int requestedLimit,
      boolean currentOnly) {
    ScanFinding finding = scans.findFinding(findingId)
        .orElseThrow(() -> notFound("Security scan finding not found"));
    List<RepositoryRecord> repositoryRows = repositories.list();
    Map<Long, RepositoryRecord> repositoriesById = new LinkedHashMap<>();
    Map<Long, String> visibleRepositoryNames = new LinkedHashMap<>();
    for (RepositoryRecord repository : repositoryRows) {
      repositoriesById.put(repository.id(), repository);
      if (canBrowse(actor, repository)) {
        visibleRepositoryNames.put(repository.id(), repository.name());
      }
    }
    boolean visible = scans.listRepositoryIdsForRun(finding.scanRunId()).stream()
        .anyMatch(visibleRepositoryNames::containsKey);
    if (!visible) {
      throw notFound("Security scan finding not found");
    }

    int safeLimit = limit(requestedLimit);
    List<ScanRunSubject> subjects = currentOnly ? scans.listCurrentRunSubjects(
        finding.scanRunId(), visibleRepositoryNames.keySet().stream().toList(),
        Math.max(0, afterRepositoryId), Math.max(0, afterAssetId), safeLimit + 1, true)
        : scans.listCurrentRunSubjects(
        finding.scanRunId(),
        visibleRepositoryNames.keySet().stream().toList(),
        Math.max(0, afterRepositoryId),
        Math.max(0, afterAssetId),
        safeLimit + 1);
    List<FindingArtifactView> matches = findingArtifactViews(
        subjects, visibleRepositoryNames, repositoriesById, safeLimit + 1);
    boolean hasMore = matches.size() > safeLimit;
    List<FindingArtifactView> items = hasMore
        ? List.copyOf(matches.subList(0, safeLimit))
        : List.copyOf(matches);
    FindingArtifactView last = hasMore ? items.getLast() : null;
    return new FindingArtifactPage(
        items,
        last == null ? null : last.repositoryId(),
        last == null ? null : last.assetId());
  }

  private FindingArtifactSummary findingArtifactSummary(
      long scanRunId,
      Map<Long, String> visibleRepositoryNames,
      Map<Long, RepositoryRecord> repositoriesById,
      boolean currentOnly) {
    List<Long> visibleRepositoryIds = visibleRepositoryNames.keySet().stream().toList();
    long totalCount = currentOnly
        ? scans.countCurrentRunSubjects(scanRunId, visibleRepositoryIds, true)
        : scans.countCurrentRunSubjects(scanRunId, visibleRepositoryIds);
    if (totalCount == 0) return new FindingArtifactSummary(List.of(), 0);
    List<ScanRunSubject> previewSubjects = currentOnly ? scans.listCurrentRunSubjects(
        scanRunId, visibleRepositoryIds, 0, 0, FINDING_ARTIFACT_PREVIEW_LIMIT, true)
        : scans.listCurrentRunSubjects(
        scanRunId, visibleRepositoryIds, 0, 0, FINDING_ARTIFACT_PREVIEW_LIMIT);
    return new FindingArtifactSummary(
        findingArtifactViews(
            previewSubjects,
            visibleRepositoryNames,
            repositoriesById,
            FINDING_ARTIFACT_PREVIEW_LIMIT),
        totalCount);
  }

  private List<FindingArtifactView> findingArtifactViews(
      List<ScanRunSubject> subjects,
      Map<Long, String> visibleRepositoryNames,
      Map<Long, RepositoryRecord> repositoriesById,
      int maxItems) {
    if (subjects == null || subjects.isEmpty() || maxItems <= 0) return List.of();
    List<Long> assetIds = subjects.stream().map(ScanRunSubject::assetId).toList();
    Map<Long, AssetRecord> assetsById = assets.findAssetsByIds(assetIds);
    Map<Long, String> browsePaths = browseNodes.findPathsByAssetIds(assetIds);
    if (browsePaths == null) browsePaths = Map.of();
    Map<Long, String> dockerBrowsePaths = dockerBrowsePaths(assetIds);
    List<FindingArtifactView> views = new ArrayList<>(Math.min(subjects.size(), maxItems));
    for (ScanRunSubject subject : subjects) {
      String repositoryName = visibleRepositoryNames.get(subject.repositoryId());
      AssetRecord asset = assetsById.get(subject.assetId());
      if (repositoryName == null || asset == null) continue;
      RepositoryRecord context = repositoriesById.get(subject.repositoryId());
      if (context == null || !isAssetInRepositoryContext(context, asset)) continue;
      RepositoryRecord source = repositoriesById.get(asset.repositoryId());
      String sourceRepository = source == null ? null : source.name();
      if (sourceRepository == null || sourceRepository.isBlank()) continue;
      views.add(new FindingArtifactView(
          subject.repositoryId(),
          repositoryName,
          asset.repositoryId(),
          sourceRepository,
          subject.assetId(),
          asset.path(),
          findingBrowsePath(
              asset,
              browsePaths.get(subject.assetId()),
              dockerBrowsePaths.get(subject.assetId()))));
      if (views.size() >= maxItems) break;
    }
    return List.copyOf(views);
  }

  private Map<Long, String> dockerBrowsePaths(List<Long> assetIds) {
    Map<Long, DockerManifestRecord> manifests = docker.findManifestsByAssetIds(assetIds);
    if (manifests == null || manifests.isEmpty()) return Map.of();
    List<Long> taggedManifestIds = manifests.values().stream()
        .filter(manifest -> !manifest.hasDigestReference())
        .map(DockerManifestRecord::id)
        .filter(java.util.Objects::nonNull)
        .toList();
    Map<Long, List<DockerTagRecord>> tagsByManifestId = taggedManifestIds.isEmpty()
        ? Map.of()
        : docker.listTagsForManifests(taggedManifestIds);
    if (tagsByManifestId == null) tagsByManifestId = Map.of();
    Map<Long, String> paths = new LinkedHashMap<>();
    for (Map.Entry<Long, DockerManifestRecord> entry : manifests.entrySet()) {
      DockerManifestRecord manifest = entry.getValue();
      String reference = manifest.hasDigestReference()
          ? manifest.digest()
          : tagsByManifestId.getOrDefault(manifest.id(), List.of()).stream()
              .map(DockerTagRecord::tag)
              .filter(tag -> tag != null && !tag.isBlank())
              .findFirst()
              .orElse(null);
      if (manifest.imageName() != null && !manifest.imageName().isBlank()
          && reference != null && !reference.isBlank()) {
        paths.put(entry.getKey(), manifest.imageName() + "/manifests/" + reference);
      }
    }
    return Map.copyOf(paths);
  }

  private static String findingBrowsePath(
      AssetRecord asset, String projectedPath, String dockerBrowsePath) {
    if (projectedPath != null && !projectedPath.isBlank()) {
      return projectedPath;
    }
    if (dockerBrowsePath != null && !dockerBrowsePath.isBlank()) {
      return dockerBrowsePath;
    }
    Object configured = asset.attributes() == null ? null : asset.attributes().get("browsePath");
    if (configured != null && !configured.toString().isBlank()) {
      return configured.toString();
    }
    String path = asset.path();
    if (asset.format() == com.github.klboke.kkrepo.core.RepositoryFormat.PYPI
        && path != null
        && path.startsWith("packages/")) {
      return path.substring("packages/".length());
    }
    return path;
  }

  public FindingWaiverContext findingWaiverContext(
      AuthenticatedSubject actor, long findingId) {
    return findingWaiverContext(actor, findingId, false);
  }

  public FindingWaiverContext findingWaiverContext(
      AuthenticatedSubject actor, long findingId, boolean currentOnly) {
    requireWaiverPermission(actor, "create");
    ScanFinding finding = scans.findFinding(findingId)
        .orElseThrow(() -> notFound("Security scan finding not found"));
    Instant now = Instant.now();
    List<ScanRunSubject> targetSubjects = new ArrayList<>();
    List<WaiverTargetView> candidateTargets = new ArrayList<>();
    Set<String> seen = new LinkedHashSet<>();
    forEachRunSubject(finding.scanRunId(), currentOnly, subject -> {
      RepositoryRecord repository = repositories.findById(subject.repositoryId()).orElse(null);
      AssetRecord asset = assets.findAssetById(subject.assetId()).orElse(null);
      if (repository == null
          || asset == null
          || !isAssetInRepositoryContext(repository, asset)
          || !canAdministerRepository(actor, repository)) {
        return;
      }
      String key = subject.repositoryId() + ":" + subject.assetId();
      if (seen.add(key)) {
        targetSubjects.add(subject);
        candidateTargets.add(new WaiverTargetView(
            subject.repositoryId(),
            repository.name(),
            subject.assetId(),
            asset.path()));
      }
    });
    BitSet waivedTargets = new BitSet(targetSubjects.size());
    forEachWaiverPageForFindings(List.of(finding), waiverPage -> {
      for (int index = 0; index < targetSubjects.size(); index++) {
        if (!waivedTargets.get(index)
            && isSubjectWaived(finding, targetSubjects.get(index), waiverPage, now)) {
          waivedTargets.set(index);
        }
      }
    });
    List<WaiverTargetView> targets = new ArrayList<>();
    for (int index = 0; index < candidateTargets.size(); index++) {
      if (!waivedTargets.get(index)) {
        targets.add(candidateTargets.get(index));
      }
    }
    targets.sort(Comparator.comparing(WaiverTargetView::repository)
        .thenComparing(WaiverTargetView::assetPath)
        .thenComparingLong(WaiverTargetView::assetId));
    if (targetSubjects.isEmpty()) {
      throw notFound("No administrable artifact is associated with this finding");
    }
    return new FindingWaiverContext(
        finding.id(),
        finding.advisoryId(),
        finding.packageUrl(),
        finding.packageName(),
        finding.installedVersion(),
        finding.severity().name(),
        targetSubjects.size(),
        waivedTargets.cardinality(),
        List.copyOf(targets));
  }

  public FindingWaiverDetail findingWaivers(
      AuthenticatedSubject actor, long findingId) {
    return findingWaivers(actor, findingId, false);
  }

  public FindingWaiverDetail findingWaivers(
      AuthenticatedSubject actor, long findingId, boolean currentOnly) {
    requireGlobalRead(actor);
    ScanFinding finding = scans.findFinding(findingId)
        .orElseThrow(() -> notFound("Security scan finding not found"));
    List<RepositoryRecord> repositoryRows = repositories.list();
    Set<Long> visibleRepositoryIds = repositoryRows.stream().filter(repository -> canBrowse(actor, repository))
        .map(RepositoryRecord::id).collect(java.util.stream.Collectors.toSet());
    WaiverViews waiverViews = new WaiverViews(actor, repositoryRows);
    boolean[] visibleSubject = {false};
    forEachRunSubject(finding.scanRunId(), currentOnly, subject -> {
      if (visibleRepositoryIds.contains(subject.repositoryId())) {
        visibleSubject[0] = true;
      }
    });
    if (!visibleSubject[0]) throw notFound("Security scan finding not found");
    Instant now = Instant.now();
    List<WaiverView> waivers = new ArrayList<>();
    forEachWaiverPageForFindings(List.of(finding), waiverPage -> {
      Set<Long> matchingPageIds = new LinkedHashSet<>();
      forEachRunSubject(finding.scanRunId(), currentOnly, subject -> {
        if (!visibleRepositoryIds.contains(subject.repositoryId())) {
          return;
        }
        waiverPage.stream()
            .filter(waiver -> SecurityScanWaiverMatcher.matchesFinding(waiver, finding))
            .filter(waiver -> SecurityScanWaiverMatcher.matchesSubject(waiver, subject))
            .map(ScanWaiver::id)
            .filter(java.util.Objects::nonNull)
            .forEach(matchingPageIds::add);
      });
      waiverPage.stream()
          .filter(waiver -> matchingPageIds.contains(waiver.id()))
          .map(waiver -> waiverViews.view(waiver, now))
          .forEach(waivers::add);
    });
    int active = (int) waivers.stream().filter(WaiverView::active).count();
    return new FindingWaiverDetail(
        finding.id(),
        finding.advisoryId(),
        finding.packageName(),
        finding.packageUrl(),
        active,
        waivers.size() - active,
        List.copyOf(waivers));
  }

  /** Request-local metadata and authorization reuse; delete endpoints still recheck authority. */
  private final class WaiverViews {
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
      canDeleteGlobal = canDelete && hasScanPermission(actor, "update");
    }

    private WaiverView view(ScanWaiver waiver, Instant now) {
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
                  id -> canAdministerRepository(actor, repository))));
    }
  }

  private static boolean isSubjectWaived(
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

  private void forEachRunSubject(
      long scanRunId, boolean currentOnly, Consumer<ScanRunSubject> consumer) {
    forEachRunSubjectPage(scanRunId, currentOnly, page -> page.forEach(consumer));
  }

  private void forEachRunSubjectPage(
      long scanRunId, boolean currentOnly, Consumer<List<ScanRunSubject>> consumer) {
    forEachSubjectPage((afterRepository, afterAsset) -> currentOnly
            ? scans.listRunSubjects(scanRunId, afterRepository, afterAsset, 1000, true)
            : scans.listRunSubjects(scanRunId, afterRepository, afterAsset, 1000),
        Function.identity(), consumer);
  }

  private <T> void forEachSubjectPage(
      BiFunction<Long, Long, List<T>> fetch, Function<T, ScanRunSubject> subject,
      Consumer<List<T>> consumer) {
    long afterRepositoryId = 0;
    long afterAssetId = 0;
    while (true) {
      List<T> page = fetch.apply(afterRepositoryId, afterAssetId);
      if (page.isEmpty()) return;
      consumer.accept(page);
      ScanRunSubject last = subject.apply(page.getLast());
      if (last.repositoryId() < afterRepositoryId
          || (last.repositoryId() == afterRepositoryId && last.assetId() <= afterAssetId)) return;
      afterRepositoryId = last.repositoryId();
      afterAssetId = last.assetId();
      if (page.size() < 1000) return;
    }
  }

  private static final class FindingAccumulator {
    private final Set<String> repositoryNames = new LinkedHashSet<>();
    private final BitSet waivedTargets = new BitSet();
    private final BitSet administrableTargets = new BitSet();
    private int activeWaiverCount;
    private int expiredWaiverCount;
    private int targetCount;

    private void acceptSubject(String repositoryName, boolean administrable) {
      if (administrable) administrableTargets.set(targetCount);
      targetCount++;
      if (repositoryName != null && !repositoryName.isBlank()) {
        repositoryNames.add(repositoryName);
      }
    }

    private void acceptWaiverPage(
        int subjectIndex,
        ScanRunSubject subject,
        ScanFinding finding,
        List<ScanWaiver> waivers,
        Instant evaluatedAt,
        PageWaiverMatches matches) {
      for (ScanWaiver waiver : waivers) {
        if (!SecurityScanWaiverMatcher.isApproved(waiver)
            || !SecurityScanWaiverMatcher.matchesFinding(waiver, finding)
            || !SecurityScanWaiverMatcher.matchesSubject(waiver, subject)) {
          continue;
        }
        if (SecurityScanWaiverMatcher.isActive(waiver, evaluatedAt)) {
          if (waiver.id() != null) matches.activeWaiverIds.add(waiver.id());
          waivedTargets.set(subjectIndex);
        } else if (waiver.id() != null) {
          matches.expiredWaiverIds.add(waiver.id());
        }
      }
    }

    private void acceptWaiverCounts(PageWaiverMatches matches) {
      activeWaiverCount += matches.activeWaiverIds.size();
      expiredWaiverCount += matches.expiredWaiverIds.size();
    }

    private FindingView view(
        ScanFinding finding,
        List<FindingArtifactView> affectedArtifacts,
        long affectedArtifactCount) {
      BitSet remaining = (BitSet) administrableTargets.clone();
      remaining.andNot(waivedTargets);
      return FindingView.from(
          finding,
          repositoryNames.stream().sorted().toList(),
          affectedArtifacts,
          affectedArtifactCount,
          activeWaiverCount,
          expiredWaiverCount,
          targetCount,
          waivedTargets.cardinality(),
          !remaining.isEmpty());
    }
  }

  private static final class PageWaiverMatches {
    private final Set<Long> activeWaiverIds = new LinkedHashSet<>();
    private final Set<Long> expiredWaiverIds = new LinkedHashSet<>();
  }

  private record FindingArtifactSummary(
      List<FindingArtifactView> items,
      long totalCount) {}

  public AssetDetail asset(AuthenticatedSubject actor, long assetId) {
    AssetDao.AssetWithBlob content = assets.findAssetWithBlobById(assetId)
        .orElseThrow(() -> notFound("Asset not found"));
    RepositoryRecord repository = requireVisibleRepository(actor, content.asset().repositoryId());
    ScanCandidate candidate = scans.findCandidate(assetId).orElse(null);
    List<AssetSecurityState> states = scans.listAssetStates(assetId);
    return new AssetDetail(
        content.asset().id(),
        repository.id(),
        repository.name(),
        content.asset().path(),
        content.asset().format().name(),
        content.asset().kind(),
        content.asset().contentType(),
        content.asset().size(),
        content.blob() == null ? null : content.blob().sha256(),
        candidate,
        states);
  }

  @Transactional
  public long rescan(AuthenticatedSubject actor, long assetId) {
    AssetDao.AssetWithBlob content = assets.findAssetWithBlobById(assetId)
        .orElseThrow(() -> notFound("Asset not found"));
    requireRepositoryAdmin(actor, content.asset().repositoryId());
    if (content.blob() == null || content.blob().sha256() == null) {
      throw conflict("Asset has no immutable blob identity");
    }
    RepositoryScanConfig config =
        repositoryScope.effectiveConfigsForSource(content.asset().repositoryId()).stream()
        .findFirst()
        .orElseThrow(() -> conflict("Security scanning is not enabled for this repository"));
    ScanProfile profile = scans.findProfile(config.profileId())
        .filter(ScanProfile::enabled)
        .orElseThrow(() -> conflict("Security scan profile is unavailable"));
    ScanCandidate candidate = scans.findCandidate(assetId).orElseGet(() -> {
      scans.markRepositoryAssetsForBackfill(
          content.asset().repositoryId(), Math.max(0, assetId - 1), 1);
      return scans.findCandidate(assetId)
          .orElseThrow(() -> conflict("Unable to materialize scan candidate"));
    });
    var identity = classifier == null
        ? new SecurityScanCandidateClassifier.SubjectIdentity(
            "sha256:" + content.blob().sha256(), Map.of(), true)
        : classifier.subjectIdentity(content.asset(), content.blob());
    if (!identity.complete()) {
      throw conflict("Conan package scan identity is waiting for conaninfo.txt");
    }
    String requestUuid = UUID.randomUUID().toString();
    return scans.createTask(new TaskDraft(
        content.asset().repositoryId(),
        assetId,
        subjectKind(content.asset()),
        identity.key(),
        candidate.contentGeneration(),
        profile.id(),
        profile.revision(),
        null, // manual work acquires a verified ready snapshot when execution begins
        ScanStage.CATALOG_AND_MATCH,
        RequestReason.MANUAL,
        ScanTaskPriorities.MANUAL,
        properties.getWorker().getMaxAttempts(),
        actor.userId(),
        requestUuid,
        "manual:" + assetId + ":" + candidate.contentGeneration() + ":" + requestUuid,
        Instant.now()));
  }

  @Transactional
  public void retry(AuthenticatedSubject actor, long taskId) {
    ScanTask task = scans.findTask(taskId).orElseThrow(() -> notFound("Task not found"));
    requireTaskAdmin(actor, task);
    if (!scans.requeueTask(taskId, Instant.now(), actor.userId())) {
      throw conflict("Only failed or cancelled tasks can be retried");
    }
  }

  @Transactional
  public String cancel(AuthenticatedSubject actor, long taskId) {
    ScanTask task =
        scans.findTaskForUpdate(taskId).orElseThrow(() -> notFound("Task not found"));
    requireTaskAdmin(actor, task);
    String executionId =
        task.status() == TaskStatus.RUNNING && task.leaseToken() != null
            ? SecurityScanExecutionId.from(task)
            : null;
    if (!scans.cancelTask(taskId, Instant.now())) {
      throw conflict("Task is already terminal");
    }
    documentPersistence.releaseOwner(taskId);
    return executionId;
  }

  public RepositoryScanConfig repositoryConfig(
      AuthenticatedSubject actor, long repositoryId) {
    requireVisibleRepository(actor, repositoryId);
    return scans.findRepositoryConfig(repositoryId).orElseGet(() -> defaultConfig(repositoryId));
  }

  @Transactional
  public RepositoryScanConfig updateRepositoryConfig(
      AuthenticatedSubject actor, long repositoryId, ConfigCommand command) {
    RepositoryRecord repository = requireRepositoryAdmin(actor, repositoryId);
    if (command == null) throw badRequest("Configuration is required");
    ScanProfile profile = scans.findProfile(command.profileId())
        .orElseThrow(() -> badRequest("Unknown scan profile"));
    if (!profile.enabled()) throw badRequest("Scan profile is disabled");
    if (command.policyId() != null && scans.findPolicy(command.policyId()).isEmpty()) {
      throw badRequest("Unknown scan policy");
    }
    RepositoryScanConfig previous =
        scans.findRepositoryConfig(repositoryId).orElse(defaultConfig(repositoryId));
    Instant now = Instant.now();
    RepositoryScanConfig updated = scans.upsertRepositoryConfig(new RepositoryScanConfig(
        repositoryId,
        command.enabled(),
        command.profileId(),
        command.scanHostedContent(),
        command.scanProxyContent(),
        value(command.enforcementMode(), EnforcementMode.AUDIT),
        value(command.pendingAction(), PolicyAction.ALLOW),
        value(command.failureAction(), PolicyAction.ALLOW),
        value(command.partialAction(), PolicyAction.ALLOW),
        positive(command.maxResultAgeSeconds()),
        command.policyId(),
        Math.max(1, previous.configRevision() + 1),
        previous.createdAt() == null ? now : previous.createdAt(),
        now));
    // Groups add policy contexts over member content. The durable policy reconciler reuses
    // current results and discovers missing profiles/candidates without resetting completed scans.
    if (repository.type() != RepositoryType.GROUP && requiresBackfill(previous, updated)) {
      for (long sourceRepositoryId : repositoryScope.sourceRepositoryIds(repositoryId)) {
        if (repositoryScope.appliesToSource(updated, sourceRepositoryId)) {
          scans.createBackfillJob(sourceRepositoryId, actor.userId(), now);
        }
      }
    }
    return updated;
  }

  private static boolean requiresBackfill(
      RepositoryScanConfig previous, RepositoryScanConfig updated) {
    return updated.enabled()
        && (!previous.enabled()
            || previous.profileId() != updated.profileId()
            || (!previous.scanHostedContent() && updated.scanHostedContent())
            || (!previous.scanProxyContent() && updated.scanProxyContent()));
  }

  public List<ScanPolicy> policies(AuthenticatedSubject actor) {
    requireGlobalRead(actor);
    return scans.listPolicies();
  }

  public CursorPage<PolicyView> policyPage(
      AuthenticatedSubject actor, String query, long afterId, int requestedLimit) {
    requireGlobalRead(actor);
    String normalizedQuery = normalizedQuery(query);
    int safeLimit = limit(requestedLimit);
    List<ScanPolicy> candidates =
        scans.listPolicies(normalizedQuery, afterId, safeLimit + 1);
    CursorPage<ScanPolicy> page = cursorPage(candidates, safeLimit, ScanPolicy::id);
    Set<Long> latestIds = Set.copyOf(scans.findLatestPolicyIds(
        page.items().stream().map(ScanPolicy::id).toList()));
    // This is a display hint only: mutations still fence the current revision in the database.
    return new CursorPage<>(page.items().stream()
        .map(policy -> new PolicyView(policy, latestIds.contains(policy.id()))).toList(), page.nextAfter());
  }

  public CursorPage<ScanPolicy> policyOptionPage(
      AuthenticatedSubject actor, Long assignedPolicyId, long afterId, int requestedLimit) {
    requireGlobalRead(actor);
    int safeLimit = limit(requestedLimit);
    return cursorPage(scans.listPolicyOptions(assignedPolicyId, afterId, safeLimit + 1),
        safeLimit, ScanPolicy::id);
  }

  @Transactional
  public ScanPolicy createPolicy(AuthenticatedSubject actor, PolicyCommand command) {
    requireGlobalWrite(actor);
    if (command == null || blank(command.name())) throw badRequest("Policy name is required");
    String name = command.name().trim();
    if (name.length() > MAX_POLICY_NAME_LENGTH) {
      throw badRequest("Policy name must be at most 128 characters");
    }
    return scans.createPolicyIfAbsent(policyDraft(actor, name, 1, command))
        .orElseThrow(() ->
            conflict("Policy already exists; edit it to create a new revision"));
  }

  @Transactional
  public ScanPolicy revisePolicy(
      AuthenticatedSubject actor, long policyId, PolicyCommand command) {
    requireGlobalWrite(actor);
    ScanPolicy current =
        scans.findPolicy(policyId).orElseThrow(() -> notFound("Policy not found"));
    if (command == null) throw badRequest("Policy configuration is required");
    if (!blank(command.name())
        && !current.name().equalsIgnoreCase(command.name().trim())) {
      throw badRequest("Policy name cannot be changed when creating a revision");
    }
    ScanPolicy replacement = scans.createNextPolicyRevision(
            current.id(), policyDraft(actor, current.name(), 1, command))
        .orElseThrow(() ->
            conflict("Policy has changed; refresh and revise the current version"));
    scans.replaceRepositoryPolicy(current.id(), replacement.id(), Instant.now());
    return replacement;
  }

  @Transactional
  public ScanPolicy deletePolicy(AuthenticatedSubject actor, long policyId) {
    requireGlobalWrite(actor);
    ScanPolicy policy = scans.findPolicy(policyId)
        .orElseThrow(() -> notFound("Policy not found"));
    var outcome = scans.deletePolicyIfUnused(policyId);
    return switch (outcome) {
      case NOT_FOUND -> throw notFound("Policy not found");
      case STALE_REVISION, IN_USE -> throw new ScanPolicyDeletionConflictException(outcome);
      case DELETED -> policy;
    };
  }

  private ScanPolicy policyDraft(
      AuthenticatedSubject actor,
      String name,
      long revision,
      PolicyCommand command) {
    Instant now = Instant.now();
    return new ScanPolicy(
        null,
        name,
        command.enabled(),
        value(command.blockSeverity(), Severity.CRITICAL),
        command.onlyFixable(),
        command.blockUnknownSeverity(),
        command.requireCompleteInventory(),
        positive(command.maxResultAgeSeconds()),
        command.requiredPlatforms(),
        Math.max(1, revision),
        actor.userId(),
        now,
        now);
  }

  public List<WaiverView> waivers(
      AuthenticatedSubject actor, Long repositoryId, long afterId, int limit) {
    return waiverPage(actor, repositoryId, null, afterId, limit).items();
  }

  public CursorPage<WaiverView> waiverPage(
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
      waiverViews = new WaiverViews(actor, List.of(requireVisibleRepository(actor, repositoryId)));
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
      requireGlobalRead(actor);
      List<RepositoryRecord> repositoryRows = repositories.list();
      waiverViews = new WaiverViews(actor, repositoryRows);
      Set<Long> visible = repositoryRows.stream().filter(repository -> canBrowse(actor, repository))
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

  private void forEachWaiverPageForFindings(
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

  @Transactional
  public ScanWaiver createWaiver(AuthenticatedSubject actor, WaiverCommand command) {
    requireWaiverPermission(actor, "create");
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
      requireGlobalWrite(actor);
    }
    ScanFinding selectedFinding = null;
    ScanRunSubject selectedSubject = null;
    RepositoryRecord scopedRepository = command.repositoryId() == null
        ? null
        : requireRepositoryAdmin(actor, command.repositoryId());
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
      if (!isAssetInRepositoryContext(scopedRepository, scopedAsset)) {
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
          || !isAssetInRepositoryContext(scopedRepository, scopedAsset)) {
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

  @Transactional
  public ScanWaiver deleteWaiver(AuthenticatedSubject actor, long waiverId) {
    requireWaiverPermission(actor, "delete");
    ScanWaiver waiver = scans.findWaiver(waiverId)
        .orElseThrow(() -> notFound("Waiver not found"));
    Long effectiveRepositoryId = effectiveWaiverRepositoryId(waiver);
    if (effectiveRepositoryId == null) {
      requireGlobalWrite(actor);
    } else {
      requireRepositoryAdmin(actor, effectiveRepositoryId);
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
  public PackageWaiverContext packageWaiverContext(
      AuthenticatedSubject actor,
      String packageName,
      String installedVersion,
      Long repositoryId,
      boolean allRepositories) {
    requireWaiverPermission(actor, "create");
    String name = requirePackageName(packageName);
    String version = installedVersion == null ? "" : installedVersion;
    List<RepositoryRecord> repositoryRows = repositories.list();
    List<FindingPackageScope> scopes = packageScopes(actor, repositoryRows, name, version, null);
    Set<Long> packageRepositoryIds = scopes.stream()
        .map(FindingPackageScope::repositoryId)
        .collect(java.util.stream.Collectors.toSet());
    List<PackageWaiverRepository> administered = repositoryRows.stream()
        .filter(repository -> packageRepositoryIds.contains(repository.id()))
        .filter(repository -> canAdministerRepository(actor, repository))
        .sorted(Comparator.comparing(RepositoryRecord::name))
        .map(repository -> new PackageWaiverRepository(repository.id(), repository.name()))
        .toList();
    boolean canWaiveGlobally = hasScanPermission(actor, "update");
    Long scopeRepositoryId;
    if (allRepositories) {
      requireGlobalWrite(actor);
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
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public PackageWaiverResult createPackageWaiver(
      AuthenticatedSubject actor, PackageWaiverCommand command) {
    requireWaiverPermission(actor, "create");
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
      requireGlobalWrite(actor);
    } else {
      // The package URLs of the scope are resolved and returned, so, like the preview, an
      // explicit scope needs browse access; repository administration does not grant it.
      requireVisibleRepository(actor, command.repositoryId());
      requireRepositoryAdmin(actor, command.repositoryId());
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
    if (!replaced.isEmpty()) requireWaiverPermission(actor, "delete");
    for (ScanWaiver waiver : replaced) {
      Long effectiveRepositoryId = effectiveWaiverRepositoryId(waiver);
      if (effectiveRepositoryId == null) {
        requireGlobalWrite(actor);
      } else {
        requireRepositoryAdmin(actor, effectiveRepositoryId);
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
        .filter(repository -> canBrowse(actor, repository))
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
            .filter(repository -> canBrowse(actor, repository))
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

  public SbomDownload sbom(AuthenticatedSubject actor, long sbomId) {
    Sbom sbom = scans.findSbom(sbomId).orElseThrow(() -> notFound("SBOM not found"));
    requireAnyVisibleRepository(actor, scans.listRepositoryIdsForSbom(sbomId));
    try {
      return new SbomDownload(sbom, documents.open(sbom.documentBlobId()));
    } catch (IOException e) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE, "SBOM document is unavailable", e);
    }
  }

  private void requireVisibleRun(AuthenticatedSubject actor, long runId) {
    if (scans.findRun(runId).isEmpty()) throw notFound("Scan run not found");
    requireAnyVisibleRepository(actor, scans.listRepositoryIdsForRun(runId));
  }

  private void requireAnyVisibleRepository(AuthenticatedSubject actor, List<Long> repositoryIds) {
    boolean visible = repositoryIds.stream().anyMatch(repositoryId -> {
      try {
        requireVisibleRepository(actor, repositoryId);
        return true;
      } catch (ResponseStatusException ignored) {
        return false;
      }
    });
    if (!visible) throw notFound("Security scan object not found");
  }

  private List<RepositoryRecord> visibleRepositories(AuthenticatedSubject actor) {
    return repositories.list().stream()
        .filter(repository -> canBrowse(actor, repository))
        .sorted(Comparator.comparing(RepositoryRecord::name))
        .toList();
  }

  private Set<Long> visibleRepositoryIds(AuthenticatedSubject actor) {
    return visibleRepositories(actor).stream()
        .map(RepositoryRecord::id)
        .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
  }

  private RepositoryRecord requireVisibleRepository(
      AuthenticatedSubject actor, long repositoryId) {
    RepositoryRecord repository = repositories.findById(repositoryId)
        .orElseThrow(() -> notFound("Repository not found"));
    if (!canBrowse(actor, repository)) throw notFound("Repository not found");
    return repository;
  }

  private RepositoryRecord requireRepositoryAdmin(
      AuthenticatedSubject actor, long repositoryId) {
    RepositoryRecord repository = repositories.findById(repositoryId)
        .orElseThrow(() -> notFound("Repository not found"));
    if (!canAdministerRepository(actor, repository)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Repository administration required");
    }
    return repository;
  }

  private void requireTaskAdmin(AuthenticatedSubject actor, ScanTask task) {
    RepositoryRecord source = repositories.findById(task.repositoryId())
        .orElseThrow(() -> notFound("Repository not found"));
    if (!canAdministerTask(actor, task, source)) {
      throw new ResponseStatusException(
          HttpStatus.FORBIDDEN, "Repository administration required");
    }
  }

  private boolean canAdministerTask(
      AuthenticatedSubject actor, ScanTask task, RepositoryRecord source) {
    if (canAdministerRepository(actor, source)) return true;
    return repositoryScope.effectiveConfigsForSource(task.repositoryId()).stream()
        .filter(config -> config.profileId() == task.profileId())
        .map(RepositoryScanConfig::repositoryId)
        .map(repositories::findById)
        .flatMap(Optional::stream)
        .anyMatch(context -> canAdministerRepository(actor, context));
  }

  private boolean isAssetInRepositoryContext(
      RepositoryRecord repository, AssetRecord asset) {
    return isAssetInRepositoryContext(repository, asset, repositoryScope::sourceRepositoryIds);
  }

  private boolean isAssetInRepositoryContext(
      RepositoryRecord repository, AssetRecord asset, LongFunction<List<Long>> groupSources) {
    if (repository.id() == null) return false;
    if (repository.id() == asset.repositoryId()) return true;
    return repository.type() == RepositoryType.GROUP
        && groupSources.apply(repository.id()).contains(asset.repositoryId());
  }

  private boolean canAdministerRepository(
      AuthenticatedSubject actor, RepositoryRecord repository) {
    return security.decide(
        actor.permissionSubject(),
        new RepositoryPermission(
            repository.name(), repository.format(), "*", PermissionAction.ADMIN)).allowed();
  }

  private boolean canBrowse(AuthenticatedSubject actor, RepositoryRecord repository) {
    return security.decide(
        actor.permissionSubject(),
        new RepositoryPermission(
            repository.name(), repository.format(), "*", PermissionAction.BROWSE)).allowed();
  }

  private boolean hasScanPermission(AuthenticatedSubject actor, String action) {
    return security.decide(actor.permissionSubject(), "nexus:security-scanning:" + action).allowed();
  }

  private void requireGlobalRead(AuthenticatedSubject actor) {
    if (!hasScanPermission(actor, "read")) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Security scan view permission required");
    }
  }

  private void requireGlobalWrite(AuthenticatedSubject actor) {
    if (!hasScanPermission(actor, "update")) {
      throw new ResponseStatusException(
          HttpStatus.FORBIDDEN, "Security administration permission required");
    }
  }

  private void requireWaiverPermission(AuthenticatedSubject actor, String action) {
    if (!security.decide(
        actor.permissionSubject(), "nexus:security-scanning-waivers:" + action).allowed()) {
      throw new ResponseStatusException(
          HttpStatus.FORBIDDEN, "Security scan waiver approval permission required");
    }
  }

  private RepositoryScanConfig defaultConfig(long repositoryId) {
    return defaultConfig(repositoryId, scans.listProfiles());
  }

  private RepositoryScanConfig defaultConfig(
      long repositoryId, List<ScanProfile> profiles) {
    ScanProfile profile = profiles.stream()
        .filter(ScanProfile::enabled)
        .findFirst()
        .orElseThrow(() -> conflict("No enabled security scan profile exists"));
    Instant now = Instant.now();
    return new RepositoryScanConfig(
        repositoryId,
        false,
        profile.id(),
        true,
        true,
        EnforcementMode.AUDIT,
        PolicyAction.ALLOW,
        PolicyAction.ALLOW,
        PolicyAction.ALLOW,
        null,
        null,
        0,
        now,
        now);
  }

  private static SubjectKind subjectKind(AssetRecord asset) {
    if (asset.format() == com.github.klboke.kkrepo.core.RepositoryFormat.CONAN) {
      return SubjectKind.CONAN_PACKAGE;
    }
    if (asset.format() == com.github.klboke.kkrepo.core.RepositoryFormat.CONDA) {
      return SubjectKind.CONDA_PACKAGE;
    }
    return asset.format() == com.github.klboke.kkrepo.core.RepositoryFormat.DOCKER
        && asset.kind() != null
        && asset.kind().toLowerCase(java.util.Locale.ROOT).contains("manifest")
        ? SubjectKind.OCI_MANIFEST : SubjectKind.ASSET_BLOB;
  }

  private static int limit(int requested) {
    return Math.max(1, Math.min(requested <= 0 ? 50 : requested, 200));
  }

  private static String normalizedQuery(String query) {
    if (blank(query)) return null;
    String normalized = query.trim();
    if (normalized.length() > MAX_QUERY_LENGTH) {
      throw badRequest("Search query must not exceed " + MAX_QUERY_LENGTH + " characters");
    }
    return normalized;
  }

  private static boolean matchesRepositoryQuery(
      RepositoryView repository, String query) {
    if (query == null) return true;
    RepositoryScanConfig config = repository.config();
    return containsQuery(
        query,
        repository.id(),
        repository.name(),
        repository.format(),
        repository.type(),
        repository.profileName(),
        repository.policyName(),
        config == null ? null : config.enforcementMode(),
        config != null && config.enabled() ? "enabled" : "disabled");
  }

  private static boolean containsQuery(String query, Object... values) {
    String needle = query.toLowerCase(java.util.Locale.ROOT);
    for (Object value : values) {
      if (value != null
          && String.valueOf(value).toLowerCase(java.util.Locale.ROOT).contains(needle)) {
        return true;
      }
    }
    return false;
  }

  private static <T> CursorPage<T> cursorPage(
      List<T> candidates, int requestedLimit, Function<T, Long> id) {
    int safeLimit = limit(requestedLimit);
    boolean hasMore = candidates.size() > safeLimit;
    List<T> items = candidates.stream().limit(safeLimit).toList();
    Long nextAfter =
        hasMore && !items.isEmpty() ? id.apply(items.getLast()) : null;
    return new CursorPage<>(items, nextAfter);
  }

  private static Long positive(Long value) {
    return value == null ? null : Math.max(1, value);
  }

  private static <T> T value(T value, T fallback) {
    return value == null ? fallback : value;
  }

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }

  private static String trim(String value) {
    return blank(value) ? null : value.trim();
  }

  private static void requireWaiverFieldLength(
      String value, String field, int maxLength) {
    if (value != null && value.length() > maxLength) {
      throw badRequest(field + " must be at most " + maxLength + " characters");
    }
  }

  private static ResponseStatusException badRequest(String message) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
  }

  private static ResponseStatusException conflict(String message) {
    return new ResponseStatusException(HttpStatus.CONFLICT, message);
  }

  private static ResponseStatusException notFound(String message) {
    return new ResponseStatusException(HttpStatus.NOT_FOUND, message);
  }

  public record PolicyView(@JsonUnwrapped ScanPolicy policy, boolean latestRevision) {}

  public record CursorPage<T>(List<T> items, Long nextAfter, String nextCursor) {
    public CursorPage(List<T> items, Long nextAfter) {
      this(items, nextAfter, null);
    }

    public CursorPage {
      items = items == null ? List.of() : List.copyOf(items);
    }
  }

  public record FindingArtifactPage(
      List<FindingArtifactView> items,
      Long nextRepositoryId,
      Long nextAssetId) {
    public FindingArtifactPage {
      items = items == null ? List.of() : List.copyOf(items);
    }
  }

  public record Overview(
      boolean deploymentEnabled,
      SecurityScanDao.ScannerSnapshot scanner,
      SecurityScanDao.ScannerSnapshot matchingScanner,
      SecurityScannerStatus scannerStatus,
      ScanSummary summary,
      int visibleRepositories) {}

  public record RepositoryView(
      long id,
      String name,
      String format,
      String type,
      String profileName,
      String policyName,
      RepositoryScanConfig config,
      SecurityScanResultValidity resultValidity,
      boolean policyEnabled,
      boolean canConfigure) {}

  public record TaskView(
      long id,
      long repositoryId,
      String repository,
      Long assetId,
      String assetPath,
      String browsePath,
      String browseRepository,
      String subjectKind,
      String stage,
      String reason,
      int priority,
      String status,
      int attempts,
      int maxAttempts,
      Instant nextAttemptAt,
      String claimedBy,
      Instant leaseUntil,
      String lastErrorCode,
      String lastErrorSummary,
      String requestedBy,
      Instant requestedAt,
      Instant startedAt,
      Instant finishedAt,
      boolean canManage,
      boolean canRescan) {
    static TaskView from(
        ScanTask task, String repository, String assetPath, String browsePath,
        String browseRepository, boolean canManage, boolean canRescan) {
      return new TaskView(
          task.id(), task.repositoryId(), repository, task.assetId(),
          assetPath, browsePath, browseRepository, task.subjectKind().name(),
          task.stage().name(), task.requestReason().name(), task.priority(), task.status().name(),
          task.attempts(), task.maxAttempts(), task.nextAttemptAt(), task.claimedBy(),
          task.leaseUntil(), task.lastErrorCode(), task.lastErrorSummary(), task.requestedBy(),
          task.requestedAt(), task.startedAt(), task.finishedAt(), canManage, canRescan);
    }
  }

  public record RunView(
      long id,
      Long taskId,
      long sbomId,
      long scannerSnapshotId,
      String status,
      String completeness,
      int findingCount,
      int fixableFindingCount,
      int criticalCount,
      int highCount,
      int mediumCount,
      int lowCount,
      int unknownCount,
      String maxSeverity,
      Instant completedAt) {
    static RunView from(ScanRun run) {
      return new RunView(
          run.id(), run.taskId(), run.sbomId(), run.scannerSnapshotId(), run.status().name(),
          run.scanCompleteness().name(), run.findingCount(), run.fixableFindingCount(),
          run.criticalCount(), run.highCount(), run.mediumCount(), run.lowCount(),
          run.unknownCount(), run.maxSeverity().name(), run.completedAt());
    }
  }

  public record FindingView(
      long id,
      long scanRunId,
      List<String> repositories,
      List<FindingArtifactView> affectedArtifacts,
      long affectedArtifactCount,
      String advisoryId,
      List<String> aliases,
      String dataSource,
      String packageUrl,
      String packageName,
      String installedVersion,
      List<String> fixedVersions,
      String severity,
      String severitySource,
      String cvssVector,
      Double cvssScore,
      String title,
      String primaryUrl,
      List<String> locations,
      String sourceStatus,
      int activeWaiverCount,
      int expiredWaiverCount,
      int waiverTargetCount,
      int waivedTargetCount,
      boolean canCreateWaiver) {
    public FindingView {
      repositories = repositories == null ? List.of() : List.copyOf(repositories);
      affectedArtifacts = affectedArtifacts == null ? List.of() : List.copyOf(affectedArtifacts);
    }

    static FindingView from(
        ScanFinding finding,
        List<String> repositories,
        List<FindingArtifactView> affectedArtifacts,
        long affectedArtifactCount,
        int activeWaiverCount,
        int expiredWaiverCount,
        int waiverTargetCount,
        int waivedTargetCount,
        boolean canCreateWaiver) {
      return new FindingView(
          finding.id(), finding.scanRunId(), repositories, affectedArtifacts, affectedArtifactCount,
          finding.advisoryId(), finding.aliases(),
          finding.dataSource(), finding.packageUrl(), finding.packageName(),
          finding.installedVersion(), finding.fixedVersions(), finding.severity().name(),
          finding.severitySource(), finding.cvssVector(), finding.cvssScore(), finding.title(),
          finding.primaryUrl(), finding.locations(), finding.sourceStatus(),
          activeWaiverCount, expiredWaiverCount, waiverTargetCount, waivedTargetCount, canCreateWaiver);
    }
  }

  /**
   * Optional findings-view filters. Null strings do not restrict results; an empty string
   * selects a missing key part, such as a package without an installed version.
   */
  public record FindingFilter(
      boolean hideWaived,
      String packageName,
      String installedVersion,
      String artifactFormat,
      String artifactNamespace,
      String artifactName,
      String artifactVersion) {
    public static final FindingFilter NONE =
        new FindingFilter(false, null, null, null, null, null, null);

    boolean isEmpty() {
      return !hideWaived && packageName == null && installedVersion == null
          && artifactFormat == null && artifactNamespace == null && artifactName == null
          && artifactVersion == null;
    }

    FindingQuery query(
        List<Long> visibleRepositoryIds,
        Long repositoryId,
        Long runId,
        Severity severity,
        String normalizedQuery,
        boolean currentOnly,
        Instant now) {
      return new FindingQuery(
          visibleRepositoryIds, repositoryId, runId, severity, normalizedQuery, currentOnly,
          hideWaived ? now : null, packageName, installedVersion, artifactFormat,
          artifactNamespace, artifactName, artifactVersion);
    }
  }

  /**
   * One findings group. Package groups set the package fields; artifact groups set the artifact
   * fields, plus {@code artifactVersion} when grouped by version. Counts cover all matches.
   */
  public record FindingGroupView(
      String packageName,
      String installedVersion,
      String artifactFormat,
      String artifactNamespace,
      String artifactName,
      String artifactVersion,
      String maxSeverity,
      long findingCount,
      long advisoryCount,
      long artifactCount,
      long criticalCount,
      long highCount,
      long mediumCount,
      long lowCount,
      long otherCount) {
    static FindingGroupView from(FindingGroup group) {
      return new FindingGroupView(
          group.packageName(), group.installedVersion(), group.artifactFormat(),
          group.artifactNamespace(), group.artifactName(), group.artifactVersion(),
          group.maxSeverity().name(), group.findingCount(), group.advisoryCount(),
          group.artifactCount(), group.criticalCount(), group.highCount(), group.mediumCount(),
          group.lowCount(), group.otherCount());
    }
  }

  public record FindingArtifactView(
      long repositoryId,
      String repository,
      long sourceRepositoryId,
      String sourceRepository,
      long assetId,
      String assetPath,
      String browsePath) {}

  public record FindingWaiverDetail(
      long findingId,
      String advisoryId,
      String packageName,
      String packageUrl,
      int activeWaiverCount,
      int expiredWaiverCount,
      List<WaiverView> waivers) {
    public FindingWaiverDetail {
      waivers = waivers == null ? List.of() : List.copyOf(waivers);
    }
  }

  public record WaiverView(
      Long id,
      boolean active,
      String scopeType,
      Long repositoryId,
      String repository,
      Long assetId,
      String assetPath,
      String advisorySelector,
      String packageSelector,
      String exception,
      String reason,
      Long policyId,
      Long policyRevision,
      String createdBy,
      String approvedBy,
      Instant expiresAt,
      Instant createdAt,
      boolean canDelete) {}

  public record FindingWaiverContext(
      long findingId,
      String advisoryId,
      String packageUrl,
      String packageName,
      String installedVersion,
      String severity,
      int targetCount,
      int waivedTargetCount,
      List<WaiverTargetView> targets) {
    public FindingWaiverContext {
      targets = targets == null ? List.of() : List.copyOf(targets);
    }
  }

  public record WaiverTargetView(
      long repositoryId,
      String repository,
      long assetId,
      String assetPath) {}

  public record AssetDetail(
      long id,
      long repositoryId,
      String repository,
      String path,
      String format,
      String kind,
      String contentType,
      Long size,
      String sha256,
      ScanCandidate candidate,
      List<AssetSecurityState> states) {}

  public record ConfigCommand(
      boolean enabled,
      long profileId,
      boolean scanHostedContent,
      boolean scanProxyContent,
      EnforcementMode enforcementMode,
      PolicyAction pendingAction,
      PolicyAction failureAction,
      PolicyAction partialAction,
      Long maxResultAgeSeconds,
      Long policyId) {}

  public record PolicyCommand(
      String name,
      boolean enabled,
      Severity blockSeverity,
      boolean onlyFixable,
      boolean blockUnknownSeverity,
      boolean requireCompleteInventory,
      Long maxResultAgeSeconds,
      List<String> requiredPlatforms) {
    public PolicyCommand {
      requiredPlatforms =
          requiredPlatforms == null ? List.of() : List.copyOf(requiredPlatforms);
    }
  }

  public record WaiverCommand(
      String scopeType,
      Long repositoryId,
      Long assetId,
      Long findingId,
      String advisorySelector,
      String packageSelector,
      Map<String, Object> selector,
      String reason,
      Long policyId,
      Long policyRevision,
      Instant expiresAt) {
    public WaiverCommand {
      selector = selector == null ? Map.of() : Map.copyOf(selector);
    }
  }

  /**
   * Creates a package waiver: one waiver per exact package URL of {@code packageName} at
   * {@code installedVersion}, scoped to {@code repositoryId}, or to every repository when null.
   * {@code replaceWaiverIds} are the existing waivers the caller confirmed for deletion, and
   * {@code packageUrls} the package URLs the caller confirmed for waiving; null skips that check.
   */
  public record PackageWaiverCommand(
      String packageName,
      String installedVersion,
      Long repositoryId,
      String reason,
      Instant expiresAt,
      List<Long> replaceWaiverIds,
      List<String> packageUrls) {}

  public record PackageWaiverRepository(long id, String name) {}

  /**
   * Package waiver preview for one scope ({@code repositoryId}, or every repository when null).
   * {@code missingPackageUrl} reports findings without a package URL, which a package waiver
   * cannot select and which therefore stay waivable one by one.
   */
  public record PackageWaiverContext(
      String packageName,
      String installedVersion,
      List<PackageWaiverRepository> repositories,
      boolean canWaiveGlobally,
      Long repositoryId,
      List<String> packageUrls,
      boolean missingPackageUrl,
      List<WaiverView> replacedWaivers) {
    public PackageWaiverContext {
      repositories = repositories == null ? List.of() : List.copyOf(repositories);
      packageUrls = packageUrls == null ? List.of() : List.copyOf(packageUrls);
      replacedWaivers = replacedWaivers == null ? List.of() : List.copyOf(replacedWaivers);
    }
  }

  public record PackageWaiverResult(List<ScanWaiver> created, List<ScanWaiver> replaced) {
    public PackageWaiverResult {
      created = created == null ? List.of() : List.copyOf(created);
      replaced = replaced == null ? List.of() : List.copyOf(replaced);
    }
  }

  public record SbomDownload(Sbom metadata, InputStream input) {}
}
