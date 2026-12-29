CREATE TABLE IF NOT EXISTS yum_signing_key (
  repository_id BIGINT UNSIGNED NOT NULL PRIMARY KEY,
  revision BIGINT NOT NULL,
  fingerprint VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  encrypted_private_key MEDIUMTEXT NOT NULL,
  CONSTRAINT fk_yum_signing_repository FOREIGN KEY (repository_id) REFERENCES repository(id) ON DELETE CASCADE
) ENGINE=InnoDB;
