# Admin storage usage

The Blob Stores and Repositories views provide a current inventory overview for
capacity investigation. Start with the largest stores, inspect pending cleanup,
then use a store's **Repositories** action to see its configured repositories
sorted by logical size. The exact store filter can be cleared with **All blob
stores**. Summary cards follow the current filter rather than displaying hidden
or unrelated totals. In Blob Stores, click the Name, Blob Count, Stored size, or
Pending cleanup header to sort; click again to reverse direction. Numeric
columns start largest first, and unavailable values stay last in both directions.

## Metrics and decisions

| Operator question | View and metric | Interpretation |
| --- | --- | --- |
| Where is registered storage concentrated? | Blob Stores: Blob Count, Stored size; sort by largest size | Each registered object counts once, including shared blobs and non-asset documents. |
| Why has deleting content not released space? | Blob Stores: Pending cleanup bytes and blob count | Soft-deleted objects waiting for physical GC; already included in Stored size. |
| Which repositories should I inspect? | Store's Repositories action; repository size sort | Filters by configured store; repositories can also refer to shared content in other stores. |
| How many files does a repository hold? | Repositories: Asset Count | Hosted uploads and proxy caches, including persisted metadata/checksums; groups display `—`. |
| Which repositories have the most logical content? | Repositories: Logical size | Sum of asset sizes, with shared content counted per asset. It is not physical occupied space. |
| Is the inventory current and complete? | Updated time, loading/error markers, size lower bound | Snapshots are cached for 30 seconds; `≥` indicates some asset sizes are unknown. |

Hosted repositories count stored uploads, proxy repositories count their local
cached content. Group repositories display `—` for Asset Count and logical size
and are excluded from usage totals and numeric sorting. They still count toward
Matching repositories; a group-only filter displays `—` in both usage summaries.
The tooltip identifies this as not applicable, rather than a statistics failure.
Some group protocols persist cache references or generated metadata: the raw
statistics endpoint retains these entries, and any registered blobs remain in
Blob Stores totals. Asset Count is not a package/version count. Pending cleanup
is an inventory backlog, not a claim that every byte can be reclaimed immediately.

Blob size comes from the database. It excludes unregistered objects, incomplete
uploads, temporary files and object-store version history. It does not query cloud
billing, bucket quota or remaining disk capacity. Repository-to-store filtering
uses repository configuration; shared/group references can cross that boundary,
so repository totals are never presented as a reconciliation of physical bytes.

## Group caches after member deletion

Deleting a member asset releases Maven group references to that asset. An npm package
change releases both cached group metadata variants, including the hidden install-v1
entry. Other assets and external references still protect shared blobs.

With blob GC enabled, each maintenance pass also checks one page of one Maven or npm
group for stale entries from older versions. Replicas share database cursors and rotate
through groups. No client read or manual database cleanup is required. The defaults are
64 rows per pass (`kkrepo.blob-gc.batch-size`) and a 30-second delay between passes
(`kkrepo.blob-gc.poll-interval-ms`). After the last reference is removed, normal GC
applies its grace period (`kkrepo.blob-gc.deleted-grace-seconds`, one hour by default).
A later request can repopulate a proxy if the upstream still serves the content.

## Choosing a storage engine

Choose File, Azure Blob Storage, AWS S3 SDK, or OSS Native SDK when creating a
blob store. The engine stays fixed even if the store is empty. You can still
rotate credentials or change the authentication method within that engine.
To use another engine, create a new store and plan the data transfer separately.
Editing a configuration does not copy objects or rewrite existing blob references.

## Deleting unused configurations

Use **Delete blob store** in the row's overflow menu to remove an unused
configuration. The transaction rejects repository references, registered blobs
(including pending cleanup), and persisted upload sessions. Inventory counts do
not authorize deletion. Backing files, objects, and buckets are retained.

Delete after uploads and **Check** have finished. Deletion does not drain
unregistered I/O across replicas: a concurrent operation can fail and leave an
untracked object requiring separate cleanup. This rare administration race is
accepted to keep per-operation database coordination off normal storage I/O.

## Freshness, failures and permissions

The first summary card shows the snapshot update time; its info icon explains the
cache and refresh behavior. Metric definitions appear in info popovers beside
the corresponding summary titles, without standalone explanation lines. Long storage paths and URLs are truncated in the table
with their full values available on hover. Click the truncated text or its ellipsis to read and select the complete value
within the cell, or use the copy icon to copy it directly. There is no separate
expand icon beside values that already fit.
Copying also supports HTTP deployments; if the browser blocks copying, the UI
offers manual selection rather than reporting success.

The configuration list renders first and usage loads independently. Refresh reloads
the latest available snapshot; it does not bypass the 30-second cache. A failed or
missing statistic displays `—`, an in-flight statistic displays `…`, and an empty
entity displays `0`. A statistics failure does not prevent configuration editing.
Database aggregates are read as arbitrary-precision integers, including sums above
Java’s `long` range. Counts and byte totals are transferred as decimal strings
and calculated with `BigInt` in the UI. Values above 8 PiB, adjacent large counts, and filtered sums
remain exact; byte labels use integer arithmetic to round to one decimal.
No count is used to authorize a request or enforce a quota.

Each replica rebuilds its own short-lived cache from the shared database and
coalesces simultaneous cold requests. Authorization is re-evaluated on every
request before selecting repository statistics, including while a snapshot is
cached. Repository Browse endpoints and configuration lists do not gain aggregate
queries. Blob statistics require the existing blob-store read permission.

## Implementation and scale

Two batch aggregates replace per-row queries: one on `asset_blob` and one on
`asset`. The existing `(blob_store_id, deleted_at, size)` index covers blob inventory.
Migration V54 adds `(repository_id, size)` to cover repository count/size scans:
MySQL builds it online; PostgreSQL builds it concurrently. The index consumes disk
and adds index maintenance to asset writes; schedule upgrades with appropriate
I/O headroom. Statistics remain proportional to the inventory size on cache miss,
not constant-time. Cache hits perform no aggregate queries. Each active replica
can perform its own two aggregate queries per cache lifetime.

See [Nexus reference mapping](../../compat-test/admin-storage-usage-mapping.md) and
[the reproducible million-row benchmark](admin-storage-usage-performance.md).

Historical growth charts, forecasts, quota enforcement and automatic cleanup
recommendations need retained time-series data and are separate follow-up work.
This iteration provides current, clearly scoped measurements and navigation.
