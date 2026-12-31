package com.github.klboke.kkrepo.server.winget;

import static com.github.klboke.kkrepo.protocol.winget.WingetProtocol.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.klboke.kkrepo.cache.LocalCache;
import com.github.klboke.kkrepo.cache.LocalCacheFactory;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BlobReferenceDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.protocol.winget.WingetSearch;
import com.github.klboke.kkrepo.server.blob.BlobReferenceCodec;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.cache.NexusCacheType;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheController;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheInfo;
import com.github.klboke.kkrepo.server.coordination.FencedLeaseManager.Lease;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryReadPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import com.github.klboke.kkrepo.server.blob.BufferedUpload;
import com.github.klboke.kkrepo.protocol.winget.WingetInstaller;
import com.github.klboke.kkrepo.protocol.winget.WingetResource;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** WinGet coordinates on the shared component, asset, Browse and blob storage path. */
@Service
public class WingetAssets {
  private static final String KIND = "winget";
  private static final String REBIND_OWNER = "winget-rebind";
  private final ComponentDao components;
  private final AssetDao assets;
  private final BlobReferenceDao blobReferences;
  private final RepositoryDao repositories;
  private final RawHostedService files;
  private final BlobStorageRegistry stores;
  private final RepositoryReadPolicy reads;
  private final NexusLikeCacheController cache;
  private final AssetMetadataCache metadata;

  // Share the bounded component projection, never grants or mutable response trees. A durable
  // revision change retires both positive and empty candidate pages on all replicas.
  record Filter(String revision, WingetSearch.Candidates terms) {}
  private record Candidates(long repository, String after, Filter filter, int limit) {}
  private final LocalCache<Candidates, List<ComponentRecord>> candidates = LocalCacheFactory.standard()
      .<Candidates, List<ComponentRecord>>builder("winget-search-candidates")
      .maximumWeight(16 * 1024 * 1024, WingetAssets::candidateWeight)
      .expireAfterAccess(Duration.ofSeconds(30)).build();

  private static int candidateWeight(Candidates key, List<ComponentRecord> rows) {
    long size = 2048; // Include the query key even on a miss.
    for (var word : key.filter().terms().words()) {
      size += 128L + 2L * word.text().length();
      if (word.qualified() != null) size += 2L * word.qualified().length();
    }
    for (var row : rows) {
      size += 1024;
      for (var value : row.attributes().values()) if (value instanceof String s) size += 2L * s.length();
    }
    return (int) Math.min(Integer.MAX_VALUE, size);
  }

  // Only immutable proxy bytes are reusable. A fresh database read still selects the batch,
  // checks its expiry and authorizes every asset. Parsing afresh isolates all response rewrites.
  private record ManifestKey(long repository, long blob, String batch) {}
  private final LocalCache<ManifestKey, byte[]> manifests = LocalCacheFactory.standard()
      .<ManifestKey, byte[]>builder("winget-manifest-bytes")
      .maximumWeight(16 * 1024 * 1024, (key, data) -> data.length + 256)
      .expireAfterAccess(Duration.ofMinutes(5)).build();

  public WingetAssets(ComponentDao components, AssetDao assets, BlobReferenceDao blobReferences, RepositoryDao repositories,
      RawHostedService files, BlobStorageRegistry stores, RepositoryReadPolicy reads,
      NexusLikeCacheController cache, AssetMetadataCache metadata) {
    this.components = components;
    this.assets = assets;
    this.blobReferences = blobReferences;
    this.repositories = repositories;
    this.files = files;
    this.stores = stores;
    this.reads = reads;
    this.cache = cache;
    this.metadata = metadata;
  }

  String sourceIdentifier(RepositoryRuntime repo) {
    return repositories.findByName(repo.name()).filter(r -> r.id() == repo.id())
        .map(r -> (String) r.attributes().get("sourceIdentifier"))
        .orElseThrow(() -> new Failure(503, "WinGet source identity unavailable"));
  }

  @Transactional(readOnly = true)
  public String generation(RepositoryRuntime repo) {
    String token = cache.currentDurableToken(repo.id(), NexusCacheType.METADATA);
    return repo.isHosted() ? token + ":" + metadata.currentRepositoryVersion(repo.id()) : token;
  }

  private static String path(String id, String version, String file) {
    return version == null ? id + "/package.json" : id + "/" + version + "/" + file;
  }

  private static String identifier(ComponentRecord row) {
    return (String) row.attributes().get("identifier");
  }

  private static String path(ComponentRecord row, String file) {
    return path(identifier(row), row.version(), file);
  }

  private static ObjectNode single(String id, com.fasterxml.jackson.databind.JsonNode version) {
    var doc = object().put("PackageIdentifier", id);
    var versions = doc.putArray("Versions");
    if (version != null) versions.add(version);
    return doc;
  }

  private byte[] put(RepositoryRuntime repo, String id, ObjectNode doc, String version, int position,
      String file, String actor, String ip, Map<String, ?> verification, ComponentRecord existing) {
    var fields = new LinkedHashMap<String, Object>();
    fields.put("identifier", id);
    fields.put("position", position);
    ObjectNode projection = WingetSearch.project(doc);
    if (projection != null) {
      var summary = projection.get("Summary");
      fields.put("publisher", summary.get("Publisher").asText());
      fields.put("packageName", summary.get("PackageName").asText());
      var terms = WingetSearch.terms(projection);
      fields.put("keywords", String.join(" ", terms.values().stream()
          .flatMap(java.util.Collection::stream).distinct().sorted().toList()));
      // Keep searchable fields only. Installer URLs, licenses and localized documents live in the blob.
      if (repo.isHosted()) {
        fields.put("fieldKeywords", WingetSearch.fieldKeywords(terms));
        fields.put("projection", projection.toString());
      }
    }
    String name = key(id);
    var component = new ComponentRecord(null, repo.id(), repo.format(), null, name, version, KIND,
        PersistenceHashes.componentCoordinateHash(null, name, version), fields, Instant.now());
    byte[] content = bytes(doc);
    files.putInternalWithComponent(repo, path(id, version, file), new ByteArrayInputStream(content),
        "application/json", verification, actor, ip, component);
    // The shared upsert only touches last_updated_at on an existing coordinate.
    // Commit Hosted search fields and version order in the same transaction as the manifest.
    if (existing != null && !fields.equals(existing.attributes())) {
      components.updateAttributes(existing.id(), fields, component.lastUpdatedAt());
    }
    return content;
  }

  /** Invoked inside the repository mutation transaction. Preserve untouched versions and their download history. */
  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
  void replace(RepositoryRuntime repo, String id, ObjectNode previous, ObjectNode next, String actor, String ip) {
    var remaining = new LinkedHashMap<String, ObjectNode>();
    if (previous != null) {
      for (var version : previous.path("Versions")) {
        remaining.put(version.get("PackageVersion").asText(), single(id, version));
      }
      if (remaining.isEmpty()) remaining.put(null, previous);
    }
    if (next != null) {
      int position = 0;
      for (var version : next.path("Versions")) {
        String value = version.get("PackageVersion").asText();
        var doc = single(id, version);
        var prior = remaining.remove(value);
        if (!doc.equals(prior) || previous == null
            || !value.equals(previous.at("/Versions/" + position + "/PackageVersion").asText())) {
          var existing = components.findByNameAndVersion(repo.id(), key(id), value).orElse(null);
          if (existing != null) reconcileHosted(repo, existing, prior, doc, actor, ip);
          put(repo, id, doc, value, position, "manifest.json", actor, ip, Map.of(), existing);
        }
        position++;
      }
      if (position == 0 && remaining.remove(null) == null) {
        put(repo, id, next, null, 0, "manifest.json", actor, ip, Map.of(), null);
      }
    }
    remaining.keySet().forEach(version -> {
      String old = path(id, version, "manifest.json");
      if (version != null) prune(repo, old, null);
      files.deleteInternal(repo, old);
    });
  }

  /** One consistent database view, including the blob bindings. Never assemble a write from the hot cache. */
  @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
  public ObjectNode document(long repo, String id, String version, boolean served) {
    var rows = version == null ? components.listByName(repo, key(id))
        : components.findByNameAndVersion(repo, key(id), version).stream().toList();
    if (rows.isEmpty()) return null;
    var paths = rows.stream().sorted(Comparator.comparingInt(WingetAssets::position))
        .map(c -> path(c, "manifest.json")).toList();
    var found = assets.findAssetsByPaths(repo, paths);
    var live = paths.stream().map(found::get).filter(java.util.Objects::nonNull).toList();
    return live.isEmpty() ? null : assemble(live, served);
  }

  private static int position(ComponentRecord row) {
    return ((Number) row.attributes().get("position")).intValue();
  }

  private ObjectNode assemble(List<AssetRecord> selected, boolean served) {
    var blobs = assets.findBlobsByIds(selected.stream().map(AssetRecord::assetBlobId).toList());
    ObjectNode merged = null;
    long size = 0;
    for (var asset : selected) {
      var blob = blobs.get(asset.assetBlobId());
      if (blob == null || (size += blob.size()) > 2L * MAX_BYTES) throw WingetProxyService.budget();
      if (served) reads.beforeReadFromRepository(asset.id(), blob.id(), asset.repositoryId());
      byte[] bytes = served && asset.attributes().get("batch") instanceof String batch
          ? manifests.get(new ManifestKey(asset.repositoryId(), blob.id(), batch), k -> read(blob))
          : read(blob);
      var doc = parse(bytes);
      if (merged == null) merged = doc;
      else merged.withArray("Versions").addAll(doc.withArray("Versions"));
    }
    return merged;
  }

  private byte[] read(AssetBlobRecord blob) {
    var reference = BlobReferenceCodec.reference(blob.blobRef(), blob.objectKey(), blob.sha256(), blob.size());
    try (var input = stores.forBlobStoreId(blob.blobStoreId()).get(reference)
        .orElseThrow(WingetProxyService::unavailable)) {
      byte[] bytes = input.readNBytes(MAX_BYTES + 1);
      if (bytes.length != blob.size()) throw WingetProxyService.unavailable();
      return bytes;
    } catch (IOException failure) {
      throw WingetProxyService.unavailable();
    }
  }

  BufferedUpload stage(RepositoryRuntime repo, InputStream input) throws IOException {
    return BufferedUpload.create(input, stores.forBlobStoreId(repo.blobStoreId()),
        "kkrepo-winget-", BufferedUpload.Checksums.STANDARD);
  }

  RawHostedService.PreparedFile prepare(RepositoryRuntime repo, String path, BufferedUpload staged) {
    return files.prepareInternalFile(repo, path, staged.file());
  }

  void attach(RepositoryRuntime repo, String path, RawHostedService.PreparedFile file,
      String actor, String ip, boolean replace) {
    String[] parts = path.split("/", 3);
    var component = components.findByNameAndVersion(repo.id(), key(parts[0]), parts[1])
        .filter(c -> identifier(c).equals(parts[0])).orElseThrow(WingetResource::missing);
    if (!file.publish(repo, path, actor, ip, component, path, replace) && !replace) {
      throw new Failure(409, "Installer already published");
    }
  }

  /** The repository lock covers both rebinding and retirement. Never reuse bytes across versions. */
  private void reconcileHosted(RepositoryRuntime repo, ComponentRecord component, ObjectNode prior,
      ObjectNode next, String actor, String ip) {
    var rows = assets.listAssetsByComponent(component.id()).stream()
        .filter(row -> WingetInstaller.filename(row.name())).toList();
    if (rows.isEmpty()) return;
    var blobs = assets.findBlobsByIds(rows.stream().map(AssetRecord::assetBlobId).toList());
    var declared = new LinkedHashMap<String, String>();
    for (var file : WingetInstaller.files(prior)) declared.put(file.path(), file.sha256());
    var retained = new LinkedHashMap<String, AssetBlobRecord>();
    var current = new LinkedHashMap<String, String>();
    for (var row : rows) {
      var blob = blobs.get(row.assetBlobId());
      if (blob == null || blob.sha256() == null) continue;
      String hash = key(blob.sha256());
      if (hash.equals(declared.get(row.path()))) {
        current.put(row.path(), hash);
        retained.put(hash, blob);
      }
    }
    var keep = new java.util.HashSet<String>();
    var links = new LinkedHashMap<String, AssetBlobRecord>();
    for (var file : WingetInstaller.files(next)) {
      var blob = retained.get(file.sha256());
      if (blob == null || !keep.add(file.path())) continue;
      if (!file.sha256().equals(current.get(file.path()))) links.put(file.path(), blob);
    }
    // Overwriting a destination can unlink the last asset for a later move, including a
    // swap. Protect all sources in stable lock order before the first replacement.
    // These temporary references and all path changes roll back together on failure.
    var sources = links.values().stream().map(AssetBlobRecord::id).distinct().sorted().toList();
    for (long blobId : sources) {
      if (!blobReferences.retain(REBIND_OWNER, component.id(), blobId)) {
        throw new Failure(409, "Installer blob is no longer available");
      }
    }
    links.forEach((target, blob) -> files.linkInternalBlobWithComponentAtBrowsePath(
        repo, target, blob, blob.contentType(), actor, ip, component, target));
    for (var row : rows) {
      if (!keep.contains(row.path())) files.deleteInternal(repo, row.path());
    }
    for (long blobId : sources) blobReferences.release(REBIND_OWNER, component.id(), blobId);
  }

  /** Retire obsolete proxy files or remove all attachments of a deleted version. */
  private void prune(RepositoryRuntime repo, String manifestPath, ObjectNode next) {
    var old = assets.findAssetByPath(repo.id(), manifestPath);
    if (old.isEmpty() || old.get().componentId() == null) return;
    var allowed = new LinkedHashMap<String, String>();
    for (var entry : WingetInstaller.files(next)) allowed.put(entry.path(), entry.sha256());
    for (var row : assets.listAssetsByComponent(old.get().componentId())) {
      if (!WingetInstaller.filename(row.name())) continue;
      String expected = allowed.get(row.path());
      if (expected == null || assets.findBlobById(row.assetBlobId())
          .filter(blob -> expected.equalsIgnoreCase(blob.sha256())).isEmpty()) {
        files.deleteInternal(repo, row.path());
      }
    }
  }

  @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
  public List<WingetInstaller> availableInstallers(RepositoryRuntime repo, List<WingetInstaller> entries) {
    if (entries.isEmpty()) return List.of();
    if (repo.isProxy()) {
      String revision = generation(repo);
      var paths = entries.stream().map(WingetInstaller::manifestPath).distinct().toList();
      var found = assets.findAssetsByPaths(repo.id(), paths);
      return entries.stream().filter(i -> current(found.get(i.manifestPath()), revision)).toList();
    }
    var paths = entries.stream().map(WingetInstaller::path).distinct().toList();
    var found = assets.findAssetsByPaths(repo.id(), paths);
    var blobs = assets.findBlobsByIds(found.values().stream().map(AssetRecord::assetBlobId).distinct().toList());
    return entries.stream().filter(i -> {
      var row = found.get(i.path());
      var blob = row == null ? null : blobs.get(row.assetBlobId());
      return blob != null && i.sha256().equalsIgnoreCase(blob.sha256());
    }).toList();
  }

  private static boolean current(AssetRecord manifest, String generation) {
    return manifest != null && generation.equals(manifest.attributes().get("generation"))
        && manifest.attributes().get("expires") instanceof Number until
        && until.longValue() > System.currentTimeMillis();
  }

  /** A market projection can omit same-named siblings. Only the full version determines the path. */
  @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
  public List<WingetInstaller> marketInstallers(RepositoryRuntime repo, List<WingetInstaller> selected) {
    String revision = generation(repo);
    var paths = selected.stream().map(WingetInstaller::manifestPath).distinct().toList();
    var manifests = assets.findAssetsByPaths(repo.id(), paths).values().stream()
        .filter(row -> current(row, revision)).toList();
    if (manifests.isEmpty()) return List.of();

    record Origin(String version, String url, String sha256) {
      Origin(WingetInstaller file) { this(file.version(), file.url(), file.sha256()); }
    }
    var names = new LinkedHashMap<Origin, String>();
    for (var full : WingetInstaller.files(assemble(manifests, true))) names.put(new Origin(full), full.path());
    var matched = new ArrayList<WingetInstaller>();
    for (var item : selected) {
      String path = names.get(new Origin(item));
      if (path != null) {
        matched.add(new WingetInstaller(item.version(), path, item.sha256(), item.url(), item.item()));
      }
    }
    return matched;
  }

  String contentGeneration(RepositoryRuntime repo) {
    return cache.currentDurableToken(repo.id(), NexusCacheType.CONTENT);
  }

  boolean freshFile(RepositoryRuntime repo, WingetInstaller entry, String generation) {
    var row = assets.findAssetByPath(repo.id(), entry.path()).orElse(null);
    if (row == null || !generation.equals(row.attributes().get("generation"))
        || !entry.sha256().equals(row.attributes().get("installerSha256"))) return false;
    return row.attributes().get("expires") instanceof Number until && until.longValue() > System.currentTimeMillis();
  }

  @Transactional
  public void cacheFile(Lease lease, RepositoryRuntime repo, String generation, WingetInstaller entry,
      RawHostedService.PreparedFile file, long ttl) {
    var current = repositories.lockByName(repo.name());
    if (current.filter(r -> r.online() && r.id() == repo.id() && r.type() == repo.type()
        && java.util.Objects.equals(r.blobStoreId(), repo.blobStoreId())).isEmpty()
        || !generation.equals(contentGeneration(repo))) throw new Failure(409, "Repository changed");
    String id = entry.path().split("/", 2)[0];
    var doc = document(repo.id(), id, entry.version(), false);
    if (WingetInstaller.files(doc).stream().noneMatch(i -> i.path().equals(entry.path())
        && i.sha256().equals(entry.sha256()) && i.url().equals(entry.url()))) {
      throw new Failure(409, "Installer reference changed");
    }
    if (freshFile(repo, entry, generation)) return;
    lease.assertHeld();
    attach(repo, entry.path(), file, "proxy", null, true);
    var row = assets.findAssetByPath(repo.id(), entry.path()).orElseThrow();
    var attributes = new LinkedHashMap<>(row.attributes());
    attributes.put("generation", generation);
    attributes.put("expires", System.currentTimeMillis() + ttl * 1000);
    attributes.put("installerSha256", entry.sha256());
    attributes.put(NexusLikeCacheInfo.ATTR_CACHE, new NexusLikeCacheInfo(Instant.now(), generation, NexusCacheType.CONTENT));
    assets.updateAssetAttributes(row.id(), attributes);
  }

  /** Avoid an origin request while the cached version remains in the current metadata generation. */
  @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
  public ObjectNode currentVersion(RepositoryRuntime repo, String id, String version) {
    if (repo.metadataMaxAgeMinutesOrDefault() == 0) return null;
    var manifest = assets.findAssetByPath(repo.id(), path(id, version, "manifest.json")).orElse(null);
    if (!current(manifest, generation(repo))) return null;
    return assemble(List.of(manifest), true);
  }

  RepositoryResponse downloadInstaller(RepositoryRuntime repo, WingetInstaller file, boolean head) {
    return files.getInternalVerified(repo, file.path(), head, file.sha256());
  }

  RepositoryResponse download(RepositoryRuntime repo, String path, boolean head) {
    return files.getInternal(repo, path, head);
  }

  record Row(String key, ObjectNode data) {}

  /** Read complete families from the existing ordered component index. A version cannot straddle two pages. */
  List<Row> scan(long repo, String after, String exact, boolean management, int limit, Filter filter) {
    var cursor = after.isEmpty() ? null : new ComponentDao.CleanupFamilyCursor("", after, KIND);
    List<ComponentRecord> batch;
    if (exact != null) {
      batch = components.listByName(repo, exact);
    } else if (filter == null) {
      batch = components.listCleanupPage(repo, cursor, limit + 1);
    } else {
      batch = candidates.get(new Candidates(repo, after, filter, limit), ignored -> {
        var terms = filter.terms();
        var words = terms.words().stream()
            .map(word -> new ComponentDao.CandidateWord(word.text(), word.qualified())).toList();
        var names = components.listCandidateNames(repo, cursor, terms.namePrefix(), words, terms.matchAny(), limit + 1);
        return names.isEmpty() ? List.of() : List.copyOf(components.listByNames(repo, names, limit + 1));
      });
    }
    var families = new LinkedHashMap<String, List<ComponentRecord>>();
    for (var row : batch) families.computeIfAbsent(row.name(), ignored -> new ArrayList<>()).add(row);
    if (exact == null && batch.size() > limit) {
      String tail = batch.getLast().name();
      if (families.size() == 1) families.put(tail, new ArrayList<>(components.listByName(repo, tail)));
      else families.remove(tail);
    }
    var result = new ArrayList<Row>();
    families.forEach((name, rows) -> {
      rows.sort(Comparator.comparingInt(WingetAssets::position));
      var index = object().put("PackageIdentifier", identifier(rows.getFirst()));
      // Restore all versions, including those which did not contain the candidate word.
      if (!management) {
        for (var row : rows) {
          if (!(row.attributes().get("projection") instanceof String value)) continue;
          var part = stored(value);
          if (!index.has("Summary")) index.set("Summary", part.get("Summary"));
          else index.withObject("Summary").withArray("Versions").addAll(part.withObject("Summary").withArray("Versions"));
          index.withArray("Fields").addAll(part.withArray("Fields"));
        }
      }
      result.add(new Row(name, index));
    });
    return result;
  }

  record Cached(ObjectNode data, String validator, long ttlSeconds, long expiresAt) {}

  private static String file(String market) {
    return market == null ? "manifest.json" : "manifest-" + market + ".json";
  }

  private List<AssetRecord> matching(long repo, String id, String version, String market) {
    var rows = version == null ? components.listByName(repo, key(id))
        : components.findByNameAndVersion(repo, key(id), version).stream().toList();
    if (rows.isEmpty()) return List.of();
    var paths = rows.stream().map(row -> path(row, file(market))).toList();
    return new ArrayList<>(assets.findAssetsByPaths(repo, paths).values());
  }

  /** A partial response or a removed version must never masquerade as the complete package. */
  @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
  public Cached cached(long repo, String id, String version, String market, String query) {
    var rows = matching(repo, id, version, market);
    if (rows.isEmpty()) return null;
    var first = rows.getFirst().attributes();
    if (!query.equals(first.get("query")) || !first.containsKey("batch")
        || rows.size() != ((Number) first.get("count")).intValue()) return null;
    for (var row : rows) {
      if (!first.get("batch").equals(row.attributes().get("batch"))) return null;
    }
    rows.sort(Comparator.comparingInt(a -> ((Number) a.attributes().get("position")).intValue()));
    return new Cached(assemble(rows, true), (String) first.get("validator"),
        ((Number) first.get("ttl")).longValue(), ((Number) first.get("expires")).longValue());
  }

  @Transactional
  public void publish(Lease lease, RepositoryRuntime repo, String generation, String id, String version, String market,
      String query, Cached response) {
    if (repositories.lockByName(repo.name()).filter(r -> r.online() && r.id() == repo.id()
        && r.type() == repo.type() && r.format() == repo.format()).isEmpty()
        || !generation.equals(generation(repo))) return;
    lease.assertHeld();
    var old = matching(repo.id(), id, version, market);
    var retained = new java.util.HashSet<String>();
    if (response.data() != null && response.ttlSeconds() > 0) {
      String batch = java.util.UUID.randomUUID().toString();
      var data = response.data();
      String canonical = data.get("PackageIdentifier").asText();
      var verified = new NexusLikeCacheInfo(Instant.now(), generation, NexusCacheType.METADATA);
      int position = 0;
      for (var part : data.path("Versions")) {
        String value = part.get("PackageVersion").asText();
        String path = path(canonical, value, file(market));
        retained.add(path);
        if (market == null && !old.isEmpty()) prune(repo, path, single(canonical, part));
        byte[] content = put(repo, canonical, single(canonical, part), value, position, file(market), "proxy", null,
            Map.of(NexusLikeCacheInfo.ATTR_CACHE, verified), null);
        var row = assets.findAssetByPath(repo.id(), path).orElseThrow();
        var attributes = new LinkedHashMap<>(row.attributes());
        attributes.put("generation", generation);
        attributes.put("batch", batch);
        attributes.put("query", query);
        attributes.put("position", position++);
        attributes.put("count", data.path("Versions").size());
        attributes.put("ttl", response.ttlSeconds());
        attributes.put("expires", response.expiresAt());
        if (response.validator() != null) attributes.put("validator", response.validator());
        assets.updateAssetAttributes(row.id(), attributes);
        // A rolled-back batch UUID can never be selected by another transaction.
        manifests.put(new ManifestKey(repo.id(), row.assetBlobId(), batch), content);
      }
    }
    for (var row : old) {
      if (!retained.contains(row.path())) {
        if (market == null) prune(repo, row.path(), null);
        files.deleteInternal(repo, row.path());
      }
    }
  }
}
