package com.github.klboke.kkrepo.storage.file;

import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.storage.file.config.FileStorageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class FileBlobStorageFactory {
  private final FileStorageProperties properties;
  private ReplicaBlobFetcher fetcher;

  @Autowired
  void configureReplica(
      @Value("${kkrepo.read-only:false}") boolean readOnly,
      @Value("${kkrepo.replica.fetch-url:}") String url,
      @Value("${kkrepo.replica.fetch-token:}") String token) {
    if (readOnly && !url.isBlank()) {
      fetcher = new ReplicaBlobFetcher(url, token);
    }
  }

  public FileBlobStorageFactory(FileStorageProperties properties) {
    this.properties = properties;
  }

  public BlobStorage forStore(FileBlobStoreConfig config) {
    return new FileBlobStorage(config, fetcher);
  }

  public FileStorageProperties properties() {
    return properties;
  }

  public FileBlobStoreConfig configFor(long id, String name, String path) {
    return new FileBlobStoreConfig(id, name, path, properties.resolvePath(path));
  }
}
