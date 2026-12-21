package com.github.klboke.kkrepo.storage.file;

import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.storage.file.config.FileStorageProperties;
import org.springframework.stereotype.Component;

@Component
public class FileBlobStorageFactory {
  private final FileStorageProperties properties;

  private final RegionalWorker worker;

  public FileBlobStorageFactory(FileStorageProperties properties) {
    this.properties = properties;
    this.worker = properties.getRegionalPort() == 0 && properties.getRegionalToken().isEmpty()
        ? null : new RegionalWorker(properties.getRegionalPort(), properties.getRegionalToken());
  }

  public BlobStorage forStore(FileBlobStoreConfig config) {
    var files = new FileBlobStorage(config);
    if (worker == null) return files;
    if (!config.root().equals(properties.baseDirPath().resolve(config.name()))) {
      throw new IllegalArgumentException("Regional stores must use <base-dir>/<store-name>");
    }
    return new RegionalFileStorage(files, worker);
  }

  public FileStorageProperties properties() {
    return properties;
  }

  public FileBlobStoreConfig configFor(long id, String name, String path) {
    return new FileBlobStoreConfig(id, name, path, properties.resolvePath(path));
  }
}
