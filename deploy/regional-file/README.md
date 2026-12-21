# Two writable kkRepo endpoints with a regional file cache

Both endpoints run the same kkRepo JAR against one writable catalog. The primary uses
the standard file provider. The regional endpoint adds a local cache backed by the same
source files. Its cache and verification index are disposable. The database replica is
reserved for planned recovery in this lab.

```text
Primary endpoint ─────┬── PostgreSQL or MySQL primary ── WAL or GTID ── standby
    │                 │
    │    Regional ────┘
    │         │
    │    regional file provider ─── local worker + verified files
    │                                    │
    └── primary files ── origin ◀─────────┘
                         mTLS for writes, deletes and lookups
                         mTLS or read-only SFTP for downloads
```

A regional upload gets a unique object key. The origin checks SHA-256, syncs the file and
installs it atomically before kkRepo can publish the reference. Both nodes use kkRepo's
ordinary permissions and transactions. On a read, kkRepo resolves the current key in the
shared catalog. The worker serves verified bytes or fetches that key immediately. Repeated
misses for one key share a transfer. Scheduled sync warms the cache for recovery.

## Reproduce

Use a local Docker daemon with recent Compose v2 supporting `!override`, Java 25 or
later, Maven, Python 3.11+, OpenSSL 3, ssh-keygen, Helm, Go, pip3, npm, Cargo, Node,
Chrome and playwright-core. Ports 39270–39272 on loopback and Docker tags
`127.0.0.1:39270/docker/lab/demo:1.0` and `127.0.0.1:39271/docker/lab/demo:1.0`
are reserved for this lab. Run one stack at a time from the repository root.
Use an absolute `MVN` path if Maven is outside PATH.

Fish and Bash

```sh
npm install --prefix .local --no-save --ignore-scripts playwright-core
deploy/regional-file/build.sh
deploy/regional-file/test.sh
env DB_ENGINE=mysql deploy/regional-file/test.sh
deploy/regional-file/measure.sh
```

The two test runs provision independent Compose projects. Each promotes its own disposable
replica, tests reads and writes after takeover, and removes its containers and volumes.
The latency experiment adds 40 ms to PostgreSQL replies to the regional JVM only. It reports
medians over five requests per case after warmup. Blob transfer latency and bandwidth stay
local. The last check disconnects the regional app from PostgreSQL, requests a warm file,
checks the primary still works and verifies recovery when the link returns.

To explore the UI, start the persistent PostgreSQL lab separately.

```sh
deploy/regional-file/start.sh
```

Sign in as `admin` with `ADMINPASS` from the generated private `.local/lab.env`.
Open [Admin → System → Blob Sync](http://127.0.0.1:39271/admin/#admin/system/blob-sync).
The old `/admin/replication` and `/admin/#admin/system/regional-storage` links still work. Stop the persistent lab with
`deploy/regional-file/dc down` when done. Keep the environment file and `.local/keys` private.

### Blob sync settings

| Control | Values | Worker environment override |
| --- | --- | --- |
| Download protocol | HTTPS with mutual TLS (default) or SFTP | `TRANSPORT=https` or `sftp` |
| Sync schedule | Manual (0) or 1–86,400 seconds between runs | `INTERVAL` |
| Parallel transfers | 1–16 files, default 4 | `SYNC_CONCURRENCY` |
| Batch size | 1–4,096 catalog rows per query, default 256 | `SYNC_BATCH_SIZE` |
| Bandwidth limit | 0–10,240 MiB/s shared by background downloads, 0 means unlimited | `SYNC_BANDWIDTH_MIB` |
| Recheck every file on disk | Rehash unchanged files too, default off | `SYNC_VERIFY_ALL=true` or `false` |

Save or discard changes before using **Sync now**. Only one background run can start
at a time. Enabling a schedule starts a pass immediately. Subsequent runs wait for the
configured interval after completion. Changes made during a sync apply to the next pass.
The right panel shows progress or the last successful run since worker startup.

The worker persists settings on the regional volume. Environment overrides lock individual
fields and take precedence over saved values. Viewing requires `nexus:settings:read`.
Saving or starting a sync requires `nexus:settings:update`. On-demand downloads still work
in manual mode and bypass the background bandwidth limit. Writes always use mutual TLS.

## Test boundaries

- `image.py` runs Docker push and pull both ways and retags a mutable image.
  `chunks.py` changes servers between requests within one upload.
- `coverage_matrix.py` obtains the recipe list from the source tree. It checks payloads
  for hosted, proxy and group endpoints. Some fixtures use synthetic DB rows, including
  preloaded proxy entries. External upstream refresh is outside this test.
- `clients.py` uses isolated Helm, Maven, Go, pip, npm and Cargo caches. Go uses a local
  authenticated forwarding helper. Git LFS uses the batch API.
- `verify.py`, `conflict.py` and `transport_test.py` cover concurrent updates,
  corruption, resume, transport errors, authorization, outages and delayed DB replay.
- `settings.py` and `browser.sh` exercise permissions, persistence, scheduled SFTP,
  manual sync, bandwidth, concurrent edits, environment overrides and an offline worker.
  Screenshots go to `.local/`.
- `recover.py` demonstrates a missing file despite an up-to-date replica. It quiesces
  the lab, completes the copy, stops both writers and verifies every active file against
  the standby catalog before promotion. It then reads the same Docker digest and Raw file
  and writes a new file without the original services.

## Limits

This experiment covers named file stores under `/blobs/<name>` with v2 immutable keys.
Both JVMs disable the short-lived asset metadata cache to avoid stale reads right after
overwrite or delete. Each application needs access to the primary database. If the file
origin alone fails, a verified warm read can work. A cold read or write can return 503.
The upload path waits for the full file to reach the origin. A cold range request fetches
the whole object before serving the range.

Replication is asynchronous. Abrupt loss of the primary site can leave references without files. The
test demonstrates a planned promotion with a complete origin. Automated fencing, failback,
eviction, orphan reconciliation after lost acknowledgements and recovery from incomplete
copies are out of scope. The lab disables vulnerability scanning and uses disposable DB
credentials. The transfer endpoints are private to the Compose network.
