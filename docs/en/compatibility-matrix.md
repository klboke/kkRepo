# Compatibility Matrix

This matrix summarizes the public compatibility surface of kkrepo. It is intentionally user-visible: client commands, HTTP paths, repository recipes, migration support, and known limits. Internal Nexus implementation details are not compatibility targets unless they affect client behavior.

For deeper validation workflow details, see [Nexus Compatibility Testing](nexus-compatibility-testing.md).

The validation classes listed below are black-box protocol checks. The `client-e2e` suite adds real package-client coverage across Maven, npm, PyPI, Go resolve, Helm, Cargo/Rust, Dart/Pub, Composer/PHP, Terraform 0.13/current, SwiftPM/Xcode, Ansible Galaxy 2.9/current, Conda, APT/Debian, Conan 2, Alpine/APK, R 4.5/4.6, NuGet, RubyGems, Yum, and Docker/OCI. Hugging Face uses its opt-in Nexus matrix plus the recorded Hub/Transformers/Diffusers client run. See [compat-test README](../../compat-test/README.md) for runner requirements and `artifacts/client-e2e/` diagnostics.

## Compatibility Principles

- Keep the Nexus `/repository/<repo>/...` URL layout for existing client configuration.
- Match official protocol behavior and Nexus client-visible behavior before adding project-specific behavior.
- Prefer compatibility tests against a real Nexus reference instance for externally visible behavior.
- Keep stateful behavior multi-replica safe: the selected MySQL/PostgreSQL database is the source of truth for metadata and coordination; blob content lives in OSS/S3/File storage; in-process caches must be rebuildable.

## Database Backend Matrix

| Backend | Runtime | Flyway | Shared persistence contracts | Two-instance server smoke |
| --- | --- | --- | --- | --- |
| MySQL 8 | Supported; default | Immutable V1-V29 history, paired migrations from V30 | Real MySQL container | Fresh/repeat startup and cross-node session |
| PostgreSQL 12+ | Supported; use a maintained release in production | Equivalent V29 baseline, paired migrations from V30 | PostgreSQL 12 minimum-version contract plus PostgreSQL 16 E2E | Fresh/repeat startup and cross-node session on PostgreSQL 12 |

Database choice does not change repository protocol behavior. CI runs the same JDBC API contract against both engines; see [Database Backends](database-backends.md).

## Repository Format Matrix

| Format | Repository types | Main client operations | Browse/search | Migration support | Compatibility validation |
| --- | --- | --- | --- | --- | --- |
| Maven | hosted / proxy / group | Maven deploy, PUT upload, GET/HEAD/checksum reads, snapshot and release metadata behavior, admin UI component upload | Supported | Hosted by default; proxy optional | `MavenRepositoryBlackBoxCompatibilityTest`, `MavenMetadataMergeCompatibilityTest`, `MavenWritePolicyCompatibilityTest`, `ComponentUploadBlackBoxCompatibilityTest` |
| npm | hosted / proxy / group | `npm publish`, tarball download, package metadata, dist-tags, admin UI upload; audit requests fail with 400 because no advisory source is connected | Supported | Hosted by default; proxy optional | `NpmProtocolCompatibilityTest`, `NpmRepositoryBlackBoxCompatibilityTest`, `ComponentUploadBlackBoxCompatibilityTest` |
| OHPM / HarmonyOS | hosted / proxy / group | Normal/streaming HAR/HSP publish, install, tags, unpublish, verified proxy caching, ordered groups and UI/API upload; GenericToken and optional signed login ([guide](repository-guides/ohpm.md)) | Stored content, checksums, tags, source and version links; [management guide](dev/ohpm-management.md) | [Independent directory/registry import](dev/ohpm-import.md) with dry-run, checksum validation, durable resume and MANUAL reports; not a Nexus migration format | `OhpmClientContractTest` (6.0.1); dual-instance MySQL/PostgreSQL runtime tests; `OhpmRepositoryBlackBoxCompatibilityTest`; Full E2E core shard on JVM/Native × MySQL/PostgreSQL with OHPM 5.0.2 and Login disabled/enabled; [coverage and limits](dev/ohpm-acceptance.md) |
| PyPI | hosted / proxy / group | `twine upload`, package download, simple index reads, admin UI upload | Simple index supported | Hosted by default; proxy optional | `PypiRepositoryBlackBoxCompatibilityTest`, `ComponentUploadBlackBoxCompatibilityTest` |
| Go | hosted / proxy / group | Nexus-compatible module ZIP PUT and UI/API upload; list, info, mod, zip, latest; semantic group merge and ordered fallback; Cleanup and ZIP scanning | Supported | Hosted by default; proxy optional | `GoProxyBlackBoxCompatibilityTest`, Go protocol/server tests, real Go client E2E, Cleanup/scanning contracts, and Nexus performance baseline |
| Helm | hosted / proxy / group | Chart push, PUT upload, chart/provenance download, proxy URL rewrite, ordered and nested group index aggregation, first-member asset fallback, admin UI upload | `index.yaml` aggregation supported | Hosted by default; proxy optional; group definitions supported | `HelmRepositoryBlackBoxCompatibilityTest`, Helm protocol/server tests, real Helm client E2E, `ComponentUploadBlackBoxCompatibilityTest` |
| Cargo / Rust | hosted / proxy / group | Sparse registry reads, `cargo publish`, `.crate` download, yank/unyank, Cargo search, CargoToken auth, UI/API `.crate` upload | Sparse index and Cargo search supported | Hosted on datastore H2/PostgreSQL when the source profile proves Cargo content; proxy optional only when explicitly selected and planned `FULL` | `CargoRepositoryBlackBoxCompatibilityTest`, `ComponentUploadBlackBoxCompatibilityTest` |
| Dart / Pub | hosted / proxy / group | `dart pub publish`, `dart pub get`, `flutter pub get`, package metadata, archive download, Nexus `api/archives` download alias, `archive_sha256`, PubToken auth, UI/API `.tar.gz` upload | Package/version metadata and archive attributes supported | Hosted full migration when the Nexus 3.92.0 datastore source profile proves Pub content; proxy cache migration only when explicitly selected for backup and planned `FULL` | `PubRepositoryBlackBoxCompatibilityTest`, `ComponentUploadBlackBoxCompatibilityTest` |
| Composer / PHP | hosted / proxy / group | Composer 2 `install/show`, `packages.json`, stable/dev p2 metadata, Nexus-style dist paths, Basic auth, Components API/UI archive upload, and group canonical first-match behavior | Package/version metadata, dist, HTML View, Browse/Search, and Usage supported | Nexus-native Composer is proxy-only; after configuration migration, cache content is migrated only when explicitly selected through `backupProxyRepositories` and the source profile proves the content model | `ComposerRepositoryBlackBoxCompatibilityTest`, Composer server/protocol tests, real Composer client E2E, migration E2E |
| Terraform Provider / Module Registry | hosted / proxy / group | Module/provider versions and downloads, Nexus-compatible PUT/UI/API upload, provider platforms, SHA256SUMS, detached GPG signatures, URL-token auth, registry.terraform.io proxying, and group source binding | Module/provider coordinates, versions, platforms, HTML View, Browse/Search, and Usage supported; internal route/cache assets are hidden | Nexus Terraform hosted full migration, explicitly selected proxy archive-cache migration, and proxy/group configuration migration | `TerraformRepositoryBlackBoxCompatibilityTest`, Terraform server/protocol tests, Terraform 0.13/current client E2E, real Nexus proxy migration E2E |
| Swift Package Registry | hosted / proxy / group | Registry v1 release list/metadata/manifest/archive/identifiers, `swift package-registry login/publish`, GitHub-backed proxy, SCM replacement, CMS signatures, immutable publication, Range/cache validators, and group source binding | Scope/package/version, checksum, signature, tools version, source member, Browse/Search, and Usage supported | Hosted data is `FULL` only for Nexus 3.92.x-3.94.x with a verified Swift datastore shape; out-of-range/drifted profiles and unavailable proxy secrets require manual action | `SwiftRepositoryBlackBoxCompatibilityTest`, Swift protocol/server contracts, SwiftPM 5.7/5.10/6.x, macOS Xcode, Windows proxy, S3-compatible dual-replica resilience, and migration E2E |
| Ansible Galaxy | hosted / proxy / group | Galaxy v3 discovery, collection/version metadata, `ansible-galaxy collection publish/install/download`, multipart task polling, Nexus raw PUT, dependency resolution, artifact checksum pinning, Bearer/Token/Basic auth, and group source binding | Namespace/name/version, dependency, SHA-256, signature status, source member, Browse/Search, and Usage supported | Repository definitions and hosted/proxy collection data are shape-gated to native Nexus 3.93.x-3.94.x; proxy cache requires explicit selection and a `FULL` plan | `AnsibleGalaxyRepositoryBlackBoxCompatibilityTest`, Ansible protocol/server contracts, Ansible 2.9/current client E2E, dual-replica lifecycle tests, and migration contracts |
| Conda | hosted / proxy / group | Root/nested channels, `.tar.bz2`/`.conda` package reads, Nexus raw PUT and UI/API upload, JSON/BZ2/ZSTD repodata, current repodata, channeldata, conditional reads, upstream proxying, and ordered group resolution | Channel/subdir/name/version/package hierarchy, package metadata, Browse/Search, and Usage supported | Repository definitions and hosted packages are `FULL` only for verified Nexus 3.92.x-3.94.x datastore shapes; generated metadata is rebuilt at the target | `CondaRepositoryBlackBoxCompatibilityTest`, Conda protocol/server/persistence contracts, real Conda client E2E, dual-replica checks, cleanup/scanning tests, and migration E2E |
| APT / Debian | hosted / proxy | Repository-root POST and Components API/UI `.deb` upload, signed Packages/Release/InRelease, by-hash, GET/HEAD/Range/validators, passthrough and re-sign proxy modes, `apt update/download/install/upgrade` | Distribution/component/package/version/architecture hierarchy, package metadata, Browse/Search, and Usage supported | Definitions and hosted `.deb` data are enabled only for verified Nexus 3.92.x-3.94.x datastore shapes; generated metadata is rebuilt, and private signing keys require explicit target-side import | `AptRepositoryBlackBoxCompatibilityTest`, APT protocol/server/persistence contracts, Debian/Ubuntu/current real-client E2E, dual-replica checks, cleanup/scanning tests, and migration E2E |
| Conan 2 | hosted / proxy / group | Bearer login, `conan upload/list/download/install/remove`, manifest-gated RREV/PREV publication, file GET/Range, Nexus-compatible HEAD 404 behavior, upstream proxying, and ordered group source binding | Recipe version/RREV/package ID/PREV metadata, Nexus-aligned write-time Browse projection, Search, and Usage supported | Nexus 3.94 definitions and hosted revisions are shape-gated; proxy cache requires explicit selection; Conan 1, mixed/unknown shapes, and incomplete revisions fail closed | `ConanRepositoryBlackBoxCompatibilityTest`, Conan protocol/server/dual-database contracts, real Conan 2.31.2 E2E, cleanup/scanning tests, migration contracts, and Nexus performance gates |
| Alpine / APK | hosted / proxy / group | Canonical APK v2 PUT and UI/Components API upload, signed `APKINDEX.tar.gz`, GET/HEAD/Range/validators, passthrough or verified re-sign proxy, ordered group source binding, and `apk update/search/policy/fetch/add/upgrade` | Distribution/channel/repository-architecture/package/version hierarchy, checksum/signature/source metadata, Browse/Search, and Usage supported | Nexus 3.94 definitions and shape-proven hosted `.apk` packages are supported; generated indexes are rebuilt, while unavailable signing keys or proxy secrets fail closed with a manual action | `AlpineRepositoryBlackBoxCompatibilityTest`, Alpine protocol/server/dual-database contracts, apk-tools 2.14/3.0 real-client E2E and version differential, cleanup/scanning tests, migration contracts, and Nexus performance gates |
| R / CRAN | hosted / proxy / group | Source and Windows/macOS/Linux binary PUT and UI/Components API upload, per-namespace `PACKAGES.gz`, GET/HEAD/Range/validators, arbitrary-path proxy cache, snapshot-bound group resolution, and `available.packages/install.packages/update.packages` | Package/version/dependency/license/checksum/source-member metadata, Browse/Search, Cleanup, scanning, and Usage supported | Nexus 3.94 definitions and shape-proven hosted source packages are supported; generated indexes, proxy projections, group bindings, and leases are rebuilt | `RRepositoryBlackBoxCompatibilityTest`, R protocol/server/dual-database contracts, R 4.5.3/4.6.1 real-client E2E and version differential, cleanup/scanning tests, migration contracts, and Nexus performance gates |
| Hugging Face Models | proxy | `hf download`, `hf_hub_download`, `snapshot_download`, Transformers/Diffusers model loading, model/revision/tree/paths-info/refs APIs, commit-pinned GET/HEAD/Range/validators, and server-side Git LFS/Xet bridging | Namespace/model/commit/file hierarchy, requested ref, Git/LFS/internal checksums, model metadata, Browse/Search, Cleanup, scanning, and Usage supported; internal API cache/lease assets are hidden | Nexus 3.77+ definitions are recognized; explicitly selected Nexus 3.94 proxy content is `FULL` only when the source shape proves repo/commit/path and checksum identity; masked secrets and unknown shapes fail closed | `HuggingFaceRepositoryBlackBoxCompatibilityTest`, protocol/server/dual-database contracts, `huggingface_hub` 0.34.6/1.27.0, `hf` CLI, Transformers/Diffusers, S3-compatible dual-replica checks, migration contracts, and Nexus performance gates |
| Pacman / Arch Linux | hosted / proxy / group | Pacman package PUT/UI upload, generated `<repo>.db`/`.files`, proxy pass-through, ordered group database merge, `pacman -Sy`/`-S` compatible paths | Package metadata, generated database, Browse/Search, and Usage supported | Nexus has no native Arch format; content migration is disabled until a protocol-aware writer exists | Protocol parser/inspector/database tests and handler contracts; real `pacman` E2E is the next gate |
| NuGet | hosted / proxy / group | Package push, package download, v3 service index, registration, flat container, search/autocomplete, admin UI upload | v3 service index/search supported | Hosted by default; proxy optional | `NugetRubygemsYumRepositoryBlackBoxCompatibilityTest` |
| RubyGems | hosted / proxy / group | Gem push/yank, gem download, compact and legacy index assets, admin UI upload | Supported | Hosted by default; proxy optional | `NugetRubygemsYumRepositoryBlackBoxCompatibilityTest` |
| Yum | hosted / proxy / group | RPM PUT/upload, package download, `repodata` metadata | Supports `repodata`. Like Nexus 3.70.1, hosted RPMs with the same name and version-release share one component (`group=null`) across architectures, with separate download paths. Nexus 3.94 uses the architecture as `group`. | Hosted by default; proxy optional | `NugetRubygemsYumRepositoryBlackBoxCompatibilityTest` |
| Git LFS | hosted | Batch upload/download, basic PUT/GET, verify, HEAD/Range/validators; Basic and GenericToken | OID/size/checksums, Admin/Browse/Search; component upload and automatic Cleanup disabled; opaque binaries are NOT_APPLICABLE for scanning | Nexus 3.94.x datastore hosted content only after OID/size/checksum shape probe; verified per-object import and resume | `GitLfsRepositoryBlackBoxCompatibilityTest`, Git LFS 3.8.0 client E2E, dual-database lease/deletion contracts, cross-replica checks; [scope and differences](../zh/dev/git-lfs-repository-design.md) |
| Raw | hosted / proxy / group | PUT upload, GET/HEAD reads, group/proxy fallback, admin UI upload | Supported | Hosted by default; proxy optional | `RawRepositoryBlackBoxCompatibilityTest`, `ComponentUploadBlackBoxCompatibilityTest` |
| Docker / OCI | hosted / proxy / group | Registry V2 login, hosted push/pull, proxy pull, group pull and opt-in push, manifests, blobs, tags, upload sessions, cross-repo mount, referrers, content cleanup, Docker Hub `library` namespace compensation | Manifest/tag/blob metadata supported | Hosted Docker repository data migration supported through Nexus Repository Data | `DockerRegistryBlackBoxCompatibilityTest`, Docker server/protocol tests, OCI conformance workflow, [Docker / OCI implementation notes](dev/docker-repository-implementation-plan.md) |

Swift evidence is intentionally separated by level. Nexus 3.94.x comparison covers canonical JSON/`Link` behavior, `v`/`V` tags, a renamed GitHub repository, immutable publication, group reorder/nesting, and concurrent cross-replica reads; candidate black-box checks cover active/revoked/expired `GenericToken` behavior and real 5 MiB rejection. Server and persistence contracts cover moving-tag immutability, 1,200-tag pagination bounds, cleanup, and failure propagation. Real-client/storage lanes cover SwiftPM 5.7/5.10/6.x, macOS Xcode, Windows proxy resolution, a multi-megabyte package, shared 429/5xx waterlines with stale fallback, RustFS through the AWS S3-compatible adapter, and destructive database/object backup-restore across two replicas. Alibaba OSS Native is validated by adapter contracts; this matrix does not claim a live OSS Native endpoint run.

## Admin And Security Compatibility

| Area | Current compatibility target | Validation |
| --- | --- | --- |
| Nexus repository settings | [Limited field compatibility](nexus-migration-guide.md#limits-of-nexus-repository-settings). Hosted proprietary flags are metadata only. Sonatype Firewall and preemptive replication are unsupported. | `NexusManagementBlackBoxCompatibilityTest` and Terraform |
| Security admin APIs | Nexus-like users, roles, privileges, repository references, realm type names, and selected ExtDirect/UI contracts | `SecurityAdminBlackBoxCompatibilityTest` |
| Repository permission model | Nexus-style repository view, browse, read, edit, add, delete, and component-create semantics | Server security tests and live compatibility tests |
| Component upload API | Nexus-style `/service/rest/v1/components` upload specifications and selected format uploads | `ComponentUploadBlackBoxCompatibilityTest` |
| Browse API | Repository browse shape and permission filtering | `SecurityAdminBlackBoxCompatibilityTest` and server browse tests |
| Authentication realms | Local users, LDAP, OIDC bearer/auth-code flows, API keys, session subjects | Server security tests |

## URL Compatibility

The primary client entrypoint is:

```text
/repository/<repo>/<artifact-path>
```

Examples:

```text
/repository/maven-public/org/example/app/1.0.0/app-1.0.0.pom
/repository/npm-hosted/@scope/package
/repository/pypi-proxy/simple/demo/
/repository/helm-group/index.yaml
/repository/cargo-group/config.json
/repository/cargo-hosted/crates/demo/1.0.0/download
/repository/pub-group/api/packages/path
/repository/pub-hosted/api/archives/demo_package-1.0.0.tar.gz
/repository/composer-group/packages.json
/repository/composer-group/p2/vendor/package.json
/repository/terraform-group/v1/modules/acme/network/aws/versions
/repository/terraform-group/v1/providers/hashicorp/null/versions
/repository/ansible-group/api/v3/collections/acme/tools/versions/1.0.0/
/repository/ansible-hosted/api/v3/plugin/ansible/content/published/collections/artifacts/acme-tools-1.0.0.tar.gz
/repository/conda-group/noarch/repodata.json.zst
/repository/conda-hosted/team/release/linux-64/demo-1.0.0-py_0.conda
/repository/apt-hosted/dists/stable/InRelease
/repository/apt-hosted/pool/d/demo/demo_1.0.0-1_amd64.deb
/repository/conan-group/v2/conans/search?q=demo%2F1.0.0%40team%2Fstable
/repository/conan-hosted/v2/conans/demo/1.0.0/team/stable/revisions/<rrev>/files/conanfile.py
/repository/alpine-group/v3.23/main/x86_64/APKINDEX.tar.gz
/repository/alpine-hosted/v3.23/main/x86_64/demo-1.0.0-r0.apk
/repository/huggingface-models/api/models/hf-internal-testing/tiny-random-bert/tree/main
/repository/huggingface-models/hf-internal-testing/tiny-random-bert/resolve/main/config.json
/repository/nuget-group/v3/index.json
```

Docker / OCI is different because Docker clients use registry `/v2/...` routes. Shared-entrypoint deployments use the first image path segment as the kkrepo repository name:

```text
<host>:<shared-port>/<repo>/<image>:<tag>
```

Repository-level Docker connector ports can expose the standard image shape when configured:

```text
<host>:<repo-port>/<image>:<tag>
```

## Migration Compatibility

kkrepo migration is treated as a product feature rather than a one-off script:

- Metadata migration covers users, roles, privileges, blob stores, repository definitions, and related compatibility data.
- Repository data migration scans hosted repositories by default.
- Proxy repositories can be migrated explicitly as historical backup data or upstream cache data.
- Go hosted definitions and module assets use the normal preflight, resumable blob/checksum, and report flow when the source content model is proven. Legacy `package` component kinds and native `go-module` rows remain one Cleanup family; Go proxy cache migration is explicit opt-in.
- Cargo / Rust hosted repository data migration is supported for datastore H2/PostgreSQL sources when preflight proves the Cargo content model; unknown schemas fail closed.
- Dart / Pub hosted repository data migration is supported for Nexus 3.92.0+ datastore sources when preflight proves the Pub content model; Pub proxy cache migration requires explicit selection and a `FULL` plan.
- Composer migration accepts only Nexus-native proxy repositories. Configuration is migrated without cache content by default; cache migration requires explicit selection and a source profile that proves the Composer datastore content model. Unknown or non-native Composer sources fail closed.
- Terraform hosted module/provider data is rebuilt through protocol-aware migration, including provider platform, checksum, and signing metadata. An explicitly selected native Nexus Terraform proxy uses a separate cache-restore path: module/provider archives retain their Nexus public paths. Module download discovery can select restored local archives directly; provider remote routes, validators, checksum manifests, and signature snapshots are reconstructed from the configured upstream and pin cached blobs for the metadata lifetime.
- Swift repository definitions preserve hosted/proxy/group configuration, TTLs, and ordered members. Recoverable proxy credentials are encrypted; a masked or missing source secret yields `NEEDS_MANUAL_ACTION`, leaves the target proxy offline, and never installs a placeholder credential. Hosted archives, checksums, and manifests are `FULL` only for verified Nexus 3.92.x-3.94.x datastore shapes; signatures, original metadata, and repository URL mappings are conditional on those fields being present in the source export and are never fabricated. Native Nexus 3.94 does not persist the optional fields after accepting them. Out-of-range versions, unknown profiles, and shape drift fail closed. Migration E2E covers Nexus 3.94 H2 to MySQL and PostgreSQL-source to both MySQL and PostgreSQL targets, including restart/resume and exact-row-count idempotency.
- Ansible Galaxy repository definitions preserve hosted/proxy/group configuration, TTLs, and ordered members. Hosted collection imports and explicitly selected proxy-cache imports are `FULL` only for a verified native Nexus 3.93.x-3.94.x datastore shape. Missing integrity fields, unknown profiles, shape drift, and masked/missing proxy credentials fail closed with manual action. Collection tarballs and complete `MANIFEST.json`/`FILES.json` stay in blob storage; relational tables keep bounded metadata projections, hashes, references, tasks, leases, and source bindings.
- Conda repository definitions preserve hosted/proxy/group configuration, TTLs, and ordered members. Hosted `.tar.bz2`/`.conda` packages are `FULL` only for verified Nexus 3.92.x-3.94.x datastore shapes. Package identity, size, and checksums are validated while generated repodata/channeldata is excluded from source assets and rebuilt from the target relational projection. Unknown profiles, shape drift, and unprovable package identity fail closed. Migration E2E covers Nexus H2/PostgreSQL sources, both target databases, real Conda install, cross-replica reads, checksums, restart/resume, and exact-row-count idempotency.
- APT repository definitions preserve hosted/proxy configuration, TTLs, distribution policy, and passthrough/re-sign mode. Hosted `.deb` content is restored only when the Nexus 3.92.x-3.94.x datastore shape proves canonical package paths, APT attributes, and SHA-256 checksums. Source-generated `dists/` metadata is excluded and rebuilt from the target projection. Private signing keys are never copied implicitly: the target remains offline until an administrator explicitly imports a key. Migration E2E covers H2/PostgreSQL sources, MySQL/PostgreSQL targets, real `apt` install, checksum/row-count checks, fail-closed key handling, and cross-replica reads.
- Conan repository definitions preserve hosted/proxy/group configuration, TTLs, and ordered members. Hosted Conan 2 recipe/package revisions are restored only when the Nexus 3.94 datastore shape proves canonical coordinates, complete manifests, and checksums; incomplete revisions, Conan 1 layouts, mixed shapes, and unknown profiles fail closed. Proxy cache migration is opt-in. Protocol-aware writes rebuild the relational projection and persist the Nexus-aligned Browse display path at commit time, so no post-import mapping pass is required.
- Alpine repository definitions preserve hosted/proxy/group configuration, TTLs, namespace allowlists, metadata mode, stale policy, and member order. Hosted `.apk` content is restored only for the exact verified Nexus 3.94 datastore shape with canonical paths, typed attributes, size, identity, and SHA-256. Generated indexes are filtered and rebuilt. Private signing keys and masked proxy secrets are never fabricated; affected targets remain offline with `NEEDS_MANUAL_ACTION` until explicitly repaired.
- R repository definitions preserve hosted/proxy/group configuration, TTLs, remote settings, and member order. Hosted source packages are restored only for the exact verified Nexus 3.94 datastore shape with canonical `src/contrib` paths, typed package/version identity, size, and checksum. Source-generated `PACKAGES.gz`, proxy projections, group bindings, and leases are filtered and rebuilt. Unknown versions, shapes, or unverifiable content fail closed with `NEEDS_MANUAL_ACTION`.
- Hugging Face repository definitions preserve proxy remote/TTL/outbound settings and recoverable bearer credentials. Explicitly selected proxy content is restored only for the exact verified Nexus 3.94 datastore shape and a provable model repo/commit/path/checksum identity; generated API metadata, route projections, and leases are rebuilt. Masked credentials, mutable aliases without a commit, corrupt blobs, and unknown shapes fail closed.
- Migration steps are designed for dry-run/preflight, resume, checksum validation, and reporting.
- Unsupported or blocked items should be reported rather than silently skipped.

See [Nexus Migration Guide](nexus-migration-guide.md).

## Known Limits

- kkrepo is not a full reimplementation of Nexus internals. Karaf, OSGi, OrientDB, embedded Elasticsearch, and the Nexus task subsystem are not compatibility goals.
- Docker / OCI uses Registry HTTP API V2 and OCI Distribution; Docker Registry V1 API and `docker search` are intentionally not part of the supported surface unless a future compatibility need requires a search-only shim.
- Docker supports independent HTTP/HTTPS connector ports with deployment-managed named TLS bundles. Each replica reconciles configuration automatically; runtime status is node-local. Certificate rotation requires rolling restart; per-host SNI selection and certificate upload are not supported.
- Cargo / Rust supports Cargo sparse registries. Cargo git index protocol, crates.io-style GitHub owner invitations, and deleting published crate versions are not currently supported. Cargo migration requires datastore H2/PostgreSQL schema fingerprints; OrientDB Cargo content export is not enabled.
- Dart / Pub supports Hosted Pub Repository V2 hosted/proxy/group workflows. Pub.dev social, publisher, score, download-count, and advisory APIs are not treated as protocol correctness dependencies.
- Composer support targets Composer 2 metadata. Composer 1 `provider-includes`, Packagist security-advisories/metadata-changes, VCS source checkout, and a standard publish command are outside the current surface; hosted publication uses the Components API or UI archive upload.
- Terraform support targets the Module Registry Protocol and Provider Registry Protocol through explicit CLI `host.services` configuration. Root-domain discovery/virtual-host binding and the Provider Network Mirror Protocol are not currently exposed; proxy signing keys are preserved and verified rather than replaced with a kkrepo signature.
- Terraform proxy migration restores only protocol-recognized module/provider archive caches and never treats them as hosted publications. Module download metadata can resolve a restored local path without upstream access; provider metadata rebuilds and verifies the upstream route/checksum/signature snapshot. Unknown source schemas, community plugins, and plans below `FULL` still fail closed.
- Swift proxy mode intentionally targets GitHub source-to-registry behavior compatible with Nexus 3.94.x; generic registry chaining and an `/availability` endpoint are not exposed. `POST /login` is optional in the Swift specification (a server without it may return `501`), but kkrepo implements `200`/`401`; `501` is not an expected kkrepo response. Windows E2E covers proxy resolve/build rather than hosted publication.
- Ansible support targets Galaxy v3 collections. Galaxy v1 roles, GitHub role import, notification secrets, and `ansible-galaxy role install` are not supported. Collection versions are immutable; large upstream JSON and complete manifest/files documents are blob content, not unbounded database JSON.
- Conda supports classic repodata plus BZ2/ZSTD and current-repodata aliases. `current_repodata.json*` currently returns the complete compatible snapshot instead of a conda-index-pruned subset; CEP 16 sharded repodata and JLAP are not exposed. Conda has no native publish command, so hosted publication uses Nexus-compatible PUT or UI/API upload.
- APT supports binary `.deb` repositories through hosted and proxy recipes; Nexus-compatible APT group is intentionally not exposed. Hosted source packages, flat hosted repositories, PDiff, generated Contents/Translation indexes, and `.udeb` indexes are outside the current support boundary. Proxy passthrough can serve those upstream paths unchanged, while local re-sign metadata only represents checksum-verified cached binary packages. Configuration and operational semantics are documented in the [APT / Debian Repository Guide](repository-guides/apt-debian.md).
- Conan support targets Conan 2 hosted/proxy/group workflows and the Nexus-visible v2 API. Conan 1 endpoints and revisions, recipe export sources beyond the published archive, arbitrary remote federation, and partial revision publication are outside the supported surface. A valid manifest is the commit boundary; cleanup removes whole recipe/package revisions, and scanning catalogs package archives together with their exact `conaninfo.txt`. See the [Conan Repository Guide](repository-guides/conan-2.md).
- Alpine support targets APK v2 hosted/proxy/group workflows. `Packages.adb`, APK v3 package containers, DSA signing keys, unsigned hosted/group indexes, and private-key download are outside the supported surface. Nexus 3.94's unsigned-upload Q1/architecture projection differences are not copied when they conflict with apk-tools package-integrity checks. See the [Alpine / APK Repository Guide](repository-guides/alpine-apk.md).
- R hosted/proxy/group support source `.tar.gz`, Windows `.zip`, macOS `.tgz`, and R-universe Linux `.tar.gz` packages with per-platform/R-version `PACKAGES.gz` indexes. `PACKAGES.rds`, automatic Archive aliases, package builds/checks, and CRAN submission workflows remain outside hosted/group support. Nexus datastore migration remains source-only. See the [R / CRAN Repository Guide](repository-guides/r-cran.md).
- Hugging Face support is Models proxy only. Hosted/group repositories, Datasets, Spaces, Kernels, Buckets, inference APIs, Git push, LFS/Xet upload, and Hub social/web APIs are outside the current scope. Clients never receive upstream CDN/signed/Xet routing. See the [Hugging Face Models Repository Guide](repository-guides/hugging-face-models.md).
- Go hosted publication uses the Nexus-compatible repository-root `<version>.zip` PUT or the UI/Components API. There is no separate Go client publish command; callers must build a canonical module ZIP whose root, module path, version, and `go.mod` agree.
- Arch Linux support covers hosted/proxy/group pacman repositories, OpenPGP database signing with
  encrypted key import/generation, `.db.sig`/`.files.sig`, and package `.sig` serving. Uploaded
  package signatures are not verified or embedded in `%PGPSIG%`, the `.files` database currently has
  an empty `%FILES%` list, and only zstd/xz/gzip/bzip2/uncompressed package uploads are inspected.
  Proxy repositories preserve upstream database and signature bytes without re-indexing cached
  packages into components.
- Full coverage of every Nexus UI endpoint is not guaranteed. Endpoints are added when they are needed for supported user workflows or migration compatibility.
- Exact ordering, timestamps, generated IDs, and hostnames may be normalized in tests when the protocol allows nondeterminism.
- File blob storage is available for local trials and development. Production deployments should prefer OSS/S3-compatible storage.

## How To Report A Compatibility Difference

Open a Nexus compatibility issue and include:

- Nexus version and kkrepo version or commit.
- Repository format and recipe.
- The exact client command or HTTP request.
- Nexus status, headers, and response body semantics.
- kkrepo status, headers, and response body semantics.
- Client-visible impact.

Use public issues for ordinary compatibility differences. Report exploitable security issues privately through [SECURITY.md](../../SECURITY.md).
