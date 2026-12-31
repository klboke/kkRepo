# WinGet repository guide

[中文](../../zh/repository-guides/winget.md) · [Repository guides](README.md) · [Design](../dev/winget-repository-design.md)

WinGet retrieves a manifest from a REST source, downloads the file at `InstallerUrl` and verifies `InstallerSha256`. kkRepo can store installers next to the version manifest or leave the download on the publisher’s site.

## Create the source

Create repositories in **Admin → Repositories**. The following names are examples.

| Recipe | Configuration |
| --- | --- |
| `winget-hosted` | Publish complete JSON manifests or manage packages, versions, locales and installers individually. Choose `ALLOW` for whole-package updates. |
| `winget-proxy` | Set the remote to the final REST base URL, for example `https://source.example.org/api`. The upstream must support contract `1.10.0`. |
| `winget-group` | Add WinGet hosted and proxy members in priority order. Nested groups and group writes are unavailable. |

## Browse, search and upload

- Expand `7zip.7zip / 26.06` in **Browse**. If the publisher included the MSI, the directory contains both `manifest.json` and `7z2606-x64.msi`. Select the version for client commands or the file for its size, checksums and origin. Proxy trees only list cached assets.
- **Search → WinGet** links each component to its version directory. In Admin, Asset Count and Logical size measure files stored in that repository. Groups reference member assets and store no duplicate files.
- Choose a hosted repository in **Upload**, select a WinGet REST JSON manifest and optionally select multiple installers. kkRepo matches each attachment by SHA-256 and uses the basename from its declared URL. Any mismatch rejects the publication. Unattached entries keep the publisher URL. Publication requires `ADD`. An existing package returns 409.

When installers in the same version share a filename but have different contents, kkRepo prefixes each name with its SHA-256 and a hyphen. For long names, it shortens only the original stem, preserving the full digest and extension. Filtering by `Market` preserves the download URL and entry repository authentication for each matching local installer.

Within a version, kkRepo keeps matching attachments by SHA-256 when you add or remove an architecture, rename a file or swap filenames. Keep each `InstallerIdentifier` when editing a GET response so installers that share a local file retain their individual publisher URLs. You can merge a hosted GET response and PUT it back without losing local files or saving generated Entra settings in the manifest.

**Deleting a hosted `manifest.json` in Browse removes that version from Search and deletes its attachments.** Deleting only an installer leaves the manifest and its original publisher URL in place.

## Installation and publication permissions

Clients may discover authentication with a credential-free `GET /information`. Search, manifest retrieval and each local installer download require `READ` on the entry repository. For a group URL, grant access on the group.

| Use case | Configuration and credentials |
| --- | --- |
| Anonymous installation | Enable anonymous access and grant the anonymous role `READ` on the entry repository. Native `winget` can search, download and install |
| Restricted downloads | Disable anonymous access or remove the anonymous role's `READ` grant for the entry. Native clients use the Entra ID configuration below. HTTP tools can use GenericToken or Basic |
| Hosted publication | Publishing always requires authentication and the relevant write permissions. Use a signed-in browser session or create a **My Token → GenericToken** for automation |

`winget install` has no option for a generic bearer token. [`--header`](https://learn.microsoft.com/en-us/windows/package-manager/winget/source) sets the `Windows-Package-Manager` header and its value can appear in [verbose client logs](https://github.com/microsoft/winget-cli/blob/e83fda9e19f52f1fc302935f7338bb6f0444d4d1/src/AppInstallerRepositoryCore/Rest/RestClient.cpp#L49-L58). Keep secrets out of this argument. For an external `InstallerUrl`, the destination server controls file access.

Disabling anonymous access requires sign-in. By default, signed-in users also receive `nx-anonymous`, which initially grants read access to all repositories. To restrict an entry to selected users, review the [default role](../content-selectors.md) or set `KKREPO_DEFAULT_AUTHENTICATED_ROLE_ID` to an empty value on every replica and grant `READ` explicitly. This setting affects all formats. For a group-only grant, use the group URL for both metadata and downloads.

### Native client sign-in for private sources

Native `winget` has no equivalent of `docker login` for kkRepo's local accounts. [`--authentication-account`](https://learn.microsoft.com/en-us/windows/package-manager/winget/install) selects a Windows account for sign-in. `--authentication-mode` controls whether a prompt may appear. A script can authenticate directly with a kkRepo username and password using HTTP Basic over HTTPS.

The native client supports [Microsoft Entra ID](https://github.com/microsoft/winget-cli-restsource/blob/main/Tools/PowershellModule/doc/WingetRestSource.md). Configure the issuer, audience and signing keys in the existing OIDC realm, grant the mapped role read access and set these values on every replica. With anonymous access off, discovery lets the client sign in for manifests and local installers. Verify sign-in, download and installation in your tenant.

```properties
KKREPO_WINGET_ENTRA_SOURCES=winget-group
KKREPO_WINGET_ENTRA_RESOURCE=api://your-application-id
```

`KKREPO_WINGET_ENTRA_SCOPE` is optional. Match the resource, scope and OIDC audience to the tenant configuration. These variables advertise authentication. Administrators still configure the identity provider and grants.

## Publish a package

Inject `KKREPO_TOKEN` from a secret store into the publishing environment. Grant only the permissions needed by the publisher. Publish the REST JSON manifest and installer together. The example uses the filename from the final segment of `InstallerUrl`. Repeat `winget.installer` for additional files. Supply a Microsoft REST manifest with `PackageIdentifier` and `Versions`.

```sh
curl -fsS -H "Authorization: Bearer $KKREPO_TOKEN" -F 'winget.asset=@manifest.json;type=application/json' \
  -F 'winget.installer=@Contoso.Tool-1.2.3.msi' \
  'https://repo.example.com/service/rest/v1/components?repository=winget-hosted'
```

The PowerShell example publishes only the manifest. Upload the MSI to its HTTPS `InstallerUrl` first, then compute the SHA-256 from the local file. Replace the example paths and URLs.

```powershell
$installer = 'C:\release\Contoso.Tool-1.2.3.msi'
$sha = (Get-FileHash $installer -Algorithm SHA256).Hash
$manifest = @{
  PackageIdentifier = 'Contoso.Tool'
  Versions = @(@{
    PackageVersion = '1.2.3'
    DefaultLocale = @{
      PackageLocale = 'en-US'
      PackageName = 'Contoso Tool'
      Publisher = 'Contoso'
      License = 'MIT'
      ShortDescription = 'A command line tool for Contoso.'
      Tags = @('cli')
    }
    Installers = @(@{
      Architecture = 'x64'
      InstallerType = 'msi'
      InstallerUrl = 'https://downloads.example.com/releases/Contoso.Tool-1.2.3.msi'
      InstallerSha256 = $sha
    })
  })
} | ConvertTo-Json -Depth 12
$uri = 'https://repo.example.com/repository/winget-hosted/packageManifests'
$headers = @{ Authorization = "Bearer $env:KKREPO_TOKEN" }
Invoke-RestMethod $uri -Method Post -Headers $headers -ContentType 'application/json' -Body $manifest
Invoke-RestMethod "$uri/Contoso.Tool?Version=1.2.3" -Headers $headers
```

`POST /packageManifests` requires `ADD` and creates one new package (201, or 409 if it exists). To update a package, merge the versions you want to retain on the publishing side and `PUT /packageManifests/{id}` with `EDIT`. A successful PUT replaces **every version**, including unlisted versions which are removed. Coordinate concurrent edits. `DELETE /packageManifests/{id}` requires `DELETE` and removes the entire package. Query selectors are rejected on DELETE.

To manage one resource, use `/packages`, `/packages/{id}/versions`, or `/packages/{id}/versions/{version}/locales` and `/installers` under the same version. GET or POST the collection. Append the resource identifier to GET, PUT or DELETE an item. The version owns its `DefaultLocale`. Additional locales are keyed by `PackageLocale`. Use the returned `InstallerIdentifier` for an installer. The management API can hold unfinished packages. Search and manifest reads expose a version only while it has installers. `ALLOW_ONCE` permits creates and deletes but forbids PUT. `DENY` blocks all writes.

## Connect WinGet

Run these [source commands](https://learn.microsoft.com/en-us/windows/package-manager/winget/source) in an elevated Windows session with a trusted HTTPS certificate. Use the repository root as the source argument.

```powershell
winget source add --name kk-winget --arg https://repo.example.com/repository/winget-group --type Microsoft.Rest
winget search --source kk-winget Contoso
winget show --source kk-winget --id Contoso.Tool --exact --versions
winget download --source kk-winget --id Contoso.Tool --exact --version 1.2.3
winget install --source kk-winget --id Contoso.Tool --exact --version 1.2.3
```

The [Windows client script](../../../scripts/ci/winget-client-e2e.ps1) downloads and verifies by default. The client E2E matrix publishes a dedicated executable and manifest with a GenericToken on a disposable Windows runner, checks private reads and revocation, then adds an anonymously readable HTTPS group, searches, downloads, installs, runs and uninstalls. Installation mode is restricted to the local fixture.

## Cache installers inside the network

The proxy downloads an installer on first use. Only static targets allowed by the repository outbound policy in a cached full manifest qualify. Other hosts must pass the existing HTTPS and redirect rules. The proxy checks SHA-256 before publishing the installer in the version directory. When metadata cannot be cached, or a URL carries a signature query or separate authentication, the publisher URL remains in use. Changing the hash withdraws the old attachment.

When caching a `Market` response, the proxy checks every version with an eligible installer. If a full manifest is missing, it makes one unfiltered lookup for the requested version, or for all versions if you omitted `Version`. A previously cached version does not prevent newer versions from being cached. It reuses a local installer URL only when the version, original URL and SHA-256 match a current full manifest. The filename stays the same even if the market filter hides another installer with that name.

When proxying a kkRepo group, a local installer URL may carry `sha256` as its only query parameter. The URL must match the configured upstream and the exact package, version and filename. Its digest must match `InstallerSha256`. Other query URLs stay with the publisher. The usual cache rules still apply.

**Optional Raw proxy**
By default WinGet downloads from the publisher. For versioned immutable files, create a `raw-proxy` named `win-files` with remote `https://downloads.example.com/releases/`. Give clients read access to that repository too. Set the following on **every replica** and restart them.

```properties
KKREPO_EXTERNAL_BASE_URL=https://repo.example.com
KKREPO_WINGET_INSTALLER_MIRRORS=winget-group=win-files,winget-proxy=win-files
```

Each binding names an entry repository and an existing Raw proxy. The first matching HTTPS prefix rewrites the URL in the returned manifest to `https://repo.example.com/repository/win-files/Contoso.Tool-1.2.3.msi`. Stored manifests and hashes remain unchanged. Only simple static paths qualify. Signed URLs, queries, fragments, escaped paths, authenticated installers and Store entries retain their original destinations. A missing, offline or non-HTTPS binding returns 503. Use dedicated Raw proxies for approved installer origins.

The first download populates Raw storage. Later requests use the usual Raw permissions, routing, cache and freshness policies. WinGet verifies the original SHA-256 after download. Pin immutable upstream paths, since two versions sharing a mutable URL can otherwise receive cached bytes for the wrong version. Invalidate the Raw proxy separately after an upstream correction. Test a disconnected client before relying on offline operation. A metadata cache alone cannot guarantee offline installation.

## Search, caching and limits

- `POST /manifestSearch` requires `READ`. Send JSON such as `{"Query":{"KeyWord":"Contoso","MatchType":"StartsWith"},"MaximumResults":20}`. Combine `Query` and `Inclusions` with OR, then apply all `Filters`. Use `Exact`, `CaseInsensitive`, `StartsWith` or `Substring`. Unsupported match modes return 400.
- `Version: 1.10.0` selects the REST contract. `?Version=1.2.3` selects one exact package version. `Market=US` excludes installers with no applicable market declaration. No match returns 204 as in Microsoft's reference service. Nonempty channels are unsupported.
- Proxy discovery checks required fields, agreements and authentication. Upstreams requiring Entra ID or extra conditions are unsupported. **Respect upstream cache headers** defaults to on and honors `no-store`. Clear it only for a trusted upstream that permits repository-controlled caching. `private` and `Vary: *` still prevent storage. Metadata TTL controls manifests and content TTL controls installers. A metadata TTL of zero bypasses cached manifests and keeps upstream installer URLs even for previously cached versions. Positive hits work across replicas. Discovery and negative entries expire per node.
- Groups merge versions by member order. The first matching member supplies each complete version. Group manifests include `?sha256=…` in local installer URLs. Keep the query string when downloading so the bytes match the selected market. Browse links use the plain path and skip members that cannot serve the file.
- Group searches collect remote pages before merging with local results by package ID. A failed page fails the search. A new search queries the upstream again. Continuations reuse fresh summaries on each replica for at most five minutes, subject to upstream headers and the metadata TTL. The first visit to another replica can fetch all pages again. A changed fingerprint on rebuild returns 409. Routing and permissions are checked on every page.
- Simultaneous cold reads of a cacheable installer or manifest share one fetch across replicas. Each client receives an independent response. A cold installer HEAD also fetches and verifies the file. An uncacheable response can require one fetch per caller.
- A page contains at most 100 packages. `MaximumResults` limits the entire result. Repeat the same POST body with the returned `ContinuationToken` header, or use the query parameter for management lists. Tokens expire after five minutes. Restart after a 409 or token expiration.
- Search requests are limited to 64 KiB, manifests and responses to 4 MiB, each version to 4,096 terms and a package projection to 512 KiB. Remote search stops at 64 pages or 8 MiB and checks a 30-second budget between calls. See the [performance results](../dev/winget-performance-baseline.md).
- This implementation targets [Microsoft.Rest](https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/documentation/WinGet-1.10.0.yaml). Pre-indexed sources, YAML synchronization, Store commerce and Nexus content migration are outside its scope.
