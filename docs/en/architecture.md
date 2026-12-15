# Architecture

kkrepo is a Nexus-compatible artifact repository built around a shared MySQL/PostgreSQL metadata model, OSS/S3-first blob storage, and multi-replica-safe runtime behavior.

The goal is not to copy Nexus internals. kkrepo keeps client-visible protocol behavior, permissions, and `/repository/<repo>/...` URLs compatible while avoiding OrientDB, embedded Elasticsearch, Karaf, OSGi, and local-only blob state as production requirements.

## High-Level Topology

```text
Artifact clients
  Maven / npm / PyPI / Go / Helm / Cargo/Rust / Dart/Pub / Composer/PHP / Terraform / Swift / Ansible Galaxy / Conda / Docker/OCI / NuGet / RubyGems / Yum / Raw
        |
        v
Load balancer / reverse proxy
        |
        v
kkrepo replicas
  server
  protocol modules
  admin-ui / browse-ui static assets
        |
        | metadata, users, permissions, sessions, locks, migration state
        v
 MySQL 8 / PostgreSQL 12+
        |
        | blob references, checksums, object keys
        v
  OSS / S3 / File blob storage
```

Every replica can serve repository traffic. Correctness must not depend on one JVM owning unique in-memory state.

## Request Flow

Repository client requests use the Nexus-compatible path:

```text
/repository/<repo>/<artifact-path>
```

Docker / OCI clients use Registry HTTP API V2 routes instead:

```text
/v2/<repo>/<image>/...
/v2/<image>/...
```

The second shape is used on repository-level Docker connector ports, where the local listening port maps to one Docker repository.

The server flow is:

1. Security filters authenticate the subject, normalize the repository path, and check permissions.
2. `RepositoryProtocolController` forwards the authenticated request to the protocol dispatcher.
3. The dispatcher resolves `<repo>` from shared relational metadata and selects a
   `RepositoryProtocolHandler` route by format, type, HTTP method, and normalized path.
4. Hosted repositories read/write assets and metadata through relational transactions and blob storage.
5. Proxy repositories fetch upstream content, persist cacheable assets, and use negative cache where safe.
6. Group repositories resolve members in configured order and cache rebuildable member-hit decisions.
7. Responses are streamed from blob storage or generated metadata assets.

Admin UI and Browse UI are served by the Spring Boot service as static assets:

- Admin console: `/admin/`
- User browser: `/browse/`
- Health and metrics: management port, usually `8081`

## Module Boundaries

| Module | Responsibility |
| --- | --- |
| `core` | Repository, component, asset, blob, protocol abstractions, and shared auth contracts |
| `storage-s3` | OSS/S3-compatible blob storage implementation |
| `storage-file` | Local/test file blob storage implementation |
| `cache` | Rebuildable in-process TTL cache abstractions |
| `protocol-maven` | Maven parsing, metadata, layout, and policy helpers |
| `protocol-npm` | npm path and metadata helpers |
| `protocol-pypi` | PyPI name normalization, paths, simple index parsing/rendering, remote index path, request path decoding, and errors |
| `protocol-go` | Go module path/version validation plus hosted, proxy, and group protocol helpers |
| `protocol-helm` | Helm chart and index helpers |
| `protocol-cargo` | Cargo sparse registry path, index, publish body, checksum, and error helpers |
| `protocol-pub` | Dart Pub package name, hosted URL, path, archive, version metadata, and error helpers |
| `protocol-composer` | Composer 2 package name, metadata, dist path, URL rewrite, and error helpers |
| `protocol-terraform` | Terraform Module/Provider Registry paths, versions, platforms, metadata, checksum, and URL-token helpers |
| `protocol-swift` | Swift Package Registry v1 paths, media types, SemVer, identities, release models, links, and problem details |
| `protocol-ansible` | Ansible Galaxy v3 paths, collection coordinates, SemVer, pagination, metadata models, and errors |
| `protocol-conda` | Conda channel/subdir paths, package identity, VersionOrder, archive/repodata models, hashes, and media types |
| `protocol-docker` | Docker Registry V2 / OCI path, digest, manifest, media type, and error helpers |
| `protocol-nuget` | NuGet path helpers |
| `protocol-rubygems` | RubyGems Marshal specs/dependencies index codec and limits |
| `protocol-yum` | RPM header parsing, RPM metadata/coordinate models, and Yum repodata depth scoping |
| `persistence-jdbc` | Shared JDBC DAOs and database-dialect contracts |
| `persistence-mysql` | MySQL dialect, driver, migrations, and contract suite |
| `persistence-postgresql` | PostgreSQL dialect, driver, migrations, and contract suite |
| `migration-nexus` | Nexus metadata and security migration support |
| `repository-runtime` | Repository snapshots, storage lookup, shared HTTP, cache and transfer services, routing SPI |
| `protocol-raw-runtime` | Raw services and handler, including the asset read and write paths used by other formats |
| `protocol-nuget-runtime`, `protocol-rubygems-runtime`, `protocol-huggingface-runtime` | Format services and their HTTP handlers |
| `protocol-yum-runtime`, `protocol-ohpm-runtime` | Yum metadata and OHPM registry operations, including their HTTP handlers |
| `protocol-gitlfs-runtime` | Git LFS hosted service, access checks and handler |
| `protocol-helm-runtime` | Helm services, repository requests and exact chart upload route |
| `protocol-pypi-runtime` | PyPI services, simple index controller, package downloads and legacy uploads |
| `protocol-npm-runtime` | npm package, search and publishing services, HTTP handler and host login contract |
| `protocol-cargo-runtime` | Cargo index, search, crate downloads, publishing and yank operations |
| `protocol-pub-runtime` | Pub metadata, package downloads and upload sessions |
| `protocol-composer-runtime` | Composer metadata, filters and distribution archives |
| `protocol-go-runtime` | Go module reads, hosted publication and repository routes |
| `protocol-terraform-runtime` | Terraform module and provider services, signing and repository routes |
| `protocol-swift-runtime` | Swift package services, GitHub proxy, upload workers and repository routes |
| `protocol-conda-runtime` | Channel metadata, package transfers, inventory refresh, migration writer and repository routes |
| `protocol-ansible-runtime` | Galaxy collections, multipart publication, import workers, migration writer and repository routes |
| `protocol-apt-runtime` | Debian packages, repository signing, metadata publication, migration and APT upload routes |
| `protocol-alpine-runtime` | APK packages, signed indexes, publication, migration and Alpine upload routes |
| `protocol-r-runtime` | R package archives, indexes, group bindings, publication, migration and repository routes |
| `protocol-conan-runtime` | Conan 2 services, scoped bearer handling, manifests, migration and repository routes |
| `protocol-maven-runtime` | Maven hosted, proxy and group services, snapshot and metadata workers and repository routes |
| `protocol-docker-runtime` | Registry API, tokens, manifests, blobs, connectors, transfers and Docker operations |
| `repository-catalog` | Repository views, settings, read queries, catalog cache, asset visibility and storage usage snapshots |
| `security-runtime` | Authentication, authorization, request filters, directory integration and security administration |
| `repository-management-runtime` | Repository management, routing rules and index rebuild workers |
| `migration-runtime` | Nexus migration endpoints, repository data workers and asset writes |
| `browse-runtime` | Repository listings, component search, asset APIs and deletion previews |
| `cleanup-runtime` | Retention policies, usage tracking, scanning, deletion and Quartz scheduling |
| `security-scan` | Scan domain model, policies and scanner contracts |
| `scanner-adapter` | Separate service that runs scanner tools |
| `security-scan-runtime` | Scan administration, scheduling, scanner client and download policy integration |
| `component-upload-runtime` | Nexus component upload API, format dispatch and optional legacy UI upload endpoint |
| `storage-management-runtime` | Blob store administration, file cleanup, download offload, client disconnect handling and metrics |
| `application-management-runtime` | Console entry point, status endpoint, UI settings and release information |
| `server` | Spring Boot startup, configuration, runtime assembly and application-wide Native hints |
| `admin-ui` | Static admin console resources |
| `browse-ui` | Static repository browser resources |
| `compat-test` | Black-box and protocol compatibility tests |

Protocol services implement client behavior. Each format registers its own routes.
Exact and prefix routes take precedence over catch-all paths. Equal-priority conflicting
registrations fail closed. ArchUnit tests keep controllers on the routing SPI and prevent
protocol modules from referencing `server`.

### Repository runtime dependencies

The application assembles all 24 protocol runtimes and the shared `repository-runtime`.
NuGet, RubyGems, Hugging Face, Yum, OHPM, Composer, Terraform, Swift, Conda,
Ansible Galaxy, APT, Alpine, R and Conan reuse Raw asset services. No runtime module depends on the application.
`server` owns Spring Boot startup and assembly, database connections, outbound TLS,
Jackson and Tomcat configuration, and application-wide Native hints. Runtime modules
supply the business services. The host keeps integration tests that exercise the
assembled application, its databases and the UI resources.
The shared runtime registers JSON binding metadata through `RepositoryRuntimeHints`.

`repository-catalog` owns the repository read model and the asset visibility rules used
by browse and permission checks. The Nexus compatibility controllers use `RepositoryQueries`
to list and read repositories. The management service implements both queries. Each replica
can rebuild its catalog snapshot from the database. The JDBC broadcaster still signals
changes across replicas. Repository and blob store usage snapshots live in the same module.
Each replica can rebuild them from the database after the 30-second TTL. Callers supply
the visible IDs on each request. `RepositoryCatalogHints` registers views, commands, nested
settings and usage records.

`repository-management-runtime` implements `RepositoryQueries`, repository mutations
and routing policy. It calls the format services needed for administration, invalidation
and index rebuilding. The index worker claims work through the shared database queue.
Run `mvn -pl repository-management-runtime -am test` to test these services and their
prerequisites. The management controllers register their request and routing rule records
for Native binding. The Composer proxy owns the binding for its cached distribution routes.

`migration-runtime` coordinates Nexus preflight, dry runs, metadata discovery and
package transfers. It uses the existing `migration-nexus` adapters and calls the
format writers in the protocol runtimes. The database remains the source of job
progress, work claims and retries across replicas. The migration controller registers
the request and result records for Native binding. Run `mvn -pl migration-runtime -am test`
to test the workers and writers with their prerequisites.

`browse-runtime` serves directory listings, component search, asset details, deletion
previews and the Nexus asset API. Its controllers register the command and response
records for Native binding. Run `mvn -pl browse-runtime -am test` to verify these APIs,
including access filtering and the deletion contracts. The application tests the
welcome page against the format catalog with the UI resources on its classpath.

`cleanup-runtime` owns retention policies, protections, usage tracking, subject scans,
execution and run history. The worker still claims work in the shared database.
Quartz uses the existing clustered JDBC job store. The persisted job class keeps its
fully qualified name. The module provides Quartz reflection hints and registers the
management payloads on the controller. Run `mvn -pl cleanup-runtime -am test` for the
cleanup suite and its dependencies.

`security-scan-runtime` integrates the `security-scan` domain with the application.
It runs the management API, background work and download policy checks. It calls
`scanner-adapter` over HTTP. The adapter remains a separate deployment. The scanner
client owns its Native binding hints. The runtime switch still controls work after
startup so the same Native image can run with scanning enabled or disabled.
Run `mvn -pl security-scan-runtime -am test` to test this integration and its dependencies.

`component-upload-runtime` serves upload specifications, handles multipart requests
and delegates publication to format services. It retains the existing legacy UI switch
and registers upload specification records with the controller.

`storage-management-runtime` wires blob store administration to the S3, Azure and file
providers. It implements the shared download handoff and handles transfer metrics and
client disconnects. Storage registration stays in `repository-runtime`.

`application-management-runtime` serves the console entry point, internal status,
user interface settings and release information. The static resources still ship
in their UI modules. Run the three application service suites together with
`mvn -pl component-upload-runtime,storage-management-runtime,application-management-runtime -am test`.

Service entry points keep their public types and transaction boundaries. Swift publication
metadata and Galaxy document projection live with their protocols. Repository proxy settings,
realm settings and permission patterns have separate helpers in their owning modules.
Scan management delegates waiver operations, repository visibility and pagination to
package-private collaborators. `ServerAssemblyArchitectureTest` checks the application
output separately from the runtime JARs. It limits top-level classes to startup, Spring
configuration, database connection support and Native hints.

The repository filter invokes Git LFS and OHPM authorization through shared interfaces.
Each protocol still writes its own response. Browse uses `DeletionSubjectResolver` to
resolve a deletion target. Cleanup implements the resolver and revalidates the target
under lock before deletion.

Spring scans the `com.github.klboke.kkrepo` tree across the JARs. The application still ships as
one server. Run `mvn -pl protocol-cargo-runtime -am test` to test Cargo and its prerequisites.
Run `mvn -pl server -am test` for the application, database and cross-module tests.
The shared runtime test JAR exports `server.support` and `proxy.ProgressiveResponseFixture`.
Conda and APT use this fixture to exercise validation before cache publication. The Yum and
OHPM test JARs export only the RPM and archive fixtures used by the host integration tests.

`server.runtime` owns repository snapshots, storage lookup, upstream HTTP access, negative
caching and the common response type. It has no dependency on protocol implementations or
other `server` packages. Routing rules project a snapshot through `RepositoryRuntimeProjection`.
PyPI uses `RepositoryResponse` for progressive downloads and buffered reads. Its package
handler applies byte ranges before conditional responses. Directory listings and simple index
pages do not apply ranges.

`repository-runtime` owns the repository controller, dispatcher and ordinary JSON error
handler. The dispatcher calls `RepositoryDispatchPolicy` before selecting a route. The
policy uses the canonical path supplied by the filter when available. PyPI, npm, Cargo,
Pub, Swift, Ansible Galaxy and Conan own their format-specific error handlers. Composer
uses the shared bad-request exception. Component uploads map equivalent failures to the
same status and error body across formats.

`RepositoryResponse.bytes` keeps the status, length, content type and validators of buffered
responses on HEAD without opening a stream. Each format still chooses its validators.
Git LFS and OHPM use `RepositoryRouteSupport.streamOrHandoff` after preparing headers.
The host owns the stream if it accepts the handoff. Otherwise the streaming callback closes
the input even if the client disconnects. Docker retains its ordered headers, unknown-length
sentinel and range-specific handoff for registry resources.

The Conan runtime owns the repository routes, migration writer and repository-scoped bearer tokens.
The host filter uses `ConanBearerAuthentication`. The runtime calls `StoredSubjectAuthenticator`
to check the current identity and key generation, and listens for `ApiKeyRotatedEvent`.
The management API and manifest policy share `RepositoryAttributes.ConanOverrides`.
Each missing field inherits its own server default.

`security-runtime` provides the authentication and authorization services, servlet filters,
security management endpoints and Nexus compatibility controllers. It uses the repository
catalog and protocol parsers. The application configures Spring Session JDBC. Session data
and cache invalidation watermarks remain shared between replicas. The security module
supplies Native hints for LDAP, session serialization and dynamic JSON bindings.
The OHPM login service and authentication service use the same `OhpmLoginTokenPolicy`
from `repository-runtime`.

The npm handler delegates login and logout to `security-runtime` through `NpmTokenOperations`
in `repository-runtime`. The handler and the filter use `NpmTokenPaths` from `protocol-npm`
to classify requests.
`RepositoryRouteSupport` parses positive integer parameters for npm and Cargo searches
and reads multipart fields for Pub, APT and Alpine uploads.

APT, Alpine and R implement `PackageRepository`. Their handlers share GET, HEAD, PUT and DELETE
response handling through `RepositoryRouteSupport`. Each format specifies its archive suffix.
Alpine and R serve a repository information page at the root. APT delegates the root to its
service. APT and Alpine handle hosted multipart uploads independently.

Each publication worker has its own `PublicationPoll`. Its catalog hint never forces a load.
A missing snapshot allows polling. When a format is absent, each replica still checks the
durable queue every four to five seconds, subject to the configured worker interval.
A catalog refresh that adds the format restores polling on the next tick.
R uses `RepositoryGroupPolicy` to check whether routing rules affect the group for this request
before serving a package from a saved member binding.

Conda and Ansible Galaxy own the writers that import packages and collections.
They share `MigrationSourceMetadata` with APT, Alpine and R through `repository-runtime`.
Each writer chooses its checksum aliases and digest length. `migration-runtime` schedules migrations.
Ansible Galaxy registers JSON binding metadata for its version list cache.

Go, Terraform, Swift and Ansible Galaxy call `RepositoryReadPolicy` before opening a stored asset.
`RepositoryPathPolicy.Blocked` lets Swift skip a previously published group binding when
the current routing rules exclude that member. Swift and Terraform register their own
JSON binding hints on their services.

Maven checks cached content and merged metadata through `RepositoryGroupPolicy` when a
legacy row has no policy-scoped cache generation. For a cached group artifact,
`RepositoryReadPolicy.GroupCacheRead` carries the entry group, concrete source and served blob
to the host's download policy. Each cache retains its own TTL and generation.

All 24 formats have explicit handlers. Git LFS registers hosted routes only. Each of the
other 23 registers a handler for every repository type and verb exposed by
`RepositoryProtocolController` and rejects unsupported operations itself. The exact hosted
Helm `POST api/charts` route takes precedence over the general Helm handler.
Maven and Docker retain their original route order of 1,000. Docker handles directory
pages and method errors at generic repository URLs. Registry operations continue to use `/v2`.

The Docker runtime owns the connector filters, token service and registry controllers.
It delegates session and stored identity checks to `RepositorySessionAuthentication` and
management permissions to `ManagementPermissionCheck`. Canonical paths use `RepositoryPathPolicy`.
The host's `OciReadPolicy` checks shared layers and pending images. Blob ranges are applied
before `DownloadHandoff` decides whether the host takes over the stream.
The Docker operations controller registers Native JSON bindings for connector status,
tuning, TLS bundles and transfer limits.

`ServerDependencyArchitectureTest` groups production classes from all modules by the
first package below `server`. It rejects every direct dependency with a path back to
its source package. There are no exceptions. A source check also catches
Raw imports of Yum runtime constants that the compiler inlines.

## Data Ownership

Large JDBC facades keep their stable API contract but delegate independent responsibilities to
focused package-private collaborators. Security-scan repository scoping, operational summaries,
and retention/blob-reference cleanup are separate from the command facade; new independent
security-scan persistence responsibilities should follow that boundary instead of growing the
facade again.

The selected relational database stores:

- Repository definitions and group membership.
- Components, assets, browse nodes, and search indexes.
- Blob references, checksums, object keys, sizes, and content type.
- Users, roles, privileges, realms, API keys, sessions, and audit logs.
- Migration jobs, migration assets, cursors, markers, and checkpoints.
- Terraform provider platform/revision/signing state, group source bindings, and publish leases.
- Swift immutable releases/manifests, SCM URL mappings, GitHub source pins, group bindings, repository revisions, publish leases, tombstones, and negative cache.
- Ansible collection coordinates, bounded metadata/dependency projections, import tasks, proxy validators/negative cache, group source bindings, signatures by blob reference, and fenced leases.
- Conda package records, channel/subdir revisions, tombstones, group source bindings, proxy validators, and fenced coordinate leases.
- Cache version watermarks and cross-replica coordination state.

Blob storage stores:

- Artifact bytes.
- Cached upstream artifacts.
- Generated or migrated blob objects.
- Ansible collection tarballs, complete `MANIFEST.json`/`FILES.json`, oversized upstream JSON, and signature payloads.
- Conda `.tar.bz2`/`.conda` packages and cached compressed upstream repodata backing objects.

The database stores references to blobs, not large blob payloads or unbounded protocol JSON.

## Blob Storage

Production deployments should use OSS/S3-compatible storage. File blob storage exists for local trials, tests, and carefully managed shared-filesystem deployments.

Blob writes follow this shape:

1. Stream request or upstream response to a temporary location.
2. Calculate checksums and size.
3. Persist or reuse a blob object in the selected blob store.
4. Write asset/blob metadata in a database transaction.
5. Clean up temporary files or abandoned staging objects.

Blob metadata and object references should be transactionally visible only after the content is safely stored.

## Multi-Replica Model

kkrepo assumes multiple application replicas by default:

- HTTP sessions use Spring Session JDBC.
- Authentication tickets live in the shared database and expire quickly.
- Repository, security, and blob-store catalog changes bump database-backed cache watermarks.
- Node-local caches are rebuildable and have TTL or explicit invalidation rules.
- Background workers use database claims, markers, or cursors rather than local-only queues.
- Migration progress and retry state are persisted in the database.

If a replica restarts or loses local cache, correctness should remain intact. The worst acceptable result is extra database or object-storage reads while caches warm up.

## Caching Layers

The default cache backend is in-process memory. Caches are used for performance, not correctness:

- Asset metadata cache.
- Repository token/version local cache.
- Group member hit cache.
- npm group packument cache.
- PyPI group simple index cache.
- Basic-auth result cache keyed by a secret-derived HMAC.
- Security authorization cache.
- Catalog snapshots for repository/security/blob-store metadata.

Cache invalidation relies on TTLs and database version watermarks. Operators can tune cache sizes and TTLs with `KKREPO_*` environment variables.

## Security Architecture

Authentication sources include:

- Local users.
- LDAP realm.
- OIDC realm.
- API keys and protocol tokens.
- HTTP sessions.

Authorization uses Nexus-style repository privileges with actions such as browse, read, add, edit, and delete. Security-sensitive configuration and user-facing API-key payloads are encrypted at rest with stable deployment secrets.

See [Security Model](security-model.md).

## Migration Architecture

Migration is split into two major surfaces:

- `Nexus Metadata`: preflight and migration of source metadata such as users, roles, privileges, blob stores, and repositories.
- `Nexus Repository Data`: repository asset discovery and package/blob migration.

Metadata migration may use source Nexus Script REST API when regular REST APIs cannot expose required data. Repository data migration records source assets in the shared database first, then workers migrate blobs with retry and checksum validation.

See [Migration Playbook](migration-playbook.md).

Database selection, migrations, and operational constraints are documented in [Database Backends](database-backends.md) and [Database Schema](database-schema.md).

## Observability

The management port exposes:

- `/actuator/health`
- `/actuator/metrics`
- `/actuator/prometheus`

Repository traffic metrics are labeled by repository, format, method, status, and operation family where possible. See [Monitoring And Observability Guide](monitoring-observability-guide.md).

## What Is Not Copied From Nexus

kkrepo intentionally avoids copying these Nexus internals unless a user-visible compatibility need requires an adapter:

- OrientDB.
- Embedded Elasticsearch.
- Karaf and OSGi runtime model.
- Nexus task subsystem as an internal implementation dependency.
- Local persistent blob filesystem as the only production blob store.

The compatibility target is client-visible behavior and migration usability, not implementation parity.
