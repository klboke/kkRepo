package com.github.klboke.kkrepo.storage.file;

import com.github.klboke.kkrepo.core.BlobObjectMetadata;
import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.VerifiedBlobDigests;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.function.Consumer;

/** Both nodes use the normal RW catalog. Only the authoritative store can acknowledge writes. */
final class RegionalFileStorage implements BlobStorage {
  private final FileBlobStorage files;
  private final RegionalWorker worker;
  private final String store;

  RegionalFileStorage(FileBlobStorage files, RegionalWorker worker) {
    this.files = files;
    this.worker = worker;
    store = files.config().name();
  }

  @Override
  public BlobReference prepareVerifiedUpload(String repository, String sha256, long size) {
    return files.prepareVerifiedUpload(repository, sha256, size);
  }

  @Override
  public VerifiedBlobDigests uploadVerified(
      BlobReference target, InputStream content, Consumer<String> multipartStarted) {
    var digests = files.uploadVerified(target, content, multipartStarted);
    publish(target);
    return digests;
  }

  @Override
  public Optional<Path> stagingDirectory() {
    return files.stagingDirectory();
  }

  @Override
  public BlobReference put(String repository, String logicalPath, InputStream content, long size, String sha256) {
    if (sha256 != null && !sha256.isBlank()) {
      return publish(files.put(repository, logicalPath, content, size, sha256));
    }
    try {
      Path tmp = Files.createTempFile(stagingDirectory().orElseThrow(), "digest-", ".tmp");
      try {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        long count = Files.copy(new DigestInputStream(content, hash), tmp, StandardCopyOption.REPLACE_EXISTING);
        if (size >= 0 && size != count) throw new IOException("Unexpected upload size");
        return publish(files.putFile(repository, logicalPath, tmp, HexFormat.of().formatHex(hash.digest())));
      } finally {
        Files.deleteIfExists(tmp);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private BlobReference publish(BlobReference target) {
    try {
      if (worker.call("publish", store, target) != target.size()) {
        throw new RegionalStorageUnavailable("Origin did not confirm the entire object");
      }
      return target;
    } catch (RuntimeException failure) {
      // Only remove this unpublished local attempt. A lost acknowledgement is ambiguous.
      files.delete(target);
      throw failure;
    }
  }

  @Override
  public Optional<InputStream> get(BlobReference reference) {
    return files.get(fetch(reference));
  }

  @Override
  public Optional<InputStream> getRange(BlobReference reference, long start, long length) {
    return files.getRange(fetch(reference), start, length);
  }

  private BlobReference fetch(BlobReference reference) {
    long size = worker.call("fetch", store, reference);
    if (size < 0 || (reference.size() >= 0 && reference.size() != size)) {
      throw new RegionalStorageUnavailable("Regional file does not match the catalog");
    }
    return new BlobReference(store, reference.objectKey(), reference.sha256(), size);
  }

  @Override
  public boolean exists(BlobReference reference) {
    return worker.call("stat", store, reference) >= 0;
  }

  @Override
  public Optional<BlobObjectMetadata> stat(BlobReference reference) {
    long size = worker.call("stat", store, reference);
    if (size < 0) return Optional.empty();
    var resolved = new BlobReference(store, reference.objectKey(), reference.sha256(), size);
    return Optional.of(new BlobObjectMetadata(resolved, reference.sha256(), null, null));
  }

  @Override
  public void delete(BlobReference reference) {
    worker.call("delete", store, reference);
  }
}
