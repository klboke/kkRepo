package com.github.klboke.kkrepo.server.cleanup;

import static com.github.klboke.kkrepo.server.support.BindingAssertions.assertRecordBinding;

import com.github.klboke.kkrepo.persistence.jdbc.api.CleanupPolicyDao;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.annotation.ReflectiveRuntimeHintsRegistrar;

class CleanupRuntimeHintsTest {
  @Test
  void registersPolicyScheduleRunAndProtectionPayloads() {
    var hints = new RuntimeHints();
    new ReflectiveRuntimeHintsRegistrar().registerRuntimeHints(
        hints, CleanupManagementController.class);
    for (var type : List.of(
        CleanupPolicyCapabilities.FormatCapability.class,
        CleanupPolicyService.PolicyCommand.class,
        CleanupPolicyService.PolicyPage.class,
        CleanupPolicyService.PolicyView.class,
        CleanupPolicyService.ScheduleCommand.class,
        CleanupPolicyService.SchedulePreview.class,
        CleanupRunService.RunCommand.class,
        CleanupRunService.RunPage.class,
        CleanupRunService.RunView.class,
        CleanupRunService.RunDetailView.class,
        CleanupPolicyDao.CleanupRun.class,
        CleanupPolicyDao.CleanupRunItem.class,
        CleanupPolicyDao.CleanupRunRepository.class,
        CleanupProtectionService.ProtectionCommand.class,
        CleanupProtectionService.ProtectionView.class)) {
      assertRecordBinding(hints, type);
    }
  }
}
