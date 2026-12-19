-- Keyset paging of one repository's components by id (Nexus component search). MySQL already
-- serves this path from idx_component_repository_format, whose InnoDB entries end with the
-- primary key; PostgreSQL btree entries do not, so it needs an explicit (repository_id, id) key.
-- Drop an invalid index left by an interrupted concurrent build before retrying.
DROP INDEX CONCURRENTLY IF EXISTS idx_component_repository_id;
CREATE INDEX CONCURRENTLY idx_component_repository_id
  ON component (repository_id, id);
