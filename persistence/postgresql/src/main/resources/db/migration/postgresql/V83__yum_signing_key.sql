CREATE TABLE IF NOT EXISTS yum_signing_key (
  repository_id BIGINT PRIMARY KEY REFERENCES repository(id) ON DELETE CASCADE,
  revision BIGINT NOT NULL,
  fingerprint VARCHAR(64) NOT NULL,
  encrypted_private_key TEXT NOT NULL
);
