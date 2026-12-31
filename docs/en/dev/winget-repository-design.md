# WinGet Repository Design Notes

[中文版](../../zh/dev/winget-repository-design.md) · [Development guide](../development-guide.md)

**This document proposes a design for review before implementation.** The goal is for Windows users to add a kkRepo source with
`winget source add --type Microsoft.Rest`, search for applications, select a version and let WinGet download and install it from the manifest.
The interfaces, data model and tests below describe planned work.

## 1. Protocol baseline and scope

| Reference | Role |
| --- | --- |
| Microsoft's [WinGet REST OpenAPI 1.10.0][schema] | Defines paths, headers, query parameters, JSON fields and status codes. The initial target is this contract only |
| [REST Source 1.10.1][functions], its [data store][store] and [publishing tool][publish] | Establish how the reference service queries, publishes and updates packages. 1.10.1 is a service release |
| [WinGet CLI v1.30.320][client] | Client source shows how it negotiates versions, issues requests and validates manifests. The client and REST contract have independent versions |
| [Sonatype formats][formats] and [repository types][types] | Guide repository layout, roles and member order. Microsoft defines the WinGet protocol |

A check of `GET /service/rest/swagger.json` on Nexus Repository Community `3.94.0-12` found no WinGet repository management paths in that release.
Use Microsoft's REST source as the black-box reference for WinGet. Repository policies and capacity limits below are kkRepo design choices.

| Recipe | Use | Ownership |
| --- | --- | --- |
| `winget-hosted` | Publish and maintain an organization's own manifests | kkRepo stores validated versions, installers, locales and search fields |
| `winget-proxy` | Read another compatible REST source | The upstream owns the manifests. kkRepo caches eligible responses under repository policy |
| `winget-group` | Search multiple sources through a read-only endpoint | The group references ordered members and stores only the state needed for queries |

**Manifests and installers.** WinGet downloads an installer from `InstallerUrl` and verifies `InstallerSha256`. Publishers can attach files to a WinGet version or keep them on their original site. Caching the manifest alone cannot guarantee offline installation. The server never executes installers.

This design covers [Microsoft.Rest][source]. Pre-indexed sources, community YAML synchronization and Microsoft Store commerce and licensing are outside its scope.

## 2. Client requests and version negotiation

The Windows acceptance scenario uses an anonymously readable source with a trusted HTTPS certificate and a downloadable `Contoso.Tool` fixture.

```powershell
winget source add --name kk-winget --arg https://repo.example.com/repository/winget-group --type Microsoft.Rest
winget search --source kk-winget Contoso
winget show --source kk-winget --id Contoso.Tool --exact --versions
winget download --source kk-winget --id Contoso.Tool --exact --version 1.2.3
```

The client appends [protocol paths][constants] to the source argument. All paths below are relative to `/repository/{repo}`.
The first request in the example is `GET /repository/winget-group/information`.
If an upstream serves its endpoints under `/api`, the administrator includes that prefix in the configured remote URL.

1. **Discover the source.** `GET /information` returns an object in `Data`. As described by `SourceAuthentication`, clients can discover authentication requirements before signing in.
   An enabled source exposes only the contract and capabilities needed for discovery. It omits members, package names, upstream URLs and credentials.
   Persist a unique `SourceIdentifier` per repository. Keep it stable across replicas and allocate a new one if a repository is recreated under the same name.
2. **Choose the contract.** The [client][client] matches `ServerSupportedVersions` by major and minor version, selects the highest common version and sends it in the `Version` header.
   Follow the [reference header processor][header] when the header is absent or there is no common version. Default to the highest server version in the first case and return 400 in the second.
   Advertise a contract only after compatibility tests pass.
3. **Search or resolve an ID.** General searches call `POST /manifestSearch`. An exact ID lookup can [go straight to the manifest][rest] and must work without an earlier search.
4. **Select an installer.** The client uses version, platform, architecture, region and installation scope. Preserve the fields needed for selection and verification.

This example uses an anonymous source. In this discovery example, `UnsupportedPackageMatchFields` identifies unsupported search fields
and `UnsupportedQueryParameters` identifies unsupported manifest selectors. Set `RequiredPackageMatchFields` or `RequiredQueryParameters` only when the client must supply those fields.

```json
{
  "Data": {
    "SourceIdentifier": "kkrepo-33b99532-7d03-4d66-8bc0-82bc27eea246",
    "ServerSupportedVersions": ["1.10.0"],
    "Authentication": {"AuthenticationType": "none"},
    "UnsupportedQueryParameters": ["Channel"],
    "UnsupportedPackageMatchFields": ["Market", "NormalizedPackageNameAndPublisher"]
  }
}
```

### Endpoints and responses

The following table gives the initial [OpenAPI][schema] targets and maps them to kkRepo actions. Proxy and group expose the first three operations only.

| Request | Permission | Contract response |
| --- | --- | --- |
| `GET /information` | Public discovery | 200 source information, 404 unknown source |
| `POST /manifestSearch` | `READ` | 200 array of summaries, 204 no results, 400 invalid search |
| `GET /packageManifests/{PackageIdentifier}` | `READ` | 200 one combined manifest, 404 no match |
| `POST /packageManifests` | `ADD` | 201 created, 401 unauthenticated, 409 conflict |
| `PUT /packageManifests/{PackageIdentifier}` | `EDIT` | 201 updated, 401 unauthenticated, 409 conflict |
| `DELETE /packageManifests/{PackageIdentifier}` | `DELETE` | 204 deleted, 401 unauthenticated, 404 no match |

Successful JSON responses wrap the payload in `Data`. A 204 has no body. OpenAPI errors are arrays of objects with an integer `ErrorCode` and a string `ErrorMessage`.
Return 405 with `Allow` for an invalid method on a known path, 400 for invalid JSON or fields, 413 for an oversized request and 415 for an unsupported media type.

### Differences to verify before implementation

| Scenario | Difference between official sources | Acceptance rule |
| --- | --- | --- |
| Manifest writes | OpenAPI lists 201 for POST and PUT. The [reference functions][functions] use a [response class][result] that defaults to 200 | Target the documented codes. Compare status and read-back data separately, preserving differences between 2xx responses |
| Missing manifest | OpenAPI lists 404. The [reference functions][functions] return 204 for zero records. The [client][rest] specifically recognizes JSON 404 responses with `code` and `message` as empty results | Run the client against the specified error array, the reference 204 and the client-recognized 404. If the specified 404 makes an ordinary miss look like a source failure, adopt the Microsoft implementation's 204 and document the difference. Proxy recognizes both definitive absence cases |
| Channel | OpenAPI defines `Channel` and notes that the client does not support it. [Client validation][validation] reports a nonempty channel as an error | Declare the selector unsupported initially. Reject nonempty channels and channel queries. Never silently merge versions by dropping a channel |
| Source authentication | OpenAPI defines `none` and `microsoftEntraId` | Default to `none`. Configured private sources validate bearer tokens through the existing OIDC realm |

## 3. Search and manifests

### Search

The [client serializer][serializer] writes the search term as `KeyWord`. Follow the [search model][search] and evaluate
`(Query OR Inclusions[0] OR …) AND Filters[0] AND …`. When both Query and Inclusions are absent, start with all visible packages.
`FetchAllManifests` can still return multiple pages. This example matches a general query field starting with Contoso and requires the cli tag.

```json
{
  "Query": {"KeyWord": "Contoso", "MatchType": "StartsWith"},
  "Filters": [{"PackageMatchField": "Tag", "RequestMatch": {"KeyWord": "cli", "MatchType": "CaseInsensitive"}}],
  "MaximumResults": 20
}
```

```json
{
  "Data": [{
    "PackageIdentifier": "Contoso.Tool",
    "PackageName": "Contoso Tool",
    "Publisher": "Contoso",
    "Versions": [{"PackageVersion": "1.2.3"}]
  }]
}
```

- The [reference implementation][store] searches ID, name, publisher, moniker, commands, tags, package family names, product codes and upgrade codes.
  Initial field matches cover `PackageIdentifier`, `PackageName`, `Moniker`, `Command`, `Tag`, `PackageFamilyName`, `ProductCode`, `UpgradeCode` and `HasInstallerType`.
- Follow the [reference predicates][predicate] for case-sensitive `Exact` and case-insensitive `CaseInsensitive`, `StartsWith` and `Substring`.
  OpenAPI also lists `Wildcard`, `Fuzzy` and `FuzzySubstring`. The reference implementation's match type check accepts only the first four.
  Until the other modes have defined matching behavior, return 400 for them. Do not approximate or discard the condition.
- At each level, the same version or installer must meet the AND conditions at that level. SQL must retain every possible match. If any OR branch cannot be narrowed safely, keep the full candidate set for that expression.
  Count distinct packages after authorization and matching. Preserve correlation fields such as `PackageFamilyNames`, `ProductCodes`, `AppsAndFeaturesEntryVersions` and `UpgradeCodes` in summaries.
- `MaximumResults` is the client's desired result limit. If omitted or zero, there is no client limit. The server still pages according to its response budget.
  The [client][rest] resends the same body with the top-level `ContinuationToken` in the next POST's identically named header. Issue a token only if more data remains. Never repeat it within a traversal.

### Retrieving a combined manifest

```http
GET /repository/winget-group/packageManifests/Contoso.Tool?Version=1.2.3&Market=US HTTP/1.1
Host: repo.example.com
Version: 1.10.0
Accept: application/json
```

The header `Version: 1.10.0` selects the REST contract. The query parameter `Version=1.2.3` selects the exact package version.
Omit the query parameter to retrieve all applicable versions. `Market` has two uppercase letters.
Follow the [reference market filter][store] at installer level for allow lists, exclusion lists and absent market information.
When a market is requested, the reference code excludes installers without market information. Remove versions with no remaining installers.
If none remain, report a miss instead of returning an empty `Versions` array.

The [client deserializer][deserializer] expects one `PackageIdentifier` and nonempty `Versions` in `Data`.
Return all applicable versions for that ID in one GET. The client does not follow additional manifest pages.
The example below is the **write body**. Replace the placeholder hash with the actual file's SHA-256 for acceptance testing.

```json
{
  "PackageIdentifier": "Contoso.Tool",
  "Versions": [{
    "PackageVersion": "1.2.3",
    "DefaultLocale": {
      "PackageLocale": "en-US",
      "Publisher": "Contoso",
      "PackageName": "Contoso Tool",
      "License": "MIT",
      "ShortDescription": "A command line tool for Contoso.",
      "Tags": ["cli"]
    },
    "Installers": [{
      "Architecture": "x64",
      "InstallerType": "msi",
      "InstallerUrl": "https://downloads.example.com/contoso-1.2.3.msi",
      "InstallerSha256": "0000000000000000000000000000000000000000000000000000000000000000",
      "Markets": {"AllowedMarkets": ["US"]}
    }]
  }]
}
```

### Manifest validation

Publishing, proxy cache fills and read projections share protocol validation. Bound JSON bytes, nesting depth and collection sizes, and reject duplicate keys before checking the content.

- `PackageIdentifier` has 2 to 8 dot-separated segments of 1 to 32 characters each, with a total limit of 128. `PackageVersion` has a limit of 128 characters.
  Apply the contract's character restrictions and the client's path and version checks.
- Each version has a `DefaultLocale` with `PackageLocale`, `Publisher`, `PackageName`, `License` and `ShortDescription`.
  Reject duplicate additional `Locales`. Preserve installer switches, dependencies and agreements.
- Each publishable version has 1 to 1,024 installers. `Architecture` is one of `x86`, `x64`, `arm`, `arm64` and `neutral`.
  Apply the [installer model][installer] separately to downloads and `msstore`. Downloads require a URL and a 64-digit hexadecimal SHA-256.
  Store entries require a 12-character alphanumeric `MSStoreProductIdentifier`. The scope covers Store metadata only.
  Process installer `Authentication` independently of source authentication.
- **Generated schema validation alone is insufficient.** Running OpenAPI 3.0 validation on the example above exposes two problems.
  `InstallerType` uses `allOf` with disjoint enums. Both `Markets` branches match under `oneOf` because neither requires its property.
  Microsoft's [type validator][installer-type] combines the enums, and its [market model][markets] disallows specifying both lists.
  Keep the original schema, document these differences and test both accepted and rejected values against those two implementation rules.

## 4. Hosted publishing and resource management

The [Microsoft publishing tool][publish] checks for an existing manifest. It sends a POST for a new package.
For an existing package, it merges versions on the client and sends the complete set in a PUT.
Use the manifest itself as the body, without the `Data` envelope. The ID in the path must match the body. Reject the whole submission if any version is invalid.
PUT replaces the package, including removal of omitted versions. The last complete, unconditional replacement wins.
Publishers must coordinate concurrent read-modify-write operations on the same package.

The [reference manifest DELETE][functions] removes the package by ID. An individual version has its own [version endpoint][versions].
Reject query selectors on whole-package DELETE with 400 to prevent ambiguous deletions. Test the following official resources in the separate fine-grained management milestone.

| Collection | Append for one resource | Collection methods | Item methods |
| --- | --- | --- | --- |
| `/packages` | `/{PackageIdentifier}` | GET, POST | GET, PUT, DELETE |
| `/packages/{PackageIdentifier}/versions` | `/{PackageVersion}` | GET, POST | GET, PUT, DELETE |
| `/packages/{PackageIdentifier}/versions/{PackageVersion}/locales` | `/{PackageLocale}` | GET, POST | GET, PUT, DELETE |
| `/packages/{PackageIdentifier}/versions/{PackageVersion}/installers` | `/{InstallerIdentifier}` | GET, POST | GET, PUT, DELETE |

Use each resource's request schema. OpenAPI specifies 200 for GET, 201 for POST and PUT, and 204 for DELETE.
GET on all four collections takes `ContinuationToken` in the query string. Search uses the same name in a header.
Individual writes can leave a package or version without installers. Management reads may show intermediate state.
Client search and manifest retrieval expose only complete, validated versions. Removing the last usable installer withdraws that version in the same transaction.

**Publishing transaction.** The existing Components API and Upload picker accept one Microsoft REST document as `winget.asset` and optional repeated `winget.installer` files. The Microsoft REST endpoints also accept metadata-only publications.
Stage attachments before the transaction, match SHA-256 against `InstallerSha256` and prepare the blob. Use the manifest basename as the destination. A mismatch rejects the publication.
Lock the repository with `RepositoryDao.lockByName` and recheck repository identity, online state, destination grants and write policy. Commit component, manifest, file bindings, search fields and audit together. Close prepared files on failure.
Replacing a package retires files for removed versions or changed hashes. `ALLOW_ONCE` permits new resources. Replacements require `ALLOW`. Deletion uses the normal component and blob reference lifecycle.

On a hosted GET followed by PUT, restore the publisher URL for an existing attachment matching the version, local path and digest. Remove only the entry authentication generated by kkRepo. When several installer records share a file, match their publisher URLs by `InstallerIdentifier` within that version and path. Before overwriting any destination, retain each distinct source blob in ID order through `BlobReferenceDao`. Complete all links and remove obsolete paths before releasing these temporary references. The repository transaction covers the whole operation, including swaps and chains of renames. Browse takes the same repository lock when deleting a full manifest and removes the version’s attachments and search component in that transaction.

## 5. Proxy

- Validate upstream `information` on demand. Reject unsupported prerequisites, agreements and Entra requirements. Use `HttpRemoteFetcher` with the contract version and original continuation headers. Never forward the caller's credentials.
- A cache hit checks repository, generation, contract, upstream and query. Existing asset attributes store validation time, ETag, batch ID, count and ordering. An exact-version request can share a physical path with the same version in a complete response. A scope change or incomplete batch triggers a new fetch. Market projections use distinct names such as `manifest-US.json`.
- Match each market installer to the unexpired full version in the current metadata generation by version, original URL and SHA-256. Read the full manifests in a single database snapshot. Use their filenames even when the filter hides another installer with the same name. When filling the market cache, check every version with an eligible installer. If any lacks a current full manifest, revalidate the unfiltered query once for the requested version scope. Even an unexpired batch can predate a newly published version. A market cache hit or complete coverage skips this lookup. Unmatched entries keep their upstream URLs.
- Respect cache directives by default. Only clearing **Respect upstream cache headers** permits repository TTL to override `no-store`. `private` and `Vary: *` still prevent caching. Discovery and definitive misses use existing node caches. Positive assets are shared. Timeouts, throttling, authentication failures and malformed JSON never create negative entries.
- For cached full manifests, apply the repository's existing outbound and redirect rules to installer URLs. On first use, fetch the file with the content timeout and verify SHA-256. Recheck the content generation and manifest reference before writing to the same version directory. Mismatches never publish. A zero content TTL or uncacheable response uses disposable staged bytes.
- Require an unexpired full manifest in the current cache generation before projecting a local installer URL. A zero metadata TTL bypasses stored bindings, including warm ones. Allow a query only for the configured upstream’s exact installer path with a single `sha256` value equal to the manifest digest. Forward the original URL and independently verify the downloaded bytes.
- Each new search follows the upstream's original continuation tokens. A manifest cache cannot supply a complete catalog.
- Store immutable manifest bytes in a 16 MiB node cache keyed by repository, blob ID and batch UUID. Publication seeds the local copy. Each replica reads the current binding, enforces the read policy on each asset and parses a fresh tree before it rewrites any URLs. Evict after five idle minutes. Mutations read the store directly.

## 6. Groups and cross-replica pagination

- Merge versions in member order. The first match supplies the entire version, keeping URLs, hashes, installers and locales together. Local installer URLs refer to the entry group. Files stay in the owning member. Group installer links carry the selected SHA-256. GET and HEAD match the path and digest against each eligible member, then serve the verified blob snapshot. Plain Browse links keep member order and skip ineligible proxy entries.
- Hosted iterators consume complete package families in ID order. Remote pages have no global ordering guarantee. Collect their summaries within 64 pages, 8 MiB and a 30-second budget checked between requests. Apply `MaximumResults` after merging, deduplication and authorization. Fail on a missing upstream page or exhausted budget.
- Reuse `SecretCipher` to issue a five-minute cursor containing the last consumed key, remaining count and context fingerprint. Replicas use the same server credential secret and recheck the caller, query, membership order, settings, content and authorization revisions. A continuation can reuse the same node's ordered summaries only if the context and remote digest both match. Every upstream page must permit reuse. The earliest expiry wins, capped by metadata TTL and five minutes. The cache has a 32 MiB weight limit per JVM. Each page still checks routing and permissions.
- A new replica, an evicted entry or a digest mismatch triggers a rebuild. Compare the result to the encrypted cursor and return 409 on change. A different traversal on this replica may have populated an older view. Its digest alone cannot establish a conflict. While a view is fresh, upstream edits may become visible on a new search before they appear on a continuation.

## 7. Modules, storage and indexes

`protocols/winget/spec` implements protocol rules and validation. The runtime implements routing, publication, proxy behavior and merging. The existing management services and DAOs handle storage. Neither database needs new tables or migrations.

| Object | Existing repository facilities |
| --- | --- |
| Source | `sourceIdentifier` in the repository attributes persists the source identity. Recreating the same name assigns a new identity |
| Component | One component per package ID and version. Lookup uses the normalized ID. Attributes retain spelling, order, keywords and a bounded search projection |
| Files | `7zip.7zip/26.06/manifest.json` and `7zip.7zip/26.06/7z2606-x64.msi` are separate assets attached to the same version. A package without versions uses `ID/package.json` |
| Bytes | Standard blob storage, checksums, download policy, references, change events and cleanup. Full manifests and installers live in blobs |
| Browse and Search | Follow the [OHPM](ohpm-management.md) package, version and file hierarchy. Show package folders, version boxes and standard file details. Global Search uses the component index and links to versions |
| Protocol search | Exact IDs use the repository name index with full equality. On PostgreSQL the query also matches the existing 191-character expression index. Mandatory ID prefixes use the prefix index. Other mandatory words use literal substring checks on normalized keywords in SQL. Without a mandatory word, keep the ordered scan. Reload all versions of each candidate and apply the full Microsoft predicate |

## 8. Authorization, administration and operations

Clients can discover authentication using `GET /information` without credentials. `POST /manifestSearch` and downloads require `READ`. If anonymous access is off or the anonymous role lacks access, protect search, manifests and installer downloads. Writes always require authentication. Check `ADD` on creation, `EDIT` on replacement and `DELETE` on removal. HTTP callers can use Basic or GenericToken. Native clients can use anonymous read access or Entra ID through the existing OIDC realm. See the [guide](../repository-guides/winget.md).
Stored manifests retain the publisher URL and digest. Client responses use the entry repository URL for attached files, following the usual forwarding and repository-prefix policy. Installer downloads authorize separately. Advertise Entra ID only for configured sources and their local downloads.
Admin counts actual files and logical bytes in their owning repository. Groups do not count duplicate assets. Durable cache generations coordinate invalidation. Use the existing `proxy_fetch_lease` table to elect one loader per repository and query or installer path, generation and SHA-256. A local signal reduces redundant polling. Waiters check shared storage again and open their own streams. A 30-second renewable lease permits takeover after a failed loader. The repository transaction verifies ownership, generation and installer binding before publication. No repository lock spans an upstream fetch.

Hosted searches share a 16 MiB node cache of ordered component candidates, including empty pages. Keys include the durable repository revision, required term, match strategy, page position and limit. Entries expire after 30 idle seconds. No authorization result is cached. Search checks the revision again before returning a page. The first absent substring or tag can still scan every version in the database.

## 9. Implementation and acceptance

| Milestone | Acceptance criteria |
| --- | --- |
| M0 Protocol baseline | First capture reference service and Windows client requests, status, headers and payloads in `compat-test`. Exercise negotiation, misses, exact queries, pagination, market filtering and authentication capabilities. Record the differences in sections 2 and 3 |
| M1 Hosted | Implement whole-manifest operations, search, authorization and the asset lifecycle on both databases. Concurrent creation on two replicas succeeds once. Replacement and deletion expose no intermediate state. Validation failure preserves the old package. Recreating a repository assigns a new identity |
| M2 Proxy | Use a controlled upstream to test conditional reads, scope isolation, definitive absence, failures and configuration changes. Traverse pages across replicas with the original body and token. Never fabricate a catalog or a miss on failure |
| M3 Group | Check member order, multiple versions, conflicts and permissions. Measure first page and full traversal on both databases. Test replay, resumption across replicas and expiry |
| M4 Fine-grained management | Test CRUD and intermediate visibility for all four resource types. Verify permissions and `ALLOW_ONCE`. Check the distinction between deleting a version and deleting a package before exposing management operations |
| M5 Performance acceptance | Compare manifest reads before and after caching, search, pagination, group merging and concurrent publishing. Publish reproducible baselines by database and runtime |

Exercise the packaged JVM and native services with MySQL and PostgreSQL at each applicable milestone.
Run the commands in section 2 with the pinned Windows client, verify the downloaded SHA-256 and install and uninstall a test program in an isolated environment.
Record the client version, HTTP traces and observed results. Update both languages' guides, client recipes and compatibility matrices once the relevant checks pass.
Report the reference service, simulated upstream and real client results separately.

### M5 Performance acceptance

The [measured baseline](winget-performance-baseline.md) separates completed scenarios from the remaining targets.

Collect baselines as each feature lands from M1 onward. Rerun the suite on one commit at M5. The workloads and criteria below are proposals. Publish measurements with the implementation.

**Comparison method.** Use a fixed seed to generate catalogs of 10,000 and 100,000 package IDs with 3 versions each. Hold queries, payloads, machine resources, authentication and network conditions constant.
Report JVM and native results separately for MySQL and PostgreSQL. Warm up the service, then run at least 3 rounds each at concurrency 1 and 16, alternating the order of the control and candidate.
Collect at least 250 samples per individual HTTP operation per round. Record p50 and p95 latency, successful requests per second and error rate. Report the median across rounds for each scenario. Use an unpopulated key for each cold sample. Exclude priming from warm timings. For the uncached proxy baseline, bypass cache reads and writes and verify a full upstream response per request.

| Scenario | Method | Key metrics |
| --- | --- | --- |
| Proxy manifests before and after caching | Use a controlled upstream with fixed latency. Run the same `GET /packageManifests/{PackageIdentifier}` workload directly against the upstream, through the proxy with caching disabled, on first fill, on a fresh hit on the same replica and on a fresh hit on another replica. Test all versions, a specific `Version` and a `Market` filter separately | Use the uncached proxy as the baseline for cold fills and both warm paths. Report p95 differences, throughput ratios, hit rate, upstream requests and bytes |
| Refresh and invalidation | Separate TTL expiry with 304 revalidation, 200 replacement, negative hits, the first read after explicit invalidation and concurrent requests for the same uncached manifest on two replicas | Refresh latency, upstream requests per key, bytes transferred and time to visibility of a new version |
| Search | Call `POST /manifestSearch` on hosted, proxy and group repositories. Cover exact IDs, name prefixes, substrings, combined `Inclusions` and `Filters`, and dense, sparse and empty results. Measure first and repeated requests separately for each query class | p95, queries per second, rows examined, SQL statements per page and upstream search calls by query class |
| Pagination and group merging | Compare `MaximumResults=1`, `MaximumResults=20` and an unlimited traversal. Compare a single hosted repository, multiple hosted members and groups with proxy members. Include overlapping IDs and versions and continue on another replica | Time to first nonempty page, subsequent page latency, total traversal time, distinct package count, upstream pages, peak temporary storage and memory |
| Concurrent publishing and reading | Publish concurrently to the same package and to different packages while another replica searches and retrieves manifests. Compare with a read-only workload | Write p95, lock waits, time from commit to search visibility and change in search p95 during writes |

Start each independent search without a token. Time continuations and token replays separately. Count a repeated search as a cache hit only when a search result cache actually served it.
Also time `winget search` and `winget show` end to end in isolated client environments and capture the HTTP requests. Separate direct GETs for exact IDs from search POSTs and exclude installer downloads.

**Acceptance criteria and evidence**

- Verify status codes, IDs, version sets, installer digests, member priority and complete pagination. Report errors, timeouts, omissions, duplicates and stale data. None count as performance gains.
- With controlled upstream latency, fresh manifest hits on both replicas must make zero upstream requests and have lower p95 than the proxy with caching disabled. Verify against upstream logs.
- Save `EXPLAIN ANALYZE` for both databases. Exact ID queries should use indexes. Pagination must avoid rescanning consumed prefixes, and search must avoid per-result SQL and upstream manifest fetches.
- Provide reproducible scripts, data generation parameters, environment details, commit SHA, raw JSON per round and bilingual baseline reports. For subsequent search and warm-read comparisons against an accepted baseline in the same environment, the proposed limits are p95 at most 1.25 times baseline and throughput at least 80% of baseline.

## References

- [Microsoft Learn source command][source], [REST OpenAPI 1.10.0][schema], [reference manifest functions][functions] and [publishing tool][publish]
- [WinGet source negotiation][client], [REST requests][rest], [search model][search] and [manifest validation][validation]
- [Sonatype formats][formats] and [repository types][types], [kkRepo black-box compatibility testing](../nexus-compatibility-testing.md)

[source]: https://learn.microsoft.com/en-us/windows/package-manager/winget/source
[schema]: https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/documentation/WinGet-1.10.0.yaml
[functions]: https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/src/WinGet.RestSource.Functions/PackageManifestFunctions.cs
[result]: https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/src/WinGet.RestSource.Functions/Common/ApiObjectResult.cs
[header]: https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/src/WinGet.RestSource.Utils/Common/HeaderProcessor.cs
[store]: https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/src/WinGet.RestSource/Cosmos/CosmosDataStore.cs
[predicate]: https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/src/WinGet.RestSource/Cosmos/PredicateGenerator.cs
[publish]: https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/Tools/PowershellModule/src/Library/Add-WinGetManifest.ps1
[client]: https://github.com/microsoft/winget-cli/blob/v1.30.320/src/AppInstallerRepositoryCore/Rest/RestClient.cpp
[rest]: https://github.com/microsoft/winget-cli/blob/v1.30.320/src/AppInstallerRepositoryCore/Rest/Schema/1_0/RestInterface_1_0.cpp
[search]: https://github.com/microsoft/winget-cli/blob/v1.30.320/src/AppInstallerRepositoryCore/Public/winget/RepositorySearch.h
[validation]: https://github.com/microsoft/winget-cli/blob/v1.30.320/src/AppInstallerCommonCore/Manifest/ManifestValidation.cpp
[formats]: https://help.sonatype.com/en/formats.html
[types]: https://help.sonatype.com/en/repository-types.html
[constants]: https://github.com/microsoft/winget-cli/blob/v1.30.320/src/AppInstallerRepositoryCore/Rest/Schema/CommonRestConstants.h
[serializer]: https://github.com/microsoft/winget-cli/blob/v1.30.320/src/AppInstallerRepositoryCore/Rest/Schema/1_0/Json/SearchRequestSerializer_1_0.cpp
[deserializer]: https://github.com/microsoft/winget-cli/blob/v1.30.320/src/AppInstallerRepositoryCore/Rest/Schema/1_0/Json/ManifestDeserializer_1_0.cpp
[versions]: https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/src/WinGet.RestSource.Functions/VersionFunctions.cs
[installer]: https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/src/WinGet.RestSource.Utils/Models/Schemas/Installer.cs
[installer-type]: https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/src/WinGet.RestSource.Utils/Validators/EnumValidators/InstallerTypeValidator.cs
[markets]: https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/src/WinGet.RestSource.Utils/Models/Objects/Markets.cs
