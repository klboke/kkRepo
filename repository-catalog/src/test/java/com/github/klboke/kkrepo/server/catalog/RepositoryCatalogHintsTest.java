package com.github.klboke.kkrepo.server.catalog;

import static com.github.klboke.kkrepo.server.support.BindingAssertions.assertRecordBinding;

import com.github.klboke.kkrepo.server.statistics.StorageStatisticsService;
import com.github.klboke.kkrepo.server.statistics.StorageUsageResponse;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;

class RepositoryCatalogHintsTest {

  @Test
  void registersViewsCommandsAndNestedSettings() {
    ClassLoader classLoader = getClass().getClassLoader();
    RuntimeHints hints = new RuntimeHints();
    new RepositoryCatalogHints().registerHints(hints, classLoader);

    for (Class<?> type : List.of(
        RepositoryView.class, RepositoryCommands.CreateCommand.class, RepositoryCommands.UpdateCommand.class,
        RepositoryCommands.HostedSettings.class, RepositoryCommands.ProxySettings.class,
        RepositoryCommands.GroupSettings.class, RepositoryCommands.DockerSettings.class,
        StorageUsageResponse.BlobStoreUsage.class, StorageUsageResponse.RepositoryUsage.class,
        StorageStatisticsService.UsageSnapshot.class)) {
      assertRecordBinding(hints, type);
    }
  }
}
