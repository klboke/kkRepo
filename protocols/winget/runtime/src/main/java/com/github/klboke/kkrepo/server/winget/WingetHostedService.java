package com.github.klboke.kkrepo.server.winget;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.persistence.jdbc.api.WingetDao;
import com.github.klboke.kkrepo.core.WritePolicy;
import com.github.klboke.kkrepo.protocol.winget.WingetException;
import com.github.klboke.kkrepo.protocol.winget.WingetIndex;
import com.github.klboke.kkrepo.protocol.winget.WingetManifest;
import com.github.klboke.kkrepo.protocol.winget.WingetManifestParser;
import com.github.klboke.kkrepo.protocol.winget.WingetPackage;
import com.github.klboke.kkrepo.protocol.winget.WingetSearch;
import com.github.klboke.kkrepo.protocol.winget.WingetSearchRequest;
import com.github.klboke.kkrepo.protocol.winget.WingetVersion;
import com.github.klboke.kkrepo.protocol.winget.WingetVersions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Hosted WinGet manifest lifecycle: publication, replacement, deletion and search. */
@Service
// The hosted write path serializes WingetIndex into summary_json and reads it back with
// Jackson's treeToValue, so the record needs native reflection metadata.
@RegisterReflectionForBinding(WingetIndex.class)
public class WingetHostedService {
  /** One internal identifier batch: also the page size of an unbounded client search. */
  public static final int SEARCH_PAGE_SIZE = 200;

  private final WingetDao dao;
  private final ObjectMapper mapper;
  private final WingetManifestParser parser = new WingetManifestParser();

  public WingetHostedService(WingetDao dao, ObjectMapper mapper) {
    this.dao = dao;
    this.mapper = mapper;
  }

  @Transactional
  public WingetManifest publish(RepositoryRuntime runtime, WingetManifest manifest) {
    enforceCreate(runtime);
    // Serialize competing writers for the same package before any row is read or written,
    // including when the package has no rows yet.
    dao.lockPackage(runtime.id(), manifest.packageIdentifier());
    for (WingetVersion version : manifest.versions()) {
      if (dao.find(runtime.id(), manifest.packageIdentifier(), version.packageVersion(),
          version.channel()).isPresent()) {
        throw conflict(manifest.packageIdentifier(), version);
      }
      try {
        dao.insert(record(runtime.id(), version));
      } catch (DuplicateKeyException race) {
        throw conflict(manifest.packageIdentifier(), version);
      }
    }
    return manifest;
  }

  @Transactional
  public WingetManifest replace(RepositoryRuntime runtime, WingetManifest manifest) {
    enforceUpdate(runtime);
    // The delete-then-insert replacement is only safe when competing writers for the same
    // package are serialized by the database, so one full submitted set wins.
    dao.lockPackage(runtime.id(), manifest.packageIdentifier());
    dao.deletePackage(runtime.id(), manifest.packageIdentifier());
    for (WingetVersion version : manifest.versions()) {
      dao.insert(record(runtime.id(), version));
    }
    return manifest;
  }

  /** Replaces the cached rows for one proxy package after a successful upstream read. */
  @Transactional
  public void cache(RepositoryRuntime runtime, WingetManifest manifest) {
    dao.lockPackage(runtime.id(), manifest.packageIdentifier());
    dao.deletePackage(runtime.id(), manifest.packageIdentifier());
    for (WingetVersion version : manifest.versions()) {
      dao.insert(record(runtime.id(), version));
    }
  }

  @Transactional
  public int delete(
      RepositoryRuntime runtime, String packageIdentifier, String packageVersion, String channel) {
    enforceDelete(runtime);
    dao.lockPackage(runtime.id(), packageIdentifier);
    if (packageVersion == null || packageVersion.isBlank()) {
      return dao.deletePackage(runtime.id(), packageIdentifier);
    }
    return dao.deleteVersion(runtime.id(), packageIdentifier, packageVersion, channel);
  }

  public WingetManifest manifest(
      RepositoryRuntime runtime, String packageIdentifier, String packageVersion, String channel) {
    return manifestFromRows(packageIdentifier, dao.listByPackage(runtime.id(), packageIdentifier),
        packageVersion, channel);
  }

  public WingetSearchPage search(
      RepositoryRuntime runtime, WingetSearchRequest request, int offset, int limit) {
    List<WingetPackage> results = new ArrayList<>();
    List<List<String>> termGroups = WingetSearch.prefilterTermGroups(request);
    int cursor = Math.max(0, offset);
    boolean exhausted = false;
    while (results.size() < limit) {
      // Read-ahead is decoupled from the response's remaining need: every SQL batch reads a full
      // bounded identifier page, so a search whose limit is small cannot degenerate to one
      // identifier query per candidate (2,000 broad matches with MaximumResults 1 used to cost
      // 4,001 statements; with the fixed batch it costs a dozen).
      List<String> identifiers =
          dao.searchPackageIdentifiers(runtime.id(), termGroups, SEARCH_PAGE_SIZE, cursor);
      if (identifiers.isEmpty()) {
        exhausted = true;
        break;
      }
      // Summaries are the expensive rows: exactly this batch's identifiers are fetched, and one
      // package is built per identifier so the page can never hold more than the batch.
      List<WingetIndex> indexes = new ArrayList<>();
      Map<String, List<WingetDao.ManifestRecord>> rowsByIdentifier = new HashMap<>();
      for (WingetDao.ManifestRecord row : dao.listSummaries(runtime.id(), identifiers)) {
        rowsByIdentifier.computeIfAbsent(key(row.packageIdentifier()), ignored -> new ArrayList<>())
            .add(row);
      }
      for (String identifier : identifiers) {
        for (WingetDao.ManifestRecord row : rowsByIdentifier.getOrDefault(key(identifier), List.of())) {
          indexes.add(index(row));
        }
      }
      WingetSearch.Page page = WingetSearch.searchPage(indexes, request, limit - results.size());
      results.addAll(page.packages());
      if (page.consumedIdentifiers() == 0) {
        // No identifier was evaluated (summary rows drifted from the identifier stream): stop
        // instead of re-reading the same cursor forever.
        exhausted = true;
        break;
      }
      // The cursor advances past the identifiers this response actually consumed, so a batch
      // that overflowed the page need is partially re-read by the next request instead of
      // silently dropping its unmatched tail.
      cursor += page.consumedIdentifiers();
      if (results.size() >= limit) {
        break;
      }
      if (identifiers.size() < SEARCH_PAGE_SIZE) {
        exhausted = true;
        break;
      }
    }
    WingetSearchCursor next = !exhausted && results.size() >= limit
        ? WingetSearchCursor.offset(cursor) : null;
    return new WingetSearchPage(results, next);
  }

  public WingetManifest manifestFromRows(
      String packageIdentifier, List<WingetDao.ManifestRecord> rows,
      String packageVersion, String channel) {
    List<WingetVersion> versions = new ArrayList<>();
    for (WingetDao.ManifestRecord row : rows) {
      if (!matches(row, packageVersion, channel)) continue;
      versions.add(version(row));
    }
    if (versions.isEmpty()) {
      throw WingetException.notFound("Package manifest not found: " + packageIdentifier);
    }
    versions.sort(Comparator
        .comparing(WingetVersion::packageVersion, WingetVersions::compare)
        .thenComparing(version -> version.index().channel()));
    return new WingetManifest(packageIdentifier, versions);
  }

  public WingetIndex index(WingetDao.ManifestRecord row) {
    return readIndex(row.summaryJson());
  }

  public WingetVersion version(WingetDao.ManifestRecord row) {
    try {
      JsonNode manifest = mapper.readTree(row.manifestJson());
      return new WingetVersion(index(row), manifest);
    } catch (JsonProcessingException invalid) {
      throw new IllegalStateException("Persisted WinGet manifest is not valid JSON", invalid);
    }
  }

  private WingetIndex readIndex(String summaryJson) {
    try {
      return WingetManifestParser.readIndex(mapper.readTree(summaryJson), mapper);
    } catch (JsonProcessingException invalid) {
      throw new IllegalStateException("Persisted WinGet index is not valid JSON", invalid);
    }
  }

  private WingetDao.ManifestRecord record(long repositoryId, WingetVersion version) {
    WingetIndex index = version.index();
    try {
      byte[] manifestBytes = mapper.writeValueAsBytes(version.manifest());
      String sha256 = HexFormat.of().formatHex(
          MessageDigest.getInstance("SHA-256").digest(manifestBytes));
      return new WingetDao.ManifestRecord(
          0L, repositoryId, index.packageIdentifier(), index.packageVersion(), index.channel(),
          index.defaultLocale(), index.packageName(), index.publisher(), index.moniker(),
          index.searchText(), mapper.writeValueAsString(index), mapper.writeValueAsString(version.manifest()),
          sha256, java.time.Instant.now());
    } catch (JsonProcessingException | NoSuchAlgorithmException invalid) {
      throw new IllegalStateException("Unable to serialize WinGet manifest", invalid);
    }
  }

  private static void enforceCreate(RepositoryRuntime runtime) {
    if (!WritePolicy.parse(runtime.writePolicy()).checkCreateAllowed()) {
      throw WingetException.forbidden("Write policy forbids publishing WinGet manifests");
    }
  }

  private static void enforceUpdate(RepositoryRuntime runtime) {
    if (!WritePolicy.parse(runtime.writePolicy()).checkUpdateAllowed()) {
      throw WingetException.forbidden("Write policy forbids replacing WinGet manifests");
    }
  }

  private static void enforceDelete(RepositoryRuntime runtime) {
    if (!WritePolicy.parse(runtime.writePolicy()).checkDeleteAllowed()) {
      throw WingetException.forbidden("Write policy forbids deleting WinGet manifests");
    }
  }

  private static boolean matches(
      WingetDao.ManifestRecord row, String packageVersion, String channel) {
    return (packageVersion == null || packageVersion.isBlank()
        || row.packageVersion().equalsIgnoreCase(packageVersion))
        && (channel == null || channel.isBlank() || row.channel().equalsIgnoreCase(channel));
  }

  /** Package identifiers are case-insensitive, so versions may carry different spellings. */
  private static String key(String packageIdentifier) {
    return packageIdentifier.toLowerCase(Locale.ROOT);
  }

  private static WingetException conflict(String identifier, WingetVersion version) {
    return WingetException.conflict("Package " + identifier + " version "
        + version.packageVersion() + " (channel '" + version.channel() + "') already exists");
  }
}
