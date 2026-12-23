-- A constant default keeps existing rows in the ordinary queue without a table rewrite.
ALTER TABLE security_scan_candidate ADD COLUMN IF NOT EXISTS from_content_event BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE security_scan_task ADD COLUMN IF NOT EXISTS from_content_event BOOLEAN NOT NULL DEFAULT FALSE;

-- Drop an invalid index left by an interrupted concurrent build before retrying.
DROP INDEX CONCURRENTLY IF EXISTS idx_security_scan_candidate_event;
CREATE INDEX CONCURRENTLY idx_security_scan_candidate_event
    ON security_scan_candidate (from_content_event DESC, changed_at, asset_id)
    WHERE pending = TRUE;

DROP INDEX CONCURRENTLY IF EXISTS idx_security_scan_task_event;
CREATE INDEX CONCURRENTLY idx_security_scan_task_event
    ON security_scan_task (priority, from_content_event, next_attempt_at, requested_at, id)
    WHERE status = 'PENDING' AND attempts_remaining = TRUE;
