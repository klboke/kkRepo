-- MySQL auto-commits DDL. A repaired migration can resume after either column was added.
SET @cleanup_cursor_sql = (
    SELECT IF(COUNT(*) = 0, 'ALTER TABLE cleanup_policy_repository_cursor ADD COLUMN retained_component_ids JSON NULL', 'SELECT 1')
    FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'cleanup_policy_repository_cursor' AND column_name = 'retained_component_ids'
);
PREPARE cleanup_cursor_ddl FROM @cleanup_cursor_sql;
EXECUTE cleanup_cursor_ddl;
DEALLOCATE PREPARE cleanup_cursor_ddl;
SET @cleanup_cursor_sql = (
    SELECT IF(COUNT(*) = 0, 'ALTER TABLE cleanup_run_repository ADD COLUMN scan_cursor_retained_component_ids JSON NULL', 'SELECT 1')
    FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'cleanup_run_repository' AND column_name = 'scan_cursor_retained_component_ids'
);
PREPARE cleanup_cursor_ddl FROM @cleanup_cursor_sql;
EXECUTE cleanup_cursor_ddl;
DEALLOCATE PREPARE cleanup_cursor_ddl;
SET @cleanup_cursor_sql = (
    SELECT IF(COUNT(*) = 0, 'ALTER TABLE docker_tag ADD INDEX idx_docker_tag_cleanup (repository_id, id), ALGORITHM=INPLACE, LOCK=NONE', 'SELECT 1')
    FROM information_schema.statistics
    WHERE table_schema = DATABASE() AND table_name = 'docker_tag' AND index_name = 'idx_docker_tag_cleanup'
);
PREPARE cleanup_cursor_ddl FROM @cleanup_cursor_sql;
EXECUTE cleanup_cursor_ddl;
DEALLOCATE PREPARE cleanup_cursor_ddl;
