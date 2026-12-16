package com.github.klboke.kkrepo.server.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.server.KkRepoApplication;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.context.annotation.Configuration;

class ServerAssemblyArchitectureTest {
  @Test
  void applicationOutputContainsOnlyBootstrapConfigurationAndNativeHints() {
    // The runtimes share the server package, so inspect only the application's own build output.
    var source = KkRepoApplication.class.getProtectionDomain().getCodeSource();
    var classes = new ClassFileImporter().importUrl(source.getLocation());
    assertTrue(classes.contain(KkRepoApplication.class));

    var connectionSupport = Set.of(
        "com.github.klboke.kkrepo.server.config.DatabaseAuthenticationPostProcessor",
        "com.github.klboke.kkrepo.server.config.RdsIamConnectionSettings",
        "com.github.klboke.kkrepo.server.config.RdsIamCredentialsProvider");
    var unexpected = new TreeSet<String>();
    for (var type : classes) {
      if (!type.isTopLevelClass() || type.isEquivalentTo(KkRepoApplication.class)
          || type.isAnnotatedWith(Configuration.class) || type.isAssignableTo(RuntimeHintsRegistrar.class)
          || connectionSupport.contains(type.getName())) {
        continue;
      }
      unexpected.add(type.getName());
    }
    assertEquals(Set.of(), unexpected, "Place business services in their owning runtime modules");
  }
}
