package com.github.klboke.kkrepo.server.winget;

import static com.github.klboke.kkrepo.protocol.winget.WingetProtocol.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.protocol.winget.WingetSearch;
import com.github.klboke.kkrepo.server.blob.BlobReferenceCodec;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.cache.NexusCacheType;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheController;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheInfo;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryReadPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.ByteArrayInputStream;
import java.io.IOException;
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
  private final ComponentDao components;
  private final AssetDao assets;
  private final RepositoryDao repositories;
  private final RawHostedService files;
  private final BlobStorageRegistry stores;
  private final RepositoryReadPolicy reads;
  private final NexusLikeCacheController cache;
  private final AssetMetadataCache metadata;

  public WingetAssets(ComponentDao components, AssetDao assets, RepositoryDao repositories,
      RawHostedService files, BlobStorageRegistry stores, RepositoryReadPolicy reads,
      NexusLikeCacheController cache, AssetMetadataCache metadata) {
    this.components = components;
    this.assets = assets;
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

  private void put(RepositoryRuntime repo, String id, ObjectNode doc, String version, int position,
      String file, String actor, String ip, Map<String, ?> verification) {
    var fields = new LinkedHashMap<String, Object>();
    fields.put("identifier", id);
    fields.put("position", position);
    ObjectNode projection = WingetSearch.project(doc);
    if (projection != null) {
      var summary = projection.get("Summary");
      fields.put("publisher", summary.get("Publisher").asText());
      fields.put("packageName", summary.get("PackageName").asText());
      fields.put("keywords", String.join(" ", WingetSearch.terms(projection).values().stream()
          .flatMap(java.util.Collection::stream).distinct().sorted().toList()));
      // Keep searchable fields only. Installer URLs, licenses and localized documents live in the blob.
      if (repo.isHosted()) fields.put("projection", projection.toString());
    }
    String name = key(id);
    var component = new ComponentRecord(null, repo.id(), repo.format(), null, name, version, KIND,
        PersistenceHashes.componentCoordinateHash(null, name, version), fields, Instant.now());
    files.putInternalWithComponent(repo, path(id, version, file), new ByteArrayInputStream(bytes(doc)),
        "application/json", verification, actor, ip, component);
  }

  /** Invoked inside the repository mutation transaction. Preserve untouched versions and their download history. */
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
        if (!doc.equals(remaining.remove(value)) || previous == null
            || !value.equals(previous.at("/Versions/" + position + "/PackageVersion").asText())) {
          put(repo, id, doc, value, position, "manifest.json", actor, ip, Map.of());
        }
        position++;
      }
      if (position == 0 && remaining.remove(null) == null) {
        put(repo, id, next, null, 0, "manifest.json", actor, ip, Map.of());
      }
    }
    remaining.keySet().forEach(version -> files.deleteInternal(repo, path(id, version, "manifest.json")));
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
    return assemble(paths.stream().map(found::get).toList(), served);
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
      var reference = BlobReferenceCodec.reference(blob.blobRef(), blob.objectKey(), blob.sha256(), blob.size());
      try (var input = stores.forBlobStoreId(blob.blobStoreId()).get(reference)
          .orElseThrow(WingetProxyService::unavailable)) {
        var doc = parse(input.readNBytes(MAX_BYTES + 1));
        if (merged == null) merged = doc;
        else merged.withArray("Versions").addAll(doc.withArray("Versions"));
      } catch (IOException failure) {
        throw WingetProxyService.unavailable();
      }
    }
    return merged;
  }

  RepositoryResponse download(RepositoryRuntime repo, String path, boolean head) {
    return files.getInternal(repo, path, head);
  }

  record Row(String key, ObjectNode data) {}

  /** Read complete families from the existing ordered component index. A version cannot straddle two pages. */
  List<Row> scan(long repo, String after, String exact, boolean management, int limit) {
    var cursor = after.isEmpty() ? null : new ComponentDao.CleanupFamilyCursor("", after, KIND);
    var batch = exact == null ? components.listCleanupPage(repo, cursor, limit + 1) : components.listByName(repo, exact);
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
  public void publish(RepositoryRuntime repo, String generation, String id, String version, String market,
      String query, Cached response) {
    if (repositories.lockByName(repo.name()).filter(r -> r.online() && r.id() == repo.id()
        && r.type() == repo.type() && r.format() == repo.format()).isEmpty()
        || !generation.equals(generation(repo))) return;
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
        put(repo, canonical, single(canonical, part), value, position, file(market), "proxy", null,
            Map.of(NexusLikeCacheInfo.ATTR_CACHE, verified));
        var row = assets.findAssetByPath(repo.id(), path).orElseThrow();
        var attributes = new LinkedHashMap<>(row.attributes());
        attributes.put("batch", batch);
        attributes.put("query", query);
        attributes.put("position", position++);
        attributes.put("count", data.path("Versions").size());
        attributes.put("ttl", response.ttlSeconds());
        attributes.put("expires", response.expiresAt());
        if (response.validator() != null) attributes.put("validator", response.validator());
        assets.updateAssetAttributes(row.id(), attributes);
      }
    }
    for (var row : old) {
      if (!retained.contains(row.path())) files.deleteInternal(repo, row.path());
    }
  }
}
