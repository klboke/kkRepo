package com.github.klboke.kkrepo.server.staging;

import com.github.klboke.kkrepo.staging.StagingService;
import com.github.klboke.kkrepo.server.security.StagingCredentialService;

import static com.github.klboke.kkrepo.server.support.BindingAssertions.assertRecordBinding;

import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingSessionRecord;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.annotation.ReflectiveRuntimeHintsRegistrar;

class StagingRuntimeHintsTest {
  @Test
  void registersStagingSessionViewsAndCredentials() {
    var hints = new RuntimeHints();
    new ReflectiveRuntimeHintsRegistrar().registerRuntimeHints(hints, StagingController.class);
    for (var type : List.of(
        StagingService.CreateSessionRequest.class,
        StagingService.UpdateSessionRequest.class,
        StagingService.StagingSessionView.class,
        StagingService.StagingRepositoryView.class,
        StagingService.StagingItemView.class,
        StagingService.StagingReport.class,
        StagingService.StagingWriteResult.class,
        StagingService.CreateResult.class,
        StagingService.StagingMetrics.class,
        StagingService.GroupChangeView.class,
        StagingController.AddRepositoryRequest.class,
        StagingController.GroupChangeRequest.class,
        StagingCredentialService.IssuedCredential.class,
        StagingSessionRecord.class)) {
      assertRecordBinding(hints, type);
    }
  }
}
