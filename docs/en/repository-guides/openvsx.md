# VS Code / Open VSX Repository Guide

kkRepo implements the Eclipse Open VSX registry HTTP API and the VS Code gallery compatibility
surface for hosted, proxy, and group repositories. Extensions are published as `.vsix` archives at
`/repository/<repo>/api/-/publish`, and clients can install them either through the Open VSX API or
through an editor configured with a custom gallery endpoint.

## Repository types

| Use case | Recipe | Notes |
| --- | --- | --- |
| Private extensions | `openvsx-hosted` | The only type that accepts publication, with a token; immutable extension/version/target-platform coordinates |
| Mirror `open-vsx.org` or another registry | `openvsx-proxy` | Metadata and VSIX files are cached with the repository metadata/content TTLs |
| One URL for several registries | `openvsx-group` | Ordered members; the first online member wins each extension version |

Create repositories through **Administration → Repositories** or the `/internal/repositories` API.
The proxy default remote is `https://open-vsx.org/`; change it for a private registry or an
Open VSX mirror.

## Client configuration

### Install from the registry API

The canonical metadata URL is:

```text
https://nexus.example.com/repository/openvsx-hosted/api/<namespace>/<extension>
```

The response contains `files.download`, which points back to the same repository:

```text
https://nexus.example.com/repository/openvsx-hosted/api/<namespace>/<extension>/<version>/file/<file>.vsix
```

### VS Code custom gallery

Editors that support a custom VS Code gallery can point at the repository URL:

```json
{
  "extensionsGallery": {
    "serviceUrl": "https://nexus.example.com/repository/openvsx-group/vscode/gallery",
    "itemUrl": "https://nexus.example.com/repository/openvsx-group/vscode/item",
    "latestUrlTemplate": "https://nexus.example.com/repository/openvsx-group/vscode/gallery/{publisher}/{name}/latest"
  }
}
```

`latestUrlTemplate` is optional. The gallery lists the latest version of every target platform, or
all versions when the editor asks for them, so `--install-extension publisher.name@version`,
platform packages and `--pre-release` work. Pre-releases are the packages built with
`vsce package --pre-release`.

kkRepo serves `vscode/gallery/extensionquery`, `vscode/gallery/publishers/.../vsextensions/.../vspackage`,
`vscode/asset/...`, and `vscode/unpkg/...` so the standard install/download flow resolves local
VSIX files.

### Publish with `ovsx`

Publish to a hosted repository. Proxy and group repositories refuse publication with `405`; there is
no group write target, so point `ovsx publish` at the hosted member.

Create an API key with domain `OpenVsxToken` (Administration → Security → API Keys, or **My Token**
in the Browse UI) and publish:

```bash
ovsx publish \
  --registryUrl https://nexus.example.com/repository/openvsx-hosted \
  --pat "$OPENVSX_TOKEN" \
  acme-demo-1.0.0.vsix
```

The publish endpoint is:

```text
POST /repository/openvsx-hosted/api/-/publish?token=<OpenVsxToken>
Content-Type: application/octet-stream
<vsix bytes>
```

`Authorization: Bearer <OpenVsxToken>` and `X-API-Key` are also accepted. The response is the
created extension metadata and a `Location` header pointing at the version metadata.

### Publish through the Components API

The normal admin UI upload and `/service/rest/v1/components` endpoint accept a single `asset`
field containing a `.vsix` file.

## Hosted behavior

- The VSIX must contain `extension/package.json` with `publisher`, `name`, and `version`.
- The identity comes from the archive, never from the submitted file name. Traversal entries, unsafe
  ZIP paths, oversized `package.json` files, unknown target platforms, and archives larger than the
  configured maximum are rejected.
- `verified` is `false`: kkRepo has no evidence of who owns a namespace.
- Published extension/version/target-platform coordinates are immutable.
- Metadata is generated from durable component rows. Rebuilding a browse/search index never changes
  the served extension identity.
- `api/version` advertises the configured maximum extension size.

## Proxy behavior

- `open-vsx.org` redirects VSIX downloads to `openvsx.eclipsecontent.org`. Add that host to the
  redirect allowlist of the proxy (`proxy.allowedRedirectHosts`); without it metadata works but
  downloads are refused.
- The newest 100 packages (version and target platform) of an extension are listed, plus the latest
  release of each platform when pre-releases fill that list. Older versions remain available by
  explicit version.
- Upstream `api/<namespace>/<extension>` metadata is cached under a hidden `.openvsx/meta/...` path
  with the repository metadata TTL.
- VSIX files are fetched from the upstream `files.download` URL, verified by size, and cached under
  `/<namespace>/<extension>/<version>/<file>.vsix`.
- Extension metadata served by the proxy is rewritten so `files`, `namespaceUrl`, `reviewsUrl`, and
  `allVersions` point at the proxy repository.
- The upstream publisher (`publishedBy`) and `verified` status are kept, also through a group. Without
  upstream evidence, `verified` is `false`.
- Packages for a target platform that kkRepo does not know are not listed.
- If the upstream is unavailable, a fresh cached copy is served; otherwise the request fails with a
  protocol-appropriate error.

## Group behavior

- Members are resolved in order; the first online member that contains an extension version wins.
- Metadata is merged per extension/version/target-platform; group URLs replace member URLs.
- File requests use the same choice as the metadata: the exact target platform of any member comes
  before the universal package of an earlier member.
- A request for an explicit version is looked up in the upstream of each proxy member that does not
  have its metadata yet.
- A group is read-only: publish and delete return `405`.
- Nested Open VSX groups are supported with cycle detection.

## Browse, search, cleanup, and scanning

- The Browse UI lists `/<namespace>/<extension>/<version>/<file>.vsix` assets.
- Component search exposes extension name, namespace, version, VSIX checksum, and size.
- VSIX files are treated as package archives by artifact scanning.
- Cleanup works on hosted components; proxy cache entries follow the normal proxy-content cleanup
  rules.

## Known limits

- VSIX signature verification and publisher-key trust are not part of this implementation; the
  archive identity is validated, but the VSIX is not cryptographically verified.
- Target-platform variants are represented as separate component versions. Requests, version lists,
  and searches for a platform only consider its own packages and the universal ones, which serve the
  versions without a package for that platform.
- The VS Code gallery response is a compatibility projection over kkrepo metadata. Marketplace
  review, rating, Q&A, and publisher social APIs are not implemented.
- Open VSX trusted publishing, namespace ownership verification, and review workflows are outside
  the current scope.
- Proxy/group search and namespace listings are built from extensions that have already been
  fetched or cached. A cold proxy does not crawl the entire upstream registry; request a concrete
  extension to populate it.
- Nexus does not expose an Open VSX repository format, so repository-definition migration from
  Nexus does not apply.

## Related documentation

- [Open VSX registry API](https://open-vsx.org/v3/api-docs)
- [Open VSX project](https://github.com/eclipse-openvsx/openvsx)
- [Design notes](../dev/openvsx-repository-design.md)
