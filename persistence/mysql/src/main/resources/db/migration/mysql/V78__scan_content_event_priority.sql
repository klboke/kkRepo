-- Old binaries and already queued work use the ordinary queue. MySQL commits DDL
-- individually, so each step must tolerate a retry after a partially applied migration.
SET @scan_ddl = (
  SELECT IF(COUNT(*) = 0,
    'ALTER TABLE security_scan_candidate ADD COLUMN from_content_event BOOLEAN NOT NULL DEFAULT FALSE, ALGORITHM=INSTANT',
    'SELECT 1')
  FROM information_schema.columns
  WHERE table_schema = DATABASE() AND table_name = 'security_scan_candidate' AND column_name = 'from_content_event'
);
PREPARE scan_ddl FROM @scan_ddl;
EXECUTE scan_ddl;
DEALLOCATE PREPARE scan_ddl;

SET @scan_ddl = (
  SELECT IF(COUNT(*) = 0,
    'ALTER TABLE security_scan_task ADD COLUMN from_content_event BOOLEAN NOT NULL DEFAULT FALSE, ALGORITHM=INSTANT',
    'SELECT 1')
  FROM information_schema.columns
  WHERE table_schema = DATABASE() AND table_name = 'security_scan_task' AND column_name = 'from_content_event'
);
PREPARE scan_ddl FROM @scan_ddl;
EXECUTE scan_ddl;
DEALLOCATE PREPARE scan_ddl;

SET @scan_ddl = (
  SELECT IF(COUNT(*) = 0,
    'ALTER TABLE security_scan_candidate ADD INDEX idx_security_scan_candidate_event
      (pending, from_content_event DESC, changed_at, asset_id), ALGORITHM=INPLACE, LOCK=NONE',
    'SELECT 1')
  FROM information_schema.statistics
  WHERE table_schema = DATABASE() AND table_name = 'security_scan_candidate' AND index_name = 'idx_security_scan_candidate_event'
);
PREPARE scan_ddl FROM @scan_ddl;
EXECUTE scan_ddl;
DEALLOCATE PREPARE scan_ddl;

SET @scan_ddl = (
  SELECT IF(COUNT(*) = 0,
    'ALTER TABLE security_scan_task ADD INDEX idx_security_scan_task_event
      (status, attempts_remaining, priority, from_content_event, next_attempt_at, requested_at, id), ALGORITHM=INPLACE, LOCK=NONE',
    'SELECT 1')
  FROM information_schema.statistics
  WHERE table_schema = DATABASE() AND table_name = 'security_scan_task' AND index_name = 'idx_security_scan_task_event'
);
PREPARE scan_ddl FROM @scan_ddl;
EXECUTE scan_ddl;
DEALLOCATE PREPARE scan_ddl;
