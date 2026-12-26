package com.github.klboke.kkrepo.core.blobstore;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Resolves a blob-store row to the {@link BlobStoreProvider} that owns it.
 *
 * <p>Rows that no provider claims fall back to {@link BlobStoreTypes#S3}. That preserves the
 * historical behaviour where "not a file store" implied S3, so existing rows written before
 * {@code type} was populated consistently keep resolving to the S3 adapter.
 */
public final class BlobStoreProviders {
  private final List<BlobStoreProvider> providers;
  private final Map<String, BlobStoreProvider> byType;
  private final String fallbackType;

  public BlobStoreProviders(Collection<BlobStoreProvider> providers) {
    this(providers, List.of(), BlobStoreTypes.S3);
  }

  public BlobStoreProviders(Collection<BlobStoreProvider> providers, String fallbackType) {
    this(providers, List.of(), fallbackType);
  }

  public BlobStoreProviders(
      Collection<BlobStoreProvider> builtins, Collection<BlobStoreProvider> plugins) {
    this(builtins, plugins, BlobStoreTypes.S3);
  }

  public BlobStoreProviders(
      Collection<BlobStoreProvider> builtins,
      Collection<BlobStoreProvider> plugins,
      String fallbackType) {
    this.fallbackType = BlobStoreDescriptor.normalize(fallbackType);
    // Built-ins are consulted before plugin providers: a row a built-in still claims through its
    // legacy engine attribute must stay with that built-in even when a plugin registers the row's
    // canonical type. Otherwise registering an extension for type "archive" would silently re-own
    // an existing archive/oss row that has always resolved to S3.
    List<BlobStoreProvider> builtinProviders =
        matchOrder(builtins == null ? List.of() : builtins, this.fallbackType);
    List<BlobStoreProvider> pluginProviders = plugins == null ? List.of() : plugins.stream()
        .sorted(Comparator.comparing(provider -> BlobStoreDescriptor.normalize(provider.type())))
        .toList();
    List<BlobStoreProvider> merged =
        new ArrayList<>(builtinProviders.size() + pluginProviders.size());
    merged.addAll(builtinProviders);
    merged.addAll(pluginProviders);
    this.providers = List.copyOf(merged);
    Map<String, BlobStoreProvider> index = new LinkedHashMap<>();
    for (BlobStoreProvider provider : this.providers) {
      index.putIfAbsent(BlobStoreDescriptor.normalize(provider.type()), provider);
    }
    this.byType = Map.copyOf(index);
  }

  /**
   * Fixes the order providers are asked in, independent of Spring's bean order. A row may name one
   * backend in {@code type} and another in its legacy {@code engine} attribute, and then more than
   * one provider claims it. Specific providers are consulted by type name and the fallback
   * provider last, which keeps the historical rule that a file engine wins over an S3 type.
   */
  private static List<BlobStoreProvider> matchOrder(
      Collection<BlobStoreProvider> providers, String fallbackType) {
    return providers.stream()
        .sorted(Comparator
            .comparing((BlobStoreProvider provider) ->
                BlobStoreDescriptor.normalize(provider.type()).equals(fallbackType))
            .thenComparing(provider -> BlobStoreDescriptor.normalize(provider.type())))
        .toList();
  }

  public List<BlobStoreProvider> all() {
    return providers;
  }

  public Optional<BlobStoreProvider> byType(String type) {
    return Optional.ofNullable(byType.get(BlobStoreDescriptor.normalize(type)));
  }

  /** First provider claiming the row, otherwise the fallback provider. */
  public Optional<BlobStoreProvider> find(BlobStoreDescriptor descriptor) {
    if (descriptor == null) {
      return Optional.empty();
    }
    for (BlobStoreProvider provider : providers) {
      if (provider.supports(descriptor)) {
        return Optional.of(provider);
      }
    }
    return Optional.ofNullable(byType.get(fallbackType));
  }

  public BlobStoreProvider require(BlobStoreDescriptor descriptor) {
    return find(descriptor).orElseThrow(() -> new IllegalStateException(
        "No blob store provider is registered for type '" + (descriptor == null ? "" : descriptor.type())
            + "' (blob store '" + (descriptor == null ? "" : descriptor.name()) + "')"));
  }
}
