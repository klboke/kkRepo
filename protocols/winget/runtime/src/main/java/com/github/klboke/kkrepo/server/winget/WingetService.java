package com.github.klboke.kkrepo.server.winget;

import static com.github.klboke.kkrepo.protocol.winget.WingetProtocol.*;
import static com.github.klboke.kkrepo.server.winget.WingetProxyService.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.klboke.kkrepo.auth.AccessDecisionService;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.persistence.jdbc.api.CacheVersionDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.WingetDao;
import com.github.klboke.kkrepo.protocol.winget.WingetManifest;
import com.github.klboke.kkrepo.protocol.winget.WingetResource;
import com.github.klboke.kkrepo.protocol.winget.WingetSearch;
import com.github.klboke.kkrepo.server.runtime.RepositoryPathPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.TreeMap;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class WingetService {
  private static final int PAGE = 100;
  private static final int BATCH = 128;
  // Both SQL dialects compare UTF-8 bytes. Java's natural UTF-16 order differs for supplementary characters.
  private static final Comparator<String> ORDER = (a, b) -> Arrays.compareUnsigned(
      a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
  private final RepositoryRuntimeRegistry registry;
  private final WingetDao dao;
  private final WingetHostedService hosted;
  private final WingetProxyService proxy;
  private final AccessDecisionService decisions;
  private final RepositoryPathPolicy routing;
  private final CacheVersionDao versions;
  private final WingetInstallerMirrors mirrors;

  public WingetService(RepositoryRuntimeRegistry registry, WingetDao dao, WingetHostedService hosted,
      WingetProxyService proxy, AccessDecisionService decisions, RepositoryPathPolicy routing, CacheVersionDao versions,
      WingetInstallerMirrors mirrors) {
    this.registry = registry;
    this.dao = dao;
    this.hosted = hosted;
    this.proxy = proxy;
    this.decisions = decisions;
    this.routing = routing;
    this.versions = versions;
    this.mirrors = mirrors;
  }

  @Scheduled(fixedDelay = 60000, initialDelay = 60000)
  public void cleanup() { dao.reap(System.currentTimeMillis()); }

  private static List<RepositoryRuntime> members(RepositoryRuntime repo) {
    return repo.isGroup() ? repo.members().stream().filter(RepositoryRuntime::online).toList() : List.of(repo);
  }

  private RepositoryRuntime fresh(RepositoryRuntime entry) {
    return registry.resolveFreshById(entry.id())
        .filter(r -> r.online() && r.name().equals(entry.name()) && r.format() == entry.format())
        .orElseThrow(WingetResource::missing);
  }

  private long generation(RepositoryRuntime repo) {
    return dao.source(repo.id()).revision();
  }

  private long discover(RepositoryRuntime member) {
    long revision = generation(member);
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
    return envelope(information(dao.source(repo.id()).identifier()));
  }

  public ObjectNode manifest(RepositoryRuntime entry, AuthenticatedSubject subject, String id,
      String version, String market) {
    ObjectNode merged = null;
    // discover() already resolves the direct proxy from durable configuration after reading its
    // generation. Resolve groups here as well to get the latest ordered member list.
    for (var member : members(entry.isProxy() ? entry : fresh(entry))) {
      ObjectNode result = member.isHosted() ? hosted.manifest(member.id(), id, version, market)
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
      if (merged == null) merged = result;
      else WingetManifest.merge(merged, result);
      if (version != null) break;
      if (bytes(merged).length > MAX_BYTES - 64) throw budget();
    }
    if (merged != null) mirrors.rewrite(entry.name(), merged);
    return merged == null ? null : envelope(merged);
  }

  private static Failure changed() {
    return new Failure(409, "Source or permissions changed. Restart the query.");
  }

  private String fingerprint(RepositoryRuntime repo, AuthenticatedSubject subject, String query) {
    StringBuilder state = new StringBuilder();
    state.append(VERSION).append('/').append(repo.id()).append('/').append(generation(repo));
    for (var member : members(repo)) {
      if (member.id() != repo.id()) state.append('/').append(member.id()).append(':').append(generation(member));
    }
    state.append('/').append(versions.current("authz:global"));
    var owner = array().add(subject.source()).add(subject.realmId()).add(subject.userId())
        .add(String.valueOf(subject.apiKeyId())).add(subject.apiKeyGeneration());
    return digest(state + "\n" + owner + "\n" + query);
  }

  private WingetDao.Cursor cursor(long id, String token, String fingerprint, int maximum) {
    if (token == null) return new WingetDao.Cursor(null, fingerprint, "{}", "", maximum);
    require(token.length() == 36, "ContinuationToken");
    var result = dao.cursor(id, token, System.currentTimeMillis())
        .orElseThrow(() -> new Failure(400, "Expired or invalid ContinuationToken"));
    if (!result.fingerprint().equals(fingerprint)) throw changed();
    return result;
  }

  private ObjectNode finish(RepositoryRuntime repo, AuthenticatedSubject subject, String query,
      WingetDao.Cursor cursor, ArrayNode data, String position, int remaining, String snapshot) {
    if (!fingerprint(repo, subject, query).equals(cursor.fingerprint())) throw changed();
    ObjectNode body = envelope(data);
    if (position != null) {
      int size = snapshot.getBytes(StandardCharsets.UTF_8).length;
      if (size > 8 * 1024 * 1024) throw budget();
      String token = dao.advance(repo.id(), cursor.session(), cursor.fingerprint(), snapshot, size,
          position, remaining, System.currentTimeMillis()).orElseThrow(WingetProxyService::budget);
      body.put("ContinuationToken", token);
    }
    return body;
  }

  public ObjectNode read(RepositoryRuntime repo, AuthenticatedSubject subject, String path,
      WingetResource resource, String token) {
    if (!resource.collection()) return envelope(hosted.read(repo.id(), resource));
    if (resource.id() == null) return page(repo, subject, null, token);
    var cursor = cursor(repo.id(), token, fingerprint(repo, subject, path), 0);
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
    String fingerprint = fingerprint(repo, subject, query);
    var cursor = cursor(repo.id(), token, fingerprint, management ? 0 : search.maximum());
    int remaining = cursor.remaining();
    ObjectNode snapshot = stored(cursor.snapshot());
    var budget = new Budget();
    var streams = new ArrayList<Source>();
    for (var member : members(repo)) {
      if (member.isProxy() && cursor.session() == null) {
        discover(member);
        ObjectNode upstream = body.deepCopy();
        // An upstream limit can discard visible matches before local routing and read checks.
        upstream.remove("MaximumResults");
        snapshot.set(Long.toString(member.id()), proxy.search(member, bytes(upstream), budget));
      }
      streams.add(new Source(member, cursor.position(), search, snapshot));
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
      while (candidates.size() < BATCH && batchBytes < MAX_BYTES) {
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
        more && cursor.session() == null ? snapshot.toString() : cursor.snapshot());
    return data.isEmpty() && !management ? null : result;
  }

  /** Per-request iterators only. Remote members are frozen before the first result is delivered. */
  private final class Source {
    final RepositoryRuntime repo;
    final WingetSearch search;
    final String exact;
    final WingetDao.Term term;
    String after;
    boolean exhausted;
    Iterator<WingetDao.Row> rows = List.<WingetDao.Row>of().iterator();
    WingetDao.Row head;

    Source(RepositoryRuntime repo, String after, WingetSearch search, ObjectNode snapshot) {
      this.repo = repo;
      this.after = after;
      this.search = search;
      exact = search == null ? null : search.exactId();
      var filter = search == null ? null : search.prefilter();
      term = filter == null ? null : new WingetDao.Term(filter.field(), filter.pattern());
      if (repo.isProxy()) {
        var sorted = new TreeMap<String, WingetDao.Row>(ORDER);
        snapshot.path(Long.toString(repo.id())).fields().forEachRemaining(e -> {
          if (ORDER.compare(e.getKey(), after) > 0) sorted.put(e.getKey(), new WingetDao.Row(e.getKey(), e.getValue().toString()));
        });
        rows = sorted.values().iterator();
        exhausted = true;
      } else exhausted = exact != null && ORDER.compare(exact, after) <= 0;
    }

    String peek() {
      if (head == null && !rows.hasNext() && !exhausted) {
        List<WingetDao.Row> batch = dao.scan(repo.id(), after, exact, term, search == null, BATCH);
        rows = batch.iterator();
        exhausted = exact != null || batch.size() < BATCH;
      }
      if (head == null && rows.hasNext()) head = rows.next();
      return head == null ? null : head.key();
    }

    ObjectNode take() {
      var row = head;
      after = row.key();
      head = null;
      if (search == null) return object().put("PackageIdentifier", row.json());
      ObjectNode item = stored(row.json());
      if (repo.isHosted()) return search.matches(item) ? (ObjectNode) item.get("Summary") : null;
      try {
        routing.forInternalRead(repo, "packageManifests/" + item.get("PackageIdentifier").asText());
        return item;
      } catch (RepositoryPathPolicy.Blocked denied) {
        return null;
      }
    }
  }
}
