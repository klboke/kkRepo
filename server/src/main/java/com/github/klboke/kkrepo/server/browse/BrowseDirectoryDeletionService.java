package com.github.klboke.kkrepo.server.browse;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BrowseNodeDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BrowseNodeDao.DeletionNode;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerManifestRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerTagRecord;
import com.github.klboke.kkrepo.server.browse.RepositoryContentDeletionService.CleanupDeleteSubject;
import com.github.klboke.kkrepo.server.cleanup.CleanupSubjectScanner;
import com.github.klboke.kkrepo.server.cleanup.CleanupSubjectScanner.Subject;
import com.github.klboke.kkrepo.server.transaction.TransientTransactionRetry;
import com.github.klboke.kkrepo.server.yum.YumMetadataCleanup;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * Stateless, reviewed directory deletion for Browse.
 *
 * <p>A preview fingerprints every affected row. Execution re-plans, requires the reviewed token
 * and deletes only the reviewed identities in bounded batches, each in its own transaction with
 * row locks and per-row fingerprint checks. Files added after the review are never deleted:
 * execution never issues a prefix DELETE.
 *
 * <p>Large directories are processed across several requests. When a request's time budget is
 * spent, the response carries a continuation token that fingerprints the remaining content
 * (excluding regenerated protocol metadata). It is accepted only while the remaining content is
 * still a subset of what was reviewed. No state is kept between requests, so any replica may
 * serve the next one, and an interrupted run is resumed by reviewing the directory again.
 */
@Service
public class BrowseDirectoryDeletionService {
  static final int DEFAULT_MAX_ASSETS = 20_000;
  static final int DEFAULT_MAX_NODES = 50_000;
  static final int BATCH_ASSETS = 500;
  static final int PREVIEW_ITEMS = 500;
  static final int PREVIEW_GROUPS = 200;
  private static final int PARENT_BATCH = 500;
  private static final Duration DEFAULT_REQUEST_BUDGET = Duration.ofSeconds(15);
  private static final Set<RepositoryFormat> SUPPORTED = Set.of(
      RepositoryFormat.MAVEN2, RepositoryFormat.RAW, RepositoryFormat.NPM,
      RepositoryFormat.PYPI, RepositoryFormat.NUGET,
      RepositoryFormat.YUM, RepositoryFormat.RUBYGEMS, RepositoryFormat.DOCKER);
  private static final String MANIFESTS = "/manifests";
  private static final String DOCKER_MANIFEST = "DOCKER_MANIFEST";
  private final RepositoryDao repositories;
  private final BrowseNodeDao nodes;
  private final AssetDao assets;
  private final ComponentDao components;
  private final CleanupSubjectScanner subjects;
  private final RepositoryContentDeletionService deletion;
  private int maxAssets = DEFAULT_MAX_ASSETS;
  private int maxNodes = DEFAULT_MAX_NODES;
  private long requestBudgetNanos = DEFAULT_REQUEST_BUDGET.toNanos();
  private LongSupplier nanoTime = System::nanoTime;
  private TransactionTemplate readTransaction;
  private TransactionTemplate batchTransaction;
  private TransientTransactionRetry transactionRetry;
  private DockerRegistryDao docker;

  public BrowseDirectoryDeletionService(
      RepositoryDao repositories, BrowseNodeDao nodes, AssetDao assets, ComponentDao components,
      CleanupSubjectScanner subjects, RepositoryContentDeletionService deletion) {
    this.repositories = repositories;
    this.nodes = nodes;
    this.assets = assets;
    this.components = components;
    this.subjects = subjects;
    this.deletion = deletion;
  }

  @Autowired
  void setLimits(
      @Value("${kkrepo.browse.directory-deletion.max-assets:20000}") int maxAssets,
      @Value("${kkrepo.browse.directory-deletion.max-nodes:50000}") int maxNodes,
      @Value("${kkrepo.browse.directory-deletion.request-budget-ms:15000}") long requestBudgetMs) {
    this.maxAssets = Math.max(1, maxAssets);
    this.maxNodes = Math.max(1, maxNodes);
    this.requestBudgetNanos = Duration.ofMillis(Math.max(0, requestBudgetMs)).toNanos();
  }

  /** Without these, batches join the caller's transaction (tests and embedded callers). */
  @Autowired
  void setTransactionSupport(PlatformTransactionManager transactions, TransientTransactionRetry retry) {
    readTransaction = new TransactionTemplate(transactions);
    readTransaction.setReadOnly(true);
    readTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    // READ_COMMITTED avoids a stale repeatable-read snapshot following a lock wait.
    batchTransaction = new TransactionTemplate(transactions);
    batchTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    transactionRetry = retry;
  }

  @Autowired(required = false)
  void setDockerRegistry(DockerRegistryDao docker) {
    this.docker = docker;
  }

  void setClock(LongSupplier nanoTime) {
    this.nanoTime = nanoTime;
  }

  @Transactional(readOnly = true)
  public Preview preview(String repository, String path) {
    return plan(repository, requirePath(path), false).preview();
  }

  public Result delete(String repository, Command command, String actorId) {
    if (command == null) throw badRequest("A confirmed directory preview is required");
    String path = requirePath(command.path());
    if (!path.equals(command.confirmationPath())) {
      throw badRequest("Enter the complete directory path exactly as shown in the preview");
    }
    Plan reviewed = read(() -> plan(repository, path, false));
    if (command.selectionToken() == null || !(command.selectionToken().equals(reviewed.preview().selectionToken())
        || command.selectionToken().equals(reviewed.continuationToken()))) {
      throw stale();
    }
    List<Batch> batches = batches(reviewed);
    long deadline = nanoTime.getAsLong() + requestBudgetNanos;
    Set<Long> rewrittenPackuments = new HashSet<>();
    int deleted = 0;
    int executed = 0;
    for (Batch batch : batches) {
      if (executed > 0 && nanoTime.getAsLong() - deadline > 0) break;
      boolean first = executed == 0;
      List<AssetRecord> packuments = batchPackuments(reviewed, batch);
      try {
        deleted += write(() -> executeBatch(reviewed, batch, packuments, first, rewrittenPackuments, actorId));
      } catch (ResponseStatusException failure) {
        if (first) throw failure;
        String noun = reviewed.repository().format() == RepositoryFormat.DOCKER ? " manifests" : " files";
        throw new ResponseStatusException(failure.getStatusCode(), "Deleted " + deleted + noun
            + ", then stopped: " + failure.getReason(), failure);
      }
      // Only after commit: a rolled-back retry must still hold the packument to the preview.
      packuments.forEach(packument -> rewrittenPackuments.add(packument.id()));
      executed++;
    }
    if (executed == batches.size()) return new Result(repository, path, deleted, true, 0, null);
    // Bound the continuation to the reviewed content. Anything added meanwhile needs a new review.
    Plan remaining;
    try {
      remaining = read(() -> plan(repository, path, true));
    } catch (ResponseStatusException changed) {
      // Committed batches must still be reported; the rest needs a fresh review.
      return new Result(repository, path, deleted, false, 0, null);
    }
    if (remaining == null) return new Result(repository, path, deleted, true, 0, null);
    return new Result(repository, path, deleted, false, remaining.preview().assetCount(),
        isReviewedSubset(remaining, reviewed) ? remaining.continuationToken() : null);
  }

  private int executeBatch(Plan plan, Batch batch, List<AssetRecord> packuments, boolean first,
      Set<Long> rewrittenPackuments, String actorId) {
    // npm publication locks its shared packument before any version components/assets.
    boolean npm = plan.repository().format() == RepositoryFormat.NPM;
    if (npm) {
      lockPackuments(packuments, rewrittenPackuments);
      if (first) lockFence(plan.fenceAssets());
    }
    // Component locks precede their assets. Whole-component adapters may only operate
    // when ALL of their assets were included in the preview.
    for (long componentId : batch.direct().stream().map(AssetRecord::componentId)
        .filter(Objects::nonNull).distinct().sorted().toList()) {
      components.findByIdForUpdate(componentId)
          .filter(component -> component.repositoryId() == plan.repository().id())
          .orElseThrow(BrowseDirectoryDeletionService::stale);
    }
    if (plan.repository().format() == RepositoryFormat.DOCKER) {
      lockDockerManifests(plan.repository(), batch.subjects());
    } else {
      for (Subject subject : batch.subjects()) {
        Subject current = subjects.resolveLocked(
            plan.repository(), subject.kind(), subject.identityId(), subject.deletePath())
            .orElseThrow(BrowseDirectoryDeletionService::stale);
        if (!Objects.equals(subject.contentToken(), current.contentToken())) throw stale();
      }
    }
    if (!npm && first) lockFence(plan.fenceAssets());
    List<AssetRecord> direct = lockDirect(batch.direct());
    Map<String, List<CleanupDeleteSubject>> families = new LinkedHashMap<>();
    for (Subject subject : batch.subjects()) {
      families.computeIfAbsent(subject.kind() + ":" + subject.familyKey(), ignored -> new ArrayList<>())
          .add(new CleanupDeleteSubject(subject.kind(), subject.identityId(), subject.deletePath()));
    }
    if (!direct.isEmpty()) {
      families.put("direct-assets", direct.stream()
          .map(asset -> new CleanupDeleteSubject("ASSET", asset.id(), asset.path())).toList());
    }
    int deleted = 0;
    for (List<CleanupDeleteSubject> commands : families.values()) {
      List<Integer> counts = deletion.deleteBatchForCleanup(plan.repository().name(), commands, actorId);
      if (counts.size() != commands.size()) {
        throw new IllegalStateException("Directory deletion returned an invalid result count");
      }
      deleted += counts.stream().mapToInt(Integer::intValue).sum();
    }
    return deleted;
  }

  /**
   * Same order as publishers: the shared repository lock, then each manifest row and its tags.
   * A manifest that gained or lost a tag, was re-pushed or disappeared fails the batch as stale.
   */
  private void lockDockerManifests(RepositoryRecord repository, List<Subject> selected) {
    docker.lockRepositoryForMutation(repository.id());
    for (Subject subject : selected) {
      DockerManifestRecord manifest = docker.findManifestByDigestForUpdate(
              repository.id(), subject.familyKey(), subject.version())
          .filter(row -> row.assetId() == subject.identityId())
          .orElseThrow(BrowseDirectoryDeletionService::stale);
      String token = dockerToken(manifest, docker.listTagsForManifestForUpdate(manifest.id()));
      if (!token.equals(subject.contentToken())) throw stale();
    }
  }

  /** The packument is rewritten by the adapter, so only its first use is held to the preview. */
  private void lockPackuments(List<AssetRecord> packuments, Set<Long> rewritten) {
    for (AssetRecord packument : packuments) {
      AssetRecord current = assets.findAssetByIdForUpdate(packument.id())
          .orElseThrow(BrowseDirectoryDeletionService::stale);
      if (!rewritten.contains(packument.id())
          && !assetFingerprint(packument).equals(assetFingerprint(current))) throw stale();
    }
  }

  private void lockFence(List<AssetRecord> fence) {
    for (AssetRecord asset : fence) {
      AssetRecord current = assets.findAssetByIdForUpdate(asset.id())
          .orElseThrow(BrowseDirectoryDeletionService::stale);
      if (!assetFingerprint(asset).equals(assetFingerprint(current))) throw stale();
    }
  }

  /** Regenerated metadata may be rewritten or removed by its protocol between batches. */
  private List<AssetRecord> lockDirect(List<AssetRecord> selected) {
    List<AssetRecord> locked = new ArrayList<>(selected.size());
    for (AssetRecord asset : selected) {
      AssetRecord current = assets.findAssetByIdForUpdate(asset.id()).orElse(null);
      if (current == null || current.repositoryId() != asset.repositoryId()
          || !Objects.equals(current.path(), asset.path())) {
        if (isRegenerable(asset) && current == null) continue;
        throw stale();
      }
      if (!isRegenerable(asset) && !assetFingerprint(asset).equals(assetFingerprint(current))) throw stale();
      locked.add(current);
    }
    return locked;
  }

  private static List<AssetRecord> batchPackuments(Plan plan, Batch batch) {
    Set<Long> ids = new HashSet<>();
    batch.subjects().forEach(subject -> ids.addAll(subject.assetIds()));
    batch.direct().forEach(asset -> ids.add(asset.id()));
    Map<Long, AssetRecord> selected = new TreeMap<>();
    for (long id : ids) {
      AssetRecord packument = plan.packuments().get(id);
      if (packument != null) selected.put(packument.id(), packument);
    }
    return List.copyOf(selected.values());
  }

  /** Whole protocol subjects are never split; content is deleted before regenerated metadata. */
  private static List<Batch> batches(Plan plan) {
    List<Batch> batches = new ArrayList<>();
    List<Subject> subjectBatch = new ArrayList<>();
    int size = 0;
    for (Subject subject : plan.subjects()) {
      int count = Math.max(1, subject.assetIds().size());
      if (!subjectBatch.isEmpty() && size + count > BATCH_ASSETS) {
        batches.add(new Batch(List.copyOf(subjectBatch), List.of()));
        subjectBatch.clear();
        size = 0;
      }
      subjectBatch.add(subject);
      size += count;
    }
    if (!subjectBatch.isEmpty()) batches.add(new Batch(List.copyOf(subjectBatch), List.of()));
    List<AssetRecord> direct = plan.directAssets().stream()
        .sorted(Comparator.comparing(BrowseDirectoryDeletionService::isRegenerable)
            .thenComparing(AssetRecord::path))
        .toList();
    for (int offset = 0; offset < direct.size(); offset += BATCH_ASSETS) {
      batches.add(new Batch(List.of(), direct.subList(offset, Math.min(direct.size(), offset + BATCH_ASSETS))));
    }
    if (batches.isEmpty()) batches.add(new Batch(List.of(), List.of()));
    return batches;
  }

  private static boolean isReviewedSubset(Plan remaining, Plan reviewed) {
    Map<Long, String> reviewedRows = new HashMap<>();
    reviewed.rows().forEach(row -> reviewedRows.put(row.id(), assetFingerprint(row)));
    for (AssetRecord row : remaining.rows()) {
      if (isRegenerable(row)) continue;
      if (!assetFingerprint(row).equals(reviewedRows.get(row.id()))) return false;
    }
    Map<String, String> reviewedSubjects = new HashMap<>();
    reviewed.subjects().forEach(subject -> reviewedSubjects.put(subject.key(), String.valueOf(subject.contentToken())));
    return remaining.subjects().stream().allMatch(subject ->
        String.valueOf(subject.contentToken()).equals(reviewedSubjects.get(subject.key())));
  }

  /** @param allowEmpty return {@code null} instead of failing when nothing deletable remains */
  private Plan plan(String repositoryName, String path, boolean allowEmpty) {
    RepositoryRecord repository = repositories.findByName(repositoryName)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Repository not found"));
    // Docker proxies cache whole images locally; deleting them only forces a fresh upstream pull.
    boolean dockerProxy = repository.format() == RepositoryFormat.DOCKER
        && repository.type() == RepositoryType.PROXY;
    if ((repository.type() != RepositoryType.HOSTED && !dockerProxy)
        || !SUPPORTED.contains(repository.format())) {
      throw badRequest("Directory deletion is unavailable for this repository type or format");
    }
    if (!repository.online()) throw badRequest("Bring the repository online before deleting a directory");
    if (repository.format() == RepositoryFormat.DOCKER) {
      return dockerPlan(repository, repositoryName, path, allowEmpty);
    }
    String treePath = repository.format() == RepositoryFormat.PYPI ? "packages/" + path : path;
    var root = nodes.findNode(repository.id(), treePath)
        .filter(node -> node.hasChildren() && node.hasAssetSubtree())
        .orElse(null);
    if (root == null) {
      if (allowEmpty) return null;
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Directory not found");
    }
    List<DeletionNode> selected = new ArrayList<>();
    if (root.assetId() != null) selected.add(new DeletionNode(root.id(), root.path(), root.assetId()));
    List<Long> parents = List.of(root.id());
    Set<Long> visited = new HashSet<>(parents);
    int nodeCount = 1;
    while (!parents.isEmpty()) {
      List<Long> next = new ArrayList<>();
      for (int offset = 0; offset < parents.size(); offset += PARENT_BATCH) {
        List<DeletionNode> children = nodes.listDeletionChildren(repository.id(),
            parents.subList(offset, Math.min(parents.size(), offset + PARENT_BATCH)), maxNodes - nodeCount + 1);
        nodeCount += children.size();
        if (nodeCount > maxNodes) throw tooLarge();
        for (DeletionNode child : children) {
          if (!child.path().startsWith(treePath + "/") || !visited.add(child.id())) throw stale();
          if (child.assetId() != null) selected.add(child);
          next.add(child.id());
        }
        if (selected.size() > maxAssets) throw tooLarge();
      }
      parents = next;
    }
    Map<Long, String> paths = new LinkedHashMap<>();
    selected.forEach(node -> paths.put(node.assetId(), node.path()));
    Map<Long, AssetRecord> loaded = new LinkedHashMap<>(assets.findAssetsByIds(paths.keySet()));
    if (loaded.size() != paths.size() || loaded.values().stream()
        .anyMatch(asset -> asset.repositoryId() != repository.id())) throw stale();
    // Tarball asset id -> its package's packument row.
    Map<Long, AssetRecord> packuments = Map.of();
    if (repository.format() == RepositoryFormat.NPM) {
      // A tarball subdirectory does not contain its packument. The npm adapter rewrites
      // that shared row, so it must participate in the token and transaction locks too.
      Set<String> packagePaths = new HashSet<>();
      for (AssetRecord asset : loaded.values()) {
        int separator = asset.path().indexOf("/-/");
        if (separator > 0) packagePaths.add(asset.path().substring(0, separator));
      }
      Map<String, AssetRecord> roots = assets.findAssetsByPaths(repository.id(), packagePaths);
      for (String packagePath : packagePaths) {
        AssetRecord rootAsset = roots.get(packagePath);
        if (rootAsset == null || !"package-root".equals(rootAsset.kind())
            || rootAsset.repositoryId() != repository.id() || rootAsset.componentId() != null) {
          throw badRequest("Package metadata is unavailable; repair the npm package before deleting this directory");
        }
        paths.put(rootAsset.id(), packagePath);
        loaded.put(rootAsset.id(), rootAsset);
      }
      packuments = new HashMap<>();
      for (AssetRecord asset : List.copyOf(loaded.values())) {
        int separator = asset.path().indexOf("/-/");
        if (separator > 0) packuments.put(asset.id(), roots.get(asset.path().substring(0, separator)));
      }
      if (paths.size() > maxAssets) throw tooLarge();
    }
    List<AssetRecord> rows = loaded.values().stream().sorted(Comparator.comparing(AssetRecord::id)).toList();
    List<AssetRecord> direct = new ArrayList<>();
    List<Subject> packages = new ArrayList<>();
    Set<Long> deletingIds = new HashSet<>();
    boolean directFormat = repository.format() == RepositoryFormat.RAW
        || repository.format() == RepositoryFormat.MAVEN2 || repository.format() == RepositoryFormat.YUM;
    if (directFormat) {
      direct.addAll(rows);
      rows.forEach(row -> deletingIds.add(row.id()));
    } else {
      Map<Long, List<Long>> selectedByComponent = new LinkedHashMap<>();
      for (AssetRecord row : rows) {
        if (row.componentId() != null) {
          selectedByComponent.computeIfAbsent(row.componentId(), ignored -> new ArrayList<>()).add(row.id());
        }
      }
      Set<Long> handledComponents = new HashSet<>();
      for (AssetRecord row : rows) {
        String kind = row.componentId() == null ? "ASSET" : "COMPONENT";
        long id = row.componentId() == null ? row.id() : row.componentId();
        if (row.componentId() != null && !handledComponents.add(id)) continue;
        if (row.componentId() != null && assets.hasComponentAssetsOutside(id, selectedByComponent.get(id))) {
          throw badRequest("This directory contains only part of a package; select its parent directory");
        }
        subjects.resolve(repository, kind, id, row.path()).ifPresent(subject -> {
          if (!paths.keySet().containsAll(subject.assetIds())) {
            throw badRequest("This directory contains only part of a package; select its parent directory");
          }
          packages.add(subject);
          deletingIds.addAll(subject.assetIds());
        });
      }
      for (AssetRecord row : rows) {
        if (!deletingIds.contains(row.id()) && !isGeneratedMetadata(row)) {
          throw badRequest("This directory contains an unsupported package identity; delete it individually");
        }
      }
    }
    if (deletingIds.isEmpty()) {
      if (allowEmpty) return null;
      throw badRequest("This directory contains only generated metadata; select a package directory");
    }
    packages.sort(Comparator.comparing(Subject::kind).thenComparing(Subject::familyKey,
        Comparator.nullsFirst(Comparator.naturalOrder())).thenComparingLong(Subject::identityId));
    List<Item> allItems = rows.stream().map(row -> new Item(
        publicPath(repository.format(), paths.get(row.id())), row.size() == null ? 0 : row.size(),
        deletingIds.contains(row.id()) ? "DELETE" : "PROTOCOL_METADATA"))
        .sorted(Comparator.comparing(Item::path)).toList();
    long componentCount = rows.stream().filter(row -> deletingIds.contains(row.id()))
        .map(AssetRecord::componentId).filter(Objects::nonNull).distinct().count();
    long bytes = allItems.stream().filter(item -> item.action().equals("DELETE")).mapToLong(Item::size).sum();
    Fingerprint full = new Fingerprint();
    Fingerprint content = new Fingerprint();
    for (Fingerprint fingerprint : List.of(full, content)) {
      fingerprint.append(repository.id(), repository.name(), repository.format(), repository.type(),
          repository.online(), repository.writePolicy(), path);
    }
    content.append("continuation");
    for (AssetRecord row : rows) {
      full.append(paths.get(row.id()), assetFingerprint(row));
      if (!isRegenerable(row)) content.append(paths.get(row.id()), assetFingerprint(row));
    }
    for (Subject subject : packages) {
      full.append(subject.key(), subject.contentToken());
      content.append(subject.key(), subject.contentToken());
    }
    Set<Long> subjectIds = new HashSet<>();
    packages.forEach(subject -> subjectIds.addAll(subject.assetIds()));
    Set<Long> packumentIds = new HashSet<>();
    packuments.values().forEach(packument -> packumentIds.add(packument.id()));
    Set<Long> directIds = new HashSet<>();
    direct.forEach(row -> directIds.add(row.id()));
    List<AssetRecord> fence = rows.stream().filter(row -> !subjectIds.contains(row.id())
        && !packumentIds.contains(row.id()) && !directIds.contains(row.id())).toList();
    List<Group> groups = groups(path, allItems);
    int batchCount = batches(new Plan(repository, rows, paths, direct, packages, fence, packuments,
        null, null)).size();
    Preview preview = new Preview(repositoryName, path, formatName(repository), componentCount,
        deletingIds.size(), 0, bytes, rows.size() - deletingIds.size(), maxAssets, full.hex(),
        allItems.size() > PREVIEW_ITEMS ? allItems.subList(0, PREVIEW_ITEMS) : allItems, allItems.size(),
        groups.size() > PREVIEW_GROUPS ? groups.subList(0, PREVIEW_GROUPS) : groups, groups.size(),
        BATCH_ASSETS, batchCount);
    return new Plan(repository, rows, Map.copyOf(paths), List.copyOf(direct), List.copyOf(packages),
        fence, Map.copyOf(packuments), preview, content.hex());
  }

  /**
   * Docker Browse is projected from manifest and tag rows rather than Browse nodes. A namespace or
   * image folder selects every image at or below it; an {@code <image>/manifests} folder selects
   * exactly that image, matching what Browse lists beneath each node. Every live manifest is a
   * subject, including untagged multi-architecture children and manifests whose digest reference
   * is hidden, so no tag survives pointing at a deleted body. Referrers and indexes go first so
   * that an interrupted run never leaves an index whose platform manifests are already gone.
   */
  private Plan dockerPlan(RepositoryRecord repository, String repositoryName, String path, boolean allowEmpty) {
    if (docker == null) throw badRequest("Docker directory deletion is unavailable");
    String base = path.endsWith(MANIFESTS) ? path.substring(0, path.length() - MANIFESTS.length()) : path;
    List<String> listed = docker.listBrowseImages(repository.id(), base).stream()
        .map(DockerRegistryDao.BrowseImageRow::imageName).distinct().sorted().toList();
    List<String> images = !base.equals(path) && listed.contains(base) ? List.of(base)
        : listed.stream().filter(image -> image.equals(path) || image.startsWith(path + "/")).toList();
    if (images.size() > maxAssets) throw dockerTooLarge();
    List<DockerManifestRecord> manifests = new ArrayList<>();
    for (String image : images) {
      manifests.addAll(docker.listLiveManifests(repository.id(), image, maxAssets - manifests.size() + 1));
      if (manifests.size() > maxAssets) throw dockerTooLarge();
    }
    if (manifests.isEmpty()) {
      if (allowEmpty) return null;
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Directory not found");
    }
    Map<Long, List<DockerTagRecord>> tags = new HashMap<>();
    List<Long> manifestIds = manifests.stream().map(DockerManifestRecord::id).toList();
    for (int offset = 0; offset < manifestIds.size(); offset += BATCH_ASSETS) {
      tags.putAll(docker.listTagsForManifests(
          manifestIds.subList(offset, Math.min(manifestIds.size(), offset + BATCH_ASSETS))));
    }
    manifests.sort(Comparator.comparing(DockerManifestRecord::imageName)
        .thenComparingInt(BrowseDirectoryDeletionService::dockerDeletionRank)
        .thenComparing(DockerManifestRecord::id));
    List<Subject> selected = new ArrayList<>();
    List<Item> allItems = new ArrayList<>();
    Map<String, long[]> perImage = new TreeMap<>();
    int tagCount = 0;
    Fingerprint full = new Fingerprint();
    Fingerprint content = new Fingerprint();
    for (Fingerprint fingerprint : List.of(full, content)) {
      fingerprint.append(repository.id(), repository.name(), repository.format(), repository.type(),
          repository.online(), repository.writePolicy(), path);
    }
    content.append("continuation");
    for (DockerManifestRecord manifest : manifests) {
      List<DockerTagRecord> manifestTags = tags.getOrDefault(manifest.id(), List.of());
      String reference = manifest.imageName() + "@" + manifest.digest();
      String key = "docker-manifest:" + reference;
      String token = dockerToken(manifest, manifestTags);
      long size = Math.max(0, manifest.size());
      selected.add(new Subject(manifest.assetId(), DOCKER_MANIFEST, key, PersistenceHashes.sha256(key),
          manifest.imageName(), manifest.imageName(), reference, manifest.digest(), reference,
          null, manifest.updatedAt(), 1, size, List.of(manifest.assetId()), token, 0));
      full.append(key, token);
      content.append(key, token);
      String folder = manifest.imageName() + MANIFESTS + "/";
      allItems.add(new Item(folder + manifest.digest(), size, "DELETE"));
      manifestTags.forEach(tag -> allItems.add(new Item(folder + tag.tag(), size, "TAG")));
      tagCount += manifestTags.size();
      long[] total = perImage.computeIfAbsent(manifest.imageName(), ignored -> new long[3]);
      total[0]++;
      total[1] += manifestTags.size();
      total[2] += size;
    }
    allItems.sort(Comparator.comparing(Item::path));
    List<Group> groups = new ArrayList<>();
    perImage.forEach((image, total) ->
        groups.add(new Group(image, true, (int) total[0], 0, (int) total[1], total[2])));
    Plan draft = new Plan(repository, List.of(), Map.of(), List.of(), List.copyOf(selected), List.of(),
        Map.of(), null, null);
    Preview preview = new Preview(repositoryName, path, formatName(repository), images.size(),
        manifests.size(), tagCount, selected.stream().mapToLong(Subject::estimatedBytes).sum(), 0,
        maxAssets, full.hex(),
        allItems.size() > PREVIEW_ITEMS ? allItems.subList(0, PREVIEW_ITEMS) : allItems, allItems.size(),
        groups.size() > PREVIEW_GROUPS ? groups.subList(0, PREVIEW_GROUPS) : groups, groups.size(),
        BATCH_ASSETS, batches(draft).size());
    return new Plan(repository, List.of(), Map.of(), List.of(), List.copyOf(selected), List.of(),
        Map.of(), preview, content.hex());
  }

  /** Referrers (signatures, SBOMs) first, then indexes, then the platform manifests they list. */
  private static int dockerDeletionRank(DockerManifestRecord manifest) {
    if (manifest.subjectDigest() != null && !manifest.subjectDigest().isBlank()) return 0;
    String type = manifest.mediaType() == null ? "" : manifest.mediaType();
    return type.contains("manifest.list") || type.contains("image.index") ? 1 : 2;
  }

  private static String dockerToken(DockerManifestRecord manifest, List<DockerTagRecord> tags) {
    Fingerprint token = new Fingerprint();
    token.append(manifest.id(), manifest.imageName(), manifest.digest(), manifest.assetId(),
        manifest.mediaType(), manifest.size(), manifest.hasDigestReference(),
        manifest.updatedAt() == null ? 0 : manifest.updatedAt().toEpochMilli());
    tags.stream().sorted(Comparator.comparing(DockerTagRecord::tag)).forEach(tag -> token.append(
        "tag", tag.tag(), tag.manifestDigest(), tag.updatedAt() == null ? 0 : tag.updatedAt().toEpochMilli()));
    return token.hex();
  }

  private static String formatName(RepositoryRecord repository) {
    return repository.format().name().toLowerCase(java.util.Locale.ROOT);
  }

  /** Summarises the immediate children of the reviewed directory, e.g. each version folder. */
  private static List<Group> groups(String path, List<Item> items) {
    Map<String, long[]> totals = new TreeMap<>();
    String prefix = path + "/";
    for (Item item : items) {
      String rest = item.path().startsWith(prefix) ? item.path().substring(prefix.length()) : "";
      int slash = rest.indexOf('/');
      String key = slash > 0 ? rest.substring(0, slash + 1) : "";
      long[] total = totals.computeIfAbsent(key, ignored -> new long[3]);
      if (item.action().equals("DELETE")) {
        total[0]++;
        total[2] += item.size();
      } else {
        total[1]++;
      }
    }
    List<Group> groups = new ArrayList<>();
    totals.forEach((name, total) -> {
      if (!name.isEmpty()) groups.add(new Group(name, true, (int) total[0], (int) total[1], 0, total[2]));
    });
    long[] files = totals.get("");
    if (files != null) groups.add(new Group("", false, (int) files[0], (int) files[1], 0, files[2]));
    return groups;
  }

  private <T> T read(Supplier<T> action) {
    return readTransaction == null ? action.get() : readTransaction.execute(status -> action.get());
  }

  private <T> T write(Supplier<T> action) {
    if (batchTransaction == null) return action.get();
    Supplier<T> transaction = () -> batchTransaction.execute(status -> action.get());
    return transactionRetry == null ? transaction.get()
        : transactionRetry.retryTransaction("browse-directory-delete", transaction);
  }

  private static boolean isGeneratedMetadata(AssetRecord row) {
    return switch (row.format()) {
      case NPM -> "package-root".equals(row.kind());
      case PYPI -> row.path().startsWith("simple/");
      case NUGET -> row.path().endsWith("/index.json") || row.path().startsWith("registration/");
      case RUBYGEMS -> !row.path().endsWith(".gem");
      default -> false;
    };
  }

  /** Rows a protocol may rewrite on its own while the reviewed content is being deleted. */
  private static boolean isRegenerable(AssetRecord row) {
    if (row.format() == RepositoryFormat.MAVEN2) {
      String name = row.path().substring(row.path().lastIndexOf('/') + 1);
      return name.startsWith("maven-metadata.xml");
    }
    if (row.format() == RepositoryFormat.YUM) {
      // Only repodata the server generated itself. Deleting packages queues an index rebuild
      // that replaces these hash-named files; uploaded repodata stays held to the preview.
      return (row.path().startsWith("repodata/") || row.path().contains("/repodata/"))
          && row.attributes() != null
          && Boolean.TRUE.equals(row.attributes().get(YumMetadataCleanup.GENERATED_ATTRIBUTE));
    }
    return isGeneratedMetadata(row);
  }

  private static String publicPath(RepositoryFormat format, String path) {
    return format == RepositoryFormat.PYPI && path.startsWith("packages/")
        ? path.substring("packages/".length()) : path;
  }

  private static String requirePath(String path) {
    if (path == null || path.isBlank() || path.length() > 2048 || !path.equals(path.trim())
        || path.startsWith("/") || path.endsWith("/") || path.contains("\\")
        || path.codePoints().anyMatch(Character::isISOControl)) {
      throw badRequest("Select a non-root directory using its exact Browse path");
    }
    for (String part : path.split("/", -1)) {
      if (part.isEmpty() || part.equals(".") || part.equals("..")) throw badRequest("Invalid directory path");
    }
    return path;
  }

  private static String assetFingerprint(AssetRecord asset) {
    StringBuilder value = new StringBuilder();
    for (Object part : new Object[] {asset.id(), asset.repositoryId(), asset.componentId(), asset.assetBlobId(),
        asset.path(), asset.kind(), asset.contentType(), asset.size(), asset.lastUpdatedAt()}) {
      String text = String.valueOf(part);
      value.append(text.length()).append(':').append(text);
    }
    return value.toString();
  }

  private ResponseStatusException tooLarge() {
    return badRequest(String.format(
        "Directory is too large for one review (%,d files or %,d tree nodes). Select a smaller directory",
        maxAssets, maxNodes));
  }

  private ResponseStatusException dockerTooLarge() {
    return badRequest(String.format(
        "Selection is too large for one review (%,d manifests). Select fewer images", maxAssets));
  }

  private static ResponseStatusException stale() {
    return new ResponseStatusException(HttpStatus.CONFLICT,
        "Directory contents changed. Review a new preview before deleting");
  }

  private static ResponseStatusException badRequest(String message) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
  }

  /** Length-prefixed streaming SHA-256, so large reviews do not build one huge string. */
  private static final class Fingerprint {
    private final MessageDigest digest;

    Fingerprint() {
      try {
        digest = MessageDigest.getInstance("SHA-256");
      } catch (NoSuchAlgorithmException e) {
        throw new IllegalStateException("SHA-256 is not available", e);
      }
    }

    void append(Object... values) {
      for (Object value : values) {
        byte[] bytes = String.valueOf(value).getBytes(StandardCharsets.UTF_8);
        digest.update((bytes.length + ":").getBytes(StandardCharsets.US_ASCII));
        digest.update(bytes);
      }
    }

    String hex() {
      return HexFormat.of().formatHex(digest.digest());
    }
  }

  private record Batch(List<Subject> subjects, List<AssetRecord> direct) {}
  private record Plan(RepositoryRecord repository, List<AssetRecord> rows, Map<Long, String> paths,
                      List<AssetRecord> directAssets, List<Subject> subjects, List<AssetRecord> fenceAssets,
                      Map<Long, AssetRecord> packuments, Preview preview, String continuationToken) {}
  public record Command(String path, String confirmationPath, String selectionToken) {}
  public record Item(String path, long size, String action) {}
  /**
   * One immediate child directory (name ends with '/') or, with an empty name, the loose files.
   * For Docker, one image: {@code assetCount} manifests and {@code tagCount} tags.
   */
  public record Group(String name, boolean directory, int assetCount, int metadataAssetCount,
                      int tagCount, long estimatedBytes) {}
  /** For Docker, {@code componentCount} counts images and {@code assetCount} counts manifests. */
  public record Preview(String repository, String path, String format, long componentCount, int assetCount,
                        int tagCount, long estimatedBytes, int metadataAssetCount, int maxAssets,
                        String selectionToken, List<Item> items, int itemCount,
                        List<Group> groups, int groupCount, int batchSize, int batchCount) {}
  /**
   * @param complete every reviewed batch ran; files added after the review may remain
   * @param continuationToken present only while the remaining content is still the reviewed content
   */
  public record Result(String repository, String path, int deletedAssets, boolean complete,
                       int remainingAssets, String continuationToken) {}
}
