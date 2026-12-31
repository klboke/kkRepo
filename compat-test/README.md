# kkrepo compat-test

`compat-test` is part of the three main CI validation blocks:

- Nexus compatibility compares kkrepo with a disposable Nexus reference instance.
- Client E2E compatibility runs real package clients against a disposable kkrepo candidate.
- Migration E2E imports from supported Nexus source versions and validates migrated behavior.

It also contains unit-level and diagnostic compatibility checks that run during normal `mvn test`
or when explicitly enabled.

## Custom CA runtime checks

`scripts/ci/check-custom-ca.py --jar server/target/kkrepo-server-1.9.0.jar` starts disposable
PostgreSQL and HTTPS RustFS containers plus an HTTPS upstream signed by a second private CA.
It verifies blob-store read/write/delete, hosted artifact upload/download, and an uncached proxy
download with a combined PEM bundle, then restarts without the bundle and checks TLS rejection.
Use the jar version produced by your checkout. `--image kkrepo:compat` runs the same checks on
Linux with Docker host networking; the shared JVM and Native candidate builds both run it.
Pass `--minio-image <available-minio-image>` to exercise MinIO instead of the default RustFS fixture.
Docker, OpenSSL and curl are required. The probe removes its own containers and data on exit.

## Reference Nexus Endpoint

Use the Docker-resident Nexus service as the fixed reference endpoint:

```bash
NEXUS_COMPAT_BASE_URL=http://localhost:28090/
NEXUS_COMPAT_USERNAME=admin
NEXUS_COMPAT_PASSWORD=Admin1234
```

Current Maven compatibility checks and repository-format compatibility checks can compare against
this same long-running Nexus reference unless a test explicitly documents why it needs an isolated
throwaway Nexus instance. Cargo/Rust requires Nexus 3.77.x+, Terraform requires Nexus 3.90.0+ for
hosted/proxy/group coverage, Pub, Conda, and APT require Nexus 3.92.0+, and the Conan 2, Swift,
Alpine/APK, R/CRAN, and Hugging Face Models reference matrices target Nexus 3.94.x so their latest repository implementations are
available; the Swift lane also verifies versioned-manifest fallback and `v`/`V` tag normalization. The
datastore-era PostgreSQL compose file below defaults to Nexus 3.92.0 for the general newer-format
checks, while the Swift workflow explicitly overrides that image with Nexus 3.94.x.

## Default Test Run

```bash
mvn -pl compat-test -am test
```

The live black-box tests are skipped by default so the module stays deterministic in CI and local
builds without Nexus.

`MavenGroupFailureCompatibilityTest` runs with `COMPAT_WRITE_ENABLED=true` and is included in
the `nexus` suite. It creates and deletes isolated proxy/hosted/group repositories on both servers,
places the failing proxy first, and compares artifact/checksum GET and HEAD, metadata aggregation,
and all-member misses for upstream 404/400/500 and a cross-origin redirect to a missing resource.
The controlled HTTP fixtures run on the test runner; both repository servers must reach them via
`MAVEN_GROUP_COMPAT_UPSTREAM_HOST` (default `host.docker.internal`, mapped by the compatibility
compose files). For host-run services, set this to a host address reachable from both servers.
The candidate must permit this private fixture address, as the compatibility compose files do.
The redirect target remains unallowlisted, and the test verifies kkRepo never contacts it.
On Nexus versions with the SSRF configuration API, the test temporarily adds only the fixture host
to the private-network allowlist and removes that entry afterward, retaining existing settings.

## Disposable Live Compatibility Environment

The GitHub `Live Compatibility` workflow uses the same commands below. It builds a candidate
kkrepo image, starts MySQL, a disposable Nexus reference, and the candidate service, then
bootstraps the admin user, default file blob store, and the fixture repositories used by
live compatibility and real client E2E runs.
The disposable defaults are `admin` / `Admin1234` for Nexus and `admin` / `12345678` for kkrepo.
The compose files set `KKREPO_NEXUS_LEGACY_UI_ENABLED=true` before the candidate service starts
because selected Nexus compatibility checks still compare legacy web UI routes. Normal kkrepo
deployments should leave this coarse-grained startup flag disabled. If you run a candidate service
outside these compose files, set the environment variable before starting or restarting that service;
setting it only before the Maven test command does not affect an already-running process.

```bash
scripts/build-docker-image.sh kkrepo:compat
docker compose -f docker-compose.compat.yml up -d mysql nexus kkrepo
scripts/ci/live-compat-setup.sh
scripts/ci/run-live-compat.sh smoke
docker compose -f docker-compose.compat.yml down -v
```

For datastore-era compatibility work, use the Nexus PostgreSQL compose file instead of the default
Nexus 3.29.2 OrientDB reference. It pins Nexus to 3.92.0 with PostgreSQL datastore enabled, which
covers Cargo/Rust, Dart/Pub, Terraform, Conda, APT/Debian, and the other newer-format live checks.
Override the Nexus image with 3.94.x for Conan 2, Swift, Alpine/APK, and R/CRAN:

```bash
scripts/build-docker-image.sh kkrepo:compat
export COMPOSE_FILE="$PWD/docker-compose.compat-postgres.yml"
export COMPOSE_PROJECT_NAME=kkrepo-postgres-compat
export NEXUS_COMPAT_PORT=38090
export KKREPO_COMPAT_PORT=18092
export KKREPO_MANAGEMENT_PORT=18093
docker compose -f "$COMPOSE_FILE" up -d --wait mysql nexus-postgres
docker compose -f "$COMPOSE_FILE" up -d nexus kkrepo
scripts/ci/live-compat-setup.sh
scripts/ci/run-live-compat.sh nexus
docker compose -f "$COMPOSE_FILE" down -v
```

Available suites:

- `smoke`: diagnostic console API checks plus Maven proxy GET/HEAD/checksum read compatibility.
- `write-smoke`: Maven hosted release/snapshot write compatibility with `COMPAT_WRITE_ENABLED=true`.
- `nexus`: the disposable Nexus reference matrix. It enables write checks and compares kkrepo with
  Nexus across Maven, npm, PyPI, Cargo/Rust, Dart/Pub, Composer/PHP, Terraform, Swift, Ansible Galaxy,
  Conda, APT/Debian, Conan 2, Alpine/APK, R/CRAN, Raw, selected NuGet/RubyGems/Yum behavior,
  Go hosted publication plus proxy/group endpoints, Helm hosted round trips, component upload specs, and selected security/admin
  contracts. Composer is required when enabled; a missing Nexus Composer endpoint fails instead of skipping.
  The self-contained Conda fixtures run in this module, while the live Conda comparison is enabled
  explicitly as described below.
- `ohpm`: standalone HTTP acceptance against a disposable kkRepo candidate; Huawei's protocol is the reference, not Nexus.
- `ohpm-client-e2e`: the same acceptance with real OHPM publication and installation. Full E2E includes OHPM in the existing core shard on JVM/Native × MySQL/PostgreSQL, with Login disabled/enabled on the same candidate image. See [OHPM acceptance and CI](../docs/en/dev/ohpm-acceptance.md) for candidate preparation, the pinned 5.0.2 installer, required URLs, reports and cleanup limits.
- `extended`: diagnostic smoke coverage plus currently separated PyPI, Helm, Pub, NuGet, RubyGems, and Yum checks.
- `client-e2e`: starts from the disposable kkrepo service and uses real package clients to publish
  and then download/resolve through hosted and group/proxy repositories. It covers Maven, npm,
  PyPI, Helm, Cargo/Rust, Dart/Pub, Flutter Pub, Composer/PHP, Terraform 0.13/current, Ansible Galaxy
  2.9/current, Conda, APT/Debian, Conan 2, Alpine/APK, R 4.5/4.6, NuGet, RubyGems, Yum, and Docker/OCI.
  Go uploads an internal module to hosted, resolves it through group, and then resolves a public
  module through the same group's proxy fallback.
  SwiftPM is included when `swift` or `SWIFT_E2E_BINS` is available; it publishes to Swift hosted,
  resolves and builds through group, checks immutable conflict and checksum replay, and exercises
  GitHub SCM-to-registry replacement through proxy.
  Ansible is included when `ansible-galaxy` or `ANSIBLE_GALAXY_BINS` is available; it builds and
  publishes dependent collections, checks task polling and immutable conflicts, installs through
  group, downloads the exact hosted bytes, and installs a fixed public Galaxy collection through proxy.
  Conda is included when `conda` or `CONDA_E2E_BIN` is available; it uploads an installable hosted
  package, searches/creates/lists through group and proxy channels, verifies package bytes and
  repodata variants, and runs the shared cleanup gate for the hosted fixture.
  APT runs in Debian 12, Ubuntu 24.04, and Debian testing containers; it validates scoped keys,
  `auth.conf`, hosted install/upgrade/delete, key rotation, dual-replica reads, passthrough/offline
  proxy cache, and local re-signing.
  Conan runs an installed Conan 2 client through create, upload, list, download, install, remote
  package-revision removal, and the shared whole-revision cleanup gate.
  Alpine runs apk-tools 2.x and 3.x clients through signed `update`, `search`, `policy`, `fetch`,
  `add`, and `upgrade`, then verifies deletion, proxy passthrough, and byte-identical metadata from
  a second replica.
  R runs R 4.5.3 and 4.6.1 through hosted/group `available.packages()`, dependency installation and
  update, proxy `PACKAGES.gz`/`PACKAGES.rds`, version-order differential checks, cleanup, and an
  optional second replica.
  The Composer flow additionally validates a hosted-to-proxy transitive dependency, rejected Basic
  credentials, and lock replay from the server cache after clearing the client cache and detaching
  the Packagist upstream.
- `full`: all compat-test tests with live endpoint variables set; use this as a diagnostic suite
  when working through known protocol gaps.
- `swift`: the opt-in Nexus 3.94.x Swift Registry v1 matrix. It creates isolated hosted, proxy, and
  group fixtures and is skipped unless `SWIFT_COMPAT_ENABLED=true` is set by the wrapper.
- `ansible`: the opt-in Nexus 3.94.x Galaxy v3 matrix. It creates isolated hosted/proxy/group
  fixtures and covers publish/task, metadata, artifact HTTP, group priority, and public Galaxy proxying.
- `apt`: the opt-in Nexus 3.94.x APT matrix. It compares isolated hosted upload, canonical pool
  paths, signed metadata, checksums, validators, Range, Browse, and Search.
- `conan`: the opt-in Nexus 3.94.x Conan 2 hosted matrix. It compares manifest-gated RREV/PREV
  publication, search/revision/file responses, package archives, Range/HEAD behavior, and the
  Nexus-aligned Browse tree persisted by the candidate write path.
- `alpine`: the opt-in Nexus 3.94.x Alpine hosted matrix. It compares raw APK v2 upload, signed
  `APKINDEX.tar.gz`, official `Q1` package identity, package GET/HEAD/Range/validators, Browse, and
  Search.
- `r`: the opt-in Nexus 3.94.x R hosted matrix. It compares canonical source package upload,
  normalized `PACKAGES.gz`, package GET/HEAD/Range/validators, Browse, and Search.

In GitHub Actions, add the `run-live-compat` label to a PR to run the unified Nexus compatibility
matrix against the Nexus 3.92.0 PostgreSQL reference. The live compatibility workflow
uses `docker-compose.compat-postgres.yml` because Pub repositories require Nexus 3.92.0+ and the
newer Nexus generation is covered here through a PostgreSQL datastore reference. Add
`run-client-e2e` to run the real client matrix, or start the workflow manually and select a suite.

## Real Client E2E

The `client-e2e` suite validates actual client command behavior rather than only protocol HTTP
responses:

```bash
scripts/build-docker-image.sh kkrepo:compat
docker compose -f docker-compose.compat.yml up -d mysql nexus kkrepo
scripts/ci/live-compat-setup.sh
scripts/ci/run-live-compat.sh client-e2e
docker compose -f docker-compose.compat.yml down -v
```

The runner must have `mvn`, `npm`, `python3` with `build` and `twine`, `go`, `helm`, `cargo`,
`dart`, `composer`, `php`, Terraform 0.13 and a current stable Terraform binary, `ansible-galaxy`, `conda`, Conan 2, `dotnet`, `ruby`/`gem`, and Docker available. `flutter` is used for the Flutter Pub check
when installed; GitHub Actions installs it for the `client-e2e` workflow. ORAS is optional; when
present the Docker/OCI part also pushes and pulls a generic OCI artifact. Client logs, downloaded
metadata, and selected inspect outputs are written under `artifacts/client-e2e/`. Terraform URLs can
contain URL tokens, so the runner redacts those values before uploading captured metadata.

### Ansible Galaxy compatibility and client matrix

The HTTP matrix targets Nexus 3.94.x because Ansible repositories were introduced in Nexus 3.93.0.
It compares Galaxy v3 discovery, short and Nexus long aliases, multipart publish/import tasks, raw
PUT, immutable conflicts, pagination, metadata/artifact source binding, GET/HEAD/304 behavior, and
public Galaxy proxy downloads. Run it explicitly with:

```bash
ANSIBLE_NEXUS_COMPAT_BASE_URL=http://127.0.0.1:38090 \
ANSIBLE_KKREPO_COMPAT_BASE_URL=http://127.0.0.1:18090 \
scripts/ci/run-live-compat.sh ansible
```

The real-client flow accepts a comma-separated labeled executable matrix:

```bash
CLIENT_E2E_TESTS=ansible \
ANSIBLE_GALAXY_BINS='2.9=/opt/ansible-2.9/bin/ansible-galaxy,current=/opt/ansible-current/bin/ansible-galaxy' \
ANSIBLE_E2E_REQUIRE_2_9_CURRENT=true \
scripts/ci/run-client-e2e.sh
```

Without `ANSIBLE_GALAXY_BINS`, an installed `ansible-galaxy` runs as `current`; if neither is
available, the script reports an explicit skip. Set `ANSIBLE_E2E_PROXY_ENABLED=false` only when the
public Galaxy upstream is intentionally unavailable. Set `ANSIBLE_KKREPO_SECONDARY_BASE_URL` to a
second replica sharing the database and blob store to include cross-replica visibility.

### Conda compatibility and client matrix

`CondaRepositoryBlackBoxCompatibilityTest` always runs self-contained archive/path/metadata fixtures. Its live branch creates isolated hosted/proxy/group repositories on Nexus and kkrepo, then compares root/nested channels, `.tar.bz2`/`.conda` publication, JSON/BZ2/ZSTD/current repodata, channeldata, group priority, package bytes/checksums, and conditional requests. Enable it explicitly:

```bash
CONDA_COMPAT_ENABLED=true \
CONDA_NEXUS_COMPAT_BASE_URL=http://127.0.0.1:39400 \
CONDA_KKREPO_COMPAT_BASE_URL=http://127.0.0.1:18090 \
CONDA_NEXUS_COMPAT_USERNAME=admin \
CONDA_NEXUS_COMPAT_PASSWORD=Admin1234 \
CONDA_KKREPO_COMPAT_USERNAME=admin \
CONDA_KKREPO_COMPAT_PASSWORD=12345678 \
mvn -pl compat-test -am \
  -Dtest=CondaRepositoryBlackBoxCompatibilityTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

Run only the real Conda client flow with:

```bash
CLIENT_E2E_TESTS=conda \
CONDA_E2E_BIN=/path/to/conda \
scripts/ci/run-client-e2e.sh
```

The client flow uploads a generated package to hosted, resolves it through group, resolves a controlled public package through proxy, records `search/create/list` diagnostics, and verifies cleanup. The existing migration workflow additionally exercises native Nexus 3.92/3.94 hosted/proxy/group definitions, shape-gated package restoration, rebuilt target repodata, real client installation, checksums, row-count idempotency, restart/resume, both target databases, and cross-replica reads where available.

### APT compatibility and client matrix

`AptRepositoryBlackBoxCompatibilityTest` creates an ephemeral signing key and isolated hosted
repositories on Nexus and kkrepo. It compares repository-root POST and Components API upload,
canonical pool paths, Packages representations, Release/InRelease signatures, package bytes,
GET/HEAD/Range/conditional reads, Browse, and Search. Enable the live comparison explicitly:

```bash
APT_COMPAT_ENABLED=true \
APT_NEXUS_COMPAT_BASE_URL=http://127.0.0.1:39400 \
APT_KKREPO_COMPAT_BASE_URL=http://127.0.0.1:18090 \
APT_NEXUS_COMPAT_USERNAME=admin \
APT_NEXUS_COMPAT_PASSWORD=Admin1234 \
APT_KKREPO_COMPAT_USERNAME=admin \
APT_KKREPO_COMPAT_PASSWORD=12345678 \
mvn -pl compat-test -am \
  -Dtest=AptRepositoryBlackBoxCompatibilityTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

Run the real-client matrix with:

```bash
CLIENT_E2E_TESTS=apt scripts/ci/run-client-e2e.sh
```

Set `APT_KKREPO_SECONDARY_BASE_URL` to a second replica sharing the same database and blob store
to require byte-identical metadata and an install through that replica. Migration E2E prepares a
real signed Nexus fixture, proves the H2/PostgreSQL source shape, restores only the `.deb`, confirms
that the target remains offline without a key, explicitly imports the test key, rebuilds metadata,
and runs a real `apt` install on MySQL/PostgreSQL targets.

### Conan 2 compatibility and client matrix

`ConanRepositoryBlackBoxCompatibilityTest` publishes the same deterministic recipe and package
revision to Nexus 3.94.x and kkrepo, then compares the client-visible v2 protocol and verifies the
candidate Browse projection. Both sides use one hosted repository name by default:

```bash
CONAN_COMPAT_ENABLED=true \
CONAN_NEXUS_COMPAT_BASE_URL=http://127.0.0.1:39400 \
CONAN_KKREPO_COMPAT_BASE_URL=http://127.0.0.1:18090 \
CONAN_NEXUS_COMPAT_USERNAME=admin \
CONAN_NEXUS_COMPAT_PASSWORD=Admin1234 \
CONAN_KKREPO_COMPAT_USERNAME=admin \
CONAN_KKREPO_COMPAT_PASSWORD=12345678 \
CONAN_COMPAT_REPOSITORY=conan-compat-hosted \
mvn -pl compat-test -am \
  -Dtest=ConanRepositoryBlackBoxCompatibilityTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

When the two servers use different repository names, set
`CONAN_NEXUS_COMPAT_REPOSITORY` and `CONAN_KKREPO_COMPAT_REPOSITORY` instead. A
pre-issued Bearer token can also be supplied with `CONAN_NEXUS_COMPAT_TOKEN` or
`CONAN_KKREPO_COMPAT_TOKEN`; this is useful when the candidate Browse endpoint is
anonymous but Conan package writes still require authentication.

To include the 7,922-entry SDK fixture whose manifest also exceeds 1 MiB, set
`CONAN_MANIFEST_LIMITS_COMPAT_ENABLED=true` alongside the settings above. First configure the
candidate repository with `conan.manifestMaxEntries=7922` and
`conan.manifestMaxBytes=16777216` through the repository API/UI (or raise the server defaults).
The opt-in case publishes the same archive/manifest to Nexus and kkRepo and checks download,
revision identity, checksums, Range responses, and Browse projection. Normal runs retain the
small fixture so existing default-limit deployments can still run the baseline matrix.

Run the real Conan 2 client flow with:

```bash
CLIENT_E2E_TESTS=conan \
CONAN_E2E_BIN=/path/to/conan \
scripts/ci/run-client-e2e.sh
```

The client flow uses `conan-hosted` for publication and `conan-group` for reads by default. It
validates create/upload/list/download/install/remove and leaves the recipe revision for the shared
cleanup-policy Try Run/Execute gate. Override repository names with
`CONAN_E2E_HOSTED_REPOSITORY` and `CONAN_E2E_GROUP_REPOSITORY`.

### Alpine / APK compatibility and client matrix

`AlpineRepositoryBlackBoxCompatibilityTest` creates isolated signed hosted repositories on Nexus
3.94.x and kkrepo. It uploads the same deterministic APK v2 package, validates the official
compressed-control-member `Q1` identity and signed index, and compares package GET/HEAD/Range,
validators, Browse, and Search:

```bash
ALPINE_COMPAT_ENABLED=true \
ALPINE_NEXUS_COMPAT_BASE_URL=http://127.0.0.1:39400 \
ALPINE_KKREPO_COMPAT_BASE_URL=http://127.0.0.1:18090 \
ALPINE_NEXUS_COMPAT_USERNAME=admin \
ALPINE_NEXUS_COMPAT_PASSWORD=Admin1234 \
ALPINE_KKREPO_COMPAT_USERNAME=admin \
ALPINE_KKREPO_COMPAT_PASSWORD=12345678 \
mvn -pl compat-test -am \
  -Dtest=AlpineRepositoryBlackBoxCompatibilityTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

Run the real apk-tools matrix with:

```bash
CLIENT_E2E_TESTS=alpine \
ALPINE_E2E_IMAGES='2.14=alpine:3.20,3.x=alpine:3.23' \
scripts/ci/run-client-e2e.sh
```

Set `ALPINE_KKREPO_SECONDARY_BASE_URL` to a second replica sharing the database and blob store to
require byte-identical signed group metadata across replicas. The flow validates signed
`apk update`, `search`, `policy`, `fetch`, `add`, and `upgrade`, package-byte identity, deletion,
proxy passthrough, and the 2.x/3.x version-order differential corpus. Migration E2E creates native
Nexus 3.94 hosted/proxy/group definitions and a dependency graph, proves the exact datastore
shape, restores only original `.apk` packages to MySQL/PostgreSQL targets, leaves repositories
offline until the source test key is explicitly imported, rebuilds signed metadata, and verifies a
real install plus row-count and cross-replica invariants.

### R / CRAN compatibility and client matrix

`RRepositoryBlackBoxCompatibilityTest` creates isolated hosted repositories on Nexus 3.94.x and
kkRepo, uploads the same deterministic source package, compares normalized `PACKAGES.gz` records,
and validates package GET/HEAD/Range/validators, Browse, and Search:

```bash
R_COMPAT_ENABLED=true \
R_NEXUS_COMPAT_BASE_URL=http://127.0.0.1:39400 \
R_KKREPO_COMPAT_BASE_URL=http://127.0.0.1:18090 \
R_NEXUS_COMPAT_USERNAME=admin \
R_NEXUS_COMPAT_PASSWORD=Admin1234 \
R_KKREPO_COMPAT_USERNAME=admin \
R_KKREPO_COMPAT_PASSWORD=12345678 \
mvn -pl compat-test -am \
  -Dtest=RRepositoryBlackBoxCompatibilityTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

Run the real R matrix with:

```bash
CLIENT_E2E_TESTS=r \
R_E2E_IMAGES='4.5.3=r-base:4.5.3,4.6.1=r-base:4.6.1' \
scripts/ci/run-client-e2e.sh
```

Set `R_KKREPO_SECONDARY_BASE_URL` to a second replica to require byte-identical group metadata.
The flow validates hosted dependency installation/update, proxy compressed and RDS metadata,
group source binding, package-byte identity, cleanup registration, and the official version-order
differential corpus. See the [R / CRAN performance baseline](../docs/en/dev/r-cran-performance-baseline.md).

### Hugging Face Models compatibility and client matrix

`HuggingFaceRepositoryBlackBoxCompatibilityTest` compares two pre-created Models proxy
repositories that point to the same deterministic Hub/LFS/Xet-bridge fixture. It validates model
metadata, conditional GET, paths-info, commit-pinned full bytes, HEAD, Range, linked identity, and
the absence of client-visible Xet/external redirects. Nexus 3.94's 400 response on the current
paths-info flow is recorded explicitly while kkRepo is required to support the official client
route:

```bash
python3 scripts/perf/huggingface-hub-fixture.py --port 48770

HUGGINGFACE_COMPAT_ENABLED=true \
HUGGINGFACE_NEXUS_PROXY_URL=http://127.0.0.1:39400/repository/huggingface-compat \
HUGGINGFACE_KKREPO_PROXY_URL=http://127.0.0.1:18090/repository/huggingface-compat \
NEXUS_COMPAT_USERNAME=admin \
NEXUS_COMPAT_PASSWORD=Admin1234 \
KKREPO_COMPAT_USERNAME=admin \
KKREPO_COMPAT_PASSWORD=12345678 \
mvn -pl compat-test -am \
  -Dtest=HuggingFaceRepositoryBlackBoxCompatibilityTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

Create the two `huggingface-proxy` repositories first and set their remote URL to
`http://host.docker.internal:48770` when the services run in Docker. The performance fixture and
the exact `huggingface_hub` 0.34.6/1.27.0, `hf` CLI, Transformers, Diffusers, File/S3, and
dual-replica evidence are documented in the
[Hugging Face performance baseline](../docs/en/dev/hugging-face-models-performance-baseline.md).

### Swift Registry compatibility and client matrix

The HTTP suite covers hosted/proxy/group, GET/HEAD/PUT, release list and metadata aliases,
default/versioned manifests and `303` fallback, archive checksum/ETag/conditional/Range behavior,
identifier normalization, Basic/Bearer/anonymous access, CMS-signed and unsigned archives,
problem JSON, immutable conflicts, 32-way concurrent publish/proxy reads, group source binding, and
optional cross-replica visibility. It does not silently contact a default local endpoint:

```bash
SWIFT_NEXUS_COMPAT_BASE_URL=http://127.0.0.1:39400 \
SWIFT_KKREPO_COMPAT_BASE_URL=http://127.0.0.1:18090 \
SWIFT_NEXUS_COMPAT_USERNAME=admin \
SWIFT_NEXUS_COMPAT_PASSWORD=Admin1234 \
SWIFT_KKREPO_COMPAT_USERNAME=admin \
SWIFT_KKREPO_COMPAT_PASSWORD=12345678 \
SWIFT_COMPAT_PROXY_ENABLED=true \
scripts/ci/run-live-compat.sh swift
```

Set `SWIFT_KKREPO_SECONDARY_BASE_URL` to a second replica sharing the same database and blob store
to enable publish-on-primary/read-on-secondary validation. The GitHub proxy fixture defaults to
`apple/swift-log` `1.6.3`; override `SWIFT_COMPAT_PROXY_SCOPE`, `SWIFT_COMPAT_PROXY_NAME`, and
`SWIFT_COMPAT_PROXY_VERSION` for a controlled tag fixture. Set `SWIFT_GITHUB_TOKEN` to configure
the candidate proxy with an encrypted Bearer credential and avoid anonymous GitHub API limits;
fork-based CI deliberately leaves it unset. To run the Nexus 3.93+ leading-tag regression, set
`SWIFT_COMPAT_PROXY_TAG_CASES` to comma-separated
`scope/name/rawTag/normalizedVersion` entries backed by controlled GitHub repositories; the test
requires at least one lowercase `v` and one uppercase `V` case and otherwise reports an explicit
skip.

The real client flow accepts a comma-separated executable matrix. Labels are recorded with the
actual reported version in `artifacts/client-e2e/swift-client-matrix.tsv`:

```bash
CLIENT_E2E_TESTS=swift \
SWIFT_E2E_BINS='5.7=/opt/swift-5.7/usr/bin/swift,5.9+=/opt/swift-5.10/usr/bin/swift,6.x=/opt/swift-6/usr/bin/swift' \
SWIFT_E2E_REQUIRE_5_7_5_9_6=true \
scripts/ci/run-client-e2e.sh
```

Without `SWIFT_E2E_BINS`, the installed `swift` is run as the `current` entry. If neither is
available, the script emits an explicit skip. `SWIFT_E2E_PROXY_ENABLED=false` explicitly skips only
the live GitHub SCM replacement sub-flow. On macOS, set `SWIFT_XCODE_E2E_PROJECT` (and optionally
`SWIFT_XCODE_E2E_SCHEME`) to run `xcodebuild -resolvePackageDependencies` against a prepared Xcode
registry dependency fixture. Publishing is intentionally not part of the Windows acceptance path.
On Windows/MSYS runners the script automatically skips hosted publish and runs only the documented
proxy `resolve`/`build --replace-scm-with-registry` flow.

SwiftPM registry login was introduced in Swift 5.8 and rejects plain HTTP by design; Swift 5.7 also
does not provide the registry publish subcommand. The client script detects those capabilities:
5.7 runs registry/proxy resolve and build, while 5.9+ and Swift 6 run publish as well. It runs the
real `package-registry login` command when the selected toolchain supports it and
`KKREPO_COMPAT_BASE_URL` is HTTPS. Older clients and local HTTP environments use Sonatype's
documented embedded-credentials registry configuration; the black-box suite still exercises
`POST /login` with valid/invalid Basic and Bearer credentials directly. The HTTPS client path runs
valid Basic login, rejected invalid credentials, and a real `--token` GenericToken login before
publishing. The proxy client fixture follows the selected toolchain: Swift 5.7/5.8 uses
`apple/swift-log` `1.5.4` (tools 5.6), while Swift 5.9+ uses `1.6.3` (tools 5.9). Set
`SWIFT_E2E_PROXY_VERSION` to override that selection explicitly.

The registry specification makes `POST /login` optional and allows `501 Not Implemented` when a
server omits it. kkRepo implements this endpoint, so candidate assertions expect `200` for valid
credentials and `401` for invalid credentials; `501` is a reference-only/N-A branch for kkrepo.

The scheduled S3-compatible resilience lane runs two kkrepo replicas with PostgreSQL and RustFS
through the AWS S3 adapter. It covers a multi-megabyte package, shared 429/5xx waterlines and stale
fallback, expired-lease takeover, restart, and destructive database/object backup-restore. Alibaba
OSS Native is covered by adapter contracts; this suite does not claim a live OSS Native endpoint.
The fixture pins RustFS 1.0.0 and AWS CLI 2.37.1. Bucket initialization and object backup/restore
use the standard S3 API and `aws s3 sync`; the RustFS data volume is private to the Compose project.

Swift migration is `FULL` only for Nexus 3.92.x-3.94.x sources whose datastore asset shape is
verified. The live Nexus 3.94 matrix covers H2 to MySQL and PostgreSQL source to MySQL/PostgreSQL
targets, restart/resume, exact-row-count idempotency, and masked/missing proxy-secret fail-closed
behavior. An affected target proxy remains offline with no placeholder credential until an
administrator supplies the secret explicitly.

## OHPM External Acceptance

OHPM uses Huawei's official protocol and real clients as the reference. It does not require Nexus.
Build a disposable executable candidate with `mvn -pl server -am -DskipTests package spring-boot:repackage`,
then set `KKREPO_COMPAT_BASE_URL`, `KKREPO_COMPAT_USERNAME`, `KKREPO_COMPAT_PASSWORD` and the expected
`OHPM_COMPAT_LOGIN_ENABLED` state.

```bash
bash scripts/ci/run-ohpm-compat.sh blackbox
OHPM_COMMAND=/absolute/path/to/ohpm OHPM_EXPECTED_VERSION=6.0.1 \
  bash scripts/ci/run-ohpm-compat.sh client-e2e
```

The entry points require all seven HTTP cases or all eight cases including the client to run without skips.
They cover hosted/proxy/group, HAR/HSP, normal/stream upload, management/import, Login and client operations.
Tests retain populated proxy fixtures when the generic API refuses deletion; destroy the disposable database
and blob store after the run. See [OHPM acceptance](../docs/en/dev/ohpm-acceptance.md) for bootstrap, upstream
address configuration, the pinned OHPM 5.0.2 installer and the dual-database CI workflow.

## Live Console And Maven Read Checks

Start kkrepo locally first:

```bash
scripts/restart.sh
```

Then run the live checks against a running Nexus reference and kkrepo:

```bash
mvn -pl compat-test -am \
  -DfailIfNoTests=false \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dcompat.nexus.baseUrl=http://localhost:28090/ \
  -Dcompat.nexusPlus.baseUrl=http://127.0.0.1:18090 \
  -Dcompat.nexus.readRepository=maven-public \
  -Dcompat.nexusPlus.readRepository=maven-public \
  -Dtest=KkRepoConsoleBlackBoxCompatibilityTest,MavenRepositoryBlackBoxCompatibilityTest#proxyReadRoundTripMatchesNexusWhenConfigured \
  test
```

## Live Security Admin Compatibility

The security admin checks compare Nexus `#admin/security` ExtDirect contracts against kkrepo.
They are disabled by default and use the fixed Docker Nexus reference endpoint.

```bash
COMPAT_SECURITY_ENABLED=true \
NEXUS_COMPAT_BASE_URL=http://localhost:28090/ \
NEXUS_COMPAT_USERNAME=admin \
NEXUS_COMPAT_PASSWORD=Admin1234 \
KKREPO_COMPAT_BASE_URL=http://127.0.0.1:18090 \
KKREPO_COMPAT_USERNAME=admin \
KKREPO_COMPAT_PASSWORD=admin123 \
mvn -pl compat-test -am \
  -DfailIfNoTests=false \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=SecurityAdminBlackBoxCompatibilityTest \
  test
```

The current checks cover user read shape, Nexus password placeholders, built-in role rows, core
privilege rows, privilege form store APIs, repository reference rows including `*` and `*-maven2`,
supported realm type names, a temporary non-admin repository-view role/user, and a temporary
non-admin repository-content-selector role/user. The non-admin checks prove repository root and REST
browse access for `maven-public`, security-management denial for
`/service/rest/v1/security/users`, kkrepo upload repository filtering when the user lacks
`nexus:component:create`, and content-selector allow/deny status parity for selected Maven asset
paths. NuGet API key UI endpoints are intentionally not covered by this security suite; repository
protocol compatibility for NuGet, RubyGems, and Yum is covered separately from the security-admin
checks. The kkrepo password above is only the local dev admin used for compatibility validation;
migrated environments should use their migrated admin credential.

Realm protocol behavior is covered in the server test suite rather than the live Nexus comparison:
`SecurityAuthenticationServiceTest` starts an in-memory LDAP server for real bind/search/group-role
mapping and a local JWKS HTTP endpoint for signed OIDC bearer JWT validation. Basic local/LDAP
authentication follows enabled realm priority; OIDC bearer/auth-code, API key, and session subjects
use their own token/session entry points instead of the Basic realm order.

## Live NuGet, RubyGems, And Yum Checks

The NuGet, RubyGems, and Yum repository checks compare the fixed Nexus reference endpoint above
with the local kkrepo dev server. The default credentials are `admin` / `Admin1234` for Nexus and
`admin` / `123456` for kkrepo.

```bash
mvn -pl compat-test -am \
  -DfailIfNoTests=false \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dcompat.nexus.baseUrl=http://localhost:28090/ \
  -Dcompat.nexus.username=admin \
  -Dcompat.nexus.password=Admin1234 \
  -Dcompat.nexusPlus.baseUrl=http://127.0.0.1:18090 \
  -Dcompat.nexusPlus.username=admin \
  -Dcompat.nexusPlus.password=123456 \
  -Dtest=NugetRubygemsYumRepositoryBlackBoxCompatibilityTest \
  test
```

The isolated NuGet V3 fixtures exercise NTLM resource discovery and paginated group registration
merging against disposable repositories. The group fixture compares member precedence, numeric
version ordering, signed package links, and dependency metadata with Nexus; kkRepo also verifies
that signed downloads and plain registration leaf, parent and index links reach only the selected member. An additional kkRepo case requires exact
raw query ordering while hiding resource credentials, follows direct/group links, and checks
that a proven repository-root fallback survives a root-page outage with automatic blocking enabled.
Pass `--kkrepo-secondary URL` to run the outage phase through a second replica sharing the same
database and blob store. Both scripts run in NuGet client E2E.

The kkRepo variants also cover array-valued resource `@type` entries accepted by NuGet.Client
and textual `catalogEntry` links. Nexus 3.94 returns 404 for the isolated array-type variant;
the scalar-type reference fixture passes.

```bash
python3 compat-test/scripts/ntlm-upstream.py --nexus http://localhost:28090 --dotnet
python3 compat-test/scripts/nuget-group-registration-upstream.py --nexus http://localhost:28090
KKREPO_COMPAT_AUTH=admin:123456 python3 compat-test/scripts/nuget-group-registration-upstream.py \
  --kkrepo http://localhost:8080 --upstream-host 127.0.0.1
```

Use `--upstream-host host.docker.internal` when the target server runs in Docker. Each script
removes its own repositories and temporary Nexus SSRF exception after the check.

Hosted NuGet multipart push and Yum RPM PUT are opt-in because they write packages into the
comparison repositories. To target the Browse repository from local dev, set
`COMPAT_YUM_HOSTED_REPOSITORY=yum-compat-hosted`; the Yum test uploads under
`Packages/kkrepo-compat-yum-<timestamp>/`.

```bash
COMPAT_WRITE_ENABLED=true \
COMPAT_YUM_HOSTED_REPOSITORY=yum-compat-hosted \
mvn -pl compat-test -am \
  -DfailIfNoTests=false \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=NugetRubygemsYumRepositoryBlackBoxCompatibilityTest#nugetHostedMultipartPushMatchesNexusWhenWriteEnabled+yumHostedRpmPutMatchesNexusWhenWriteEnabled \
  test
```

Override the RPM fixture with `COMPAT_YUM_FIXTURE_URL` or `-Dcompat.yum.fixtureUrl=...` when the
default EPEL fixture is unavailable.

To compare Yum and APT cache ages, use disposable endpoints with a `default` blob store.
Both servers need access to the test runner's HTTP fixtures. Set the host variables to a name
reachable from each server. With content age `-1` and metadata age `0`, the tests check for
updated root and nested Yum indexes and no additional requests for cached Debian packages.
The APT test also reverses the ages and checks full upstream responses for expired packages.

```bash
COMPAT_WRITE_ENABLED=true COMPAT_YUM_UPSTREAM_HOST=host.docker.internal \
APT_COMPAT_ENABLED=true APT_COMPAT_UPSTREAM_HOST=host.docker.internal \
mvn -pl compat-test -am -Dsurefire.failIfNoSpecifiedTests=false \
  '-Dtest=NugetRubygemsYumRepositoryBlackBoxCompatibilityTest#yumProxyRefreshesRepodataWithUnlimitedPackageAge,AptRepositoryBlackBoxCompatibilityTest#proxySha256OnlyIndexAndEncodedPackagePathsMatchNexusWhenConfigured' test
```

To check repeat Yum imports, use disposable endpoints with admin credentials, a `default`
blob store, and scripting enabled on the Nexus reference. Set `YUM_MIGRATION_SOURCE_URL`
if kkRepo reaches Nexus at a different URL from `NEXUS_COMPAT_BASE_URL`. The test creates
temporary permissive Yum repositories on a reference that exports blob sizes and SHA-256.
The first test runs seven imports of a `maven-metadata.xml` and its four checksum files, and expects
5, 5, 0, 1, 1, 0 and 1 pending transfers: a first version, a version of the same length, no change,
an outdated checksum on the target, a longer XML that the source publishes during the import, the end
of that publish, and an outdated checksum on both servers. After each import, the checksums on the
target must agree with its XML. The two imports with 0 transfers check only the discovery, which already
finishes the job. The second test makes sure that files which are not only a digest keep
their bytes, and that a checksum file that only the target has is repaired.

```bash
COMPAT_WRITE_ENABLED=true COMPAT_EXTENDED_SETUP_ENABLED=true COMPAT_YUM_MIGRATION_ENABLED=true \
mvn -pl compat-test -am -Dsurefire.failIfNoSpecifiedTests=false \
  '-Dtest=NugetRubygemsYumRepositoryBlackBoxCompatibilityTest#*umMigration*' test
```

## Hosted Write Compatibility

For release and snapshot deploy/delete behavior, run against the fixed Docker Nexus reference.
Set the reference credentials through environment variables so the password does not appear in the
Maven command line:

```bash
NEXUS_COMPAT_BASE_URL=http://localhost:28090/ \
NEXUS_COMPAT_USERNAME=admin \
NEXUS_COMPAT_PASSWORD=Admin1234 \
KKREPO_COMPAT_BASE_URL=http://127.0.0.1:18090 \
COMPAT_WRITE_ENABLED=true \
mvn -pl compat-test -am \
  -DfailIfNoTests=false \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=MavenRepositoryBlackBoxCompatibilityTest#hostedReleaseDeployRoundTripMatchesNexusWhenConfigured+hostedSnapshotDeployRoundTripMatchesNexusWhenConfigured \
  test
```

`hostedEncodedPlusRoundTripMatchesNexusWhenConfigured` uploads with `%2B` and downloads with `+`, then the
reverse, and compares the bytes. It is part of the `write-smoke` and `nexus` suites.

## Live npm Hosted, Proxy, And Group Checks

The npm compatibility test class uses the same fixed Nexus reference endpoint as the Maven checks
and is skipped unless both endpoints are supplied. Hosted publish/delete also requires
`COMPAT_WRITE_ENABLED=true`.

```bash
mvn -pl compat-test -am \
  -DfailIfNoTests=false \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dcompat.nexus.baseUrl=http://127.0.0.1:28090 \
  -Dcompat.nexus.username=admin \
  -Dcompat.nexus.password=Admin1234 \
  -Dcompat.nexusPlus.baseUrl=http://127.0.0.1:18090 \
  -Dcompat.write.enabled=true \
  -Dcompat.npm.readPackage=is-number \
  -Dcompat.npm.concurrentPackage=@sentry/core \
  -Dcompat.npm.concurrentRequests=50 \
  -Dcompat.npm.concurrentThreads=16 \
  -Dcompat.npm.concurrentPublishes=24 \
  -Dcompat.npm.concurrentPublishThreads=12 \
  -Dcompat.nexus.npm.hostedRepository=npm-hosted \
  -Dcompat.nexusPlus.npm.hostedRepository=npm-hosted \
  -Dcompat.nexus.npm.proxyRepository=npm-proxy \
  -Dcompat.nexusPlus.npm.proxyRepository=npm-proxy \
  -Dcompat.nexus.npm.groupRepository=npm-group \
  -Dcompat.nexusPlus.npm.groupRepository=npm-group \
  -Dtest=NpmRepositoryBlackBoxCompatibilityTest \
  test
```

## PyPI Compatibility

The PyPI black-box test auto-creates these repositories when they are missing from both endpoints:

- `pypi-hosted`
- `pypi-proxy`
- `pypi-group`

Run the PyPI suite against the fixed reference Nexus:

```bash
NEXUS_COMPAT_BASE_URL=http://localhost:28090/ \
NEXUS_COMPAT_USERNAME=admin \
NEXUS_COMPAT_PASSWORD=Admin1234 \
KKREPO_COMPAT_BASE_URL=http://127.0.0.1:18090 \
mvn -pl compat-test -am \
  -DfailIfNoTests=false \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=PypiRepositoryBlackBoxCompatibilityTest \
  test
```

It covers hosted multipart wheel upload, hosted simple index/package reads, group index/package
reads, and proxy `sampleproject` index/package reads. Override repository names with
`COMPAT_PYPI_HOSTED_REPOSITORY`, `COMPAT_PYPI_PROXY_REPOSITORY`, and
`COMPAT_PYPI_GROUP_REPOSITORY`. Set `COMPAT_PYPI_SETUP_ENABLED=false` to require repositories to
already exist.

`compat-test/run-local-write-compat.sh` is retained only for debugging cases that need a fresh,
isolated Nexus data directory:

```bash
compat-test/run-local-write-compat.sh
```

Defaults:

- `NEXUS_HOME=/private/tmp/nexus-3292-source/nexus-base-template-3.29.2-02`
- reference Nexus port: `58083`
- kkrepo URL: `http://127.0.0.1:18090`
- disposable data dir: a new `/private/tmp/kkrepo-compat-nexus.*` directory

Override with:

```bash
NEXUS_COMPAT_PORT=58084 \
KKREPO_COMPAT_BASE_URL=http://127.0.0.1:18090 \
compat-test/run-local-write-compat.sh
```

## Performance Smoke Checks

These are not load tests. They only catch obvious latency regressions on warmed single-request
paths.

```bash
COMPAT_PERF_ENABLED=true \
KKREPO_COMPAT_BASE_URL=http://127.0.0.1:18090 \
NEXUS_COMPAT_BASE_URL=http://localhost:28090/ \
mvn -pl compat-test -am \
  -DfailIfNoTests=false \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=MavenPerformanceSmokeCompatibilityTest \
  test
```

Useful thresholds:

- `COMPAT_PERF_MAVEN_MAX_MILLIS`, default `1000`
- `COMPAT_PERF_SEARCH_MAX_MILLIS`, default `500`
- `COMPAT_PERF_MAX_NEXUS_RATIO`, default `5.0`
- `COMPAT_PERF_ABSOLUTE_SLACK_MILLIS`, default `150`
- `COMPAT_PERF_WARMUPS`, default `2`
- `COMPAT_PERF_SAMPLES`, default `8`

## Go Hosted, Proxy, And Group Compatibility

The Go black-box test compares kkrepo against Nexus 3.93+ Go hosted, proxy, and group repositories.
It covers repository-root `<version>.zip` publication; list/info/mod/zip/latest and HEAD responses;
hosted-first group reads; ordered proxy fallback; media types; and generated metadata. By default
it targets the local Nexus at `http://localhost:28090` with `admin` / `Admin1234`, and kkrepo at
`http://127.0.0.1:18090`. Override `GO_KKREPO_COMPAT_BASE_URL` when testing a non-default
kkrepo port.

Because the test creates or updates kkrepo repositories during setup, provide
`GO_KKREPO_COMPAT_USERNAME` and `GO_KKREPO_COMPAT_PASSWORD` when repository management
security is enabled. Without those credentials the setup-oriented Go test is skipped.

```bash
GO_KKREPO_COMPAT_BASE_URL=http://127.0.0.1:48092 \
GO_KKREPO_COMPAT_USERNAME=admin \
GO_KKREPO_COMPAT_PASSWORD=... \
mvn -pl compat-test -am \
  -DfailIfNoTests=false \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=GoProxyBlackBoxCompatibilityTest \
  test
```

The test creates/updates `go-hosted-compat`, `go-proxy-compat`, `go-group-compat-miss`,
`go-group-compat-hit`, and `go-group-compat` on both sides. Override with
`GO_NEXUS_COMPAT_BASE_URL`, `GO_KKREPO_COMPAT_BASE_URL`,
`GO_NEXUS_COMPAT_PASSWORD`, `GO_HOSTED_COMPAT_REPOSITORY`, `GO_GROUP_COMPAT_REPOSITORY`, and related
`GO_GROUP_COMPAT_*` settings when needed.

## Helm Hosted, Proxy, And Group Compatibility

The Helm black-box test auto-creates `helm-hosted`, `helm-proxy`, and `helm-group` on both endpoints
when missing.
It covers hosted multipart chart push, hosted `index.yaml` and chart reads, hosted `HEAD`, hosted
delete cleanup, proxy `index.yaml` URL rewriting and proxied chart download, plus ordered group
index aggregation and hosted/proxy chart resolution.

```bash
NEXUS_COMPAT_BASE_URL=http://localhost:28090/ \
NEXUS_COMPAT_USERNAME=admin \
NEXUS_COMPAT_PASSWORD=Admin1234 \
KKREPO_COMPAT_BASE_URL=http://127.0.0.1:18090 \
mvn -pl compat-test -am \
  -DfailIfNoTests=false \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=HelmRepositoryBlackBoxCompatibilityTest \
  test
```

Override repository names with `COMPAT_HELM_HOSTED_REPOSITORY`,
`COMPAT_HELM_PROXY_REPOSITORY`, and `COMPAT_HELM_GROUP_REPOSITORY`. Override the proxy upstream
with `COMPAT_HELM_REMOTE_URL`; default is `https://helm.github.io/examples`.

## Raw Hosted, Proxy, And Group Compatibility

The raw black-box test auto-creates `raw-hosted`, `raw-proxy`, and `raw-group` on both endpoints.
It covers hosted `PUT`/`GET`/`HEAD`/`DELETE`, raw directory `index.html` forwarding, group
first-match reads, and proxy file download/`HEAD` against a static upstream.

```bash
NEXUS_COMPAT_BASE_URL=http://localhost:28090/ \
NEXUS_COMPAT_USERNAME=admin \
NEXUS_COMPAT_PASSWORD=Admin1234 \
KKREPO_COMPAT_BASE_URL=http://127.0.0.1:18090 \
mvn -pl compat-test -am \
  -DfailIfNoTests=false \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=RawRepositoryBlackBoxCompatibilityTest \
  test
```

Override repository names with `COMPAT_RAW_HOSTED_REPOSITORY`,
`COMPAT_RAW_PROXY_REPOSITORY`, and `COMPAT_RAW_GROUP_REPOSITORY`. Override the proxy upstream
with `COMPAT_RAW_REMOTE_URL` and `COMPAT_RAW_PROXY_PROBE_PATH`; defaults are
`https://raw.githubusercontent.com/github/gitignore/main` and `Java.gitignore`.

## Docker Registry V2 Compatibility

`scripts/docker-auth-pool-upstream.py` compares same-host bearer authentication against Nexus
and kkRepo using temporary proxy/group repositories. For both GET and HEAD, 25 concurrent misses
must return 404, followed by a cold manifest returning 200 with the expected digest and body.
The upstream sends non-empty 401 responses and synchronizes the first 20 challenges to exercise
the connection-pool boundary. The kkRepo comparison runs in the Docker client E2E suite.
Use `--concurrency 1` to establish the Nexus protocol baseline separately from the overload test:
Nexus 3.94.0 also returned some transient 502s at the synchronized 25-request boundary locally.
The kkRepo regression always requires all 25 misses and the following cold pull to succeed.

```bash
python3 compat-test/scripts/docker-auth-pool-upstream.py --nexus http://localhost:28090 --concurrency 1
KKREPO_COMPAT_AUTH=admin:12345678 python3 compat-test/scripts/docker-auth-pool-upstream.py \
  --kkrepo http://localhost:18090 --upstream-host 127.0.0.1
```

`scripts/docker-pagination-upstream.py` creates an isolated registry fixture and temporary
proxy/group repositories. It verifies tag pagination against Nexus and kkRepo, and additionally
checks kkRepo catalog pagination, encoded cursors, Link headers and the actual upstream query
separator. It runs in the Docker client E2E suite. The Nexus comparison covers tag listing;
catalog assertions run against kkRepo.

```bash
python3 compat-test/scripts/docker-pagination-upstream.py --nexus http://localhost:28090
KKREPO_COMPAT_AUTH=admin:12345678 python3 compat-test/scripts/docker-pagination-upstream.py \
  --kkrepo http://localhost:18090 --upstream-host 127.0.0.1
```

Use `--upstream-host host.docker.internal` when the target runs in Docker.

The Docker Registry V2 checks are disabled by default. They compare a Nexus Docker
connector with a kkrepo Docker connector and can optionally cover path-based routing,
proxy, group, and hosted write-policy repositories.

Minimal hosted connector check:

```bash
COMPAT_DOCKER_ENABLED=true \
DOCKER_NEXUS_COMPAT_BASE_URL=http://192.168.215.6:28091 \
DOCKER_NEXUS_PLUS_COMPAT_BASE_URL=http://127.0.0.1:18183 \
NEXUS_COMPAT_USERNAME=admin \
NEXUS_COMPAT_PASSWORD=Admin1234 \
KKREPO_COMPAT_USERNAME=admin \
KKREPO_COMPAT_PASSWORD=123456 \
mvn -pl compat-test -am \
  -DfailIfNoTests=false \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dcompat.docker.pathBased=false \
  -Dcompat.docker.writeEnabled=true \
  -Dtest=DockerRegistryBlackBoxCompatibilityTest \
  test
```

Extended Docker matrix:

```bash
COMPAT_DOCKER_ENABLED=true \
DOCKER_NEXUS_COMPAT_BASE_URL=http://192.168.215.6:28091 \
DOCKER_NEXUS_PLUS_COMPAT_BASE_URL=http://127.0.0.1:18183 \
DOCKER_NEXUS_PLUS_PATH_BASED_COMPAT_BASE_URL=http://127.0.0.1:18090 \
DOCKER_NEXUS_PROXY_COMPAT_BASE_URL=http://192.168.215.6:28092 \
DOCKER_NEXUS_PLUS_PROXY_COMPAT_BASE_URL=http://127.0.0.1:18181 \
DOCKER_NEXUS_GROUP_COMPAT_BASE_URL=http://192.168.215.6:28093 \
DOCKER_NEXUS_PLUS_GROUP_COMPAT_BASE_URL=http://127.0.0.1:18182 \
DOCKER_NEXUS_ALLOW_ONCE_COMPAT_BASE_URL=http://192.168.215.6:28094 \
DOCKER_NEXUS_PLUS_ALLOW_ONCE_COMPAT_BASE_URL=http://127.0.0.1:18184 \
DOCKER_NEXUS_DENY_COMPAT_BASE_URL=http://192.168.215.6:28095 \
DOCKER_NEXUS_PLUS_DENY_COMPAT_BASE_URL=http://127.0.0.1:18185 \
NEXUS_COMPAT_USERNAME=admin \
NEXUS_COMPAT_PASSWORD=Admin1234 \
KKREPO_COMPAT_USERNAME=admin \
KKREPO_COMPAT_PASSWORD=123456 \
mvn -pl compat-test -am \
  -DfailIfNoTests=false \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dcompat.docker.pathBased=false \
  -Dcompat.docker.writeEnabled=true \
  -Dcompat.docker.repository=kkrepo-docker-hosted \
  -Dcompat.docker.proxyImage=library/alpine \
  -Dcompat.docker.proxyReference=latest \
  -Dcompat.docker.groupImage=kkrepo-compat/upload-probe \
  -Dcompat.docker.groupReference=latest \
  -Dtest=DockerRegistryBlackBoxCompatibilityTest \
  test
```

Notes:

- Docker connector URLs should point at the registry connector port, not the Nexus UI/API port.
- Use `-Dcompat.docker.pathBased=false` when the base URLs are repository-specific connector ports.
- `DOCKER_NEXUS_PLUS_PATH_BASED_COMPAT_BASE_URL` should point at the shared kkrepo service port
  that serves `/v2/<repo>/<image>...`.
- Proxy/group/write-policy scenarios are skipped unless all endpoints for that scenario are set.

Real Docker client matrix:

```bash
scripts/docker-compat/client-compat.sh
```

By default the script checks the local dev Docker set: hosted `127.0.0.1:18180`,
proxy `127.0.0.1:18181`, and group `127.0.0.1:18182` with `admin/123456`.
Override registries and images
with `DOCKER_COMPAT_HOSTED_REGISTRY`, `DOCKER_COMPAT_PROXY_REGISTRY`,
`DOCKER_COMPAT_GROUP_REGISTRY`, `DOCKER_COMPAT_SOURCE_IMAGE`,
`DOCKER_COMPAT_PROXY_IMAGE`, and `DOCKER_COMPAT_HOSTED_IMAGE`. `oras` and
`skopeo` are optional in `auto` mode; set `DOCKER_COMPAT_RUN_ORAS=true` or
`DOCKER_COMPAT_RUN_SKOPEO=true` to require them.

OCI Distribution conformance check:

```bash
OCI_ROOT_URL=http://127.0.0.1:18180 \
OCI_NAMESPACE=kkrepo-conformance \
OCI_USERNAME=admin \
OCI_PASSWORD=123456 \
OCI_TEST_PULL=1 \
OCI_TEST_PUSH=1 \
OCI_TEST_CONTENT_DISCOVERY=1 \
OCI_TEST_CONTENT_MANAGEMENT=1 \
DOCKER_OCI_CONFORMANCE_USE_DOCKER=1 \
scripts/docker-compat/oci-conformance.sh
```

The wrapper uses a local `oci-conformance` binary when available, or the
`ghcr.io/opencontainers/distribution-spec/conformance:v1.1.1` image when Docker mode is enabled.
Docker mode uses the host network by default so the conformance container can
reach a registry bound to `127.0.0.1`; set `DOCKER_OCI_CONFORMANCE_NETWORK=default`
when a different Docker network layout is needed.
Reports are written under `target/oci-conformance/docker` by default.
GitHub Actions also includes a manual/label-gated `Docker OCI Conformance`
workflow. Add the `run-docker-oci-conformance` label to a PR, or start it with
`workflow_dispatch`, to build kkrepo, create a Docker hosted repository, refresh
the connector, and run the same wrapper.

Docker migration end-to-end check:

```bash
scripts/docker-compat/migration-e2e.sh
```

The migration script uses the local Nexus REST endpoint `http://localhost:28090/`,
pushes a fixture image to `docker-hosted`, starts repository-data metadata and
package migration for only that Docker repository, then pulls the image from the
kkrepo Docker connector `127.0.0.1:18183`.

When `GO_MIGRATION_ENABLED=true`, the same script also creates and publishes a native Go module in
the Nexus 3.94 `go-hosted` repository, requires a `FULL` datastore-backed migration plan, migrates
its assets, checks the module ZIP digest, and runs `go mod download` against both kkrepo replicas.
The migration workflow enables this fixture only for its Nexus 3.94 H2/PostgreSQL lanes because Go
hosted repositories were introduced in Nexus 3.93.

### Docker content selector pulls

Use isolated Nexus and kkRepo hosted connectors with anonymous access disabled. Push a single-platform
image as both `app:latest` and `team/app:latest` to each. Enable the Nexus Docker Bearer Token Realm.
Create the same local reader on both instances with only the [root image selector](../docs/en/repository-guides/docker-oci.md#allow-pulls-of-root-images-only)
and `read` on the hosted repository. Set `KKREPO_DEFAULT_AUTHENTICATED_ROLE_ID` to an empty value
to avoid additional repository-wide permissions. Supply the reader password through
`COMPAT_DOCKER_SELECTOR_PASSWORD` and run the following against the connector URLs.

```sh
COMPAT_DOCKER_ENABLED=true COMPAT_DOCKER_SELECTOR_IMAGE=app COMPAT_DOCKER_SELECTOR_USERNAME=reader \
DOCKER_NEXUS_COMPAT_BASE_URL=http://localhost:18082 DOCKER_NEXUS_PLUS_COMPAT_BASE_URL=http://localhost:18180 \
mvn -pl compat-test -am -Dtest=DockerRegistryBlackBoxCompatibilityTest#selectorReadAllowsRootImagePullOnly \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

Set `COMPAT_DOCKER_SELECTOR_TAG` to use a different tag. The test requests a separate bearer token
for each image, verifies the root manifest and config digests, and expects a 401 on the namespaced
manifest. It does not modify either registry.

### Docker catalog read authorization

`python3 compat-test/scripts/docker-catalog-auth.py --nexus http://localhost:28090 --kkrepo http://localhost:18090`
checks administrator, repository-specific read, wildcard read, Bearer and anonymous catalog access,
plus denial on another repository. kkRepo assertions also cover permission revocation on an issued
catalog token, invalid credentials with anonymous access enabled, and Docker JSON authentication
errors. It accounts for the optional default authenticated read role; anonymous checks always
verify strict repository isolation, revocation and disabling anonymous access. Credentials come from `NEXUS_COMPAT_AUTH` and `KKREPO_COMPAT_AUTH` (the existing local
compatibility defaults apply). Run only on isolated compatibility instances: the fixture temporarily
changes anonymous settings and enables the Nexus Docker Token Realm, restores both, and removes
its own repositories, users and roles. Nexus admin-port token URLs use the repository prefix,
matching that route's reverse-proxy layout. The check runs in Nexus compatibility and every
Docker client E2E database/runtime shard.
