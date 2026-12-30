# WinGet repository guide

[中文](../../zh/repository-guides/winget.md) · [Repository guides](README.md) · [Design](../dev/winget-repository-design.md)

Use a `Microsoft.Rest` source to distribute Windows application manifests. WinGet selects an installer on the client and verifies the downloaded file against `InstallerSha256`. The REST source handles manifests. A separate Raw repository can serve the installers.

## Create the source

Create repositories in **Admin → Repositories**. The following names are examples.

| Recipe | Configuration |
| --- | --- |
| `winget-hosted` | Publish complete JSON manifests or manage packages, versions, locales and installers individually. Choose `ALLOW` for whole-package updates. |
| `winget-proxy` | Set the remote to the final REST base URL, for example `https://source.example.org/api`. The upstream must support contract `1.10.0`. |
| `winget-group` | Add WinGet hosted and proxy members in priority order. Nested groups and group writes are unavailable. |

Give the anonymous role `READ` on the client-facing repository for native WinGet access. Check that your organization intends to make these packages readable before enabling anonymous access. Only `GET /information` is public by default. The source advertises `AuthenticationType=none`. Basic and GenericToken credentials are for direct HTTP requests. The native client does not automatically send these credentials to the installer host.

## Publish a package

First upload the MSI to the HTTPS location in `InstallerUrl`, or use an HTTPS Raw hosted repository. Replace the sample path and URLs. This example reads the hash from the actual file.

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
$credential = Get-Credential
Invoke-RestMethod $uri -Method Post -Credential $credential -ContentType 'application/json' -Body $manifest
Invoke-RestMethod "$uri/Contoso.Tool?Version=1.2.3" -Credential $credential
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
```

For automated [download verification](https://learn.microsoft.com/en-us/windows/package-manager/winget/download), run [winget-client-e2e.ps1](../../../scripts/ci/winget-client-e2e.ps1) with `-Source`, `-Package`, `-Version` and `-Sha256`. It adds a temporary source, checks the file and removes its test data. It never launches the installer.

## Cache installers inside the network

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
- The proxy validates discovery on demand. Remote endpoints requiring extra fields, agreements or Entra ID are unavailable. The remote URL must include any deployment prefix and resolve without a redirect. Positive manifest entries and confirmed misses are shared by replicas. Set metadata max age to zero to bypass caching. Failures return 502. Cache invalidation also retires outstanding searches.
- Groups merge versions by member order. The first matching member supplies each complete version. Remote search pages are collected before local keyset merging. A failed page fails the search. A new search queries the upstream again.
- A page contains at most 100 packages. `MaximumResults` limits the entire result. Repeat the same POST body with the returned `ContinuationToken` header, or use the query parameter for management lists. Tokens expire after five minutes. Restart after a 409 or token expiration.
- Search bodies are limited to 64 KiB, JSON documents and responses to 4 MiB, a package's search projection to 512 KiB and 4,096 distinct terms. The remote search budget is 64 pages, 8 MiB and 30 seconds checked between calls. Each repository can keep 256 live searches and 64 MiB of snapshots. Narrow the query on budget errors (503).
- This implements the [Microsoft REST source contract](https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/documentation/WinGet-1.10.0.yaml). Pre-indexed community sources, YAML sync, Store transactions, generic component uploads, Browse manifest details, automatic cleanup of published manifests and Nexus migration are outside the supported scope.
