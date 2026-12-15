package com.github.klboke.kkrepo.server.catalog;

import org.springframework.aot.hint.BindingReflectionHintsRegistrar;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;

/** Management payloads and settings shared by the repository API and catalog consumers. */
public final class RepositoryCatalogHints implements RuntimeHintsRegistrar {
  @Override
  public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
    new BindingReflectionHintsRegistrar().registerReflectionHints(hints.reflection(),
        RepositoryView.class, RepositoryCommands.CreateCommand.class, RepositoryCommands.UpdateCommand.class);
  }
}
