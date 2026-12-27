# Multi-repository staging: first release

Status: proposal. The code of the pull request does not implement it yet. It is the complete contract
of the first pull request. Anything not described here is out of scope.

## Scope

A session collects files for several hosted repositories, lets CI read them in place, then publishes
all of them or none.

**In the first PR**

- Raw hosted repositories, and Maven hosted repositories with the `RELEASE` version policy.
- Adding and replacing files. Removing a file from an open session.
- Freeze, preflight, promotion, cancellation before publication, expiry.
- The existing ownership rule and permissions, with a separate permission to promote.

**In follow-up PRs, one topic each**

1. Group reads, group writes and membership changes.
2. Undoing a published release (compensation).
3. Staged deletion of live files.
4. Approvals.
5. Session credentials, Nexus-shaped listings of staged assets, Admin UI, CLI.
6. Maven snapshots, then other formats, one PR per format with real client tests.

## Seven guarantees

1. **Freeze fixes the release.** After freeze, the release is an immutable manifest. It is published
   exactly as frozen, or not at all.
2. **CI sees what promotion will serve.** For every path in the session, a session read returns the
   bytes that promotion will publish at that URL. If the server cannot promise that, it refuses the
   request. It never falls back silently to live content.
3. **Only recorded changes can be undone.** Promotion records what it changed for each path. A path it
   did not change is never a candidate for a later undo.
4. **In doubt, nothing is published.** A request meant for a session never writes or reads live content,
   even if a proxy changes its headers or an older replica receives it.
5. **A session gives no extra rights.** Every published file is one its author may still publish at
   promotion time.
6. **Promotion equals a normal upload.** For the same files, the repository ends in the same state as
   after normal uploads: components, search, browse, metadata, scan requests and audit.
7. **Staging does not disturb others.** Staged files appear nowhere outside their session, and normal
   uploads and downloads keep working during a promotion.

## States

```text
OPEN ----freeze----> FROZEN ----promote----> PROMOTED
  |                    |
  +------cancel or expire------> CANCELLED
```

| State | Session writes | Session reads | Allowed next |
| --- | --- | --- | --- |
| `OPEN` | yes | yes | freeze, cancel, expire |
| `FROZEN` | no | yes | preflight, promote, cancel, expire |
| `PROMOTED` | no | no, use the normal URL | none |
| `CANCELLED` | no | no | none |

Preflight stores a report and changes no state. `PROMOTING` is not needed, because promotion is one
transaction. If an implementation keeps `PREFLIGHTED` or `PROMOTING`, every rule for `FROZEN` below
also applies to them, including the protection against deletion. A failed promotion changes no live content. The session stays `FROZEN` with an error
report, so a temporary failure can be retried. A frozen session cannot be reopened: after a content
conflict, cancel it and stage again.

## What is frozen

Freeze writes the manifest in the same transaction as the state change. For each file, sorted by
repository ID and path, it holds:

- repository ID and name, format, path;
- action: `ADD` or `REPLACE`;
- the new content: blob ID, SHA-256, size, content type;
- the expected live content: `absent`, or SHA-256 and size.

The expected live content is recorded when the file is staged. Freeze compares it with the live
repository and answers 409 with the list of paths that changed. The session then stays `OPEN`. Live
content that is already identical to the staged file is not a conflict, as in the table further down.

The complete manifest is stored as canonical text in its own table, `staging_manifest`, with its
SHA-256. It is never updated. The table has no foreign key to `repository` or `staging_item`, so no
cascade can shorten it. Promotion reads the manifest, not the item rows, and checks that the two still
agree. If a row is missing, the manifest still names the repository and the path, and the conflict
report shows them.

**Not frozen:** repository settings, and live files that are not in the session. Settings are checked
again at promotion. A session read of any other path returns current live content, which can change
between verification and promotion. A build that must not depend on it has to stage those files too.

## How reads resolve

The client uses a session URL instead of the normal one:

```text
/repository/<repository>/<path>                      live content
/staging/<session>/repository/<repository>/<path>    session view
```

I recommend this over the current `X-KkRepo-Staging` header because of guarantee 4. If a proxy drops the
header, or a replica that does not know staging receives the request during a rolling upgrade, a staged
`PUT` becomes a normal upload and is published at once. A session URL is unknown to an older replica, so
the request fails. The cost is that CI uses another base URL than clients. The path after the repository
name is identical. The header is no longer accepted: a repository request that still sends it is refused
with 400.

The session is resolved once per request into a `ContentView`, either `LIVE` or `SESSION(id)`. The
existing Raw and Maven hosted read paths receive that view. Only the lookup of one path changes:

1. If the session has the path, return the staged file.
2. Otherwise return live content.

Parsing, permissions, headers, conditional requests and range handling stay in the normal code. There
is no separate staged reader.

| Request through a session URL | Result |
| --- | --- |
| Hosted repository in the session | resolved as above |
| Hosted repository not in the session | 409 |
| Group or proxy repository, or unsupported format | 409 |
| Unknown session, or not readable by this user | 404 |
| Session promoted, cancelled or expired | 409 |

The session URL has its own route, which only reaches Raw and Maven hosted handlers. The security filter
applies the same repository permissions as on the normal URL.

**Query budget:** a session read of a hosted path uses at most three staging queries, whatever the
number of files in the session: session and membership, item, blob.

### Maven metadata

`mvn deploy` reads `maven-metadata.xml`, adds its version, then uploads the result. Freezing that file
would make two unrelated releases of the same artifact conflict, or publish an outdated version list.

- An upload of artifact-level `maven-metadata.xml`, or its checksums, is accepted and discarded. It is
  not part of the manifest, and the report lists it as `generated`.
- A session read builds it from live and staged versions with the code used by the existing metadata
  rebuild, extracted so that both callers share it.
- Promotion adds the existing rebuild marker in its transaction. The artifact files become visible
  together, and the version list follows when the worker runs, or in the same transaction if
  `kkrepo.maven.sync-metadata-rebuild` is on.

Guarantee 2 therefore covers this file only after the rebuild, and other releases may add versions to
it in the meantime. Group-level plugin metadata is refused with 409 in the first release, because the
server cannot rebuild it.

## Which changes force a conflict

Each file is compared under a row lock during promotion:

| Action | Live content at promotion | Result |
| --- | --- | --- |
| `ADD` | absent | `added` |
| `ADD` | same bytes as the staged file | `unchanged`, live row untouched |
| `ADD` | different bytes | conflict |
| `REPLACE` | same bytes as expected | `replaced` |
| `REPLACE` | same bytes as the staged file | `unchanged`, live row untouched |
| `REPLACE` | absent, or any other bytes | conflict |

These also force a conflict:

- a repository in the manifest is missing, offline or uses another blob store;
- its current write, layout or version policy refuses the file;
- a staged blob is missing or does not match the manifest;
- the manifest and the item rows differ;
- the session has expired;
- the author of a file no longer has the right to publish it.

One conflict rejects the whole promotion. Preflight runs the same checks without changing content.
Promotion always runs them again, so preflight informs the user but does not protect the release.

## Rights at promotion

Each item records who staged it. Promotion checks again, for each file, that this user still exists, is
active and may `add` or `edit` that path, including content selectors. The promoter needs the promotion
permission and must own the session or be a staging administrator, but does not need write access to the
repositories. The live asset records the author as its uploader, and the audit log records both users.

## Promotion

One database transaction:

1. Lock the session. Check state, owner, permission and expiry.
2. Lock the repositories in ascending ID order with a shared lock. It blocks deletion and settings
   changes, but not normal uploads to other paths. The current branch takes an exclusive lock.
3. Load the manifest and run the checks above, in manifest order.
4. Bind the existing blobs to the live assets. No object is read, uploaded or hashed here.
5. Move blob ownership from the session to the live assets.
6. Add metadata and browse updates to the existing queues, and register cache invalidation.
7. Write the report and set `PROMOTED`.

An `ADD` must use insert-if-absent, and a `REPLACE` must compare the expected content under the lock.
The Maven writer needs both. The current branch replays a normal PUT there, which does neither.

### Identical live content

The rule is the same for Raw and Maven. If the live file already has the same SHA-256 and size as the
staged file, the result is `unchanged`: promotion does not write that row, and its uploader, timestamps
and blob stay as they are. This is a success, not a conflict.

| Files in the session | Whole transaction |
| --- | --- |
| Some `unchanged`, the others `added` or `replaced` | commits, 200, `PROMOTED` |
| All `unchanged` | commits, 200, `PROMOTED`, no live change |
| At least one conflict, whatever the others | rolls back, 409, stays `FROZEN`, no live change |

### Size limit

One transaction covers all target repositories, so its size is bounded by `kkrepo.staging.max-items`
(default 1,000 files for the whole session):

- An upload of a new path above the limit returns 409 and stages nothing. Replacing a path that is
  already staged is still accepted.
- Freeze and promotion check the limit again. If it was lowered in the meantime, they return 409 and
  publish nothing.
- A larger release needs a higher limit or several sessions. Several sessions are not atomic together.
  Promotion is never split into one commit per repository.

**Same result as a normal upload.** Promotion and normal uploads share the code that creates components,
browse entries, metadata requests, scan requests and audit events. Only the source of the bytes differs.
Timestamps and database IDs may differ. Nothing else may.

**What atomic means here.** The database changes from the old release to the new one in a single commit.
Each replica then drops its cached entries like after a normal upload, so another replica can serve an
old file or a cached 404 for a short time. A client that makes several requests during the promotion
can see both states.

## Locks and repository deletion

Checking for sessions and then deleting leaves a gap when no session refers to the repository yet. The
target repository row is therefore the common lock. These operations run at `READ COMMITTED` and take it
before they read or write anything about the membership, through the existing `lockRepositories`:

| Operation | Locks, in this order |
| --- | --- |
| Create a session | repositories by ascending ID, then insert session and memberships |
| Add a repository to a session | session, then repository |
| Freeze | session, then repositories by ascending ID |
| Promote | session, then repositories by ascending ID (shared), then assets in manifest order |
| Cancel, expire | session |
| Delete a repository | repository, then read the sessions that refer to it, without locking them |

A new session is not visible to others before its commit, so creation cannot form a cycle with the
operations that lock the session first. Deletion never waits for a session lock.

- **Deletion wins:** registration waits for the repository lock, finds no row, and fails with 404. For a
  session on several repositories, nothing is created.
- **Registration wins:** deletion waits, then sees the membership and returns 409.

As a second protection, the foreign keys from the staging tables to `repository` become `RESTRICT`
instead of `CASCADE`. If some code path misses the lock, the database refuses the deletion.

Deleting a repository used by an unfinished session returns 409 and names the sessions, if the user may
see them. Promotion, cancellation and expiry release the blobs and remove the item and membership rows
in their own transaction. The manifest and report remain, so finished sessions keep their history and
never block a deletion.

## Left to follow-up pull requests

These points are recorded here so that the first release does not block them. Their tests belong to
their own pull requests.

- **Groups.** The normal group resolver runs over the session view, with members in their effective
  order. For a Maven group `[A, B]` with the same POM in both, and no other change, replacing the POM in
  B serves A during verification and after promotion. Removing A serves B with 200 both times. The
  number of staging queries must not grow with the number of members. Until then, verifying A and B
  through their own URLs does not prove what a group will serve, and the guide must say so.
- **Compensation.** The report already records the content before and after each path. Only `added` and
  `replaced` rows can be undone, and only if the live content is still what the release published.

## Data model

One migration, since `V81` and `V82` have not been released:

| Table | Content |
| --- | --- |
| `staging_session` | name, state, owner, expiry, timestamps |
| `staging_session_repository` | membership of an unfinished session, `RESTRICT` to `repository` |
| `staging_item` | current files of an unfinished session, `RESTRICT` to `repository` |
| `staging_manifest` | one immutable row per frozen session: canonical text, SHA-256, item count |
| `staging_report` | preflight and promotion results, with content before and after |

Staged files exist only in these tables. Live asset and component rows have no staging column and are
not touched before promotion. There is no group, approval or credential column until the PR that needs it.

## API

```text
POST   /internal/staging/sessions
GET    /internal/staging/sessions
GET    /internal/staging/sessions/{id}
POST   /internal/staging/sessions/{id}/repositories
DELETE /internal/staging/sessions/{id}/repositories/{repositoryId}
GET    /internal/staging/sessions/{id}/items
POST   /internal/staging/sessions/{id}/freeze
GET    /internal/staging/sessions/{id}/manifest
POST   /internal/staging/sessions/{id}/preflight
POST   /internal/staging/sessions/{id}/promote
POST   /internal/staging/sessions/{id}/cancel
GET    /internal/staging/sessions/{id}/report
```

Files use the session URL. A `DELETE` through that URL removes a staged file. It returns 409 if the session does not hold that path, because staged deletion of live files comes
later.

## Defects confirmed on `a79b418e`

The first tests reproduce the three reviewed cases and four more problems. All were seen on MySQL and
PostgreSQL, unless noted.

| Guarantee | Observed |
| --- | --- |
| 1 | A deletion that overlaps the freeze removes one of two files, and leaves a blob reference without owner |
| 1 | Maven, PostgreSQL only: the staged and live files are identical, then a new live upload during promotion is overwritten by the staged file |
| 2 | Maven group: replacement in a lower priority member, and removal of a member, read differently before and after |
| 3 | Maven: undo deletes a file that was already published. Undo of two removed members restores the wrong order |
| 5 | A file is published although its author lost the right to publish it |
| 6 | Maven: two sessions that release different versions of one artifact conflict on `maven-metadata.xml` |
| 7 | A normal upload to another path of the repository waits until the promotion ends |

Raw passes the tests for guarantees 2 and 3, except for the order of removed members.

## Acceptance tests

The current branch has more than 500 staging tests, but the service tests mock the database layer. The
only test of a full session over HTTP is skipped unless a server is configured, and CI never configures
one. The defects found in review are in the parts that these tests replace with mocks.

For this PR, each guarantee is therefore proven on the real application:

- **Where:** `StagingRuntimeTest` in the `server` module starts the application with Testcontainers and
  sends real HTTP requests, like `ApiKeyRotationRuntimeTest`. It runs in the existing
  `unit-and-protocol-tests` job on every push, without a label or a configured server.
- **Databases:** every test runs on MySQL and PostgreSQL. Tests marked (2) start two replicas on the same
  database.
- **Races:** tests stop at a fixed point with a database lock or a barrier, never with a delay.
- **Client:** test 9 also runs with a real `mvn` in the client E2E suite. The runtime test sends the same
  requests, so every push covers them.
- **Order:** tests come before the new code. A first set of 17 tests (25 with the Raw and Maven variants)
  already runs on `a79b418e`, on both databases. They are not pushed yet. The reviewed cases fail there as described.
- **Mocks:** unit tests with mocks remain for input validation and error messages. They do not count as
  proof of a guarantee.

**Freeze**

1. **Deletion wins.** Pause a repository deletion after it takes the lock. Create a session on two
   repositories including that one, and add it to an existing session. Both requests wait, then fail
   with 404, and no session keeps a partial membership. (2)
2. **Registration wins.** Pause a session creation after it takes the locks, then delete one of its two
   repositories. The deletion waits, then returns 409. It also returns 409 once the session is frozen
   and after a preflight. The item count stays at two, and promotion publishes both files. (2)
3. Delete a repository after its session is promoted, cancelled or expired. It works, the report is
   still readable and no `staging_item` blob reference remains.
4. Change live content between staging and freeze. Freeze returns 409 and names the path.

**Reads**

5. Stage, freeze and promote files in a Raw and a Maven repository. For every path, the status, bytes
   and content type read in the session equal those served after promotion.
6. Use the session URL of a group, a proxy, another format and a repository outside the session. Each
   returns 409, never live content.
7. Read the normal URL before promotion. Staged-only paths return 404, and replaced paths return the
   old bytes.
8. Count the queries of a session read with 1 and with 1,000 files. The number is the same, with at most
   three staging queries.
9. Run `mvn deploy` for a library and its BOM into two repositories, resolve both through the session,
   promote, then resolve them with an empty local repository.

**Promotion**

10. Publish identical bytes independently before promotion, for Raw and Maven. The result is
    `unchanged` and the live row is not modified. Repeat with one more file that is new, then with one
    that conflicts: the first promotion succeeds, the second returns 409 and publishes nothing.
11. Publish different bytes in one of the two repositories between preflight and promotion. The whole
    promotion returns 409, and neither repository changes.
12. Promote the same session twice at the same time. One request returns 200 and the other 409, and the
    success report is kept. (2)
13. Stop the server during promotion. The session is still `FROZEN`, nothing is published, and a retry
    succeeds.
14. Release two versions of the same Maven artifact in two sessions. Both are published, and
    `maven-metadata.xml` lists both after the rebuild.

**Access and cleanup**

15. Use a session as another user, as a user without rights on the repository, and as its owner without
    the promotion permission. Each request is refused, and the response reveals no staged content.
16. Let a session expire while it is being promoted. It ends either promoted or cancelled, never partly
    published. (2)
17. Run blob garbage collection during an open session, then after promotion and after cancellation.
    Staged and published blobs are kept, and only cancelled ones are removed.
18. Change the write policy, take a repository offline, or change its blob store after freeze. Promotion
    returns 409 and publishes nothing.
19. Upgrade a database from the latest release, then run a full session.

**Fail closed, rights, equivalence and isolation**

20. Send a `PUT` with the old header to a normal URL. It returns 400 and publishes nothing. Send one to a
    session URL on the latest release. It fails and publishes nothing.
21. Stage a file, then remove the author's write permission, or disable the author. Promotion returns 409
    and publishes nothing. Repeat with a content selector that excludes one of two files.
22. Upload the same files normally to one repository and through a session to another. After the background
    workers finish, compare downloads, headers, components, search, browse and `maven-metadata.xml`.
    Only names, IDs and timestamps differ. Later formats must pass the same test.
23. Before promotion, look for staged files in search, browse, asset and component listings,
    `maven-metadata.xml` and a group that contains the repository. None shows them.
24. Hold a promotion open after it takes its locks. A normal upload to another path of the same repository
    finishes, and a deletion of the repository waits. (2)
25. Set the limit to three files. The fourth upload returns 409, replacing a staged file still works, and
    promotion of the three files succeeds. Lower the limit after freeze: promotion returns 409.

## Open questions

1. **Maven snapshots:** can they wait? They need metadata per build, and they are normally replaced
   continuously rather than released together.
2. **Staged deletion of live files:** I moved it to a follow-up, because a release normally adds files.
   Is it needed in the first version?
3. **Session credentials:** I propose normal user credentials first. This removes the staging changes
   from the authentication code. Is that acceptable for CI?
4. **Session URL:** can it replace the header, so that a misrouted request fails instead of publishing?
