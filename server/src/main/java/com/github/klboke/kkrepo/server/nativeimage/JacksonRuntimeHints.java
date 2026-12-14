package com.github.klboke.kkrepo.server.nativeimage;

import java.lang.reflect.Type;
import java.util.List;
import org.springframework.aot.hint.BindingReflectionHintsRegistrar;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.util.ClassUtils;

/** Jackson binding metadata for DTOs only reachable through dynamic JSON values. */
public final class JacksonRuntimeHints implements RuntimeHintsRegistrar {
  static final List<String> BINDING_TYPES =
      List.of(
          "com.github.klboke.kkrepo.server.statistics.StorageUsageResponse$BlobStoreUsage",
          "com.github.klboke.kkrepo.server.statistics.StorageUsageResponse$RepositoryUsage",
          "com.github.klboke.kkrepo.server.statistics.StorageStatisticsService$UsageSnapshot",
          "com.github.klboke.kkrepo.server.security.SecurityAuthorizationCache$AuthorizationSnapshot",
          "com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityPrivilegeRecord",
          "com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityRepositoryTargetRecord",
          "com.github.klboke.kkrepo.server.composer.ComposerProxyService$Route",
          "com.github.klboke.kkrepo.server.docker.DockerConnectorManager$Snapshot",
          "com.github.klboke.kkrepo.server.docker.DockerConnectorManager$ConnectorStatus",
          "com.github.klboke.kkrepo.server.docker.DockerConnectorManager$ConnectorTuning",
          "com.github.klboke.kkrepo.server.docker.DockerTlsBundles$BundleStatus",
          "com.github.klboke.kkrepo.server.docker.DockerTransferLimiter$Snapshot");

  @Override
  public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
    Type[] bindingTypes =
        BINDING_TYPES.stream()
            .map(type -> (Type) ClassUtils.resolveClassName(type, classLoader))
            .toArray(Type[]::new);
    new BindingReflectionHintsRegistrar().registerReflectionHints(hints.reflection(), bindingTypes);
  }
}
