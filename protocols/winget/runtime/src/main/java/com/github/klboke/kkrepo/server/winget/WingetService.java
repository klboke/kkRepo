package com.github.klboke.kkrepo.server.winget;

import static com.github.klboke.kkrepo.protocol.winget.WingetProtocol.*;
import static com.github.klboke.kkrepo.server.winget.WingetProxyService.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.klboke.kkrepo.auth.AccessDecisionService;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.cache.LocalCache;
import com.github.klboke.kkrepo.cache.LocalCacheFactory;
import com.github.klboke.kkrepo.persistence.jdbc.api.CacheVersionDao;
import com.github.klboke.kkrepo.core.security.EncryptionSecrets;
import com.github.klboke.kkrepo.core.security.SecretCipher;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.protocol.winget.WingetManifest;
import com.github.klboke.kkrepo.protocol.winget.WingetInstaller;
import org.springframework.web.util.UriUtils;
import com.github.klboke.kkrepo.protocol.winget.WingetResource;
import com.github.klboke.kkrepo.protocol.winget.WingetSearch;
import com.github.klboke.kkrepo.server.runtime.RepositoryPathPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import org.springframework.stereotype.Service;

@Service
public class WingetService {
  private static final int PAGE = 100;
  private static final int BATCH = 128;
  // Both SQL dialects compare UTF-8 bytes. Java's natural UTF-16 order differs for supplementary characters.
  private static final Comparator<String> ORDER = (a, b) -> Arrays.compareUnsigned(
      a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
  private final RepositoryRuntimeRegistry registry;
  private final WingetAssets assets;
  private final WingetHostedService hosted;
  private final WingetProxyService proxy;
  private final AccessDecisionService decisions;
  private final RepositoryPathPolicy routing;
  private final CacheVersionDao versions;
  private final WingetInstallerMirrors mirrors;
  private final WingetAuthentication authentication;
  private record RemoteView(String digest, Map<Long, NavigableMap<String, WingetAssets.Row>> members,
      long expires, int weight) {}
  private final LocalCache<String, RemoteView> views = LocalCacheFactory.standard()
      .<String, RemoteView>builder("winget-search-continuations")
      .maximumWeight(32 * 1024 * 1024, (key, view) -> view.weight())
      .expireAfterAccess(Duration.ofMinutes(5)).build();

  public WingetService(RepositoryRuntimeRegistry registry, WingetAssets assets, WingetHostedService hosted,
      WingetProxyService proxy, AccessDecisionService decisions, RepositoryPathPolicy routing, CacheVersionDao versions,
      WingetInstallerMirrors mirrors, WingetAuthentication authentication) {
    this.authentication = authentication;
    this.registry = registry;
    this.assets = assets;
    this.hosted = hosted;
    this.proxy = proxy;
    this.decisions = decisions;
    this.routing = routing;
    this.versions = versions;
    this.mirrors = mirrors;
  }

  private static List<RepositoryRuntime> members(RepositoryRuntime repo) {
    return repo.isGroup() ? repo.members().stream().filter(RepositoryRuntime::online).toList() : List.of(repo);
  }

  private RepositoryRuntime fresh(RepositoryRuntime entry) {
    return registry.resolveFreshById(entry.id())
        .filter(r -> r.online() && r.name().equals(entry.name()) && r.format() == entry.format())
        .orElseThrow(WingetResource::missing);
  }

  private String generation(RepositoryRuntime repo) {
    return assets.generation(repo);
  }

  private String discover(RepositoryRuntime member) {
    String revision = generation(member);
    // Read configuration after the generation. Never cache an old URL's response in a new generation.
    var current = fresh(member);
    if (!current.equals(member)) throw changed();
    proxy.discover(current, revision);
    return revision;
  }

  public ObjectNode info(RepositoryRuntime entry) {
    var repo = fresh(entry);
    // Do not expose protected member configuration through the public discovery payload.
    for (var member : members(repo)) if (member.isProxy()) discover(member);
    var data = information(assets.sourceIdentifier(repo));
    authentication.describe(repo.name(), data);
    return envelope(data);
  }

  public ObjectNode manifest(RepositoryRuntime entry, AuthenticatedSubject subject, String id,
      String version, String market) {
    return manifest(entry, subject, id, version, market, null);
  }

  public ObjectNode manifest(RepositoryRuntime entry, AuthenticatedSubject subject, String id,
      String version, String market, String base) {
    ObjectNode merged = null;
    for (var member : members(fresh(entry))) {
      ObjectNode result = member.isHosted() ? hosted.manifest(member.id(), id, version, null)
          : proxy.manifest(member, discover(member), id, version, market);
      if (result == null) continue;
      String actual = result.get("PackageIdentifier").asText();
      if (!actual.equals(id)) {
        var canonical = new RepositoryPermission(entry.name(), entry.format(),
            "packageManifests/" + actual, PermissionAction.READ);
        var decision = decisions.decideAllFresh(subject.permissionSubject(), List.of(canonical)).get(canonical);
        if (decision == null || !decision.allowed()) throw new Failure(403, "Permission denied");
        if (member.isProxy()) routing.forInternalRead(member, canonical.pathPattern());
      }
      // Derive attachment paths from the complete version. Filtering first may hide a
      // same-named architecture and lose the digest prefix assigned at publication.
      if (base != null) localize(entry, member, result, base, member.isProxy() && market != null);
      if (member.isHosted() && market != null) {
        result = WingetManifest.select(result, version, market);
        if (result == null) continue;
      }
      if (merged == null) merged = result;
      else WingetManifest.merge(merged, result);
      if (version != null) break;
      if (bytes(merged).length > MAX_BYTES - 64) throw budget();
    }
    if (merged != null) mirrors.rewrite(entry.name(), merged);
    return merged == null ? null : envelope(merged);
  }

  private void localize(RepositoryRuntime entry, RepositoryRuntime member, ObjectNode document, String base,
      boolean marketProjection) {
    if (member.isProxy() && member.metadataMaxAgeMinutesOrDefault() == 0) return;
    var files = WingetInstaller.files(document);
    if (files.isEmpty()) return;
    var available = marketProjection ? assets.marketInstallers(member, files) : assets.availableInstallers(member, files);
    for (var file : available) {
      if (member.isProxy() && WingetProxyService.installerRequest(member, file) == null) continue;
      // Member order alone cannot identify the bytes after market selection.
      String url = base + "/" + UriUtils.encodePath(file.path(), StandardCharsets.UTF_8);
      file.item().put("InstallerUrl", entry.isGroup() ? url + "?sha256=" + file.sha256() : url);
      authentication.describe(entry.name(), file.item());
    }
  }

  /** Standard repository asset downloads, including links from Browse and the Components API. */
  public RepositoryResponse file(RepositoryRuntime entry, AuthenticatedSubject subject, String path, boolean head) {
    return file(entry, subject, path, head, null);
  }

  public RepositoryResponse file(RepositoryRuntime entry, AuthenticatedSubject subject, String path, boolean head,
      String sha256) {
    String[] parts = path.split("/", -1);
    if (parts.length != 3 && parts.length != 2) throw WingetResource.missing();
    String id = WingetManifest.identifier(parts[0]);
    boolean installer = parts.length == 3 && WingetInstaller.filename(parts[2]);
    require(sha256 == null || (installer && entry.isGroup() && sha256.matches("[a-fA-F0-9]{64}")), "sha256");
    if (parts.length == 3) {
      WingetManifest.version(parts[1]);
      if (!installer && !parts[2].matches("manifest(-[A-Z]{2})?[.]json")) throw WingetResource.missing();
    } else if (!parts[1].equals("package.json")) throw WingetResource.missing();
    String canonical = "packageManifests/" + id;
    var read = new RepositoryPermission(entry.name(), entry.format(), canonical, PermissionAction.READ);
    var permission = decisions.decideAllFresh(subject.permissionSubject(), List.of(read)).get(read);
    if (permission == null || !permission.allowed()) throw new Failure(403, "Permission denied");
    for (var member : members(fresh(entry))) {
      try {
        if (member.isProxy()) routing.forInternalRead(member, canonical);
        if (installer) {
          if (member.isProxy()) {
            if (member.metadataMaxAgeMinutesOrDefault() == 0) continue;
            routing.forInternalRead(member, path);
          }
          var document = member.isHosted() ? hosted.manifest(member.id(), id, parts[1], null)
              : assets.currentVersion(member, id, parts[1]);
          if (document == null && member.isProxy()) {
            if (proxy.manifest(member, discover(member), id, parts[1], null) == null) continue;
            // An uncacheable response cannot back a local installer URL.
            document = assets.currentVersion(member, id, parts[1]);
          }
          if (document == null) continue;
          var selected = WingetInstaller.files(document).stream().filter(f -> f.path().equals(path))
              .filter(f -> sha256 == null || f.sha256().equalsIgnoreCase(sha256))
              .filter(f -> member.isHosted() || WingetProxyService.installerRequest(member, f) != null)
              .findFirst().orElse(null);
          if (selected == null) continue;
          if (member.isProxy()) return proxy.installer(member, selected, head);
          return assets.downloadInstaller(member, selected, head);
        }
        return assets.download(member, path, head);
      } catch (RepositoryExceptions.NotFoundException | RepositoryPathPolicy.Blocked absent) {
        // Continue in the same order as the group Browse listing.
      }
    }
    throw WingetResource.missing();
  }

  private static Failure changed() {
    return new Failure(409, "Source or permissions changed. Restart the query.");
  }

  private record Revisions(String fingerprint, Map<Long, String> generations) {}

  private Revisions revisions(RepositoryRuntime repo, AuthenticatedSubject subject, String query) {
    var generations = new LinkedHashMap<Long, String>();
    generations.put(repo.id(), generation(repo));
    StringBuilder state = new StringBuilder();
    state.append(VERSION).append('/').append(repo.id()).append('/').append(generations.get(repo.id()));
    for (var member : members(repo)) {
      if (member.id() == repo.id()) continue;
      String revision = generation(member);
      generations.put(member.id(), revision);
      state.append('/').append(member.id()).append(':').append(revision);
    }
    state.append('/').append(versions.current("authz:global"));
    var owner = array().add(subject.source()).add(subject.realmId()).add(subject.userId())
        .add(String.valueOf(subject.apiKeyId())).add(subject.apiKeyGeneration());
    return new Revisions(digest(state + "\n" + owner + "\n" + query), generations);
  }

  // The client carries the keyset position. All replicas share the server configuration and
  // repository watermarks. A cold replica can rebuild and verify the view from the upstream.
  private record Cursor(String fingerprint, String remote, String position, int remaining, long expires) {}

  private static SecretCipher cipher() {
    return new SecretCipher("winget-cursor-v1/" + EncryptionSecrets.credentialSecret());
  }

  private Cursor cursor(String token, String fingerprint, int maximum) {
    if (token == null) return new Cursor(fingerprint, null, "", maximum, System.currentTimeMillis() + 300_000);
    require(token.length() <= 4096 && SecretCipher.isEncrypted(token), "ContinuationToken");
    ObjectNode state;
    try {
      state = stored(cipher().decrypt(token));
    } catch (RuntimeException invalid) {
      throw new Failure(400, "Invalid ContinuationToken");
    }
    require(state.path("expires").asLong() > System.currentTimeMillis(), "ContinuationToken");
    if (!state.path("fingerprint").asText().equals(fingerprint)) throw changed();
    return new Cursor(fingerprint, state.path("remote").asText(), state.path("position").asText(),
        state.path("remaining").asInt(), state.path("expires").asLong());
  }

  private ObjectNode finish(RepositoryRuntime repo, AuthenticatedSubject subject, String query,
      Cursor cursor, ArrayNode data, String position, int remaining, String remote) {
    if (!revisions(repo, subject, query).fingerprint().equals(cursor.fingerprint())) throw changed();
    ObjectNode body = envelope(data);
    if (position != null) {
      var state = object().put("fingerprint", cursor.fingerprint()).put("remote", remote)
          .put("position", position).put("remaining", remaining).put("expires", cursor.expires());
      body.put("ContinuationToken", cipher().encrypt(state.toString()));
    }
    return body;
  }

  public ObjectNode read(RepositoryRuntime repo, AuthenticatedSubject subject, String path,
      WingetResource resource, String token) {
    if (!resource.collection()) return envelope(hosted.read(repo.id(), resource));
    if (resource.id() == null) return page(repo, subject, null, token);
    var cursor = cursor(token, revisions(repo, subject, path).fingerprint(), 0);
    JsonNode values = hosted.read(repo.id(), resource);
    int offset = cursor.position().isEmpty() ? 0 : Integer.parseInt(cursor.position());
    var data = array();
    while (offset < values.size() && data.size() < PAGE) data.add(values.get(offset++));
    return finish(repo, subject, path, cursor, data, offset < values.size() ? Integer.toString(offset) : null, 0, "{}");
  }

  /** Sorted, bounded k-way merge. A continuation carries the last consumed key, never an SQL offset. */
  public ObjectNode page(RepositoryRuntime entry, AuthenticatedSubject subject, ObjectNode body, String token) {
    boolean management = body == null;
    WingetSearch search = management ? null : new WingetSearch(body);
    RepositoryRuntime repo = fresh(entry);
    if (!management && !repo.isHosted()) repo = routing.forInternalRead(repo, "manifestSearch");
    String query = management ? "packages" : body.toString();
    var revisions = revisions(repo, subject, query);
    String fingerprint = revisions.fingerprint();
    var cursor = cursor(token, fingerprint, management ? 0 : search.maximum());
    int remaining = cursor.remaining();
    var budget = new Budget();
    var remote = remoteView(repo, body, cursor, budget);
    var streams = new ArrayList<Source>();
    for (var member : members(repo)) {
      streams.add(new Source(member, cursor.position(), search, remote, revisions.generations().get(member.id())));
    }
    var data = array();
    String last = cursor.position();
    int size = 128;
    boolean more = false;
    outer: while (true) {
      budget.check();
      List<ObjectNode> candidates = new ArrayList<>();
      List<RepositoryPermission> permissions = new ArrayList<>();
      int batchBytes = 0;
      // Avoid scanning the entire tail to fill a batch when the client only asked for a few hits.
      // If permissions discard candidates the outer loop continues from the next family.
      int target = Math.min(BATCH, PAGE + 1 - data.size());
      if (remaining > 0) target = Math.min(target, remaining);
      while (candidates.size() < target && batchBytes < MAX_BYTES) {
        String smallest = null;
        for (Source source : streams) {
          String next = source.peek();
          if (next != null && (smallest == null || ORDER.compare(next, smallest) < 0)) smallest = next;
        }
        if (smallest == null) break;
        ObjectNode merged = null;
        for (Source source : streams) {
          if (!smallest.equals(source.peek())) continue;
          var item = source.take();
          if (item == null) continue;
          if (merged == null) merged = item;
          else WingetManifest.merge(merged, item);
        }
        if (merged == null) {
          budget.check();
          continue;
        }
        String path = (management ? "packages/" : "packageManifests/") + merged.get("PackageIdentifier").asText();
        permissions.add(new RepositoryPermission(repo.name(), repo.format(), path, PermissionAction.READ));
        candidates.add(merged);
        batchBytes += bytes(merged).length;
      }
      if (candidates.isEmpty()) break;
      var grants = decisions.decideAllFresh(subject.permissionSubject(), permissions);
      for (int i = 0; i < candidates.size(); i++) {
        var decision = grants.get(permissions.get(i));
        if (decision == null || !decision.allowed()) continue;
        var item = candidates.get(i);
        int length = bytes(item).length + 1;
        if (length + 128 > MAX_BYTES) throw budget();
        if (data.size() == PAGE || size + length > MAX_BYTES) {
          more = true;
          break outer;
        }
        data.add(item);
        size += length;
        last = key(item.get("PackageIdentifier").asText());
        if (remaining > 0 && --remaining == 0) break outer;
      }
    }
    var result = finish(repo, subject, query, cursor, data, more ? last : null, remaining,
        remote.digest());
    if (cursor.remote() == null && !remote.members().isEmpty()) {
      if (more && remote.expires() > System.currentTimeMillis()) views.put(fingerprint, remote);
      else views.invalidate(fingerprint);
    }
    return data.isEmpty() && !management ? null : result;
  }

  /** Fresh searches always visit the source. Only the encrypted cursor can request a prior view. */
  private RemoteView remoteView(RepositoryRuntime repo, ObjectNode body, Cursor cursor, Budget budget) {
    var proxies = members(repo).stream().filter(RepositoryRuntime::isProxy).toList();
    for (var member : proxies) discover(member);
    if (cursor.remote() != null) {
      var view = views.getIfPresent(cursor.fingerprint());
      // A different traversal on this replica may still hold an older digest. Only a
      // rebuild can establish that the caller's snapshot actually changed.
      if (view != null && view.expires() > System.currentTimeMillis()
          && cursor.remote().equals(view.digest())) return view;
    }
    ObjectNode snapshot = object();
    var sorted = new LinkedHashMap<Long, NavigableMap<String, WingetAssets.Row>>();
    for (var member : proxies) {
      ObjectNode upstream = body.deepCopy();
      // Later, unordered pages may supply more versions or a smaller visible ID.
      upstream.remove("MaximumResults");
      var summaries = proxy.search(member, bytes(upstream), budget);
      snapshot.set(Long.toString(member.id()), summaries);
      var index = new TreeMap<String, WingetAssets.Row>(ORDER);
      summaries.fields().forEachRemaining(e ->
          index.put(e.getKey(), new WingetAssets.Row(e.getKey(), (ObjectNode) e.getValue())));
      sorted.put(member.id(), index);
    }
    String json = snapshot.toString();
    var view = new RemoteView(digest(json), sorted, budget.expires(), 256 + json.length() * 8);
    if (cursor.remote() != null && !cursor.remote().equals(view.digest())) throw changed();
    if (cursor.remote() != null && view.expires() > System.currentTimeMillis()) {
      views.put(cursor.fingerprint(), view);
    }
    return view;
  }

  /** Per-request iterators only. Remote members are frozen before the first result is delivered. */
  private final class Source {
    final RepositoryRuntime repo;
    final WingetSearch search;
    final String exact;
    final WingetAssets.Filter filter;
    String after;
    boolean exhausted;
    Iterator<WingetAssets.Row> rows = List.<WingetAssets.Row>of().iterator();
    WingetAssets.Row head;

    Source(RepositoryRuntime repo, String after, WingetSearch search, RemoteView remote, String generation) {
      this.repo = repo;
      this.after = after;
      this.search = search;
      exact = search == null ? null : search.exactId();
      filter = !repo.isHosted() || search == null || exact != null || search.requiredWord() == null
          ? null : new WingetAssets.Filter(generation, search.requiredWord(), search.requiredIdPrefix());
      if (repo.isProxy()) {
        rows = remote.members().get(repo.id()).tailMap(after, false).values().iterator();
        exhausted = true;
      } else exhausted = exact != null && ORDER.compare(exact, after) <= 0;
    }

    String peek() {
      if (head == null && !rows.hasNext() && !exhausted) {
        List<WingetAssets.Row> batch = assets.scan(repo.id(), after, exact, search == null, BATCH, filter);
        rows = batch.iterator();
        exhausted = exact != null || batch.isEmpty();
      }
      if (head == null && rows.hasNext()) head = rows.next();
      return head == null ? null : head.key();
    }

    ObjectNode take() {
      var row = head;
      after = row.key();
      head = null;
      if (search == null) return row.data();
      ObjectNode item = row.data();
      if (repo.isHosted()) return item.has("Summary") && search.matches(item) ? (ObjectNode) item.get("Summary") : null;
      try {
        routing.forInternalRead(repo, "packageManifests/" + item.get("PackageIdentifier").asText());
        // Group merging appends versions. Never mutate a shared snapshot.
        return item.deepCopy();
      } catch (RepositoryPathPolicy.Blocked denied) {
        return null;
      }
    }
  }
}
