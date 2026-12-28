-- Derive candidates for existing jobs and older writers too. Keep the two
-- online DDL steps restartable if the server stops after adding the column.
SET @yum_path_ddl = (
  SELECT IF(COUNT(*) = 0,
    'ALTER TABLE repository_data_migration_asset
      ADD COLUMN yum_metadata_job_id BIGINT UNSIGNED
      GENERATED ALWAYS AS (CASE WHEN format = ''yum'' AND source_path LIKE ''%maven-metadata.xml%''
        THEN repository_job_id END) VIRTUAL,
      ALGORITHM=INPLACE, LOCK=NONE',
    'SELECT 1')
  FROM information_schema.columns
  WHERE table_schema = DATABASE() AND table_name = 'repository_data_migration_asset'
    AND column_name = 'yum_metadata_job_id'
);
PREPARE yum_path_stmt FROM @yum_path_ddl;
EXECUTE yum_path_stmt;
DEALLOCATE PREPARE yum_path_stmt;

SET @yum_path_ddl = (
  SELECT IF(COUNT(*) = 0,
    'ALTER TABLE repository_data_migration_asset ADD INDEX idx_migration_yum_metadata (yum_metadata_job_id),
      ALGORITHM=INPLACE, LOCK=NONE',
    'SELECT 1')
  FROM information_schema.statistics
  WHERE table_schema = DATABASE() AND table_name = 'repository_data_migration_asset'
    AND index_name = 'idx_migration_yum_metadata'
);
PREPARE yum_path_stmt FROM @yum_path_ddl;
EXECUTE yum_path_stmt;
DEALLOCATE PREPARE yum_path_stmt;
