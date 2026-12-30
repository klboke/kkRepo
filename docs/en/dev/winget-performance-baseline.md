# WinGet REST performance baseline

[中文](../../zh/dev/winget-performance-baseline.md) · [Design and acceptance criteria](winget-repository-design.md) · [Usage](../repository-guides/winget.md)

## Scope

Compare `473a2ce7` and `708942b4` with ordinary components, assets and blobs. Publish 10,000 packages with three versions each through the API. Two JVMs share each database and a test file store. Reads use anonymous access. The local macOS host has an Intel i9-9880H and 64 GiB of RAM. Each Java 25 instance uses three active processors and a 570 MiB heap limit. PostgreSQL 16.15 and MySQL 8.0.46 run on Docker tmpfs. Test one engine at a time.

These HTTP measurements cover full manifest reads from a controlled origin with a 20 ms delay per GET. Installer transfer time, production object storage, WAN latency, Native runtime and the 100,000-package target need separate measurements.

## Cache and search

Build `708942b4`, eight concurrent clients and three rounds, with 120 reads per mode or 24 searches per query per round. Each cell gives the median of the three rounds for p50 and p95 latency in milliseconds, then throughput in requests per second.

| HTTP operation | MySQL | PostgreSQL |
| --- | ---: | ---: |
| Direct origin | 30.83 / 37.15 / 247.19 | 31.64 / 36.00 / 243.63 |
| Proxy disabled | 49.84 / 57.61 / 155.99 | 42.81 / 55.76 / 173.00 |
| Cold fill | 147.47 / 179.27 / 51.34 | 158.00 / 215.00 / 47.64 |
| Warm, same JVM | 29.85 / 37.03 / 252.17 | 21.48 / 27.78 / 358.27 |
| Warm, other JVM | 37.47 / 46.53 / 202.15 | 26.31 / 33.95 / 290.74 |
| Exact ID | 35.78 / 41.18 / 209.55 | 35.60 / 47.70 / 200.64 |
| Name prefix, 20 hits | 49.56 / 86.94 / 127.67 | 27.41 / 34.09 / 261.76 |
| Name substring, 20 hits | 47.52 / 53.12 / 156.44 | 26.22 / 31.88 / 280.77 |
| Absent tag | 1564.82 / 1709.97 / 4.79 | 955.28 / 978.11 / 8.22 |

Direct reads, bypass and cold fills each issued 360 upstream manifest GETs per database. Cold fills used fresh IDs and included writing blobs and indexing assets. Both replicas then read the same keys. Across both engines, all 1,440 warm reads avoided the origin. Each read checked the ID, version and installer digest.

### Search before and after optimization

Search p95 in milliseconds for the same queries, from `473a2ce7` to `708942b4`.

| Query | MySQL | PostgreSQL |
| --- | ---: | ---: |
| Exact ID | 44.14 → 41.18 | 40.85 → 47.70 |
| Name prefix | 145.66 → 86.94 | 53.31 → 34.09 |
| Name substring | 1951.78 → 53.12 | 1353.10 → 31.88 |
| Absent tag | 1879.59 → 1709.97 | 1639.55 → 978.11 |

Queries cap results at 20. Each batch now targets the remaining count and continues when permissions or filters discard candidates. Component keywords help skip irrelevant candidates. The substring `P0000` has enough early matches to benefit most. Exact ID latency changed little. An absent tag still requires scanning the whole catalog. Common hits are a poor predictor of worst-case latency.

### Cross-replica pagination

One sequential traversal per entry with up to 100 packages per page, alternating replicas. Each cell gives first-page and total time in milliseconds. The driver checks for repeated tokens, duplicate IDs and unexpected totals.

| Entry | Distinct IDs | Pages | MySQL first / total | PostgreSQL first / total |
| --- | ---: | ---: | ---: | ---: |
| Hosted | 10,000 | 100 | 87.63 / 4250.80 | 33.12 / 2882.23 |
| Proxy | 126 | 2 | 34.70 / 72.73 | 23.50 / 53.17 |
| Group | 10,126 | 102 | 54.45 / 5508.90 | 39.76 / 3883.58 |

## Reproduction and raw results

Use two disposable replicas `A` and `B`. Set `DB` to `mysql` or `postgresql`, choose an unused local `PORT` and allow access to the loopback fixture. Create a writable WinGet hosted repository `perf` and two proxies `remote` and `nocache` pointing to `http://127.0.0.1:$PORT/api`. Set both metadata and content TTLs to 1,440 minutes on `remote` and zero on `nocache`. Create group `big` with `perf` then `remote` and grant anonymous reads. Install Python `requests` and supply `KKREPO_USER` and `KKREPO_PASSWORD` in the environment for seeding. Use `--seed` once per new catalog. Run the [driver](../../../scripts/perf/winget-rest.py) from the repository root.

```sh
python3 scripts/perf/winget-rest.py "$A" "$B" --database "$DB" --port "$PORT" --size 10000 --seed
python3 scripts/perf/winget-rest.py "$A" "$B" --database "$DB" --port "$PORT" --size 10000 \
  --workers 8 --samples 120 --search-samples 24 --rounds 3 > "$DB-final.jsonl"
```

- Before [MySQL](../performance/winget/mysql-binary.jsonl) · [PostgreSQL](../performance/winget/postgresql-binary.jsonl)
- After [MySQL](../performance/winget/mysql-final.jsonl) · [PostgreSQL](../performance/winget/postgresql-final.jsonl)

### Installer reuse

The [HTTPS mirror check](../../../scripts/ci/winget-installer-e2e.py) uses an inert binary fixture. Create a WinGet hosted repository `cli` and Raw proxy `installer-raw` pointing to `https://127.0.0.1:$PORT/downloads/` with a positive content TTL. Use disposable instances that allow this loopback origin, trust the test certificate for `127.0.0.1` and share storage. Configure `KKREPO_WINGET_INSTALLER_MIRRORS=cli=installer-raw` and `KKREPO_EXTERNAL_BASE_URL=https://repo.example.test` on both instances. The check publishes a temporary manifest, verifies the returned URL, requests the Raw path from each replica, compares the SHA-256 and asserts a single origin GET. It removes the temporary manifest. The test binary remains subject to the Raw proxy retention policy.

```sh
python3 scripts/ci/winget-installer-e2e.py "$A" "$B" --port "$PORT" --hosted cli --raw installer-raw \
  --external https://repo.example.test --cert "$CERT" --key "$KEY"
```
