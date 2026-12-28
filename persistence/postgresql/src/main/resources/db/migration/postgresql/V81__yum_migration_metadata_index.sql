-- Clean up an invalid index left by an interrupted concurrent build.
DROP INDEX CONCURRENTLY IF EXISTS idx_migration_yum_metadata;
CREATE INDEX CONCURRENTLY idx_migration_yum_metadata
    ON repository_data_migration_asset (repository_job_id)
    WHERE format = 'yum' AND source_path LIKE '%maven-metadata.xml%';
