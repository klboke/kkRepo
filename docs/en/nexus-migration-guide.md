# Nexus Migration Guide

This document describes prerequisites, execution order, incremental migration, and domain cutover when migrating from Nexus Repository to kkrepo.

kkrepo is compatible with Nexus's `/repository/<repo>/...` URL layout, client protocol behavior, and permission/authentication model. After migration, only point the original Nexus domain to kkrepo. Maven, npm, PyPI, Go, Helm, Cargo/Rust, Dart/Pub, Composer/PHP, Terraform, Swift Package Registry, Ansible Galaxy, Conda, APT/Debian, Alpine/APK, R/CRAN, NuGet, RubyGems, Yum, and other migrated non-Docker client configurations do not need to change. Docker / OCI uses Registry HTTP API V2 `/v2/...` routes; preserve repository names and connector/path-based routing when cutting Docker clients over.

## Reusing Nexus Terraform configuration

For configurations managed with `sonatype-nexus-community/sonatyperepo`, keep the provider
and resource addresses. The [tested subset and examples](../../compat-test/nexus-management-mapping.md)
cover provider 1.23.0 and 1.24.0. Terraform manages configuration only. Migrate the artifact data separately.

1. Pause automated applies and back up state securely. Check the target names, store types,
   role grants and reverse proxy headers. Pre-create matching cleanup policies for each
   format. Changing policy assignments pauses scheduled cleanup until an administrator
   reviews the targets and enables the schedule again.
2. Use a separate local working directory and state. Copy the source state or import the
   existing target objects. Configure the provider for kkRepo and supply write-only secrets
   separately. Local users have the Nexus source `default`.
3. Run a normal `terraform plan -detailed-exitcode`. Review any creation, replacement or
   deletion before changing automation. Resume only after the migrated configuration
   produces the expected plan. An unchanged configuration should return exit code 0.

### Limits of Nexus repository settings

The following rules apply to typed repository POST and PUT requests under
`/service/rest/v1/repositories/`. A successful request or an empty Terraform plan confirms
configuration compatibility only. If a deployment depends on Sonatype Firewall or replication,
verify those controls separately before cutover.

| Field | Hosted | Proxy and group |
| --- | --- | --- |
| `component.proprietaryComponents` | Saves the boolean for settings reads. Omitting it on PUT resets it to `false`. Ansible Galaxy ignores the flag and returns `component: null`, matching Nexus. | Rejects `true` with HTTP 400. |
| `replication.preemptivePullEnabled` | Ignored and omitted from settings reads. | Rejects `true` with HTTP 400. |
| `firewall.mode` | Ignored and omitted from settings reads. | Rejects modes other than `DISABLED` with HTTP 400. |

The proprietary flag is a configuration value only. It provides no namespace conflict protection.
These fields do not start preemptive replication, enable Sonatype Firewall or IQ, quarantine
components or change kkRepo's own scanning policies. For Ansible Galaxy, omit the `component`
block in automation that expects a value on readback.

## Repository Data Scope And Format Boundaries

- **Default scope:** Repository-data migration scans hosted repositories by default. To migrate a source proxy repository kept as historical backup data or upstream cache data, explicitly add its name under `Optional proxy repositories` on the migration page.
- **Opt-in proxy caches:** Cargo / Rust, Dart / Pub, native Nexus Composer, Terraform, and Ansible Galaxy proxy caches are migrated only when explicitly selected and accepted as `FULL` by the source profile. Unknown schemas, community plugins, unsupported product capabilities, and old OrientDB-only shapes fail closed.
- **Cargo / Rust:** kkrepo preserves `/repository/<repo>/...` sparse registry URLs. Hosted data is accepted for datastore-era Nexus H2/PostgreSQL sources only when preflight proves the Cargo content-model fingerprint.
- **Dart / Pub:** kkrepo preserves `/repository/<repo>/...` hosted URLs. Nexus 3.92.0 Pub hosted data is accepted when preflight proves the Pub content model; proxy cache data also requires explicit selection and a `FULL` plan.
- **Composer / PHP:** Native Nexus Composer is a 3.75.0+ Pro proxy-only capability. Migration preserves `/repository/<repo>/...` Composer 2 proxy semantics; configuration migrates without cache content unless the proxy is explicitly selected. kkrepo-native Composer hosted/group repositories are not inferred from the source.
- **Swift Package Registry:** Metadata migration recognizes `swift-hosted`, `swift-proxy`, and `swift-group`, preserving proxy TTLs and ordered members. Hosted archives, checksums, and default/versioned manifests are restored only for Nexus 3.92.x-3.94.x sources whose datastore fingerprint proves the expected Swift content shape. Optional CMS signatures, original release metadata, and repository URL mappings are preserved only when present in the source export; native Nexus 3.94 accepts those publication fields but does not persist or re-expose them, so migration does not fabricate them. Out-of-range versions, unknown profiles, and shape drift produce `NEEDS_MANUAL_ACTION`; proxy cache data is not replayed as hosted publication.
- **Terraform:** Metadata migration recognizes native `terraform-hosted`, `terraform-proxy`, and `terraform-group` recipes and preserves the `/repository/<repo>/v1/modules/...` and `/v1/providers/...` service bases. A dedicated proxy-cache writer restores recognized module/provider archives at their Nexus public paths without creating hosted publication or signing state. Restored modules can satisfy download discovery locally; provider metadata rebuilds and verifies its route, validators, checksum manifest, and signature snapshot from the configured upstream, then pins the cache for that metadata lifetime.
- **Ansible Galaxy:** Metadata migration recognizes `ansiblegalaxy-hosted`, `ansiblegalaxy-proxy`, and `ansiblegalaxy-group`, preserving remote settings, TTLs, online state, write policy, ordered members, and the `/repository/<repo>/` Galaxy v3 base. Hosted collections and explicitly selected proxy cache data are restored only for native Nexus 3.93.x-3.94.x sources whose datastore fingerprint proves the expected collection identity and integrity shape. Unknown versions, incomplete fingerprints, missing checksums/manifests, and shape drift produce `NEEDS_MANUAL_ACTION`. Complete collection archives and their `MANIFEST.json`/`FILES.json` stay in blob storage; the relational database stores only bounded metadata projections, hashes, references, tasks, and bindings.
- **Conda:** Metadata migration recognizes `conda-hosted`, `conda-proxy`, and `conda-group`, preserving remote settings, TTLs, online state, write policy, and ordered members. Hosted `.tar.bz2` and `.conda` packages are restored only for Nexus 3.92.x-3.94.x sources whose datastore fingerprint proves the expected Conda package shape. Generated repodata/channeldata is filtered from source assets and rebuilt at the target. Unknown profiles, shape drift, unsupported assets, or package identities that cannot be proven produce `NEEDS_MANUAL_ACTION`; proxy package cache is not replayed as hosted content.
- **APT / Debian:** Metadata migration recognizes `apt-hosted` and `apt-proxy`, preserving distribution policy, passthrough/re-sign mode, remote settings, TTLs, online state, and write policy. Hosted `.deb` packages are restored only for Nexus 3.92.x-3.94.x sources whose datastore fingerprint proves canonical package paths, APT attributes, and SHA-256. Source-generated `dists/` metadata is filtered and rebuilt. A private signing key is never copied implicitly: affected targets are created offline and reported as `NEEDS_MANUAL_ACTION` until an administrator explicitly imports the intended key. Unknown profiles or shape drift fail closed; proxy cache data is not selected by default.
- **Alpine / APK:** Metadata migration recognizes native Nexus 3.94 `alpine-hosted`, `alpine-proxy`, and `alpine-group` definitions, preserving remote/TTL/negative-cache settings, online/write policy, and ordered members. Hosted APK v2 packages are restored only when the exact datastore fingerprint proves a canonical four-segment package path, Alpine attributes, component identity, and SHA-256. Source-generated `APKINDEX.tar.gz` is filtered and rebuilt. Private signing keys are never copied implicitly: locally signed hosted/proxy/group targets remain offline and report `NEEDS_MANUAL_ACTION` until an administrator explicitly imports the intended PKCS#8 RSA key. Unknown versions/shapes and APK v3 data fail closed; proxy cache is not selected by default.
- **R / CRAN:** Metadata migration recognizes native Nexus 3.94 `r-hosted`, `r-proxy`, and `r-group` definitions and preserves remote/TTL settings, online/write policy, and ordered members. Hosted source packages are restored only when the exact datastore fingerprint proves a canonical `src/contrib` path, typed package/version identity, size, and checksum. Source-generated `PACKAGES.gz`, proxy projections, group bindings, and leases are rebuilt at the target. Unknown versions/shapes and unverifiable content fail closed; proxy cache is not selected by default.
- **Proxy credentials:** A recoverable source secret is encrypted in the target. If a Swift or Ansible proxy secret is masked or missing, migration creates the target proxy offline, writes no placeholder credential, and requires an administrator to supply the credential explicitly.

## Migration Flow Overview

Migration runs in this order:

| Order | Admin entrypoint | Operation | Result |
| --- | --- | --- | --- |
| 1 | Source Nexus | Enable Script REST API script creation | kkrepo can read source data that regular REST APIs cannot directly provide |
| 2 | Nexus Metadata | Run `Run preflight` first, then run `Run migration` after blocking issues are resolved | Migrates system metadata such as users, roles, privileges, blob stores, and repository definitions |
| 3 | Nexus Repository Data | Run `Sync metadata` | Scans source Nexus hosted repository assets and creates repository data migration tasks |
| 4 | Nexus Repository Data | Run `Sync packages` | Migrates real blob/package data to kkrepo |
| 5 | Nexus Repository Data | Repeat incremental `Sync metadata` and `Sync packages` before go-live as needed | Migrates data added or updated during the cutover window |
| 6 | DNS or reverse proxy | Point the original Nexus domain to kkrepo | Clients switch to kkrepo transparently |

## Before Migration

- Confirm kkrepo is deployed and connected to production MySQL or PostgreSQL.
- kkRepo uses the target blob store named `default` as a configuration template when creating stores with the same names as the source Nexus stores. OSS/S3 is recommended for production.
- Confirm the source Nexus account has migration permissions. The source Nexus admin account is recommended.
- Enable script capability on the source Nexus, as described in "Source Script Capability Configuration" below.
- Keep source Nexus accessible during the migration window so multiple incremental sync rounds and follow-up checks can be performed.

## Metadata Migration

Open `Nexus Metadata` in the kkRepo `/admin/` console. If the target lacks `default`, click `Create blob store` and complete the dialog. The name is preset and the page keeps any source details you have entered. If you created the store elsewhere, click `Refresh` to check again.

`Configured` confirms that `default` exists. You can check read and write access under `Repository > Blob Stores`. Enter the source Nexus URL, username, and password to run preflight.

1. Click `Run preflight` to check script capability, account permissions, repository/blob store/security configuration, and unsupported items.
2. Resolve blocking issues based on preflight results, such as disabled script capability, insufficient account permissions, or local user password hashes that cannot be compensated.
3. Click `Run migration` to migrate users, roles, privileges, realms, anonymous configuration, blob stores, repository definitions, and other system metadata.

Repository data migration depends on target repositories and blob stores already existing, so complete `Nexus Metadata` migration before running `Nexus Repository Data` migration.

## Repository Data Migration

Repository data migration runs from the `Nexus Repository Data` page in the kkrepo `/admin/` console and has two steps:

1. Migrate repository metadata first: scan source Nexus hosted repository component, asset, path, size, content-type, timestamp, blob reference, and related metadata, then create migration tasks in the selected kkrepo relational database.
2. Migrate real blob data: download source Nexus asset content according to migration tasks and write it to the target blob store in kkrepo.

Format-specific eligibility, proxy-cache selection, fail-closed behavior, and storage boundaries are listed in [Repository Data Scope And Format Boundaries](#repository-data-scope-and-format-boundaries).

### First Migration

For the first repository data migration, leave `Metadata since` empty. This scans all migratable hosted repository data in the source Nexus.

Steps:

1. Fill in `Source URL`, `Source username`, and `Source password`.
2. Tune `Page size` and `Concurrency` based on source Nexus scale. If repository data is large, increase `Concurrency` from the default `8` to `32`.
3. Leave `Metadata since` empty.
4. Choose `Validate asset size` before you start. When it is selected, the worker compares the size of downloaded files with the size that the source recorded. Clearing it skips this general check. Metadata that Nexus generates for each request has no size check: npm package metadata, the Composer root metadata and the RubyGems dependency indexes. The job saves the selection when `Sync metadata` creates it. A later change of the checkbox has no effect on `Sync packages` or on retries of that job. Yum has [additional checks](#yum-metadata-verification-and-recovery) that always apply.
5. Click `Sync metadata` to scan all repository metadata.
6. After metadata scanning completes, click `Sync packages` to migrate real blob data.
7. If failures occur, fix source permission, network, or storage issues, then click `Retry failed`. It enqueues the failed assets again and starts the worker.
8. Wait until **Status** is `finished`.

`Sync metadata` only discovers and records assets to migrate. It does not download real blobs. Real package files are migrated by `Sync packages`.

`Package progress` counts processed files, including failed files. Thus 100% does not mean that the migration is successful or complete. For hosted Yum repositories, a final check follows the last file: **Status** stays `running` and **Phase** shows **Verifying**.

### Docker End-To-End Validation

Docker / OCI repository migration uses the same two-step `Nexus Repository Data` flow. For local validation, pass `repositories` or `repositoryNames` so the job only scans the Docker hosted repository under test instead of every hosted repository.

The local reference Nexus defaults to `http://localhost:28090/`:

```bash
scripts/docker-compat/migration-e2e.sh
```

The script pushes a fixture image to the source `docker-hosted` repository, migrates only that Docker hosted repository's metadata and blob data, then pulls the same image from the kkrepo Docker connector and verifies the digest.

### Swift Migration E2E Boundaries

The current Swift migration workflow uses a Nexus 3.94 fixture and runs these source/target database lanes:

| Nexus source metadata | kkrepo target |
| --- | --- |
| Datastore H2 | MySQL |
| Datastore PostgreSQL | MySQL |
| Datastore PostgreSQL | PostgreSQL |

Each lane publishes a signed archive with metadata and a repository URL to Nexus, then verifies the actual Nexus 3.94 persistence boundary: archive bytes and checksum survive, the default manifest is exported, the versioned manifest is reconstructed from the archive, and the source-blob timestamp becomes `publishedAt`. Nexus 3.94 does not persist the supplied signature, original metadata, or repository URL, so the target must remain unsigned and must not fabricate metadata or an identifier mapping. The lanes also verify cross-replica reads, restart/resume, exact row-count idempotency, the fail-closed proxy-secret path, and explicit target-side credential completion. Conditional writer contracts separately prove that optional fields are preserved when a source export does contain them. The 3.92.x-3.94.x version/shape gate is covered by source-profile contracts; the live matrix does not imply support for versions outside that range or for an unrecognized datastore shape.

### Conda Migration E2E Boundaries

Conda reuses the existing migration workflow rather than a separate job. The matrix covers Nexus 3.92.0 with PostgreSQL metadata plus Nexus 3.94.0 with H2/PostgreSQL metadata, and exercises MySQL as well as PostgreSQL kkrepo targets.

Each enabled lane creates native Conda hosted/proxy/group definitions in Nexus, publishes an installable package, verifies source `repodata.json`, then runs migration preflight and package sync. Acceptance verifies recipe settings and member order, exact package bytes/SHA-256, rebuilt target repodata, real `conda search/create/list` through the migrated group, protocol-table row counts, restart/resume idempotency, and cross-replica reads where the lane provides a second target replica. Generated Nexus repodata/channeldata is deliberately not copied as package content.

### APT Migration E2E Boundaries

APT reuses the same representative Nexus 3.92 PostgreSQL and Nexus 3.94 H2/PostgreSQL source lanes, with MySQL and PostgreSQL targets. Each enabled lane creates a native signed hosted repository and installable `.deb`, proves the live datastore fingerprint, verifies preflight keeps the target offline without transferring key material, restores the package with checksum validation, explicitly imports the temporary test key, rebuilds Release/InRelease/Packages, and runs a real `apt` install. Protocol row counts and cross-replica reads are checked where available; generated source metadata is not copied.

### Alpine Migration E2E Boundaries

Alpine runs in the Nexus 3.94 H2/PostgreSQL representative lanes and covers both MySQL and
PostgreSQL targets. Each enabled lane creates native signed hosted/proxy/group definitions,
publishes an installable APK v2 dependency graph, validates the source index signature and package
bytes, and proves the exact datastore shape before content migration is accepted. The target stays
offline with zero signing-key rows until the temporary source key is explicitly imported; it then
rebuilds `APKINDEX.tar.gz` and runs real apk-tools `update/add/info`. The lane also verifies exact
package checksums, protocol row counts, generated-index filtering, job resume/idempotency, and
cross-replica reads where a second target replica is available.

### Incremental Migration

For the second and later migrations, set `Metadata since` for incremental migration. `Metadata since` filters by source Nexus asset/blob update time and scans only assets added or updated after that time.

Before cutover, run at least one more incremental sync:

1. Set `Metadata since` to the previous migration start time, or slightly earlier than the previous sync completion time, keeping a small overlap window.
2. Click `Sync metadata` to scan incremental repository metadata.
3. Click `Sync packages` to migrate incremental real blob data.

Existing tarballs and other immutable asset paths are detected and skipped. npm package metadata
(packuments) is fetched again in each new migration job that discovers it, even when its path already
exists on the target. This refreshes the version list and dist-tags without copying existing tarballs
again. Completed items remain completed when resuming the same job.

A new job also refreshes Yum `maven-metadata.xml` files and their checksum files. See
[Yum Metadata Verification And Recovery](#yum-metadata-verification-and-recovery).

To repair an npm repository whose Browse tree contains versions missing from its packument, upgrade
to a version containing the npm migration refresh fix, start a **new** `Sync metadata` job with
`Metadata since` unset, then run `Sync packages`. There is no need to delete the target repository.
Check the missing version in `/repository/<repo>/<package>`, its dist-tags, and `npm pack <package>@<version>`.
Migration takes npm metadata from the source Nexus as authoritative; keep publishing to Nexus until
cutover. Preserve any target-only package metadata before resyncing a target that has already accepted
independent publications.

For other migration fixes that require replacing existing assets, importing affected content again requires an empty target
repository with the same name as the source. Preserve any target-only content before replacing the
target repository, then start a new `Sync metadata` job with `Metadata since` unset and run
`Sync packages`. Starting a new job against an existing target still skips existing paths;
`Retry failed` only retries failed items. For PyPI, package migration enqueues the project and root
Simple indexes for rebuilding; verify the project index and `pip install` after the queue drains.

### Interruption And Resume

Migration tasks, repository scan cursors, asset states, and failure information are stored in the shared database. If kkrepo restarts, the network is interrupted, source Nexus is temporarily unavailable, or the page is closed during migration, continue with:

- If repository metadata scanning is interrupted, click `Continue metadata`.
- If real blob data migration or a final check is interrupted, click `Sync packages` again to continue. Use it also when there are no failed assets to retry.
- After fixing the cause of failed assets, click `Retry failed`. It enqueues them again and starts the worker, so a second click on `Sync packages` is normally unnecessary. If the worker of the job was already active when you clicked, and items stay pending after it stops, click `Sync packages`.
- For hosted Yum repositories, see [Yum Metadata Verification And Recovery](#yum-metadata-verification-and-recovery).

Metadata sync saves the cursor and counters together after each page and reconciles the repository on the final page. Incremental sync can advance through pages with no changes. A late page from another replica cannot overwrite a newer cursor.

Workers renew active downloads every 100 seconds using the database clock. Leases expire five minutes after the last renewal. After a worker stops, click `Sync packages` again after that interval if assets still appear in progress. The next queue scan marks an expired final attempt as failed so you can requeue it with `Retry failed`.

Clicking `Sync packages` again validates the target repositories and resumes work without rewriting an already enabled job. Replicas claim separate assets in the shared database. Each success or final failure updates the repository counters in the same transaction as the asset. The worker reconciles the counters when the queue drains or failed assets are requeued.

Migration is designed to be interruptible and resumable. Completed items remain completed when resuming a job; new jobs refresh discovered npm packuments as described above.

### Yum Metadata Verification And Recovery

**Downloads.** A Yum `maven-metadata.xml` must have the size and the SHA-256 that the source recorded, when they are
available. This check applies to hosted repositories and proxy backups, also when `Validate asset size` is cleared. If
the file is different, the worker reads the metadata of the source again. It imports a newer document, and rejects a
response that does not match the current one.

**Final check.** A source that publishes during the migration can leave a `maven-metadata.xml` and its MD5, SHA-1,
SHA-256 or SHA-512 file from two different versions on the target. They can disagree while the job runs. After the last
file, `Sync packages` compares each document that has a file in the job with its checksum files. It replaces each file
that is only a digest of the correct length, but not the digest of the document. Other checksum files keep their source
bytes, for example a file with a line break or with an uppercase suffix. If jobs on the same repository overlap, the
files agree after the last of them finishes. Proxy backups always keep the source bytes and have no final check.

| Status | Phase | Meaning and action |
| --- | --- | --- |
| `running` | **Verifying** | The final check runs. Wait. |
| `running`, progress 100% | **Running** | If this does not change, the final check stopped. Repair the cause and click `Sync packages` again. The `Error` column shows the cause if the database could store it. The log also has it. |
| `finished_with_failures` | **Completed with failures** | The `Error` column shows the first failed file and its cause. Click `Retry failed` to import the failed files again. If the error says that the file is not a file of this job, and a retry does not repair it, restore its content on the target or remove it, then click `Retry failed`. If the source does not have a file of the job any more, restore it on the source before the retry. |
| `finished` | **Completed** | All files are processed, and no import or final check failed. |

**Interrupted job.** The files can disagree after a worker stops. Wait until the leases expire, five minutes after the
last renewal. Until then, **Phase** can continue to show **Verifying**. Then click `Sync packages` again on the same job,
also if it shows `finished`. The job imports the remaining files and runs the final check again.

**Repeated clicks.** Only one replica at a time can verify a given hosted Yum repository within a job. If you click
`Sync packages` during verification and the request reaches the replica running the job, it combines all such requests
during that pass into one more run. That run checks completed hosted Yum repositories again. Other replicas skip checks
with active leases. The extra run is queued only on that replica. If it stops, click again after the lease expires.

**Continuous writes.** If other jobs replace the same files all the time, the final check stops after a limited number of
attempts, and the `Error` column shows it. When the other jobs are finished, click `Sync packages` again.

If the job is not available any more, start a **new** `Sync metadata` job with `Metadata since` unset, then run
`Sync packages`.

## Domain Cutover

Before you switch traffic, wait until **Status** is `finished` and resolve all failures. A progress of 100% is not sufficient, because it includes failed files and a final check can still run.

After full migration and the final incremental migration are complete, check browse/search, package downloads, checksums, and common client pull behavior for key repositories.

After confirming there are no issues, point the original Nexus domain to kkrepo through DNS or a reverse proxy. Because kkrepo is compatible with Nexus's `/repository/<repo>/...` URL layout, client protocols, and permission/authentication model, clients do not need to modify Maven settings, npm registry, PyPI index-url, Go GOPROXY, Helm repo, Cargo sparse registry URL, Pub hosted URL, Composer repository URL, Terraform `host.services` URL, Swift registry base, Ansible Galaxy server URL, Conda channel URL, APT source URL, Alpine repository URL, or similar configuration for migrated repository formats. APT and Alpine clients must already trust the same signing identities that the administrator explicitly imports on the target.

After cutover, keep the source Nexus for an observation period, and disable source script capability after confirming no further compensation migration is needed.

## Source Script Capability Configuration

Before migrating from Nexus to kkrepo, the source Nexus must allow temporary Groovy scripts to be created and executed through the Script REST API.

The kkrepo migration flow temporarily creates scripts on the source Nexus to compensate for data that regular Nexus REST APIs cannot directly read, such as local user password hashes, API key compatibility information, and hosted repository asset pagination discovery. After script execution completes, kkrepo attempts to delete the temporary scripts.

Format API keys (npm, NuGet, RubyGems, Cargo, Pub and similar) are migrated. Nexus Repository Pro user tokens (User Token Realm, a licensed feature) are not migrated by this version; preflight and the migration report list the affected users and token count and mark the migration incomplete. If the source has a pre-3.71 `user_token` table that the export cannot read, the token count is reported as unknown (unverified) and the migration is likewise marked incomplete. Only the Nexus schema is checked for that table. Its owners are listed only when they match a source user, because Nexus can store them encrypted; other owners are marked unverified. After cutover users generate a new kkrepo user token in Browse under **My Token**. Carrying Pro tokens over is tracked separately.

### Applicability

- Nexus Repository 3.21.2 and later: Groovy scripting is disabled by default and must be explicitly enabled.
- Nexus Repository 3.21.1 and earlier: scripting is enabled by default, but the migration account still needs the required permissions.

Even for migration preflight only, it is recommended to enable script creation first. Otherwise local user password hashes cannot be automatically compensated, and the migration result will list users who need password reset. Repository data migration also cannot create the temporary script used to read source asset metadata.

### Enable Script Creation

Add this configuration to the source Nexus data directory configuration file:

```properties
nexus.scripts.allowCreation=true
```

Configuration file location:

```text
$data-dir/etc/nexus.properties
```

Common deployment paths:

| Deployment type | Common configuration path |
| --- | --- |
| Docker | `/nexus-data/etc/nexus.properties` |
| tar/zip or service deployment | `<nexus-data>/etc/nexus.properties` |

If the file does not exist, create it. If it already exists, append the configuration. Restart the source Nexus after modification for the setting to take effect.

### Docker Example

Enter the source Nexus container:

```bash
docker exec -it <nexus-container> sh
```

Append the configuration:

```bash
printf '\nnexus.scripts.allowCreation=true\n' >> /nexus-data/etc/nexus.properties
```

Exit the container and restart Nexus:

```bash
docker restart <nexus-container>
```

### Kubernetes Environment Variable Example

If Nexus is deployed on Kubernetes, you can also add the JVM system property through `INSTALL4J_ADD_VM_PARAMS`:

```yaml
- name: INSTALL4J_ADD_VM_PARAMS
  value: '-Xms8G -Xmx8G -XX:MaxDirectMemorySize=8192M -Djava.util.prefs.userRoot=/nexus-data/javaprefs -Dnexus.scripts.allowCreation=true'
```

After modifying the Deployment/StatefulSet, restart or rolling-update the source Nexus Pod so the new JVM parameters take effect.

### Non-Container Deployment Example

After finding the Nexus data directory, edit:

```bash
vi <nexus-data>/etc/nexus.properties
```

Add:

```properties
nexus.scripts.allowCreation=true
```

Then restart the Nexus service according to your deployment method, for example:

```bash
systemctl restart nexus
```

### Verification

Use an account with administrator permissions to access the source Nexus Script REST API:

```bash
curl -u '<admin-user>:<admin-password>' \
  -H 'Content-Type: application/json' \
  -X POST 'http://<nexus-host>:8081/service/rest/v1/script' \
  -d '{
    "name": "kkrepo-script-check",
    "type": "groovy",
    "content": "return \"ok\""
  }'
```

If the response is a success status such as 204, 200, or 201, script creation is available. Then remove the test script:

```bash
curl -u '<admin-user>:<admin-password>' \
  -X DELETE 'http://<nexus-host>:8081/service/rest/v1/script/kkrepo-script-check'
```

You can also run Nexus Metadata preflight directly in the kkrepo admin page. If script capability is disabled, the source usually returns `410 Gone` when creating a script and reports that script creation or update is disabled.

## Migration Account Permissions

The source Nexus account used for migration should be an admin account. At minimum, it needs:

- Permissions to read blob store, repository, security, content selector, role, privilege, user, and related configuration.
- Permissions to create, run, read, and delete Script REST API scripts.
- Permissions to read hosted repository asset content that needs to be migrated.

When permissions are insufficient, migration may show `401 Unauthorized`, `403 Forbidden`, or preflight errors indicating certain source objects cannot be read.

## Disable Script Capability After Migration

Script capability is high risk and should only be enabled during the migration window. After migration is complete and no further compensation migration is needed, disable it:

1. Delete or comment out this configuration in `$data-dir/etc/nexus.properties`:

   ```properties
   # nexus.scripts.allowCreation=true
   ```

2. Restart source Nexus.
3. Confirm there are no remaining `kkrepo-*` temporary scripts. If any remain, delete them through the Script REST API.

## FAQ

### `410 Gone`

Source Nexus forbids script creation or update. Confirm `$data-dir/etc/nexus.properties` contains:

```properties
nexus.scripts.allowCreation=true
```

and that source Nexus has been restarted.

### `401 Unauthorized` Or `403 Forbidden`

The migration account failed authentication or lacks permissions. Use the source Nexus admin account for migration, or grant Script REST API and related management-object read permissions.

### `404 Not Found`

Confirm you are accessing a Nexus Repository 3 address and port, and that the path is:

```text
/service/rest/v1/script
```

If Nexus is behind a reverse proxy, confirm the proxy does not block `/service/rest/v1/script`.

### Some Users Still Need Password Reset After Migration

Having source Script API available does not guarantee every local user password hash can be read or written to the target. Preflight and migration results list users who need manual password reset; handle them according to the result.

## Official References

- Sonatype Script API: https://help.sonatype.com/en/script-api.html
- Sonatype Scripting Nexus Repository 3: https://support.sonatype.com/hc/en-us/articles/360045220393-Scripting-Nexus-Repository-3
- Sonatype Configure Ansible with Nexus: https://help.sonatype.com/en/configure-ansible-with-nexus.html
- Sonatype Configure Conda with Nexus: https://help.sonatype.com/en/configure-conda-with-nexus.html
- Sonatype APT Repositories: https://help.sonatype.com/en/apt-repositories.html
