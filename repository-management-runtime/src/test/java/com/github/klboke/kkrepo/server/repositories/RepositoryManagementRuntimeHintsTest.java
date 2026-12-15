package com.github.klboke.kkrepo.server.repositories;

import static com.github.klboke.kkrepo.server.support.BindingAssertions.assertRecordBinding;

import com.github.klboke.kkrepo.server.routingrules.RoutingRuleController;
import com.github.klboke.kkrepo.server.routingrules.RoutingRuleService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.annotation.ReflectiveRuntimeHintsRegistrar;

class RepositoryManagementRuntimeHintsTest {
  @Test
  void registersRepositoryActionsAndRoutingRulePayloads() {
    var hints = new RuntimeHints();
    new ReflectiveRuntimeHintsRegistrar().registerRuntimeHints(
        hints, RepositoriesController.class, RoutingRuleController.class);
    for (var type : List.of(
        RepositoriesController.MembersRequest.class,
        RepositoriesController.AptRebuildRequest.class,
        RepositoriesController.AptSigningKeyRequest.class,
        RepositoriesController.AlpineRebuildRequest.class,
        RepositoriesController.AlpineSigningKeyRequest.class,
        RoutingRuleService.Configuration.class,
        RoutingRuleService.Preview.class,
        RoutingRuleService.PreviewResult.class)) {
      assertRecordBinding(hints, type);
    }
  }
}
