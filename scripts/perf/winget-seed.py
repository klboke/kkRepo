#!/usr/bin/env python3
"""Print SQL for a disposable, empty 'perf' hosted repository containing only Bench.P000000."""
import argparse

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("database", choices=["mysql", "postgresql"])
parser.add_argument("size", type=int, choices=[10000, 100000])
args = parser.parse_args()
numbers = " UNION ALL ".join("SELECT %d AS n" % n for n in range(10))
digits = len(str(args.size - 1))
sources = " CROSS JOIN ".join(f"({numbers}) t{i}" for i in range(digits))
expr = " + ".join(f"t{i}.n * {10 ** i}" for i in range(digits))
print(f"""
START TRANSACTION;
CREATE TEMPORARY TABLE winget_ids AS SELECT CONCAT('Bench.P', LPAD(CAST(n AS
{'CHAR' if args.database == 'mysql' else 'TEXT'}), 6, '0')) AS name
FROM (SELECT {expr} AS n FROM {sources}) series WHERE n > 0;
INSERT INTO winget_package(repository_id, id_key, identifier, document, projection)
 SELECT p.repository_id, LOWER(i.name), i.name, REPLACE(p.document,'Bench.P000000',i.name),
 REPLACE(p.projection,'Bench.P000000',i.name)
 FROM winget_package p CROSS JOIN winget_ids i
 WHERE p.repository_id=(SELECT id FROM repository WHERE name='perf') AND p.id_key='bench.p000000';
INSERT INTO winget_term(repository_id, id_key, field_name, value_key)
 SELECT t.repository_id, LOWER(i.name), t.field_name, REPLACE(t.value_key,'bench.p000000',LOWER(i.name))
 FROM winget_term t CROSS JOIN winget_ids i
 WHERE t.repository_id=(SELECT id FROM repository WHERE name='perf') AND t.id_key='bench.p000000';
UPDATE winget_source SET revision = revision + 1 WHERE repository_id=(SELECT id FROM repository WHERE name='perf');
COMMIT;
SELECT COUNT(*) FROM winget_package WHERE repository_id=(SELECT id FROM repository WHERE name='perf');
""")
