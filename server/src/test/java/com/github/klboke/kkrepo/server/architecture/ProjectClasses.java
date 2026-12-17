package com.github.klboke.kkrepo.server.architecture;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;

/** Share the production bytecode import across the server's architectural tests. */
final class ProjectClasses {
  static final String ROOT = "com.github.klboke.kkrepo";
  static final JavaClasses ALL_PROJECT_CLASSES = new ClassFileImporter()
      .withImportOption(new ImportOption.DoNotIncludeTests())
      .importPackages(ROOT);

  private ProjectClasses() {}
}
