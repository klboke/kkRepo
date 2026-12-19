# Read-only artifact replica (experimental)

Run one kkRepo writer and serve downloads from a second JVM connected to a database replica. Publication, administration of the catalog, cache population and migrations stay on the writer.

```text
publish -> writer -> primary database -- WAL or GTID --> replica database
             |                                               | SELECT
             v                                               v
        source files -- HTTPS or SFTP --> worker --> files <- reader <- download
                                            ^                   |
                                            +-- fetch on miss --+
```

The reader sees a tag, a permission change or a deletion when the database replays it. Monitor replication lag and exclude stale readers from routing if that delay is unacceptable. Send read-after-write requests to the primary. Stop routing to the reader before promoting a database. This mode does not coordinate elections, fencing or failover.

## Configure the reader

1. Start a compatible writer and let it migrate the schema. Set up physical PostgreSQL replication or MySQL replication. Grant the reader only SELECT on the application tables. Keep the database in recovery or enable MySQL `super_read_only`.
2. Run the JVM distribution with `KKREPO_READ_ONLY=true`, the corresponding `KKREPO_DATABASE_TYPE`, the replica JDBC URL and the read-only account. Use the same credential encryption and API key secrets as the writer. Match the writer's download security policy configuration. Configure the scanner service credential when scanning is enabled.
3. Mount the file stores read-only at the paths recorded in the catalog. Use an existing shared mount or let a separate worker populate the local copy. Give write access to the destination only to the transfer worker.
4. For on-demand transfers set `KKREPO_REPLICA_FETCH_URL` to the worker's `/fetch` URL and `KKREPO_REPLICA_FETCH_TOKEN` to the worker's `FETCH_TOKEN`. Use a private, trusted link. Use TLS if the control API crosses a network boundary. The reader sends the store ID and object key. It opens the local file after the worker acknowledges publication.
5. Check `/actuator/health`, download a known artifact and verify its digest. Verify that publication gets HTTP 405. A missing catalog entry normally returns 404. When an indexed file cannot be fetched, the worker integration returns 503 with a retry hint.

The reader validates the schema at startup. It suppresses scheduled work, access-time updates and credential mutations. Proxy reads use existing cached content. An upstream miss must first be populated on the writer. Downloads through the reader do not refresh last-download timestamps on the writer. Account for this before enabling age-based cleanup.

Docker and Conan issue short-lived reader tokens using kkRepo's cache abstraction. Use the same shared cache for a pool of readers or keep the token exchange and subsequent requests on one reader. When the cache is lost the client must authenticate again. Provision identities on the writer first. Use the writer for interactive management and login flows.

## File replication

The [example worker](../../deploy/read-only-replica/worker.py) reads live catalog rows with the same SELECT-only account. List allowed file stores in `FILE_STORES`, separated by commas. Each store must have a matching `/blobs/<name>` path. The example exports `default` and `packages`. Keep the HTTPS origin allowlist and SFTP export consistent with the stores. The origin requires a client certificate for HTTPS or a pinned host key and a dedicated read-only SFTP account.

A pass pages through the catalog again so a transaction that committed late is still found. The worker keeps a local SQLite index of verified files. A matching store, key, size, digest and filesystem signature skips reading the contents. A changed file is hashed again. If the index is missing or unreadable the worker falls back to hashing. The index is a performance hint on a trusted local filesystem. It does not detect silent media corruption with unchanged metadata. Rebuild the index during a maintenance window to force a full check.

Each transfer resumes into a partial file, checks length and SHA-256 and publishes by atomic rename. Background and on-demand copies use the same local locks. Run one worker per destination. No files are deleted when catalog entries disappear. Plan retention and disk monitoring separately.

## Check settings

Open `/admin/replication` on the instance. Use HTTP Basic with a user that has `nexus:settings:read`. Changes require `nexus:settings:update`. The writer shows its mode and database. A reader also shows the worker status, stores, last run and transfer counts.

| Worker environment | Meaning | Default |
| --- | --- | --- |
| `TRANSPORT` | `https` with mutual TLS or `sftp` | `https` |
| `INTERVAL` | Seconds after each pass, 0 disables scheduled copies | 0 |
| `ON_DEMAND` | Fetch a missing file during a download | true |

Environment values lock the corresponding controls. Other changes persist in the worker's local `/blobs/.replica-settings.json` and apply to new transfers. An unreachable worker leaves local hits available.

## Run the isolated lab

Use a full Git checkout with the baseline commit in [build.sh](../../deploy/read-only-replica/build.sh), JDK 25+, Maven, Python 3.10+ with assertions, Docker Compose v2 with `!override` support, OpenSSL and ssh-keygen. Run from the repository root with a local Docker daemon. The lab publishes loopback ports 39170 (stock writer) and 39171 (reader) and generates disposable secrets under `.local/`. Run one database engine at a time.

```bash
deploy/read-only-replica/run.sh
deploy/read-only-replica/transports.sh
deploy/read-only-replica/primary.sh
deploy/read-only-replica/dc stop -t 8

env DB_ENGINE=mysql deploy/read-only-replica/run.sh
env DB_ENGINE=mysql deploy/read-only-replica/transports.sh
env DB_ENGINE=mysql deploy/read-only-replica/primary.sh
env DB_ENGINE=mysql deploy/read-only-replica/dc stop -t 8
```

The lab deliberately pauses replication, overwrites a Docker tag and stops the local writer and origins. It checks cold and warm reads across a reader restart, then restores services. The recipe matrix uses uploaded artifacts and synthetic catalog fixtures for cached downloads. It checks HTTP handlers for all recipes. It does not run every package manager. The default writer test temporarily runs the modified JVM without the read-only flag.

Run these optional checks while the lab is up. Prefix each command with `env DB_ENGINE=mysql` when using MySQL.

```bash
python3 deploy/read-only-replica/clients.py
deploy/read-only-replica/browser.sh
env LARGE=1 deploy/read-only-replica/bench.sh
```

The client suite needs Helm, Maven, Go, pip3, npm and Cargo. Go uses a loopback adapter restricted to the test module's three GET requests to supply authentication. Docker runs in the main lab suite. The browser check needs Chrome, Node.js and playwright-core. The larger benchmark seeds 256 × 64 KiB and 16 × 64 MiB objects and compares three verified copies per transport in scratch directories. Local measurements include filesystem caching. Stopping containers preserves the lab data.
