package com.github.klboke.kkrepo.storage.file;

public final class RegionalStorageUnavailable extends RuntimeException {
  RegionalStorageUnavailable(String message) {
    super(message);
  }

  RegionalStorageUnavailable(String message, Throwable cause) {
    super(message, cause);
  }
}
