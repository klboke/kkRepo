ALTER TABLE cleanup_policy_repository_cursor ADD COLUMN IF NOT EXISTS retained_component_ids JSONB;
ALTER TABLE cleanup_run_repository ADD COLUMN IF NOT EXISTS scan_cursor_retained_component_ids JSONB;
DROP INDEX CONCURRENTLY IF EXISTS idx_docker_tag_cleanup;
CREATE INDEX CONCURRENTLY idx_docker_tag_cleanup ON docker_tag (repository_id, id);
