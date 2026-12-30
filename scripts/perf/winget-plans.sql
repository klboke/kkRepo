-- For both dialects. Replace repository_id = 3 with the ID of the seeded 'perf' repository.
EXPLAIN ANALYZE SELECT id_key, projection FROM winget_package
 WHERE repository_id = 3 AND id_key = 'bench.p009999' AND projection IS NOT NULL ORDER BY id_key LIMIT 128;
EXPLAIN ANALYZE SELECT id_key, projection FROM winget_package
 WHERE repository_id = 3 AND id_key > 'bench.p009000' AND projection IS NOT NULL ORDER BY id_key LIMIT 128;
EXPLAIN ANALYZE SELECT p.id_key, p.projection FROM winget_package p JOIN
 (SELECT DISTINCT id_key FROM winget_term
  WHERE repository_id = 3 AND id_key > '' AND value_key LIKE 'bench p00%' ESCAPE '!' AND field_name = 'PackageName'
  ORDER BY id_key LIMIT 128) t ON t.id_key = p.id_key
 WHERE p.repository_id = 3 AND p.projection IS NOT NULL ORDER BY p.id_key;
