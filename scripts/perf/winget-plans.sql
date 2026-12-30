-- For both dialects. Replace repository_id = 3 with the ID of the seeded 'perf' repository.
EXPLAIN ANALYZE SELECT id_key, projection FROM winget_package
 WHERE repository_id = 3 AND id_key = 'bench.p009999' AND projection IS NOT NULL ORDER BY id_key LIMIT 128;
EXPLAIN ANALYZE SELECT id_key, projection FROM winget_package
 WHERE repository_id = 3 AND id_key > 'bench.p009000' AND projection IS NOT NULL ORDER BY id_key LIMIT 128;
EXPLAIN ANALYZE SELECT id_key, projection FROM winget_package p
 WHERE repository_id = 3 AND id_key > '' AND projection IS NOT NULL
 AND EXISTS (SELECT 1 FROM winget_term t WHERE t.repository_id = p.repository_id
   AND t.id_key = p.id_key AND t.value_key LIKE 'bench p000%' ESCAPE '!' AND t.field_name = 'PackageName')
 ORDER BY id_key LIMIT 128;
