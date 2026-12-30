CREATE TABLE IF NOT EXISTS winget_source (
  repository_id BIGINT PRIMARY KEY REFERENCES repository(id) ON DELETE CASCADE,
  source_id VARCHAR(48) NOT NULL UNIQUE,
  revision BIGINT NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS winget_package (
  repository_id BIGINT NOT NULL REFERENCES repository(id),
  id_key VARCHAR(384) COLLATE "C" NOT NULL,
  identifier VARCHAR(128) NOT NULL,
  document TEXT NOT NULL,
  projection TEXT,
  PRIMARY KEY (repository_id, id_key)
);

CREATE TABLE IF NOT EXISTS winget_term (
  repository_id BIGINT NOT NULL,
  id_key VARCHAR(384) COLLATE "C" NOT NULL,
  field_name VARCHAR(24) NOT NULL,
  value_key VARCHAR(384) COLLATE "C" NOT NULL,
  FOREIGN KEY (repository_id, id_key) REFERENCES winget_package(repository_id, id_key) ON DELETE CASCADE,
  PRIMARY KEY (repository_id, id_key, field_name, value_key)
);
CREATE INDEX IF NOT EXISTS ix_winget_term ON winget_term(repository_id, value_key, field_name, id_key);

CREATE TABLE IF NOT EXISTS winget_response (
  repository_id BIGINT NOT NULL REFERENCES repository(id) ON DELETE CASCADE,
  cache_key CHAR(64) NOT NULL,
  id_key VARCHAR(384) COLLATE "C" NOT NULL,
  payload TEXT,
  validator VARCHAR(512),
  ttl_seconds BIGINT NOT NULL,
  expires_at BIGINT NOT NULL,
  PRIMARY KEY (repository_id, cache_key)
);
CREATE INDEX IF NOT EXISTS ix_winget_package_cache ON winget_response(repository_id, id_key);
CREATE INDEX IF NOT EXISTS ix_winget_freshness ON winget_response(expires_at);

CREATE TABLE IF NOT EXISTS winget_snapshot (
  session_id CHAR(36) PRIMARY KEY,
  repository_id BIGINT NOT NULL REFERENCES repository(id) ON DELETE CASCADE,
  fingerprint CHAR(64) NOT NULL,
  payload TEXT NOT NULL,
  byte_count INT NOT NULL,
  expires_at BIGINT NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_winget_expiration ON winget_snapshot(expires_at);
CREATE INDEX IF NOT EXISTS ix_winget_repository ON winget_snapshot(repository_id);

CREATE TABLE IF NOT EXISTS winget_cursor (
  token CHAR(36) PRIMARY KEY,
  session_id CHAR(36) NOT NULL REFERENCES winget_snapshot(session_id) ON DELETE CASCADE,
  position_key VARCHAR(384) COLLATE "C" NOT NULL,
  remaining INT NOT NULL,
  UNIQUE (session_id, position_key)
);
