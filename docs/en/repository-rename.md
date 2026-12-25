# Renaming a Repository

kkRepo can rename a repository and keep its old URL working. This is a kkRepo extension: Nexus Repository 3 has no supported way to rename a repository.

1. Open **Administration → Repository → Repositories**.
2. In the actions menu of the repository, choose **Rename**.
3. Enter the new name. Leave **Keep the old name as an alias** selected unless no client uses the old URL.

The same dialog lists the former names of the repository and can delete them.

## What Happens

- The repository keeps its ID. Components, assets and blobs are not moved or copied.
- `/repository/<old-name>/...` and `/v2/<old-name>/...` keep serving reads and writes. Links in the response (npm tarballs, `Location` headers, Docker challenges and so on) use the name in the request, so tokens and lock files bound to the old URL stay valid.
- Repository names and aliases share one namespace. A new repository cannot take an alias, and neither can another repository through a rename.
- Successive renames `a` → `b` → `c` leave `a` and `b` pointing directly to `c`. Renaming back to `a` turns `a` into the name again.
- Deleting an alias, or renaming without one, frees the old name.

## Permissions

Access is always evaluated on the current name. An alias gives exactly the same rights as the current name.

These settings follow the repository in the same transaction:

- the generated `nx-repository-view-*` and `nx-repository-admin-*` privileges, with their role assignments;
- custom privileges that name the repository, including wildcard patterns and content selector privileges;
- content selector expressions that compare the repository name with `==` or `!=`;
- the writable member of Docker groups.

A content selector can also match the repository name with a pattern (`=~` or `=^`). If the new name would change the result, the rename is refused and the message names the selector to edit first.

The generated privilege IDs contain the repository name, so they change too. Update external tools, such as Terraform configurations, that refer to `nx-repository-view-<format>-<old-name>-*`.

Audit logs, cleanup run history and other records keep the name that was in use at the time.

## API

| Request | Permission on the repository |
| --- | --- |
| `POST /internal/repositories/{name}/rename` with `{"name":"new-name","keepAlias":true}` | `edit`, and `add` for the new name |
| `GET /internal/repositories/{name}/aliases` | `read` |
| `DELETE /internal/repositories/{name}/aliases/{alias}` | `edit` |

These are `nexus:repository-admin:<format>:<name>:<action>` permissions. `keepAlias` defaults to `true`. An invalid or used name returns 400, and a concurrent change returns 409. The administration APIs accept only the current name in their path. The component, asset and search APIs also accept a former name.

## Multiple Replicas

The database decides between concurrent renames and creations. Other replicas drop their cached names when they receive the repository catalog broadcast. Until then, usually for about a second, a replica may still answer with the previous name, or refuse a request that mixes both names. If the broadcast is lost, the runtime cache TTL is the limit.

A proxy download in progress during the rename may not be cached. The next request fetches it again.

During a rolling upgrade, wait until every replica runs a version with this feature before renaming a repository. Older replicas do not know aliases.
