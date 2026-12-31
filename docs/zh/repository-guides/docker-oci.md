# Docker / OCI 仓库使用指南

kkRepo 支持 Docker Registry HTTP API V2 和 OCI Distribution 的 `hosted`、`proxy`、`group`
仓库。Docker 客户端使用 registry `/v2/...` route，不使用普通制品的
`/repository/<repo>/...` URL。

## 创建仓库

| 用途 | Recipe | 推荐配置 |
| --- | --- | --- |
| 私有 image/artifact | `docker-hosted` | Blob store、write policy、connector/routing 配置 |
| 上游 pull-through cache | `docker-proxy` | Remote registry、凭据、缓存 TTL |
| 统一拉取入口，可选推送 | `docker-group` | 将接收推送的 Hosted 排在首位 |

Docker Hub 使用 `https://registry-1.docker.io/` 这类 registry endpoint；kkRepo 会处理官方
image 的客户端可见 `library` namespace 行为。

## 选择访问布局

共享入口部署把 kkRepo 仓库名放在 image path 第一个 segment：

```text
<host>:<shared-port>/<repo>/<image>:<tag>
```

仓库级 connector port 可以提供标准路径：

```text
<host>:<repo-port>/<image>:<tag>
```

选择一种布局，为 `/v2/` 配置 TLS 与反向代理转发，并把准确 host:port 提供给用户。Docker
image reference 中不要加入 `/repository/<repo>/`。

## HTTPS 连接器

Docker 仓库可以在不同端口分别启用 HTTP 和 HTTPS。在仓库表单中勾选 **启用 HTTPS 连接器**，
填写端口并选择 **TLS 配置**；留空使用部署默认配置。证书由部署统一管理，不在仓库表单中上传。
在所有副本配置相同的服务端证书和私钥：

```properties
spring.ssl.bundle.pem.registry.keystore.certificate=file:/run/secrets/registry-fullchain.pem
spring.ssl.bundle.pem.registry.keystore.private-key=file:/run/secrets/registry-key.pem
kkrepo.tls.default-bundle=registry
```

证书文件应包含服务端证书及中间证书链。也支持通过 Spring Boot
`spring.ssl.bundle.jks.<名称>.*` 配置 JKS/PKCS12；存在多个私钥时必须指定 `key.alias`。
主站可以独立设置 `server.ssl.bundle=registry` 复用证书，Docker HTTPS 不要求主站同时启用 HTTPS。
`KKREPO_TLS_DEFAULT_BUNDLE` 指定 Docker 默认配置，未设置时回退到 `server.ssl.bundle`。
入站证书与仅用于出站 CA 信任的 `KKREPO_TLS_CA_CERTIFICATES` 相互独立。

仓库 API 的 `docker` 配置示例：

```json
{
  "connectorEnabled": true,
  "connectorPort": 5000,
  "httpsConnectorEnabled": true,
  "httpsConnectorPort": 5443,
  "tlsBundle": "registry"
}
```

旧字段 `connectorEnabled` / `connectorPort` 仍然控制 HTTP。更新时省略字段会保留已有配置，
设置 `httpsConnectorEnabled=false` 关闭 HTTPS，设置 `tlsBundle` 为空字符串恢复部署默认配置。
数据库约束保证 HTTP/HTTPS 端口跨仓库唯一。容器端口映射、Service、防火墙和负载均衡需另外配置。

首次升级到此版本时，应暂停仓库配置写入，待所有副本升级完成后再恢复；旧版本不会维护新增的跨协议端口占用记录。

各副本默认每 5 秒从数据库读取已提交的配置，可通过 `KKREPO_DOCKER_CONNECTOR_REFRESH_INTERVAL_MS`
调整。因此在一个副本修改配置后，其他副本也会自动生效。`/internal/docker/connectors` 显示
**当前响应节点**的 ID、真实监听状态及证书指纹，`sequence` 是本节点刷新次数，不是集群配置版本。
保存成功不代表所有副本已经绑定端口；HTTPS 启动失败不会降级为 HTTP，其他端口仍可使用，失败的端口会重试。
更换协议或 TLS 配置引用会替换旧监听器，失败时该端口保持不可用，直至修正配置。
向新端口导入流量前应检查各副本状态。

`/internal/docker/tls-bundles` 向 Docker 管理员提供证书元信息，不返回私钥或密码。
所有副本必须部署相同名称和内容的证书配置。替换证书文件或 Secret 后，通过滚动重启生效；
附加连接器暂不支持证书自动热重载。由反向代理终止 HTTPS 时，仍可使用后端 HTTP 连接器，
并正确配置受信任转发头。`connectorPublicUrl` 是两个连接器共用的可选外部访问地址，
填写 HTTPS URL 不会开启 TLS。参见[反向代理配置](../nginx-reverse-proxy.md)。

## 登录、Push 与 Pull

共享入口示例：

```bash
docker login nexus.example.com
docker pull nexus.example.com/docker-proxy/library/alpine:3.20
docker tag alpine:3.20 nexus.example.com/docker-hosted/team/alpine:3.20
docker push nexus.example.com/docker-hosted/team/alpine:3.20
docker pull nexus.example.com/docker-group/team/alpine:3.20
```

Proxy 只读。Group 默认只读，管理员指定可写仓库前，推送返回 `405`。

CLI 和 CI 登录建议使用 user token，尤其是没有本地或 LDAP 密码的用户（OIDC 单点登录）。在 Browse 的 **My Token** 中选择 `UserToken` 域生成。与 Nexus user token 一样，它由 user code 和 passcode 组成，显示为 `<user code>:<passcode>`。用户名填写 user code，密码填写 passcode：

```bash
docker login nexus.example.com -u <user code>
# Password: <passcode>
```

所有发送 HTTP Basic 凭据的客户端都可以使用这对凭据。user token 拥有所有者的角色，包括当前 LDAP 或 OIDC 角色映射为所有者最近一次登录时验证的组授予的角色。它不能打开 UI session，也不能作为 bearer 或 API key header 使用。每个用户只有一个 token，且只能由所有者在已登录的会话中通过 **My Token** 生成或重置。管理员可以在 API key 列表中查看其元数据（user code、时间）并删除它，之后由所有者重新生成；管理员不能为其他用户创建、导入或重置 user token。重置或删除后，由旧 token 签发的 Docker bearer token 在所有副本上立即失效。多副本部署时，请在所有副本升级完成后再签发 user token，参见[升级和回滚](../production-hardening.md#升级和回滚)。


Browse 中复制的镜像引用只包含 registry 主机、可选端口、仓库路由路径、镜像名以及 tag 或 digest。
`docker pull`、`docker tag` 和 `docker push` 参数不应包含 `http://`、`https://` 或 Registry API
前缀 `/v2/`。全局搜索从共享数据库读取当前 Docker tag，已有镜像无需重新推送；仓库权限和
内容选择器权限仍然生效。支持按镜像名、tag 或 manifest digest 搜索，删除 tag 后搜索结果同步更新。

## 升级前检查 Docker 读取规则

**不兼容变更。** v1.9.0 拉取 `team/app:1.0` 时，内容选择器按镜像名 `team/app` 判断。
现在遵循 [Nexus 的 Docker 拉取规则](https://help.sonatype.com/en/content-selectors-and-docker.html)，
按仓库内的请求路径逐次判断，例如 `/v2/team/app/manifests/1.0` 和 `/v2/team/app/blobs/<digest>`。
新旧选择器使用同一规则，升级不会自动改写表达式。整仓库读取权限和仅按格式匹配的选择器无需调整。

升级前，检查授予 Docker `read` 的选择器，包括匿名账号使用的选择器。旧规则可能导致拉取返回 401，
也可能扩大读取范围。例如，`path != "/team/tool"` 无法继续排除该镜像的 manifest 和 blob。
建议改用明确列出允许范围的规则。以下示例只授权拉取。

- 只允许 `team/app` 时，将 `path == "/team/app"` 改为
  `format == "docker" and path =~ "^/v2/team/app/(manifests|blobs)/[^/]+$"`。
- 允许 `team/` 下的所有镜像时，将 `path =^ "/team/"` 改为
  `format == "docker" and path =~ "^/v2/team/.+/(manifests|blobs)/[^/]+$"`。
  其中 `.+` 要求命名空间后还有镜像名。只用 `path =^ "/v2/team/"` 还会匹配名为 `team` 的根镜像。

如需列出标签或查询 OCI 引用，还要匹配 `/v2/<image>/tags/list` 或 `/v2/<image>/referrers/<digest>`。
如果同一权限还包含写操作，可将 Docker `read` 拆到使用新选择器的独立权限中，原权限保留写操作。
先在预发布环境验证。所有副本升级完成后，用受限账号重新登录，分别试拉一个应允许和一个应拒绝的镜像。

## 只允许拉取根级镜像

要允许拉取 `app:1.0` 并排除 `team/app:1.0`，可以为指定仓库创建以下[内容选择器](../content-selectors.md)，只授予 `read`。

```text
format == "docker" and (
  path =~ "^/v2/[^/]+/(manifests|blobs)/[^/]+$" or
  path =~ "^/docker/manifests/[^/]+/sha256/[^/]+$"
)
```

第一条路径匹配客户端按标签或摘要读取的 manifest、配置和镜像层。独立端口和共享入口都使用
仓库内的 `/v2/<image>/...` 路径，共享入口的仓库名前缀在匹配前已移除。第二条路径用于在
预览中匹配已存储的 manifest。预览命中只说明资产可匹配，实际拉取还会逐个检查请求。
`docker login` 成功只表示身份验证通过。拉取无需额外授予 `browse`，此示例也不授予列出标签、推送或删除权限。

如需匿名拉取，将该角色分配给匿名账号并启用匿名访问。检查账号的所有角色，包括已登录用户的默认角色。
其他角色授予的全仓库读取权限仍然有效。

## 使用一个 Group 连接器推送和拉取

在「组成员」中将直属 Docker 托管仓库移到首位，再从「可写仓库」中选中它。只需给 Group 开启 5000 端口，
成员仓库无需额外开端口。也可以在创建或更新仓库时提交以下配置。

```json
{
  "group": {
    "memberNames": ["docker-hosted", "docker-proxy"],
    "writableMember": "docker-hosted"
  }
}
```

```bash
docker login reg.example.com:5000
docker tag team/app:v1 reg.example.com:5000/team/app:v1
docker push reg.example.com:5000/team/app:v1
docker pull reg.example.com:5000/team/app:v1
docker pull reg.example.com:5000/library/alpine:3.20
```

- 关闭推送时，提交成员列表并将 `group.writableMember` 设为 `null`。排序不会自动改选写入目标。
  单独更新成员列表时，不能移除已指定的写入目标或将其移出首位。
- 推送需要同时拥有 Group 和目标 Hosted 的写入权限，遵循 Hosted 的写入策略。跨镜像挂载还会检查
  来源读取权限。建议将推送权限限定在私有镜像路径，避免覆盖上游同名标签的读取结果。
- 每个副本都根据共享上传会话校验当前写入目标。切换目标后需要重新上传。客户端始终使用 Group 地址。
- 客户端跳过 Group 中已存在的镜像层时，发布 manifest 会在目标仓库建立有效引用。跨存储时会复制并校验内容。
  此操作需要 Group 读取权限和添加 blob 的权限。引用缺失时发布失败。
- Group 的 Registry `DELETE` 仅用于取消上传。删除已发布的引用时，请在 Browse 中选择对应 Hosted。
  删除后，Group 可能从其他成员读到同名 tag。

## 从代理仓库导入镜像

在管理后台的 **仓库 → Docker Registry → 导入镜像** 中，选择一个在线 Docker 代理仓库和一个在线 Docker 托管仓库。上游地址、登录凭据、路由规则和缓存策略沿用源代理配置。使用私有 Registry 时，先在代理仓库中配置只读凭据。

1. 填写镜像路径（例如 `library/alpine`）和单个标签（例如 `3.21`）。目标路径可填 `base/alpine`，留空沿用源路径。
2. 预览托管仓库中的目标路径和源清单摘要。预览可能填充源代理缓存，遵循其有效期和上游不可用时的回退策略。目标仓库不会被写入。
3. 核对后确认。操作会重新检查摘要，复制索引中所有平台的配置、层和清单，最后发布同一个标签。目标摘要相同则跳过，其他已有标签均不覆盖。

此操作需要 Docker 管理编辑权限、源路径读取权限，以及目标路径读取、新增和编辑权限。导入支持 SHA-256 的 Docker schema 2 和 OCI 镜像，单份清单最多 8 MiB，嵌套最多 8 层，共最多 4096 个关联对象。独立的签名和其他反向引用不随镜像复制。

每次确认同步处理一个标签，不创建后台任务。大镜像可能超过反代请求超时。请求中断后先重新预览，其他副本也能检查已发布的标签。未完成的传输可能留下无标签清单和可复用层，按仓库清理策略处理。

## 仓库行为

- Hosted 支持 blob upload session、manifest、tag、cross-repository blob mount 和 OCI referrer。
- Blob 按 content address 安全共享，repository-level reference 仍是鉴权与生命周期状态的事实
  来源。
- Proxy 缓存上游 manifest/blob，并保持 digest 校验。
- Group 按成员顺序解析 manifest。可写 Group 始终优先查询指定的 Hosted，即使当前副本之前在 Proxy 命中过同名 tag。
- Browse 与 Search 展示 manifest、tag、media type、platform、blob 和 referrer metadata。

## 清理与安全

管理员可以在 Browse 中选中 tag 或 manifest digest 并删除，每次只移除选中的引用。
删除 digest 条目会保留已有 tag 及其可下载的 manifest 内容，与 Nexus 管理界面的资产删除行为一致。
没有 tag 或 digest 条目引用内容后才释放内容，共享 blob 仍受保护；重新推送会恢复 digest 条目。
Registry V2 的 digest 删除仍会移除 manifest 及其全部标签。Docker 镜像和命名空间目录
不是删除目标，API 会拒绝目录路径。从 group 发起删除时只影响选中的成员；删除 proxy
内容只清理本地缓存，后续仍可从上游重新获取。Browse 管理删除遵循门户的管理员权限规则，
独立于 Registry V2 写入策略。

删除和 cleanup 会区分 tag、manifest 与共享 blob reference，不能直接从 blob storage 删除
对象。先执行 cleanup preview，并由引用计数判断 blob 何时不再被引用。安全扫描应面向已提交
manifest 与 layer 集合，而不是未完成的 upload session。

## 排障

先运行 `curl -I https://<host>/v2/` 检查认证 challenge。私有 registry 登录前返回 `401`
是正常行为；登录后持续 `401` 通常表示广告的 realm/service 与客户端可见 host 不一致。
反向代理后的 push 失败常见于 request body 限制、timeout 或 upload-session location 转发错误。

Docker proxy 会在获取或刷新 bearer token 前释放上游 401 challenge 占用的连接，token realm
与 registry 同主机时也适用。每个副本独立维护可重建的出站连接池。等待连接池分配连接的默认
超时为 10 秒，可通过 `KKREPO_OUTBOUND_PROXY_CONNECTION_REQUEST_TIMEOUT_MS`（毫秒）调整。
该配置适用于所有直连和经过出站代理的 HTTP 请求，与 TCP 建连超时及响应/下载超时相互独立。

### 慢对象存储与上传事务

Docker 分块接收、对象存储读写和摘要校验在数据库事务外执行。短事务读取共享的上传偏移量和分块序号，发布前再次锁住会话行核对两者；blob 元数据、可选的最后一个分块和会话完成状态原子提交。慢 S3/OSS 传输因此不会在整个传输期间占用数据库连接。

各副本通过共享会话和不可变分块对象协调。复用 blob 时，已校验数据会暂存到本地，并在发布事务内重新查询、锁住有效 blob 行；若原记录已被删除或 GC 回收，则回滚这次发布，在事务外写入新对象后重新提交。本地暂存可丢弃，节点故障后仍可从共享上传分块重试。并发追加会使旧操作读取的偏移量或序号失效，取消或过期会阻止迟到请求发布。追加竞争失败的请求返回 `BLOB_UPLOAD_INVALID`（416），客户端可查询最新上传状态后续传。数据库事务重试复用已校验的数据，不重复传输。失败操作会尝试清理自己尚未发布的对象；提交确认丢失时先核对持久化引用，避免误删。此机制不修改 Hikari 泄漏检测阈值，也不取代进程或存储故障后的孤立对象核对清理。

## 相关文档

- [Docker / OCI 客户端配置示例](../client-recipes.md#docker--oci)
- [兼容性矩阵](../compatibility-matrix.md#仓库格式矩阵)
- [OCI Distribution Specification](https://github.com/opencontainers/distribution-spec/blob/main/spec.md)
