-- InnoDB secondary index entries end with the primary key, so idx_component_repository_format
-- already serves the (repository_id, id) keyset used by component search.
-- PostgreSQL needs an explicit index; keep the two migration versions aligned.
SELECT 1;
