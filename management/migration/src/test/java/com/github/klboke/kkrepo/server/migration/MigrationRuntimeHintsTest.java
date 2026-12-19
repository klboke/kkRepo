package com.github.klboke.kkrepo.server.migration;

import static com.github.klboke.kkrepo.server.support.BindingAssertions.assertRecordBinding;

import com.github.klboke.kkrepo.migration.nexus.NexusApiMigrationService.NexusMigrationPreflight;
import com.github.klboke.kkrepo.migration.nexus.NexusApiMigrationService.NexusMigrationResult;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.annotation.ReflectiveRuntimeHintsRegistrar;

class MigrationRuntimeHintsTest {
  @Test
  void registersMigrationCommandsAndResults() {
    var hints = new RuntimeHints();
    new ReflectiveRuntimeHintsRegistrar().registerRuntimeHints(hints, NexusMigrationController.class);
    for (var type : List.of(
        NexusMigrationController.NexusMigrationCommand.class,
        NexusMigrationController.RepositoryDataMigrationCommand.class,
        NexusMigrationPreflight.class,
        NexusMigrationResult.class,
        RepositoryDataMigrationService.RepositoryDataMigrationStatus.class,
        RepositoryDataMigrationService.RepositoryDataMigrationRepositoryStatus.class)) {
      assertRecordBinding(hints, type);
    }
  }
}
