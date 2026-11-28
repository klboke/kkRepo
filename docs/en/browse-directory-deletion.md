# Delete a directory from Browse

Administrators can delete directory contents from hosted Maven, npm, PyPI,
NuGet, Yum, RubyGems and Raw repositories, and whole images from hosted and proxy
Docker repositories (see [Docker images](#docker-images)). Open a directory in Browse,
select **Delete**, review the repository, full path, component/file counts and
size, a per-folder breakdown (for example each version or snapshot folder) and the
affected paths, then type the exact directory path to enable confirmation.
Any directory level can be selected, such as a Maven `groupId`, an artifact with
all of its snapshot versions, or a single version folder.
Cancel or Escape closes the preview without changing the repository.

The action requires the existing Browse deletion permission (`nexus:*`). It is
not available on repository roots, proxy/group repositories, or other formats.
Helm is deferred because its Nexus virtual package folders are not yet mapped by kkRepo Browse.
Existing individual component and asset actions remain available. Directory deletion
is permanent; this feature does not add an undo or restore mechanism. Blob
storage space is reclaimed separately through reference-aware garbage collection.

A preview covers at most 20,000 files and 50,000 tree nodes by default
(`kkrepo.browse.directory-deletion.max-assets` and `max-nodes`). Larger selections
are rejected without deleting anything: choose a smaller directory. The preview
response lists the first 500 paths and the first 200 child folders; the selection
token always covers every affected file. For package-based formats, select a directory
containing complete packages; a partial package selection cannot silently delete
files outside that directory. Generated metadata is listed separately, managed
by the package protocol, and may remain or be regenerated after deletion. For npm,
the affected package-root metadata is included even when it is outside the selected
tarball directory; it also counts toward the file limit and is checked for changes.

If contents change before execution, the server rejects the operation and asks
for a new preview. The preview can be created on one replica and executed on
another.

Execution deletes only the reviewed identities, in batches of up to 500 files.
Each batch is its own transaction: it locks its components and assets, checks
them against the preview and rolls back together with its metadata rebuild
markers if it fails. Protocol packages are never split across batches, and Maven
`maven-metadata.xml` files and server-generated Yum `repodata` are deleted after the
content they describe; a background index rebuild that rewrites them between batches
does not interrupt the run. Uploaded `repodata` files are treated as ordinary content. Files
uploaded after the review are never deleted, because execution never issues a
prefix delete.

One request runs batches for up to 15 seconds
(`kkrepo.browse.directory-deletion.request-budget-ms`). If work remains, the
response has `complete: false` and a `continuationToken`. The dialog sends it
automatically and shows progress. The token fingerprints the remaining content,
excluding protocol-regenerated metadata, and is issued only while that content is
still part of what was reviewed. Any replica can accept it, and no server state
is kept between requests. If the directory changes during deletion, or the run is
interrupted, files already deleted stay deleted; review the directory again to
delete the rest.
The management audit log records each request with the actor, repository,
directory, result, deleted file count and whether the run completed. Downloads and index updates follow the existing protocol
behavior; other replicas observe download-cache invalidation on the existing
watermark polling interval (two seconds by default), and some index rebuilds
complete in the background.

## Docker images

In hosted Docker repositories and Docker proxy caches, select an image folder (for
example `team/app`), its `manifests` folder, or a namespace folder (`team`) and choose
**Delete**. A namespace selects every image at or below it; a `manifests` folder selects
exactly its image. The preview lists the number of images, manifests and tags, a
per-image table and every tag and digest. Deletion removes every live manifest of the
selected images, including untagged children of multi-architecture indexes and manifests
whose digest entry was hidden in Browse, together with all their tags. Signatures, SBOMs
and other referrers are deleted first, then indexes, then platform manifests, so an
interrupted run never leaves an index pointing at deleted platform manifests. Clients can
no longer pull the deleted images. Deleting from a proxy only drops the local cache; the
next pull fetches the image from upstream again. Group repositories are not supported:
select the member repository instead.

Each manifest is locked together with its tags under the shared Docker repository lock,
in the same order pushes use. A tag pushed to a reviewed manifest after the preview makes
the operation stale and requires a new review. Newly pushed manifests are never deleted.
Image layer blobs are shared between images and are not deleted directly: layers no longer
referenced by any manifest are removed later by the Docker blob cleanup worker
(`kkrepo.docker.blob-cleanup.*`, one-hour grace period by default).

After deletion, Browse retains the surviving expanded directories and tree
scroll position, clamped only when the remaining content is shorter. The nearest
surviving parent is selected if the previous selection was removed.
