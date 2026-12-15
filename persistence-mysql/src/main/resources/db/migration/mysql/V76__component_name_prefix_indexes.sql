-- idx_component_repo_name and idx_component_repo_ns_name already serve the component search
-- name and namespace prefixes (LIKE 'value%'). PostgreSQL needs explicit "C" collation indexes;
-- keep the two migration versions aligned.
SELECT 1;
