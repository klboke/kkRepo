# Nexus 迁移说明

本文说明从 Nexus Repository 迁移到 kkrepo 的准备条件、执行顺序、增量迁移和域名切换方式。

kkrepo 兼容 Nexus 的 `/repository/<repo>/...` URL 布局、客户端协议行为和权限认证模型。迁移完成后，只需要把原 Nexus 域名指向 kkrepo，Maven、npm、PyPI、Go、Helm、Cargo/Rust、Dart/Pub、Composer/PHP、Terraform、Swift Package Registry、Ansible Galaxy、Conda、APT/Debian、Alpine/APK、R/CRAN、NuGet、RubyGems、Yum 等已被迁移流程覆盖的非 Docker 客户端配置不需要修改。Docker / OCI 使用 Registry HTTP API V2 的 `/v2/...` 路由；切换 Docker 客户端时需要保持仓库名和 connector/path-based routing 入口一致。

## 复用 Nexus 的 Terraform 配置

使用 `sonatype-nexus-community/sonatyperepo` 管理 Nexus 时，可以保留 Provider 和资源地址。
[已验证的范围和示例](../../compat-test/nexus-management-mapping.md)基于 1.23.0 和 1.24.0。Terraform 负责管理配置，制品数据仍需单独迁移。

1. 暂停自动执行 apply，安全备份状态文件。核对目标资源名称、存储类型、角色授权以及反向代理保留的响应头。按仓库格式预先建立对应的清理策略。修改策略绑定后，定时清理会暂停，需由管理员核对目标仓库后重新启用。
2. 使用独立工作目录和本地状态，复制源端状态或导入目标端已有资源。将 Provider 指向 kkRepo，单独提供只写凭据。本地用户在 Nexus 接口中的来源为 `default`。
3. 执行 `terraform plan -detailed-exitcode`。如果出现意外新增、替换或删除，先核对权限和配置差异。确认计划符合预期后再切换自动化任务。配置一致时退出码应为 0。

### Nexus 仓库配置的兼容范围

以下规则适用于 `/service/rest/v1/repositories/` 下按格式和类型创建、更新仓库的 POST 和 PUT 请求。
请求成功或 Terraform 计划无差异，只能说明配置兼容。原部署若依赖 Sonatype Firewall 或复制能力，
切换前需单独确认这些能力的替代方案。

| 字段 | Hosted | Proxy 和 Group |
| --- | --- | --- |
| `component.proprietaryComponents` | 保存布尔标记并在读取配置时返回。PUT 省略该字段会重置为 `false`。Ansible Galaxy 与 Nexus 一致，忽略标记并返回 `component: null`。 | 传入 `true` 返回 HTTP 400。 |
| `replication.preemptivePullEnabled` | 忽略，读取配置时不返回。 | 传入 `true` 返回 HTTP 400。 |
| `firewall.mode` | 忽略，读取配置时不返回。 | 传入 `DISABLED` 以外的模式返回 HTTP 400。 |

专有组件标记仅用于配置回读，不提供命名空间冲突防护。这些字段不会开启预拉取复制、Sonatype Firewall、
IQ 或制品隔离，也不会修改 kkRepo 自身的扫描策略。管理 Ansible Galaxy 时，若自动化工具要求写入和回读
的值一致，请省略 `component` 配置块。

## 仓库数据范围与格式边界

- **默认范围：** 仓库数据迁移默认扫描 hosted 仓库。如需迁移源端作为历史备份或回源缓存使用的 proxy 仓库，必须在迁移页面的 `Optional proxy repositories` 中显式填写仓库名。
- **可选 proxy cache：** Cargo / Rust、Dart / Pub、Nexus 原生 Composer、Terraform 和 Ansible Galaxy proxy cache 仅在显式选择且 source profile 接受为 `FULL` 时迁移。未知 schema、community plugin、不支持的产品能力和旧 OrientDB-only shape 均 fail closed。
- **Cargo / Rust：** kkrepo 保留 `/repository/<repo>/...` sparse registry URL。仅当 preflight 能证明 Cargo content model fingerprint 时，才接受 datastore 时代 Nexus H2/PostgreSQL 源端的 hosted 数据。
- **Dart / Pub：** kkrepo 保留 `/repository/<repo>/...` hosted URL。Nexus 3.92.0 Pub hosted 数据仅在 preflight 能证明 Pub content model 时接受；proxy cache 还要求显式选择且 plan 为 `FULL`。
- **Composer / PHP：** Nexus 原生 Composer 是 3.75.0+ Pro proxy-only 能力。迁移保留 `/repository/<repo>/...` Composer 2 proxy 语义；未显式选择 proxy 时只迁移配置，不迁移 cache。不会根据 Nexus 源端推断 kkrepo 自有的 Composer hosted/group 仓库。
- **Swift Package Registry：** 元数据迁移识别 `swift-hosted`、`swift-proxy`、`swift-group`，保留 proxy TTL 和有序成员。Hosted archive、checksum 和默认/版本化 manifest 仅对 Nexus 3.92.x-3.94.x 且 datastore fingerprint 能证明预期 Swift content shape 的源恢复。可选 CMS signature、原始 release metadata 和 repository URL mapping 仅在源导出实际包含时保留；原生 Nexus 3.94 虽接受这些发布字段，但不会持久化或重新暴露，因此迁移不会伪造。版本超出范围、未知 profile 或 shape 漂移都会生成 `NEEDS_MANUAL_ACTION`；proxy cache 不会作为 hosted publication 重放。
- **Terraform：** 元数据迁移识别原生 `terraform-hosted`、`terraform-proxy`、`terraform-group` recipe，并保留 `/repository/<repo>/v1/modules/...` 与 `/v1/providers/...` 服务基址。独立 proxy-cache writer 按 Nexus 公开 path 恢复可识别的 module/provider archive，不创建 hosted publication 或 signing state。已恢复的 module 可在本地完成 download discovery；Provider metadata 从已配置上游重建并校验 route、validator、checksum manifest 和 signature snapshot，再在该 metadata 有效期内固定缓存。
- **Ansible Galaxy：** 元数据迁移识别 `ansiblegalaxy-hosted`、`ansiblegalaxy-proxy`、`ansiblegalaxy-group`，保留 remote、TTL、online、write policy、有序成员和 `/repository/<repo>/` Galaxy v3 base。Hosted collection 与显式选择的 proxy cache 仅对 Nexus 3.93.x-3.94.x 原生源恢复，且 datastore fingerprint 必须证明预期 collection identity 与完整性 shape。版本未知、fingerprint 不完整、checksum/manifest 缺失或 shape 漂移都会生成 `NEEDS_MANUAL_ACTION`。完整 collection archive 及其 `MANIFEST.json`/`FILES.json` 保留在 blob storage；关系数据库只存有上限的 metadata 投影、hash、引用、task 和 binding。
- **Conda：** 元数据迁移识别 `conda-hosted`、`conda-proxy` 和 `conda-group`，保留 remote、TTL、online、write policy 与有序成员。Hosted `.tar.bz2`/`.conda` package 只对 Nexus 3.92.x-3.94.x 且 datastore fingerprint 能证明预期 Conda package shape 的源恢复。源端生成的 repodata/channeldata 会被过滤并在目标端重建。未知 profile、shape 漂移、不支持的 asset 或无法证明 package identity 时生成 `NEEDS_MANUAL_ACTION`；不会把 proxy package cache 当作 hosted content 重放。
- **APT / Debian：** 元数据迁移识别 `apt-hosted` 和 `apt-proxy`，保留 distribution policy、passthrough/re-sign 模式、remote、TTL、online 和 write policy。Hosted `.deb` 仅对 Nexus 3.92.x-3.94.x 且 datastore fingerprint 能证明 canonical package path、APT attributes 与 SHA-256 的源恢复；源端生成的 `dists/` metadata 会过滤并重建。Private signing key 绝不静默复制，受影响目标会保持 offline 并报告 `NEEDS_MANUAL_ACTION`，直到管理员显式导入预期 key。未知 profile/shape 漂移 fail closed；proxy cache 默认不选择。
- **Alpine / APK：** 元数据迁移识别 Nexus 3.94 原生 `alpine-hosted`、`alpine-proxy` 和 `alpine-group` definition，保留 remote/TTL/negative cache、online/write policy 和有序 member。Hosted APK v2 仅在精确 datastore fingerprint 能证明四段 canonical package path、Alpine attributes、component identity 与 SHA-256 时恢复；源端生成的 `APKINDEX.tar.gz` 会过滤并重建。Private signing key 绝不静默复制，本地签名的 hosted/proxy/group 目标保持 offline 并报告 `NEEDS_MANUAL_ACTION`，直到管理员显式导入预期 PKCS#8 RSA key。未知版本/shape 与 APK v3 数据 fail closed；proxy cache 默认不选择。
- **R / CRAN：** 元数据迁移识别 Nexus 3.94 原生 `r-hosted`、`r-proxy` 和 `r-group` definition，保留 remote/TTL、online/write policy 与有序 member。Hosted source package 仅在精确 datastore fingerprint 能证明规范 `src/contrib` path、typed package/version identity、size 与 checksum 时恢复；源端生成的 `PACKAGES.gz`、proxy projection、group binding 和 lease 在目标端重建。未知版本/shape 与不可验证内容 fail closed；proxy cache 默认不选择。
- **Proxy credential：** 可恢复的源端 secret 会加密写入目标。如果 Swift 或 Ansible proxy secret 被遮蔽或缺失，迁移会把目标 proxy 创建为 offline，不写入占位 credential，需管理员显式补齐。

## 迁移流程概览

迁移按以下顺序执行：

| 顺序 | 后台入口 | 操作 | 结果 |
| --- | --- | --- | --- |
| 1 | 源 Nexus | 开启 Script REST API 脚本创建能力 | kkrepo 可以读取普通 REST API 无法直接提供的源端数据 |
| 2 | Nexus Metadata | 先执行 `Run preflight`，确认无阻塞问题后执行 `Run migration` | 迁移用户、角色、权限、blob store、repository 定义等系统元数据 |
| 3 | Nexus Repository Data | 执行 `Sync metadata` | 扫描源 Nexus hosted 仓库资产，生成仓库数据迁移任务 |
| 4 | Nexus Repository Data | 执行 `Sync packages` | 迁移真实 blob/package 数据到 kkrepo |
| 5 | Nexus Repository Data | 上线前按需重复增量 `Sync metadata` 和 `Sync packages` | 迁移切换窗口内新增或更新的数据 |
| 6 | DNS 或反向代理 | 把原 Nexus 域名指向 kkrepo | 客户端无感切换到 kkrepo |

## 迁移前准备

- 确认 kkrepo 已经部署并连接生产 MySQL 或 PostgreSQL。
- kkRepo 使用目标端名为 `default` 的 Blob 存储作为配置模板，为 Nexus 中的各个 Blob 存储创建同名存储。生产环境建议使用 OSS/S3。
- 确认源 Nexus 账号具备迁移权限，建议直接使用源 Nexus admin 账号。
- 在源 Nexus 开启脚本能力，详见下方“源端脚本能力配置”。
- 建议迁移窗口内保留源 Nexus 可访问，方便多轮增量同步和回查。

## 元数据迁移

进入 kkRepo 后台 `/admin/` 的「Nexus 元数据」页面。若目标端缺少 `default`，点击「创建 Blob 存储」，在弹窗中完成配置。名称已预填，已填写的源端信息会保留。在其他页面创建后，可点击「刷新」重新检查。

「已配置」表示目标端存在 `default`。可在「仓库 > Blob 存储」检查读写状态。填写源 Nexus 地址、用户名和密码后即可预检。

1. 点击 `Run preflight`，检查脚本能力、账号权限、repository/blob store/security 配置和不支持项。
2. 根据 preflight 结果处理阻塞问题，例如脚本能力未开启、账号权限不足、部分用户密码 hash 无法补偿等。
3. 点击 `Run migration`，迁移用户、角色、权限、realm、anonymous、blob store、repository 定义等系统元数据。

仓库数据迁移依赖目标 repository 和 blob store 已经存在，因此必须先完成 `Nexus Metadata` 迁移，再执行 `Nexus Repository Data` 迁移。

## 仓库数据迁移

仓库数据迁移在 kkrepo 后台 `/admin/` 的 `Nexus Repository Data` 页面执行，分两步：

1. 先迁移仓库元数据：扫描源 Nexus hosted 仓库中的 component、asset、路径、大小、content-type、时间戳和 blob 引用等信息，在 kkrepo 已选择的共享关系数据库中生成迁移任务。
2. 再迁移 blob 真实数据：按迁移任务下载源 Nexus asset 内容，并写入 kkrepo 的目标 blob store。

各格式的迁移资格、proxy cache 选择、fail-closed 行为和存储边界见[仓库数据范围与格式边界](#仓库数据范围与格式边界)中的列表。

### 第一次迁移

第一次迁移仓库数据时，`Metadata since` 不用选择，保持为空即可。这样会扫描源 Nexus 中所有可迁移的 hosted 仓库数据。

执行步骤：

1. 填写 `Source URL`、`Source username` 和 `Source password`。
2. 根据源 Nexus 规模调整 `Page size` 和 `Concurrency`；如果仓库数据量较大，建议把 `Concurrency` 从默认 `8` 调整到 `32`。
3. 保持 `Metadata since` 为空。
4. 开始前选择是否启用 `Validate asset size`。启用后，worker 会将下载文件的大小与源端记录的大小进行比较；取消勾选会跳过这项通用检查。Nexus 按请求动态生成的元数据不做大小检查，包括 npm 包元数据、Composer 根元数据和 RubyGems 依赖索引。点击 `Sync metadata` 创建任务时会保存该选择，之后再修改复选框，对该任务的 `Sync packages` 和重试都不起作用。Yum 还有始终生效的[额外检查](#yum-元数据校验与恢复)。
5. 点击 `Sync metadata`，扫描全部仓库元数据。
6. 元数据扫描完成后，点击 `Sync packages`，迁移 blob 真实数据。
7. 如有失败项，处理源端权限、网络或存储问题后点击 `Retry failed`。它会将失败资产重新入队并启动 worker。
8. 等待 **Status** 变为 `finished`。

`Sync metadata` 只发现和记录待迁移资产，不会下载真实 blob。真实包文件由 `Sync packages` 迁移。

`Package progress` 统计已处理的文件，其中包括失败的文件，因此 100% 不代表迁移已成功或已完成。对于 Yum hosted 仓库，最后一个文件处理完后还会执行最终检查：**Status** 保持 `running`，**Phase** 显示 **Verifying**。

### Docker 仓库端到端验证

Docker / OCI 仓库迁移也走 `Nexus Repository Data` 两步流程。为了避免本地验证误扫所有 hosted 仓库，可以在请求中指定 `repositories` 或 `repositoryNames`，只迁移目标 Docker hosted 仓库。

本地参考 Nexus 默认使用 `http://localhost:28090/`：

```bash
scripts/docker-compat/migration-e2e.sh
```

该脚本会向源端 `docker-hosted` 推送一个测试镜像，只迁移这个 Docker hosted 仓库的 metadata 和 blob 数据，然后从 kkrepo Docker connector 拉取同一镜像并校验 digest。

### Swift 迁移 E2E 边界

当前 Swift 迁移 workflow 使用 Nexus 3.94 fixture，并运行以下源/目标数据库 lane：

| Nexus 源元数据 | kkrepo 目标 |
| --- | --- |
| Datastore H2 | MySQL |
| Datastore PostgreSQL | MySQL |
| Datastore PostgreSQL | PostgreSQL |

每个 lane 都先向 Nexus 发布带签名、metadata 和 repository URL 的 archive，再校验 Nexus 3.94 的真实持久化边界：archive 原始字节和 checksum 保留、默认 manifest 被导出、版本化 manifest 从 archive 重建，源 blob 时间作为 `publishedAt`。Nexus 3.94 不持久化上传的签名、原始 metadata 和 repository URL，因此目标 release 必须保持 unsigned，且不得伪造 metadata 或 identifier mapping。矩阵同时校验跨副本读取、restart/resume、精确行数幂等、proxy secret fail-closed 与目标端显式补齐 credential；独立 writer contract 证明源导出确有可选字段时会原样保留。3.92.x-3.94.x 的版本/shape gate 由 source-profile contract 覆盖；该 live 矩阵不代表支持范围外版本或未识别 datastore shape。

### Conda 迁移 E2E 边界

Conda 复用现有迁移 workflow，不新增独立 job。矩阵覆盖 PostgreSQL metadata 的 Nexus 3.92.0，以及 H2/PostgreSQL metadata 的 Nexus 3.94.0；kkrepo 目标同时覆盖 MySQL 和 PostgreSQL。

每个启用 lane 都会在 Nexus 创建原生 Conda hosted/proxy/group definition、发布可安装 package 并校验源端 `repodata.json`，随后执行 migration preflight 与 package sync。验收覆盖 recipe 配置和 member 顺序、package 原始字节/SHA-256、目标端重建 repodata、通过迁移后 group 执行真实 `conda search/create/list`、协议表精确行数、restart/resume 幂等，以及具备第二目标副本的 lane 中的跨副本读取。Nexus 生成的 repodata/channeldata 不会作为 package content 复制。

### APT 迁移 E2E 边界

APT 复用 Nexus 3.92 PostgreSQL 与 Nexus 3.94 H2/PostgreSQL 代表源 lane，并覆盖 MySQL/PostgreSQL 目标。每个启用 lane 创建原生签名 hosted 仓库和可安装 `.deb`，验证真实 datastore fingerprint，确认 preflight 不转移 key material 且目标保持 offline，然后按 checksum 恢复 package、显式导入临时测试 key、重建 Release/InRelease/Packages 并执行真实 `apt` 安装。可用时同时校验协议表行数与跨副本读取；源端生成 metadata 不会复制。

### Alpine 迁移 E2E 边界

Alpine 在 Nexus 3.94 H2/PostgreSQL 代表 lane 运行，并覆盖 MySQL/PostgreSQL 目标。每个启用
lane 创建原生签名 hosted/proxy/group definition，发布可安装的 APK v2 dependency graph，校验
源端 index 签名与 package bytes，并在接受 content migration 前证明精确 datastore shape。目标在
临时源 key 被显式导入前保持 offline 且 signing-key 表为零；随后重建 `APKINDEX.tar.gz` 并运行
真实 apk-tools `update/add/info`。矩阵还校验精确 package checksum、协议表行数、生成 index 过滤、
job resume/idempotency，以及具备第二目标副本时的跨副本读取。

### 增量迁移

第二次及后续迁移时，可以指定 `Metadata since` 做增量迁移。`Metadata since` 会按源 Nexus asset/blob 的更新时间过滤，只扫描该时间之后新增或更新的资产。

建议在切换前至少再执行一轮增量：

1. 在 `Metadata since` 选择上一次迁移开始时间，或选择略早于上一次同步完成时间的时间点，保留少量重叠窗口。
2. 点击 `Sync metadata`，扫描增量仓库元数据。
3. 点击 `Sync packages`，迁移增量 blob 真实数据。

已有 tarball 等不可变资产路径会被识别并跳过。npm 包元数据（packument）会在每个发现它的新迁移任务中
重新拉取，即使目标端已存在同一路径，也会刷新版本列表和 dist-tags，而不重复复制已有 tarball。
续跑同一个任务时，已经完成的条目仍保持完成状态。

新任务也会刷新 Yum 的 `maven-metadata.xml` 及其校验和文件，详见 [Yum 元数据校验与恢复](#yum-元数据校验与恢复)。

如果 npm 仓库的 Browse 中存在某个版本，但 packument 中缺失该版本，升级到包含 npm 迁移刷新修复的版本后，
清空 `Metadata since`，通过 `Sync metadata` **新建任务**，然后执行 `Sync packages`。无需删除目标仓库。
完成后检查 `/repository/<repo>/<package>` 中的缺失版本、dist-tags，并运行 `npm pack <package>@<version>`。
迁移以源 Nexus 的 npm 元数据为准，切换前应继续向 Nexus 发布。如果目标端已经接受独立发布，
重新同步前应保留仅存在于目标端的包元数据。

对于其他需要替换已有资产的迁移修复，如需重新导入受影响内容，需要准备与源同名的空目标仓库。替换目标仓库前，
先保留仅存在于目标端的数据；随后清空 `Metadata since`，通过 `Sync metadata` 新建任务，
再执行 `Sync packages`。对已有目标仓库新建任务仍会跳过已有路径，`Retry failed` 只重试失败项。
PyPI 包迁移会登记项目和根 Simple 索引的重建任务；待队列处理完成后，应验证项目索引和 `pip install`。

### 中断和续跑

迁移任务、仓库扫描游标、asset 状态和失败信息都存储在共享数据库中。迁移过程中如果 kkrepo 重启、网络中断、源 Nexus 短暂不可用或页面关闭，可以继续执行：

- 仓库元数据扫描中断后，点击 `Continue metadata` 继续扫描。
- blob 真实数据迁移或最终检查中断后，重新点击 `Sync packages` 继续。没有可重试的失败资产时也使用此操作。
- 解决资产失败的原因后，点击 `Retry failed`。它会将失败资产重新入队并启动 worker，通常无需再点击 `Sync packages`。如果点击时该任务的 worker 已在运行，并且它停止后仍有待处理项，请点击 `Sync packages`。
- Yum hosted 仓库请参阅 [Yum 元数据校验与恢复](#yum-元数据校验与恢复)。

重复点击 `Sync packages` 会重新校验目标仓库并继续处理，已启用的任务无需重复写入开关。多个副本通过共享数据库分别领取资产。每项资产成功或最终失败时，资产状态和仓库计数在同一事务中更新。仓库队列处理完毕或失败资产重新入队时，系统会重新核对计数。

元数据扫描按页保存游标和计数，在最后一页核对整个仓库。增量扫描时，一页里可能没有变更，扫描仍会继续推进。旧副本返回的页面不能覆盖已经推进的游标。

下载中的资产每 100 秒续租一次。租约按数据库时间计算，最后一次续租后 5 分钟到期。实例中断后，若立即继续仍有资产显示处理中，请在租约到期后再点一次 `Sync packages`。若最后一次尝试的租约已到期，下一次扫描队列时会将该资产标记为失败，可通过 `Retry failed` 重新入队。

迁移设计为可中断、可继续。续跑任务时，已完成的条目保持完成状态；新建任务会按上述规则刷新发现的 npm packument。

### Yum 元数据校验与恢复

**下载。** 只要源端有记录，Yum `maven-metadata.xml` 就必须与源端记录的大小和 SHA-256 一致。此检查适用于 hosted 仓库和
proxy 备份，取消勾选 `Validate asset size` 时也会执行。如果不一致，worker 会重新读取源端元数据：源端有更新的文档时导入新文档，
响应与当前文档不匹配时则拒绝。

**最终检查。** 如果源端在迁移期间发布新版本，目标端的 `maven-metadata.xml` 与其 MD5、SHA-1、SHA-256 或 SHA-512 文件可能来自
两个不同版本，在任务运行期间可能不一致。最后一个文件处理完后，`Sync packages` 会将任务中涉及的每个文档与其校验和文件比对，并替换
内容仅为长度正确的摘要但与文档不匹配的文件。其他校验和文件保留源端字节，例如带有换行符或后缀为大写的文件。如果同一仓库的多个任务
重叠，在最后一个任务完成后这些文件会保持一致。Proxy 备份始终保留源端字节，不执行最终检查。

| Status | Phase | 含义与操作 |
| --- | --- | --- |
| `running` | **Verifying** | 最终检查正在运行，请等待。 |
| `running`，进度 100% | **Running** | 如果一直没有变化，说明最终检查已停止。请解决原因后再次点击 `Sync packages`。如果数据库能够保存，`Error` 列会显示原因；日志中也有记录。 |
| `finished_with_failures` | **Completed with failures** | `Error` 列显示第一个失败的文件及原因。点击 `Retry failed` 重新导入失败的文件。如果错误提示该文件不属于此任务，且重试无法修复，请在目标端恢复其内容或将其删除，然后点击 `Retry failed`。如果任务中的文件在源端已不存在，请先在源端恢复该文件再重试。 |
| `finished` | **Completed** | 所有文件均已处理，导入和最终检查均无失败。 |

**任务中断。** worker 停止后，这些文件可能不一致。请等待租约到期，即最后一次续租后 5 分钟；在此之前，**Phase** 可能仍显示
**Verifying**。然后在同一任务中再次点击 `Sync packages`，即使任务显示 `finished` 也适用。任务会导入剩余文件，并重新执行最终检查。

**重复点击。** 同一任务中，每个 Yum hosted 仓库同时只允许一个副本执行最终检查。检查期间，如果再次点击
`Sync packages` 的请求到达正在执行该任务的副本，该副本会把本轮收到的多次请求合并为一次追加执行，届时会重新检查
已完成的 Yum hosted 仓库。其他副本会跳过租约仍有效的检查。追加请求只保存在当前副本中，如果它中途停止，请在租约到期后再次点击。

**持续写入。** 如果其他任务不断替换相同的文件，最终检查会在有限次数的尝试后停止，并在 `Error` 列显示原因。其他任务完成后，请再次点击
`Sync packages`。

如果无法再使用该任务，请清空 `Metadata since`，通过 `Sync metadata` **新建任务**，然后执行 `Sync packages`。

## 域名切换

切换流量前，请等待 **Status** 变为 `finished` 并处理所有失败项。进度达到 100% 并不足够，因为其中包括失败的文件，而且最终检查可能仍在运行。

全量迁移和最终增量迁移完成后，检查关键仓库的 browse/search、包下载、checksum 和常用客户端拉取行为。

确认无问题后，把原 Nexus 域名通过 DNS 或反向代理指向 kkrepo。由于 kkrepo 兼容 Nexus 的 `/repository/<repo>/...` URL 布局、客户端协议和权限认证模型，对于已迁移的仓库格式，客户端不需要修改 Maven settings、npm registry、PyPI index-url、Go GOPROXY、Helm repo、Cargo sparse registry URL、Pub hosted URL、Composer repository URL、Terraform `host.services` URL、Swift registry base、Ansible Galaxy server URL、Conda channel URL、APT source URL、Alpine repository URL 等配置。APT 与 Alpine 客户端应继续信任管理员在目标端显式导入的同一 signing identity。

切换完成后，建议保留源 Nexus 一段观察期，并在确认不再需要补偿迁移后关闭源端脚本能力。

## 源端脚本能力配置

从 Nexus 迁移到 kkrepo 前，源端 Nexus 需要允许通过 Script REST API 创建并执行临时 Groovy 脚本。

kkrepo 迁移流程会在源 Nexus 端临时创建脚本，用于补偿 Nexus 普通 REST API 无法直接读取的数据，例如本地用户 password hash、API key 兼容信息，以及 hosted 仓库资产分页发现。脚本执行完成后，kkrepo 会尝试删除临时脚本。

格式类 API key（npm、NuGet、RubyGems、Cargo、Pub 等）会被迁移。Nexus Repository Pro 的 user token（User Token Realm，商业授权功能）在当前版本不会迁移；preflight 和迁移报告会列出受影响的用户和 token 数量，并将迁移标记为未完成。如果源端存在 3.71 之前的 `user_token` 表但导出无法读取，token 数量会报告为未知（未验证），迁移同样标记为未完成。只检查 Nexus 所在 schema 中的该表。由于 Nexus 可能加密存储所有者，只有与源端用户匹配的所有者才会列出，其余所有者标记为未验证。切换后用户需要在 Browse 的 **My Token** 中生成新的 kkrepo user token。Pro token 的迁移另行跟踪。

### 适用范围

- Nexus Repository 3.21.2 及以上：Groovy scripting 默认关闭，需要显式开启。
- Nexus Repository 3.21.1 及以下：脚本功能默认开启，但仍需要执行迁移的账号具备对应权限。

即使只做迁移 preflight，也建议先开启脚本创建能力。否则本地用户密码 hash 无法自动补偿，迁移结果会输出需要重置密码的用户清单；仓库数据迁移也无法创建用于读取源端资产元数据的临时脚本。

### 开启方式

在源 Nexus 的数据目录配置文件中增加以下配置：

```properties
nexus.scripts.allowCreation=true
```

配置文件位置是：

```text
$data-dir/etc/nexus.properties
```

常见部署路径示例：

| 部署方式 | 常见配置文件路径 |
| --- | --- |
| Docker | `/nexus-data/etc/nexus.properties` |
| tar/zip 或服务化部署 | `<nexus-data>/etc/nexus.properties` |

如果文件不存在，可以创建该文件；如果文件已存在，直接追加配置。修改后必须重启源 Nexus，配置才会生效。

### Docker 示例

进入源 Nexus 容器：

```bash
docker exec -it <nexus-container> sh
```

追加配置：

```bash
printf '\nnexus.scripts.allowCreation=true\n' >> /nexus-data/etc/nexus.properties
```

退出容器后重启 Nexus 容器：

```bash
docker restart <nexus-container>
```

### Kubernetes 环境变量示例

如果 Nexus 通过 Kubernetes 部署，也可以通过 `INSTALL4J_ADD_VM_PARAMS` 增加 JVM system property：

```yaml
- name: INSTALL4J_ADD_VM_PARAMS
  value: '-Xms8G -Xmx8G -XX:MaxDirectMemorySize=8192M -Djava.util.prefs.userRoot=/nexus-data/javaprefs -Dnexus.scripts.allowCreation=true'
```

修改 Deployment/StatefulSet 后，需要重启或滚动更新源 Nexus Pod，使新的 JVM 参数生效。

### 非容器部署示例

找到 Nexus 数据目录后编辑：

```bash
vi <nexus-data>/etc/nexus.properties
```

加入：

```properties
nexus.scripts.allowCreation=true
```

然后按你的部署方式重启 Nexus 服务，例如：

```bash
systemctl restart nexus
```

### 验证

使用具备管理员权限的账号访问源 Nexus 的 Script REST API：

```bash
curl -u '<admin-user>:<admin-password>' \
  -H 'Content-Type: application/json' \
  -X POST 'http://<nexus-host>:8081/service/rest/v1/script' \
  -d '{
    "name": "kkrepo-script-check",
    "type": "groovy",
    "content": "return \"ok\""
  }'
```

如果返回 204、200 或 201 一类成功响应，说明脚本创建能力可用。随后清理测试脚本：

```bash
curl -u '<admin-user>:<admin-password>' \
  -X DELETE 'http://<nexus-host>:8081/service/rest/v1/script/kkrepo-script-check'
```

也可以直接在 kkrepo 后台管理页面执行 Nexus Metadata preflight。若脚本能力未开启，源端通常会在创建脚本时返回 `410 Gone`，并提示创建或更新脚本已被禁用。

## 迁移账号权限

执行迁移的源 Nexus 账号建议使用 admin 账号，至少需要具备：

- 读取 blob store、repository、security、content selector、role、privilege、user 等配置的权限。
- 创建、运行、读取和删除 Script REST API 脚本的权限。
- 读取需要迁移的 hosted 仓库资产内容的权限。

权限不足时，迁移可能表现为 `401 Unauthorized`、`403 Forbidden`，或者 preflight 中出现无法读取某类源端对象的错误。

## 迁移完成后关闭脚本能力

脚本能力风险较高，只建议在迁移窗口内开启。迁移完成并确认无需继续补偿迁移后，建议关闭：

1. 删除或注释 `$data-dir/etc/nexus.properties` 中的配置：

   ```properties
   # nexus.scripts.allowCreation=true
   ```

2. 重启源 Nexus。
3. 确认没有残留 `kkrepo-*` 临时脚本；如有残留，可通过 Script REST API 删除。

## 常见问题

### `410 Gone`

源 Nexus 禁止创建或更新脚本。确认 `$data-dir/etc/nexus.properties` 中已设置：

```properties
nexus.scripts.allowCreation=true
```

并且已经重启源 Nexus。

### `401 Unauthorized` 或 `403 Forbidden`

迁移账号认证失败或权限不足。建议使用源 Nexus admin 账号执行迁移，或补齐 Script REST API 和相关管理对象读取权限。

### `404 Not Found`

确认访问的是 Nexus Repository 3 的地址和端口，并且路径是：

```text
/service/rest/v1/script
```

如果 Nexus 前面有反向代理，确认代理没有拦截 `/service/rest/v1/script`。

### 迁移后仍提示部分用户需要重置密码

源端脚本 API 可用不代表所有本地用户 password hash 都一定能读取或写入目标端。preflight 和迁移结果会列出需要人工重置密码的用户，按结果处理即可。

## 官方参考

- Sonatype Script API: https://help.sonatype.com/en/script-api.html
- Sonatype Scripting Nexus Repository 3: https://support.sonatype.com/hc/en-us/articles/360045220393-Scripting-Nexus-Repository-3
- Sonatype Configure Ansible with Nexus: https://help.sonatype.com/en/configure-ansible-with-nexus.html
- Sonatype Configure Conda with Nexus: https://help.sonatype.com/en/configure-conda-with-nexus.html
- Sonatype APT Repositories: https://help.sonatype.com/en/apt-repositories.html
