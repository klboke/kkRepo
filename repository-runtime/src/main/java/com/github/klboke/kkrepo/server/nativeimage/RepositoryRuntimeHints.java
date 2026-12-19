package com.github.klboke.kkrepo.server.nativeimage;

import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import com.github.klboke.kkrepo.server.cache.GroupMemberAssetCache;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheInfo;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import org.springframework.aot.hint.BindingReflectionHintsRegistrar;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;

/** JSON bindings used by shared metadata caches and repository snapshots. */
public final class RepositoryRuntimeHints implements RuntimeHintsRegistrar {
  @Override
  public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
    hints.resources().registerPattern("replication/index.html");
    new BindingReflectionHintsRegistrar().registerReflectionHints(hints.reflection(),
        AuthenticatedSubject.class, PermissionSubject.class, CachedAssetMetadata.class,
        CachedAssetMetadata.CachedBlob.class, GroupMemberAssetCache.Entry.class,
        NexusLikeCacheInfo.class, RepositoryRuntime.class);
  }
}
