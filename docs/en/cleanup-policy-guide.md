# Cleanup Policy Guide

This guide is for kkRepo repository administrators. It explains how to create a cleanup policy,
preview its decisions with a bounded Try Run, execute it manually, enable an independent schedule,
and understand when storage is actually reclaimed. Implementation and multi-replica details are in
the [Cleanup Policy design notes](../zh/dev/cleanup-policy-design.md).

The Chinese version is available in the
[Cleanup Policy 使用指南](../zh/cleanup-policy-guide.md).

## Capability Boundaries

- Cleanup policies can target hosted and proxy repositories for every format except Git LFS and OHPM.
  To clean content served by a group, select the hosted or proxy members that own it.
- One policy can target up to 100 repositories of one format. A repository can belong to multiple
  policies, and every policy can use its own rules and schedule.
- Cleanup operates on a complete logical artifact version, not an arbitrary blob or file. The
  format-specific delete path also updates generated metadata, indexes, and caches.
- Try Run, manual execution, and scheduled execution are available for supported formats. The
  **Keep newest versions** rule is available only where kkRepo has a validated protocol version
  comparator: Maven, Cargo/Rust, Dart/Pub, Terraform, Swift Package Registry, Ansible Galaxy,
  Go, Conan, Conda, npm, PyPI, Helm, NuGet, APT/Debian, Alpine/APK, and R/CRAN.
  Docker ranks manifests by publication/update time within each image name.
- Actual execution is irreversible. kkRepo does not currently provide a cleanup-specific restore
  window, so keep a tested database and blob-store backup before enabling deletion in production.

For npm, PyPI, Helm and NuGet, **Release type** limits both the candidates and the versions counted
towards the minimum. For example, create one npm policy with `releaseType: RELEASE` and
`retainCount: 10`, and another with `releaseType: PRERELEASE` and `publishedOlderThanDays: 14`.
PyPI uses PEP 440 (including dev releases), Helm uses chart versions, and NuGet supports four-part
versions. Saving a policy rejects unknown fields and rules unavailable for the selected format.
During a rolling upgrade, older workers reject policies that use a new release or tag filter.

With **Matching tags only**, set a glob such as `ci-*` in `tagPattern`. Publication age then uses the
tag's update time. Deleting a tag leaves the digest and its aliases accessible. A
`protectedTagPattern` such as `prod*` takes precedence for individual tags. In manifest mode any
matching alias protects the entire digest. An active `DOCKER_TAG` subject protection also keeps
the entire manifest and its aliases, even when the policy has no protected tag pattern. In tag-only
mode, other unprotected aliases remain eligible. Run details show the selected rules and tag-only
candidates estimate zero reclaimed bytes.

For Conda, one cleanup subject is one complete channel/subdir/name/version/build package. **Keep newest versions** uses Conda VersionOrder within each `(channel, subdir, name)` family and preserves every build of a retained version. Hosted deletion writes a tombstone and advances the channel revision so repodata, channeldata, Browse, Search, and group bindings rebuild consistently. Proxy cleanup removes only the local cached package asset while retaining validated upstream inventory for the next fetch.

For APT, one cleanup subject is one `(distribution, component, package, version)` component across
all of its architecture assets. **Keep newest versions** uses Debian version ordering within each
package family. Hosted deletion tombstones every architecture selected by the component and
synchronously publishes each affected distribution once. The previous signed snapshot stays
readable until the new complete snapshot is active, and retained by-hash history controls when
deleted package blobs can become eligible for garbage collection. APT proxy cleanup only removes
local cached content.

For Alpine, one cleanup subject is one installable
`(distribution, channel, repository architecture, package, version)` build. **Keep newest
versions** uses apk-tools ordering within each package family, including suffixes and `-rN`
revisions. Hosted deletion writes a tombstone and publishes a new complete signed
`APKINDEX.tar.gz`; retained immutable snapshots continue to pin package blobs needed by in-flight
clients. Proxy cleanup removes only locally cached package bytes and preserves the validated
upstream inventory needed for a later refetch.

For R, one cleanup subject is one source package version. **Keep newest versions** uses R's
numeric-version comparator, including the official `0.9 < 0.75` behavior, within each package
family. Hosted deletion publishes a new complete `PACKAGES.gz` that no longer advertises the
package before retiring its package projection. Generated metadata and groups are never separate
cleanup subjects.

## Docker Image Retention

For Docker, **Keep newest images per image name** counts distinct tagged manifest
digests separately for each image name within each repository. Ordering uses the
manifest publication/update time, with its database ID breaking ties. Tag names
are not interpreted as versions. Multiple tags pointing to the same digest count
once; republishing a manifest refreshes its position. For proxy repositories,
this is local cache publication time, not the upstream build time.

`retainCount` protects a minimum number of images; it is not a hard maximum.
Configured age rules must also match before deletion. The retained set uses the
entire image inventory, independently of scan pagination and name/age filters.
`0` disables the count floor. Untagged manifests do not count and require an
explicit age rule to become eligible. Live parent manifests protect their
dependencies, including multi-platform child manifests, even with a zero floor.
Manual protections also remain effective. A later run can remove old untagged
children once their parent has been removed. Blob space is reclaimed separately
by garbage collection after all references have disappeared.

Use **Try Run** before enabling a daily schedule. Execution rechecks the count
floor and references under a database lock coordinated with manifest publication
and deletion across replicas. Upgrade all replicas before enabling this policy.

## Maven SNAPSHOT Build Cleanup

Select **Maven > Cleanup target > Maven snapshot builds** to clean historical builds inside a
base version such as `1.0-SNAPSHOT`. Existing policies keep their component/version semantics.
This mode supports hosted repositories; releases, proxy/group repositories, non-timestamped
SNAPSHOT files, and release-triggered cleanup are excluded.

- One subject contains all artifacts, classifiers, signatures and checksums sharing a timestamp
  and numeric build number. **Keep newest builds per SNAPSHOT** is required and must be at least 1;
  it applies independently to each `(groupId, artifactId, baseVersion)`.
- Age uses the newest actual publication/update time in the build, not its filename timestamp.
  Download age uses the latest successful GET across that build, falling back to publication time
  for never-downloaded builds. The normal download observation window and safety lag still apply.
- Current metadata references, each classifier/extension's latest build and recently mutated builds
  stay protected even outside the minimum count. Metadata is preserved, avoiding per-build object
  storage rewrites. A malformed or unavailable metadata file prevents deletion for that family.
- The default quiet period is one hour, configurable with `KKREPO_MAVEN_SNAPSHOT_WRITE_GRACE`
  (ISO-8601 duration, default `PT1H`). Keep it longer than normal publication gaps.
- Upgrade every replica before creating the first policy in this mode. Creating that policy activates a shared database cursor that backfills existing
  assets in batches of 256, then reconciles build counts in resumable batches of 64 to account for
  deletions by retiring replicas. `SNAPSHOT_INDEX_WARMING_UP` prevents deletion until both passes finish. New
  server writes and migrations maintain the index in the same transaction as their assets.
- Scan/delete counters count **builds**. Keyset cursors resume inside a large family. Each scan
  reads at most 20,000 candidate files. A build with more than 4,096 files is held and reported as
  `oversized_build`. Run details report aggregate reasons such as `newest`, `recent_write`,
  `metadata_or_latest_classifier`, and `metadata_unavailable`.

For example, retaining 5 builds under `55.0.0-SNAPSHOT` removes eligible older timestamped builds
without deleting the entire base version. Preview the new mode with **Try Run** before enabling
its schedule. Existing repository/component/asset protection rules also protect snapshot builds.

## How Rules Combine

| Rule | Meaning |
| --- | --- |
| **Name/path pattern** | Optional scope filter. **Wildcard** matches the whole name or displayed coordinate/path and supports `*` and `?`; **Regular expression** uses kkRepo's validated regular-expression matcher. A pattern does not make an artifact eligible by itself. |
| **Published older than (days)** | Selects a subject only when its format-specific publication/update watermark is older than the configured age at the start of the run. |
| **Last downloaded older than (days)** | Compares the last recorded download with the age limit. New policies use the last update for files with no recorded download by default. |
| **Keep newest versions** | Protects the newest `N` versions inside each package or module family using its protocol comparator. Docker uses manifest publication/update time per image name. `0` disables the count floor; unsupported formats disable the field. |

At least one deletion criterion is required: publication age, last-download age, or version
retention. A name/path pattern only narrows that result. Every configured age rule must match, and
the newest retained versions remain protected even when the pattern and age rules match.

For example, a policy with `jackson-*`, published age `30`, last-download age `14`, and **Keep
newest versions** `3` selects only matching families whose version is outside the newest three and
whose publication and last-download watermarks are both old enough.

### Last-Download Watermarks

For an Alpine proxy with a seven-day rule, a package cached months ago and downloaded yesterday
stays in the cache. A package with no recorded downloads can qualify once both its last update and
the start of tracking are old enough. With the default safety lag, allow seven days and five minutes
after tracking starts. This applies to all formats that support automatic cleanup.

- A successful, authorized external `GET` records usage. `HEAD`, rejected requests, and internal
  scanner reads do not update the watermark.
- A download through a group is attributed to the hosted or proxy repository that actually served
  the artifact, so a policy on that member sees the correct usage.
- **Use the last update when no download is recorded** is on for new policies with a download
  age. Existing policies keep their behavior until you opt in. With this option off, only recorded
  downloads count, and items with no recorded download are skipped. Changing the option pauses the
  schedule. Review **Try Run** before enabling it again.
- With the option on, each file uses its own download time or, if missing, its last update. The
  newest of these times protects the whole component. If a file has neither time, the component
  stays. Docker uses the manifest download and falls back to the tag update in tag mode or the
  latest manifest or alias update in manifest mode. Maven SNAPSHOT build mode keeps its separate
  build-level rule.
- Browse shows **Last downloaded** or **No recorded download**. Tracking does not reconstruct
  earlier downloads. **Try Run** shows the time used for each match and labels it **Last updated**
  or **Last downloaded**. The fallback never writes a download record.
- Tracking starts automatically when a repository is targeted by a policy with a last-download
  rule. Until the configured observation period plus the safety lag has elapsed, runs report the
  usage tracker as warming up, skip the scan and leave the repository cursor in place.

## Create a Policy

1. Sign in with an administrator account and open **Admin > Repository > Cleanup Policies**.
2. On the **Policies** tab, select **Create policy**.
3. Enter a unique name and choose a format.
4. Select one or more repositories. The picker shows only hosted and proxy repositories of the
   selected format.
5. Configure at least one deletion criterion and, if needed, a wildcard or regular expression to
   narrow the scope.
6. Optionally enter a **Run schedule** and IANA **Time zone**. The form validates the Quartz Cron
   expression and previews the next two runs.
7. Add operational notes and select **Create policy**.

New policies always start in **PAUSED** state, even when a schedule is present. Creating a policy
never starts deletion automatically.

Common six-field Quartz Cron examples are:

| Run time | Expression |
| --- | --- |
| Every day at 02:00 | `0 0 2 * * ?` |
| Every Sunday at 03:00 | `0 0 3 ? * SUN` |
| First day of every month at 01:30 | `0 30 1 1 * ?` |

The time zone is part of the schedule rather than a display preference. It keeps the intended
local execution time stable when application replicas run in another zone and applies daylight
saving transitions according to the selected IANA zone.

## Execution limits

Set **Execution limits** when creating or editing a policy. Each repository gets its own
limits on every run. Changing a limit pauses the schedule. Review a Try Run before re-enabling it.

| Limit | Default | Range | What it controls |
| --- | ---: | ---: | --- |
| Scan limit | 1,000 | 1–10,000 | Maximum items inspected, including items that are kept. |
| Delete limit | 100 | 1–1,000 | Maximum matching items deleted during execution. Try Run never deletes items. |
| SNAPSHOT metadata limit | 64 | 1–512 | Maximum distinct Maven SNAPSHOT families checked for metadata during a scan. Only shown for Maven snapshot builds. |

Builds with the same group, artifact and base SNAPSHOT version share a metadata lookup within
one scan. A missing metadata file still counts as a lookup. If **Run notes** report the metadata
limit, raising only the scan limit may have no effect. Increasing the metadata limit allows more
object storage reads per run. The 20,000-file limit still applies.

The API stores the first two limits in `scanLimitPerRepository` and `deleteLimitPerRepository`.
For `MAVEN_SNAPSHOT_BUILDS`, `criteria.snapshot.metadataScanLimitPerRepository` is optional.
An omitted value means 64 for both policies and historical runs. Upgrade all replicas before
setting a different value so every worker understands the new field.

## Preview with Try Run

Use a Try Run before every new policy and after every material rule or repository change:

1. In the policy row, open the more-actions menu and select **Try Run**.
2. Choose the **Scan limit per repository** and select **Start Try Run**.
3. The UI switches to the **Runs** tab. Wait for a terminal status, then select **View**.
4. Review **Run summary**, **Would delete**, truncation warnings, repository results, and individual
   decisions. Run details show the exact policy revision and repository snapshot used by that run.

A Try Run never deletes artifacts. It evaluates current repository state from a stable starting
point and records `WOULD_DELETE` or `KEEP_PROTECTED` decisions. The details dialog shows up to 50
decisions per repository; the summary counters cover the complete bounded scan.

The Try Run dialog starts at the saved scan limit. You can lower it for this preview. The server
applies the smaller of the requested and saved limits. One Try Run can inspect at most 50,000
subjects across all selected repositories.

A partial family at the end of a page is deferred. When a family is larger than a whole page,
execution resumes by component ID across runs. For count-based rules, the cursor carries at most
N retained component IDs and revisits earlier pages once the newest versions are known. Deletion
requires N distinct, still-present newer versions. A bounded Try Run reports only what it can prove
on its page. A truncated result covers part of the repository.

## Execute Manually

After reviewing a Try Run:

1. Open the policy's more-actions menu and select **Run now**.
2. Read the deletion warning and confirm the operation.
3. Follow progress on the **Runs** tab and open **View** for repository and decision details.

New policies use server-side safeguards of 1,000 scanned subjects and 100 deleted subjects per
repository per execution. The delete limit is independent for every selected repository. Before
each deletion, kkRepo rechecks the current content identity, download usage, protection state, and
repository ownership; a Try Run result is never reused as a deletion list.

If a run reaches its deletion limit, it finishes as `PARTIAL_LIMIT_REACHED`. Run the policy again
or let its schedule continue until the eligible backlog is drained.

You can request cancellation for a non-terminal run. Cancellation stops future work after workers
observe the request; deletions already committed are not rolled back.

## Enable or Disable a Schedule

A saved Cron expression does not run while the policy is paused. To start automatic execution:

1. Complete and inspect a representative Try Run.
2. Open the policy's more-actions menu and select **Enable schedule**.
3. Confirm that the policy status is **ACTIVE** and that the policy row shows the expected next run.

Use **Disable schedule** to stop future scheduled runs. Disabling a schedule does not cancel a run
that is already queued or running.

Changing cleanup rules, the repository format, target repositories, or execution limits
automatically pauses the policy. Review another Try Run, then enable the schedule again. This
prevents an already-approved schedule from silently applying materially different deletion rules.

## Understand Run Results

Common run states are:

| State | Meaning |
| --- | --- |
| `PENDING` / `RUNNING` | Durable repository work is waiting for or owned by a cleanup worker. |
| `SUCCEEDED` | Every selected repository completed within the configured bounds. |
| `SUCCEEDED_TRUNCATED` | The scan stopped at an item, metadata or file limit. Later pages can contain further matches. |
| `PARTIAL_LIMIT_REACHED` | Execution reached at least one repository's delete limit. Remaining eligible content can be handled by later runs. |
| `PARTIAL` | Some repository or subject operations failed while other work completed. Inspect the detail error and retry after fixing the cause. |
| `FAILED` | The run could not complete successfully. |
| `CANCELLED` | Cancellation was requested; already committed deletions remain committed. |

Common item decisions include `WOULD_DELETE` for a Try Run match, `DELETED` for a committed
deletion, `KEEP_PROTECTED` for an active protection, `SKIPPED_STALE` or `SKIPPED_MISSING` when
content changed or disappeared before execution, and `FAILED` when the application-level delete
path returned an error.

Policy edits create a new revision. Existing runs retain their criteria, limits, and repository
snapshot, so historical results remain explainable even after the policy changes or is deleted.

## When Blob Storage Is Reclaimed

A successful execution removes the logical artifact and updates protocol metadata immediately,
but it does not synchronously delete an OSS/S3/File object inside the cleanup transaction.

The normal Blob GC worker rechecks references and deletes an object only after no live asset or
other durable reference needs it. By default, Blob GC polls every 30 seconds and waits for a
one-hour soft-delete grace period. Backlog and batch limits can add more delay, so repository
content can disappear before the blob-store size decreases. Shared blobs remain until their final
reference is gone.

Do not use a bucket lifecycle rule as a substitute for cleanup; lifecycle deletion can remove an
object that kkRepo still references.

## Recommended Production Rollout

1. Verify database and blob-store backups and recovery before the first real deletion.
2. Start with a narrow repository set and pattern.
3. Run a bounded Try Run and inspect both summary counters and representative decision rows.
4. Use **Run now** once and verify package-manager reads, Browse/Search, and generated metadata.
5. Enable a conservative schedule only after the manual result is understood.
6. Review the first several scheduled runs for truncation, limit-reached states, failures, and Blob
   GC backlog before widening the policy.

If several policies target the same repository, their runs are serialized for execution, but the
first policy can remove content that a later policy would otherwise match. Keep overlapping policy
ownership intentional and use run snapshots when investigating results.

## Troubleshooting

| Symptom | What to check |
| --- | --- |
| No repositories appear in the picker | Confirm that the selected format matches and that the repository is hosted or proxy, not group. |
| Try Run reports zero matches | Check that all configured age rules match, the pattern matches the artifact name or displayed path, retained versions are outside the newest `N`, and last-download tracking is no longer warming up. For an older policy, check whether the option to use the last update is enabled. |
| Policy remains `PAUSED` | New policies and materially edited policies require **Enable schedule** from the actions menu. A Cron expression alone does not activate execution. |
| Run is `SUCCEEDED_TRUNCATED` | Check **Run notes** for the limiting factor. Adjust the corresponding setting in **Execution limits** if appropriate, or let subsequent executions continue the scan. |
| Run is `PARTIAL_LIMIT_REACHED` | The delete safeguard was reached. Review the committed decisions, then run again or wait for the next schedule. |
| Run is `PARTIAL` or `FAILED` | Open **View** and inspect each repository error. Common causes include an offline target repository, blob-store failure, or a format metadata update failure. |
| Repository content is gone but storage usage has not dropped | Wait for the Blob GC grace period and check the Blob GC backlog and errors in the [Monitoring and Observability Guide](monitoring-observability-guide.md). |

Operators can use `KKREPO_CLEANUP_ENABLED=false` as a global cleanup worker and schedule kill
switch. `KKREPO_CLEANUP_SCHEDULER_ENABLED=false` disables new Cron execution while leaving manual
runs and workers available. `KKREPO_BLOB_GC_ENABLED=false` stops physical blob reclamation without
restoring metadata already deleted by cleanup. Durable policies and queued run records remain in
the database while these controls are disabled.
