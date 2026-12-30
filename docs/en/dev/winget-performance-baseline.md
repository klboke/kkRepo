# WinGet REST performance baseline

[中文](../../zh/dev/winget-performance-baseline.md) · [Design and acceptance criteria](winget-repository-design.md) · [Usage](../repository-guides/winget.md)

## Scope

The packaged JVM at `095fef31c` ran on macOS 14.7.8, Intel i9-9880H, 64 GiB RAM, Java 25, three active processors and a 570 MiB maximum heap per instance. Two replicas shared each MySQL 8.0.46 or PostgreSQL 16.15 database. The HTTP clients ran locally. The controlled upstream waited 20 ms per manifest. The initial run overlapped other builds and database tests on the host.

The hosted fixture contained 10,000 IDs with three versions each. Search cases used a single exact ID, a prefix or substring with a 20-package limit, and a missing tag. The proxy measurements used distinct full-manifest keys. Cold requests populated those keys before the local and peer reads. Every hit was checked against the origin request log. New searches start without a cursor and use no result cache.

## Initial measurements

Each cell is the median of three rounds of 250 successful, checked HTTP requests per case and concurrency level. The runner stops on unexpected results. All 6,000 warm reads across the two databases produced zero upstream manifest GETs. At concurrency 16 MySQL peer p95 exceeded the bypass baseline (104.01 vs 79.31 ms), missing the proposed latency target. The timing data alone cannot isolate the cause.

[MySQL raw rounds](../performance/winget/mysql-initial.jsonl) · [PostgreSQL raw rounds](../performance/winget/postgresql-initial.jsonl) · [MySQL query plans](../performance/winget/mysql-plans.txt) · [PostgreSQL query plans](../performance/winget/postgresql-plans.txt)

| Database | Clients | Request | p50 (ms) | p95 (ms) | Req/s |
| --- | ---: | --- | ---: | ---: | ---: |
| MySQL | 1 | Direct upstream | 27.18 | 31.98 | 36.39 |
| MySQL | 1 | Bypass | 45.92 | 61.45 | 21.05 |
| MySQL | 1 | Cold | 52.73 | 86.33 | 17.22 |
| MySQL | 1 | Warm, same replica | 16.56 | 21.99 | 55.01 |
| MySQL | 1 | Warm, other replica | 17.84 | 26.87 | 50.22 |
| MySQL | 1 | Exact ID | 23.49 | 34.81 | 39.96 |
| MySQL | 1 | Name prefix | 29.34 | 51.01 | 29.32 |
| MySQL | 1 | Name substring | 27.98 | 39.18 | 35.61 |
| MySQL | 1 | Missing tag | 13.45 | 16.05 | 76.59 |
| MySQL | 16 | Direct upstream | 38.52 | 51.11 | 382.80 |
| MySQL | 16 | Bypass | 60.25 | 79.31 | 247.08 |
| MySQL | 16 | Cold | 89.76 | 145.52 | 161.81 |
| MySQL | 16 | Warm, same replica | 40.72 | 67.29 | 341.44 |
| MySQL | 16 | Warm, other replica | 44.79 | 104.01 | 262.98 |
| MySQL | 16 | Exact ID | 53.65 | 76.49 | 283.57 |
| MySQL | 16 | Name prefix | 64.86 | 106.92 | 226.07 |
| MySQL | 16 | Name substring | 64.79 | 85.68 | 232.75 |
| MySQL | 16 | Missing tag | 39.91 | 135.22 | 293.41 |
| PostgreSQL | 1 | Direct upstream | 28.63 | 31.41 | 35.31 |
| PostgreSQL | 1 | Bypass | 35.21 | 40.55 | 27.52 |
| PostgreSQL | 1 | Cold | 37.61 | 45.31 | 25.54 |
| PostgreSQL | 1 | Warm, same replica | 7.34 | 9.30 | 123.83 |
| PostgreSQL | 1 | Warm, other replica | 7.74 | 11.62 | 117.52 |
| PostgreSQL | 1 | Exact ID | 9.91 | 13.37 | 90.68 |
| PostgreSQL | 1 | Name prefix | 14.61 | 21.35 | 62.48 |
| PostgreSQL | 1 | Name substring | 13.51 | 18.28 | 69.25 |
| PostgreSQL | 1 | Missing tag | 6.75 | 8.79 | 132.13 |
| PostgreSQL | 16 | Direct upstream | 33.61 | 44.51 | 446.69 |
| PostgreSQL | 16 | Bypass | 45.53 | 62.85 | 325.39 |
| PostgreSQL | 16 | Cold | 45.78 | 70.70 | 325.49 |
| PostgreSQL | 16 | Warm, same replica | 28.30 | 50.84 | 491.43 |
| PostgreSQL | 16 | Warm, other replica | 29.14 | 53.74 | 485.19 |
| PostgreSQL | 16 | Exact ID | 32.00 | 50.01 | 458.16 |
| PostgreSQL | 16 | Name prefix | 36.63 | 62.66 | 357.79 |
| PostgreSQL | 16 | Name substring | 36.98 | 72.91 | 330.67 |
| PostgreSQL | 16 | Missing tag | 28.75 | 45.96 | 515.26 |

Alternating replicas read the complete hosted catalog in 100 pages. A mixed group combined those rows with 126 unsorted remote results in 102 pages, with no duplicates or omissions. The first group page took 56.42 ms on MySQL and 36.07 ms on PostgreSQL. Full traversal took 5.56 s and 3.58 s respectively. Both plans show a bounded primary-key range for deep pages.

## Reproduce

Use an isolated database and two initialized JVMs with anonymous reads and loopback access allowed for this fixture. Set `A` and `B` to the server origins, `DB` to `mysql` or `postgresql`, `PORT` to an unused loopback port and `KKREPO_PASSWORD` to the test administrator's password. Create the empty hosted repository `perf`, proxies `remote` and `nocache` targeting `http://127.0.0.1:$PORT/api` with metadata TTLs of 1440 and 0 minutes, and group `big` containing `perf` and `remote` in that order. The [runner](../../../scripts/perf/winget-rest.py) requires Python 3 and requests.

```sh
python3 scripts/perf/winget-rest.py "$A" "$B" --database "$DB" --port "$PORT" --seed
python3 scripts/perf/winget-seed.py "$DB" 10000 > seed.sql
# Load seed.sql with mysql or psql on the disposable database.
python3 scripts/perf/winget-rest.py "$A" "$B" --database "$DB" --port "$PORT" > "$DB.jsonl"
```

[Seed generation](../../../scripts/perf/winget-seed.py) copies one real package and its terms into the disposable database. Use a fresh fixture for each size. Adjust the repository ID in [the plan queries](../../../scripts/perf/winget-plans.sql). The [two-replica scenario](../../../scripts/ci/winget-rest-e2e.py) separately covers concurrent publication, conditional refresh, failures and invalidation. The measurements do not establish a Native or Windows CLI baseline, a 100,000-package performance gate, or production capacity.
