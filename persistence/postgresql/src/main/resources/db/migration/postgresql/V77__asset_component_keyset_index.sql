-- Keyset paging of one component's assets by id (Nexus asset search resuming inside a component).
-- MySQL already serves this path from idx_asset_component, whose InnoDB entries end with the
-- primary key; PostgreSQL btree entries do not, so it would read and sort the whole component.
-- Drop an invalid index left by an interrupted concurrent build before retrying.
DROP INDEX CONCURRENTLY IF EXISTS idx_asset_component_id;
CREATE INDEX CONCURRENTLY idx_asset_component_id
  ON asset (component_id, id)
  WHERE component_id IS NOT NULL;
