# Docker proxy to hosted import

The Docker management page adds a kkRepo operation. It has no Nexus REST alias and does
not change the [Docker Registry HTTP API](https://docs.docker.com/reference/api/registry/latest/).
It uses an existing proxy like a pull client, then publishes to a hosted repository. See
[OCI Distribution](https://github.com/opencontainers/distribution-spec/blob/main/spec.md#pull)
and the [OCI image index](https://github.com/opencontainers/image-spec/blob/main/image-index.md).

| Admin action | kkRepo endpoint | Registry observation |
| --- | --- | --- |
| Preview one image tag | `POST /internal/docker/import/preview` | Source proxy can cache the manifest. No target tag or blob is written. |
| Confirm a preview digest | `POST /internal/docker/import/apply` | Fetch children by digest. Publish the tag only after its dependencies exist. |
| Retry or select an occupied tag | Same endpoints | Matching digest is unchanged. A different digest is a conflict even if redeploy is allowed. |

For a live comparison use isolated repositories and a test registry. Pull an image with two
platforms through the proxy, import to a different image path, then compare raw manifest
bytes and the child digests via each registry's V2 endpoint. Disable access to the upstream
and pull both platforms from hosted. Also try a denied source and a concurrent publish to
the destination during import. The management API must not replace the winning tag.
