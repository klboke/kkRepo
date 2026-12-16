package com.github.klboke.kkrepo.server.nativeimage;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import com.github.klboke.kkrepo.server.cache.GroupMemberAssetCache;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheInfo;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;

class RepositoryRuntimeHintsTest {
  @Test
  void registersConstructorsAndAccessorsForCachedRecords() throws ReflectiveOperationException {
    var hints = new RuntimeHints();
    new RepositoryRuntimeHints().registerHints(hints, getClass().getClassLoader());
    var reflection = RuntimeHintsPredicates.reflection();
    for (Class<?> record : List.of(AuthenticatedSubject.class, PermissionSubject.class,
        CachedAssetMetadata.class, CachedAssetMetadata.CachedBlob.class,
        GroupMemberAssetCache.Entry.class, NexusLikeCacheInfo.class, RepositoryRuntime.class)) {
      var components = record.getRecordComponents();
      var parameters = Arrays.stream(components).map(RecordComponent::getType).toArray(Class<?>[]::new);
      assertTrue(reflection.onConstructorInvocation(record.getDeclaredConstructor(parameters)).test(hints),
          record.getName());
      for (var component : components) {
        assertTrue(reflection.onMethodInvocation(component.getAccessor()).test(hints),
            component.getAccessor().toString());
      }
    }
  }
}
