-- Name and namespace prefixes of one repository (Nexus search trailing-wildcard filters such as
-- name=acme-*). The "C" collation orders keys by code point, so a prefix becomes a plain key
-- range, also under generic plans of server-prepared statements. The MySQL prefix indexes on the
-- same columns already serve LIKE prefixes.
-- Drop invalid indexes left by an interrupted concurrent build before retrying.
DROP INDEX CONCURRENTLY IF EXISTS idx_component_repo_name_prefix;
CREATE INDEX CONCURRENTLY idx_component_repo_name_prefix
  ON component (repository_id, (left(name, 191) COLLATE "C"), id);
DROP INDEX CONCURRENTLY IF EXISTS idx_component_repo_namespace_prefix;
CREATE INDEX CONCURRENTLY idx_component_repo_namespace_prefix
  ON component (repository_id, (left(namespace, 191) COLLATE "C"), id);
