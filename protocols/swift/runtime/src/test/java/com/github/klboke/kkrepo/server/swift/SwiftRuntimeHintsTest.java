package com.github.klboke.kkrepo.server.swift;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.persistence.jdbc.api.SwiftRegistryDao;
import com.github.klboke.kkrepo.protocol.swift.SwiftIdentifiers;
import com.github.klboke.kkrepo.protocol.swift.SwiftPublishResponse;
import com.github.klboke.kkrepo.protocol.swift.SwiftReleaseList;
import com.github.klboke.kkrepo.protocol.swift.SwiftReleaseMetadata;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.annotation.ReflectiveRuntimeHintsRegistrar;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;

class SwiftRuntimeHintsTest {
  @Test
  void registersConstructorsAndAccessorsForBoundRecords() throws ReflectiveOperationException {
    var hints = new RuntimeHints();
    new ReflectiveRuntimeHintsRegistrar().registerRuntimeHints(hints, SwiftService.class);
    var reflection = RuntimeHintsPredicates.reflection();
    for (Class<?> record : List.of(
        SwiftResponseCache.Snapshot.class,
        SwiftPublishResponse.class,
        SwiftIdentifiers.class,
        SwiftReleaseList.class,
        SwiftReleaseMetadata.class,
        SwiftRegistryDao.ProxyTag.class)) {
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
