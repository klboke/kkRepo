-- Drop an invalid index left by an interrupted concurrent build before retrying.
DROP INDEX CONCURRENTLY IF EXISTS idx_asset_docker_digest_prefix;
CREATE INDEX CONCURRENTLY idx_asset_docker_digest_prefix
    ON asset (repository_id, (LEFT(attributes_json #>> '{docker,digest}', 191)))
    WHERE format = 'docker' AND kind = 'BLOB';
