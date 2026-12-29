# Changelog

All notable public changes to kkrepo are documented in this file.

This project follows a pragmatic release process. Stable releases call out migration impact, compatibility changes, operational notes, and any known behavior changes in their release section.

## 1.9.0 - 2026-12-27

### Added

- List repository assets with pagination using `GET /service/rest/v1/assets?repository=...`. Delete individual assets by ID in hosted Maven, npm and Yum repositories. Group listings use the group's name and URLs. (#734)
- Use an ECS RAM role or an ACK OIDC role (RRSA) with the OSS Native SDK instead of storing static access keys. (#751)
- Resume interrupted Yum RPM downloads with HTTP byte ranges. (#733, #743)
- Set `KKREPO_COMPATIBILITY_BASIC_REALM` to reuse credentials tied to a Nexus Basic realm. The default remains `kkrepo`. (#735)
- Disable GitHub version checks with `KKREPO_VERSION_UPDATE_ENABLED=false`. Quickstart honors this setting, and Admin and Browse stop polling when checks are disabled. (#739, #748)

### Fixed

- Compute Maven group metadata checksums and ETags from the merged document. Refresh Maven and Yum indexes and associated Maven metadata checksums on repeat Nexus imports. (#731, #752, #740, #749)
- Keep migrated APT hosted repositories with a wildcard distribution visible and editable. Choose a named distribution before importing packages, uploading or rebuilding metadata. (#746)
- Enforce the Yum hosted layout policy on uploads and preserve it across management and migration. In permissive repositories, Maven can update metadata and checksums under Disable redeploy without replacing RPMs or POMs. (#732, #742)
- Avoid blocking an entire proxy when an upstream refuses a single path. Back off refused Maven and npm paths separately from repository failures. (#737, #745)
- Guard Browse deletions against concurrent changes, restore the npm `latest` tag after deletion, and invalidate cached Raw metadata when attributes change. (#754, #761)
- Finalize Pub uploads against the original blob store and keep staged archives available after a failed attempt. (#759, #763)
- Open proxied Docker blobs through the configured store and avoid reopening them after progressive cache writes. (#760, #762)

### Changed

- Use a single PutObject for small verified S3 and OSS uploads, avoid redundant Raw metadata writes, and skip request details when logging is disabled. (#757, #764, #753)
- Resolve inherited proxy settings once per group. Builds now use Maven Central by default. (#747, #741)

### Upgrade Notes

- MySQL and PostgreSQL remain at Flyway V80. Back up the database before upgrading.
- **npm audit:** kkRepo has no advisory source. Audit endpoints now return HTTP 400 instead of reporting zero vulnerabilities. Standalone `npm audit` fails; `npm install` and `npm ci` still work. Check any CI step that expects an audit report. (#736)
- **Blob stores:** the storage engine cannot be changed after creation, even on an empty store. Credentials and supported authentication methods can still be changed. (#756)
- **Proxy routing:** new repositories created through the Nexus-compatible proxy API inherit an enabled system proxy. Existing routes are preserved. The internal API still defaults to direct access when no route or proxy is specified. (#738, #747)

## 1.8.1 - 2026-12-25

### Added

- Limit anonymous access to up to 256 IPv4 or IPv6 addresses and CIDR ranges in **Security → Anonymous**. The list applies to repository requests, Browse, search and anonymous Docker token issuance and reuse. An empty list leaves access unchanged. Repository permissions still come from the anonymous account's roles. (#726)

### Fixed

- Preserve a standalone `*` distribution on APT proxy repositories. After a Nexus migration, existing proxies work in Admin, the REST API and Terraform without a database repair or a second migration. Hosted repositories and metadata rebuilds still require a named distribution. (#725)
- Let last-download cleanup policies use the file's last update when no download was recorded. A recorded download takes precedence. Browse shows when no download was recorded, and Try Run and execution history show which date determined a match. This does not create download records. (#729)
- Align OIDC and LDAP fields, pickers and switches with other Admin form controls. (#722)

### Changed

- Reduce cleanup scan work while download tracking warms up and batch checks for protected Hugging Face revisions. (#729)
- Avoid duplicate CI test runs and reuse database containers across isolated OHPM tests. (#727)

### Upgrade Notes

- Back up the database before upgrading. Flyway V80 adds a nullable source list on MySQL and PostgreSQL. Upgrade every replica before relying on source restrictions. Behind a reverse proxy, check `KKREPO_TRUSTED_PROXIES` and verify which client address kkRepo sees. (#726)
- New last-download policies enable **Use the last update when no download is recorded** by default. Existing policies keep their previous behavior unless you opt in. Changing this setting pauses the schedule. Review **Try Run** before re-enabling it. The full tracking window and safety lag still apply. (#729)

## 1.8.0 - 2026-12-24

### Security

- Fix a Docker Registry V2 authorization bypass that could allow unauthorized reads, writes or deletions in private repositories. All 27 releases from **0.2.0 through 1.7.1**, inclusive, are affected when path-based Docker routing is accessible. Upgrade every replica serving these routes to **1.8.0**. Version 0.1.0 predates Docker support. Dedicated Docker connector ports are unaffected.

### Added

- Push and pull through the same Docker group. Groups remain read-only by default. Administrators can select the first direct hosted member as the write target. Pushes require permission on both the group and the target and follow the target's write policy. (#710)
- Manage repositories, blob stores, users and roles through Nexus-compatible REST endpoints. The tested Terraform workflows cover the `sonatype-nexus-community/sonatyperepo` provider versions 1.23.0 and 1.24.0. See the [tested operations and limitations](https://github.com/klboke/kkRepo/blob/v1.8.0/compat-test/nexus-management-mapping.md). (#717)

### Fixed

- Return HTTP 503 for authorized package requests to offline repositories, including cached reads. Admin and Browse distinguish offline repositories from proxies whose remote access is blocked manually or automatically. (#712)
- Preserve distinct file and layer locations in scan findings. Concurrent workers now publish a scan run once and reuse the committed results, keeping the summary and finding counts consistent. (#713)
- Prevent deadlocks during concurrent deletions in sibling directories and npm group cache invalidation by locking shared ancestors in a consistent order. (#718, #719)

### Changed

- Batch deletion of flat Raw hosted directories with 2–500 files. Nested directories retain the existing deletion path. (#720)
- Batch scan finding inserts and avoid repeatedly hashing the same data in the scanner adapter. (#714)
- Use consistent selection and date controls in Admin and Browse. Browse uploads and OHPM Import now share file and directory pickers. (#711, #715)
- Update the AWS SDK, XZ and zstd-jni dependencies. (#695, #696, #697)

### Upgrade Notes

- Back up the database before upgrading. Flyway V79 adds the `nx-metrics-all` privilege on MySQL and PostgreSQL without changing existing role assignments. Review grants for clients that read detailed system status. (#717)
- Complete the rollout across all replicas before enabling Docker group pushes. If you change the write target, restart uploads that were in progress. (#710)
- Back up Terraform state and review a plan before pointing the provider at kkRepo. Changing cleanup policy assignments pauses scheduled cleanup until an administrator reviews the targets and re-enables the schedule. (#717)

## 1.7.1 - 2026-12-22

### Fixed

- Report the actual issue time of Docker bearer tokens and signal invalid tokens in the registry challenge. BuildKit can refresh expired credentials during long builds. (#705)
- Keep **Sync packages** responsive during large Nexus migrations. Workers on different replicas can claim separate assets, renew active downloads, and update progress without recounting the repository after every batch. (#702)

### Changed

- Reduce Docker upload traffic to object storage. After a single PATCH and an empty PUT, kkRepo can publish the verified PATCH object without writing a second copy. When the closing PUT carries a final chunk of known length, kkRepo combines it with the stored chunks without staging it separately. Both paths verify the full length and SHA-256. (#707, #708)
- Use the keyboard to add or revisit search criteria in Browse. The picker highlights existing fields and shows **Group ID** and **Artifact ID** for Maven. (#706)

### Upgrade Notes

- Upgrading from 1.7.0 requires no new database migration or configuration changes. Both MySQL and PostgreSQL remain at Flyway V78.
- Docker uploads can continue across a rolling upgrade. Older PATCH objects without the new session marker use the existing verification and write path.

## 1.7.0 - 2026-12-21

### Added

- Search components and assets through the Nexus-compatible REST API. Filter by repository, format, group, name, version, and keyword, with paged results scoped to visible paths. Component searches include published Ansible collections and hosted Terraform providers. (#655, #679)
- Combine criteria in Browse and share Nexus-style search links. Opening a link at the site root preserves its search fragment. Browse flags unsupported criteria before running the search. (#680, #681)
- Set per-repository scan and deletion limits in the cleanup policy editor, including metadata lookup limits for Maven SNAPSHOT builds. Run details explain when a limit truncated the work. (#676)

### Fixed

- Decode Maven paths once across authorization, routing, proxy requests, and Browse links. Release stale Maven and npm group references after member content changes so unused blobs can become eligible for garbage collection. (#654, #678)
- Allow authenticated asset lookups and searches to complete when sign-in needs to update a directory profile or a migrated password hash. (#675)
- Use the Nexus repository path index for paged exports. Migration plans now include artifact data only for explicitly selected proxy backups and track that selection in the plan hash. (#688, #690)
- Index new and replacement hosted Yum RPMs by header name and version-release. Packages for different architectures share a component and retain separate download paths. (#694)
- Coordinate scan rematches with publication to avoid deadlocks. Handle expected PostgreSQL conflicts and replayed scan tasks without duplicate-key errors. (#674, #682)

### Changed

- Refill available scan slots as work finishes, batch snapshot scheduling, skip active rematches, and give recent uploads a turn during large backfills. (#685, #686, #691, #693)
- Speed up combined MySQL searches and Browse pagination, reduce asset cache churn and idle polling, and stream eligible single-request Docker uploads directly to the verified blob writer. (#636, #687)
- Reorganize Maven modules under `protocols/`, `storage/`, `persistence/`, and `management/`. Update the AWS SDK, LDAP SDK, Maven Artifact, Surefire, and GraalVM build tools. (#637–#644, #646, #649, #651, #656–#669, #671)

### Upgrade Notes

- Upgrading from 1.6.0 applies Flyway V75–V78. Back up the database and allow time and disk space for index builds. PostgreSQL builds search indexes concurrently in V75–V77. MySQL uses existing indexes for those queries. V78 adds scan event flags and indexes on both databases. Existing queued work stays in the ordinary queue.
- Complete the rollout across all replicas before using the new search criteria. Maven proxy and group entries previously cached under paths containing literal percent escapes may need to be fetched again. Background reconciliation checks existing Maven and npm group references in batches.
- Review Maven content selectors against decoded paths. For example, a request containing `%2B` now matches `+`. To access an older hosted file whose stored name contains the literal characters `%2B`, use `%252B` in the URL.
- Existing hosted RPMs keep their previous component bindings until the corresponding RPM is uploaded again. Like Nexus 3.70.1, kkRepo groups architectures under one component (`group=null`). Nexus 3.94 uses the RPM architecture as `group`. When moving from 3.94, search by name and version-release and select the desired asset by path.

## 1.6.0 - 2026-12-11

### Added

- Scope cleanup policies to releases or prereleases and retain a minimum number of versions for npm, PyPI, Helm, and NuGet. Docker policies can remove matching tag aliases or manifests and protect tags by pattern. Large version families are processed in pages. (#591)
- Authorize credential-free repository writes against the configured anonymous user's repository, path, and action privileges when anonymous access is enabled. The built-in anonymous role remains read-only. (#611, #620)

### Fixed

- Hide selector-excluded REST assets from anonymous callers and harden Browse tree rendering. (#622, #587)
- Reduce metadata contention during concurrent cache fills. Batch Docker manifest reference checks and index digest lookups. Browse distinguishes image attestations from runnable platforms. (#608, #609, #633, #634)
- Limit scan task claims to available response memory, supersede obsolete rematches, interleave content scans, and prevent a deadlock during task creation. Scanning controls load independently of summary aggregates. (#612, #613, #614, #619)
- Support pre-LSE ARM64 CPUs in Native release images and archives. Resolve the Go major version from the suffix of gopkg.in paths whose final name starts with v. (#625, #631)

### Changed

- The OHPM import screen follows the selected source and saved job state. Proxy, download offload, OIDC, and LDAP configuration use accessible enable switches. (#588, #589)
- Helm chart and application versions now match the kkRepo release. Updated AWS and OSS SDKs, RE2/J, zstd-jni, and Maven build plugins. (#600, #592–#596, #627–#630)

### Upgrade Notes

- Upgrading from 1.5.2 applies Flyway V73 and V74 on MySQL and PostgreSQL. Back up the database before upgrading. Allow time and disk space for the cleanup paging and Docker digest indexes on large installations.
- Upgrade all replicas before enabling scoped cleanup rules. During a rolling upgrade, older replicas can serve cached metadata for changed or deleted paths until expiry (by default 60 seconds for hits and 5 seconds for misses). (#591, #608)
- If anonymous access is enabled, review the configured anonymous user's existing write and delete privileges before upgrading. These grants can authorize requests without credentials. (#611)

## 1.5.2 - 2026-11-28

### Security

- Fix a reported authorization issue in which unauthenticated requests could read, upload, or delete artifacts in a private Maven hosted repository with anonymous access disabled. We recommend that all installations upgrade.

### Added

- Use a CLI user token for Docker login and other HTTP Basic clients. API keys and bearer tokens now apply the current role mappings for external users. (#549)
- Group scan findings by package or artifact, hide findings covered by waivers, and waive a package version across findings. (#571)

### Fixed

- Keep S3 and OSS clients usable when callers request different configurations for the same blob store. (#573)
- Keep newly generated Admin API keys available to copy, and show published R hosted indexes in Browse. (#576, #584)
- Use the OrientDB bucket/name index for the first page of a Nexus repository-data export, avoiding an initial full-bucket sort. (#581)

### Changed

- Reorganize Admin and Browse by feature and update their shared components, navigation, forms, and feedback. (#579, #580)
- Simplify the repository capability matrices, reorganize the English and Chinese READMEs, and add a Turkish README. Document Nexus REST API alignment and the plugin architecture decision. (#470, #509, #577, #578, #582, #583)
- Update the AWS SDK BOM, Maven artifact library, and GraalVM Native Build Tools. (#563, #565, #566)

### Upgrade Notes

- When upgrading from 1.5.1, MySQL and PostgreSQL apply Flyway V72 for Docker and Conan bearer-token credential tracking. Back up the database before upgrading and retain the configured credential encryption secret.

## 1.5.1 - 2026-11-23

### Added

- Configure a system outbound proxy in Admin. Proxy repositories can opt in, use repository settings, or connect directly. (#554)
- Manually block outbound access for individual proxy repositories while continuing to serve eligible cached artifacts. Persist verified Maven publication times so cached releases can still pass the minimum-release-age policy after restart. (#556)
- Map exact LDAP or OIDC group and role names to kkRepo roles. Admin Users displays external assignments from the last sign-in. (#560)
- Offload authorized downloads from selected File Blob Stores to a trusted reverse proxy. Admin can configure presets and verify delivery. (#561)

### Fixed

- Repair startup after a 1.4.0 upgrade when repository proxy credentials were encrypted with the legacy fallback key. Startup re-encrypts affected credentials with the configured key and rolls back the entire credential update if a value cannot be read. Docker connector startup reads connector settings without loading proxy credentials. (#569)
- Align checkboxes and routing-rule help in Admin, improve long attribute values in Browse, distinguish active and disabled users, and keep File Blob Store names readable in Download Offload settings. (#551, #553, #567)
- Include rejected proxy upstream addresses and redirect hops in logs. (#555)
- Defer scans when scanner capacity is exhausted and reserve scratch space for the active scan stage. (#557, #558)
- Reject duplicate self-service API key generation. (#559)

### Performance

- Stream cached full npm group packuments. (#562)

### Upgrade Notes

- Back up the database and blob stores, and keep the original `kkrepo.security.encryption.credential-secret`. When upgrading from 1.4.0, stop all old replicas before starting 1.5.1. To return to 1.4.0, restore the pre-upgrade database backup and original configuration.
- MySQL and PostgreSQL apply Flyway V68 through V71 when upgrading from 1.5.0. A direct upgrade from 1.4.0 applies V61 through V71.
- Existing LDAP and OIDC providers keep same-name role matching until administrators disable the compatibility option. New providers require explicit mappings.
- Download Offload is opt-in. Configure the trusted proxy addresses and the reverse proxy before enabling it for a File Blob Store.

## 1.5.0 - 2026-11-21

### Security

- Realm listings now return only public provider metadata. Settings readers can inspect the realm order while LDAP bind passwords and OIDC client secrets stay private. Saving the order preserves concurrently rotated credentials. (GHSA-54fv-m22h-7x2j)
- REST and legacy UI component uploads now verify the authenticated user's write permission on the destination repository before storing an artifact. (GHSA-jjmj-qj4j-27fw)

### Added

- Add OHPM hosted, proxy, and group repositories with signed login, and support R binary packages in hosted and group repositories. (#491, #494, #497)
- Add Azure Blob Storage as a blob store, including managed identity and workload identity authentication. (#498)
- Configure HTTPS for Docker connectors with shared TLS bundles, and retain recent Docker images in cleanup policies. (#525, #526)
- Stream uncached proxy downloads when enabled, and clean timestamped Maven snapshot builds with bounded inventory scans. (#507, #515)
- Add twelve interface languages and update the repository format list on the Browse welcome page. (#532, #533)

### Fixed

- Preserve missing metadata semantics for Maven 3.10, accept Swift manifests with older tools requirements, and preserve PyPI release-age checks across cache eviction. (#502, #503, #511, #529)
- Restore cleanup scheduling in Native deployments and correct APT version retention. Fix Docker catalog and tag pagination for PostgreSQL. (#496, #514, #536)
- Allow bounded archive-local links during TAR and CPIO scanning. (#548)

### Upgrade Notes

- Upgrade every replica to 1.5.0. Back up the database and blob stores before the upgrade. Flyway applies migrations V61 through V67 to MySQL and PostgreSQL.
- If a settings-read account could have viewed configured provider credentials, rotate the affected LDAP bind password or OIDC client secret. Review unexpected hosted uploads and package metadata changes during the affected period.

## 1.4.0 - 2026-11-05

### Added

- Nexus-compatible ALLOW/BLOCK routing rules with path previews, usage inspection, proxy bindings, and atomic configuration migration. Proxy GET/HEAD enforcement precedes cache and upstream access; groups retain ordered fallback to permitted members. Every replica loads policy at startup and refreshes immutable snapshots in the background. (#454)
- Minimum release age for Go, Maven, and PyPI proxies extends the existing npm setting. Enabled policies filter indexes and gate direct downloads, including previously cached content, while hosted repositories remain unaffected. (#467)
- Scoped artifact-scanning readers can enter Admin without global administration. Repository visibility and server-authorized capabilities control navigation and actions; independent waiver grants and built-in scanning privileges support minimal roles. (#466)
- The scanning UI defaults to current findings and can include historical results. Filtering applies to related artifact and waiver views; existing API defaults remain unchanged. (#440)

### Fixed

- Preserve multiline Galaxy descriptions and Raw first-segment colon paths; apply configured repository URL prefixes to actual routes and generated URLs; derive client provenance consistently from explicitly trusted proxy hops. (#435)
- Permit deletion of emptied migrated Docker and empty hosted Yum repositories. Docker catalog access honors repository read permission, and generated Docker origins retain externally visible HTTPS proxy information. (#437, #444, #446, #464)
- Release database connections during Docker upload streaming, storage reads, digest verification, and final blob I/O. Short fenced publication transactions coordinate concurrent append, cancel, completion, and blob-reuse races across replicas. (#462)
- Serve APT packages stored beneath `dists`, preserve APT settings in Browse directory details, and renew expiring hosted APT metadata without requiring package uploads or configuration edits. (#443, #469, #488)
- Proxy Raw directory pages with Nexus-compatible behavior, retain missing-file responses across repeated Hugging Face probes, and paginate GitHub tags before Swift SemVer filtering. (#463, #486, #483)
- Adding optional proxy backups no longer narrows an omitted hosted selection during Nexus migration; explicit hosted selections and explicit-only proxy backups remain supported. (#484)

### Changed

- Refresh Spring Boot, AWS SDK, OSS SDK, zstd-jni, GraalVM build tools, Surefire, and JaCoCo dependencies. (#447, #448, #449, #450, #451, #474, #475, #476, #477, #478)
- Quickstart defaults, Dockerfile packaging, deployment documentation, Helm application version, runtime checks, and the optional scanner profile now use `1.4.0`.

### Upgrade Notes

- Upgrades from `1.3.4` apply Flyway V60 on MySQL and PostgreSQL. It seeds scanning privileges while preserving existing ID/name collisions and ordinary role assignments; it does not automatically grant scanning access to ordinary users. Back up the relational database and blob store together, allow migrations to complete, and upgrade all replicas before relying on the new scoped Admin entry point.
- Routing-rule edits and bindings converge through background refresh (30 seconds by default). Startup fails if the initial policy cannot be loaded; subsequent refresh failures retain the last successful snapshot. Complete the rollout before relying on routing enforcement across every replica. No routing-rule schema migration is required.
- Minimum release age is disabled by default (`0` minutes). Go uses commit time, not publication time; Maven relies on upstream POM `Last-Modified` and exempts SNAPSHOTs; PyPI requires JSON index upload timestamps and returns 502 for unsupported upstreams when enabled. Quarantined direct downloads return 403 for these three formats, while npm retains 404. Consult the minimum-release-age guide before enabling policies.
- A configured custom repository URL prefix now moves actual routes, rather than only changing displayed URLs. Check reverse-proxy forwarding and client URLs when using a non-default prefix; reserved or ambiguous prefixes prevent startup. Configure trusted proxy hops explicitly for accurate client provenance. Historical uploader addresses are not rewritten.
- Hosted APT expiration refresh uses the existing durable publication queue and signing configuration; allow background publication to finish before retrying an expired index. Existing migration jobs are not rewritten by the hosted-selection fix; create a new job with the intended selection when needed.

## 1.3.4 - 2026-10-23

### Security

- Harden post-login, logout, and OIDC return-target validation across the server and UI. Alternate URL separators, control characters, protocol-relative targets, and absolute URLs can no longer redirect users outside the kkRepo origin. Upgrade every JVM and Native replica to `1.3.4` to address GHSA-vvvm-fx67-445x.
- Escape Browse asset download URLs and restrict inline scripts through Content Security Policy. Crafted raw repository paths can no longer inject executable markup when an asset detail is viewed. Upgrade every JVM and Native replica to `1.3.4` to address GHSA-fxj4-cwgv-rcqp.

### Upgrade Notes

- Upgrading from `1.3.3` adds no database migrations; MySQL and PostgreSQL remain at Flyway V59. Back up the relational database and blob store together before upgrading all replicas.
- Quickstart defaults, Dockerfile packaging, deployment documentation, Helm application version, runtime checks, and the optional scanner profile now use `1.3.4`.

## 1.3.3 - 2026-10-22

### Fixed

- RubyGems ingestion preserves dependency requirements instead of allowing trailing root-level gemspec fields to erase them. The dependency API returns Bundler-compatible string tuples. (#410, #412)
- RubyGems groups merge member compact and legacy indexes so uncached upstream gems are discoverable before download. Aggregation preserves member precedence, platform-specific releases, dependency constraints, yanks, and checksums, with bounded parsing and memory use. Unsupported optional indexes fall back to complete legacy discovery. (#411, #413)
- Durable cache invalidations and generations commit with database writes. Invalidation failures now roll back and reach transaction retries instead of leaving sibling replicas unaware of committed changes; local eviction happens only after commit. The same boundary covers asset/group metadata, authorization, and repository/security catalogs. PostgreSQL lock-not-available errors are retried without treating cancellation or syntax errors as transient. (#414, #415)
- New Nexus migration jobs refresh npm packuments while retaining existing-tarball shortcuts. Publication fencing prevents concurrent jobs or replicas from overwriting newer metadata with stale responses, and hosted/group caches are invalidated transactionally. (#416, #418)

### Changed

- Composer proxy metadata requests skip persistence for unchanged dist routes using bounded comparisons against shared asset/blob records. Warm GET, HEAD, and conditional requests avoid redundant route writes, search updates, and cache-generation bumps while preserving response bytes and validators. Missing or changed routes are still repaired through the existing writer. (#425, #426)
- Update AWS SDK to `2.56.0`, zstd-jni to `1.5.7-23`, and the Windows Swift setup action to `0.5.1`. (#422, #423, #424)
- Quickstart defaults, Dockerfile packaging, deployment documentation, Helm application version, runtime checks, and the optional scanner profile now use `1.3.3`.

### Upgrade Notes

- Upgrading from `1.3.2` adds no database migrations; MySQL and PostgreSQL remain at Flyway V59. Back up the relational database and blob store together before upgrading all replicas.
- Previously ingested RubyGems dependency metadata is not automatically reparsed. For an affected gem, temporarily allow redeployment, re-publish the identical original archive, and restore the write policy. An index-only rebuild cannot recover lost constraints. (#412)
- To repair an affected npm migration, create a new metadata scan with **Metadata since** unset, then sync packages. Resuming the old job does not refresh completed items. Preserve target-only metadata before resyncing independently published repositories: Nexus remains authoritative for imported packuments. Existing tarballs need not be downloaded again. (#418)
- Composer's improvement applies to unchanged warm routes; cold fills still create route records. Existing lock-file routes remain available, and no configuration change is required. (#426)

## 1.3.2 - 2026-10-13

### Security

- Fix a critical authentication and authorization bypass in management APIs caused by inconsistent request-path interpretation. Management authentication, permissions, CSRF checks, rate limiting, and audit selection now use Spring MVC-compatible segment matching. Both JVM and Native deployments are affected by GHSA-5gj5-2jx6-8vcq in versions through `1.3.1`; upgrade every replica to `1.3.2`.

### Added

- Conan manifest limits can be configured globally and per repository. Admin shows effective limits and their source. (#401, #402)
- Browse supports directory deletion with permission checks, explicit confirmation, and shared confirmation dialogs. (#409)

### Changed

- Upgrade zstd-jni to `1.5.7-22` with complete Native FFM metadata, update AWS SDK to `2.55.13`, and refresh the Go setup action. (#404, #405, #406)
- Add Alipay and WeChat Pay sponsorship links. (#403)
- Quickstart defaults, Dockerfile packaging, deployment documentation, Helm application version, runtime checks, and the optional scanner profile now use `1.3.2`.

### Upgrade Notes

- Upgrading from `1.3.1` adds no database migrations; MySQL and PostgreSQL remain at Flyway V59. Back up the relational database and blob store together before upgrading.
- Upgrade all replicas promptly. Until the upgrade is complete, restrict access to trusted clients at the network or reverse-proxy boundary. Check existing users, roles, API keys, and authentication settings for unexpected changes; affected requests may be missing from management audit logs.

## 1.3.1 - 2026-10-10

### Fixed

- Hosted Yum repositories honor Repodata Depth, generate directory-scoped metadata with relative RPM locations, and preserve the setting during Nexus migration. Routine uploads and deletions rebuild only the affected metadata root through the shared database queue; hosted-only groups support the matching subdirectory endpoints. (#396, #397)
- Native security scanning retains Jackson bindings for scanner requests, capabilities, readiness, and structured errors, fixing `SCANNER_INVALID_JSON` with a healthy scanner adapter. Packaged JVM and Native runtime checks now cover disabled scanning, error propagation, and recovery. (#392)
- Scan validity tooltips explain the effective limit and its source. Policy deletion distinguishes historical revisions and reports actionable conflicts while preserving server-side reference and revision checks. (#393)
- Browse and Admin deep links no longer flash an unrelated default page during initialization. Startup navigation and overlapping login/discovery requests retain the requested destination and current session data. (#394)
- Git LFS format icons render correctly throughout Browse and Admin. Scanner process-group cleanup waits for consecutive quiescent inspections so newly forked children are not missed when their parents exit. (#395)
- Browse Welcome correctly lists Hosted and Group modes for Go and Helm. (#398)

### Changed

- Quickstart defaults, Dockerfile packaging, deployment documentation, Helm application version, runtime checks, and the optional scanner profile now use `1.3.1`.

### Upgrade Notes

- Upgrading from `1.3.0` adds no database migrations; MySQL and PostgreSQL remain at Flyway V59. Back up the relational database and blob store together before upgrading.
- Upgrade all replicas before changing Yum Repodata Depth; older workers do not implement scoped rebuild coordination. For an affected Nexus import, confirm the depth in repository settings and save once to initialize the active settings and enqueue a metadata rebuild; no package re-import is required. A `/fedora-$releasever/` base URL requires depth `1`. If the source export omitted the setting, enter it explicitly, then run `dnf clean metadata` before retrying. (#397)
- Native deployments affected by `SCANNER_INVALID_JSON` should upgrade the server image. No scanner API or database migration is required. (#392)

## 1.3.0 - 2026-10-08

### Added

- Proxy repositories can opt into public HTTPS content GET/HEAD redirects with a standalone `*` in `proxy.allowedRedirectHosts`. The existing editor, exact/domain rules and strict default remain. Public-address validation, DNS pinning, TLS, downgrade rejection and credential/cookie isolation are enforced independently; POST and authentication exchanges retain strict rules, including Hugging Face and Conan integration paths. (#384, #385)
- Administrators can delete unused, empty blob-store configurations. Database locking coordinates deletion with repository assignments and registered uploads; referenced stores, registered blobs, and persisted upload sessions prevent deletion. Backing files, objects, and buckets are retained. (#390)
- Browse supports a resizable tree/detail split pane with keyboard controls, reset, minimum widths, and browser-local width persistence. (#379)

### Fixed

- Hosted npm `ALLOW_ONCE` rejects concurrent tarball replacement at the persistence boundary. Package publication and multipart upload roll back all attachment and metadata changes when a write fails, while new versions and proxy-cache refreshes remain supported. Transient contention retries the complete staged publication in a fresh transaction. (#387, #388)
- Nexus PyPI migration preserves package, signature, index, and metadata-sidecar asset kinds so migrated packages appear in generated Simple indexes, including on PostgreSQL. (#383, #386)
- Malformed upstream redirect locations become remote I/O failures instead of unhandled errors. Maven groups continue to later members; direct proxies return 502 when the upstream redirect is invalid. (#378, #380)
- Browse explains an empty Upload page instead of silently redirecting users, with guidance appropriate to their repository permissions. (#382)

### Changed

- Shared repository upload, fenced-lease, versioned-snapshot, migration-checksum, and UI primitives reduce duplication while retaining protocol-specific behavior and distributed coordination. (#381)
- AWS SDK, Guava, Commons Lang, Maven Artifact, ArchUnit, and the CI cache action were refreshed. (#371, #372, #373, #374, #375, #376)
- Quickstart defaults, Dockerfile packaging, deployment documentation, Helm application version, runtime checks, and the optional scanner profile now use `1.3.0`.

### Upgrade Notes

- Upgrading from `1.2.1` adds no database migrations; MySQL and PostgreSQL remain at Flyway V59. Back up the relational database and blob store together before upgrading.
- The PyPI migration fix applies to new imports and does not rewrite previously imported assets. For an affected repository, preserve target-only content, prepare an empty same-name target repository, create a new Sync metadata job with Metadata since unset, then Sync packages and verify the generated index with pip. Rerunning an old job against existing paths is insufficient; see the Nexus migration guide. (#386)
- The standalone redirect `*` is opt-in for public HTTPS content GET/HEAD with an HTTPS upstream and direct transport. Existing exact/domain allowlists and the strict default remain unchanged; authentication and token exchanges are not widened. (#385)
- Delete blob-store configurations only after uploads and connection checks have finished across all replicas. Deletion does not drain unregistered in-flight I/O, erase backing storage, or clean up untracked objects; a concurrent operation may fail and require external cleanup. (#390)

## 1.2.1 - 2026-10-04

### Added

- Git LFS hosted repositories support Batch upload/download, basic transfers, verify, HEAD, byte ranges, conditional reads, Basic authentication, and GenericToken authentication at `/repository/<repo>/info/lfs`. Objects are verified for SHA-256 and exact length before publication; database-backed upload contexts, leases, fencing, and recovery coordinate replicas. Admin, Browse, Search, content selectors, manual deletion, and shape-verified Nexus 3.94.x hosted migration are included. Git commits and refs remain on the existing Git server. (#367, #368)
- JVM and Native deployments can trust private certificate authorities through a multi-certificate PEM bundle using `KKREPO_TLS_CA_CERTIFICATES` / `kkrepo.tls.ca-certificates`. The bundle augments the active Java truststore for S3, OSS Native, and upstream HTTPS clients, including HTTP CONNECT and SOCKS routes, while retaining certificate-chain and hostname verification. (#366)

### Fixed

- Docker proxy and group requests release upstream 401 challenge connections before acquiring or refreshing bearer tokens. Concurrent cold pulls and token failures no longer exhaust the registry connection pool; successful manifest and blob responses remain streamed. (#365)

### Changed

- Outbound HTTP connection-pool acquisition has an independent, configurable 10-second default timeout through `KKREPO_OUTBOUND_PROXY_CONNECTION_REQUEST_TIMEOUT_MS`. TCP connection and response timeouts remain separate. (#365)
- Full E2E splits real-client tests into core, system, and Swift shards, reuses prepared SDK/Swift environments, and verifies complete protocol/runtime/database and cleanup coverage. Nexus, migration, OCI, and platform-specific checks remain enabled. (#364)
- Quickstart defaults, Dockerfile packaging, deployment documentation, Helm application version, runtime checks, and the optional scanner profile now use `1.2.1`.

### Upgrade Notes

- Existing `1.1.1` MySQL and PostgreSQL deployments upgrade through Flyway V59, which adds Git LFS object coordination and upload-recovery tables. Back up the relational database and blob store together before upgrading.
- Git LFS is hosted-only: proxy/group repositories, Git hosting, file locks, tus, direct-to-S3 transfers, generic component uploads, and automatic Cleanup are not supported. Opaque LFS objects have `NOT_APPLICABLE` scan coverage, not a clean vulnerability verdict; manual deletion may break historical Git checkouts.
- PEM CA bundles are optional and loaded at startup. Mount the same readable bundle on every replica and restart after certificate updates. A missing, empty, or malformed configured bundle prevents startup.

## 1.1.1 - 2026-10-01

### Fixed

- npm proxy downloads resolve the original upstream `dist.tarball` URL, including scoped filenames, separate metadata/download prefixes, nested paths, encoded paths, and query strings. Existing lockfiles, minimum-release-age checks, offline cache reads, group URL projection, and Browse navigation retain the full tarball identity. (#359)
- NuGet proxies discover search, autocomplete, package, and registration resources from the upstream V3 service index. Group registration links retain their source member and query identity, paginated metadata is expanded within bounded limits, and resource credentials remain protected by existing origin rules and shared-secret routing proofs. (#344, #345)
- Docker proxy and group tag/catalog pagination preserve query parameters through upstream requests and authentication retries. Browse generates valid Docker pull/tag/push references, and global search finds existing Docker tags by image, tag, or digest with permission-aware pagination. (#348, #360)
- Native images register the zstd FFM downcalls required by JDK 25 and GraalVM, fixing Conda `repodata.json.zst` decoding with the updated zstd binding. (#354)
- Repository scan settings allow explicit policy assignment or unassignment and show effective validity, including built-in rules, disabled policies, and combined age limits. (#349)

### Added

- Administrators can delete unused security scan policies and all their revisions. Referenced policies return a conflict; database locking coordinates deletion with assignments, waivers, and scan-state writes across replicas. (#350)
- Proxy redirect allowlists support leading subdomain patterns such as `*.quay.io`, including deeper subdomains while excluding the apex. Existing outbound address validation and cross-origin credential isolation apply to every redirect. (#358)

### Changed

- Quickstart defaults, Dockerfile packaging, deployment documentation, Helm application version, runtime checks, and the optional scanner profile now use `1.1.1`.
- Development and acceptance-test S3 fixtures use pinned RustFS and AWS CLI images. The AWS SDK, GraalVM Native Build Tools, and zstd-jni dependencies were refreshed. (#345, #351, #352, #354)

### Upgrade Notes

- Existing `1.1.0` MySQL and PostgreSQL deployments upgrade through Flyway V56-V58. Back up the relational database and blob store together and allow migrations to complete before serving traffic. V56 adds PostgreSQL policy-reference indexes; V57 adds Docker tag ordering indexes; V58 adds separate rebuildable npm full-path release-index tables.
- PostgreSQL V56/V57 indexes are built concurrently outside a transaction; MySQL V57 uses online index creation. Allow time and disk capacity for large tables. The npm index rebuilds lazily from shared raw metadata, and existing Docker tags become searchable without a backfill or repush.
- Keep the same deployment credential secret on every replica so NuGet group routing proofs and encrypted queries can be verified consistently. Upstream credentials remain limited to the configured origin.
- Scan policy deletion applies to an unused policy's complete revision history; repository, scan-state, and waiver references must be removed before deletion is allowed.

## 1.1.0 - 2026-09-24

### Added

- AWS RDS / Aurora IAM database authentication for MySQL and PostgreSQL, with fresh signed tokens for new physical connections, verified TLS, workload credential refresh, Native runtime selection, and Helm configuration. Password authentication remains the default. (#340)
- IPv4 and IPv6 CIDR ranges in trusted-proxy configuration, matched against the immediate peer address with startup validation and consistent forwarded-header handling. (#341)
- Opt-in NTLM upstream authentication for NuGet proxy repositories, including encrypted credentials, domain/workstation settings, repository-isolated connections, and Nexus migration support. (#322)
- Operational storage usage in Admin: blob and asset counts, registered and logical sizes, pending-cleanup totals, numeric sorting, filtered summaries, and blob-store-to-repository drill-down. Large counts and byte totals retain exact integer precision. (#307)
- Security findings show affected artifacts; scan tasks expose asset paths and Browse links; repository views expose effective scan settings and policy sources; tasks and runs support completion-time sorting with cursor pagination. (#334, #335, #336, #337)

### Fixed

- Enabling group scanning reuses eligible member scan results and backfills group policy state instead of unnecessarily rescanning existing artifacts. (#333)
- Native images honor the security-scanning runtime toggle instead of omitting required beans during AOT compilation. Missing scan-result ages no longer break management views. (#315, #325)
- Anonymous repository authentication challenges preserve client login behavior, including NuGet clients using LDAP credentials. (#314)
- Nexus migration accepts null-valued security documents and preserves useful diagnostics for exceptions with empty messages. (#332, #313)
- Cleanup scheduling safely handles missing Quartz fire times. (#312)

### Changed

- Quickstart defaults, Dockerfile packaging, deployment documentation, Helm application version, runtime checks, and the optional scanner profile now use `1.1.0`.
- S3 credential guidance is available in a field tooltip; Bouncy Castle, AWS SDK, GraalVM Native Build Tools, zstd-jni, Maven Exec Plugin, and Swift setup dependencies were refreshed. (#304, #316, #317, #318, #319, #320, #321)

### Upgrade Notes

- Existing `1.0.2` MySQL and PostgreSQL deployments upgrade through Flyway V54-V55. Back up the relational database and blob store together, and allow index migrations to complete before serving traffic. V54 adds a repository-usage covering index; V55 adds scan-completion indexes. MySQL uses online index creation and PostgreSQL uses non-transactional concurrent index creation; allow additional time and disk capacity for large installations.
- IAM database authentication and NuGet NTLM are opt-in. Existing database passwords and Basic/Bearer upstream authentication remain unchanged. IAM requires deployment-specific AWS permissions, database-user grants, and CA trust; automated signing/TLS fixtures do not verify a live AWS account.
- Trust only dedicated proxy addresses or subnets and apply the same settings to every replica. Invalid CIDR entries prevent startup. NTLM support does not add Kerberos/SPNEGO or Windows login to kkRepo.
- Storage usage is a cached operational snapshot, not a quota or physical bucket-size measurement; group repository logical usage is not applicable.

## 1.0.2 - 2026-09-18

### Added

- AWS S3 blob stores can use the AWS SDK default credentials chain, including environment session credentials, EC2 instance profiles, EKS Pod Identity, and IRSA. Admin and API credential-source selection can explicitly clear saved static keys; credential refresh remains owned by each SDK client. OSS Native stores continue to require static credentials. (#302)
- Scanner database updaters support a custom Grype database mirror URL and CA certificate, with Compose and Helm configuration for internal HTTPS mirrors while preserving serving-scanner egress isolation. (#277)

### Fixed

- UI redirects honor trusted forwarded headers and preserve the configured servlet context path, preventing HTTPS reverse-proxy deployments from redirecting users to the wrong origin. Untrusted forwarded origins remain ignored. (#291)
- The npm web-login probe returns HTTP 405 so pnpm 11 can fall back to legacy token authentication; the exact probe is accessible before repository authentication, while the legacy endpoint still validates credentials. (#295)
- Maven groups continue to later members when a proxy member rejects an outbound address or redirect. Direct proxy diagnostics and unrelated security failures retain their existing behavior. (#298)
- Go hosted, proxy, and group requests decode percent-encoded uppercase module escapes before authorization. A shared URI path decoder preserves literal plus signs, validates UTF-8, rejects unsafe path segments, and removes repeated decoding across protocol handlers. (#300)

### Changed

- Quickstart defaults, Dockerfile packaging, deployment documentation, Helm application version, runtime checks, and the optional scanner profile now use `1.0.2`.
- The AWS SDK and GraalVM Native Build Tools were refreshed. (#292, #293)

### Compatibility And Validation

- Regression coverage includes trusted-proxy redirects, real pnpm login, Nexus Maven group failure fallback, uppercase Go module downloads, and protocol-specific URI decoding. (#291, #295, #298, #300)
- S3 credential tests cover environment, IMDSv2, container, and IRSA/STS fixtures, temporary credential refresh, static precedence, multi-replica catalog refresh, and MySQL/PostgreSQL persistence. Real EC2/EKS IAM and deployment configuration remain operator-specific. (#302)

### Upgrade Notes

- Existing `1.0.1` MySQL and PostgreSQL deployments can upgrade in place; no new Flyway migrations are introduced and the schema remains at V53. Back up the relational database and blob store together before upgrading.
- Existing static S3 credentials remain in use until the credential source is explicitly changed. Default credentials require a working AWS SDK credential source on every application replica.
- Custom scanner database mirrors are optional; existing deployments keep the default Grype database source when no mirror is configured.

## 1.0.1 - 2026-09-10

### Added

- Nexus-compatible Helm group repositories with ordered index aggregation, chart and provenance fallback across hosted, proxy, and nested group members, blob-backed metadata caching, database-fenced multi-replica invalidation, migration, and real Helm client coverage. (#272)
- Content Selector management and preview in Admin, including expression validation, permission-aware stored-asset previews, privilege-reference inspection, repository-scoped privilege creation, bounded compiled-expression caching, and conservative SQL candidate filtering before full authorization checks. (#283)
- OIDC ID-token verification supports `ES256` with EC P-256 JWKs, strict JOSE key/algorithm checks, and sanitized validation diagnostics while retaining the existing RSA path. (#267)

### Changed

- Quickstart now includes a readiness sidecar that supports `docker compose up --wait` for JVM and Native runtimes with either MySQL or PostgreSQL, while preserving scanner network isolation. (#286)
- Quickstart defaults, Dockerfile packaging, deployment documentation, Helm application version, runtime checks, and the optional scanner profile now use `1.0.1`.
- The AWS SDK, Alibaba Cloud OSS SDK, zstd-jni, GraalVM Native Build Tools, Maven Compiler and Surefire plugins, Java setup action, and Swift setup action were refreshed. (#273, #274, #275, #276, #278, #279, #280, #281, #282)
- CI runs the Maven reactor in parallel, keeps database smoke scenarios in their dedicated jobs, publishes their coverage separately, and avoids diagnostic circuit-state reads when PyPI DEBUG logging is disabled. (#267)

### Fixed

- Legacy npm login and logout responses are fully materialized so their JSON bodies match `Content-Length` and no longer terminate early through generic streaming response handling. (#270, #271)
- Docker tag and digest leaves exposed by Browse can be deleted administratively with Nexus-compatible reference semantics, database row locking across replicas, and correct final-reference blob cleanup. (#287)
- Helm scanner byte-limit values are rendered as strings so large integer settings are not converted to scientific notation before Spring configuration binding. (#268)
- PyPI proxy failures now retain the original upstream diagnostic at WARN while repeated circuit-open requests stay at DEBUG, without changing Auto Block behavior. (#267)

### Compatibility And Validation

- Helm group behavior is covered by Nexus 3.94 comparison, official Helm metadata validation, MySQL/PostgreSQL persistence contracts, durable multi-replica coordination, and real Helm client pulls through hosted and proxy members. (#272)
- Content Selector management is covered by Nexus 3.94 comparison, both database backends, two-replica convergence, permission isolation, large candidate sets, browser verification, and the full JVM/Native E2E matrix. (#283)
- Docker Browse deletion is covered against Nexus 3.94 and across MySQL/PostgreSQL with two application replicas; quickstart readiness is exercised across JVM/Native and MySQL/PostgreSQL. (#286, #287)
- OIDC, npm, PyPI, scanner configuration, dependency, and CI changes retain targeted unit, integration, smoke, coverage, CodeQL, and client validation. (#267, #268, #270, #271, #273, #274, #275, #276, #278, #279, #280, #281, #282)

### Upgrade Notes

- Existing `1.0.0` MySQL and PostgreSQL deployments can upgrade in place through Flyway V51-V53. Back up the relational database and blob store together, allow migrations to complete before serving traffic, and do not run mixed application versions after the new schema is applied.
- V51 adds a database-clock-fenced, one-time Helm proxy legacy-cache upgrade. V52 adds generation-safe acknowledgements for durable repository index markers. V53 isolates Helm group invalidation work in a dedicated queue that older repository-index workers cannot claim during a rolling upgrade.
- Helm group repositories are opt-in and are not created automatically. Existing Content Selector expressions remain usable; new or changed expressions are validated before persistence, and delegated management requires explicit privileges.

## 1.0.0 - 2026-08-27

### Added

- Nexus-compatible R / CRAN hosted, proxy, and group repositories with immutable source-package publication, deterministic indexes, snapshot-bound group resolution, migration, cleanup, security scanning, and real R client coverage. (#244)
- Go hosted repositories with validated atomic `.mod`/`.info`/`.zip` publication, write policies, component upload, migration, cleanup, scanning, and complete hosted/proxy group behavior. (#256)
- Database-backed UI theme selection across Admin, Browse, and sign-in, including the original kkRepo design plus Indigo, Ocean, Sunset, JFrog-inspired, and Nexus-inspired themes, with safe fallback and unsaved Admin preview. (#245, #261, #264)
- Nexus-compatible configurable remote index paths for PyPI proxy repositories, including explicit root-index support for upstreams such as PyTorch. (#257)

### Changed

- Repository request routing now uses a fail-closed protocol-handler SPI with deterministic route precedence, while existing protocol behavior remains behind a compatible built-in handler; security-scan persistence responsibilities were split into focused collaborators. (#246)
- Browse upload forms are driven by repository capabilities, adding Raw directory, per-file name, and multi-file controls while retaining strict single-file behavior for NuGet and RubyGems. (#258)
- Browse search navigation, format selection, side-panel scrolling, package-detail layout stability, and shared Admin/Browse scrollbar styling were refined without changing protocol routes. (#260, #263)
- Quickstart defaults, Dockerfile packaging, deployment documentation, Helm application version, runtime checks, and the optional scanner profile now use `1.0.0`.
- Spring Boot, Guava, the AWS SDK, zstd-jni, and GraalVM Native Build Tools were refreshed. (#247, #248, #249, #250, #251)

### Fixed

- Browse deletion now derives Maven release, snapshot, timestamped-snapshot, and version-level metadata coordinates correctly before enqueueing GA/GAV metadata rebuilds. (#241, #242)
- PyPI hosted uploads accept metadata-heavy Twine multipart requests through a bounded, configurable Tomcat part-count limit. (#254)
- MySQL component search no longer loses valid matches when coordinates include InnoDB default stopwords such as `com`. (#259)

### Compatibility And Validation

- R / CRAN includes MySQL/PostgreSQL V49 persistence contracts, multi-replica leases and recovery, Nexus 3.94 black-box comparison, R 4.5/4.6 client E2E, million-row indexed-plan gates, and measured HTTP/client performance checks. (#244)
- Go hosted/group behavior is covered by official Go module validation, live Nexus comparison, real Go client publication/resolution/cleanup flows, multi-replica-safe database transactions, and bounded archive inspection. (#256)
- PyPI index-path behavior and upload limits, Maven browse deletion, repository upload specs, theme persistence, and UI behavior include targeted compatibility, database, contract, and executable JavaScript coverage. (#241, #242, #245, #254, #257, #258, #259, #260, #261, #263, #264)

### Upgrade Notes

- Existing `0.9.0` MySQL and PostgreSQL deployments can upgrade in place through Flyway V49-V50. Back up the relational database and blob store together, allow migrations to complete before serving traffic, and do not run mixed application versions after the new schema is applied.
- V49 adds R / CRAN package, publication, snapshot, group-binding, proxy, tombstone, migration, and lease state. V50 adds the shared default UI theme setting and preserves the existing kkRepo design for upgraded installations.
- New R / CRAN repositories are not created automatically. Existing PyPI proxies retain `/simple` when no remote index path is configured, and existing Go proxy/group repositories keep their current behavior until a hosted member is explicitly created or added.

## 0.9.0 - 2026-08-20

### Added

- Nexus-compatible Alpine APK hosted, proxy, and group repositories with canonical APK v2 publication, signed immutable indexes, ordered group resolution, proxy passthrough or verified re-signing, migration, cleanup, security scanning, and real `apk` client coverage. (#215)
- Hugging Face Models proxy repositories with model, revision, tree, refs, paths-info, and commit-pinned file routes; server-side Git LFS/Xet bridging; bounded shared-database coordination; migration, cleanup, scanning, and real `huggingface_hub`, `hf`, Transformers, and Diffusers coverage. (#224)
- Permission-aware global component search across Browse and Admin, with repository and content-selector authorization, stable keyset pagination, and adaptive MySQL query planning for large installations. (#222)
- Product-version update notifications backed by the latest public GitHub Release, with bounded caching and non-blocking UI integration. (#233)
- Per-repository proxy redirect host allowlists for explicitly trusted upstream domains while retaining the global SSRF and redirect safety policy. (#230)

### Changed

- Node-local TTL caches now use the shared cache module and factory abstraction, preserving rebuildable multi-replica semantics while removing direct server/storage coupling to Caffeine. (#226)
- Browse repository details, OIDC/LDAP settings, account and sign-in surfaces, topbar controls, and welcome-page product copy were refined for denser operation and clearer navigation. The obsolete README architecture diagram was removed. (#212, #227, #229, #231, #234, #235, #237)
- Quickstart initializes its data volume with the UID/GID of the selected JVM or Native runtime, and its defaults, Dockerfile packaging, deployment documentation, Helm application version, and optional scanner profile now use `0.9.0`. (#213)
- zstd-jni, GraalVM Native Build Tools, and the AWS SDK were refreshed. (#216, #217, #218)

### Fixed

- Proxy cache writes now record the triggering client IP, or no IP for background work, instead of placing an upstream URL in the bounded audit column; this prevents valid long proxy URLs from breaking MySQL writes without changing package-client behavior. (#211)
- MySQL component search no longer makes coordinates unmatchable when they include terms shorter than InnoDB's default full-text token size. (#223)
- Repository content paths preserve percent-encoded plus signs instead of decoding them as spaces. (#232)

### Compatibility And Validation

- Alpine and Hugging Face include MySQL/PostgreSQL persistence contracts, multi-replica leases and recovery, Nexus-shape-gated migration, protocol-aware cleanup/scanning, real-client E2E coverage, and measured large-data or Nexus performance gates. (#215, #224)
- Global search authorization is enforced before lookup and remains exact for content selectors; its database paths include million-row MySQL validation and online/concurrent index migrations for both supported databases. (#222)
- Quickstart ownership checks cover JVM and Native runtimes with both MySQL and PostgreSQL, while the audit, redirect, path-decoding, cache, and UI changes retain existing repository client protocols. (#211, #213, #226, #230, #232)

### Upgrade Notes

- Existing `0.8.0` MySQL and PostgreSQL deployments can upgrade in place through Flyway V46-V48. Back up the relational database and blob store together, allow migrations to complete before serving traffic, and do not run mixed application versions after the new schema is applied.
- V46 adds Alpine package, index, signing, lease, and migration state; V47 replaces component-search ordering indexes using online/concurrent database operations; V48 adds Hugging Face model, revision, file, cache, lease, and migration state. Apply V47 during a lower-I/O window on installations with large component tables.
- New repository formats are not created automatically. Import or configure Alpine signing trust before publication, and validate Hugging Face credentials, redirect allowlists, cleanup policies, and scanner scope before production activation.

## 0.8.0 - 2026-08-13

### Added

- Nexus-compatible Conda hosted, proxy, and group repositories with root and nested channels, `.tar.bz2` and `.conda` packages, compressed/current repodata, channeldata, ordered group resolution, migration, cleanup, scanning, and real Conda client coverage. (#186)
- APT/Debian hosted and proxy repositories with validated `.deb` publication, canonical pool paths, signed and by-hash metadata, key rotation, durable asynchronous publication, proxy passthrough or re-signing, cleanup, migration, and Debian/Ubuntu client coverage. APT groups remain unsupported because signed metadata cannot be merged safely. (#188)
- Complete Conan 2 hosted, proxy, and group support with Bearer authentication, recipe/package revisions, atomic publication, resumable uploads, Nexus-aligned Browse paths, migration, cleanup, security scanning, and real Conan client coverage. (#198)
- Dedicated English and Chinese repository guides for all 19 implemented formats, organized under one discoverable documentation hierarchy. (#201)

### Changed

- The development deployment can run the exact merged revision as equal-weight JVM and Native replicas, with coordinated health checks and rollback, so runtime-specific and multi-replica regressions surface under normal traffic. (#192)
- UI session restoration, authentication context loading, and repository permission loading are parallelized and cached safely, reducing first-page and login-state rendering from about ten seconds to below one second on repository-heavy installations. (#205)
- Quickstart defaults, Dockerfile packaging, deployment documentation, and the Helm application version now use `0.8.0`; the optional scanner profile uses the matching `kkrepo-scanner:0.8.0` image.
- AWS SDK, GraalVM Native Build Tools, the Conda setup action, and other workflow dependencies were refreshed. (#189, #190, #191)

### Fixed

- Shared proxy fetching now permits the safe same-host HTTP-to-HTTPS upgrade used by upstream mirrors while preserving redirect allowlists for cross-host, downgrade, and arbitrary-port transitions. (#195)
- Development bootstrap preserves the Nginx bind-mounted configuration when enabling dual-runtime routing. (#193)
- Native replicas now include the complete Spring Session serialization metadata needed for browser login and repeated JDBC-backed session reloads. (#203)
- Conan Browse search is format-scoped, and sparse proxy observations no longer erase an existing package projection after `conaninfo.txt` has populated it. (#202, #204)

### Compatibility And Validation

- Conda, APT, and Conan include MySQL/PostgreSQL persistence contracts, multi-replica coordination, Nexus comparisons, migration coverage, protocol-aware cleanup/scanning, and real-client E2E validation. (#186, #188, #198)
- The release includes targeted Native client validation for JDBC browser-session recovery and client E2E coverage for Conan proxy package downloads. (#203, #204)
- CI no longer treats Conan test fixtures as C++ production sources during CodeQL language detection. (#200)

### Upgrade Notes

- Existing `0.7.0` MySQL and PostgreSQL deployments can upgrade in place through Flyway V41-V45. Back up the relational database and blob store together, allow the migrations to complete before serving traffic, and do not run mixed application versions after the new schema is applied.
- V41 adds Conda registry, metadata, revision, lease, and migration state; V42-V44 add APT package, suite, signing, proxy, publication, retention, and supporting indexes; V45 adds Conan recipe/package revision, upload, source-binding, lease, and migration state.
- The new repository formats are not created automatically. Configure signing keys before exposing an APT hosted repository, and validate proxy credentials, cleanup policies, and scanner scope before production activation.

## 0.7.0 - 2026-08-06

### Added

- Opt-in asynchronous artifact security scanning with Syft/Grype, durable MySQL/PostgreSQL task and result state, CycloneDX SBOMs, vulnerability findings, audit/enforcement policies, waivers, and Admin/Browse integration. A hardened standalone scanner adapter, isolated Docker Compose profile, and multi-replica Helm deployment keep untrusted scanning work outside the kkRepo JVM and off upload request paths. (#170)
- Repository cleanup policies for every current format, targeting Hosted and Proxy repositories with bounded Try Run, manual and Quartz-scheduled execution, run history, cancellation, retries, usage-aware retention, protocol-aware deletion, and database-backed leases and fencing across replicas. (#180)
- Nexus-compatible asset search and detail APIs plus Raw hosted asset deletion, with `nx-search-read`, per-asset repository/content-selector authorization, stable keyset pagination, audit coverage, and cross-replica cache invalidation. (#171)

### Changed

- Admin, Browse, and login surfaces now share a unified design-token foundation for typography, tables, buttons, elevation, and interaction states while preserving the existing DOM and JavaScript contracts. (#162)
- Quickstart defaults, Dockerfile packaging, deployment documentation, and the Helm application version now use `0.7.0`; the optional scanner profile uses the matching `kkrepo-scanner:0.7.0` image.
- AWS SDK, Alibaba Cloud OSS, zstd-jni, GraalVM Native Build Tools, Maven Jar/Flatten plugins, and GitHub Actions dependencies were refreshed. (#164, #165, #166, #167, #168, #169, #176, #177)

### Fixed

- npm hosted publication now stream-decodes base64 attachments to bounded request-local staging files, allowing large packages beyond Jackson's default 20-million-character string limit without materializing the full archive payload in heap. (#173)
- Repository upstream DNS can be delegated to an explicitly configured HTTP or SOCKS5 proxy while direct traffic and non-repository security endpoints retain local resolution, validation, and IP pinning. Explicit private or local upstream targets remain rejected by default. (#175)
- RubyGems hosted, proxy, and group repository roots now return Nexus-compatible HTML for trailing-slash requests and the compatible `400` HTML response for bare roots, without changing explicit metadata or gem download endpoints. (#182)

### Compatibility And Validation

- Security scanning includes MySQL/PostgreSQL persistence contracts, multi-replica coordination, hardened archive and OCI staging limits, Compose/Helm network isolation checks, and an end-to-end vulnerable Maven artifact scan. (#170)
- Cleanup policies are covered across every repository format, both database backends, clustered scheduling, worker takeover, fencing, bounded scans, group-to-source usage attribution, protocol metadata updates, and restart-safe online index migrations. (#180)
- Asset management and RubyGems root behavior include live Nexus comparisons, while npm publication coverage includes a 30 MiB incompressible package through the real npm client. (#171, #173, #182)

### Upgrade Notes

- Existing `0.6.0` MySQL and PostgreSQL deployments can upgrade in place through Flyway V36-V40. Back up the database and blob store together before upgrading, allow time for DDL and online-index work on large tables, and do not run mixed application versions after the migrations are applied.
- V36-V37 add artifact-change, Blob-reference, security-scan, policy, result, and online-index state. Scanning remains disabled by default after upgrade: enabling `KKREPO_SECURITY_SCANNING_ENABLED`, deploying the matching scanner image, and activating repositories are separate explicit steps.
- V38-V40 add cleanup runtime state, clustered Quartz JobStore tables, and cleanup/scan indexes. New cleanup policies always start paused and never delete content until an administrator runs or explicitly schedules them; use a bounded Try Run and retain a tested backup before the first execution.

## 0.6.0 - 2026-07-24

### Added

- Nexus-compatible Ansible Galaxy v3 hosted, proxy, and group repositories, including immutable collection publication, dependency and artifact APIs, import-task recovery, proxy/group coordination, Components API/UI upload, Browse/Search/Admin integration, migration, metrics, and current plus Ansible 2.9 client coverage. (#158)
- npm proxy repositories can enforce a configurable minimum release age across packuments, dist-tags, cached and uncached tarball requests, and group resolution. The default remains `0`, preserving existing repository behavior until administrators opt in. (#141)
- Opt-in Spring AOT and GraalVM Native Image builds, Docker images, archive distributions, automatic launcher runtime selection, runtime hints, and real-client E2E coverage. JVM remains the default runtime. (#151)

### Changed

- Release packages now use a reproducible GitHub Actions matrix: platform-independent JVM archives plus Native Linux `amd64` and `arm64` archives, each in tar.gz and zip formats, with one combined SHA-256 manifest. The Native builds are also published as the multi-architecture `0.6.0-native` and `native-latest` GHCR images.
- Quickstart defaults, Dockerfile packaging, deployment documentation, and the Helm application version now use `0.6.0`.
- Quickstart accepts `KKREPO_RUNTIME=jvm|native`, independently of `KKREPO_DATABASE_TYPE`, and selects the matching JVM or Native release image while preserving explicit image-tag overrides.
- Native startup and memory guidance reflects the measured roughly one-second readiness and below-200-MiB idle memory baseline, while retaining the JVM recommendation for maximum warmed throughput. (#154, #155, #156)
- Maven, Bouncy Castle, XZ, AWS SDK, and GitHub Actions dependencies were refreshed. (#143, #144, #145, #146, #147, #148, #149, #150)

### Fixed

- Docker Bearer challenges and upload, blob, and manifest response locations now honor forwarded host, scheme, and port values only from configured trusted proxies, without changing explicit connector public-URL precedence. (#142)

### Compatibility And Validation

- Native packaging has passed the full real-client E2E matrix on MySQL and PostgreSQL; the release matrix builds Linux `amd64` and `arm64` executables on matching GitHub-hosted runners. (#151)
- Ansible Galaxy behavior is covered against Nexus 3.93.x-3.94.x, current Ansible clients, Ansible 2.9, dual-replica coordination, MySQL/PostgreSQL persistence, and source migration. (#158)
- npm minimum-release-age coverage includes fail-closed timestamp handling, cache revalidation, group policy, indexed MySQL/PostgreSQL state, and existing-repository compatibility. (#141)

### Upgrade Notes

- Existing `0.5.1` MySQL and PostgreSQL deployments can upgrade in place through Flyway V34-V35. Back up the database and blob store together before upgrading, and do not run mixed application versions after the new migrations are applied.
- V34 adds the rebuildable npm release-age index, and V35 adds Ansible Galaxy registry, import, cache, lease, and group-binding state. Large collection archives and package blobs remain in the configured blob store.
- Native archives require Linux and the matching `amd64` or `arm64` architecture. The `0.6.0-native` container tag is multi-architecture and lets Docker select the matching image automatically. Use the JVM archive or container image when maximum warmed throughput matters more than startup time and memory.

## 0.5.1 - 2026-07-18

### Changed

- Quickstart defaults, Dockerfile packaging, deployment documentation, and the Helm application version now use `0.5.1`.
- DNS-pinned outbound requests use Apache HttpClient 5 classic HTTP/1.1. Deployments configured with `kkrepo.proxy.remote-http-version=HTTP_2` log an explicit downgrade warning.

### Fixed

- Outbound URL validation now binds the approved DNS answers to the addresses used by direct, HTTP CONNECT, and SOCKS connections while preserving the original hostname for HTTP Host, TLS SNI, and certificate verification. Redirects are re-resolved and revalidated before connecting, closing the DNS-rebinding/TOCTOU SSRF gap in shared proxy fetches and Docker authentication flows. (#138)
- Terraform upstream paths now use `RemoteUrlBuilder`, preventing request-derived paths from replacing the configured upstream authority. (#138)

### Compatibility And Validation

- Regression coverage verifies immutable DNS snapshots, multi-address failover, direct and proxied DNS pinning, redirect revalidation, TLS hostname verification, Docker registry/token routing, and Terraform upstream URL construction. (#138)
- The full Maven reactor, focused outbound/Terraform suites, GitHub CI, CodeQL, and Codecov patch checks pass for the fix. (#138)

### Upgrade Notes

- `0.5.0` deployments should upgrade promptly, especially when proxy repositories are reachable by untrusted users or can access private networks or cloud metadata endpoints.
- This patch does not add a database migration or require configuration changes. Existing MySQL and PostgreSQL installations can upgrade in place.

## 0.5.0 - 2026-07-18

### Added

- Nexus-compatible Terraform module and provider repositories with hosted, proxy, and group recipes, official discovery endpoints, checksums and detached PGP signatures, archive validation, component upload, Browse/Search/Admin integration, metrics, and Nexus migration support. (#124)
- Swift Package Registry v1 hosted, GitHub-backed proxy, and group repositories with immutable signed publication, manifests, range and cache behavior, identifier lookup, proxy pinning, Browse/Search/Admin integration, cleanup and rebuild workers, and Nexus migration support. (#128)
- Per-repository outbound HTTP and SOCKS5 proxy settings for proxy repositories, including optional credentials, Admin UI configuration, isolated client state, redirect and SSRF controls, and support across shared remote fetch paths and Docker registry authentication flows. (#134, #136)
- A main-merge development deployment workflow for the executable Java 25 jar with health verification, retained releases, and automatic rollback while PostgreSQL and Nginx remain containerized. (#121)

### Changed

- MySQL and PostgreSQL now include equivalent V30-V33 migrations for Terraform registry state and Swift release, manifest, proxy inventory, lease, cache, and group-binding state. (#124, #128)
- Quickstart defaults, Dockerfile packaging, deployment documentation, and the Helm application version now use `0.5.0`.
- Repository permission documentation now defines actions by protocol route and operation, including protocol-specific behavior for Cargo, Pub, Swift, Terraform, and Docker. (#132)
- Pull requests remain gated by Codecov project and patch checks, while main-branch coverage uploads update the baseline without publishing misleading post-merge statuses. (#133)
- Bouncy Castle OpenPGP support was updated to `bcpg-jdk18on` 1.84. (#126)

### Fixed

- PostgreSQL duplicate asset inserts and concurrent Docker manifest upserts now roll expected unique-key conflicts back to transaction savepoints before continuing, while preserving MySQL transaction behavior and database-backed cross-replica coordination. (#117, #122)
- Helm chart parsing is safe under concurrent uploads, and decompressed `Chart.yaml` metadata is capped at 1 MiB before YAML parsing to prevent disproportionate heap use. (#120, #130)
- Docker proxy redirects keep repository credentials on same-origin HTTP-to-HTTPS upgrades, drop them for cross-origin targets, and keep bearer-token retries on the validated HTTPS endpoint. (#136)

### Compatibility And Validation

- Terraform coverage includes official CLI 0.13 and current releases, Nexus 3.92 black-box behavior, hosted and proxy/group resolution, signing continuity, multi-replica coordination, and native proxy-cache migration. (#124)
- Swift coverage includes Nexus 3.94 comparisons, SwiftPM 5.7, 5.10, and 6.x clients, platform-specific lanes, S3-compatible dual-replica resilience, backup/restore, and H2/PostgreSQL source migration. (#128)
- HTTP and SOCKS5 outbound proxy behavior includes authenticated and anonymous isolation, timeout, redirect, TLS, Docker Basic and bearer exchange, and credential-forwarding regressions. (#134, #136)
- Existing Maven, npm, PyPI, Go, Helm, Cargo/Rust, Dart/Pub, Composer/PHP, Docker/OCI, NuGet, RubyGems, Yum, and Raw compatibility paths remain covered by the reactor and live compatibility workflows.

### Upgrade Notes

- Existing `0.4.0` MySQL and PostgreSQL deployments can upgrade in place through Flyway V30-V33. Back up the database and blob store together before upgrading production deployments.
- Terraform and Swift add shared relational coordination and metadata state while keeping artifact blobs behind the configured OSS/S3 storage abstraction. Do not run mixed application versions against a database after the new migrations are applied.
- Validate Terraform signing and proxy/group resolution, Swift publication and migration policy, and any authenticated outbound proxy configuration in staging before enabling the new formats or network path in production.

## 0.4.0 - 2026-07-14

### Added

- First-class PostgreSQL 12+ persistence alongside MySQL, including an equivalent V29 baseline, PostgreSQL-specific JSONB, search, upsert, coordination, locking, and timestamp behavior, and startup validation that the declared database type matches JDBC metadata. MySQL remains the default backend. (#111)
- Composer / PHP hosted, proxy, and group repositories for Composer 2, including Packagist proxy caching, Nexus-style semantic dist paths, Components API/UI archive upload, canonical group resolution, Browse/Search/Usage/HTML View integration, real Composer client E2E, required Nexus live comparison, and explicitly selected Nexus proxy-cache migration. (#100)
- MySQL and PostgreSQL quickstart, development, and compatibility Compose environments, plus a multi-replica Helm chart that supports either external database backend. (#111)
- Real MySQL/PostgreSQL persistence contract suites, two-instance server smoke tests, PostgreSQL 12 minimum-version coverage, PostgreSQL 16 E2E coverage, Flyway parity checks, and expanded protocol, storage, migration, and worker test coverage. (#105, #106, #111)

### Changed

- Persistence is split into a database-neutral `persistence-jdbc` API/shared implementation and ServiceLoader-selected MySQL or PostgreSQL dialect modules. Protocol, server business logic, and Nexus migration code no longer depend on a concrete database backend. (#109, #110, #111)
- The MySQL V1-V29 migration history is preserved byte-for-byte under a backend-specific Flyway location; future migrations must keep MySQL and PostgreSQL versions logically aligned. (#111)
- Quickstart defaults, Dockerfile packaging, deployment documentation, and the Helm application version now use `0.4.0`.
- Maven reactor versioning is centralized in the root `revision` property and flattened to concrete versions in installed or deployed POMs. (#112)
- Project positioning, dependency versions, Codecov reporting, CI coverage, and contributor-facing documentation were refreshed. (#101, #102, #103, #104, #105, #106)

### Compatibility And Validation

- PostgreSQL uses the same repository, security, session, audit, token, migration, cache-watermark, worker-claim, and upload-session contracts as MySQL, including multi-replica cross-node smoke coverage. (#111)
- Composer includes protocol/server tests, a non-skipping Nexus proxy comparison, hosted-to-proxy transitive dependency resolution, Basic-auth rejection, client-cache-cleared lock replay, and Nexus 3.92 datastore migration E2E coverage. (#100)
- The executable jar and container image contain both JDBC drivers, both Flyway database modules, and both persistence backends; the backend is selected at runtime. (#111)
- Existing Maven, npm, PyPI, Go, Helm, Cargo/Rust, Dart/Pub, Composer/PHP, Docker/OCI, NuGet, RubyGems, Yum, and Raw compatibility paths remain covered by the reactor and live compatibility workflows.

### Upgrade Notes

- Existing v0.3.0 MySQL deployments can upgrade in place. Back up the database and blob store together before upgrading production deployments; MySQL remains the default when `KKREPO_DATABASE_TYPE` is not set.
- PostgreSQL support is intended for new PostgreSQL-backed installations or a separately planned and validated data migration. Do not switch an initialized installation between MySQL and PostgreSQL by editing the JDBC URL.
- For PostgreSQL, set `KKREPO_DATABASE_TYPE=postgresql` together with the PostgreSQL JDBC URL and credentials before first startup. Use a currently maintained PostgreSQL release in production; PostgreSQL 12 is the compatibility floor.
- Validate Composer hosted archive policy, group member order, Basic credentials, proxy caching, and explicitly selected Nexus proxy migration in staging before cutover.

## 0.3.0 - 2026-07-12

### Added

- Dart / Pub hosted, proxy, and group repositories, including `dart pub publish`, `dart pub get`, Flutter package resolution, package metadata, archive downloads, `PubToken` authentication, MySQL-backed upload sessions, UI/API upload, browse metadata, cleanup, metrics, migration support, and Nexus 3.92.0 compatibility coverage. (#86)
- Repository-format and artifact-type iconography across Browse and Administration, including precise package/archive file icons and a custom Java archive icon for JAR, WAR, EAR, and AAR assets. (#99)
- Product version and GitHub project links in the Browse and Administration headers. (#97, #98)
- Nginx reverse-proxy deployment guidance and a Nexus-to-kkRepo migration case study. (#72, #78)
- Design references for OpenHarmony ohpm repositories and Dart / Pub repository compatibility. (#80, #85)

### Changed

- Quickstart defaults now use `ghcr.io/klboke/kkrepo:0.3.0`.
- Legacy Nexus Rapture, ExtDirect, Wonderland, internal UI, and legacy component-upload endpoints are disabled by default through `kkrepo.nexus.legacy-ui.enabled=false`; supported REST and repository protocol endpoints remain available. (#87)
- Fresh installations start with anonymous access disabled and explicitly choose anonymous access during initial administrator setup. Existing configured installations are not rewritten. Anonymous identity and role reads now use the refreshable security catalog snapshot with MySQL watermark propagation across replicas. (#96)
- Repository privilege filtering accepts wildcard action grants while preserving concrete action checks. (#73, #79)
- Admin create/edit flows use consistent modal dialogs, recipe-aware repository selectors, and clearer form filtering. (#82)
- Browse and Administration use a vendored Lucide icon system, clearer sortable-column indicators, synchronized tree/detail asset icons, quieter inline URL copy actions, and a less interactive-looking Welcome capability showcase. (#99)
- Project documentation, screenshots, support links, compatibility coverage, and GitHub Actions dependencies were refreshed. (#63, #64, #74, #75, #76, #77, #89, #99)

### Fixed

- Fixed RubyGems migration validation for dependency assets whose blob size differs from the generated dependency payload size. (#65)
- Fixed group repository cache expiry so member-specific maximum ages are honored. (#71)
- Fixed Nexus `ALL` action permission matching and wildcard privilege filtering without broadening concrete authorization checks. (#73, #79)
- Fixed credentialless proxy redirects to CDN-backed upstream content while retaining outbound host policy validation. (#86)
- Fixed fresh-install anonymous defaults and removed the configuration-file fallback as a competing source of truth. (#96)
- Fixed UI affordance and accessibility inconsistencies around icons, file types, URL copying, static capability cards, and sortable headers. (#99)

### Compatibility And Validation

- Dart / Pub includes focused protocol and server tests, Nexus reference black-box tests, real `dart`/Flutter client E2E coverage, and datastore-era migration coverage. (#86)
- Main-branch CI and CodeQL passed on the release baseline, including the Browse and Administration icon contract suites. (#99)
- Existing Maven, npm, PyPI, Go, Helm, Cargo/Rust, Dart/Pub, Docker/OCI, NuGet, RubyGems, Yum, and Raw compatibility paths remain covered by the reactor and live compatibility workflows.

### Upgrade Notes

- Existing 0.2.0 deployments can upgrade in place. Back up MySQL before upgrading production deployments.
- This release adds Flyway migrations for MySQL-backed Pub upload sessions and the secure anonymous-access default for databases that have not completed initial administrator setup.
- Legacy Nexus UI compatibility routes now default to disabled. Deployments that still run compatibility tests or integrations against those legacy UI-only endpoints must explicitly set `KKREPO_NEXUS_LEGACY_UI_ENABLED=true`; normal repository clients and supported REST APIs do not require it.
- Validate Dart / Pub repository configuration, PubToken handling, proxy/group behavior, and archive migration in staging before opening the new format to production clients.

## 0.2.0 - 2026-07-01

### Added

- Docker / OCI repository support for hosted, proxy, and group repositories, including Registry HTTP API V2 login, push/pull, tag and manifest handling, blob upload sessions, cross-repository blob mounts, proxy cache, group resolution, connector-port access, OCI referrers, Docker browse metadata, cleanup workers, and Docker-specific metrics. Docker V1 API and `docker search` remain non-goals unless a future migration case requires a search-only shim. (#39)
- Cargo / Rust repository support for hosted, proxy, and group repositories using sparse registries, including `cargo publish`, fetch/download, yank/unyank, Cargo search, `CargoToken` authentication, UI/API `.crate` upload, and Cargo metrics. (#49)
- Cargo repository migration support for datastore-era Nexus Repository sources, plus generated `config.json` visibility in browse and repository flows. (#62)
- Multi-version Nexus migration support with source profiles, adapter-specific migration planning, source/plan hashes, and expanded migration preflight details in the admin UI. The automated migration E2E matrix now covers Nexus 3.29.2, Nexus 3.77.2 with H2 datastore, and Nexus 3.77.2 with PostgreSQL datastore. (#51, #62)
- Real client E2E compatibility suite for Maven, npm, PyPI, Go, Helm, Cargo/Rust, NuGet, RubyGems, Yum, and Docker/OCI clients against a disposable kkRepo candidate. The suite can be triggered through the `client-e2e` live compatibility path or the `run-client-e2e` PR label. (#57)
- OCI Distribution conformance workflow for Docker/OCI repository behavior. (#39)
- `RubyGemsApiKey` and `GenericToken` are now exposed in user and admin token dropdowns. `GenericToken` supports domain-prefixed bearer authentication and custom HTTP clients that send the configured API-key header or bearer token. (#60)
- UI language settings backed by MySQL, with browser-following, English, and Chinese options shared across replicas. (#43)
- Maven and PyPI private repository blog/tutorial content, plus expanded Cargo, Docker/OCI, migration, compatibility, troubleshooting, monitoring, and security documentation in English and Chinese. (#46, #52, #57, #60, #62)

### Changed

- README, compatibility matrix, client recipes, operations docs, roadmap, and migration docs now list Docker/OCI and Cargo/Rust as implemented repository capabilities.
- Quickstart defaults now use `ghcr.io/klboke/kkrepo:0.2.0`.
- Admin navigation groups are collapsible, remember their state in `localStorage`, keep the active route identifiable, and scroll independently on dense screens. (#53)
- Admin forms now show required markers and perform submit-time validation consistently across security, blob store, and migration settings. Migration forms require the source password and no longer ask users to provide a source version manually. (#42, #44)
- Anonymous access and realm settings now keep the `Local` realm/source fixed for anonymous behavior, including backend validation when API callers submit another source. (#45)
- Packaged async request timeout is now 10 minutes in the runtime defaults and archive distribution config. (#37)
- Aliyun OSS client creation now honors configured connection pool limits and connection acquisition timeout on the Apache5 transport. (#32)
- Project and contributor automation docs were refreshed for agent-friendly issue templates, repository instructions, compatibility-risk prompts, CodeQL scanning, Dependabot, and current GitHub Actions versions. (#40)
- Core runtime, storage, and workflow dependencies were updated, including commons-lang3, RE2/J, AWS SDK, Aliyun OSS SDK, and GitHub Actions checkout. (#34, #35, #36, #54, #55, #56)

### Fixed

- Fixed CodeQL-reported security issues: component search tokenization no longer uses a vulnerable regex path, proxy remote URL construction cannot override the configured remote host, browse listings use framework HTML escaping with XSS regression coverage, and OIDC endpoints are validated against outbound policy and issuer/discovery host checks before redirect or token exchange. (#41)
- Fixed OIDC admin validation so incomplete OIDC settings are blocked before save instead of failing later during login. (#42)
- Fixed Docker/OCI edge cases around OCI referrer metadata, connector review issues, CodeQL findings, OCI conformance setup, group cache invalidation, remote client behavior, and Docker migration paths. (#39)
- Fixed Cargo index version alignment, upload/auth review feedback, robust missing-index handling with clean 404 behavior, and Cargo/RubyGems rebuild handling. (#49)
- Fixed NuGet client push endpoint variants and API-key handling in the real client E2E suite. (#57)
- Fixed RubyGems client E2E behavior for API-key push, build directories, install metadata, source ordering, and isolated GEM_HOME installs. (#57)
- Fixed Helm, npm, Cargo, and Docker/OCI client E2E setup issues, including Helm pull output directories, npm publish directories, Cargo project/credential setup, and relative ORAS artifact paths. (#57)
- Fixed migration E2E blob-storage race conditions discovered while expanding the Nexus version matrix. (#62)

### Compatibility And Validation

- Docker/OCI changes include server and protocol tests, Docker client compatibility scripts, migration scripts, and OCI Distribution conformance workflow coverage. (#39)
- Cargo/Rust changes include focused unit tests, Nexus 3.77.x+ live compatibility checks, hosted/proxy/group coverage, token/auth checks, conditional request behavior, and real client read/write flows. (#49)
- Migration changes include multi-version migration E2E coverage for OrientDB-era and datastore-era Nexus sources, with adapter expectations validated in CI. (#62)
- The new real client E2E suite validates package publish/download/resolve behavior through actual CLI clients instead of only protocol-level HTTP tests. (#57)

### Upgrade Notes

- Existing 0.1.0 deployments can upgrade in place. The release adds Flyway migrations for Docker registry metadata, Docker connector-port uniqueness, and shared UI settings.
- Run the normal database backup procedure before upgrading production deployments, then deploy the 0.2.0 image or archive package and allow Flyway to apply the new schema.
- Docker/OCI and Cargo/Rust are new public capabilities in this release. Validate repository configuration, anonymous access, token type, connector port, and proxy/group behavior in a staging environment before opening them to production clients.

## 0.1.0 - 2026-06-15

### Added

- First public release of kkrepo.
- Public Docker image on GitHub Container Registry.
- Archive distributions as `.zip` and `.tar.gz` with SHA-256 checksums.
- Quickstart script for local trials with Docker Compose and MySQL.
- Nexus-compatible repository entrypoint under `/repository/<repo>/...`.
- Initial support for Maven, npm, PyPI, Go, Helm, NuGet, RubyGems, Yum, and Raw repositories.
- Admin console under `/admin/` and user repository browser under `/browse/`.
- MySQL-backed metadata, identity, permissions, token, audit, migration, and coordination state.
- OSS/S3/File blob storage support.
- Nexus migration tooling for metadata and repository data migration.
- Compatibility test module for Nexus reference behavior checks.

### Notes

- Production deployments should use external MySQL and OSS/S3-compatible blob storage.
- File blob storage is intended for local trials, development, and specific deployments with carefully managed shared storage.
- Security fixes currently target the latest `main` branch unless a release branch is explicitly announced.
