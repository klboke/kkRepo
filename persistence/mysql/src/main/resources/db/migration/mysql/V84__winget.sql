CREATE TABLE IF NOT EXISTS winget_source (
  repository_id BIGINT UNSIGNED PRIMARY KEY,
  FOREIGN KEY (repository_id) REFERENCES repository(id) ON DELETE CASCADE,
  source_id VARCHAR(48) NOT NULL UNIQUE,
  revision BIGINT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS winget_package (
  repository_id BIGINT UNSIGNED NOT NULL,
  FOREIGN KEY (repository_id) REFERENCES repository(id),
  id_key VARCHAR(384) COLLATE utf8mb4_bin NOT NULL,
  identifier VARCHAR(128) NOT NULL,
  document LONGTEXT NOT NULL,
  projection LONGTEXT,
  PRIMARY KEY (repository_id, id_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS winget_term (
  repository_id BIGINT UNSIGNED NOT NULL,
  id_key VARCHAR(384) COLLATE utf8mb4_bin NOT NULL,
  field_name VARCHAR(24) CHARACTER SET ascii NOT NULL,
  value_key VARCHAR(320) COLLATE utf8mb4_bin NOT NULL,
  FOREIGN KEY (repository_id, id_key) REFERENCES winget_package(repository_id, id_key) ON DELETE CASCADE,
  PRIMARY KEY (repository_id, id_key, field_name, value_key),
  INDEX ix_winget_term(repository_id, value_key, field_name, id_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS winget_response (
  repository_id BIGINT UNSIGNED NOT NULL,
  FOREIGN KEY (repository_id) REFERENCES repository(id) ON DELETE CASCADE,
  cache_key CHAR(64) NOT NULL,
  id_key VARCHAR(384) COLLATE utf8mb4_bin NOT NULL,
  payload LONGTEXT,
  validator VARCHAR(512),
  ttl_seconds BIGINT NOT NULL,
  expires_at BIGINT NOT NULL,
  PRIMARY KEY (repository_id, cache_key),
  INDEX ix_winget_package_cache(repository_id, id_key),
  INDEX ix_winget_freshness(expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS winget_snapshot (
  session_id CHAR(36) PRIMARY KEY,
  repository_id BIGINT UNSIGNED NOT NULL,
  FOREIGN KEY (repository_id) REFERENCES repository(id) ON DELETE CASCADE,
  fingerprint CHAR(64) NOT NULL,
  payload LONGTEXT NOT NULL,
  byte_count INT NOT NULL,
  expires_at BIGINT NOT NULL,
  INDEX ix_winget_expiration(expires_at),
  INDEX ix_winget_repository(repository_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS winget_cursor (
  token CHAR(36) PRIMARY KEY,
  session_id CHAR(36) NOT NULL,
  FOREIGN KEY (session_id) REFERENCES winget_snapshot(session_id) ON DELETE CASCADE,
  position_key VARCHAR(384) COLLATE utf8mb4_bin NOT NULL,
  remaining INT NOT NULL,
  UNIQUE (session_id, position_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
