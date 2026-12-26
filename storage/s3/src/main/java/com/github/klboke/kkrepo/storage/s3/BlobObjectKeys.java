package com.github.klboke.kkrepo.storage.s3;

import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.VerifiedBlobReader;

/**
 * S3/OSS view of {@link com.github.klboke.kkrepo.core.BlobObjectKeys}, adding a suffix marker on
 * single-PUT verified uploads so any replica can delete abandoned attempts without calling
 * {@code ListMultipartUploads}.
 */
final class BlobObjectKeys {
  static final String SINGLE_PUT_VERIFIED_SUFFIX = ".single";

  private BlobObjectKeys() {
  }

  static String immutableObjectKey(String prefix, String repository, String sha256) {
    return com.github.klboke.kkrepo.core.BlobObjectKeys.immutableObjectKey(prefix, repository, sha256);
  }

  static String verifiedUploadObjectKey(String prefix, String repository, String sha256, long size) {
    String key = immutableObjectKey(prefix, repository, sha256);
    return isSinglePutVerifiedSize(size) ? key + SINGLE_PUT_VERIFIED_SUFFIX : key;
  }

  static boolean isSinglePutVerifiedSize(long size) {
    return size >= 0 && size <= VerifiedBlobReader.PART_BYTES;
  }

  static boolean isSinglePutVerifiedAttempt(BlobReference target) {
    return isSinglePutVerifiedSize(target.size())
        && target.objectKey() != null
        && target.objectKey().endsWith(SINGLE_PUT_VERIFIED_SUFFIX);
  }
}
