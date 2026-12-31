# WinGet REST performance baseline

[中文](../../zh/dev/winget-performance-baseline.md) · [Design and acceptance criteria](winget-repository-design.md) · [Usage](../repository-guides/winget.md)

## Filter order and concurrent manifest misses

On 2026-12-31 we compared [4d37fafff](https://github.com/klboke/kkRepo/commit/4d37fafff4d5ff7088cc12f81b31af29ac1ea99c) with [77d9382ee](https://github.com/klboke/kkRepo/commit/77d9382eedc42953f4f3b29424c563da62bfdd9f). Times are local HTTP milliseconds, before → after. [Request samples and query counts](../performance/winget/search-and-fills.jsonl)

| Scenario | MySQL 8.0.46 | PostgreSQL 16.14 |
| --- | ---: | ---: |
| Publisher then missing tag | 17,151 → 1,633 | 9,558 → 182 |
| Missing tag then publisher | 1,903 → 1,638 | 138 → 171 |
| Tag `msi` present only as an installer type, 10,000 packages | 1,564 → 178 | 1,041 → 38 |
| Exact name `Bench` present only as a prefix, 10,000 packages | 1,473 → 165 | 964 → 25 |
| 16 different missing tags in parallel | 3,563 → 5,173 | 322 → 392 |
| Proxy 204 | 2,006 → 315 | 2,117 → 285 |
| Group with a proxy miss followed by a hosted hit | 2,167 → 319 | 1,818 → 300 |
| Proxy 200 with `no-store` | 1,946 → 404 | 2,046 → 369 |

**Search.** Each database had two JVMs and 100,000 synthetic packages with three versions each unless indicated. All publishers were `Contoso`. Both filters used `Exact` with a 20-result limit. We timed each order once before, then took the median of eight cold runs per order, alternating request order and replicas with a fresh tag per pair. Publisher-first went from 4,763 component queries and 614,280 returned rows to one query and zero rows. Both 10,000-package probes ran once per build and went from 479 queries to one. Older components still use flat keywords until rewritten. Replacing the same version now refreshes the search fields and version order in the write transaction.

**Remaining cost.** A missing tag still examines all 300,000 versions on MySQL. The 16 distinct tags cannot share a candidate page. Their median over three rounds increased on both engines. The new field-specific keywords add 142 bytes to the sample MySQL component JSON. Host load and the two catalog layouts on the test databases can also affect these timings. In a separate three-round run on the same new catalog, 16 simultaneous misses took a median 5,540 ms for `Substring` and 5,799 ms for `Exact` on MySQL. PostgreSQL took 423 and 442 ms respectively. Both modes still scan the catalog.

**Proxy.** Each round split 16 clients evenly across two replicas with a new identifier and a 150 ms origin delay. The table pools two rounds per case. With negative caching enabled, a cacheable miss took two origin GETs per round, down from 16. Each replica cached its own miss. A `no-store` response still required 16 independent GETs, with peak concurrency rising from one to eight. Cacheable manifest and installer fills each retained one origin GET per round.

## 100,000 packages and simultaneous downloads

On 2026-12-31 we compared [7068e8a02](https://github.com/klboke/kkRepo/commit/7068e8a023d063323241600d5a15bf3bb6e26fbe) with [ce95b2d9a](https://github.com/klboke/kkRepo/commit/ce95b2d9a959bb72f025dc8a1bec8669123856e0) on the same isolated databases. Each cell shows **before → after**. Times are HTTP milliseconds. Medians pool successful requests across rounds. The two 8-client rows use nearest-rank p95 and successful requests per second.

| Operation | MySQL 8.0.46 | PostgreSQL 16.15 |
| --- | ---: | ---: |
| Missing tag, 16 simultaneous requests, new term each round, median | 25,171 → 1,382 | 13,787 → 170 |
| Missing tag, 16 simultaneous requests, repeated term, median | 25,171 → 31 | 13,787 → 21 |
| Exact ID, 8 clients, p95 / req/s | 33.94 / 280 → 34.26 / 297 | 130.57 / 88 → 20.77 / 475 |
| First 20 substring matches, 8 clients, p95 / req/s | 41.73 / 234 → 31.83 / 299 | 23.25 / 417 → 23.80 / 429 |
| Proxy traversal, 2,000 IDs in 20 pages | 9,512 → 1,435 | 9,107 → 1,191 |
| Three group pages with a 10-page proxy | 847 → 632 | 843 → 580 |
| First 2 MiB installer GET, 16 clients, median | 811 → 811 | 867 → 765 |
| First manifest GET, 16 clients, median | 759 → 282 | 552 → 239 |
| 50 versions with `Market=US`, median | 250 → 30 | 247 → 22 |

### What changed

- **Hosted.** The control scanned on every request, so it supplies the same 48-request baseline for both tag rows. The original review saw 25 MySQL timeouts in 48 requests. Our separate control returned 48 HTTP 204 responses, the slowest in 29.995 seconds. Both optimized runs returned 48 of 48 correct 204 responses per database. In a further burst of 16 distinct new tags all returned 204, with medians of 2,587 ms and 269 ms respectively.
- **SQL.** On a cold absent tag, component queries fell from 2,382 to one and rows sent to Java from 307,140 to zero. A last-ID substring took three queries returning six rows. MySQL still examined 300,000 versions for the miss. A cold dense query now makes two component queries instead of one. Hot candidates are bounded by repository revision and idle time. PostgreSQL used `idx_component_repo_name` with full equality and the matching expression. [Plans for both engines](../performance/winget/scale-plans.txt) show a PostgreSQL SQL-only change from 37.075 to 0.069 ms.
- **Pagination.** Clients alternated replicas. A cacheable 20-page traversal required 40 origin POSTs instead of 400. Each replica built the ordered view once. A group of 10,000 hosted and 2,000 remote IDs returned all 12,000 in 120 pages on each engine with 40 POSTs. The first request still reads all upstream pages to account for unordered IDs, later versions and permissions. Even `MaximumResults=1` required 20 POSTs for 20 pages. The 65-page probes still returned 503 after 64 calls. Uncacheable summaries require a rebuild on each page.
- **Cold fills.** Each round split 16 downloads across two replicas. MySQL used 8, 16 and 16 origin GETs and as many MinIO PUTs before the change. PostgreSQL used 16 each round. Both now use one GET and one PUT each round for each cold installer and each cold manifest. Warm reads used neither. The main gain for the first installer was lower origin traffic. A cold HEAD still downloads and verifies the file.
- **Objects.** After warming the full manifest followed by the US manifest, eight alternating US hits read 50 objects in total, down from 800. The peer loaded its missing batch once. The other hits made no object requests. Each returned manifest retained the requested ID, version count and installer digest. We checked the SHA-256 of each downloaded installer.

### Test conditions and replay

Each database used two Java 25.0.3 JVMs with three active processors, 768 MiB heaps and 20 connections each. Both databases ran on Docker tmpfs on the same Intel i9-9880H Mac with 64 GiB RAM. Each hosted catalog had one published sample and synthetic component rows with all search fields, three versions per ID and no synthetic blobs. The origin delayed pages by 15 ms, cold manifests by 150 ms and files by 300 ms. The proxies used real MinIO storage. These are local probes with possible host contention. They do not establish WAN or Native capacity or complete the M5 matrix.

[Control samples](../performance/winget/scale-7068e8a02.jsonl) · [Optimized samples](../performance/winget/scale-ce95b2d9a.jsonl). The `load` phase has 96 samples per 8-client ID or early substring query. `stress` repeats a missing tag for three rounds. In `cold`, rounds 1–3 use one new tag per round and round 4 uses 16 different tags. Each file burst uses a fresh ID. Page counts are single traversals. One control request received 502 while the fixture was restarting, with zero origin calls. The `restart` record is separate from the complete rerun.

To replay the key scenarios, use the disposable replicas and `perf` repository described below. Point proxy `remote` to the loopback fixture, use a dedicated S3 store, enable anonymous reads and use positive metadata and content TTLs. The API seed below creates actual assets and takes more space than the component-only search fixture. Omit `--minio` if the isolated MinIO request metrics are unavailable. The [probe](../../../scripts/perf/winget-scale.py) leaves positive entries in the test proxy.

```sh
python3 scripts/perf/winget-rest.py "$A" "$B" --database "$DB" --port "$PORT" --size 100000 --seed
python3 scripts/perf/winget-scale.py "$A" "$B" --port "$PORT" --rounds 3 --minio "$MINIO_ENDPOINT"
```

## Previous 10,000-package baseline

Compare `473a2ce7` and `708942b4` with ordinary components, assets and blobs. Publish 10,000 packages with three versions each through the API. Two JVMs share each database and a test file store. Reads use anonymous access. The local macOS host has an Intel i9-9880H and 64 GiB of RAM. Each Java 25 instance uses three active processors and a 570 MiB heap limit. PostgreSQL 16.15 and MySQL 8.0.46 run on Docker tmpfs. Test one engine at a time.

These HTTP measurements cover full manifest reads from a controlled origin with a 20 ms delay per GET. This earlier run excluded installer transfer time, production object storage, WAN latency, Native runtime and the 100,000-package catalog.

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
