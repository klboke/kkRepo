package com.github.klboke.kkrepo.server.settings;

import static com.github.klboke.kkrepo.server.support.BindingAssertions.assertRecordBinding;

import com.github.klboke.kkrepo.server.version.VersionUpdateController;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.annotation.ReflectiveRuntimeHintsRegistrar;

class ApplicationManagementRuntimeHintsTest {
  @Test
  void registersSettingsAndReleasePayloads() {
    var hints = new RuntimeHints();
    new ReflectiveRuntimeHintsRegistrar().registerRuntimeHints(
        hints, UiSettingsController.class,
        VersionUpdateController.class);
    for (var type : List.of(
        UiSettingsController.UiSettingsCommand.class,
        UiSettingsController.UiSettingsView.class,
        VersionUpdateController.VersionUpdateResponse.class)) {
      assertRecordBinding(hints, type);
    }
  }
}
