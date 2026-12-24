package com.github.klboke.kkrepo.server.cleanup;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao.CleanupAsset;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao.CleanupFamilyCursor;
import com.github.klboke.kkrepo.persistence.jdbc.api.CleanupPolicyDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.CleanupPolicyDao.CleanupProtection;
import com.github.klboke.kkrepo.persistence.jdbc.api.CleanupPolicyDao.CleanupProtectionLookup;
import com.github.klboke.kkrepo.persistence.jdbc.api.CleanupPolicyDao.CleanupScanCursor;
import com.github.klboke.kkrepo.persistence.jdbc.api.CleanupPolicyDao.CleanupUsage;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.HuggingFaceRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao.CleanupAlias;
import com.github.klboke.kkrepo.protocol.nuget.NugetPath;
import com.github.klboke.kkrepo.protocol.nuget.NugetPathParser;
import com.github.klboke.kkrepo.protocol.nuget.NugetPaths;
import com.github.klboke.kkrepo.server.browse.DeletionSubjectResolver;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class CleanupSubjectScanner implements DeletionSubjectResolver {
  private static final NugetPathParser NUGET_PATHS = new NugetPathParser();

  private final ComponentDao componentDao;
  private final AssetDao assetDao;
  private final DockerRegistryDao dockerRegistryDao;
  private final CleanupPolicyCapabilities capabilities;
  private final CleanupPolicyDao cleanupDao;
  private final CleanupRuntimeProperties runtimeProperties;
  private final CleanupUsageTrackingService usageTracking;
  private HuggingFaceRegistryDao huggingFaceRegistry;
  private MavenSnapshotCleanupService snapshotCleanup;

  @Autowired
  void setSnapshotCleanup(MavenSnapshotCleanupService snapshotCleanup) {
    this.snapshotCleanup = snapshotCleanup;
  }

  public String revalidateForDeletion(RepositoryRecord repository, Map<String, Object> criteria,
      Subject subject, Instant cutoff) {
    if ("DOCKER_TAG".equals(subject.kind()) || "DOCKER_MANIFEST".equals(subject.kind())) {
      var manifest = dockerRegistryDao.findManifestByDigest(
          repository.id(), subject.familyKey(), subject.version()).orElse(null);
      if (manifest == null) return "Docker manifest disappeared";
      var rules = CleanupCriteria.forFormat(criteria, repository.format(), capabilities);
      if ("DOCKER_TAG".equals(subject.kind())) {
        if (!rules.matchesTag(subject.simpleName()) || rules.protectsTag(subject.simpleName()))
          return "Docker tag is outside the cleanup scope";
        return dockerHoldReason(repository.id(), rules, manifest, true, new HashMap<>());
      }
      // Only resolveLocked supplies this list, under the repository mutation fence.
      var tags = subject.manifest() != null && subject.manifest().lockedTags() != null
          ? subject.manifest().lockedTags() : dockerRegistryDao.listCleanupAliases(List.of(manifest.id()));
      if (rules.tagMode() || tags.stream().anyMatch(tag -> rules.protectsTag(tag.tag())))
        return "Docker manifest has a protected tag";
      if (dockerRegistryDao.hasLiveManifestReference(repository.id(), manifest.digest())) {
        return "referenced by a live Docker manifest";
      }
      return dockerHoldReason(repository.id(), rules, manifest, !tags.isEmpty(), new HashMap<>());
    }
    return MavenSnapshotCleanupService.KIND.equals(subject.kind())
        ? snapshotCleanup.revalidate(repository, criteria, subject, cutoff) : null;
  }

  private String dockerHoldReason(long repositoryId, CleanupCriteria criteria,
      com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerManifestRecord manifest,
      boolean tagged,
      Map<String, java.util.Optional<DockerRegistryDao.CleanupRetentionBoundary>> boundaries) {
    if (criteria.retainCount() == null) return null;
    if (!tagged) {
      return criteria.publishedOlderThanDays() == null && criteria.lastDownloadedOlderThanDays() == null
          ? "untagged Docker manifests require an age rule" : null;
    }
    if (criteria.retainCount() == 0) return null;
    // This bounded, per-scan map is not a cache: each final delete queries the database again.
    var boundary = boundaries.computeIfAbsent(manifest.imageName(), image ->
        dockerRegistryDao.findCleanupRetentionBoundary(repositoryId, image, criteria.retainCount()));
    return boundary.isEmpty() || boundary.get().retains(manifest.id(), manifest.updatedAt())
        ? "newest Docker manifests retained" : null;
  }

  public CleanupProtection inheritedProtection(long repositoryId, Subject subject, Instant now) {
    if (cleanupDao != null && subject.manifest() != null) {
      long id = subject.manifest().id();
      return cleanupDao.findDockerTagProtections(repositoryId, List.of(id), now).get(id);
    }
    if (cleanupDao != null && "DOCKER_TAG".equals(subject.kind())) {
      String key = dockerManifestKey(subject);
      var lookup = new CleanupProtectionLookup(key, "DOCKER_MANIFEST", key, PersistenceHashes.sha256(key));
      return cleanupDao.findActiveProtections(repositoryId, List.of(lookup), now).get(key);
    }
    return MavenSnapshotCleanupService.KIND.equals(subject.kind())
        ? snapshotCleanup.protection(repositoryId, subject, now) : null;
  }


  @Autowired
  public CleanupSubjectScanner(
      ComponentDao componentDao,
      AssetDao assetDao,
      DockerRegistryDao dockerRegistryDao,
      CleanupPolicyCapabilities capabilities,
      CleanupPolicyDao cleanupDao,
      CleanupRuntimeProperties runtimeProperties,
      CleanupUsageTrackingService usageTracking) {
    this.componentDao = componentDao;
    this.assetDao = assetDao;
    this.dockerRegistryDao = dockerRegistryDao;
    this.capabilities = capabilities;
    this.cleanupDao = cleanupDao;
    this.runtimeProperties = runtimeProperties;
    this.usageTracking = usageTracking;
  }

  CleanupSubjectScanner(
      ComponentDao componentDao,
      AssetDao assetDao,
      CleanupPolicyCapabilities capabilities) {
    this(componentDao, assetDao, null, capabilities, null, null, null);
  }

  @Autowired
  void setHuggingFaceRegistry(HuggingFaceRegistryDao huggingFaceRegistry) {
    this.huggingFaceRegistry = huggingFaceRegistry;
  }

  public ScanResult scan(
      RepositoryRecord repository,
      Map<String, Object> rawCriteria,
      int scanLimit,
      Instant cutoff) {
    return scan(
        repository,
        rawCriteria,
        scanLimit,
        cutoff,
        initialCursor(0, repository.id(), repository.format(), 0, 0));
  }

  public ScanResult scan(
      RepositoryRecord repository,
      Map<String, Object> rawCriteria,
      int scanLimit,
      Instant cutoff,
      CleanupScanCursor requestedCursor) {
    if (!capabilities.supportsExecute(repository.format())) {
      throw new CleanupValidationException("Automatic cleanup is not supported for this format");
    }
    CleanupTargetRepositories.requireSupported(repository.type());
    CleanupCriteria criteria = CleanupCriteria.forFormat(rawCriteria, repository.format(), capabilities);
    if (CleanupCriteria.snapshotMode(rawCriteria)) {
      if (repository.type() != RepositoryType.HOSTED)
        throw new CleanupValidationException("snapshot build cleanup requires a Maven hosted repository");
      return snapshotCleanup.scan(repository, rawCriteria, Math.max(1, scanLimit), cutoff, requestedCursor);
    }
    int effectiveLimit = Math.max(1, scanLimit);
    String safetyStatus = usageSafetyStatus(repository.id(), criteria, cutoff);
    CleanupScanCursor cursor = normalizeCursor(repository, requestedCursor);
    // No decision is safe yet. Avoid loading a page (including usage, versions and aliases)
    // and let the first eligible run start at the same cursor.
    if (safetyStatus != null) {
      return new ScanResult(0, false, null, List.of(), safetyStatus, cursor, cursor, null);
    }
    if (repository.format() == RepositoryFormat.DOCKER) {
      if (criteria.tagMode()) return scanDockerTags(repository, criteria, effectiveLimit, cutoff, cursor);
      return scanDocker(repository, criteria, effectiveLimit, cutoff, cursor);
    }
    SubjectPage page = scanPage(repository, cursor, effectiveLimit);
    List<Subject> subjects = page.subjects().stream()
        .filter(subject -> criteria.matchesRelease(repository.format(), subject.version())).toList();
    String incompleteFamily = page.incompleteFamily();

    CleanupFamilyCursor splitFamily = page.splitFamily();
    List<VersionEntry> rankingSubjects = new ArrayList<>();
    if (criteria.retainCount() != null) {
      for (var subject : subjects)
        rankingSubjects.add(new VersionEntry(subject.identityId(), subject.familyKey(), subject.version()));
    }
    if (splitFamily != null && criteria.retainCount() != null && criteria.retainCount() > 0
        && !cursor.retainedComponentIds().isEmpty()) {
      rankingSubjects.addAll(loadRetained(repository, criteria, cursor.retainedComponentIds(), false));
    }
    var versionRanks = versionRanks(repository.format(), rankingSubjects, criteria.retainCount());
    Map<String, List<Long>> witnesses = retentionWitnesses(versionRanks, criteria.retainCount());
    var next = page.nextCursor();
    if (splitFamily != null) {
      String key = familyPart(splitFamily.namespace()) + familyPart(splitFamily.name())
          + familyPart(repository.format() == RepositoryFormat.GO ? "go-module" : splitFamily.kind());
      var kept = witnesses.getOrDefault(key, List.of());
      boolean sweep = "FAMILY_SWEEP".equals(cursor.phase());
      if (next.subjectId() > 0 || !sweep && criteria.retainCount() != null && criteria.retainCount() > 0) {
        String phase = sweep || next.subjectId() == 0 ? "FAMILY_SWEEP" : "FAMILY";
        next = new CleanupScanCursor(next.policyId(), next.repositoryId(), phase,
            splitFamily.namespace(), splitFamily.name(), splitFamily.kind(), next.subjectId(),
            next.revision(), next.wrappedCount(), kept);
      }
    }
    List<MatchedSubject> matchedSubjects = new ArrayList<>();
    Instant usageCutoff = usageCutoff(cutoff);
    for (Subject subject : subjects) {
      if (incompleteFamily != null && incompleteFamily.equals(subject.familyKey())) {
        continue;
      }
      Integer rank = versionRanks.getOrDefault(subject.familyKey(), Map.of())
          .get(subject.identityId());
      if (criteria.retainCount() != null && (rank == null || rank <= criteria.retainCount())) continue;
      if (!criteria.matchesPattern(subject.simpleName())
          && !criteria.matchesPattern(subject.displayName())) {
        continue;
      }
      if (!criteria.matchesPublishedAt(subject.publishedAt(), cutoff)
          || !criteria.matchesDownloadAge(subject, usageCutoff)) {
        continue;
      }
      matchedSubjects.add(new MatchedSubject(subject, criteria.matchReason(subject, splitFamily == null ? rank : null)));
    }
    List<Candidate> candidates = attachProtections(repository.id(), matchedSubjects, cutoff).stream()
        .map(candidate -> new Candidate(candidate.subject(), candidate.reason(), candidate.protectionId(),
            witnesses.getOrDefault(candidate.subject().familyKey(), List.of()))).toList();
    return new ScanResult(
        page.subjects().size(),
        page.truncated(),
        incompleteFamily,
        List.copyOf(candidates),
        null,
        cursor,
        next,
        page.cursorWarning());
  }

  private SubjectPage scanPage(
      RepositoryRecord repository, CleanupScanCursor cursor, int scanLimit) {
    if ("ASSET".equals(cursor.phase())) {
      List<CleanupAsset> fetched = assetDao.listUnboundCleanupAssets(
          repository.id(), cursor.subjectId(), scanLimit + 1);
      List<CleanupAsset> selectedRows = fetched.stream().limit(scanLimit).toList();
      List<Subject> subjects = assetSubjects(repository, selectedRows);
      if (fetched.size() > scanLimit) {
        return new SubjectPage(
            subjects,
            true,
            null,
            assetCursor(cursor, selectedRows.getLast().asset().id()),
            null);
      }
      return new SubjectPage(
          subjects, false, null, wrapCursor(cursor, "COMPONENT"), null);
    }

    CleanupFamilyCursor afterFamily = cursor.componentName() == null
        ? null
        : new CleanupFamilyCursor(
            cursor.componentNamespace(), cursor.componentName(), cursor.componentKind());
    if ("FAMILY".equals(cursor.phase()) || "FAMILY_SWEEP".equals(cursor.phase())) {
      return familyPage(repository, cursor, afterFamily, cursor.subjectId(), scanLimit);
    }
    List<ComponentRecord> fetched = componentDao.listCleanupPage(
        repository.id(), afterFamily, scanLimit + 1);
    List<ComponentRecord> components = fetched.stream().limit(scanLimit).toList();
    List<Subject> subjects = new ArrayList<>(componentSubjects(repository, components));
    if (fetched.size() > scanLimit) {
      ComponentRecord lookahead = fetched.get(scanLimit);
      String incompleteFamily = null;
      CleanupFamilyCursor splitFamily = null;
      long resumeId = 0;
      ComponentRecord resumeAfter = components.getLast();
      if (sameFamily(resumeAfter, lookahead)) {
        incompleteFamily = familyKey(resumeAfter);
        int firstIncomplete = components.size() - 1;
        while (firstIncomplete > 0
            && sameFamily(components.get(firstIncomplete - 1), resumeAfter)) {
          firstIncomplete--;
        }
        if (firstIncomplete == 0) {
          splitFamily = physicalFamily(resumeAfter);
          if (repository.format() == RepositoryFormat.GO) {
            // A migrated module can have several physical kinds. Read it in global id order.
            return familyPage(repository, cursor, splitFamily, 0, scanLimit);
          }
          resumeId = resumeAfter.id();
          incompleteFamily = null;
        } else {
          resumeAfter = components.get(firstIncomplete - 1);
        }
      }
      return new SubjectPage(
          List.copyOf(subjects),
          true,
          incompleteFamily,
          componentCursor(cursor, physicalFamily(resumeAfter), resumeId),
          null, splitFamily);
    }

    int remaining = scanLimit - subjects.size();
    List<CleanupAsset> unbound = assetDao.listUnboundCleanupAssets(
        repository.id(), 0, Math.max(1, remaining + 1));
    if (remaining == 0) {
      if (unbound.isEmpty()) {
        return new SubjectPage(
            List.copyOf(subjects), false, null, wrapCursor(cursor, "COMPONENT"), null);
      }
      return new SubjectPage(
          List.copyOf(subjects), true, null, assetCursor(cursor, 0), null);
    }
    List<CleanupAsset> selectedRows = unbound.stream().limit(remaining).toList();
    subjects.addAll(assetSubjects(repository, selectedRows));
    if (unbound.size() > remaining) {
      return new SubjectPage(
          List.copyOf(subjects),
          true,
          null,
          assetCursor(cursor, selectedRows.getLast().asset().id()),
          null);
    }
    return new SubjectPage(
        List.copyOf(subjects), false, null, wrapCursor(cursor, "COMPONENT"), null);
  }

  private SubjectPage familyPage(RepositoryRecord repository, CleanupScanCursor cursor,
      CleanupFamilyCursor family, long after, int limit) {
    boolean go = repository.format() == RepositoryFormat.GO;
    var rows = componentDao.listCleanupFamilyPage(repository.id(), family, go, after, limit + 1);
    var selected = rows.stream().limit(limit).toList();
    if (go) {
      // The ordinary index orders by physical kind before id. Resume after the last kind seen.
      String kind = selected.stream().map(row -> value(row.kind())).max(String::compareTo).orElse("");
      if (kind.compareTo(value(family.kind())) > 0)
        family = new CleanupFamilyCursor(family.namespace(), family.name(), kind);
    }
    long resume = rows.size() > limit ? selected.getLast().id() : 0;
    return new SubjectPage(componentSubjects(repository, selected), true, null,
        componentCursor(cursor, family, resume), null, family);
  }

  private Subject componentSubject(
      RepositoryFormat format, ComponentRecord component, List<AssetRecord> assets) {
    return componentSubject(format, component, assets, false);
  }

  private Subject componentSubject(
      RepositoryFormat format,
      ComponentRecord component,
      List<AssetRecord> assets,
      boolean lockRelatedAssets) {
    List<AssetRecord> subjectAssets = expandRelatedAssets(format, assets, lockRelatedAssets);
    Map<Long, CleanupUsage> usage = assetUsage(
        subjectAssets.stream().map(AssetRecord::id).toList());
    return componentSubject(format, component, subjectAssets, usage);
  }

  private Subject componentSubject(
      RepositoryFormat format,
      ComponentRecord component,
      List<AssetRecord> subjectAssets,
      Map<Long, CleanupUsage> usage) {
    Instant lastDownloadedAt = null;
    Instant publishedAt = null;
    Instant downloadAgeAt = null;
    boolean missingAge = false;
    long bytes = 0;
    // Apply the fallback per asset before taking the maximum. An old download of one file
    // must not hide a newly added sibling with no recorded download.
    for (AssetRecord asset : subjectAssets) {
      Instant downloaded = effectiveLastDownloaded(asset, usage.get(asset.id()));
      Instant ageAt = downloaded != null ? downloaded : asset.lastUpdatedAt();
      if (ageAt == null) missingAge = true;
      lastDownloadedAt = latest(lastDownloadedAt, downloaded);
      downloadAgeAt = latest(downloadAgeAt, ageAt);
      publishedAt = latest(publishedAt, asset.lastUpdatedAt());
      if (asset.size() != null) bytes += asset.size();
    }
    if (publishedAt == null) publishedAt = component.lastUpdatedAt();
    String displayName = displayName(component);
    String key = "component:" + component.id();
    return new Subject(
        component.id(),
        "COMPONENT",
        key,
        PersistenceHashes.sha256(key),
        familyKey(component),
        component.name(),
        displayName,
        component.version(),
        cleanupPath(format, component, subjectAssets),
        lastDownloadedAt,
        publishedAt,
        subjectAssets.size(),
        bytes,
        subjectAssets.stream().map(AssetRecord::id).toList(),
        contentToken(component, subjectAssets),
        usageRevision(subjectAssets, usage),
        null,
        missingAge ? null : downloadAgeAt);
  }

  /** Generated metadata/index rows are repair outputs, not independently cleanable releases. */
  private static boolean isCleanupComponent(
      RepositoryRecord repository,
      ComponentRecord component,
      List<AssetRecord> assets) {
    if (assets == null || assets.isEmpty()) return false;
    if (repository.type() != RepositoryType.HOSTED) return true;
    return assets.stream().anyMatch(asset -> isHostedCleanupAsset(
        repository.format(), component.version(), asset.kind(), asset.path()));
  }

  private static boolean isHostedCleanupAsset(RepositoryFormat format, String version, String kind, String path) {
    return switch (format) {
      case MAVEN2 -> version != null && !version.isBlank() && ("artifact".equals(kind) || "pom".equals(kind));
      case NPM -> "tarball".equals(kind);
      case PYPI -> "package".equals(kind);
      case HELM -> "PACKAGE".equals(kind) || "PROVENANCE".equals(kind);
      case NUGET -> NUGET_PATHS.parse(path).kind() == NugetPath.Kind.FLAT_CONTAINER_PACKAGE;
      case RUBYGEMS -> isRubyGemPackage(path);
      case YUM -> isRpmPackage(path);
      default -> true;
    };
  }

  private static boolean isStandaloneCleanupAsset(
      RepositoryRecord repository, AssetRecord asset) {
    if (asset == null) return false;
    if (repository.type() != RepositoryType.HOSTED) return true;
    return switch (repository.format()) {
      case RAW -> true;
      case RUBYGEMS -> isRubyGemPackage(asset.path());
      case YUM -> isRpmPackage(asset.path());
      default -> false;
    };
  }

  private List<AssetRecord> expandRelatedAssets(
      RepositoryFormat format, List<AssetRecord> assets, boolean lockRelatedAssets) {
    if (format != RepositoryFormat.NUGET || assets == null || assets.isEmpty()) {
      return assets == null ? List.of() : assets;
    }
    LinkedHashMap<Long, AssetRecord> related = new LinkedHashMap<>();
    assets.forEach(asset -> related.put(asset.id(), asset));
    for (AssetRecord asset : List.copyOf(related.values())) {
      NugetPath path = NUGET_PATHS.parse(asset.path());
      if (path.packageId() == null || path.version() == null
          || (path.kind() != NugetPath.Kind.FLAT_CONTAINER_PACKAGE
              && path.kind() != NugetPath.Kind.FLAT_CONTAINER_NUSPEC)) {
        continue;
      }
      addRelatedAsset(
          related,
          asset.repositoryId(),
          NugetPaths.flatContainerPackage(path.packageId(), path.version()),
          lockRelatedAssets);
      addRelatedAsset(
          related,
          asset.repositoryId(),
          NugetPaths.flatContainerNuspec(path.packageId(), path.version()),
          lockRelatedAssets);
    }
    return List.copyOf(related.values());
  }

  private void addRelatedAsset(
      Map<Long, AssetRecord> related,
      long repositoryId,
      String path,
      boolean lockRelatedAssets) {
    assetDao.findAssetByPath(repositoryId, path).ifPresent(asset -> {
      AssetRecord selected = lockRelatedAssets
          ? assetDao.findAssetByIdForUpdate(asset.id()).orElse(asset)
          : asset;
      related.put(selected.id(), selected);
    });
  }

  private List<Subject> componentSubjects(
      RepositoryRecord repository, List<ComponentRecord> components) {
    if (components.isEmpty()) return List.of();
    var ids = components.stream().map(ComponentRecord::id).toList();
    if (repository.format() == RepositoryFormat.HUGGINGFACE && huggingFaceRegistry != null) {
      Set<Long> protectedIds = huggingFaceRegistry.protectedRevisionComponentIds(repository.id(), ids);
      if (!protectedIds.isEmpty()) {
        components = components.stream().filter(row -> !protectedIds.contains(row.id())).toList();
        if (components.isEmpty()) return List.of();
        ids = components.stream().map(ComponentRecord::id).toList();
      }
    }
    Map<Long, List<AssetRecord>> assetsByComponent = new LinkedHashMap<>();
    components.forEach(component -> assetsByComponent.put(component.id(), new ArrayList<>()));
    assetDao.listAssetsByComponents(ids)
        .forEach(asset -> {
          if (asset.componentId() != null) {
            assetsByComponent.computeIfAbsent(asset.componentId(), ignored -> new ArrayList<>())
                .add(asset);
          }
        });

    Map<String, AssetRecord> nugetRelated = repository.format() == RepositoryFormat.NUGET
        ? loadNugetRelatedAssets(repository.id(), assetsByComponent.values())
        : Map.of();
    Map<Long, List<AssetRecord>> expanded = new LinkedHashMap<>();
    for (ComponentRecord component : components) {
      List<AssetRecord> assets = assetsByComponent.getOrDefault(component.id(), List.of());
      expanded.put(component.id(), expandRelatedAssets(assets, nugetRelated));
    }
    Map<Long, CleanupUsage> usage = assetUsage(expanded.values().stream()
        .flatMap(List::stream)
        .map(AssetRecord::id)
        .distinct()
        .toList());
    List<Subject> subjects = new ArrayList<>(components.size());
    for (ComponentRecord component : components) {
      List<AssetRecord> assets = expanded.getOrDefault(component.id(), List.of());
      if (isCleanupComponent(repository, component, assets)) {
        subjects.add(componentSubject(repository.format(), component, assets, usage));
      }
    }
    return List.copyOf(subjects);
  }

  private Map<String, AssetRecord> loadNugetRelatedAssets(
      long repositoryId, java.util.Collection<List<AssetRecord>> componentAssets) {
    List<String> relatedPaths = new ArrayList<>();
    componentAssets.stream().flatMap(List::stream).forEach(asset -> {
      NugetPath path = NUGET_PATHS.parse(asset.path());
      if (path.packageId() == null || path.version() == null
          || (path.kind() != NugetPath.Kind.FLAT_CONTAINER_PACKAGE
              && path.kind() != NugetPath.Kind.FLAT_CONTAINER_NUSPEC)) {
        return;
      }
      relatedPaths.add(NugetPaths.flatContainerPackage(path.packageId(), path.version()));
      relatedPaths.add(NugetPaths.flatContainerNuspec(path.packageId(), path.version()));
    });
    return assetDao.findAssetsByPaths(repositoryId, relatedPaths);
  }

  private static List<AssetRecord> expandRelatedAssets(
      List<AssetRecord> assets, Map<String, AssetRecord> relatedByPath) {
    if (relatedByPath.isEmpty()) return List.copyOf(assets);
    LinkedHashMap<Long, AssetRecord> expanded = new LinkedHashMap<>();
    assets.forEach(asset -> expanded.put(asset.id(), asset));
    for (AssetRecord asset : assets) {
      NugetPath path = NUGET_PATHS.parse(asset.path());
      if (path.packageId() == null || path.version() == null
          || (path.kind() != NugetPath.Kind.FLAT_CONTAINER_PACKAGE
              && path.kind() != NugetPath.Kind.FLAT_CONTAINER_NUSPEC)) {
        continue;
      }
      addRelatedAsset(expanded, relatedByPath,
          NugetPaths.flatContainerPackage(path.packageId(), path.version()));
      addRelatedAsset(expanded, relatedByPath,
          NugetPaths.flatContainerNuspec(path.packageId(), path.version()));
    }
    return List.copyOf(expanded.values());
  }

  private static void addRelatedAsset(
      Map<Long, AssetRecord> expanded, Map<String, AssetRecord> relatedByPath, String path) {
    AssetRecord related = relatedByPath.get(path);
    if (related != null) expanded.put(related.id(), related);
  }

  private static boolean isRubyGemPackage(String path) {
    String normalized = value(path).toLowerCase(java.util.Locale.ROOT);
    return normalized.startsWith("gems/") && normalized.endsWith(".gem");
  }

  private static boolean isRpmPackage(String path) {
    return value(path).toLowerCase(java.util.Locale.ROOT).endsWith(".rpm");
  }

  private Subject assetSubject(CleanupAsset row, Map<Long, CleanupUsage> usage) {
    AssetRecord asset = row.asset();
    String key = "asset:" + asset.id();
    return new Subject(
        asset.id(),
        "ASSET",
        key,
        PersistenceHashes.sha256(key),
        "asset:" + asset.path(),
        asset.name() == null ? asset.path() : asset.name(),
        asset.path(),
        null,
        asset.path(),
        effectiveLastDownloaded(asset, usage.get(asset.id())),
        asset.lastUpdatedAt(),
        1,
        Math.max(0, row.estimatedBytes()),
        List.of(asset.id()),
        contentToken(asset),
        usageRevision(List.of(asset), usage));
  }

  private List<Subject> assetSubjects(
      RepositoryRecord repository, List<CleanupAsset> rows) {
    List<CleanupAsset> cleanable = rows.stream()
        .filter(row -> isStandaloneCleanupAsset(repository, row.asset()))
        .toList();
    Map<Long, CleanupUsage> usage = assetUsage(
        cleanable.stream().map(row -> row.asset().id()).toList());
    return cleanable.stream()
        .map(row -> assetSubject(row, usage))
        .toList();
  }

  private static final int WITNESS_BATCH_SIZE = 1000;

  private record VersionEntry(long identityId, String familyKey, String version) {}

  // Operators and publishers can change a package between pages. Re-read the retained ids
  // from the fenced cursor. The query size is bounded independently of the size of the family.
  private List<VersionEntry> loadRetained(RepositoryRecord repository, CleanupCriteria criteria,
      List<Long> ids, boolean lock) {
    Map<Long, VersionEntry> eligible = new HashMap<>();
    var sorted = ids.stream().distinct().sorted().toList();
    boolean hosted = repository.type() == RepositoryType.HOSTED;
    boolean paths = hosted && switch (repository.format()) {
      case NUGET, RUBYGEMS, YUM -> true;
      default -> false;
    };
    // Acquire component locks in id order on every replica. Rank-order the results below.
    for (int start = 0; start < sorted.size(); start += WITNESS_BATCH_SIZE) {
      var rows = componentDao.findCleanupWitnesses(repository.id(),
          sorted.subList(start, Math.min(sorted.size(), start + WITNESS_BATCH_SIZE)), lock);
      Map<Long, ComponentDao.CleanupWitness> byId = new HashMap<>();
      for (var row : rows) {
        if (row.version() != null && criteria.matchesRelease(repository.format(), row.version())) {
          byId.put(row.id(), row);
        }
      }
      for (var asset : assetDao.listCleanupWitnessAssets(byId.keySet(), paths)) {
        var row = byId.get(asset.componentId());
        if (row != null && (!hosted || isHostedCleanupAsset(
            repository.format(), row.version(), asset.kind(), asset.path()))) {
          String family = familyPart(row.namespace()) + familyPart(row.name())
              + familyPart(familyKind(row.format(), row.kind()));
          eligible.put(row.id(), new VersionEntry(row.id(), family, row.version()));
          byId.remove(row.id());
        }
      }
    }
    return ids.stream().map(eligible::get).filter(java.util.Objects::nonNull).toList();
  }

  private static Map<String, List<Long>> retentionWitnesses(Map<String, Map<Long, Integer>> ranks,
      Integer keep) {
    if (keep == null || keep == 0) return Map.of();
    Map<String, List<Long>> result = new HashMap<>();
    ranks.forEach((family, versions) -> {
      var byRank = new java.util.TreeMap<Integer, Long>();
      versions.forEach((id, rank) -> {
        if (rank <= keep) byRank.merge(rank, id, Math::min);
      });
      result.put(family, List.copyOf(byRank.values()));
    });
    return result;
  }

  /** Locks and checks the N distinct newer versions immediately before a delete batch. */
  java.util.function.Predicate<Subject> retainedBoundary(RepositoryRecord repository, Map<String, Object> raw,
      List<Long> ids, String family) {
    CleanupCriteria rules = CleanupCriteria.forFormat(raw, repository.format(), capabilities);
    var order = capabilities.versionComparator(repository.format()).orElseThrow();
    var versions = new ArrayList<String>();
    for (var row : loadRetained(repository, rules, ids, true)) {
      if (family.equals(row.familyKey())) versions.add(row.version());
    }
    int keep = rules.retainCount();
    if (versions.size() < keep) return subject -> true;
    // Witnesses usually arrive in rank order. Sorting also handles versions changed since the scan.
    versions.sort(order.reversed());
    int distinct = 0;
    String previous = null;
    for (String version : versions) {
      if (previous != null && order.compare(previous, version) == 0) continue;
      if (++distinct == keep) {
        return subject -> !rules.matchesRelease(repository.format(), subject.version())
            || order.compare(subject.version(), version) >= 0;
      }
      previous = version;
    }
    return subject -> true;
  }

  private Map<String, Map<Long, Integer>> versionRanks(
      RepositoryFormat format,
      List<VersionEntry> subjects,
      Integer retainCount) {
    if (retainCount == null) {
      return Map.of();
    }
    Comparator<String> comparator = capabilities.versionComparator(format).orElse(null);
    if (comparator == null) {
      return Map.of();
    }
    Map<String, List<VersionEntry>> families = new LinkedHashMap<>();
    for (VersionEntry subject : subjects) {
      if (subject.version() != null && !subject.version().isBlank()) {
        families.computeIfAbsent(subject.familyKey(), ignored -> new ArrayList<>()).add(subject);
      }
    }
    Map<String, Map<Long, Integer>> result = new HashMap<>();
    for (Map.Entry<String, List<VersionEntry>> family : families.entrySet()) {
      List<VersionEntry> versions = new ArrayList<>(family.getValue());
      try {
        versions.sort((left, right) -> {
          int byVersion = comparator.compare(right.version(), left.version());
          return byVersion != 0
              ? byVersion
              : Long.compare(right.identityId(), left.identityId());
        });
      } catch (RuntimeException ignored) {
        continue;
      }
      Map<Long, Integer> ranks = new HashMap<>();
      int rank = 0;
      String previousVersion = null;
      for (VersionEntry subject : versions) {
        if (previousVersion == null || comparator.compare(previousVersion, subject.version()) != 0) {
          rank++;
          previousVersion = subject.version();
        }
        ranks.put(subject.identityId(), rank);
      }
      result.put(family.getKey(), Map.copyOf(ranks));
    }
    return Map.copyOf(result);
  }

  private static String familyKey(ComponentRecord component) {
    return familyPart(component.namespace())
        + familyPart(component.name())
        + familyPart(familyKind(component.format(), component.kind()));
  }

  private static boolean sameFamily(ComponentRecord left, ComponentRecord right) {
    return value(left.namespace()).equals(value(right.namespace()))
        && value(left.name()).equals(value(right.name()))
        && value(familyKind(left.format(), left.kind())).equals(value(familyKind(right.format(), right.kind())));
  }

  private static String familyKind(RepositoryFormat format, String kind) {
    // Older Nexus datastore imports used the generic "package" kind for Go. Treat those rows and
    // native go-module rows as one module family so retainCount is correct after a live migration.
    return format == RepositoryFormat.GO ? "go-module" : kind;
  }

  private static CleanupFamilyCursor physicalFamily(ComponentRecord component) {
    return new CleanupFamilyCursor(component.namespace(), component.name(), component.kind());
  }

  private static CleanupScanCursor componentCursor(
      CleanupScanCursor current, CleanupFamilyCursor component, long afterId) {
    return new CleanupScanCursor(
        current.policyId(),
        current.repositoryId(),
        "COMPONENT",
        component.namespace(),
        component.name(),
        component.kind(),
        afterId,
        current.revision(),
        current.wrappedCount());
  }

  private static CleanupScanCursor assetCursor(CleanupScanCursor current, long assetId) {
    return new CleanupScanCursor(
        current.policyId(),
        current.repositoryId(),
        "ASSET",
        null,
        null,
        null,
        Math.max(0, assetId),
        current.revision(),
        current.wrappedCount());
  }

  private static CleanupScanCursor dockerCursor(CleanupScanCursor current, long assetId) {
    return new CleanupScanCursor(
        current.policyId(),
        current.repositoryId(),
        "DOCKER",
        null,
        null,
        null,
        Math.max(0, assetId),
        current.revision(),
        current.wrappedCount());
  }

  private static CleanupScanCursor wrapCursor(
      CleanupScanCursor current, String phase) {
    return new CleanupScanCursor(
        current.policyId(),
        current.repositoryId(),
        phase,
        null,
        null,
        null,
        0,
        current.revision(),
        current.wrappedCount() + 1);
  }

  private static CleanupScanCursor initialCursor(
      long policyId,
      long repositoryId,
      RepositoryFormat format,
      long revision,
      long wrappedCount) {
    return new CleanupScanCursor(
        policyId,
        repositoryId,
        format == RepositoryFormat.DOCKER ? "DOCKER" : "COMPONENT",
        null,
        null,
        null,
        0,
        revision,
        wrappedCount);
  }

  private static CleanupScanCursor normalizeCursor(
      RepositoryRecord repository, CleanupScanCursor cursor) {
    if (cursor == null) {
      return initialCursor(0, repository.id(), repository.format(), 0, 0);
    }
    if (cursor.repositoryId() != repository.id()) {
      throw new IllegalArgumentException("cleanup cursor repository does not match target");
    }
    if (repository.format() == RepositoryFormat.DOCKER) {
      if (!"DOCKER".equals(cursor.phase()) && !"DOCKER_TAG".equals(cursor.phase())) {
        throw new IllegalArgumentException("Docker cleanup requires a Docker scan cursor");
      }
      return cursor;
    }
    if (!List.of("COMPONENT", "ASSET", "FAMILY", "FAMILY_SWEEP").contains(cursor.phase())) {
      throw new IllegalArgumentException("repository cleanup cursor phase is invalid");
    }
    return cursor;
  }

  private static String familyPart(String raw) {
    String normalized = value(raw);
    return normalized.length() + ":" + normalized;
  }

  private static String displayName(ComponentRecord component) {
    StringBuilder display = new StringBuilder();
    if (component.namespace() != null && !component.namespace().isBlank()) {
      display.append(component.namespace()).append(':');
    }
    display.append(component.name());
    if (component.version() != null && !component.version().isBlank()) {
      display.append(':').append(component.version());
    }
    return display.toString();
  }

  private static String mavenDeletePath(RepositoryFormat format, ComponentRecord component) {
    if (format != RepositoryFormat.MAVEN2
        || component.namespace() == null
        || component.namespace().isBlank()
        || component.version() == null
        || component.version().isBlank()) {
      return null;
    }
    return component.namespace().replace('.', '/') + "/" + component.name()
        + "/" + component.version();
  }

  private static String cleanupPath(
      RepositoryFormat format, ComponentRecord component, List<AssetRecord> assets) {
    Object browsePath = component.attributes() == null
        ? null
        : component.attributes().get("browsePath");
    if (browsePath != null && !browsePath.toString().isBlank()) {
      return browsePath.toString();
    }
    String mavenPath = mavenDeletePath(format, component);
    if (mavenPath != null) {
      return mavenPath;
    }
    if (format == RepositoryFormat.SWIFT) {
      return value(component.namespace()) + "/" + component.name() + "/" + component.version();
    }
    if (format == RepositoryFormat.ANSIBLEGALAXY && !assets.isEmpty()) {
      String assetPath = assets.getFirst().path();
      String filename = assetPath.substring(assetPath.lastIndexOf('/') + 1);
      return value(component.namespace()) + "/" + component.name() + "/"
          + component.version() + "/" + filename;
    }
    return assets.isEmpty() ? null : assets.getFirst().path();
  }

  private ScanResult scanDockerTags(RepositoryRecord repository, CleanupCriteria rules,
      int limit, Instant cutoff, CleanupScanCursor cursor) {
    var rows = dockerRegistryDao.listCleanupTagPage(repository.id(), cursor.subjectId(), limit + 1);
    var selected = rows.stream().limit(limit).toList();
    var ids = selected.stream().map(DockerRegistryDao.CleanupTag::assetId).distinct().toList();
    var assets = assetDao.findAssetsByIds(ids);
    var usage = assetUsage(ids);
    var manifests = dockerRegistryDao.findManifestsByAssetIds(ids);
    Map<String, java.util.Optional<DockerRegistryDao.CleanupRetentionBoundary>> boundaries = new HashMap<>();
    List<MatchedSubject> matched = new ArrayList<>();
    Instant usageCutoff = usageCutoff(cutoff);
    for (var row : selected) {
      var tag = row.tag();
      var manifest = manifests.get(row.assetId());
      if (manifest == null || !assets.containsKey(row.assetId())
          || manifest.id() != tag.manifestId() || !rules.matchesTag(tag.tag()) || rules.protectsTag(tag.tag())
          || !rules.matchesPattern(tag.imageName()) && !rules.matchesPattern(tag.imageName() + ":" + tag.tag())
          || !rules.matchesPublishedAt(tag.updatedAt(), cutoff)) continue;
      var asset = assets.get(row.assetId());
      Instant downloaded = effectiveLastDownloaded(asset, usage.get(row.assetId()));
      if (!rules.matchesDownloadAge(downloaded, downloaded == null ? tag.updatedAt() : downloaded, usageCutoff)
          || dockerHoldReason(repository.id(), rules, manifest, true, boundaries) != null) continue;
      Subject subject = dockerTagSubject(row, asset, usage);
      matched.add(new MatchedSubject(subject, rules.matchReason(subject, null)));
    }
    boolean more = rows.size() > limit;
    var next = more ? new CleanupScanCursor(cursor.policyId(), cursor.repositoryId(), "DOCKER_TAG",
        null, null, null, selected.getLast().tag().id(), cursor.revision(), cursor.wrappedCount())
        : wrapCursor(cursor, "DOCKER_TAG");
    return new ScanResult(selected.size(), more, null, attachProtections(repository.id(), matched, cutoff),
        null, cursor, next, null);
  }

  private static Subject dockerTagSubject(DockerRegistryDao.CleanupTag row, AssetRecord asset,
      Map<Long, CleanupUsage> usage) {
    var tag = row.tag();
    String path = tag.imageName() + ":" + tag.tag();
    String key = "docker-tag:" + path;
    String content = token(tag.id() + "|" + tag.manifestId() + "|" + tag.manifestDigest()
        + "|" + tag.updatedAt() + "|" + contentToken(asset));
    return new Subject(tag.id(), "DOCKER_TAG", key, PersistenceHashes.sha256(key), tag.imageName(),
        tag.tag(), path, tag.manifestDigest(), path, effectiveLastDownloaded(asset, usage.get(asset.id())),
        tag.updatedAt(), 0, 0, List.of(asset.id()), content, usageRevision(List.of(asset), usage));
  }

  private java.util.Optional<Subject> resolveTag(RepositoryRecord repository, long tagId,
      String path, boolean locked) {
    if (repository.format() != RepositoryFormat.DOCKER) return java.util.Optional.empty();
    // The execution transaction already holds the repository mutation fence before this read.
    return dockerRegistryDao.findCleanupTag(repository.id(), tagId)
        .filter(row -> (row.tag().imageName() + ":" + row.tag().tag()).equals(path))
        .flatMap(row -> (locked ? assetDao.findAssetByIdForUpdate(row.assetId())
            : assetDao.findAssetById(row.assetId())).map(asset ->
                dockerTagSubject(row, asset, assetUsage(List.of(asset.id())))));
  }

  private static String dockerManifestKey(Subject tag) {
    return "docker-manifest:" + tag.familyKey() + "@" + tag.version();
  }

  private ScanResult scanDocker(
      RepositoryRecord repository,
      CleanupCriteria criteria,
      int scanLimit,
      Instant cutoff,
      CleanupScanCursor cursor) {
    if (dockerRegistryDao == null) {
      return new ScanResult(
          0, false, null, List.of(), null, cursor,
          wrapCursor(cursor, "DOCKER"), null);
    }
    List<DockerRegistryDao.CleanupManifestCandidate> fetched =
        dockerRegistryDao.listManifestCleanupCandidatesPage(
            repository.id(), cursor.subjectId(), scanLimit + 1);
    boolean truncated = fetched.size() > scanLimit;
    List<DockerRegistryDao.CleanupManifestCandidate> selected =
        fetched.stream().limit(scanLimit).toList();
    List<Long> assetIds = selected.stream()
        .map(DockerRegistryDao.CleanupManifestCandidate::assetId)
        .toList();
    Map<Long, AssetRecord> assets = assetDao.findAssetsByIds(assetIds);
    Map<Long, CleanupUsage> usage = assetUsage(assetIds);
    var manifests = dockerRegistryDao.findManifestsByAssetIds(assetIds);
    var tags = dockerRegistryDao.listCleanupAliases(
        manifests.values().stream().map(manifest -> manifest.id()).toList()).stream()
        .collect(java.util.stream.Collectors.groupingBy(CleanupAlias::manifestId));
    Map<String, java.util.Optional<DockerRegistryDao.CleanupRetentionBoundary>> boundaries = new HashMap<>();
    List<MatchedSubject> matchedSubjects = new ArrayList<>();
    Instant usageCutoff = usageCutoff(cutoff);
    for (DockerRegistryDao.CleanupManifestCandidate manifest : selected) {
      String displayName = manifest.imageName() + "@" + manifest.digest();
      if (!criteria.matchesPattern(manifest.imageName())
          && !criteria.matchesPattern(displayName)) {
        continue;
      }
      if (!criteria.matchesPublishedAt(manifest.updatedAt(), cutoff)) continue;
      String key = "docker-manifest:" + displayName;
      AssetRecord asset = assets.get(manifest.assetId());
      var storedManifest = manifests.get(manifest.assetId());
      if (storedManifest == null || manifest.liveReferenced()) continue;
      var manifestTags = tags.getOrDefault(storedManifest.id(), List.of());
      Instant downloaded = effectiveLastDownloaded(asset, usage.get(manifest.assetId()));
      // A missing asset row cannot supply a download fallback. Count and publication rules
      // still evaluate the manifest independently, as they did before download fallback.
      Instant ageAt = asset == null ? null : manifestDownloadAge(downloaded, manifest.updatedAt(), manifestTags);
      if (!criteria.matchesDownloadAge(downloaded, ageAt, usageCutoff)) continue;
      if (manifestTags.stream().anyMatch(tag -> criteria.protectsTag(tag.tag()))
          || dockerHoldReason(repository.id(), criteria, storedManifest, !manifestTags.isEmpty(), boundaries) != null) continue;
      Subject subject = new Subject(
          manifest.assetId(),
          "DOCKER_MANIFEST",
          key,
          PersistenceHashes.sha256(key),
          manifest.imageName(),
          manifest.imageName(),
          displayName,
          manifest.digest(),
          displayName,
          downloaded,
          manifest.updatedAt(),
          1,
          Math.max(0, manifest.size()),
          List.of(manifest.assetId()),
          dockerContentToken(
              repository.id(),
              manifest.imageName(),
              manifest.digest(),
              asset,
              storedManifest,
              manifestTags),
          usageRevision(asset == null ? List.of() : List.of(asset), usage),
          new ManifestAliases(storedManifest.id(), null), ageAt);
      matchedSubjects.add(new MatchedSubject(subject, criteria.matchReason(subject, null)));
    }
    List<Candidate> candidates = attachProtections(repository.id(), matchedSubjects, cutoff);
    CleanupScanCursor nextCursor = truncated
        ? dockerCursor(cursor, fetched.get(scanLimit - 1).assetId())
        : wrapCursor(cursor, "DOCKER");
    return new ScanResult(
        Math.min(scanLimit, fetched.size()),
        truncated,
        null,
        List.copyOf(candidates),
        null,
        cursor,
        nextCursor,
        null);
  }

  @Override
  public java.util.Optional<Subject> resolve(
      RepositoryRecord repository, String subjectKind, long identityId, String deletePath) {
    if ("DOCKER_TAG".equals(subjectKind)) return resolveTag(repository, identityId, deletePath, false);
    if (MavenSnapshotCleanupService.KIND.equals(subjectKind)) {
      return snapshotCleanup.resolve(repository, identityId, false);
    }
    if ("COMPONENT".equals(subjectKind)) {
      return componentDao.findById(identityId)
          .filter(component -> component.repositoryId() == repository.id())
          .flatMap(component -> {
            List<AssetRecord> assets = assetDao.listAssetsByComponent(component.id());
            if (!isCleanupComponent(repository, component, assets)) {
              return java.util.Optional.empty();
            }
            return java.util.Optional.of(componentSubject(
                repository.format(), component, assets, false));
          });
    }
    if ("ASSET".equals(subjectKind)) {
      return assetDao.findAssetWithBlobById(identityId)
          .filter(row -> row.asset().repositoryId() == repository.id()
              && row.asset().componentId() == null
              && isStandaloneCleanupAsset(repository, row.asset()))
          .map(row -> assetSubject(CleanupAsset.from(row), assetUsage(List.of(identityId))));
    }
    if ("DOCKER_MANIFEST".equals(subjectKind)
        && repository.format() == RepositoryFormat.DOCKER
        && deletePath != null) {
      int separator = deletePath.lastIndexOf('@');
      if (separator <= 0 || separator == deletePath.length() - 1) {
        return java.util.Optional.empty();
      }
      String imageName = deletePath.substring(0, separator);
      String digest = deletePath.substring(separator + 1);
      return dockerRegistryDao.findManifestByDigest(repository.id(), imageName, digest)
          .filter(manifest -> manifest.assetId() == identityId && manifest.deletedAt() == null)
          .flatMap(manifest -> assetDao.findAssetById(identityId).map(asset -> {
            var tags = dockerRegistryDao.listCleanupAliases(List.of(manifest.id()));
            Map<Long, CleanupUsage> usage = assetUsage(List.of(identityId));
            Instant downloaded = effectiveLastDownloaded(asset, usage.get(identityId));
            String key = "docker-manifest:" + imageName + "@" + digest;
            return new Subject(
                identityId,
                "DOCKER_MANIFEST",
                key,
                PersistenceHashes.sha256(key),
                imageName,
                imageName,
                imageName + "@" + digest,
                digest,
                deletePath,
                downloaded,
                manifest.updatedAt(),
                1,
                Math.max(0, manifest.size()),
                List.of(identityId),
                dockerContentToken(repository.id(), imageName, digest, asset, manifest, tags),
                usageRevision(List.of(asset), usage),
                new ManifestAliases(manifest.id(), null),
                manifestDownloadAge(downloaded, manifest.updatedAt(), tags));
          }));
    }
    return java.util.Optional.empty();
  }

  /** Locks protocol roots before acquiring any component/manifest/asset locks. */
  public void lockPackageRoots(RepositoryRecord repository, List<String> paths) {
    if (repository.format() == RepositoryFormat.DOCKER) {
      // Publishers take FOR SHARE before their metadata writes. READ_COMMITTED execution then
      // observes current tag counts and parent references without blocking concurrent readers.
      dockerRegistryDao.lockRepositoryForCleanup(repository.id());
      return;
    }
    if (repository.format() != RepositoryFormat.NPM) return;
    List<String> roots = paths.stream().filter(java.util.Objects::nonNull)
        .filter(path -> path.indexOf("/-/") > 0)
        .map(path -> path.substring(0, path.indexOf("/-/"))).distinct().toList();
    assetDao.findAssetsByPaths(repository.id(), roots).values().stream()
        .sorted(java.util.Comparator.comparing(AssetRecord::id))
        .forEach(root -> assetDao.findAssetByIdForUpdate(root.id()));
  }

  @Override
  public java.util.Optional<Subject> resolveLocked(
      RepositoryRecord repository, String subjectKind, long identityId, String deletePath) {
    if ("DOCKER_TAG".equals(subjectKind)) return resolveTag(repository, identityId, deletePath, true);
    if (MavenSnapshotCleanupService.KIND.equals(subjectKind)) {
      return snapshotCleanup.resolve(repository, identityId, true);
    }
    if ("COMPONENT".equals(subjectKind)) {
      return componentDao.findByIdForUpdate(identityId)
          .filter(component -> component.repositoryId() == repository.id())
          .flatMap(component -> {
            List<AssetRecord> assets = assetDao.listAssetsByComponentForUpdate(identityId);
            if (!isCleanupComponent(repository, component, assets)) {
              return java.util.Optional.empty();
            }
            return java.util.Optional.of(componentSubject(
                repository.format(), component, assets, true));
          });
    }
    if ("ASSET".equals(subjectKind)) {
      return assetDao.findAssetByIdForUpdate(identityId)
          .filter(asset -> asset.repositoryId() == repository.id()
              && asset.componentId() == null
              && isStandaloneCleanupAsset(repository, asset))
          .map(asset -> {
            long size = asset.size() != null ? asset.size() : asset.assetBlobId() == null ? 0
                : assetDao.findBlobById(asset.assetBlobId()).map(blob -> blob.size()).orElse(0L);
            return assetSubject(new CleanupAsset(asset, size), assetUsage(List.of(identityId)));
          });
    }
    if ("DOCKER_MANIFEST".equals(subjectKind)
        && repository.format() == RepositoryFormat.DOCKER
        && deletePath != null) {
      int separator = deletePath.lastIndexOf('@');
      if (separator <= 0 || separator == deletePath.length() - 1) {
        return java.util.Optional.empty();
      }
      String imageName = deletePath.substring(0, separator);
      String digest = deletePath.substring(separator + 1);
      return dockerRegistryDao.findManifestByDigestForUpdate(repository.id(), imageName, digest)
          .filter(manifest -> manifest.assetId() == identityId && manifest.deletedAt() == null)
          .flatMap(manifest -> assetDao.findAssetByIdForUpdate(identityId).map(asset -> {
            var tags = dockerRegistryDao.listCleanupAliasesForUpdate(manifest.id());
            Map<Long, CleanupUsage> usage = assetUsage(List.of(identityId));
            Instant downloaded = effectiveLastDownloaded(asset, usage.get(identityId));
            String key = "docker-manifest:" + imageName + "@" + digest;
            return new Subject(
                identityId,
                "DOCKER_MANIFEST",
                key,
                PersistenceHashes.sha256(key),
                imageName,
                imageName,
                imageName + "@" + digest,
                digest,
                deletePath,
                downloaded,
                manifest.updatedAt(),
                1,
                Math.max(0, manifest.size()),
                List.of(identityId),
                dockerContentToken(repository.id(), imageName, digest, asset, manifest, tags),
                usageRevision(List.of(asset), usage),
                new ManifestAliases(manifest.id(), tags),
                manifestDownloadAge(downloaded, manifest.updatedAt(), tags));
          }));
    }
    return java.util.Optional.empty();
  }

  private Map<Long, CleanupUsage> assetUsage(List<Long> assetIds) {
    return cleanupDao == null ? Map.of() : cleanupDao.findAssetUsage(assetIds);
  }

  // A manifest deletion removes its aliases too. A freshly attached alias without a download
  // must not be swept along with an old manifest.
  private static Instant manifestDownloadAge(Instant downloaded, Instant updated, List<CleanupAlias> tags) {
    if (downloaded != null) return downloaded;
    for (CleanupAlias tag : tags) updated = latest(updated, tag.updatedAt());
    return updated;
  }

  private static Instant effectiveLastDownloaded(AssetRecord asset, CleanupUsage usage) {
    return latest(asset == null ? null : asset.lastDownloadedAt(),
        usage == null ? null : usage.lastDownloadedAt());
  }

  private static Instant latest(Instant left, Instant right) {
    return left == null || (right != null && right.isAfter(left)) ? right : left;
  }

  private static long usageRevision(
      List<AssetRecord> assets, Map<Long, CleanupUsage> usage) {
    long revision = 0;
    for (AssetRecord asset : assets) {
      CleanupUsage row = usage.get(asset.id());
      if (row == null) continue;
      if (Long.MAX_VALUE - revision < row.usageRevision()) return Long.MAX_VALUE;
      revision += row.usageRevision();
    }
    return revision;
  }

  private static String contentToken(ComponentRecord component, List<AssetRecord> assets) {
    StringBuilder value = new StringBuilder("component|")
        .append(component.id()).append('|')
        .append(component.repositoryId()).append('|')
        .append(component.namespace()).append('|')
        .append(component.name()).append('|')
        .append(component.version()).append('|')
        .append(component.kind()).append('|')
        .append(epoch(component.lastUpdatedAt()));
    assets.stream().sorted(Comparator.comparing(AssetRecord::path)).forEach(asset -> value
        .append("|asset|").append(asset.id())
        .append('|').append(asset.assetBlobId())
        .append('|').append(asset.path())
        .append('|').append(asset.size())
        .append('|').append(epoch(asset.lastUpdatedAt())));
    return token(value.toString());
  }

  private static String contentToken(AssetRecord asset) {
    return token("asset|" + asset.id() + '|' + asset.repositoryId() + '|'
        + asset.componentId() + '|' + asset.assetBlobId() + '|' + asset.format() + '|'
        + asset.path() + '|' + asset.name() + '|' + asset.kind() + '|'
        + asset.contentType() + '|' + asset.size() + '|' + epoch(asset.lastUpdatedAt()));
  }

  private static String dockerContentToken(
      long repositoryId,
      String imageName,
      String digest,
      AssetRecord asset,
      com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerManifestRecord manifest,
      List<CleanupAlias> tags) {
    StringBuilder value = new StringBuilder("docker|")
        .append(repositoryId).append('|').append(imageName).append('|').append(digest);
    if (manifest != null) {
      value.append('|').append(manifest.id()).append('|').append(epoch(manifest.updatedAt()));
      tags.stream()
          .sorted(Comparator.comparing(CleanupAlias::tag))
          .forEach(tag -> value.append("|tag|").append(tag.tag()).append('|')
              .append(tag.manifestDigest()).append('|').append(epoch(tag.updatedAt())));
    }
    if (asset != null) value.append('|').append(contentToken(asset));
    return token(value.toString());
  }

  private static String token(String value) {
    return HexFormat.of().formatHex(PersistenceHashes.sha256(value));
  }

  private static long epoch(Instant value) {
    return value == null ? 0 : value.toEpochMilli();
  }

  private Instant usageCutoff(Instant cutoff) {
    return runtimeProperties == null
        ? cutoff
        : cutoff.minus(runtimeProperties.getUsage().getSafetyLag());
  }

  private String usageSafetyStatus(
      long repositoryId, CleanupCriteria criteria, Instant cutoff) {
    if (criteria.lastDownloadedOlderThanDays() == null || usageTracking == null) return null;
    Instant startedAt = usageTracking.trackingStartedAt(repositoryId);
    if (startedAt == null) return "USAGE_TRACKING_NOT_ACTIVE";
    Duration observation = Duration.ofDays(criteria.lastDownloadedOlderThanDays());
    if (runtimeProperties != null) {
      observation = observation.plus(runtimeProperties.getUsage().getSafetyLag());
    }
    return startedAt.isAfter(cutoff.minus(observation))
        ? "USAGE_TRACKING_WARMING_UP"
        : null;
  }

  private List<Candidate> attachProtections(
      long repositoryId, List<MatchedSubject> matchedSubjects, Instant activeAt) {
    if (matchedSubjects.isEmpty()) return List.of();
    Map<String, CleanupProtectionLookup> lookups = new LinkedHashMap<>();
    List<Long> manifestIds = new ArrayList<>();
    for (MatchedSubject matched : matchedSubjects) {
      Subject subject = matched.subject();
      lookups.put(subject.key(),
          new CleanupProtectionLookup(subject.key(), subject.kind(), subject.key(), subject.keyHash()));
      if (subject.manifest() != null) manifestIds.add(subject.manifest().id());
      if ("DOCKER_TAG".equals(subject.kind())) {
        String key = dockerManifestKey(subject);
        lookups.computeIfAbsent(key, k ->
            new CleanupProtectionLookup(k, "DOCKER_MANIFEST", k, PersistenceHashes.sha256(k)));
      }
    }
    Map<String, CleanupProtection> protections = cleanupDao == null ? Map.of()
        : cleanupDao.findActiveProtections(repositoryId, lookups.values(), activeAt);
    Map<Long, CleanupProtection> tagHolds = cleanupDao == null || manifestIds.isEmpty() ? Map.of()
        : cleanupDao.findDockerTagProtections(repositoryId, manifestIds, activeAt);
    List<Candidate> candidates = new ArrayList<>(matchedSubjects.size());
    for (MatchedSubject matched : matchedSubjects) {
      CleanupProtection protection = protections.get(matched.subject().key());
      if (protection == null && matched.subject().manifest() != null)
        protection = tagHolds.get(matched.subject().manifest().id());
      if (protection == null && "DOCKER_TAG".equals(matched.subject().kind()))
        protection = protections.get(dockerManifestKey(matched.subject()));
      if (protection == null) {
        candidates.add(new Candidate(matched.subject(), matched.reason()));
      } else {
        Map<String, Object> reason = new LinkedHashMap<>(matched.reason());
        reason.put("protectionId", protection.id());
        reason.put("protectionReason", protection.reason());
        candidates.add(new Candidate(matched.subject(), Map.copyOf(reason), protection.id()));
      }
    }
    return List.copyOf(candidates);
  }

  private static String value(String value) {
    return value == null ? "" : value;
  }

  public record ScanResult(
      int scannedSubjects,
      boolean truncated,
      String incompleteFamily,
      List<Candidate> candidates,
      String safetyStatus,
      CleanupScanCursor startCursor,
      CleanupScanCursor nextCursor,
      String cursorWarning) {
    public ScanResult(
        int scannedSubjects,
        boolean truncated,
        String incompleteFamily,
        List<Candidate> candidates) {
      this(scannedSubjects, truncated, incompleteFamily, candidates, null, null, null, null);
    }

    public ScanResult(
        int scannedSubjects,
        boolean truncated,
        String incompleteFamily,
        List<Candidate> candidates,
        String safetyStatus) {
      this(
          scannedSubjects,
          truncated,
          incompleteFamily,
          candidates,
          safetyStatus,
          null,
          null,
          null);
    }
  }

  private record SubjectPage(
      List<Subject> subjects,
      boolean truncated,
      String incompleteFamily,
      CleanupScanCursor nextCursor,
      String cursorWarning, CleanupFamilyCursor splitFamily) {
    SubjectPage(List<Subject> subjects, boolean truncated, String incompleteFamily,
        CleanupScanCursor nextCursor, String cursorWarning) {
      this(subjects, truncated, incompleteFamily, nextCursor, cursorWarning, null);
    }
  }

  private record MatchedSubject(Subject subject, Map<String, Object> reason) {
  }

  public record Candidate(Subject subject, Map<String, Object> reason, Long protectionId, List<Long> retainedIds) {
    public Candidate(Subject subject, Map<String, Object> reason, Long protectionId) {
      this(subject, reason, protectionId, List.of());
    }
    public Candidate(Subject subject, Map<String, Object> reason) {
      this(subject, reason, null);
    }
  }

  public record ManifestAliases(long id, List<CleanupAlias> lockedTags) {}

  public record Subject(
      long identityId,
      String kind,
      String key,
      byte[] keyHash,
      String familyKey,
      String simpleName,
      String displayName,
      String version,
      String deletePath,
      Instant lastDownloadedAt,
      Instant publishedAt,
      int assetCount,
      long estimatedBytes,
      List<Long> assetIds,
      String contentToken,
      long usageRevision,
      ManifestAliases manifest,
      Instant downloadAgeAt) implements DeletionSubjectResolver.Subject {
    public Subject(long identityId, String kind, String key, byte[] keyHash, String familyKey,
        String simpleName, String displayName, String version, String deletePath, Instant lastDownloadedAt,
        Instant publishedAt, int assetCount, long estimatedBytes, List<Long> assetIds,
        String contentToken, long usageRevision, ManifestAliases manifest) {
      this(identityId, kind, key, keyHash, familyKey, simpleName, displayName, version, deletePath,
          lastDownloadedAt, publishedAt, assetCount, estimatedBytes, assetIds, contentToken, usageRevision,
          manifest, lastDownloadedAt == null ? publishedAt : lastDownloadedAt);
    }

    public Subject(long identityId, String kind, String key, byte[] keyHash, String familyKey,
        String simpleName, String displayName, String version, String deletePath, Instant lastDownloadedAt,
        Instant publishedAt, int assetCount, long estimatedBytes, List<Long> assetIds,
        String contentToken, long usageRevision) {
      this(identityId, kind, key, keyHash, familyKey, simpleName, displayName, version, deletePath,
          lastDownloadedAt, publishedAt, assetCount, estimatedBytes, assetIds, contentToken, usageRevision, null);
    }

    public Subject(
        long identityId,
        String kind,
        String key,
        byte[] keyHash,
        String familyKey,
        String simpleName,
        String displayName,
        String version,
        String deletePath,
        Instant lastDownloadedAt,
        Instant publishedAt,
        int assetCount,
        long estimatedBytes) {
      this(
          identityId,
          kind,
          key,
          keyHash,
          familyKey,
          simpleName,
          displayName,
          version,
          deletePath,
          lastDownloadedAt,
          publishedAt,
          assetCount,
          estimatedBytes,
          List.of(identityId),
          null,
          0);
    }
  }
}
