# Nexus management REST mappings

Reference: Nexus Repository Community 3.97.0-13, its live `/service/rest/swagger.json` and
requests from `sonatype-nexus-community/sonatyperepo` 1.23.0 and 1.24.0. Paths below are relative to
`/service/rest/`. These are the public REST counterparts of the UI operations.

| Admin operation | REST contract | kkRepo owner |
| --- | --- | --- |
| Check availability before managing resources | Anonymous GET v1/status and v1/status/writable return empty 200. Authenticated GET v1/status/check returns an object and GET beta/status/check/cluster returns an array of node results | Application readiness and database |
| Repositories list and summary | GET v1/repositories and v1/repositories/{name} return lower-case type, format, absolute URL and attributes | Repository catalog |
| Edit settings | GET v1/repositorySettings and GET v1/repositories/{format}/{type}/{name} return configuration, including storage, proxy and ordered members | Repository management |
| New, edit, delete repository | POST v1/repositories/{format}/{type} returns 201, PUT on that path plus /{name} and DELETE v1/repositories/{name} return 204. Maven uses maven in the path and maven2 in the body | Repository management |
| Invalidate a proxy or group cache | POST v1/repositories/{name}/invalidate-cache returns 204. Group invalidation reaches its proxy members | Repository cache generations |
| Blob Stores list and detail | GET v1/blobstores returns an array. GET v1/blobstores/file/{name} returns path and softQuota, without a numeric ID. GET v1/blobstores/{name}/quota-status reports isViolation | Storage management |
| New, edit, delete blob store | POST v1/blobstores/file returns 204, POST s3 and azure return 201. PUT v1/blobstores/{type}/{name} and DELETE v1/blobstores/{name} return 204 | Storage management |
| Users, roles, privileges, selectors, realms, anonymous settings and routing rules | v1/security/* and v1/routing-rules | Existing security and routing rule controllers |

Use disposable instances only. Set NEXUS_COMPAT_BASE_URL, NEXUS_COMPAT_USERNAME, NEXUS_COMPAT_PASSWORD,
KKREPO_COMPAT_BASE_URL, KKREPO_COMPAT_USERNAME and KKREPO_COMPAT_PASSWORD. Run
`mvn -pl compat-test -am -Dtest=NexusManagementBlackBoxCompatibilityTest -Dcompat.management=true -Dsurefire.failIfNoSpecifiedTests=false test`.
Use `-Dcompat.management.referenceOnly=true` to collect the baseline first.

## Terraform migration check

Install Terraform on PATH. The fixture pins the upstream
[sonatyperepo provider](https://github.com/sonatype-nexus-community/terraform-provider-sonatyperepo/tree/v1.24.0)
to 1.23.0 by default. Select 1.24.0 with `COMPAT_PROVIDER_VERSION=1.24.0`. Use the same six environment variables as above with two distinct, disposable
admin targets. For offline runs, set `COMPAT_TERRAFORM_MIRROR` to an absolute Terraform
filesystem mirror directory. From the project root, run

```sh
COMPAT_WRITE_ENABLED=true python3 compat-test/scripts/terraform-management/run.py
```

The runner uses a random prefix and temporary local state. It creates a file store, Maven hosted and proxy
repositories, Docker and OCI proxies, a Raw proxy and group, a routing rule, a privilege, a role and a user on
each server. It imports each set into empty state, then runs a normal plan on kkRepo against
a copy of the Nexus state. Finally it updates the six repositories in place and destroys
both sets. All seven plans use `-detailed-exitcode` and must report zero changes. Fresh
imports omit write-only passwords and the explicit disabled firewall block on both targets.
The provider imports a disabled firewall as absent even against Nexus. A copied state retains
those fields and uses the original configuration. Only the original states are used for
apply and destroy. If interrupted, check both instances for the printed prefix.

Each import starts a separate provider process. Use an isolated test environment with a
sufficient login budget for repeated runs. To compare a restricted user's grants, account
for kkRepo's `KKREPO_DEFAULT_AUTHENTICATED_ROLE_ID` (defaults to `nx-anonymous`). Set it
to an empty value in the lab to compare only explicitly assigned roles.

## Scope

- The provider selects its client from the `Server` header on `GET /service/rest/v1/status/writable`.
  Preserve `Nexus/3.97.0-13 (KKREPO)` on this route through a reverse proxy. This denotes
  the compatibility dialect. Readiness and database writability are checked independently.
- Status details require the metrics permission. Cluster status lists recent shared Quartz
  heartbeats or the local instance when no heartbeat is available. It does not probe peers.
- Repository summaries use browse grants. Configuration and writes require the matching
  repository administration grants. A refresh with insufficient access can look like a
  missing resource. Check grants before acting on a proposed replacement.
- Common repository settings use kkRepo recipes. The standard remote fetcher accepts a per-repository timeout.
  Custom trust stores are rejected. Docker auth/path/index flags, Maven disposition
  and NuGet query settings are retained for configuration round trips. Protocol behavior
  still follows kkRepo's existing handlers.
- APT hosted `POST /service/rest/v1/repositories/apt/hosted` and `PUT` on the named resource
  accept `aptSigning.keypair` and an optional `aptSigning.passphrase` in the repository transaction.
  Typed reads return `apt.distribution` and a masked `aptSigning.keypair`. The proxy-only fields
  `flat` and `enforceDistribution` break strict decoding of hosted settings.
  `AptRepositoryBlackBoxCompatibilityTest` checks both servers with the same signing fixture,
  including upload and verification against the supplied public key.
- APT proxy accepts `aptSigning` on non-flat archives and switches to verified local publication.
  Alpine hosted, proxy and group accept `alpineSigning` with an RSA PKCS#8 key. An online re-signing
  proxy must also have trusted upstream keys configured through kkRepo. `AlpineRepositoryBlackBoxCompatibilityTest`
  compares key filenames, signed indexes and package downloads.
- Yum proxy and group accept `yumSigning` for detached signatures of `repodata/repomd.xml`.
  `NugetRubygemsYumRepositoryBlackBoxCompatibilityTest` verifies signed group metadata in release
  subdirectories. Hosted RPM uploads and package signatures are unchanged. For all signing blocks,
  typed settings reads mask the key and omit the passphrase. A masked or omitted key preserves the
  active key on update.
- File, S3 and Azure configurations use the existing storage backends. Secrets are write-only.
  Quotas report usage and do not block uploads. Remaining-space quotas require a file store.
  Check bucket connectivity separately from a configuration refresh.

## Hosted settings from issue 778

In Nexus Community 3.96.4 and 3.97.0, hosted POST and PUT accept templates with
`component.proprietaryComponents`, `replication.preemptivePullEnabled` and `firewall.mode`.
Tested formats include Raw, Git LFS, Go, Cargo, NuGet, R, Pub, Conan, RubyGems, Ansible Galaxy
and Yum. Only the boolean component marker is stored. The typed GET and `v1/repositorySettings`
return that marker, which defaults to `false` on creation and replacement. Ansible Galaxy
returns `component: null`. The two proxy-only blocks are ignored on hosted repositories.

Proxy and group writes still reject an enabled proprietary flag, preemptive pull or active
Firewall mode. These settings provide no Sonatype IQ integration, namespace conflict protection,
audit, quarantine or replication in kkRepo. The [migration guide](../docs/en/nexus-migration-guide.md#limits-of-nexus-repository-settings)
lists the field-level limits. `NexusManagementBlackBoxCompatibilityTest` checks the hosted
request and readback on both servers. The Terraform fixture sets `component.proprietary_components`
on Maven hosted and checks plan stability after import and state transfer.

## Proxy settings from issue 716

The reporter uses provider 1.23.0. The reference accepts `httpClient.connection.timeout` in
seconds, reads `cleanup.policyNames` from assigned policies and returns `firewall.mode`
as `DISABLED` without an IQ integration. The OCI endpoints use `oci`, `ociProxy` and
`cosign.enforcement`. Map OCI to kkRepo's Docker/OCI registry and retain the REST format
identity. Test a named Maven cleanup policy on each server before the proxy round trip.


Set `COMPAT_CLEANUP_POLICY` to an existing paused Maven policy on both disposable instances
to exercise the reporter's policy assignment. Give the kkRepo policy a permanent test target
so the fixture can detach before destruction. Keep real cleanup schedules out of the test.
Changing assignments requires the same administrator grant as the cleanup UI, increments the
policy revision and pauses scheduled deletion. An empty list removes assignments. A policy
must retain at least one target. An unknown or incompatible name rejects the transaction.

The OCI REST alias uses Docker repository permissions. Cosign enforcement and active Sonatype
Firewall modes require functionality outside this adapter. Formats without a kkRepo recipe
(such as CocoaPods and p2) return 501 on typed reads to prevent an accidental recreate.

Set `COMPAT_PROXY_MATRIX=true` to add 18 unsigned proxy formats. Together with the main
fixture this covers 22 proxy formats and 29 resources on each instance. The examples use
blocked upstreams for these additional repositories. The checks cover configuration and Terraform state. The Alpine proxy signing key is outside the fixture.

A manual invalidation bumps shared cache tokens before commit. A group also invalidates
its proxy and nested group members. Each affected repository advances once, even if
several paths lead to the same proxy. Other groups containing that proxy refresh their
own tokens without invalidating unrelated members. The writer evicts local tokens after
commit. Other replicas refresh within the configured watermark and repository-token TTLs.
Each proxy captures the token before fetching from its upstream, so a delayed 404 keeps
its old generation. Negative entries and Raw assets check the token even with a long
or unlimited content TTL. A conditional 304 updates verification on the asset, keeping the
token separate from reusable blobs.
