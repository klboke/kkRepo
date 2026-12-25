package com.example.kkrepo.test;

import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.blobstore.BlobStoreDescriptor;
import com.github.klboke.kkrepo.core.blobstore.BlobStoreProvider;
import com.github.klboke.kkrepo.plugin.api.KkRepoPlugin;
import com.github.klboke.kkrepo.plugin.api.PluginApiVersion;
import com.github.klboke.kkrepo.plugin.api.PluginContext;
import com.github.klboke.kkrepo.plugin.api.PluginDescriptor;
import java.util.List;

/** Test-only plugin, loaded from a signed JAR by {@code PluginLoaderTest}. */
public final class TestBlobStorePlugin implements KkRepoPlugin, BlobStoreProvider {

  @Override
  public PluginDescriptor descriptor() {
    return new PluginDescriptor("test-blob-store", "1.0.0", PluginApiVersion.CURRENT,
        getClass().getName(), List.of("blob.store"));
  }

  @Override
  public void contribute(PluginContext context) {
    context.registerBlobStoreProvider(this);
  }

  @Override
  public String type() {
    return "test-blob";
  }

  @Override
  public boolean supports(BlobStoreDescriptor descriptor) {
    return "test-blob".equals(descriptor.normalizedType());
  }

  @Override
  public String signature(BlobStoreDescriptor descriptor) {
    return type();
  }

  @Override
  public BlobStorage create(BlobStoreDescriptor descriptor) {
    return null;
  }
}
