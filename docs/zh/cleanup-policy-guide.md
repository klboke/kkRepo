# Cleanup Policy 使用指南

本文面向 kkRepo 仓库管理员，说明如何创建清理策略、通过有界 Try Run 预览判定结果、手动执行、
启用独立定时任务，以及如何理解制品删除和存储空间回收之间的关系。实现原理和多副本语义见
[Cleanup Policy 开发设计说明](dev/cleanup-policy-design.md)。

英文版见 [Cleanup Policy Guide](../en/cleanup-policy-guide.md)。

## 能力边界

- 除 Git LFS 和 OHPM 外，清理策略覆盖其余仓库格式，可以选择 hosted 和 proxy 仓库。Group 不拥有独立的清理对象，
  因此不能作为策略目标；需要清理 group 内容时，应显式选择实际 hosted 或 proxy member。
- 一个策略最多可以选择 100 个同格式仓库。同一仓库可以属于多个策略，每个策略都可以配置自己的
  规则和执行时间。
- 清理对象是完整的逻辑制品版本，而不是任意 blob 或文件。格式对应的删除流程还会同步维护生成的
  metadata、index 和 cache。
- 受支持的格式均可使用 Try Run、手动执行和定时执行。只有已经验证协议版本比较器的 Maven、
  npm、PyPI、Helm、NuGet、Go、Conan、Cargo/Rust、Dart/Pub、Terraform、Swift Package Registry、Ansible Galaxy、Conda 和
  APT/Debian、Alpine/APK、R/CRAN 支持
  **保留最新版本**规则。Docker 则按每个 image name 的 manifest 发布或更新时间提供数量保留。
- 实际执行不可逆。kkRepo 当前没有 Cleanup 专属恢复窗口，因此生产环境启用删除前应准备并验证
  数据库与 blob store 备份。

npm、PyPI、Helm、NuGet 支持按正式版或预发布版筛选，保留数也在所选类型内计算。
例如，npm 可以建两条策略：正式版设置 `releaseType: RELEASE`、`retainCount: 10`，
预发布版设置 `releaseType: PRERELEASE`、`publishedOlderThanDays: 14`。
PyPI 使用 PEP 440（含开发版），Helm 使用 chart 版本，NuGet 支持四段版本号。
保存策略时会校验字段及其适用格式。滚动升级期间，旧节点会拒绝执行带有新版发布类型或标签筛选的策略。

Docker 的“仅匹配的标签”模式可用 `tagPattern: ci-*` 选择标签，发布时间按标签更新时间计算。
移除标签后，摘要和其他别名仍可访问。两种模式均可用 `protectedTagPattern: prod*` 保护标签。
按清单清理时，只要一个别名匹配保护模式，或具有生效的 `DOCKER_TAG` 对象保护，清理任务就会保留整个清单及其全部别名。
对象保护独立于策略中的标签模式。按标签清理时，其他未受保护的别名仍可单独清理。
运行详情会列出规则，单个标签的预计回收空间为零。

Conda 的一个清理 subject 是完整的 channel/subdir/name/version/build package。**保留最新版本**在每个 `(channel, subdir, name)` family 内使用 Conda VersionOrder，并保留入选 version 的全部 build。Hosted 删除会写 tombstone 并递增 channel revision，使 repodata、channeldata、Browse、Search 和 group binding 一致重建；Proxy 清理只移除本地 package cache asset，保留已验证上游 inventory 供下次回源。

APT 的一个清理 subject 是 `(distribution, component, package, version)` 及其全部
architecture asset。**保留最新版本**在每个 package family 内使用 Debian version 排序。Hosted
删除会 tombstone component 选中的全部 architecture，并且每个受影响 distribution 只同步发布
一次。新完整 snapshot 生效前继续读取上一套签名 snapshot；保留的 by-hash 历史决定已删 package
blob 何时可以进入 GC 候选。APT proxy 清理只移除本地缓存内容。

Alpine 的一个清理 subject 是一个可安装的
`(distribution, channel, repository architecture, package, version)` build。**保留最新版本**
在每个 package family 内使用 apk-tools 排序，包括 suffix 与 `-rN` revision。Hosted 删除会写
tombstone 并发布新的完整签名 `APKINDEX.tar.gz`；保留的不可变 snapshot 继续 pin 在途客户端所需
的 package blob。Proxy 清理只移除本地缓存 package bytes，并保留后续重新回源所需的已验证上游
inventory。

R 的一个清理 subject 是一个 source package version。**保留最新版本**在每个 package family 内
使用 R numeric-version comparator，包括官方的 `0.9 < 0.75` 语义。Hosted 删除会先发布不再声明
该 package 的完整 `PACKAGES.gz`，再退出 package 投影；生成 metadata 与 group 不作为独立清理
subject。

## Docker 镜像保留

Docker 的 **Keep newest images per image name** 按每个仓库中的 image name 分别计算，
保留最近发布或更新的 `N` 个带 tag 的 manifest digest。同一 digest 的多个 tag 只占一个名额；
重新推送 manifest 会刷新其排序。时间相同时按数据库 ID 排序，不解析 tag 的版本号。
Proxy 仓库使用本地缓存的发布时间，不代表上游构建时间。

`retainCount` 是最低保护数量，不是数量上限。配置的年龄条件也必须满足才会删除；
保留集合基于整个 image 的记录计算，不受扫描分页或名称、年龄筛选影响。`0` 表示不设置数量保护。
无 tag 的 manifest 不占名额，只有显式配置年龄条件时才可能删除。仍被存活父 manifest 引用的
内容始终受到保护，包括多架构镜像的子 manifest；手动保护规则继续生效。旧父 manifest 删除后，
后续运行可清理符合年龄条件的无 tag 子 manifest。Blob 空间由垃圾回收在所有引用释放后回收。

建议先 **Try Run** 再启用每天执行的计划。执行时会在数据库锁内重新核对保留数量和引用，
与各副本上的 manifest 发布、删除协调。启用新策略前应先完成所有副本的升级。

## Maven SNAPSHOT 构建清理

选择 **Maven > Cleanup target > Maven snapshot builds**，即可清理 `1.0-SNAPSHOT` 等基础
版本内的历史构建。已有策略保持原来的 component/版本语义。首版仅支持 hosted，不处理 release、
proxy/group、非时间戳 SNAPSHOT 文件，也不提供“已有 release 则删除 SNAPSHOT”的规则。

- 同一时间戳和数字 build number 下的主制品、classifier、签名及 checksum 整组处理。
  **Keep newest builds per SNAPSHOT** 必填且至少为 1，按 `(groupId, artifactId, baseVersion)`
  分别计算保留数量。
- 发布年龄取该构建全部文件的最新实际发布/更新时间，不使用文件名时间戳。下载年龄取该构建的
  最新成功 GET；从未下载的构建回退到发布时间。仍需完整经过下载观察窗口和 safety lag。
- 当前 metadata 引用的构建、每种 classifier/extension 的最新构建、近期写入的构建继续保留，
  因此最终数量可能超过最低保留数。清理不改写当前 metadata，避免每删除一个构建都重写对象存储。
  metadata 格式异常或不可读取时，该基础版本暂不删除。
- 写入静默期默认一小时，可通过 `KKREPO_MAVEN_SNAPSHOT_WRITE_GRACE` 设置 ISO-8601 duration
  （默认 `PT1H`）；应大于正常发布过程中两次上传之间的间隔。
- 创建首个新模式策略前须升级全部副本。首次创建策略后才启动历史资产回填，通过共享数据库游标每批处理 256 条，再每批校正 64 个构建的计数，修复旧副本删除留下的记录；两个阶段未完成时显示
  `SNAPSHOT_INDEX_WARMING_UP` 并阻止删除。后续服务端上传和迁移在资产事务内同步维护索引。
- 扫描/删除数量的单位为**构建**。游标可以在同一基础版本内部续跑，每轮最多读取 20,000 个候选
  文件。单个构建超过 4,096 个文件时保留，并报告 `oversized_build`。运行详情还会汇总 `newest`、
  `recent_write`、`metadata_or_latest_classifier`、`metadata_unavailable` 等保留原因。

例如，对 `55.0.0-SNAPSHOT` 保留 5 次构建时，只删除符合年龄条件的历史时间戳构建，基础版本继续
可用。先用 **Try Run** 检查新模式，再启用定时执行；已有仓库/component/asset 保护规则同样生效。

## 规则组合语义

| 规则 | 语义 |
| --- | --- |
| **名称/路径模式** | 可选的范围过滤条件。**通配符**对完整名称或页面显示的坐标/路径进行匹配，支持 `*` 和 `?`；**正则表达式**使用 kkRepo 已校验的正则匹配器。模式本身不能使制品具备删除资格。 |
| **发布时间早于（天）** | 只有格式对应的发布/更新时间水位早于“本次运行开始时间减去配置天数”时才匹配。 |
| **最后下载早于（天）** | 按最后一次下载时间判断。新策略默认对无下载记录的文件使用最后更新时间。 |
| **保留最新版本** | 在每个包或模块 family 内，使用对应格式的协议版本比较器保护最新 `N` 个版本。Docker 按每个 image name 的 manifest 发布或更新时间排序。`0` 表示不设置数量保护；不支持此规则的格式会禁用该字段。 |

策略至少需要一个删除条件：发布时间、最后下载时间或版本保留。名称/路径模式只缩小范围。所有已
配置的时间条件必须同时满足；即使模式和时间都匹配，位于最新保留范围内的版本也不会被删除。

例如，策略配置 `jackson-*`、发布时间 `30` 天、最后下载时间 `14` 天、保留最新 `3` 个版本时，
只有名称匹配、版本不在该 family 最新三个版本内，并且发布时间与最后下载时间都足够早的制品才会
进入候选集合。

### 最后下载水位

以 Alpine 代理仓库的 7 天规则为例，几个月前缓存、昨天下载过的包会保留。没有下载记录的包，
只有在最后更新时间和开始跟踪时间都足够早时才可能被清理。按默认安全延迟计算，从开始跟踪起
至少要等 7 天 5 分钟。这一保护适用于所有支持自动清理的格式。

- 成功且已授权的外部 `GET` 会记录使用水位；`HEAD`、被拒绝的请求和内部扫描器读取不会更新水位。
- 通过 group 下载时，水位归属到实际提供制品的 hosted 或 proxy 仓库，因此 member 上的策略可以
  看到正确的使用记录。
- 新建策略并填写下载天数后，默认勾选**无下载记录时使用最后更新时间**。旧策略保持原有行为，
  需要手动开启。关闭时只比较已有的下载记录，整个对象都没有下载记录时会跳过。更改选项会暂停
  定时任务，建议先用 **Try Run** 核对结果，再重新启用。
- 开启后，每个文件优先使用自己的下载时间，缺失时使用该文件的最后更新时间。整个组件按其中
  最晚的时间判断。只要有文件两种时间都缺失，就保留整个组件。Docker 使用 manifest 下载时间，
  缺失时，标签模式按标签更新时间判断，manifest 模式取 manifest 及其所有标签的最新更新时间。
  Maven 时间戳快照仍按构建整体判断。
- Browse 详情展示**最后下载**或**无下载记录**。系统不会补录跟踪开启前的历史下载。**Try Run**
  会展示每个匹配项采用的时间，并标明依据是**最后下载**还是**最后更新**。回退不会写入下载记录。
- 当仓库第一次被包含“最后下载时间”规则的策略选中时，kkRepo 自动开始跟踪。在配置的观察周期
  和安全延迟结束之前，运行会提示仍在预热，跳过本次扫描并保留原来的游标位置。

## 创建策略

1. 使用管理员账号登录，进入 **Admin > Repository > Cleanup Policies**。
2. 在 **Policies** Tab 中点击 **Create policy**。
3. 填写唯一的策略名称并选择仓库格式。
4. 选择一个或多个仓库。选择器只显示该格式下的 hosted 和 proxy 仓库。
5. 至少配置一个删除条件；如需进一步缩小范围，再配置通配符或正则表达式。
6. 可选填写 **Run schedule** 和 IANA **Time zone**。表单会校验 Quartz Cron，并预览下两次运行时间。
7. 按需填写备注，然后点击 **Create policy**。

新策略始终以 **PAUSED** 状态创建，即使已经填写运行时间也不会自动开始删除。

常用六段 Quartz Cron 示例：

| 运行时间 | 表达式 |
| --- | --- |
| 每天 02:00 | `0 0 2 * * ?` |
| 每周日 03:00 | `0 0 3 ? * SUN` |
| 每月 1 日 01:30 | `0 30 1 1 * ?` |

时区不是单纯的显示偏好，而是定时配置的一部分。即使应用副本运行在其他时区，任务仍会按所选 IANA
时区的本地时间执行，并按该时区规则处理夏令时变化。

## 执行上限

新建或编辑策略时，可直接设置**执行上限（Execution limits）**。每次运行按仓库独立计算上限。
修改上限会暂停定时执行，建议先用 Try Run 复核再重新启用。

| 上限 | 默认值 | 范围 | 作用 |
| --- | ---: | ---: | --- |
| 扫描上限 | 1,000 | 1–10,000 | 最多检查多少项，包括检查后保留的项。 |
| 删除上限 | 100 | 1–1,000 | 实际执行时最多删除多少个匹配项。Try Run 不删除制品。 |
| SNAPSHOT 元数据上限 | 64 | 1–512 | 每次扫描最多检查多少组 Maven SNAPSHOT 元数据。仅在按 SNAPSHOT 构建清理时显示。 |

同一次扫描中，groupId、artifactId 和 SNAPSHOT 基础版本相同的构建共用一次元数据查询。
即使元数据文件不存在，查询也会计入上限。如果**运行说明（Run notes）**提示已达到元数据上限，
只提高扫描上限可能没有效果。调高元数据上限可能增加单次运行的对象存储读取量，20,000 个候选文件的限制仍然生效。

管理 API 的前两项字段为 `scanLimitPerRepository` 和 `deleteLimitPerRepository`。
`MAVEN_SNAPSHOT_BUILDS` 模式下可设置 `criteria.snapshot.metadataScanLimitPerRepository`。
策略和历史运行缺少此字段时均按 64 处理。所有副本升级后再设置其他值，以确保每个执行节点都能识别新字段。

## 使用 Try Run 预览

每个新策略以及规则或仓库发生实质变更后，都建议先执行 Try Run：

1. 打开策略行右侧的更多操作菜单，选择 **Try Run**。
2. 设置**每仓库扫描上限**，点击 **Start Try Run**。
3. 页面会切换到 **Runs** Tab。等待进入终态后点击 **View**。
4. 检查 **Run summary**、**Would delete**、截断提示、各仓库结果和逐条判定。详情会显示本次运行
   使用的策略 revision 与仓库快照。

Try Run 不会删除制品。它从稳定起点读取当前仓库状态，并记录 `WOULD_DELETE` 或
`KEEP_PROTECTED` 判定。详情弹窗每个仓库最多展示 50 条判定，但汇总计数覆盖完整的有界扫描范围。

Try Run 弹窗默认使用策略中保存的扫描上限，可以为本次预览降低该值。服务端取本次输入与策略
扫描上限中的较小值。单次 Try Run 跨全部目标仓库最多扫描 50,000 个 subject。

页尾遇到不完整的版本系列会延至下一页。单个包的版本数超过整页时，执行任务按组件 ID 跨次续扫。
设置保留数 N 后，数据库游标最多记录 N 个保留版本的组件 ID，随后回看前面的页。删除前须确认仍有
N 个不同的更新版本。Try Run 只展示当前页可以确认的候选项；截断状态表示本次只看了部分仓库。

## 手动执行清理

完成 Try Run 检查后：

1. 打开策略的更多操作菜单，选择 **Run now**。
2. 阅读不可逆删除提示并确认。
3. 在 **Runs** Tab 查看进度，通过 **View** 检查仓库和逐条判定详情。

新策略默认每个仓库单次最多扫描 1,000 个 subject、删除 100 个 subject。删除上限对每个目标仓库
独立计算。每次实际删除前，kkRepo 都会重新检查当前内容标识、下载水位、保护状态和仓库执行权；
Try Run 的结果不会被直接复用为删除清单。

达到删除上限时，运行以 `PARTIAL_LIMIT_REACHED` 结束。可以再次手动执行，或让后续定时运行继续
处理，直到符合条件的积压被清空。

非终态运行可以请求取消。worker 观察到请求后会停止后续工作，但已经提交的删除不会回滚。

## 启用或停用定时执行

策略处于暂停状态时，已经保存的 Cron 不会执行。启用自动执行需要：

1. 完成并检查一次有代表性的 Try Run。
2. 打开策略的更多操作菜单，选择 **Enable schedule**。
3. 确认策略状态变为 **ACTIVE**，并核对列表中的下一次运行时间。

选择 **Disable schedule** 可以停止未来的定时运行，但不会取消已经入队或正在执行的 run。

修改清理规则、仓库格式、目标仓库或执行上限会自动暂停策略。应重新执行 Try Run，确认后再启用
schedule，避免已经审批过的定时任务静默应用到一组实质不同的删除规则。

## 理解运行结果

常见运行状态如下：

| 状态 | 语义 |
| --- | --- |
| `PENDING` / `RUNNING` | 持久化的仓库任务正在等待 cleanup worker，或已经被某个 worker 领取。 |
| `SUCCEEDED` | 所有目标仓库都在配置上限内完成。 |
| `SUCCEEDED_TRUNCATED` | 扫描受检查项数、元数据或候选文件数量限制，后续页面仍可能有符合条件的版本。 |
| `PARTIAL_LIMIT_REACHED` | 至少一个仓库达到删除上限，剩余候选可由后续运行继续处理。 |
| `PARTIAL` | 部分仓库或制品操作失败，其他工作已完成；应查看详情并在修复原因后重试。 |
| `FAILED` | 本次运行未能成功完成。 |
| `CANCELLED` | 已请求取消；取消前已经提交的删除仍然有效。 |

常见逐条判定包括：Try Run 命中的 `WOULD_DELETE`、已提交删除的 `DELETED`、命中有效保护的
`KEEP_PROTECTED`、执行前内容变化或已不存在时的 `SKIPPED_STALE` / `SKIPPED_MISSING`，以及应用层
删除失败时的 `FAILED`。

每次策略编辑都会产生新 revision。历史 run 会保留当时的条件、上限和仓库快照，因此即使策略后来
修改或删除，旧运行仍然可以解释。

## Blob 存储何时回收

实际执行成功后，逻辑制品和协议 metadata 会立即从仓库读取路径中移除，但 cleanup 事务不会同步
删除 OSS/S3/File 中的对象。

常规 Blob GC worker 会重新检查引用，只有不再被任何有效 asset 或其他持久引用使用时才删除对象。
默认每 30 秒轮询一次，并等待 1 小时 soft-delete grace。积压和批次上限还可能增加延迟，因此制品
已经不可见时，blob store 容量可能暂时不变；共享 blob 会保留到最后一个引用释放后再回收。

不要把 bucket lifecycle 当成清理策略的替代品，否则可能绕过 kkRepo 引用检查，删除仍在使用的对象。

## 推荐的生产上线顺序

1. 在第一次真实删除前验证数据库和 blob store 备份及恢复流程。
2. 先选择少量仓库并使用较窄的名称/路径模式。
3. 运行有界 Try Run，同时检查汇总计数和有代表性的逐条判定。
4. 手动执行一次，并用真实包管理器、Browse/Search 和生成 metadata 验证结果。
5. 理解手动执行结果后，再启用保守的定时计划。
6. 在扩大策略范围前，持续检查前几次定时运行的截断、达到上限、失败和 Blob GC 积压。

如果多个策略选择同一仓库，实际执行会按仓库串行化，但先运行的策略可能删除后一个策略原本会匹配
的内容。重叠策略应有明确责任边界，排查时以各 run 保存的快照为准。

## 常见问题排查

| 现象 | 检查项 |
| --- | --- |
| 仓库选择器中没有目标仓库 | 确认所选格式一致，并确认仓库类型是 hosted 或 proxy，而不是 group。 |
| Try Run 匹配数为 0 | 确认所有时间条件都满足、模式能匹配制品名称或显示路径、版本已经超出最新 `N` 个，并检查最后下载跟踪是否仍在预热。旧策略还需确认是否开启了无下载记录时使用最后更新时间的选项。 |
| 策略一直是 `PAUSED` | 新策略和发生实质变更的策略都需要从操作菜单选择 **Enable schedule**；只填写 Cron 不会启用执行。 |
| 运行状态为 `SUCCEEDED_TRUNCATED` | 查看**运行说明**确认触发了哪项限制。按需在**执行上限**中调整对应设置，或等待后续执行继续扫描。 |
| 运行状态为 `PARTIAL_LIMIT_REACHED` | 已达到删除保护上限。检查已提交判定后再次运行，或等待下一次定时执行。 |
| 运行状态为 `PARTIAL` 或 `FAILED` | 打开 **View** 检查各仓库错误。常见原因包括目标仓库离线、blob store 故障或格式 metadata 更新失败。 |
| 仓库内容已消失，但存储容量未下降 | 等待 Blob GC grace，并在[监控与可观测性指南](monitoring-observability-guide.md)中检查 Blob GC backlog 和错误。 |

运维人员可以使用 `KKREPO_CLEANUP_ENABLED=false` 作为 cleanup worker 和 schedule 的全局紧急开关；
`KKREPO_CLEANUP_SCHEDULER_ENABLED=false` 只停止新的 Cron 执行，仍允许手动 run 和 worker 工作；
`KKREPO_BLOB_GC_ENABLED=false` 会停止物理 blob 回收，但不会恢复已被 cleanup 删除的 metadata。
关闭这些开关时，持久化策略和已经入队的 run 记录仍保留在数据库中。
