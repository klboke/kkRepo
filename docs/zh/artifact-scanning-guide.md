# Artifact Scanning 使用指南

本文面向 kkRepo 部署人员、仓库管理员和安全管理员，说明如何部署扫描器、按仓库启用
扫描、查看 SBOM 与漏洞、配置策略和管理豁免。实现原理、数据模型和多副本语义见
[制品安全扫描开发设计说明](dev/security-scanning-design.md)。

英文版见 [Artifact Scanning Guide](../en/artifact-scanning-guide.md)。

## 能力边界

Artifact Scanning 使用 Syft 生成 CycloneDX SBOM，并使用 Grype 匹配已知漏洞。需要先
理解以下边界：

- 扫描是异步的。显式开启部署能力后，上传或代理缓存事务只额外提交一条通用内容
  变更事件，不会在上传请求中调用扫描器。
- `KKREPO_SECURITY_SCANNING_ENABLED` 默认为 `false`。保持默认值升级时，除了 Flyway
  创建安全扫描专用表、索引、内置初始配置，以及给 `asset_blob` 增加通用 Blob 引用
  计数字段和约束外，kkRepo 不把已有制品作为扫描输入读取或改写，不写内容事件，不
  启动扫描后台任务，下载链路也不查询扫描状态。
- `KKREPO_SECURITY_SCANNING_ENABLED=true` 是部署人员的显式启用意图：它会开启内容
  事件、后台协调/校对/维护任务和下载策略集成，但不会自动启用任何仓库。
- 仓库管理员必须在 **Admin > Security > Artifact Scanning > Repositories** 中逐个
  启用仓库。
- 扫描器是独立容器或 Pod。kkRepo 不在自身 JVM 内执行 Syft/Grype，也不需要 Docker
  socket。
- `AUDIT` 只记录策略判定，不阻断下载；只有仓库明确使用 `ENFORCE` 时，阻断判定才会
  影响下载。
- 下载热路径只读取关系数据库中已经物化的策略状态，不会同步访问扫描器或重新扫描。
- MySQL/PostgreSQL 保存候选、任务、租约、扫描结果、策略和豁免。扫描器本地卷只保存
  可重建的 Grype 漏洞数据库。

## 推荐上线顺序

生产环境建议按以下顺序上线：

1. 部署 scanner adapter，并开启 kkRepo 的部署能力，但先不启用任何仓库。
2. 确认页面显示 **Scanner Ready**，漏洞数据库版本和观测时间持续更新。
3. 选择少量仓库，以 `AUDIT`、异常状态全部 `ALLOW` 的配置试运行。
4. 等待存量回填完成，检查失败任务、partial/stale 状态、漏洞和 SBOM。
5. 建立漏洞处理和豁免审批流程。
6. 只对覆盖完整、运行稳定的仓库启用 `ENFORCE`。
7. 最后再根据业务风险决定 pending、failed、partial 是否需要 fail closed。

不要在首次启用扫描时同时开启严格阻断。存量回填、漏洞数据库初始化或扫描容量不足都
可能让大量制品暂时处于 pending 状态。

## 升级与显式启用行为

升级本身和启用扫描是两个独立动作。不要仅因为新版本包含安全扫描 migration，就把
`KKREPO_SECURITY_SCANNING_ENABLED` 设为 `true`。

| 状态 | 对已有制品的行为 | 对新写入的行为 | 扫描与下载策略 |
| --- | --- | --- | --- |
| 未配置或显式为 `false` | Flyway 创建新 schema、索引、内置 profile/policy、空游标，并给 `asset_blob` 增加 Blob 引用计数字段/约束；不会把历史制品读入扫描流程，不创建 candidate、backfill 或 task | 不追加扫描使用的内容事件 | 不运行扫描协调、校对或保留清理，周期指标不查询扫描表；不调用 adapter；下载直接放行；页面控件置灰 |
| 显式为 `true`，尚未启用仓库 | 启动有界、索引化的最近变更校对和主键循环校对，以建立可靠基线 | 事务内追加通用内容事件，提交后异步投影 | 开始观测 adapter 和运行维护任务，但不会为未启用仓库创建实际扫描任务 |
| 显式为 `true`，并在 UI 启用仓库 | 为该仓库创建可恢复的持久 backfill，分页发现现有制品 | 内容事件触发后续候选和任务 | 按仓库配置执行扫描；只有显式 `ENFORCE` 才可能阻断下载 |

因此，开启全局配置前应评估数据库 I/O 和 scanner 容量。全局校对默认每轮对最近变更
窗口和主键循环各最多检查 1000 个 asset；仓库启用后的 backfill 默认每页 500 个、
每轮最多 20 页，均使用持久游标并可在多副本间接管。大型实例应先在测试环境测量，
再小范围启用仓库。

上述 Flyway DDL 与是否开启扫描无关，会按版本正常执行。它不读取 Blob 正文，也不
生成历史扫描数据，但数据库可能为 `asset_blob` 的列/约束变更获取 DDL 锁；大型表仍
应按常规数据库升级流程评估执行窗口。

## 前置条件

- kkRepo 与 scanner adapter 应使用同一发行版本的镜像 tag。
- kkRepo 使用 MySQL 8.0 或 PostgreSQL；扫描状态由现有 Flyway migration 创建。
- 生产 kkRepo 应使用共享 OSS/S3 blob store。扫描器不需要访问 kkRepo 数据库或 blob
  store，它只通过受保护的内部 HTTP 接口接收输入。
- scanner adapter 需要可写临时目录和 Grype 数据库目录。
- 开启漏洞数据库自动更新时，独立 database updater 工作负载必须能够访问 Grype
  数据库发布源；提供扫描服务的 Pod 不需要公网出站。
- kkRepo 与 scanner adapter 必须配置同一份高强度 service credential。

默认 Helm 资源为 scanner adapter 请求 `500m CPU / 1 GiB`，限制
`2 CPU / 4 GiB`，并提供 `9 GiB` ephemeral-storage 上限和 `10 GiB` 漏洞数据库 PVC。
Helm 与 Compose 默认提供 `8 GiB` scratch volume，并设置 `7 GiB` 的进程级共享准入
预算。直接扫描制品时，按声明大小预留输入空间，写入时执行该上限，同时保留嵌套归档
和进程输出预算。APK、Conda 和 Conan 会额外准备扫描目录，因此与拉取镜像层的 OCI
扫描一样按 profile 预留。Match 按受限的 SBOM 输入和进程输出预留空间。
单个请求无法放入预算时返回 `413`，并发竞争则短暂等待后返回可重试的 `429`，
避免磁盘被过量承诺。准入预算应小于实际 scratch volume，再根据最大制品
和扫描耗时压测结果同步调整两者。

## Docker Compose 部署

MySQL quickstart：

```bash
export KKREPO_SECURITY_SCANNING_ENABLED=true
export KKREPO_SECURITY_SCANNING_SERVICE_CREDENTIAL="$(openssl rand -hex 32)"

docker compose \
  -f docker-compose.quickstart.yml \
  --profile security-scanning \
  up -d
```

PostgreSQL 使用同样的参数，只需替换 Compose 文件：

```bash
docker compose \
  -f docker-compose.quickstart-postgresql.yml \
  --profile security-scanning \
  up -d
```

两个条件缺一不可：

- `--profile security-scanning` 启动 scanner adapter 和独立 database updater 容器。
- `KKREPO_SECURITY_SCANNING_ENABLED=true` 启动 kkRepo 内的协调 worker 和下载策略集成。

建议把生成的 credential 保存到受保护的 `.env` 或 Secret 管理系统中。修改 credential
时必须同时滚动重启 kkRepo 和 scanner adapter。

Compose 使用互不相交的 database internal network 和 scanner internal network，
kkRepo 分别连接两者；提供扫描服务的容器不能直连数据库，也没有公网出站。独立
updater 以可写方式挂载漏洞库卷并连接 update-egress network，不接收 service
credential，也不提供 HTTP 服务；scanner 对同一卷只有只读权限。updater 默认每
5 分钟做一次到期检查，成功更新最短间隔仍为 6 小时；争抢发布锁超过 10 分钟会失败
退出并由 restart policy 重试。

Compose updater 默认使用 `https://grype.anchore.io/databases`。如需使用内部 HTTPS Grype
数据库镜像，请设置 `KKREPO_SCANNER_DB_UPDATE_URL`，并在所用 Compose 文件中同时取消 CA
环境变量和 volume 配置的注释。通过 `KKREPO_SCANNER_DB_CA_CERT_FILE` 设置宿主机证书路径；
updater 会把它只读挂载到 `/etc/kkrepo-ca/ca.crt`。

检查容器和 scanner readiness：

```bash
docker compose \
  -f docker-compose.quickstart.yml \
  --profile security-scanning \
  ps

docker compose \
  -f docker-compose.quickstart.yml \
  --profile security-scanning \
  exec scanner \
  wget -qO- http://127.0.0.1:8080/actuator/health/readiness
```

默认访问地址：

- Admin UI：`http://127.0.0.1:19090/admin/`
- kkRepo 健康状态：`http://127.0.0.1:19091/actuator/health`
- Prometheus：`http://127.0.0.1:19091/actuator/prometheus`

如果 kkRepo 已经通过普通 quickstart 启动，补齐环境变量后重新执行带 profile 的
`docker compose up -d` 即可。仅启动 scanner 容器而不重建 kkRepo，不会改变
`KKREPO_SECURITY_SCANNING_ENABLED`。

## Helm / Kubernetes 部署

先创建独立的 scanner service credential：

```bash
kubectl create secret generic kkrepo-scanner \
  --from-literal=service-credential="$(openssl rand -hex 32)"
```

确认 chart 所需的数据库和加密 Secret 已按
[Helm chart README](../../deploy/helm/kkrepo/README.md) 创建，然后启用 chart：

```bash
helm upgrade --install kkrepo deploy/helm/kkrepo \
  --set database.type=postgresql \
  --set database.url='jdbc:postgresql://postgresql.example:5432/kkrepo' \
  --set database.username=kkrepo \
  --set securityScanning.enabled=true
```

`securityScanning.enabled=true` 会同时：

- 部署 scanner adapter StatefulSet、Service、探针、可选 NetworkPolicy；当
  `scannerDatabase.autoUpdate=true` 时还会部署不提供扫描服务的数据库更新 CronJob。
- 把 kkRepo 的部署能力 gate 设置为 enabled。

它仍不会启用任何仓库。部署后检查：

```bash
kubectl get pods
kubectl get statefulset
kubectl get cronjob
kubectl logs statefulset/kkrepo-scanner
```

多 scanner 副本需要注意漏洞数据库卷：

- 每个 run 的 hash 会选择一个首选 StatefulSet ordinal 以分摊负载；catalog、match 和
  OCI 请求遇到可重试的传输、容量或可用性错误时，会在同一个单调时钟总 deadline
  内依次切换到其余配置 ordinal；每次备用执行只能获得剩余 scanner 和 HTTP 预算。
  二进制输入在每次尝试时都从不可变 blob storage 重新打开。开始备用执行前，kkRepo
  会尽力定向取消失败 ordinal 上可能已经接受的执行，避免响应丢失后继续占用容量。
- 管理员取消会先提交持久任务状态和审计记录，再立即向所有配置 ordinal 广播取消；
  所有请求并行执行并共享 5 秒总 deadline。worker 丢失 lease 时使用同一有界广播
  作为兜底，因为超时的首选请求可能仍在退出，同时备用副本上已经存在新的执行。
  worker 线程被滚动关闭等操作中断时，也会先把持久任务释放为可重试状态，并在非中断
  上下文完成广播，再恢复线程中断状态；若已是最后一次尝试，则按普通失败策略落终态。
  进程关闭会为这段清理保留最长 10 秒的有界宽限期。
- capability/readiness 观测会在所有配置的 ordinal 间容灾；只要至少一个 adapter
  副本 ready，部署能力就保持可用。两个端点和全部 ordinal 共享 15 秒总 deadline，
  scanner 整体故障时等待时间不会按副本数线性放大。
- 提供扫描服务的 Pod 关闭进程内自动更新，也没有公网 HTTPS 出站。独立 updater
  CronJob 默认每 5 分钟启动一次，只完成一次协调后的到期检查/更新并退出；原子
  generation pointer 保证两次成功更新至少间隔 6 小时。updater 不接收 scanner
  service credential，也不处理制品请求。
- chart 要求持久化 scanner 数据库。默认单副本 `ReadWriteOnce` 卷通过 required pod
  affinity 把 updater 调度到 scanner 所在节点；scanner 只读挂载已发布的不可变
  generation，更新期间已有请求继续读取其固定代，新请求读取原子发布后的当前代。
- 使用多个 scanner 副本且需要共享持久缓存时，为
  `securityScanning.scannerDatabase.persistence.existingClaim` 提供支持
  `ReadWriteMany` 且能保证 generation pointer 原子改名可见性的 PVC。
- 当 `scannerDatabase.autoUpdate=false` 时，即使只有一个副本也必须配置
  `existingClaim`。该 PVC 必须预先包含 updater 生成的不可变布局：
  `.kkrepo-db-current` 指向已存在的 `generations/generation-*` 目录。此模式下 chart
  不会创建 initializer，直接把旧版 Grype 数据库放在卷根目录也会被明确拒绝；请在
  安装或重启提供扫描服务的 StatefulSet 前，通过独立受控、允许出站的一次性 updater
  初始化或刷新该 PVC。
- 不要让多个 Pod 以 `ReadWriteOnce` 卷跨节点共享同一挂载。

完整 chart 参数见 [Helm chart README](../../deploy/helm/kkrepo/README.md)。

## 进入管理页面与权限

入口为 **Admin > Security > Artifact Scanning**。

当部署能力关闭或状态尚未读取成功时，页面保持可见，但所有扫描控件会置灰。这样部署
人员和仓库管理员可以区分“当前部署未提供能力”和“某个仓库尚未启用”。

自定义角色按职责授予：

以下内置 application 权限可在 **Security → Privileges** 查看，并通过 **Security → Roles** 分配：

| 内置权限 | Domain | Actions |
| --- | --- | --- |
| `nx-security-scanning-read` | `security-scanning` | `read` |
| `nx-security-scanning-update` | `security-scanning` | `update,read` |
| `nx-security-scanning-waivers-create` | `security-scanning-waivers` | `create` |
| `nx-security-scanning-waivers-delete` | `security-scanning-waivers` | `delete` |

配置只读扫描角色时，添加 `nx-security-scanning-read` 和目标仓库的 browse 权限即可。例如，
名为 `releases` 的 Maven 仓库可使用 `nx-repository-view-maven2-releases-browse`。将角色分配给用户后，
用户可通过 **Browse → Admin → Security → Artifact Scanning** 查看其可浏览仓库的扫描结果和 SBOM，
无需授予 `nexus:*`。仅有扫描读取权限时默认进入 Artifact Scanning；合法的 hash 路由（包括扫描子页签）
会被保留。同时拥有选择器权限时还可进入 Content Selectors，其余管理页仍隐藏。只读用户可查看结果，
修改操作会隐藏。仓库和任务的操作能力由后端计算，提交操作时仍会重新鉴权。

列表操作能力仅在单次请求内复用仓库信息。任务列表批量读取相关父 Group 和扫描配置；
漏洞操作能力只读取制品所属仓库 ID，无需加载所有关联制品的完整元数据；豁免列表复用仓库名称和管理权限判断。
这里不新增跨请求缓存：后续请求重新读取共享拓扑和配置，提交每个修改操作时仍重新鉴权。

如果需要严格限制到指定仓库，还应检查默认认证角色：`KKREPO_DEFAULT_AUTHENTICATED_ROLE_ID`
默认附加 `nx-anonymous`，其中包含较宽的仓库 browse/read 权限。仅关闭匿名访问不会去掉该继承权限。
配置及重新登录要求见[内容选择器](content-selectors.md)。

豁免权限独立授权：`nx-security-scanning-update` 不包含创建或删除豁免的权限。
豁免操作员使用此页面还需要扫描读取权限，以及受影响仓库的 administration 权限；全局豁免还需
`nexus:security-scanning:update`。Group 管理员可以 retry/cancel 适用于该 Group 扫描配置的成员任务，
但 rescan 仍要求源仓库的 administration 权限。

MySQL 和 PostgreSQL 的升级迁移仅添加权限数据并关联到 `nx-admin`（该角色已有 `nx-all`），
不改表结构或扫描数据，不向普通角色自动授权。已有同 ID 或同名权限的属性及角色绑定均保留。
如果手工权限使用了内置名称但 actions 不同，分配前应核对 domain/actions，迁移不会覆盖它；
必要时使用其他名称创建 application 权限。权限变更继续使用现有的共享授权版本失效机制。
滚动升级时，应完成所有服务副本升级后再使用新的管理页入口；旧副本可能仍拒绝进入，或不返回操作能力，
此时新页面会将对应操作视为不可用。

| 操作 | 权限 |
| --- | --- |
| 查看扫描页面、任务、结果和 SBOM | `nexus:security-scanning:read`，以及目标仓库的 browse 权限 |
| 新建、修订或删除全局策略 | `nexus:security-scanning:update` |
| 配置仓库、rescan、retry、cancel | `nexus:security-scanning:update`，以及目标仓库的 repository administration 权限 |
| 创建豁免 | `nexus:security-scanning-waivers:create`，以及目标仓库的 administration 权限 |
| 删除豁免 | `nexus:security-scanning-waivers:delete`，以及目标仓库的 administration 权限 |

列表和详情只返回当前用户有权浏览的仓库数据。SBOM 下载也执行相同的仓库可见性检查。

## 按仓库启用扫描

1. 打开 **Repositories**。
2. 搜索目标仓库并点击 **configure**。
3. 勾选 **Enable scanning for this repository**。
4. 保持 **Mode = Audit only** 进行首次验证。
5. 选择 **Scan policy**（或保留明确未绑定策略的内置规则）、结果有效期和适用的内容范围。
6. 检查 **Advanced exception handling**，首次启用建议全部保持
   **Allow download**。
7. 保存配置。

配置字段：

| 字段 | 含义 |
| --- | --- |
| Repository | 当前仓库，只读 |
| Scan profile | scanner 能力绑定，当前内置值为 `syft-grype-v1`，只读 |
| Scan policy | 绑定命名策略的修订，或选择未绑定策略的内置规则 |
| Mode | `AUDIT` 只记录；`ENFORCE` 才真正阻断 |
| Result validity | 继承已绑定且启用的策略有效期，或设置 1/7/30 天；两者取较短值，过期结果按 pending 处理 |
| Enable scanning | 当前仓库的实际业务开关 |
| Scan hosted content | 扫描 hosted 内容 |
| Scan proxy content | 扫描 proxy 缓存内容 |

hosted 仓库只显示 hosted 开关，proxy 仓库只显示 proxy 开关，group 仓库同时显示两者。
group 配置作用于其可解析的 hosted/proxy 成员内容，不扫描一个额外的“group 文件副本”。

Scan profile 保持只读。拥有 security-scanning update 权限的仓库管理员可以在仓库配置
对话框中选择命名策略。下拉框提供每个策略的最新修订，并保留当前已绑定的旧修订；
禁用的策略会明确标注。绑定和解绑操作会记录到安全审计日志。创建新策略不会自动绑定仓库；修订已绑定的策略会把使用它的
仓库迁移到新修订，历史判定仍保留原修订引用。

**Built-in rules (no assigned policy)** 是 Critical 严重级别的回退规则，不是 Policies
页中的策略记录，也没有结果有效期上限。**Use assigned policy (no repository limit)**
只继承已绑定且启用的策略有效期；没有这类策略时，除非显式设置仓库有效期，否则结果
不会因年龄过期。禁用策略的有效期不参与计算。对话框预览实际有效期，保存并刷新后，
仓库表格显示服务端解析的值。

### 高级异常处理

Advanced exception handling 决定“尚无完整、当前结果”时的行为：

| 状态 | 对应设置 | `BLOCK` 时的下载结果 |
| --- | --- | --- |
| PENDING、RUNNING、STALE，或尚未物化结果 | Scan pending | HTTP `503`，带 `Retry-After: 30` |
| FAILED、CANCELLED 或 profile 不可用 | Scan failed | HTTP `503`，带 `Retry-After: 30` |
| PARTIAL 或 inventory 不完整 | Partial result | HTTP `503`，带 `Retry-After: 30` |
| 当前完整或部分结果命中未豁免漏洞策略 | Vulnerability policy | HTTP `403` |

这些设置只在 `ENFORCE` 下影响下载。在 `AUDIT` 下仍会记录 shadow decision，但客户端
继续收到制品。Docker/OCI 路径返回符合 Registry 错误结构的 `UNAVAILABLE` 或
`DENIED`。允许 partial 结果只会放过 inventory 不完整本身；已经命中策略的漏洞
finding 仍然按漏洞策略阻断。

仓库和 policy 都设置有效期时，系统采用更短的有效期。无有效结果到期时间时，结果
不会仅因为时间流逝变为 stale；漏洞数据库变化仍可能触发重新匹配。

## 什么内容会被扫描

扫描器只接收协议识别出的包、归档或 OCI manifest。checksum、签名、索引和普通协议
metadata 不会被送入扫描器。

| 仓库格式 | 当前扫描目标 |
| --- | --- |
| Maven | `.jar`、`.war`、`.ear`、`.zip` |
| npm | package `.tgz`；仅识别归档内实际包含 `package.json` 的包，不含声明的依赖或 lock 文件 |
| PyPI | `.whl`、`.tar.gz`、`.zip` |
| Go | module `.zip`，不扫描 `.info`/`.mod` |
| Helm | chart `.tgz`，不扫描 `.prov` |
| Cargo | `.crate` |
| Pub | package `.tar.gz`/`.tgz` |
| Composer | 支持的 package archive |
| Terraform | module/provider archive，不扫描 checksum/signature |
| Swift | source archive，不扫描 manifest/metadata |
| Ansible Galaxy | collection `.tar.gz` |
| Conda | `.conda` 和 `.tar.bz2` package，不扫描 repodata/channeldata |
| APT / Debian | canonical `.deb` package，不扫描生成的 `dists/` metadata 和签名 |
| Docker/OCI | image manifest/index 解析出的镜像；不把单独 layer/metadata 当成制品扫描 |
| NuGet | `.nupkg`，不扫描 `.snupkg` |
| RubyGems | `.gem` |
| Yum | `.rpm`，不扫描 `repodata` |
| Raw | `.zip`、`.tar`、`.tar.gz`、`.tgz`、`.tar.xz`、`.txz`、`.xz`、`.tar.bz2`、`.tbz2`、`.jar`、`.war`、`.ear`、`.whl`、`.crate`、`.gem`、`.nupkg`、`.rpm`、`.deb` |

Conda package 使用独立的 `CONDA_PACKAGE` 扫描 subject，协议感知 catalog 不会复用或污染普通压缩包的 SBOM cache。Adapter 会按压缩输入、entry 数量、展开字节、嵌套、path、link、special file 和 deadline 上限检查整个 archive，捕获有界 `info/index.json` 投影，并以 `conda-meta/package.json` 交给 Syft。成功结果必须包含 name/version 匹配的 `conda` component；空 catalog 或 identity 不匹配会 fail closed。

Docker Blob 实际按仓库和 digest 复用，因此 layer 下载会取仓库内所有引用 manifest
的最严格决定，不能通过替换 URL 中的 image name 绕过。Proxy layer 在 manifest 尚未
缓存时按 pending action 处理；Hosted 上传中的未引用 Blob 仍可用于完成 push。
代理远端已经确认 Blob 存在后，会在读取完整响应体之前执行这项决定；被阻断的请求
不会先把可能很大的 layer 写入临时盘或对象存储。

超过 profile 输入限制的制品会标记为失败，而不是显示为 clean。内置 profile 默认
最大输入为 `1 GiB`；adapter 默认硬上限为 `2 GiB`，实际生效值取更严格的限制。

内置 OCI profile 默认要求 `linux/amd64`。多平台镜像只有在要求的平台完成时才能得到
完整结果；只有明确的平台解析不存在错误才会形成 partial 结果。registry 传输、
授权服务和 5xx 错误保持可重试，不能记录成缺失平台。
扫描 Docker/OCI 时，adapter 使用短期只读 token 获取并校验 manifest、config 和所需
layer，在请求临时目录生成本地 OCI layout，再让 Syft 扫描该本地 layout。token 不会
传给 Syft。token 签发时会把根 manifest 可达的 manifest/config/layer 一次性写入有
主键索引的资源 allowlist；后续每个 registry 请求只按 token、资源类型和 digest 做
等值授权，不会为每个 layer 重复遍历镜像图。所有平台共享压缩输入、归档条目、单文件、
解压总量、嵌套和膨胀率限制，gzip/xz/zstd 等 layer 都在 Syft 启动前完成边界检查。

## 扫描何时发生

- 以下自动触发只在 `KKREPO_SECURITY_SCANNING_ENABLED=true` 后运行。
- 新增或替换制品后，事务提交的持久内容事件会自动生成候选；只有对应仓库已在 UI
  启用时才会继续生成扫描任务。默认 worker 轮询间隔约 1 秒，不是每分钟全库扫描。
- 显式开启部署能力后，滚动升级期间仍由旧副本写入、尚未产生内容事件的 asset，以及
  关闭期间未记录事件的当前内容，会由最近变更窗口加有界主键循环分页的校对 worker
  补齐；两类查询都有索引，不执行每秒全表扫描。
- 首次启用仓库或扩大 hosted/proxy 范围时，会为现有制品创建持久 backfill。
- 点击 **rescan** 会创建一个高优先级、原因标记为 `MANUAL` 的新任务。
- scanner engine 或漏洞数据库 revision 变化时，已保存 SBOM 可以进入重新匹配流程；
  不需要再次读取和 catalog 未变化的制品。
- policy revision、结果有效期或 waiver 变化会触发 policy-only 重算；不需要重新扫描
  制品字节。
- 漏洞库重匹配与策略重算使用数据库行锁保护的共享游标；有界批次会越过仍在处理的
  早期任务，并在多副本下公平轮转仓库策略上下文。
- 每次轮询只补充空闲的执行槽位，并遵守批次大小和响应内存预算限制。单个慢任务不会阻塞
  其他槽位。如果最新的共享观测显示扫描器未就绪，worker 会暂停领取新任务，直到收到就绪
  观测或当前观测在 30 秒后过期。暂停期间不会消耗等待中任务的剩余尝试次数。
- 候选批次交替采用两种顺序。一批按时间从早到晚处理，下一批优先处理由制品创建或替换事件
  触发的候选，再处理回填和对账发现的候选。如果回填已经为同一代内容创建了待执行任务，
  晚到的事件可以提高其调度优先级，不会重复创建任务。
- 手动请求优先。自动任务在内容变更、漏洞库更新和策略变更之间轮转。轮到策略变更时，
  如果没有可执行的手动或策略任务，优先处理最近 24 小时内首次到期的待扫描内容。
  在这个时间窗口内，先处理由制品变更事件触发的任务，再处理回填等其他任务，每类按到期时间
  从早到晚处理。正常的内容变更轮次仍会处理更早的任务和重试。各副本独立轮转，事件来源标记
  保存在共享数据库中。升级前已入队的任务继续按普通任务处理。
- 所有任务、租约和重试状态都在共享数据库中，多 kkRepo 副本可以安全接管。

## 页面使用说明

所有列表支持搜索、前后翻页和 10/15/25/50/100 行 page size。默认每页 10 行。

每个页签都有可分享的 hash 路由。Overview 使用
`/#admin/security/artifact-scanning`，其余页签在后面追加 `/tasks`、`/findings`、
`/repositories`、`/policies` 或 `/waivers`。直接打开链接、刷新页面以及浏览器
前进/后退都会恢复对应页签。

### Overview

顶部展示：

- Scanner：`Ready`、`Degraded` 或 `Disabled`。
- Vulnerability DB：当前用于漏洞匹配的数据库版本。
- Candidate backlog、Pending、Running、Failed。
- Complete assets、Partial/stale、Policy blocks。
- Critical/high finding 数量。

制品与 finding 统计只包含每个制品当前内容代际对应的权威扫描状态。历史 run 仍可用于
审计，但不会累加到 Overview 或运行指标中。

Vulnerability DB 的版本值由 scanner adapter 执行
`grype db status --output json` 获取。adapter 优先使用 checksum、digest 或 revision；
没有这些字段时使用 built 时间或 schema version，因此当前界面可能显示 ISO 时间。
它不是 kkRepo 关系数据库的 schema/Flyway 版本。

Scanner 健康状态以最近一次 adapter 观测为准；界面展示的 Vulnerability DB 则以已接受
的最新漏洞库构建时间为准；构建时间相同时使用不可变 snapshot ID 确定顺序，健康观测
时间不参与版本排序，因此落后副本不能让实际匹配版本倒退。

下方 Runs 表展示完成的扫描 run、完整性、finding 数量和完成时间。点击 **download**
下载受鉴权保护的 CycloneDX JSON SBOM。

### Tasks

Tasks 展示任务 stage、触发原因、状态、尝试次数、lease 和错误码。
Asset 列同时展示仓库浏览路径和内部 asset ID。点击路径可在 Repository Browser 中打开资产；
通过 group 查看时会保留成员来源。资产无法解析时显示“Asset unavailable”。删除资产会清空任务中的
资产引用，历史任务不会保留原资产 ID 和路径。

- `PENDING` / `RETRY_WAIT` / `RUNNING`：可 cancel。
- `FAILED` / `CANCELLED`：可 retry。
- 有 asset 的任务：可 rescan。

容量不足、临时网络失败和 scanner `429/502/503/504` 会进入有上限的自动重试。默认
最多尝试 5 次，退避上限 30 分钟。人工 retry 只适用于失败或已取消任务。

### Findings

列表展示 severity、Advisory、仓库、package、installed/fixed version 和 waiver 状态。

- 点击 Advisory 在新标签页打开扫描结果提供的主公告 URL。
- 点击 **view** 查看 title、PURL、CVSS、aliases、source、locations、scan run 和
  waiver coverage。
- 点击 **waive** 为 finding 关联的某个仓库制品创建豁免。
- 已全部覆盖时按钮变为不可点击的 **waived**；只覆盖部分目标时显示
  **waive remaining**。

工具栏选项可与搜索和 **Current findings** 组合使用，作用于全部可见 finding，而不仅是当前页：

- **Hide waived**：当有效且已审批的豁免覆盖 finding 的全部可见仓库制品时隐藏该 finding。
  部分豁免的 finding 仍会显示；已过期的豁免不会隐藏任何内容，绑定到仓库当前未使用的策略修订的豁免也不会。
- **Group by package**：按存在漏洞的 package 和 installed version 分组。
- **Group by artifact**：按仓库制品分组，制品标识优先使用组件坐标（例如
  `groupId:artifactId`），其次是 Docker 镜像名，最后是 asset 路径。展开制品后按制品版本分组
  （Docker 镜像使用 manifest digest）；同时开启 **Group by package** 时，制品展开后改为按
  package 和 installed version 分组，并合并该制品的所有版本。

分组只覆盖当前 finding。开启任一分组会同时开启 **Current findings**；关闭 **Current findings**
会回到未分组列表，历史 finding 仍可在该列表中查看。

分组按最高 severity 降序排列，并展示各 severity 数量以及 finding、advisory、制品数量。展开分组会
分页加载其中的 finding；搜索、切换过滤条件或创建豁免后，已展开的分组会保持展开。开启
**Hide waived** 时，制品分组只排除已被豁免的制品，因此同一 finding 仍可能出现在其他制品下。

![按制品及制品版本分组，并隐藏已豁免的 finding](../img/artifact-scanning/findings-grouped-by-artifact.png)

![按 package 和 installed version 分组，并展开其中一个 package](../img/artifact-scanning/findings-grouped-by-package.png)

Finding 表示 scanner 数据库在某次 run 中的匹配结果。`0 findings` 只有在 run
完整、scanner 数据库有效且目标适用时才可以解释为“当前未匹配到已知漏洞”。

### Repositories

Repositories 展示每个可见仓库的 Enabled/Disabled、profile、policy、mode、实际结果有效期，
以及 pending/failure/partial 处理方式。format 和 type 收入仓库名旁的提示。仓库未设置有效期时
继承启用中的策略；两者均设置时取较短值，禁用策略不附加有效期限制。提示解释取值来源、
仅审计或未启用的动作，以及策略禁用时跳过 partial 检查的行为。允许 partial 仍会继续漏洞判定。
提示支持鼠标悬停和键盘聚焦。这里是仓库扫描业务开关的唯一 UI 入口。

### Policies

Policies 用于新建和修订集中管理的漏洞策略：

| 字段 | 含义 |
| --- | --- |
| Block severity | 阻断该级别及以上的未豁免 finding |
| Result validity | No expiry，或 1/7/30 天 |
| Only block fixable findings | 只有存在 fixed version 的 finding 才参与阻断 |
| Block unknown severity | UNKNOWN 也参与阻断 |
| Require complete inventory | SBOM inventory 不完整时按 partial 处理 |

编辑 policy 不会覆盖旧行，而是创建新 revision。历史 run 和判定继续引用原 revision，
已经绑定该 policy 的仓库迁移到新 revision。

在最新 revision 上点击 **delete**，可以删除未使用的策略及其**全部修订**；确认框会显示策略名称和删除范围。
使用旧 revision ID 会返回冲突，避免旧页面误删其他副本刚更新的策略。只要任一修订仍被仓库配置
（包括停用扫描的仓库）、制品扫描/策略状态或 waiver（包括已过期 waiver）引用，删除就会被拒绝，
不会自动清空引用。预置的 `default-audit` 同样遵守这些规则，它的名称不代表全局默认绑定。

接口为 `DELETE /internal/security/scanning/policies/{latestPolicyId}`，需要与新建、修订策略相同的
`nexus:security-scanning:update` 权限。成功返回 204，不存在返回 404，旧修订或仍被引用返回 409。
删除与 `POLICY_DELETE` 审计事件在同一事务提交，审计保留策略名称、最新 ID/修订及 `ALL_REVISIONS`
删除范围。数据库锁协调多副本下的修订创建、引用写入和删除。若删除先于并发的仓库绑定或 waiver
创建提交，后者返回 `409`，需要刷新并选择仍然存在的策略。此操作不归档策略，也不删除扫描历史、
finding 或 waiver。

### Waivers

新建 waiver 必须从 Findings 的 **waive** 发起：

1. 选择 finding 实际关联的 Repository artifact。
2. 选择 1、7、30、90 天或 **Never expires**。
3. 填写必填的 Reason。
4. 创建后返回 Findings，状态立即刷新。

Waivers 页签用于查看 Active/Expired、scope、仓库、制品、exception、审批人、reason
和到期时间，也可删除 waiver。无期限 waiver 必须定期复核；删除或到期后，系统会重新
计算关联制品的策略状态。

同一个仓库制品已经被有效 waiver 覆盖时，服务端会拒绝重复创建，而不只依赖前端按钮
置灰。

#### Package waivers

开启 **Group by package** 后，package 行上的 **waive package** 会为该 package 的这个精确版本
豁免所有 advisory，覆盖所选范围内的全部制品，包括以后构建的制品。适用于无法升级的代码，例如
被 shade 进第三方 jar 的依赖库。

1. 选择范围：包含该 package 且由你管理的仓库，或 **All repositories**（需要
   `nexus:security-scanning:update`）。
2. 确认 package URL。豁免只匹配这个精确的 package URL，同一依赖库的其他版本仍会报告。
   没有 package URL 的 finding 仍需逐条豁免。
3. 选择到期时间（默认 90 天）并填写 Reason。
4. 查看将被替换的已有豁免：该范围内通过 package selector 或 finding 关联到此 package URL
   的全部豁免，无论有效还是已过期。你无权浏览的仓库中的豁免不会列出，也不会被替换。
5. 点击 **Waive package**。存在会被替换的豁免时，会弹出确认框询问是否全部删除：**Yes, replace**
   在同一事务中删除这些豁免并创建 package 豁免；**No** 取消操作，不做任何修改。

![Package 豁免对话框及将被替换的豁免](../img/artifact-scanning/package-waiver-dialog.png)

![替换单独豁免前的确认框](../img/artifact-scanning/package-waiver-confirm.png)

替换已有豁免还需要 `nexus:security-scanning-waivers:delete` 权限，以及被替换豁免所在仓库的
管理权限。如果对话框打开期间其他管理员修改了该 package 的豁免，请求会被拒绝并刷新列表，
需要重新确认。每个被替换和新建的豁免都会像单条豁免变更一样记录审计日志。

## 常用配置

### kkRepo

| 环境变量 | 默认值 | 用途 |
| --- | ---: | --- |
| `KKREPO_SECURITY_SCANNING_ENABLED` | `false` | 显式部署能力 gate；`false` 时升级不遍历历史制品、不写内容事件、不运行扫描后台任务；`true` 时启动有界历史校对和协调任务，仓库仍需在 UI 单独启用 |
| `KKREPO_SECURITY_SCANNING_ADAPTER_BASE_URL` | `http://scanner:8080` | 单 adapter 内部地址，Compose 使用，也是列表为空时的回退值 |
| `KKREPO_SECURITY_SCANNING_ADAPTER_BASE_URLS` | 空 | 逗号分隔的稳定 adapter 地址；配置后覆盖单地址，并启用按 run 选择首选副本、可重试执行容灾和取消广播 |
| `KKREPO_SECURITY_SCANNING_SERVICE_CREDENTIAL` | 启用扫描时必填 | kkRepo 调用 adapter 的共享凭据；启用扫描后为空会拒绝启动 |
| `KKREPO_SECURITY_SCANNING_OCI_REGISTRY_URL` | `http://kkrepo:8080` | scanner 拉取精确 OCI digest 时访问的 kkRepo 地址 |
| `KKREPO_DOCKER_AUTH_TOKEN_CLEANUP_INTERVAL_MS` | `60000` | 过期 Docker/scanner bearer token 的清理间隔；不受 upload cleanup 开关影响 |
| `KKREPO_DOCKER_AUTH_TOKEN_CLEANUP_BATCH_SIZE` | `256` | 单个短事务最多领取并删除的过期 bearer token 数量 |
| `KKREPO_DOCKER_AUTH_TOKEN_CLEANUP_MAX_ITEMS_PER_RUN` | `4096` | 每个副本每轮最多删除的过期 bearer token 数量；满批次会持续清理，直到达到上限或短批次表明积压已排空 |
| `KKREPO_SECURITY_SCANNING_DATABASE_MAX_AGE` | `48h` | 漏洞数据库最大允许运维年龄 |
| `KKREPO_SECURITY_SCANNING_OBSERVATION_MAX_AGE` | `2m` | scanner snapshot 最大观测年龄 |
| `KKREPO_SECURITY_SCANNING_MAX_RESPONSE_BYTES` | `67108864` | kkRepo 接收 adapter JSON 响应的上限，包含原始文档 Base64、JSON 字段和投影 |
| `KKREPO_SECURITY_SCANNING_MAX_RESPONSE_TOKENS` | `262144` | 解码单个 adapter 响应时强制执行的 JSON token 总量上限 |
| `KKREPO_SECURITY_SCANNING_RESPONSE_MEMORY_BUDGET_BYTES` | `268435456` | 根据 byte/token 上限推导的进程内准入预算；必须至少容纳一个有界响应，且不得超过 JVM 最大堆的一半 |
| `KKREPO_SECURITY_SCANNING_WORKER_BATCH_SIZE` | `1` | 每轮任务领取上限，同时受响应内存预算限制 |
| `KKREPO_SECURITY_SCANNING_WORKER_MAX_ATTEMPTS` | `5` | 自动尝试上限 |
| `KKREPO_SECURITY_SCANNING_ARTIFACT_RECONCILE_BATCH_SIZE` | `1000` | 每轮最近变更与主键循环校对各自的最大 asset 数量 |
| `KKREPO_SECURITY_SCANNING_ARTIFACT_RECONCILE_RECENT_WINDOW` | `1d` | 优先校对最近发生内容变化的时间窗口 |
| `KKREPO_SECURITY_SCANNING_METRICS_COUNT_LIMIT` | `10000` | 指标聚合饱和值，避免无界 count |
| `KKREPO_SECURITY_SCANNING_TERMINAL_TASK_RETENTION_DAYS` | `30` | 终态 task 保留天数 |
| `KKREPO_SECURITY_SCANNING_RESULT_RETENTION_DAYS` | `90` | 无引用历史结果保留天数 |

所有 kkRepo 副本必须使用一致的 enabled、有序 adapter URL 列表、service credential
和 OCI registry URL。

### Scanner adapter

| 环境变量 | 应用默认值 | 用途 |
| --- | ---: | --- |
| `KKREPO_SCANNER_SERVICE_CREDENTIAL` | 必填 | 必须与 kkRepo credential 相同；为空时 adapter 拒绝启动 |
| `KKREPO_SCANNER_DB_AUTO_UPDATE` | `false` | 进程内自动更新；Compose 和 Helm 的服务容器都保持关闭 |
| `KKREPO_SCANNER_DATABASE_UPDATE_ONLY` | `false` | 只执行一次协调更新后退出，不创建需要 credential 的 HTTP controller；供独立 updater 使用 |
| `KKREPO_SCANNER_DATABASE_UPDATE_LOCK_TIMEOUT` | `10m` | updater 获取跨进程发布锁的总上限；超时进程失败以触发重试 |
| `KKREPO_SCANNER_DB_DIRECTORY` | `/var/lib/kkrepo-scanner/grype` | 不可变 Grype 数据库代际的共享根目录；服务容器只读挂载 |
| `KKREPO_SCANNER_DB_UPDATE_URL` | `https://grype.anchore.io/databases` | 可选的数据库列表和压缩包镜像地址 |
| `KKREPO_SCANNER_DB_CA_CERT` | 空 | updater 容器内可选的 CA 证书路径 |
| `KKREPO_SCANNER_DB_CA_CERT_FILE` | 不挂载 | Compose 可选 CA 只读挂载对应的宿主机文件路径 |
| `KKREPO_SCANNER_DB_UPDATE_INTERVAL` | `6h` | 目标更新间隔 |
| `KKREPO_SCANNER_DB_UPDATE_CHECK_INTERVAL` | `1m` | 更新资格检查间隔 |
| `KKREPO_SCANNER_MAX_CONCURRENT_SCANS` | `2` | 单 Pod 并发扫描上限 |
| `KKREPO_SCANNER_MAX_QUEUED_SCANS` | `4` | 单 Pod 等待队列上限 |
| `KKREPO_SCANNER_ADMISSION_TIMEOUT` | `1s` | 等待容量的时间 |
| `KKREPO_SCANNER_RETRY_AFTER_SECONDS` | `5` | 容量拒绝时的重试提示 |
| `KKREPO_SCANNER_MAX_OCI_REQUEST_BYTES` | `65536` | OCI JSON 控制请求硬上限；在鉴权后、反序列化前执行 |
| `KKREPO_SCANNER_MAX_INPUT_BYTES` | `2147483648` | adapter 输入硬上限 |
| `KKREPO_SCANNER_MAX_OUTPUT_BYTES` | `16777216` | 单份原始 SBOM/report 上限；OCI 同时用作平台原始文档总量和合并 SBOM 上限 |
| `KKREPO_SCANNER_MAX_SCRATCH_BYTES` | `7516192768` | 单进程共享 scratch 准入预算；必须小于实际 scratch volume |

每个 profile 的扫描超时最长为 3600 秒，并覆盖完整 adapter 请求：输入流复制、归档检查、
所有 Syft/Grype 进程和结果映射共用同一个单调时钟 deadline。OCI 临时拉取令牌在该有效
deadline 之外额外保留 120 秒，用于传输和进程退出。
超时、中断或 I/O 失败会触发进程树清理；adapter 在优雅和强制终止阶段持续重新发现
新 fork 的后代并等待进程树静默，而不是只清理终止开始时看见的 PID。

完整低级参数见
[scanner adapter application.yml](../../scanner-adapter/src/main/resources/application.yml)。

`MAX_RESPONSE_BYTES` 是传输 JSON envelope 上限，不等同于 scanner 原始输出上限。
kkRepo 直接从有界流解析 envelope，不再额外保留一份完整响应字节数组；解析过程中还会
强制执行 token、嵌套深度、字段名、字符串、component/finding 投影、嵌套列表和属性数量
上限。adapter 返回的任意 `summary` 对象不会被物化，内嵌原始 SBOM/report 也改用 token
流校验 schema，不再构造第二份 JSON tree。component 与 finding 投影分别最多 4096 和
2048 条；engine 原始结果超过上限时仍保留不可变原始文档，但策略计算会明确标记为
partial。

共享响应内存预算按受约束的 envelope 推导单任务预留：
`3 * MAX_RESPONSE_BYTES + 256 * MAX_RESPONSE_TOKENS`。byte 项覆盖 UTF-8/Base64 临时缓冲
和文档防御性复制，token 项覆盖解码后的 record、集合、引用和标量；预算租约一直持有到
校验与持久化结束。若提高 `KKREPO_SCANNER_MAX_OUTPUT_BYTES`，必须同步为 Base64 膨胀和
投影提高 envelope，并一起提高内存预算和 JVM 堆。预算必须至少容纳一个推导后的预留，
且不得超过 JVM 最大堆的一半。

每个 kkRepo 进程每轮最多领取
`min(WORKER_BATCH_SIZE, floor(RESPONSE_MEMORY_BUDGET_BYTES / 单任务预留))`
个任务。默认每个任务预留 256 MiB，每个进程一次领取并执行一个任务。剩余任务留在数据库中等待
有空闲容量的 worker。RUNNING 表示持有数据库租约，可能处于准备、等待 adapter 准入或持久化阶段。
扩容时，用单进程有效并发数乘以 kkRepo 副本数，并与所有 scanner 副本的执行槽位比较，同时考虑
临时空间的准入限制。只增大 worker batch size 无法突破响应内存预算。

## 监控与告警

kkRepo 在 management port 的 `/actuator/prometheus` 暴露以下关键指标：

| 指标 | 建议用途 |
| --- | --- |
| `kkrepo_security_scan_scanner_ready` | scanner 是否 ready |
| `kkrepo_security_scan_database_age_seconds` | 漏洞数据库年龄 |
| `kkrepo_security_scan_artifact_event_backlog` | 未处理内容事件数量 |
| `kkrepo_security_scan_artifact_event_oldest_age_seconds` | 最老内容事件年龄 |
| `kkrepo_security_scan_backlog` | 待处理/等待重试任务 |
| `kkrepo_security_scan_oldest_age_seconds` | 最老待处理任务年龄 |
| `kkrepo_security_scan_running` | 当前有效任务租约 |
| `kkrepo_security_scan_failures` | 终态失败任务 |
| `kkrepo_security_scan_partial` | partial asset 数 |
| `kkrepo_security_scan_findings` | critical/high finding 聚合 |
| `kkrepo_security_scan_tasks_total` | 按 format/stage/reason/outcome 的任务结果 |
| `kkrepo_security_policy_decisions_total` | allow/block/shadow 判定 |
| `kkrepo_security_policy_evaluation_duration_seconds` | 下载策略数据库判定耗时 |

scanner adapter 自身还暴露 active、queued、admission rejected 和数据库更新指标。

至少为以下情况告警：

- scanner 长时间 degraded。
- 漏洞数据库年龄超过 `KKREPO_SECURITY_SCANNING_DATABASE_MAX_AGE`。
- oldest event/task age 持续增长。
- terminal failure 持续增长。
- enforce 仓库长期存在大量 pending/partial block。

## 故障排查

| 现象 | 检查项 |
| --- | --- |
| 整个页面置灰 | 确认 scanner profile 已启动、`KKREPO_SECURITY_SCANNING_ENABLED=true`，并重启了所有 kkRepo 副本 |
| Scanner 显示 Degraded | 检查 adapter 日志、service credential、API 版本、Syft/Grype、漏洞数据库更新时间和网络 |
| 仓库 Enabled 但没有任务 | 检查内容范围、制品是否属于支持的扫描目标、backfill/candidate backlog 和仓库权限 |
| 大量 `RETRY_WAIT` | 检查 scanner 并发/队列、CPU/内存、临时空间和网络；adapter 容量不足会返回可重试 `429` |
| 任务最终 FAILED | 在 Tasks 查看 error code/summary；修复原因后点击 retry 或针对 asset rescan |
| Findings 有漏洞但下载未阻断 | 检查仓库是否为 `AUDIT`、policy threshold、fixable 设置和有效 waiver |
| 下载返回 `503` | pending/failed/partial 被配置为 `BLOCK`；等待任务完成或先恢复为 `ALLOW` |
| 下载返回 `403` | 完整结果命中未豁免漏洞策略；升级制品、调整策略或按审批流程创建 waiver |
| OCI 扫描失败 | 确认 `KKREPO_SECURITY_SCANNING_OCI_REGISTRY_URL` 可从 scanner 访问，credential 一致，要求的平台存在 |
| Vulnerability DB 过旧 | Helm 检查 updater CronJob/Job；Compose 检查 `scanner-database-updater` 容器；两者都检查 updater HTTPS 出站、共享卷权限、发布锁争抢和空间 |
| SBOM 下载失败 | 检查用户 browse/read 权限、SBOM blob 引用和底层 blob store |

查看日志时不要记录 service credential、临时 registry token、制品签名 URL 或完整敏感
路径。

## 关闭与回滚

- 在 Repositories 中关闭某个仓库，只停止该仓库后续扫描和策略应用；历史 run、finding
  和 waiver 按保留策略继续存在。
- 把 `KKREPO_SECURITY_SCANNING_ENABLED=false` 并滚动重启所有 kkRepo 副本后，内容
  事件写入和全部扫描协调、校对及保留任务停止，周期指标不再查询扫描表，下载策略直接
  放行，Admin UI 控件置灰；已有仓库配置和历史结果不会被删除。以后重新开启时，有界
  校对与仓库 backfill 会按当前数据库事实补齐关闭期间的变化。
- 全局 gate 关闭后再停止 scanner adapter，避免仍在运行的 kkRepo worker持续产生
  可重试失败。
- 默认终态 task 保留 30 天，无引用历史结果保留 90 天。不要手工删除扫描表或 SBOM
  blob；由内置 retention 和通用 blob reference/GC 管理生命周期。

## 安全建议

- scanner adapter 只应暴露在内部网络，不要直接发布到互联网。
- 使用随机 service credential，并通过 Secret 注入；不要写入镜像、仓库或日志。
- 不挂载 Docker socket，不授予额外 Linux capability。
- 保持 read-only root filesystem、non-root 用户、临时目录和资源上限。
- scanner 的漏洞库卷也必须只读挂载；只有不接收制品和 service credential 的 updater
  可以写入并原子发布新的不可变代际。
- 只给独立 database updater 开放公网 HTTPS；提供扫描服务的工作负载只应访问 kkRepo
  和 DNS。
- 先运行 Audit，再逐仓库启用 Enforce；对无期限 waiver 定期审计。
- 定期备份 kkRepo 关系数据库和 blob store。scanner 漏洞数据库卷是缓存，可重建，
  不替代业务备份。

相关文档：

- [制品安全扫描开发设计说明](dev/security-scanning-design.md)
- [安全模型](security-model.md)
- [监控观测指南](monitoring-observability-guide.md)
- [生产加固指南](production-hardening.md)
- [备份恢复指南](backup-restore.md)
