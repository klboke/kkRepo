-- Multi-repository staging: first release (Raw hosted + Maven hosted RELEASE).
-- Sessions collect staged files for several hosted repositories, freeze them into an
-- immutable manifest, then publish all of them or none in one transaction.
--
-- Foreign keys from staging_session_repository and staging_item to repository are
-- RESTRICT: if some code path misses the coordination lock, the database refuses the
-- deletion instead of silently shortening an active release.

CREATE TABLE staging_session (
  id BIGSERIAL PRIMARY KEY,
  name VARCHAR(200) NOT NULL,
  state VARCHAR(32) NOT NULL,
  revision BIGINT NOT NULL DEFAULT 0,
  owner_source VARCHAR(100) NOT NULL,
  owner_user_id VARCHAR(200) NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
  opened_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
  frozen_at TIMESTAMP(3) NULL,
  finished_at TIMESTAMP(3) NULL,
  expires_at TIMESTAMP(3) NULL,
  attributes_json JSONB NOT NULL
);

CREATE UNIQUE INDEX uk_staging_session_name ON staging_session (name);
CREATE INDEX idx_staging_session_state ON staging_session (state, expires_at);
CREATE INDEX idx_staging_session_owner ON staging_session (owner_source, owner_user_id);

CREATE TABLE staging_session_repository (
  session_id BIGINT NOT NULL,
  repository_id BIGINT NOT NULL,
  format VARCHAR(50) NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (session_id, repository_id)
);

CREATE INDEX idx_staging_session_repository_repo ON staging_session_repository (repository_id);

ALTER TABLE staging_session_repository
  ADD CONSTRAINT fk_staging_session_repository_session
  FOREIGN KEY (session_id) REFERENCES staging_session(id) ON DELETE CASCADE;
ALTER TABLE staging_session_repository
  ADD CONSTRAINT fk_staging_session_repository_repository
  FOREIGN KEY (repository_id) REFERENCES repository(id);

CREATE TABLE staging_item (
  id BIGSERIAL PRIMARY KEY,
  session_id BIGINT NOT NULL,
  repository_id BIGINT NOT NULL,
  format VARCHAR(50) NOT NULL,
  logical_path VARCHAR(2048) NOT NULL,
  logical_path_hash BYTEA NOT NULL,
  action VARCHAR(16) NOT NULL,
  status VARCHAR(32) NOT NULL,
  blob_store_id BIGINT NULL,
  asset_blob_id BIGINT NULL,
  content_type VARCHAR(255) NULL,
  size BIGINT NULL,
  sha256 CHAR(64) NULL,
  md5 CHAR(32) NULL,
  sha1 CHAR(40) NULL,
  source_path VARCHAR(2048) NULL,
  expected_sha256 CHAR(64) NULL,
  expected_size BIGINT NULL,
  attributes_json JSONB NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE UNIQUE INDEX uk_staging_item_path
  ON staging_item (session_id, repository_id, logical_path_hash);
CREATE INDEX idx_staging_item_status ON staging_item (session_id, status);
CREATE INDEX idx_staging_item_repository ON staging_item (repository_id);
CREATE INDEX idx_staging_item_blob ON staging_item (asset_blob_id);

ALTER TABLE staging_item
  ADD CONSTRAINT fk_staging_item_session
  FOREIGN KEY (session_id) REFERENCES staging_session(id) ON DELETE CASCADE;
ALTER TABLE staging_item
  ADD CONSTRAINT fk_staging_item_repository
  FOREIGN KEY (repository_id) REFERENCES repository(id);
ALTER TABLE staging_item
  ADD CONSTRAINT fk_staging_item_blob
  FOREIGN KEY (asset_blob_id) REFERENCES asset_blob(id) ON DELETE SET NULL;

-- One immutable row per frozen session. No foreign key to repository or staging_item,
-- so no cascade can shorten the manifest; promotion reads it and verifies the item rows.
CREATE TABLE staging_manifest (
  id BIGSERIAL PRIMARY KEY,
  session_id BIGINT NOT NULL,
  manifest_sha256 CHAR(64) NOT NULL,
  manifest TEXT NOT NULL,
  item_count BIGINT NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE UNIQUE INDEX uk_staging_manifest_session ON staging_manifest (session_id);

ALTER TABLE staging_manifest
  ADD CONSTRAINT fk_staging_manifest_session
  FOREIGN KEY (session_id) REFERENCES staging_session(id) ON DELETE CASCADE;

-- Preflight and promotion results, append-only. Finished sessions keep their history
-- and never block a repository deletion.
CREATE TABLE staging_report (
  id BIGSERIAL PRIMARY KEY,
  session_id BIGINT NOT NULL,
  kind VARCHAR(32) NOT NULL,
  successful BOOLEAN NOT NULL,
  manifest_sha256 CHAR(64) NULL,
  report_json JSONB NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_staging_report_session ON staging_report (session_id, id);

ALTER TABLE staging_report
  ADD CONSTRAINT fk_staging_report_session
  FOREIGN KEY (session_id) REFERENCES staging_session(id) ON DELETE CASCADE;
