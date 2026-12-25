package com.github.klboke.kkrepo.server.runtime;

import com.github.klboke.kkrepo.core.RepositoryAttributes;
import com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxyConfig;
import com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxySettings;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.cache.LocalCache;
import com.github.klboke.kkrepo.cache.LocalCacheFactory;
import com.github.klboke.kkrepo.cache.SharedCache;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Resolves repositories into runtime snapshots shared by protocol services.
 *
 * <p>Resolution is cheap in itself but {@code mvn} clients fire hundreds of requests per build,
 * each of which would otherwise trigger one {@code SELECT repository} and (for groups) one
 * {@code SELECT repository_member} + N member resolutions. To absorb that fan-out without
 * sacrificing the "no in-memory state that diverges between replicas" rule, we cache resolved
 * runtimes and repository records in typed node-local caches for a short TTL (default 30s).
 * The typed hot tier avoids serializing and deserializing the same immutable runtime on every
 * request; the existing {@link SharedCache} entry remains a recoverable second-level cache during
 * rolling upgrades. Repository writers clear the local entry on demand
 * so changes from this replica propagate immediately, and publish a {@code repository} catalog
 * broadcast so sibling replicas flush their cached runtimes within the broadcast poll interval. The
 * TTL remains a safety net for missed broadcasts.
 */
@Component
public class RepositoryRuntimeRegistry {
  private static final String CACHE_NAMESPACE = "repository-runtime";
  private static final String MISSING = "__missing__";
  // Must match RepositoryCatalogCache.CATALOG_NAME — a single repository mutation broadcast both
  // refreshes the catalog snapshot and flushes these cached runtimes on every replica.
  private static final String REPOSITORY_CATALOG_NAME = "repository";

  private RepositoryRuntimeProjection routingPolicy;

  @Autowired
  void setRoutingPolicy(RepositoryRuntimeProjection policy) {
    this.routingPolicy = policy;
  }

  private OutboundProxySettings outboundProxySettings;

  @Autowired
  void setOutboundProxySettings(OutboundProxySettings settings) {
    this.outboundProxySettings = settings;
  }

  private RepositoryRuntime resolveRoutes(RuntimeTemplate template) {
    RepositoryRuntime runtime = template.bind(outboundProxySettings);
    return routingPolicy == null ? runtime : routingPolicy.project(runtime);
  }

  private final RepositoryDao repositoryDao;
  private final Duration ttl;
  private final SharedCache cache;
  private final ObjectMapper objectMapper;
  private final CatalogCacheBroadcaster broadcaster;
  private final LocalCache<String, Stamped<Optional<RuntimeTemplate>>> localRuntimes;
  private final LocalCache<String, Stamped<Optional<RepositoryRecord>>> localRecordsByName;
  private final LocalCache<Long, Stamped<RepositoryRecord>> localRecordsById;
  /** Former name to repository ID. Only the ID is cached, so an alias never carries stale settings. */
  private final LocalCache<String, Stamped<Optional<Long>>> localAliases;
  private final AtomicBoolean subscribed = new AtomicBoolean();
  private final AtomicLong configurationVersion = new AtomicLong();
  private final AtomicLong flushes = new AtomicLong();

  /**
   * A cached value and the number of full flushes seen before it was read from the database. A value
   * is only used while that number is current. Otherwise a request that overlaps a rename could
   * cache the former name again after the flush, and refuse valid clients until the TTL.
   */
  private record Stamped<T>(long flush, T value) {
  }

  private static <K, T> T cached(LocalCache<K, Stamped<T>> cache, K key, long flush) {
    Stamped<T> entry = cache.getIfPresent(key);
    return entry == null || entry.flush() != flush ? null : entry.value();
  }

  @Autowired
  public RepositoryRuntimeRegistry(
      RepositoryDao repositoryDao,
      SharedCache cache,
      ObjectMapper objectMapper,
      ObjectProvider<CatalogCacheBroadcaster> broadcasterProvider,
      @Value("${kkrepo.maven.runtime-cache-ttl-seconds:30}") long ttlSeconds) {
    this(repositoryDao, cache, objectMapper,
        broadcasterProvider == null ? null : broadcasterProvider.getIfAvailable(), ttlSeconds);
  }

  RepositoryRuntimeRegistry(
      RepositoryDao repositoryDao,
      SharedCache cache,
      ObjectMapper objectMapper,
      CatalogCacheBroadcaster broadcaster,
      long ttlSeconds) {
    this.repositoryDao = repositoryDao;
    this.cache = cache;
    this.objectMapper = objectMapper;
    this.broadcaster = broadcaster;
    this.ttl = Duration.ofSeconds(Math.max(0, ttlSeconds));
    Duration localTtl = this.ttl.isZero() ? Duration.ofSeconds(1) : this.ttl;
    this.localRuntimes = LocalCacheFactory.standard()
        .<String, Stamped<Optional<RuntimeTemplate>>>builder("repository-runtimes")
        .expireAfterWrite(localTtl)
        .maximumSize(100_000)
        .build();
    this.localRecordsByName = LocalCacheFactory.standard()
        .<String, Stamped<Optional<RepositoryRecord>>>builder("repository-records-by-name")
        .expireAfterWrite(localTtl)
        .maximumSize(100_000)
        .build();
    this.localRecordsById = LocalCacheFactory.standard()
        .<Long, Stamped<RepositoryRecord>>builder("repository-records-by-id")
        .expireAfterWrite(localTtl)
        .maximumSize(100_000)
        .build();
    this.localAliases = LocalCacheFactory.standard()
        .<String, Stamped<Optional<Long>>>builder("repository-aliases")
        .expireAfterWrite(localTtl)
        .maximumSize(100_000)
        .build();
  }

  public RepositoryRuntimeRegistry(RepositoryDao repositoryDao, long ttlSeconds) {
    this.repositoryDao = repositoryDao;
    this.cache = null;
    this.objectMapper = new ObjectMapper();
    this.broadcaster = null;
    this.ttl = Duration.ofSeconds(Math.max(0, ttlSeconds));
    Duration localTtl = this.ttl.isZero() ? Duration.ofSeconds(1) : this.ttl;
    this.localRuntimes = LocalCacheFactory.standard()
        .<String, Stamped<Optional<RuntimeTemplate>>>builder("repository-runtimes")
        .expireAfterWrite(localTtl)
        .maximumSize(100_000)
        .build();
    this.localRecordsByName = LocalCacheFactory.standard()
        .<String, Stamped<Optional<RepositoryRecord>>>builder("repository-records-by-name")
        .expireAfterWrite(localTtl)
        .maximumSize(100_000)
        .build();
    this.localRecordsById = LocalCacheFactory.standard()
        .<Long, Stamped<RepositoryRecord>>builder("repository-records-by-id")
        .expireAfterWrite(localTtl)
        .maximumSize(100_000)
        .build();
    this.localAliases = LocalCacheFactory.standard()
        .<String, Stamped<Optional<Long>>>builder("repository-aliases")
        .expireAfterWrite(localTtl)
        .maximumSize(100_000)
        .build();
  }

  /**
   * Resolve a current name, then a former one. The runtime always carries the current name, which
   * is the only name used for authorization.
   */
  public Optional<RepositoryRuntime> resolve(String name) {
    Optional<RuntimeTemplate> direct = resolveUnfiltered(name);
    if (direct.isEmpty() || !direct.get().runtime().name().equals(name)) {
      Optional<RepositoryRuntime> renamed = aliasTarget(name).flatMap(this::resolveById);
      if (renamed.isPresent()) return renamed;
    }
    return direct.map(this::resolveRoutes);
  }

  /** Whether {@code name} reaches this repository as a former name. */
  public boolean isAlias(String name, RepositoryRecord repository) {
    return !repository.name().equals(name)
        && aliasTarget(name).filter(id -> id.equals(repository.id())).isPresent();
  }

  private Optional<Long> aliasTarget(String name) {
    long flush = flushes.get();
    if (!ttl.isZero()) {
      Optional<Long> cached = cached(localAliases, name, flush);
      if (cached != null) return cached;
    }
    Optional<Long> target = repositoryDao.findByAlias(name).map(RepositoryRecord::id);
    if (!ttl.isZero()) localAliases.put(name, new Stamped<>(flush, target));
    return target;
  }

  private Optional<RuntimeTemplate> resolveUnfiltered(String name) {
    long flush = flushes.get();
    if (ttl.isZero() || cache == null) {
      return resolveFresh(name, flush);
    }
    Optional<RuntimeTemplate> local = cached(localRuntimes, name, flush);
    if (local != null) {
      return local;
    }
    Optional<Optional<RuntimeTemplate>> cached = readCached(name, flush);
    if (cached.isPresent()) {
      localRuntimes.put(name, new Stamped<>(flush, cached.get()));
      return cached.get();
    }
    // Multiple concurrent misses on the same name are acceptable; the cache only holds a
    // recoverable runtime snapshot.
    Optional<RuntimeTemplate> resolved = resolveFresh(name, flush);
    if (resolved.isEmpty() || !containsCredentials(resolved.get().runtime())) {
      writeCached(name, resolved, flush);
    }
    return resolved;
  }

  @Transactional(readOnly = true)
  protected Optional<RuntimeTemplate> resolveFresh(String name, long flush) {
    return repositoryDao.findByName(name).map(record -> {
      RuntimeTemplate template = template(record);
      if (!ttl.isZero() && !containsCredentials(template.runtime()) && !containsProxySecret(record)) {
        cacheRecord(record, flush);
      }
      return template;
    });
  }

  /** Resolve directly from durable repository and ordered-member rows, bypassing both cache tiers. */
  @Transactional(readOnly = true)
  public Optional<RepositoryRuntime> resolveFreshById(long id) {
    return repositoryDao.findById(id)
        .map(this::template)
        .map(this::resolveRoutes);
  }

  /**
   * Resolve a record already loaded by the request security filter. This avoids a second
   * repository SELECT in the controller while preserving the same runtime snapshot and
   * invalidation rules used by name-based resolution.
   */
  public Optional<RepositoryRuntime> resolve(RepositoryRecord record) {
    if (record == null) return Optional.empty();
    long flush = flushes.get();
    boolean current = false;
    if (!ttl.isZero()) {
      current = record.equals(cached(localRecordsById, record.id(), flush));
      Optional<RuntimeTemplate> cachedRuntime = cached(localRuntimes, record.name(), flush);
      if (current && cachedRuntime != null) {
        return cachedRuntime.map(this::resolveRoutes);
      }
    }
    RuntimeTemplate template = template(record);
    // The caller may have read this record before a flush. Only cache it if it is still current.
    if (!ttl.isZero() && !containsCredentials(template.runtime()) && !containsProxySecret(record)
        && (current || repositoryDao.findById(record.id()).filter(record::equals).isPresent())) {
      cacheRecord(record, flush);
      writeCached(record.name(), Optional.of(template), flush);
    }
    return Optional.of(resolveRoutes(template));
  }

  /** Lookup by current or former name, used by request filters before protocol dispatch. */
  public Optional<RepositoryRecord> findRecordByName(String name) {
    Optional<RepositoryRecord> direct = findRecordByCurrentName(name);
    if (direct.isPresent() && direct.get().name().equals(name)) return direct;
    Optional<RepositoryRecord> renamed = aliasTarget(name).flatMap(this::findRecordById);
    return renamed.isPresent() ? renamed : direct;
  }

  private Optional<RepositoryRecord> findRecordByCurrentName(String name) {
    long flush = flushes.get();
    if (!ttl.isZero()) {
      Optional<RepositoryRecord> cached = cached(localRecordsByName, name, flush);
      if (cached != null) return cached;
    }
    Optional<RepositoryRecord> loaded = repositoryDao.findByName(name);
    if (!ttl.isZero()) {
      if (loaded.isEmpty()) {
        localRecordsByName.put(name, new Stamped<>(flush, Optional.empty()));
      } else if (!containsProxySecret(loaded.get())) {
        cacheRecord(loaded.get(), flush);
      }
    }
    return loaded;
  }

  /** ID-keyed durable record lookup used by format-specific configuration caches. */
  public Optional<RepositoryRecord> findRecordById(long id) {
    long flush = flushes.get();
    if (!ttl.isZero()) {
      RepositoryRecord cached = cached(localRecordsById, id, flush);
      if (cached != null) return Optional.of(cached);
    }
    Optional<RepositoryRecord> loaded = repositoryDao.findById(id);
    if (!ttl.isZero()) {
      loaded.filter(record -> !containsProxySecret(record)).ifPresent(record -> cacheRecord(record, flush));
    }
    return loaded;
  }

  /** Changes whenever this replica flushes repository configuration. */
  public long configurationVersion() {
    return configurationVersion.get();
  }

  /** ID-keyed lookup used by background workers (e.g. metadata rebuild) that hold a repo id. */
  @Transactional(readOnly = true)
  public Optional<RepositoryRuntime> resolveById(long id) {
    return findRecordById(id).flatMap(this::resolve);
  }

  /**
   * Subscribe to the shared {@code repository} catalog broadcast. {@code RepositoryService}
   * publishes a refresh on every repository create/update/delete/member change, so sibling replicas
   * flush their cached runtimes within the broadcast poll interval instead of waiting on the TTL.
   * The mutating replica still clears immediately via {@link #invalidate(String)}; the TTL remains a
   * missed-broadcast safety net.
   */
  @EventListener(ApplicationReadyEvent.class)
  public void subscribeToCatalogBroadcast() {
    if (broadcaster == null || !subscribed.compareAndSet(false, true)) {
      return;
    }
    broadcaster.subscribe(REPOSITORY_CATALOG_NAME, this::invalidateAll);
  }

  /** Drop a single cached entry — called by {@code RepositoryService} on create/update/delete. */
  public void invalidate(String name) {
    configurationVersion.incrementAndGet();
    if (name != null) {
      localAliases.invalidate(name);
      localRuntimes.invalidate(name);
      Stamped<Optional<RepositoryRecord>> cached = localRecordsByName.getIfPresent(name);
      localRecordsByName.invalidate(name);
      if (cached != null) {
        cached.value().map(RepositoryRecord::id).ifPresent(localRecordsById::invalidate);
      }
      localRecordsById.asMap().entrySet().removeIf(entry -> name.equals(entry.getValue().value().name()));
    }
    if (cache != null && name != null) cache.evict(CACHE_NAMESPACE, name);
  }

  /**
   * Drop the whole cache. Invoked on a catalog broadcast (any repository mutation), for bulk
   * changes, and as a safety net in tests.
   */
  public void invalidateAll() {
    configurationVersion.incrementAndGet();
    flushes.incrementAndGet(); // Makes every cached value stale at once. Clearing only frees memory.
    localRuntimes.invalidateAll();
    localRecordsByName.invalidateAll();
    localRecordsById.invalidateAll();
    localAliases.invalidateAll();
    if (cache != null) cache.evictByPrefix(CACHE_NAMESPACE, "");
  }

  private Optional<Optional<RuntimeTemplate>> readCached(String name, long flush) {
    Optional<String> cached = cache.getString(CACHE_NAMESPACE, name);
    if (cached.isEmpty() || !cached.get().startsWith(flush + ":")) {
      return Optional.empty();
    }
    String payload = cached.get().substring(cached.get().indexOf(':') + 1);
    if (MISSING.equals(payload)) {
      return Optional.of(Optional.empty());
    }
    try {
      RepositoryRuntime runtime = objectMapper.readValue(payload, RepositoryRuntime.class);
      return Optional.of(Optional.of(new RuntimeTemplate(runtime, Set.of())));
    } catch (JsonProcessingException e) {
      cache.evict(CACHE_NAMESPACE, name);
      return Optional.empty();
    }
  }

  private void writeCached(String name, Optional<RuntimeTemplate> template, long flush) {
    localRuntimes.put(name, new Stamped<>(flush, template));
    // Keep inheritance local. A replica reading the legacy JSON shape would treat an
    // unbound proxy as DIRECT. Never serialize a resolved system proxy or its credentials.
    if (cache == null || (template.isPresent() && !template.get().inherited().isEmpty())) return;
    if (template.isEmpty()) {
      cache.putString(CACHE_NAMESPACE, name, flush + ":" + MISSING, ttl);
      return;
    }
    try {
      cache.putString(CACHE_NAMESPACE, name,
          flush + ":" + objectMapper.writeValueAsString(template.get().runtime()), ttl);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("Failed caching repository runtime " + name, e);
    }
  }

  private void cacheRecord(RepositoryRecord record, long flush) {
    localRecordsByName.put(record.name(), new Stamped<>(flush, Optional.of(record)));
    localRecordsById.put(record.id(), new Stamped<>(flush, record));
  }

  private static boolean containsProxySecret(RepositoryRecord record) {
    Map<String, Object> attrs = record.attributes() == null ? Map.of() : record.attributes();
    Object proxyRaw = attrs.get("proxy");
    if (!(proxyRaw instanceof Map<?, ?> proxy)) return false;
    return nonBlank(proxy.get("remotePassword"))
        || nonBlank(proxy.get("remoteBearerToken"))
        || nonBlank(proxy.get("outboundProxyPassword"));
  }

  private static boolean nonBlank(Object value) {
    return value != null && !value.toString().isBlank();
  }

  /**
   * Cache only the catalog structure. One resolution, including all nested groups, sees one
   * database revision. A subsequent resolution on any replica picks up a change immediately,
   * even when the system proxy was previously disabled.
   */
  private record RuntimeTemplate(RepositoryRuntime runtime, Set<Long> inherited) {
    RepositoryRuntime bind(OutboundProxySettings settings) {
      return inherited.isEmpty() ? runtime : bind(runtime, settings.runtimeProxy());
    }

    private RepositoryRuntime bind(RepositoryRuntime node, OutboundProxyConfig system) {
      if (inherited.contains(node.id())) {
        return node.withRouting(node.members(), system);
      }
      if (node.members().isEmpty()) return node;
      return node.withMembers(node.members().stream().map(member -> bind(member, system)).toList());
    }
  }

  private RuntimeTemplate template(RepositoryRecord record) {
    Set<Long> inherited = new HashSet<>();
    RepositoryRuntime root = toRuntime(record, new HashSet<>(), inherited);
    return new RuntimeTemplate(root, Set.copyOf(inherited));
  }

  private RepositoryRuntime toRuntime(RepositoryRecord record, Set<Long> resolving, Set<Long> inherited) {
    Map<String, Object> attrs = record.attributes() == null ? Map.of() : record.attributes();
    Object proxyRaw = attrs.get("proxy");
    Object rawRaw = attrs.get("raw");
    Object dockerRaw = attrs.get("docker");
    Object cargoRaw = attrs.get("cargo");

    Integer contentMaxAge = null;
    Integer metadataMaxAge = null;
    Integer minimumReleaseAge = null;
    Boolean autoBlock = null;
    String proxyRemoteUsername = null;
    String proxyRemotePassword = null;
    String proxyRemoteBearerToken = null;
    Set<String> allowedRedirectHosts = Set.of();
    OutboundProxyConfig outboundProxy = null;
    if (proxyRaw instanceof Map<?, ?> proxyMap) {
      contentMaxAge = asInt(proxyMap.get("contentMaxAgeMinutes"));
      metadataMaxAge = asInt(proxyMap.get("metadataMaxAgeMinutes"));
      minimumReleaseAge = asInt(proxyMap.get("minimumReleaseAgeMinutes"));
      autoBlock = asBool(proxyMap.get("autoBlock"));
      Object username = proxyMap.get("remoteUsername");
      if (username != null && !username.toString().isBlank()) {
        proxyRemoteUsername = username.toString();
      }
      Object password = proxyMap.get("remotePassword");
      if (password != null && !password.toString().isBlank()) {
        proxyRemotePassword = password.toString();
      }
      Object bearerToken = proxyMap.get("remoteBearerToken");
      if (bearerToken != null && !bearerToken.toString().isBlank()) {
        proxyRemoteBearerToken = bearerToken.toString();
      }
      allowedRedirectHosts = asStringSet(proxyMap.get("allowedRedirectHosts"));
      outboundProxy = switch (OutboundProxyConfig.mode(proxyMap)) {
        case DIRECT -> null;
        case INHERIT -> {
          inherited.add(record.id());
          yield null;
        }
        case OVERRIDE -> OutboundProxyConfig.fromAttributes(proxyMap);
      };
    }
    String rawContentDisposition = null;
    if (rawRaw instanceof Map<?, ?> rawMap) {
      Object value = rawMap.get("contentDisposition");
      if (value != null && !value.toString().isBlank()) {
        rawContentDisposition = value.toString();
      }
    }
    Boolean dockerConnectorEnabled = null;
    Integer dockerConnectorPort = null;
    String dockerConnectorPublicUrl = null;
    if (dockerRaw instanceof Map<?, ?> dockerMap) {
      dockerConnectorEnabled = asBool(dockerMap.get("connectorEnabled"));
      dockerConnectorPort = asInt(dockerMap.get("connectorPort"));
      Object publicUrl = dockerMap.get("connectorPublicUrl");
      if (publicUrl != null && !publicUrl.toString().isBlank()) {
        dockerConnectorPublicUrl = publicUrl.toString();
      }
    }
    Boolean cargoRequireAuthentication = null;
    if (usesCargoAuthenticationHint(record) && cargoRaw instanceof Map<?, ?> cargoMap) {
      cargoRequireAuthentication = asBool(cargoMap.get("requireAuthentication"));
    }

    List<RepositoryRuntime> members = List.of();
    if (record.type() == RepositoryType.GROUP) {
      if (!resolving.add(record.id())) {
        members = List.of();
      } else {
        try {
          List<RepositoryRecord> rows = repositoryDao.listMembers(record.id());
          List<RepositoryRuntime> resolved = new ArrayList<>(rows.size());
          for (RepositoryRecord row : rows) {
            resolved.add(toRuntime(row, resolving, inherited));
          }
          members = List.copyOf(resolved);
        } finally {
          resolving.remove(record.id());
        }
      }
    }

    var conan = record.format() == com.github.klboke.kkrepo.core.RepositoryFormat.CONAN
        && record.type() != RepositoryType.GROUP
        ? RepositoryAttributes.conanOverrides(record.attributes()) : null;
    Map<?, ?> nexus = attrs.get("nexus") instanceof Map<?, ?> settings ? settings : Map.of();
    return new RepositoryRuntime(
        record.id(),
        record.name(),
        record.format(),
        record.type(),
        record.recipeName(),
        record.online(),
        record.blobStoreId(),
        record.writePolicy(),
        record.versionPolicy(),
        record.format() == RepositoryFormat.YUM && record.type() == RepositoryType.HOSTED
            ? RepositoryAttributes.yumDeployPolicy(attrs) : record.layoutPolicy(),
        record.strictContentTypeValidation(),
        record.proxyRemoteUrl(),
        contentMaxAge,
        metadataMaxAge,
        autoBlock,
        proxyRemoteUsername,
        proxyRemotePassword,
        proxyRemoteBearerToken,
        rawContentDisposition,
        dockerConnectorEnabled,
        dockerConnectorPort,
        dockerConnectorPublicUrl,
        cargoRequireAuthentication,
        members,
        outboundProxy,
        minimumReleaseAge,
        allowedRedirectHosts,
        proxyRaw instanceof Map<?, ?> proxyMap
            ? com.github.klboke.kkrepo.server.runtime.proxy.NtlmCredentials.fromAttributes(proxyMap) : null,
        record.format() == com.github.klboke.kkrepo.core.RepositoryFormat.YUM
            ? RepositoryAttributes.yumRepodataDepth(record.attributes()) : 0,
        conan == null ? null : conan.manifestMaxEntries(),
        conan == null ? null : conan.manifestMaxBytes(),
        proxyRaw instanceof Map<?, ?> proxyMap && Boolean.TRUE.equals(asBool(proxyMap.get("streamingEnabled"))),
        RepositoryAttributes.dockerWritableMember(attrs),
        asInt(nexus.get("negativeCacheMinutes")), asInt(nexus.get("timeout")));
  }

  private static Integer asInt(Object value) {
    if (value == null) return null;
    if (value instanceof Number n) return n.intValue();
    try {
      return Integer.parseInt(value.toString());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static Boolean asBool(Object value) {
    if (value == null) return null;
    if (value instanceof Boolean b) return b;
    return Boolean.parseBoolean(value.toString());
  }

  private static Set<String> asStringSet(Object value) {
    if (!(value instanceof Iterable<?> values)) return Set.of();
    LinkedHashSet<String> result = new LinkedHashSet<>();
    for (Object item : values) {
      if (item != null && !item.toString().isBlank()) result.add(item.toString());
    }
    return Set.copyOf(result);
  }

  private static boolean containsCredentials(RepositoryRuntime runtime) {
    if (runtime.proxyRemotePassword() != null && !runtime.proxyRemotePassword().isBlank()) {
      return true;
    }
    if (runtime.proxyRemoteBearerToken() != null && !runtime.proxyRemoteBearerToken().isBlank()) {
      return true;
    }
    if (runtime.outboundProxy() != null && nonBlank(runtime.outboundProxy().password())) {
      return true;
    }
    for (RepositoryRuntime member : runtime.members()) {
      if (containsCredentials(member)) {
        return true;
      }
    }
    return false;
  }

  private static boolean usesCargoAuthenticationHint(RepositoryRecord record) {
    return record.format() == RepositoryFormat.CARGO
        && (record.type() == RepositoryType.PROXY || record.type() == RepositoryType.GROUP);
  }
}
