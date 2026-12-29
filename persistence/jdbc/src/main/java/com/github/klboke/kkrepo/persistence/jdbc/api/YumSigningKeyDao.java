package com.github.klboke.kkrepo.persistence.jdbc.api;

import java.util.Optional;

/** One active metadata signer per Yum proxy or group. Repository deletion removes the key. */
public interface YumSigningKeyDao {
  Optional<Key> find(long repositoryId);

  /** The caller owns the repository row lock in the settings transaction. */
  void save(long repositoryId, String fingerprint, String encryptedPrivateKey);

  record Key(long revision, String fingerprint, String encryptedPrivateKey) {
    @Override
    public String toString() {
      return "Key[revision=" + revision + ", fingerprint=" + fingerprint + "]";
    }
  }
}
