-- InnoDB secondary index entries end with the primary key, so idx_asset_component already serves
-- the (component_id, id) keyset used by asset search.
-- PostgreSQL needs an explicit index; keep the two migration versions aligned.
SELECT 1;
