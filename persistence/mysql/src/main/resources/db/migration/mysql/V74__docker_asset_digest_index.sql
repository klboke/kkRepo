-- Add the virtual column and its index separately so both operations can run online.
SET @docker_digest_column_sql = (
  SELECT IF(COUNT(*) = 0,
    'ALTER TABLE asset
      ADD COLUMN docker_digest_prefix VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin
      GENERATED ALWAYS AS (CASE WHEN format = ''docker'' AND kind = ''BLOB''
        THEN LEFT(JSON_UNQUOTE(JSON_EXTRACT(attributes_json, ''$.docker.digest'')), 191) END) VIRTUAL,
      ALGORITHM=INPLACE, LOCK=NONE',
    'SELECT 1')
  FROM information_schema.columns
  WHERE table_schema = DATABASE() AND table_name = 'asset' AND column_name = 'docker_digest_prefix'
);
PREPARE docker_digest_column FROM @docker_digest_column_sql;
EXECUTE docker_digest_column;
DEALLOCATE PREPARE docker_digest_column;

SET @docker_digest_index_sql = (
  SELECT IF(COUNT(*) = 0,
    'ALTER TABLE asset ADD INDEX idx_asset_docker_digest_prefix (repository_id, docker_digest_prefix),
      ALGORITHM=INPLACE, LOCK=NONE',
    'SELECT 1')
  FROM information_schema.statistics
  WHERE table_schema = DATABASE() AND table_name = 'asset' AND index_name = 'idx_asset_docker_digest_prefix'
);
PREPARE docker_digest_index FROM @docker_digest_index_sql;
EXECUTE docker_digest_index;
DEALLOCATE PREPARE docker_digest_index;
