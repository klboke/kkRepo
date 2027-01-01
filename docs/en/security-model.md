# Security Model

See [Routing Rules](routing-rules.md) for proxy path restrictions.

See [Minimum Release Age](minimum-release-age.md) for quarantining recently published versions on proxy repositories.

This document explains the current kkrepo security model: authentication, authorization, secrets, audit logs, and operational boundaries.

See [Content Selectors](content-selectors.md) for path expressions, the management UI, preview limits, and additive grant behavior.

For vulnerability reporting, use [SECURITY.md](../../SECURITY.md).

## Goals

kkrepo security aims to:

- Preserve Nexus-like users, roles, privileges, repository permissions, and common client behavior.
- Support local users, LDAP, OIDC, API keys, and sessions.
- Keep security state in the shared MySQL/PostgreSQL database so multi-replica deployments behave consistently.
- Encrypt reusable credentials and user-facing API-key payloads at rest.
- Record security-sensitive administrative actions in audit logs.

## Authentication Sources

Supported authentication sources include:

| Source | Purpose |
| --- | --- |
| Local users | Built-in users stored in the shared database with password hashes |
| LDAP realm | External directory authentication and optional group-to-role mapping |
| OIDC realm | Bearer/auth-code based identity integration using issuer/JWKS/client/scope/claim settings |
| API keys and protocol tokens | Client and CI authentication for repository protocols |
| HTTP session | Browser UI sessions stored through Spring Session JDBC |
| Anonymous subject | Optional unauthenticated read subject when explicitly enabled |

Authentication order and exact behavior depend on the request type. Protocol clients commonly use Basic auth, API keys, or protocol-native token flows. Browser users use sessions after login.

API keys, CLI user tokens and Docker/Conan bearer tokens of LDAP and OIDC users carry the external groups the provider verified at the user's last sign-in. Each use resolves those groups through the provider's current role mappings and same-name setting, so these credentials grant the same repository access as the user's browser session, and a changed mapping applies to them too (API key and user token lookups are cached on each node for up to a minute). A group removed in the directory or IdP stops granting access after the user's next sign-in through that provider. Password logins are served from the Basic credential cache for up to `kkrepo.cache.basic-auth.ttl-seconds`, so LDAP picks up the change on the first login after that, or immediately on a browser sign-in.

kkRepo does not see an account being disabled in the directory or IdP. Such a user never signs in again, so their API keys, user tokens and Docker/Conan bearer tokens keep the groups from their last sign-in. Deleting their API keys and user token revokes those keys and the bearer tokens issued from them, but a bearer token issued directly from an LDAP password or OIDC sign-in has no key behind it and stays valid until it expires while the kkRepo account is active. For full offboarding, disable or delete the user in kkRepo: that stops all of their keys, user tokens and issued bearer tokens at once.

## Shared Database State

Security state is stored in the selected MySQL or PostgreSQL database:

- `security_user`
- `security_role`
- `security_privilege`
- role inheritance and role membership tables
- `security_realm`
- `security_anonymous_config`
- `api_key`
- `auth_ticket`
- `SPRING_SESSION`
- `security_audit_log`

This lets multiple replicas share sessions, authentication tickets, user state, and permission changes.

Database selection does not change authorization semantics. See [Database Backends](database-backends.md).

## Authorization Model

kkrepo uses Nexus-style privileges. Repository privileges include:

- `browse`
- `read`
- `add`
- `edit`
- `delete`

Repository permission checks include repository name, repository format, path/content selector information where applicable, and action. The action is
defined by the protocol route and repository operation. It is not a universal
"asset does not exist means `add`, asset exists means `edit`" classifier.

For the Nexus-compatible repository entrypoints, the baseline mapping is:

| Operation | Required permission |
| --- | --- |
| List repository or browse metadata | `browse` |
| Download artifact content | `read` |
| Generic repository `GET` or `HEAD` | `read` |
| Generic repository `POST`, `PATCH`, or `MKCOL` | `add` |
| Generic repository `PUT` | `edit` |
| Generic repository `DELETE` | `delete` |
| Nexus Components API `POST /service/rest/v1/components` | repository `edit`; for Raw and Maven, `edit` on every destination path (see below) |
| Nexus Assets API under `/service/rest/v1/assets` | `browse` for the list, `read` for one asset, `delete` for the deletion |
| Manage repository configuration | repository administration privilege |
| Manage users, roles, realms, blob stores | application/security/blob-store privileges |

The generic `PUT -> edit` mapping also applies when the target path is new.
This matches Nexus client-visible behavior; changing it to an existence lookup
would make ordinary Maven, Raw, Helm, Yum, and similar PUT clients
incompatible. Protocol-specific publish routes may intentionally use different
actions. For example, Cargo, Pub, Swift, and Ansible Galaxy collection publish
flows use `add`, while
Terraform distinguishes a new module/provider coordinate or platform from a
redeployment, and Docker push scopes may combine `add` and `edit` for different
parts of the push. Conda package `PUT` resolves the canonical package path and
requires `add` for a new package or `edit` for an existing package; generated
channel metadata paths are not package publication endpoints. Ansible collection
versions remain immutable regardless of `edit`, and a durable import task is
readable only by its requester or an administrator who still has access to the
target repository.

Repository permissions and hosted write policy are separate checks. Having
`edit` permission does not override a repository write policy such as
`ALLOW_ONCE` or `DENY`; the protocol service still applies its duplicate and
overwrite rules after authorization. For Raw and Maven Components API uploads, kkrepo computes each
destination (Raw: `raw.directory` plus the asset filename; Maven: the path of each uploaded
asset's coordinates) and checks `edit` on every destination before writing, so path-scoped
content selectors apply as they do to `PUT`; if any destination is denied, the request returns `400` (`Not authorized for
requested path ...`) and nothing is written, as in Nexus. Content selectors continue to restrict
the requested path, but asset existence must not be used as a generic
replacement for the protocol-specific permission mapping above.

When adding or changing a protocol route, document its action mapping in the
format design document and validate it against a real Nexus reference instance.

Use least-privilege roles for CI users. Avoid granting broad `*` privileges to automation unless the automation is truly administrative.

## Anonymous Access

Anonymous read is persisted in the shared database and disabled by default for new installations. During initial administrator setup, choose whether unauthenticated users may browse and download repository content.

After setup, manage anonymous access through **Security > Anonymous** in the administration UI or the security REST APIs. There is no application property that overrides the persisted setting. Enable anonymous access only when public read behavior is intentional, and review which repositories are readable before exposing the service externally.

When anonymous access is enabled, a repository request that carries no credentials is evaluated as the configured anonymous user. The same repository, format, path and action checks apply as for an authenticated user, so the anonymous user's roles decide every action, not only reads:

- The built-in `nx-anonymous` role grants only `browse`, `read`, search and health-check privileges, so anonymous requests stay read-only by default.
- To accept credential-free publishing on one hosted repository, grant the anonymous user that repository's privileges only, for example `nx-repository-view-maven2-maven-snapshots-edit`. Generic `PUT` and the Components API require `edit`, so `add` alone is not enough for Maven or Raw deploys. Other repositories remain read-only.
- Deletion requires the separate `delete` privilege.
- Repository write policies such as `ALLOW_ONCE` and `DENY` still apply after authorization.
- If the anonymous user lacks permission for a repository content request such as `PUT /repository/...`, kkrepo returns `401` with the format's authentication challenge so the client can retry with credentials. For Raw or Maven uploads through `POST /service/rest/v1/components`, if any uploaded file's destination is outside the user's `edit` permissions, kkrepo returns `400` before writing any files.
- Explicit credentials that fail authentication never fall back to the anonymous user.
- Credential-free `POST /service/rest/v1/components` uploads are authorized the same way. Browsers can send such multipart requests cross-site, so grant anonymous write privileges only on trusted networks.
- Format-specific authentication flows keep their protocol requirements: npm, Swift and Conan login or token routes, the Docker token flow, and Git LFS and OHPM uploads, which still require credentials.

Prefer named, least-privilege CI credentials for publishing. Use anonymous write privileges only where unauthenticated deploys are intentional, for example while migrating clients that relied on the same Nexus configuration.

### Restrict anonymous access by source

Under **Security > Anonymous**, enter up to 256 entries in **Allowed IPs and CIDRs**, one IPv4 or IPv6 address or CIDR per line. For example, the following list allows one build host and two networks to use the anonymous account.

```text
192.0.2.10
198.51.100.0/24
2001:db8:42::/48
```

An empty list allows all sources when anonymous access is enabled. Upgrades keep this default. Disabling anonymous access retains the list. Clients outside the list can still use valid credentials. Matching clients inherit only the anonymous account’s permissions, including any granted write access. To expose only `docker-proxy`, assign a role scoped to the required privileges on that repository and remove broader grants. Docker checks the source both when issuing an anonymous token and when accepting it on subsequent requests.

Direct connections use the peer address. Behind a reverse proxy, set `KKREPO_TRUSTED_PROXIES` on each replica to the actual proxy addresses or networks and ensure the proxies set `X-Forwarded-For` correctly. kkRepo walks the chain from right to left and uses the first untrusted address. With a nonempty list, a trusted proxy must supply a verifiable client address for anonymous access. Clients behind NAT may share one source address.

`GET /internal/security/anonymous` returns the `allowedSources` array. When saving with `PUT /internal/security/anonymous/account`, omit the field or send `null` to preserve the list. Send `[]` to clear it. The Nexus-compatible `/service/rest/v1/security/anonymous` endpoint keeps its original fields and preserves the list on updates.

The shared database stores the source list with the anonymous account settings. By default, each replica compiles the list in memory when it loads the security catalog. Anonymous requests and Docker anonymous tokens use the same source rules. Token checks still verify the current account status, identity and roles.

The writer refreshes its catalog after commit. Existing catalog notifications and periodic refresh propagate changes to other replicas, which can briefly use the previous policy. If you disable the security catalog cache, each request reads and parses the configuration from the database. Upgrade every replica before enabling a restriction because older versions do not enforce it.

## API Keys And Tokens

kkrepo stores API-key compatibility data in the shared database. Raw user-facing tokens are protected as encrypted payloads, and lookup uses hashed material rather than plaintext tokens.

Operational guidance:

- Prefer API keys or CI tokens over shared passwords.
- Rotate tokens when users change roles or leave the organization.
- Do not log tokens.
- Do not paste tokens in public issues.
- Reissue tokens if the API-key payload secret is lost or intentionally rotated.

The custom API-key header is:

```text
X-Nexus-Plus-Token
```

Protocol-specific clients should keep using their native auth mechanisms and matching token domains. Current protocol-token domains include `NpmToken`, `CargoToken`, `PubToken`, `NuGetApiKey`, and `RubyGemsApiKey` where the corresponding client protocol uses tokens or API keys; Cargo, Pub, and RubyGems clients send their registry/API key token through the `Authorization` header. Private Composer repositories should normally use HTTP Basic through `COMPOSER_AUTH`/`auth.json`; Composer or CI callers that explicitly send bearer or custom API-key headers can use `GenericToken`. Terraform CLI can use a `GenericToken` embedded only in the configured `modules.v1`/`providers.v1` service URL; generated archive/checksum/signature URLs preserve that credential segment, while logs, metrics, and uploaded CI diagnostics must redact it. Ansible Galaxy clients may send a `GenericToken` through the current ansible-core Bearer scheme or the Ansible 2.9 Token scheme. On Ansible routes only, kkrepo also accepts Nexus-compatible Base64 `username:password`; it is password transport rather than encryption and should not be logged or preferred over a scoped token. An explicit invalid Ansible credential must return `401` instead of falling back to anonymous access. Private Conda channels normally use HTTP Basic credentials from `.netrc`; callers that explicitly send bearer or the custom API-key header can use `GenericToken`. Do not embed reusable secrets in `.condarc`. `GenericToken` is not a universal replacement for every package client token format.

### OHPM tokens and public keys

Use **Security → Keys & Tokens → API Tokens** to issue a GenericToken for ordinary OHPM publication and installation. OHPM sends it as raw `Authorization`, without the Bearer prefix. Effective access comes from the owner's roles and repository permissions; stored API key `scopes` values are not currently enforced as token-level restrictions.

**OHPM Public Keys** registers a public key against an existing user for optional signed login. It is disabled by default at the server level; registration does not grant repository permissions or sign repository metadata/packages. New UI registrations are enabled immediately, while rotation preserves the existing enabled state. Private keys remain with the publisher. Use a dedicated account with limited repository grants for CI. See the [OHPM usage guide](repository-guides/ohpm.md) and [signed-login configuration](dev/ohpm-login.md).

## Encryption Secrets

Two stable deployment secrets are required outside dev/test-style usage:

```bash
KKREPO_CREDENTIAL_SECRET=<strong-random-string>
KKREPO_API_KEY_PAYLOAD_SECRET=<strong-random-string>
```

`KKREPO_CREDENTIAL_SECRET` protects reusable credentials, including:

- Blob-store S3/OSS keys.
- LDAP bind passwords.
- OIDC client secrets.

`KKREPO_API_KEY_PAYLOAD_SECRET` protects user-facing API-key payloads.

Losing these secrets can make existing encrypted data unreadable. Changing them without a migration/re-encryption process can break blob-store credentials, realm credentials, and API keys.

## LDAP

LDAP realm configuration can include:

- LDAP URL/protocol/host/port.
- Bind DN and bind password.
- User base DN and user search filter.
- Group base DN and group search filter.
- Whether LDAP groups are treated as roles.

Test bind, user mapping, and group mapping before enabling LDAP for production users. Store LDAP bind credentials through the normal encrypted realm settings rather than plaintext files.

## OIDC

OIDC configuration can include:

- Issuer.
- JWKS URI.
- Client ID and client secret.
- Authorization and token endpoints.
- Redirect URI.
- Scope.
- Claim mapping.

Use HTTPS endpoints and validate that issuer, audience/client, and JWKS settings match your identity provider. Treat OIDC client secrets as production credentials.

## Sessions And CSRF

Browser sessions use Spring Session JDBC and are shared across replicas.

Production recommendations:

```bash
KKREPO_SESSION_STORE_TYPE=jdbc
KKREPO_SESSION_COOKIE_SECURE=true
KKREPO_CSRF_COOKIE_SECURE=true
KKREPO_HSTS_ENABLED=true
```

Set secure cookies only behind HTTPS. Make sure reverse proxies pass cookies and forwarded headers correctly.

## Rate Limits

Login and bootstrap flows have rate-limit settings:

```bash
KKREPO_LOGIN_RATE_LIMIT_PER_MINUTE=20
KKREPO_BOOTSTRAP_RATE_LIMIT_PER_MINUTE=5
```

These limits reduce accidental or basic abusive traffic. They do not replace network-level rate limiting, WAF policy, or identity-provider controls.

## Outbound Request Policy

Proxy repositories fetch upstream content. By default, private-address outbound access is disabled:

```bash
KKREPO_OUTBOUND_ALLOW_PRIVATE_ADDRESSES=false
KKREPO_OUTBOUND_ALLOWED_HOSTS=
```

Only allow internal upstream hosts when required. This helps reduce SSRF-style risk from misconfigured proxy repositories.

**Admin → System → Proxy Settings** configures an optional shared HTTP or SOCKS5 proxy
for upstream requests from proxy repositories. A repository may use system settings, use its own
proxy, or connect directly. Without a saved mode, an existing repository keeps its current route:
a configured repository proxy is used and an unconfigured repository connects directly.

The Nexus-compatible API has no outbound mode field. A new proxy repository created through
that API inherits the system proxy if it is enabled at creation time. A later Nexus update
preserves the saved route. With the internal API, omitting the mode and repository proxy
keeps a new repository direct. This also supports the standalone `*` redirect option.

Each replica can cache the ordered membership of a group without saving system proxy credentials.
When a repository or group inherits the system proxy, one database read supplies the current
settings for all inheriting members in that resolution. The next resolution sees changes to
the proxy, bypass hosts or credentials without waiting for the repository cache to expire.

The repository usage panel shows which repositories inherit the system proxy. Review the route
preview before switching repositories in bulk. A bypass entry matches an exact hostname or
subdomains such as `*.example.com`; it applies only to repositories using system settings and is
checked at each redirect. Switching modes preserves the repository's saved proxy credentials.

Direct outbound requests are resolved locally and pinned to policy-approved IP addresses. When a
repository uses an HTTP or SOCKS5 outbound proxy, the upstream hostname is instead sent to
that proxy for resolution so proxy DNS rules and hostname-based routing remain effective. Treat the
configured proxy as a trusted egress boundary: by default kkrepo still rejects explicit private IP
targets and local-only names, but it cannot inspect the IP address returned by DNS inside the proxy.
The proxy should deny loopback, private-network, link-local, and cloud-metadata destinations unless
that access is intentionally required.

### HTTP/2 for upstream downloads

Repository reads default to HTTP/1.1. Set `kkrepo.proxy.remote-http-version=HTTP_2`
or `KKREPO_PROXY_REMOTE_HTTP_VERSION=HTTP_2` on each replica and restart it to enable
[ALPN negotiation](https://www.rfc-editor.org/rfc/rfc9113.html#section-3.2) for direct HTTPS
GET and HEAD requests, including Docker registry reads. Upstreams that do not select HTTP/2
continue over HTTP/1.1. This option was previously ignored.

Each redirect goes through the outbound policy again. The connection uses the approved IP
while TLS and the request authority use the original hostname. Certificate checks and
[custom CA certificates](outbound-tls.md) still apply. Plain HTTP, HTTP and SOCKS proxy
tunnels, NTLM and requests with a body keep using HTTP/1.1. The setting does not change
the protocol between clients and kkRepo.

## Audit Logs

Security-sensitive actions should be recorded in `security_audit_log`, including administrative changes such as user, role, privilege, realm, and token operations.

Operational guidance:

- Keep audit logs long enough for your compliance and incident response needs.
- Export or scrape audit data if central retention is required.
- Do not rely on application logs alone for security history.

## Reverse Proxy Boundary

The reverse proxy must:

- Terminate HTTPS or pass through TLS according to your deployment model.
- Preserve `Authorization` headers.
- Preserve cookies for browser sessions.
- Set `X-Forwarded-*` headers consistently.
- Restrict management endpoints to trusted networks.
- Apply body-size and timeout settings suitable for artifact traffic.

Incorrect proxy settings can cause false authentication failures, broken redirects, or insecure cookies.

## Security Reporting

Use public issues for ordinary bugs, compatibility differences, and documentation problems.

Report privately if the issue could cause:

- Authentication bypass.
- Authorization bypass.
- Token, credential, or cookie exposure.
- Repository-content disclosure.
- Privilege escalation.
- Remote code execution.
- Migration data leakage.

See [SECURITY.md](../../SECURITY.md).

## NuGet upstream NTLM authentication

Reference: [Microsoft NTLM connection-oriented flow](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-nlmp/1fbf5c3b-04c1-4591-a4be-9dc232c4744b).

NuGet proxy repositories can authenticate to NTLM upstreams, including on-premises feeds that require Windows credentials. In Admin → Repositories, choose **NTLM** under **Upstream authentication**, enter the remote username/password, and optionally provide the **NTLM domain** and **NTLM workstation**. A `DOMAIN\username` username is accepted; an explicitly supplied domain takes precedence. Clear any saved Bearer token before selecting NTLM.

The equivalent `/internal/repositories` proxy settings are:

```json
{
  "remoteAuthenticationType": "ntlm",
  "remoteUsername": "service-user",
  "remotePassword": "<password>",
  "remoteNtlmDomain": "DOMAIN",
  "remoteNtlmHost": "KKREPO"
}
```

The default `auto` mode preserves existing Basic/Bearer behavior. NTLM is explicitly selected and responds to an upstream NTLM challenge; it does not send a preemptive Basic password or fall back to Basic. This adds upstream NTLM authentication for NuGet proxy repositories, not Kerberos/SPNEGO or Windows login to kkRepo. Private upstream hosts still require the outbound allowlist described above. Availability of NTLM does not imply that every Azure DevOps-specific NuGet API behavior has been verified.

Passwords use the existing encrypted `remotePassword` storage and redacted API responses. Nexus NuGet migration preserves NTLM type/domain/workstation when exported, and existing missing/masked-password checks still require the operator to re-enter unavailable secrets. Authenticated connections are isolated by repository, origin, outbound proxy and credential fingerprint. Each replica builds a disposable local pool from database-backed configuration; credential changes select a new pool, local update/delete evicts the old pool, and idle pools expire after `kkrepo.outbound-proxy.idle-ttl-ms`. Same-origin redirects retain authentication; cross-origin redirects require the usual allowlist and never carry NTLM credentials.

NuGet service-index discovery does not delegate repository credentials to other origins. Discovered resources use the same origin check as other outbound requests; neither the private-host allowlist nor `allowedRedirectHosts` authorizes sharing Basic/Bearer/NTLM credentials. For an authenticated resource advertised under a canonical hostname, configure that origin as the upstream when it also serves the service index. Feeds requiring shared credentials across multiple origins need a separately configured credential-delegation feature, which is not currently supported.

NuGet group package and registration links, including links without a query, carry an authenticated routing proof bound to the entry group, source member, package path, exact query and discovered resource. Every replica verifies it with the existing deployment credential secret; ordinary repository authorization still applies, and membership is checked against the current group configuration. Client queries cannot override resource-owned parameters. When hiding resource credentials would change a link's original query order or encoding, an authenticated encrypted envelope preserves the exact query. It is bound to the proxy repository, configured feed, discovered resource and client path/query, and any replica can restore it without local session state. Failed signed download requests are excluded from the canonical negative cache.

The current Apache HttpClient dependency retains NTLM as a deprecated, opt-in scheme. The transport registers it explicitly for NTLM requests without changing the default authentication registry. Keep the NTLMv2 handshake tests when upgrading HttpClient. Reference comparison: `python3 compat-test/scripts/ntlm-upstream.py --nexus http://localhost:28090 --kkrepo http://localhost:18090` against disposable instances, with `--upstream-host` set to a hostname/IP reachable from both servers. Add `--dotnet` to verify a real .NET 8 restore using isolated package caches. The fixture verifies the NTLMv2 password proof, GET/HEAD results and exact package bytes, and removes its repositories and temporary Nexus SSRF exception.

## Scan activity ordering

Admin → Security Scanning → Tasks / Overview (scan runs) defaults to newest first by the actual completion time. Click the **Finished** (tasks) or **Completed** (runs) column header to toggle ascending/descending order; the arrow shows the current direction, matching the repository list. Tasks also display their finished timestamp. Unfinished tasks appear last in either direction; IDs break timestamp ties in the selected direction. Search and repository visibility are applied before pagination.

The management API supports the same ordering:

- `GET /internal/security/scanning/tasks?sort=finished_at&direction=desc&limit=25` (optionally add `status=FAILED`, `repositoryId`, or `q`).
- `GET /internal/security/scanning/runs?sort=completed_at&direction=asc&limit=25` (optionally add `repositoryId` or `q`).

Completion sorting defaults to `direction=desc` when direction is omitted. Pass the response's opaque `nextCursor` as `cursor` for the next page, keeping the same sort, direction, and filters; a null cursor means the end. Start a new page sequence after changing filters or ordering. Completion sorting does not use `after`/`nextAfter`. Omitting `sort` (or using `sort=id&direction=asc`) preserves the existing ascending ID API and `after`/`nextAfter` pagination for older clients. Unsupported sort fields, directions, malformed/mismatched cursors, and timestamps outside the JDBC connection's supported range return HTTP 400.

The cursor carries the completion timestamp and ID, so any replica can continue the page without looking up the previous boundary row. Pages reflect live data rather than a frozen snapshot: retries, newly completed tasks, or retention deletions can change the list while browsing. Refresh from the first page for the latest activity.

Completion pages use timestamp/ID indexes added by migration V55, with status-leading variants for filtered task lists (including repository-scoped lists). Tasks read completed and unfinished ranges separately, with at most the remaining page size fetched from each range; the server reads both in one read-only transaction. This avoids a history-wide null-rank sort while keeping unfinished tasks last. MySQL builds the indexes online; PostgreSQL builds them concurrently. The migrations support retry after interruption.

### Proxy redirect host patterns

`proxy.allowedRedirectHosts` accepts exact hosts and leading `*.` patterns, for example
`["*.quay.io", "quay.io"]`. `*.quay.io` matches `cdn01.quay.io` and deeper subdomains,
but not `quay.io`, `evilquay.io`, or `quay.io.example.com`. Exact entries keep their existing
behavior. Rules are case-insensitive, trailing dots are normalized, and IDNs are stored as ASCII.
Partial wildcards, single-label wildcard suffixes, IP wildcard patterns, schemes,
ports and paths are rejected. There are at most 64 rules per repository.

These database-backed rules are applied by every replica to both ordinary proxy and Docker
redirects. They do not allow private addresses or forward Basic/Bearer/NTLM credentials across
origins: the outbound address policy and DNS pinning still apply to every hop.


A standalone `*` in `proxy.allowedRedirectHosts` opts into arbitrary public HTTPS content GET/HEAD
destinations. Removing it restores the retained exact/domain rules. POST, authentication and token
exchanges retain strict rules. Independent public-address validation, DNS pinning, TLS verification,
downgrade rejection, credential/cookie isolation and redirect limits remain enforced. DNS-resolving
outbound proxies cannot be combined with this option. See
[public HTTPS content redirects](design/public-https-redirect-policy.md).
