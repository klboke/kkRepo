package com.github.klboke.kkrepo.server.apt;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.WritePolicy;
import com.github.klboke.kkrepo.persistence.jdbc.api.AptRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.protocol.apt.AptMediaTypes;
import com.github.klboke.kkrepo.protocol.apt.AptPackageControl;
import com.github.klboke.kkrepo.protocol.apt.AptPath;
import com.github.klboke.kkrepo.protocol.apt.AptPathParser;
import com.github.klboke.kkrepo.server.coordination.FencedLeaseManager;
import com.github.klboke.kkrepo.server.raw.RawProxyService;
import com.github.klboke.kkrepo.server.runtime.PackageRepository;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryValidationException;
import com.github.klboke.kkrepo.server.runtime.proxy.RemoteUrlBuilder;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Service;

/** Hosted and proxy APT repository behavior with atomically published signed snapshots. */
@Service
public class AptService implements PackageRepository {
  private final AptRegistryDao registry;
  private final AptPublishedSnapshotCache publishedSnapshots;
  private final AptRepositorySettings repositorySettings;
  private final AptDebPackageInspector inspector;
  private final AptComponentFactory components;
  private final AptAssetSupport assets;
  private final AptMetadataBuilder metadataBuilder;
  private final AptSigningService signing;
  private final AptLeaseManager leases;
  private final RawProxyService proxy;
  private final AptProxyProjectionService proxyProjection;
  private final AptPathParser paths = new AptPathParser();

  AptService(
      AptRegistryDao registry,
      AptPublishedSnapshotCache publishedSnapshots,
      AptRepositorySettings repositorySettings,
      AptDebPackageInspector inspector,
      AptComponentFactory components,
      AptAssetSupport assets,
      AptMetadataBuilder metadataBuilder,
      AptSigningService signing,
      AptLeaseManager leases,
      RawProxyService proxy,
      AptProxyProjectionService proxyProjection) {
    this.registry = registry;
    this.publishedSnapshots = publishedSnapshots;
    this.repositorySettings = repositorySettings;
    this.inspector = inspector;
    this.components = components;
    this.assets = assets;
    this.metadataBuilder = metadataBuilder;
    this.signing = signing;
    this.leases = leases;
    this.proxy = proxy;
    this.proxyProjection = proxyProjection;
  }

  @Override
  public RepositoryResponse get(RepositoryRuntime runtime, String rawPath, boolean headOnly) {
    requireApt(runtime);
    AptRepositorySettings.Settings settings = repositorySettings.get(runtime);
    AptPath path = paths.parse(rawPath, settings.flat());
    if (path.kind() == AptPath.Kind.UNKNOWN || path.kind() == AptPath.Kind.ROOT) {
      throw new RepositoryExceptions.NotFoundException(rawPath == null ? "" : rawPath);
    }
    return runtime.isHosted()
        ? getHosted(runtime, settings, path, headOnly)
        : getProxy(runtime, settings, path, headOnly);
  }
  /** Serves Packages/Release/InRelease from live packages plus staged publications and deletions. */
  RepositoryResponse stagedMetadata(
      RepositoryRuntime runtime,
      AptPath path,
      List<AptRegistryDao.PackageRecord> staged,
      java.util.Set<String> deletedPaths,
      boolean headOnly) {
    StagedMetadataFiles rendered = stagedMetadataFiles(runtime, path, staged, deletedPaths);
    String key = stagedMetadataKey(path, rendered.distribution(), rendered.component());
    byte[] body = key == null ? null : rendered.files().get(key);
    if (body == null) {
      throw new RepositoryExceptions.NotFoundException(path.normalized());
    }
    String contentType = AptMediaTypes.forPath(key);
    return headOnly
        ? RepositoryResponse.noBody(200, body.length, contentType, null, null)
        : RepositoryResponse.ok(
            new ByteArrayInputStream(body), body.length, contentType, null, null);
  }

  /** Repository-relative path of the metadata file a request addresses. */
  static String stagedMetadataKey(AptPath path, String distribution, String component) {
    return switch (path.kind()) {
      case IN_RELEASE -> "dists/" + distribution + "/InRelease";
      case RELEASE -> "dists/" + distribution + "/Release";
      case RELEASE_SIGNATURE -> "dists/" + distribution + "/Release.gpg";
      case PACKAGES -> "dists/" + distribution + "/" + component
          + "/binary-" + path.architecture() + "/" + path.filename();
      default -> null;
    };
  }

  /**
   * Renders every metadata file of one distribution/component scope: Packages (plus compression
   * variants), Release, InRelease and Release.gpg. Staging serves them from one snapshot so a
   * client run does not re-read the registry and re-sign the release once per file.
   */
  StagedMetadataFiles stagedMetadataFiles(
      RepositoryRuntime runtime,
      AptPath path,
      List<AptRegistryDao.PackageRecord> staged,
      java.util.Set<String> deletedPaths) {
    requireHosted(runtime);
    AptRepositorySettings.Settings settings = repositorySettings.get(runtime);
    String distribution = path.distribution() == null
        ? settings.distribution() : path.distribution();
    String component = path.component() == null ? settings.component() : path.component();
    java.util.LinkedHashSet<String> architectures = new java.util.LinkedHashSet<>();
    architectures.addAll(settings.architectures());
    architectures.addAll(registry.listArchitectures(runtime.id(), distribution, component));
    staged.forEach(record -> architectures.add(record.architecture()));
    // A staged replacement supersedes the live package published under the same path.
    java.util.Set<String> hidden = new java.util.HashSet<>();
    if (deletedPaths != null) hidden.addAll(deletedPaths);
    staged.forEach(record -> hidden.add(record.path()));
    Map<String, List<AptRegistryDao.PackageRecord>> byArchitecture =
        new java.util.LinkedHashMap<>();
    for (String architecture : architectures) {
      List<AptRegistryDao.PackageRecord> records = new java.util.ArrayList<>(
          registry.listPackages(runtime.id(), distribution, component, architecture));
      records.removeIf(record -> hidden.contains(record.path()));
      staged.stream()
          .filter(record -> architecture.equals(record.architecture()))
          .forEach(records::add);
      byArchitecture.put(architecture, records);
    }
    Map<String, byte[]> files = metadataBuilder.render(
        settings, distribution, component, List.copyOf(architectures),
        signing.active(runtime), Instant.now(), byArchitecture);
    return new StagedMetadataFiles(distribution, component, files);
  }

  /** One rendered distribution/component scope; {@code files} is keyed by repository path. */
  record StagedMetadataFiles(String distribution, String component, Map<String, byte[]> files) {
  }


  @Override
  public RepositoryResponse put(
      RepositoryRuntime runtime,
      String rawPath,
      InputStream body,
      String contentType,
      String actor,
      String ip) {
    requireHosted(runtime);
    AptPath requested = paths.parse(rawPath);
    if (requested.kind() != AptPath.Kind.PACKAGE) {
      throw new RepositoryExceptions.MethodNotAllowed("APT PUT only accepts Debian package paths");
    }
    PublishedPackage published = publishInternal(
        runtime, requested.filename(), body, null, null, actor, ip, requested.normalized());
    return RepositoryResponse.created().withHeader("Location", published.path());
  }

  public PublishedPackage publish(
      RepositoryRuntime runtime,
      String filename,
      InputStream body,
      String distribution,
      String component,
      String actor,
      String ip) {
    return publishInternal(runtime, filename, body, distribution, component, actor, ip, null);
  }

  private PublishedPackage publishInternal(
      RepositoryRuntime runtime,
      String filename,
      InputStream body,
      String distribution,
      String component,
      String actor,
      String ip,
      String expectedPath) {
    requireHosted(runtime);
    AptRepositorySettings.Settings settings = repositorySettings.get(runtime);
    String suite = chooseConfigured("distribution", distribution, settings.distribution());
    String section = chooseConfigured("component", component, settings.component());
    try (AptDebPackageInspector.InspectedPackage inspected = inspector.inspect(body, filename)) {
      return publishInspected(
          runtime, settings, inspected, suite, section, actor, ip, expectedPath);
    }
  }

  PublishedPackage restoreHostedPackageForMigration(
      RepositoryRuntime runtime,
      AptDebPackageInspector.InspectedPackage inspected,
      String distribution,
      String component,
      String actor,
      String ip,
      String expectedPath) {
    requireHosted(runtime);
    AptRepositorySettings.Settings settings = repositorySettings.get(runtime);
    String suite = chooseConfigured("distribution", distribution, settings.distribution());
    String section = chooseConfigured("component", component, settings.component());
    // savePackage marks the suite dirty. Migration deliberately leaves that state unpublished
    // until an administrator imports the source signing key and requests an explicit rebuild.
    return publishInspected(
        runtime, settings, inspected, suite, section, actor, ip, expectedPath);
  }

  private PublishedPackage publishInspected(
      RepositoryRuntime runtime,
      AptRepositorySettings.Settings settings,
      AptDebPackageInspector.InspectedPackage inspected,
      String suite,
      String section,
      String actor,
      String ip,
      String expectedPath) {
    AptPackageControl control = inspected.control();
    if (!"all".equals(control.architecture())
        && !settings.architectures().contains(control.architecture())) {
      throw new RepositoryExceptions.BadRequestException(
          "APT package architecture is not enabled: " + control.architecture());
    }
    String poolPath = poolPath(control, inspected.filename());
    if (expectedPath != null && !poolPath.equals(expectedPath)) {
      throw new RepositoryExceptions.BadRequestException(
          "APT package must be uploaded at its canonical path: " + poolPath);
    }
    String coordinateLease = coordinateLease(runtime, suite, section, control);
    try (FencedLeaseManager.Lease lease = leases.acquire(coordinateLease)) {
      lease.assertHeld();
      Optional<AptRegistryDao.PackageRecord> existing = registry.findPackage(
          runtime.id(), suite, section, control.packageName(), control.version(),
          control.architecture());
      enforceWritePolicy(runtime, existing.isPresent());
      existing.filter(row -> row.path().equals(poolPath))
          .filter(row -> !row.sha256().equalsIgnoreCase(inspected.sha256()))
          .ifPresent(row -> {
            throw new RepositoryExceptions.WritePolicyDenied(
                "APT package paths are immutable; upload a new filename or version");
          });
      registry.findPackageByPath(runtime.id(), poolPath).ifPresent(row -> {
        if (!sameCoordinate(row, suite, section, control)) {
          throw new RepositoryExceptions.WritePolicyDenied(
              "APT package path is already bound to another coordinate: " + poolPath);
        }
      });
      Instant now = Instant.now();
      ComponentRecord projected = components.component(
          runtime, suite, section, control, inspected.filename(), poolPath, now);
      LinkedHashMap<String, Object> attributes = new LinkedHashMap<>();
      attributes.put("aptDistribution", suite);
      attributes.put("aptComponent", section);
      attributes.put("aptArchitecture", control.architecture());
      attributes.put("aptPackage", control.packageName());
      attributes.put("aptVersion", control.version());
      attributes.put("aptMd5", inspected.md5());
      attributes.put("aptSha1", inspected.sha1());
      attributes.put("aptSha256", inspected.sha256());
      attributes.put("aptSize", inspected.size());
      AssetRecord asset = assets.storePackage(
          runtime,
          poolPath,
          components.browsePath(suite, section, control, inspected.filename()),
          inspected.file(),
          Map.copyOf(attributes),
          actor,
          ip,
          projected);
      lease.assertHeld();
      AptRegistryDao.PackageRecord stored = registry.savePackage(new AptRegistryDao.PackageRecord(
          null,
          runtime.id(),
          suite,
          section,
          control.architecture(),
          control.packageName(),
          control.version(),
          sourcePackage(control),
          inspected.filename(),
          poolPath,
          objectFields(control.fields()),
          inspected.md5(),
          inspected.sha1(),
          inspected.sha256(),
          inspected.size(),
          asset.id(),
          asset.componentId(),
          AptRegistryDao.SOURCE_HOSTED,
          0,
          now,
          existing.map(AptRegistryDao.PackageRecord::createdAt).orElse(now),
          now));
      existing.filter(row -> row.assetId() != null)
          .filter(row -> !row.assetId().equals(stored.assetId()))
          .ifPresent(row -> assets.retirePackageProjection(row.assetId()));
      lease.assertHeld();
      // savePackage already advanced durable desired_revision. The publication worker debounces
      // concurrent writes and serves the previous coherent snapshot until the replacement is
      // atomically visible. Validation and canonical identity are final before this method returns.
      return new PublishedPackage(
          stored.path(), stored.packageName(), stored.version(), stored.architecture(),
          stored.sha256(), stored.size());
    }
  }

  @Override
  public RepositoryResponse delete(
      RepositoryRuntime runtime, String rawPath, String reason, boolean enforcePolicy) {
    requireHosted(runtime);
    if (enforcePolicy && !WritePolicy.parse(runtime.writePolicy()).checkDeleteAllowed()) {
      throw new RepositoryExceptions.WritePolicyDenied("Repository write policy forbids deletion");
    }
    AptPath path = paths.parse(rawPath);
    if (path.kind() != AptPath.Kind.PACKAGE) {
      throw new RepositoryExceptions.MethodNotAllowed("Only APT package assets can be deleted");
    }
    AptRegistryDao.PackageRecord existing = registry.findPackageByPath(runtime.id(), path.normalized())
        .orElseThrow(() -> new RepositoryExceptions.NotFoundException(path.normalized()));
    AptRegistryDao.PackageRecord removed = deletePackageRecord(runtime, existing, reason)
        .orElseThrow(() -> new RepositoryExceptions.NotFoundException(path.normalized()));
    // Deletion remains synchronous: the current signed index must stop advertising a package
    // before the administrative operation succeeds.
    publishPending(runtime, repositorySettings.get(runtime), removed.distribution());
    return RepositoryResponse.noBody(204);
  }

  /** Deletes every architecture bound to each cleanup component and publishes each suite once. */
  public List<Integer> deleteComponentsForCleanup(
      RepositoryRuntime runtime, List<Long> componentIds, String reason) {
    requireHosted(runtime);
    if (componentIds == null || componentIds.isEmpty()) return List.of();
    ArrayList<Integer> counts = new ArrayList<>(componentIds.size());
    LinkedHashSet<String> changedDistributions = new LinkedHashSet<>();
    for (Long componentId : componentIds) {
      if (componentId == null || componentId <= 0) {
        counts.add(0);
        continue;
      }
      int deleted = 0;
      LinkedHashSet<String> paths = new LinkedHashSet<>();
      assets.listAssetsByComponent(componentId).stream()
          .filter(asset -> asset.repositoryId() == runtime.id())
          .filter(asset -> asset.format() == RepositoryFormat.APT)
          .map(AssetRecord::path)
          .forEach(paths::add);
      for (String packagePath : paths) {
        Optional<AptRegistryDao.PackageRecord> existing =
            registry.findPackageByPath(runtime.id(), packagePath);
        if (existing.isEmpty()) continue;
        Optional<AptRegistryDao.PackageRecord> removed = deletePackageRecord(
            runtime, existing.orElseThrow(), reason);
        if (removed.isPresent()) {
          deleted++;
          changedDistributions.add(removed.orElseThrow().distribution());
        }
      }
      counts.add(deleted);
    }
    AptRepositorySettings.Settings settings = repositorySettings.get(runtime);
    for (String distribution : changedDistributions) {
      publishPending(runtime, settings, distribution);
    }
    return List.copyOf(counts);
  }

  public RepositoryResponse publicKey(RepositoryRuntime runtime, boolean headOnly) {
    AptSigningService.SigningMaterial key = signing.active(runtime);
    List<AptRegistryDao.SigningKey> retained = registry.listSigningKeys(runtime.id(), 2);
    StringBuilder armor = new StringBuilder();
    for (AptRegistryDao.SigningKey row : retained) {
      if (!row.publicKey().isBlank()) {
        if (!armor.isEmpty() && armor.charAt(armor.length() - 1) != '\n') armor.append('\n');
        armor.append(row.publicKey());
      }
    }
    if (armor.isEmpty()) armor.append(key.publicArmor());
    byte[] bytes = armor.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    String etag = '"' + sha256(bytes) + '"';
    return RepositoryResponse.bytes(200, bytes, AptMediaTypes.PGP_KEYS, etag, null, headOnly);
  }

  public AptRegistryDao.SigningKey rotateKey(
      RepositoryRuntime runtime, String privateKeyArmor, String passphrase) {
    requireApt(runtime);
    AptRegistryDao.SigningKey key = signing.rotate(runtime, privateKeyArmor, passphrase);
    republishForKeyRotation(runtime);
    return key;
  }

  public AptRegistryDao.SigningKey rotateGeneratedKey(RepositoryRuntime runtime) {
    requireApt(runtime);
    AptRegistryDao.SigningKey key = signing.rotateGenerated(runtime);
    republishForKeyRotation(runtime);
    return key;
  }

  private void republishForKeyRotation(RepositoryRuntime runtime) {
    AptRepositorySettings.Settings settings = repositorySettings.get(runtime);
    if (runtime.isHosted() || settings.resign()) {
      for (String distribution : registry.listDistributions(runtime.id())) {
        registry.markSuiteDirty(runtime.id(), distribution, Instant.now());
        publishPending(runtime, settings, distribution);
      }
    }
  }

  public void rebuild(RepositoryRuntime runtime, String distribution) {
    requireApt(runtime);
    AptRepositorySettings.Settings settings = repositorySettings.get(runtime);
    String suite = distribution == null || distribution.isBlank()
        ? settings.distribution() : distribution.trim();
    if (runtime.isHosted() && !AptPathParser.isSafeName(settings.distribution())) {
      throw new RepositoryValidationException(
          "Configure a named distribution on the hosted repository before rebuilding APT metadata");
    }
    if (!AptPathParser.isSafeName(suite)) {
      throw new RepositoryValidationException(
          "Specify a distribution name such as bookworm to rebuild APT metadata");
    }
    registry.markSuiteDirty(runtime.id(), suite, Instant.now());
    publishPending(runtime, settings, suite);
  }

  public Status status(RepositoryRuntime runtime) {
    requireApt(runtime);
    List<SuiteStatus> suites = registry.listSuites(runtime.id()).stream()
        .map(state -> new SuiteStatus(
            state.distribution(), state.desiredRevision(), state.publishedRevision(),
            state.signingKeyRevision(), state.lastPublishedAt(), state.lastError(),
            state.lastErrorAt()))
        .toList();
    KeyStatus key = registry.findActiveSigningKey(runtime.id())
        .map(row -> new KeyStatus(
            row.revision(), row.keyId(), row.fingerprint(), row.createdAt()))
        .orElse(null);
    List<ProxyStatus> proxies = registry.listProxyDistributions(runtime.id()).stream()
        .map(row -> new ProxyStatus(
            row.distribution(), row.releaseIdentity(), row.indices().size(),
            row.signatureVerified(), row.observedAt()))
        .toList();
    return new Status(suites, key, proxies);
  }

  private RepositoryResponse getHosted(
      RepositoryRuntime runtime,
      AptRepositorySettings.Settings settings,
      AptPath path,
      boolean headOnly) {
    if (path.kind() == AptPath.Kind.PUBLIC_KEY) return publicKey(runtime, headOnly);
    if (path.kind() == AptPath.Kind.PACKAGE) {
      return assets.serve(runtime, path.normalized(), headOnly)
          .withHeader("Cache-Control", "public, max-age=31536000, immutable");
    }
    if (!AptPathParser.isSafeName(settings.distribution())) {
      throw new RepositoryExceptions.NotFoundException(path.normalized());
    }
    enforceDistribution(settings, path);
    String distribution = path.distribution() == null ? settings.distribution() : path.distribution();
    Optional<AptRegistryDao.Snapshot> published =
        publishedSnapshots.find(runtime.id(), distribution);
    if (published.isEmpty()) {
      // Repository creation already establishes the suite. Only the no-snapshot slow path may
      // create or dirty it; steady metadata reads serve an immutable, fully signed snapshot and
      // never acquire a MySQL row lock or open a read-only transaction. Concurrent publication
      // keeps the previous coherent snapshot readable until the new fenced revision is visible.
      AptRegistryDao.SuiteState state = registry.findSuite(runtime.id(), distribution)
          .orElseGet(() -> registry.ensureSuite(runtime.id(), distribution, Instant.now()));
      if (state.desiredRevision() == state.publishedRevision()) {
        registry.markSuiteDirty(runtime.id(), distribution, Instant.now());
      }
      publishPending(runtime, settings, distribution);
      published = publishedSnapshots.find(runtime.id(), distribution);
    }
    AptRegistryDao.Snapshot snapshot = published
        .orElseThrow(() -> new RepositoryExceptions.NotFoundException(path.normalized()));
    String hidden = snapshot.manifest().get(path.normalized());
    if (hidden == null && path.kind() == AptPath.Kind.BY_HASH) {
      hidden = registry.listSnapshots(runtime.id(), distribution, 100).stream()
          .map(AptRegistryDao.Snapshot::manifest)
          .map(manifest -> manifest.get(path.normalized()))
          .filter(java.util.Objects::nonNull)
          .findFirst()
          .orElse(null);
    }
    if (hidden == null) throw new RepositoryExceptions.NotFoundException(path.normalized());
    RepositoryResponse response = assets.serve(runtime, hidden, headOnly);
    return response.withHeader(
        "Cache-Control",
        path.kind() == AptPath.Kind.BY_HASH
            ? "public, max-age=31536000, immutable"
            : "public, max-age=0, must-revalidate");
  }

  private RepositoryResponse getProxy(
      RepositoryRuntime runtime,
      AptRepositorySettings.Settings settings,
      AptPath path,
      boolean headOnly) {
    enforceDistribution(settings, path);
    if (settings.resign()) {
      return getResignedProxy(runtime, settings, path, headOnly);
    }
    String remote = RemoteUrlBuilder.repositoryPathString(
        runtime.proxyRemoteUrl(), path.normalized());
    RepositoryResponse response = path.metadata()
        ? proxy.getMetadataFromUrlUnindexed(runtime, path.normalized(), remote, headOnly)
        : proxy.getPinnedAssetFromUrlUnindexed(runtime, path.normalized(), remote, headOnly);
    if (path.kind() == AptPath.Kind.BY_HASH || path.kind() == AptPath.Kind.PACKAGE) {
      response.withHeader("Cache-Control", "public, max-age=31536000, immutable");
    }
    if (!com.github.klboke.kkrepo.server.proxy.ProgressiveProxyService.onCached(response,
        file -> proxyProjection.validateDownloadedPackage(runtime, path.normalized(), file),
        () -> proxyProjection.observePassthrough(runtime, settings, path))) {
      proxyProjection.observePassthrough(runtime, settings, path);
    }
    return response;
  }

  private RepositoryResponse getResignedProxy(
      RepositoryRuntime runtime,
      AptRepositorySettings.Settings settings,
      AptPath path,
      boolean headOnly) {
    if (path.kind() == AptPath.Kind.PUBLIC_KEY) return publicKey(runtime, headOnly);
    if (path.kind() == AptPath.Kind.PACKAGE) {
      AptRegistryDao.PackageRecord projected = registry.findPackageByPath(
              runtime.id(), path.normalized())
          .orElseThrow(() -> new RepositoryExceptions.NotFoundException(path.normalized()));
      Object upstreamField = projected.controlFields().get("Filename");
      String upstreamPath = upstreamField == null
          ? path.normalized() : upstreamField.toString();
      String remote = RemoteUrlBuilder.repositoryPathString(
          runtime.proxyRemoteUrl(), upstreamPath);
      RepositoryResponse response = proxy.getPinnedAssetFromUrlUnindexed(
          runtime, path.normalized(), remote, headOnly);
      if (!com.github.klboke.kkrepo.server.proxy.ProgressiveProxyService.onCached(response,
          file -> proxyProjection.validateDownloadedPackage(runtime, path.normalized(), file),
          () -> proxyProjection.verifyAndBindKnownPackage(runtime, path.normalized()))) {
        proxyProjection.verifyAndBindKnownPackage(runtime, path.normalized());
      }
      return response.withHeader("Cache-Control", "public, max-age=31536000, immutable");
    }
    String distribution = path.distribution() == null ? settings.distribution() : path.distribution();
    AptRegistryDao.ProxyDistribution upstream = registry.findProxyDistribution(
        runtime.id(), distribution).orElse(null);
    int metadataTtlMinutes = runtime.metadataMaxAgeMinutesOrDefault();
    Instant refreshBefore = metadataTtlMinutes > 0
        ? Instant.now().minusSeconds(metadataTtlMinutes * 60L) : Instant.EPOCH;
    if (upstream == null || metadataTtlMinutes == 0
        || (metadataTtlMinutes > 0
            && (upstream.updatedAt() == null || upstream.updatedAt().isBefore(refreshBefore)))) {
      proxyProjection.refreshForResign(runtime, settings, distribution);
      publishPending(runtime, settings, distribution);
    }
    AptRegistryDao.Snapshot snapshot = publishedSnapshots.find(runtime.id(), distribution)
        .orElseGet(() -> {
          proxyProjection.refreshForResign(runtime, settings, distribution);
          publishPending(runtime, settings, distribution);
          return publishedSnapshots.find(runtime.id(), distribution)
              .orElseThrow(() -> new RepositoryExceptions.NotFoundException(
                  "APT re-signing has no verified cached snapshot yet: " + distribution));
        });
    String hidden = snapshot.manifest().get(path.normalized());
    if (hidden == null) throw new RepositoryExceptions.NotFoundException(path.normalized());
    return assets.serve(runtime, hidden, headOnly);
  }

  private void publishPending(
      RepositoryRuntime runtime,
      AptRepositorySettings.Settings settings,
      String distribution) {
    publishPending(runtime, settings, distribution, true);
  }

  boolean publishPendingIfAvailable(RepositoryRuntime runtime, String distribution) {
    requireApt(runtime);
    return publishPending(
        runtime, repositorySettings.get(runtime), distribution, false);
  }

  private boolean publishPending(
      RepositoryRuntime runtime,
      AptRepositorySettings.Settings settings,
      String distribution,
      boolean waitForLease) {
    AptRegistryDao.SuiteState before = registry.findSuite(runtime.id(), distribution)
        .orElseGet(() -> registry.ensureSuite(runtime.id(), distribution, Instant.now()));
    if (before.desiredRevision() == before.publishedRevision()
        && publishedSnapshots.find(runtime.id(), distribution).isPresent()) return true;
    Optional<FencedLeaseManager.Lease> acquired = waitForLease
        ? Optional.of(leases.acquire("apt:publish:" + runtime.id() + ":" + distribution))
        : leases.tryAcquire("apt:publish:" + runtime.id() + ":" + distribution);
    if (acquired.isEmpty()) return false;
    try (FencedLeaseManager.Lease lease = acquired.orElseThrow()) {
      for (int attempt = 0; attempt < 4; attempt++) {
        lease.assertHeld();
        AptRegistryDao.SuiteState state = registry.findSuite(runtime.id(), distribution).orElseThrow();
        if (state.desiredRevision() == state.publishedRevision()
            && publishedSnapshots.find(runtime.id(), distribution).isPresent()) return true;
        try {
          AptSigningService.SigningMaterial key = signing.active(runtime);
          AptMetadataBuilder.BuiltSnapshot built = metadataBuilder.build(
              runtime, settings, state, key);
          lease.assertHeld();
          AptRegistryDao.Snapshot snapshot = new AptRegistryDao.Snapshot(
                  runtime.id(), distribution, state.desiredRevision(),
                  built.signingKeyRevision(), built.manifest(), built.releaseSha256(),
                  built.createdAt());
          boolean published = registry.publishSnapshot(
              snapshot, lease.owner(), lease.fencingToken());
          if (published) {
            publishedSnapshots.published(snapshot);
            return true;
          }
        } catch (RuntimeException error) {
          registry.recordBuildFailure(
              runtime.id(), distribution, state.desiredRevision(), error.getMessage(), Instant.now());
          throw error;
        }
      }
    }
    if (waitForLease) {
      throw new RepositoryExceptions.WritePolicyDenied(
          "APT suite changed repeatedly during publication; retry the request");
    }
    return false;
  }

  private Optional<AptRegistryDao.PackageRecord> deletePackageRecord(
      RepositoryRuntime runtime, AptRegistryDao.PackageRecord existing, String reason) {
    AptPackageControl control = packageControl(existing);
    try (FencedLeaseManager.Lease lease = leases.acquire(
        coordinateLease(runtime, existing.distribution(), existing.component(), control))) {
      lease.assertHeld();
      Optional<AptRegistryDao.PackageRecord> removed = registry.deletePackage(
          runtime.id(), existing.distribution(), existing.component(), existing.packageName(),
          existing.version(), existing.architecture(), reason, Instant.now());
      removed.ifPresent(row -> assets.retirePackageProjection(row.assetId()));
      lease.assertHeld();
      return removed;
    }
  }

  private static String poolPath(AptPackageControl control, String filename) {
    String source = sourcePackage(control);
    String prefix = source.startsWith("lib") && source.length() >= 4
        ? source.substring(0, 4) : source.substring(0, 1);
    return "pool/" + prefix + "/" + source + "/" + filename;
  }

  private static String sourcePackage(AptPackageControl control) {
    return control.sourcePackageName();
  }

  private static Map<String, Object> objectFields(Map<String, String> fields) {
    LinkedHashMap<String, Object> result = new LinkedHashMap<>();
    fields.forEach(result::put);
    return Map.copyOf(result);
  }

  private static AptPackageControl packageControl(AptRegistryDao.PackageRecord record) {
    LinkedHashMap<String, String> fields = new LinkedHashMap<>();
    record.controlFields().forEach((name, value) -> {
      if (value != null) fields.put(name, value.toString());
    });
    return AptPackageControl.from(
        new com.github.klboke.kkrepo.protocol.apt.AptDeb822.Stanza(fields));
  }

  private static boolean sameCoordinate(
      AptRegistryDao.PackageRecord row,
      String distribution,
      String component,
      AptPackageControl control) {
    return row.distribution().equals(distribution)
        && row.component().equals(component)
        && row.packageName().equals(control.packageName())
        && row.version().equals(control.version())
        && row.architecture().equals(control.architecture());
  }

  private static void enforceWritePolicy(RepositoryRuntime runtime, boolean exists) {
    WritePolicy policy = WritePolicy.parse(runtime.writePolicy());
    if (policy == WritePolicy.DENY) {
      throw new RepositoryExceptions.WritePolicyDenied("Repository write policy is DENY");
    }
    if (policy == WritePolicy.ALLOW_ONCE && exists) {
      throw new RepositoryExceptions.WritePolicyDenied("APT package coordinate already exists");
    }
  }

  private static void enforceDistribution(
      AptRepositorySettings.Settings settings, AptPath path) {
    if (settings.enforceDistribution() && path.distribution() != null
        && !path.distribution().equals(settings.distribution())) {
      throw new RepositoryExceptions.NotFoundException(path.normalized());
    }
  }

  private static String chooseConfigured(String field, String requested, String configured) {
    if (!AptPathParser.isSafeName(configured)) {
      throw new RepositoryExceptions.BadRequestException(
          "Configure a valid APT " + field + " on the hosted repository before publishing packages");
    }
    if (requested == null || requested.isBlank()) return configured;
    String value = requested.trim();
    if (!value.equals(configured)) {
      throw new RepositoryExceptions.BadRequestException(
          "APT " + field + " does not match repository configuration: " + configured);
    }
    return value;
  }

  private static String coordinateLease(
      RepositoryRuntime runtime,
      String distribution,
      String component,
      AptPackageControl control) {
    return "apt:coordinate:" + runtime.id() + ":" + HexFormat.of().formatHex(
        PersistenceHashes.sha256(
            distribution, component, control.packageName(), control.version(),
            control.architecture()));
  }

  private static void requireApt(RepositoryRuntime runtime) {
    if (runtime == null || runtime.format() != RepositoryFormat.APT || runtime.isGroup()) {
      throw new RepositoryExceptions.MethodNotAllowed("Repository is not an APT hosted/proxy repository");
    }
  }

  private static void requireHosted(RepositoryRuntime runtime) {
    requireApt(runtime);
    if (!runtime.isHosted()) {
      throw new RepositoryExceptions.MethodNotAllowed("APT upload is only valid on hosted repositories");
    }
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException(error);
    }
  }

  public record PublishedPackage(
      String path,
      String packageName,
      String version,
      String architecture,
      String sha256,
      long size) { }

  public record Status(
      List<SuiteStatus> suites,
      KeyStatus activeKey,
      List<ProxyStatus> proxyDistributions) { }

  public record SuiteStatus(
      String distribution,
      long desiredRevision,
      long publishedRevision,
      int signingKeyRevision,
      Instant lastPublishedAt,
      String lastError,
      Instant lastErrorAt) { }

  public record KeyStatus(
      int revision,
      String keyId,
      String fingerprint,
      Instant createdAt) { }

  public record ProxyStatus(
      String distribution,
      String releaseIdentity,
      int indexCount,
      boolean signatureVerified,
      Instant observedAt) { }
}
