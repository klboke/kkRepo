package com.github.klboke.kkrepo.server.npm;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.protocol.npm.NpmPackageId;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.cache.CacheInvalidation;
import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import com.github.klboke.kkrepo.server.cache.GroupCacheAssets;
import com.github.klboke.kkrepo.server.cache.GroupCachePolicy;
import com.github.klboke.kkrepo.server.cache.NexusCacheType;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheController;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheInfo;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Nexus-like cache metadata for npm group package roots.
 *
 * <p>The merged packument body itself is stored as a package-root asset/blob in the group
 * repository's blob store. The large JSON payload is intentionally not stored in process memory.
 * This class only coordinates freshness and invalidation, using the same cache-info semantics as proxy
 * metadata: cached assets are reusable while their cache token and max-age are still fresh, member
 * package changes unlink both matching group package-root variants, and group configuration
 * changes invalidate the group's metadata token.
 */
@Service
public class NpmGroupPackumentCache implements GroupCachePolicy {
  static final String SOURCE = "npm.packumentSource";
  private static final String VARIANT_ATTRIBUTE = "packumentVariant";
  private static final String TARBALL_PROJECTION_ATTRIBUTE = "npmTarballProjection";
  private static final String TARBALL_PROJECTION = "relative-v1";
  private static final String POLICY_VALID_UNTIL_ATTRIBUTE = "minimumReleaseAgeValidUntil";
  private static final Object PENDING_MEMBERS_KEY =
      NpmGroupPackumentCache.class.getName() + ".PENDING_MEMBERS";
  private static final Object PENDING_MEMBER_PACKAGES_KEY =
      NpmGroupPackumentCache.class.getName() + ".PENDING_MEMBER_PACKAGES";
  private static final Object PENDING_GROUPS_KEY =
      NpmGroupPackumentCache.class.getName() + ".PENDING_GROUPS";

  private final RepositoryDao repositoryDao;
  private final AssetDao assetDao;
  private final AssetMetadataCache assetMetadataCache;
  private final NexusLikeCacheController cacheController;
  private final GroupCacheAssets caches;
  private final boolean enabled;

  public NpmGroupPackumentCache(
      RepositoryDao repositoryDao,
      AssetDao assetDao,
      AssetMetadataCache assetMetadataCache,
      NexusLikeCacheController cacheController,
      GroupCacheAssets caches,
      @Value("${kkrepo.cache.npm-group-packument.enabled:true}") boolean enabled) {
    this.repositoryDao = repositoryDao;
    this.assetDao = assetDao;
    this.assetMetadataCache = assetMetadataCache;
    this.cacheController = cacheController;
    this.caches = caches;
    this.enabled = enabled;
  }

  public boolean enabled() {
    return enabled;
  }

  public Optional<CachedAssetMetadata> findFresh(
      RepositoryRuntime group,
      NpmPackageId packageId,
      Instant now) {
    return findFresh(group, packageId, NpmPackumentVariant.FULL, now);
  }

  public Optional<CachedAssetMetadata> findFresh(
      RepositoryRuntime group,
      NpmPackageId packageId,
      NpmPackumentVariant variant,
      Instant now) {
    if (!enabled) {
      return Optional.empty();
    }
    String path = variant.cachePath(packageId);
    Optional<CachedAssetMetadata> cached = assetMetadataCache.find(
        group.id(),
        path,
        () -> AssetMetadataCache.Loaded.from(
            assetDao.findAssetByPath(group.id(), path), assetDao));
    if (cached.isEmpty() || cached.get().blob() == null) {
      return Optional.empty();
    }
    CachedAssetMetadata snapshot = cached.get();
    if (!variant.assetKind().equals(snapshot.kind())) {
      return Optional.empty();
    }
    // Older replicas stored external context paths in the shared blob. Rebuild those snapshots
    // before extracting suffixes, including when an older writer replaces a blob during rollout.
    if (snapshot.attributes() == null
        || !TARBALL_PROJECTION.equals(snapshot.attributes().get(TARBALL_PROJECTION_ATTRIBUTE))) {
      return Optional.empty();
    }
    Instant policyValidUntil = instantAttribute(
        snapshot.attributes(), POLICY_VALID_UNTIL_ATTRIBUTE);
    if (policyValidUntil != null && !now.isBefore(policyValidUntil)) {
      return Optional.empty();
    }
    NexusLikeCacheInfo cacheInfo = NexusLikeCacheInfo.fromAttributes(snapshot.attributes()).orElse(null);
    if (cacheController.isStale(
        group.id(),
        NexusCacheType.METADATA,
        cacheInfo,
        group.effectiveMetadataMaxAgeMinutesOrDefault(),
        now)) {
      return Optional.empty();
    }
    return cached;
  }

  public Map<String, Object> freshAttributes(RepositoryRuntime group, Instant now) {
    return freshAttributes(group, now, NpmPackumentVariant.FULL);
  }

  public Map<String, Object> freshAttributes(
      RepositoryRuntime group,
      Instant now,
      NpmPackumentVariant variant) {
    return freshAttributes(group, now, variant, null);
  }

  public Map<String, Object> freshAttributes(
      RepositoryRuntime group,
      Instant now,
      NpmPackumentVariant variant,
      Instant minimumReleaseAgeValidUntil) {
    if (!enabled) {
      return Map.of();
    }
    Map<String, Object> base = new LinkedHashMap<>();
    base.put(VARIANT_ATTRIBUTE, variant.name());
    base.put(TARBALL_PROJECTION_ATTRIBUTE, TARBALL_PROJECTION);
    if (minimumReleaseAgeValidUntil != null) {
      base.put(POLICY_VALID_UNTIL_ATTRIBUTE, minimumReleaseAgeValidUntil.toString());
    }
    return NexusLikeCacheInfo.applyToAttributes(
        base,
        cacheController.current(group.id(), NexusCacheType.METADATA, now));
  }

  public Instant minimumReleaseAgeValidUntil(CachedAssetMetadata metadata) {
    return metadata == null
        ? null
        : instantAttribute(metadata.attributes(), POLICY_VALID_UNTIL_ATTRIBUTE);
  }

  private static Instant instantAttribute(Map<String, Object> attributes, String name) {
    if (attributes == null) {
      return null;
    }
    Object value = attributes.get(name);
    if (value == null || value.toString().isBlank()) {
      return null;
    }
    try {
      return Instant.parse(value.toString());
    } catch (RuntimeException ignored) {
      return null;
    }
  }

  /**
   * Invalidate all cached package roots in every group containing {@code memberRepositoryId}.
   * Used for repository-level changes where the affected package id is not known.
   */
  public void invalidateMemberAfterCommit(long memberRepositoryId) {
    if (!enabled) {
      return;
    }
    deferInvalidation(PENDING_MEMBERS_KEY, memberRepositoryId, this::invalidateMemberGroups);
  }

  /** Also release old cache rows when new cache fills are disabled. */
  public void invalidateMemberPackageAfterCommit(long memberRepositoryId, String packageId) {
    if (packageId == null || packageId.isBlank()) {
      invalidateMemberAfterCommit(memberRepositoryId);
      return;
    }
    deferInvalidation(
        PENDING_MEMBER_PACKAGES_KEY,
        new MemberPackageInvalidation(memberRepositoryId, packageId),
        this::invalidateMemberPackage);
  }

  /**
   * Invalidate the group's metadata token, then recursively invalidate ancestor group tokens.
   * Used after membership, online flag, or storage configuration changes.
   */
  public void invalidateGroupAfterCommit(long groupId) {
    if (!enabled) {
      return;
    }
    deferInvalidation(PENDING_GROUPS_KEY, groupId, this::invalidateGroupAndAncestors);
  }

  private void invalidateMemberGroups(long memberRepositoryId) {
    invalidateMemberGroups(memberRepositoryId, new HashSet<>());
  }

  private void invalidateMemberGroups(long memberRepositoryId, Set<Long> visited) {
    for (RepositoryRecord group : repositoryDao.listGroupsContaining(memberRepositoryId)) {
      Long groupId = group.id();
      if (groupId == null || !visited.add(groupId)) {
        continue;
      }
      invalidateGroupToken(groupId);
      invalidateMemberGroups(groupId, visited);
    }
  }

  private void invalidateMemberPackage(MemberPackageInvalidation invalidation) {
    invalidateMemberPackage(invalidation.memberRepositoryId(), invalidation.packageId(), new HashSet<>());
  }

  private void invalidateMemberPackage(long memberRepositoryId, String packageId, Set<Long> visited) {
    for (RepositoryRecord group : repositoryDao.listGroupsContaining(memberRepositoryId)) {
      Long groupId = group.id();
      if (groupId == null || !visited.add(groupId)) {
        continue;
      }
      if (group.format() == format()) invalidateGroupPackage(group, packageId);
      invalidateMemberPackage(groupId, packageId, visited);
    }
  }

  private void invalidateGroupAndAncestors(long groupId) {
    invalidateGroupAndAncestors(groupId, new HashSet<>());
  }

  private void invalidateGroupAndAncestors(long groupId, Set<Long> visited) {
    if (!visited.add(groupId)) {
      return;
    }
    invalidateGroupToken(groupId);
    for (RepositoryRecord parent : repositoryDao.listGroupsContaining(groupId)) {
      Long parentId = parent.id();
      if (parentId != null) {
        invalidateGroupAndAncestors(parentId, visited);
      }
    }
  }

  private void invalidateGroupToken(long groupId) {
    cacheController.invalidateAfterCommit(groupId, NexusCacheType.METADATA);
  }

  private void invalidateGroupPackage(RepositoryRecord group, String packageId) {
    // Callers pass the stored package identity. Decoding it again could evict a different name.
    for (NpmPackumentVariant variant : NpmPackumentVariant.values()) {
      caches.evict(group, variant.cachePathForId(packageId), row -> variant.assetKind().equals(row.kind()));
    }
  }

  @Override
  public RepositoryFormat format() {
    return RepositoryFormat.NPM;
  }

  @Override
  public String memberPath(AssetRecord cache) {
    if (!NpmPackumentVariant.FULL.assetKind().equals(cache.kind())
        && !NpmPackumentVariant.INSTALL_V1.assetKind().equals(cache.kind())) return null;
    // Both group representations are derived from the same full root in hosted/proxy members.
    Object id = cache.attributes() == null ? null : cache.attributes().get("packageId");
    return id == null ? cache.path() : id.toString();
  }

  @Override
  public boolean matchesMember(AssetRecord cache, AssetRecord member) {
    return NpmPackumentVariant.FULL.assetKind().equals(member.kind())
        && !NexusLikeCacheInfo.fromAttributes(cache.attributes())
            .map(NexusLikeCacheInfo::invalidated).orElse(false);
  }

  private <T> void deferInvalidation(Object resourceKey, T item, Consumer<T> action) {
    CacheInvalidation.beforeCommit(new InvalidationKey(resourceKey, item), () -> action.accept(item));
  }

  private record InvalidationKey(Object owner, Object item) {}

  private record MemberPackageInvalidation(long memberRepositoryId, String packageId) {}
}
