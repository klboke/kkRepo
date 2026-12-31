# WinGet 仓库开发设计说明

[English](../../en/dev/winget-repository-design.md) · [开发指南](../development-guide.md)

**本文是实现前的设计提案。** 目标是让 Windows 用户通过 `winget source add --type Microsoft.Rest` 添加 kkRepo 源，
搜索应用、选择版本，并由 WinGet 根据清单下载和安装软件。本文中的接口、数据表与测试都是待实现或待验证的设计。

## 1. 协议基线与范围

| 依据 | 用途 |
| --- | --- |
| 微软 [WinGet REST OpenAPI 1.10.0][schema] | 定义端点、请求头、查询参数、JSON 字段和响应码。首期只以这一版合约为目标 |
| [REST Source 1.10.1][functions]、[数据访问实现][store]及[发布工具][publish] | 核对查询、整包发布和版本管理。1.10.1 是参考服务的发布版本 |
| [WinGet CLI v1.30.320][client] | 根据源码核对版本协商、请求构造和清单校验。客户端版本与 REST 合约版本独立 |
| [Sonatype 格式列表][formats]及[仓库类型][types] | 对照仓库布局、角色和成员顺序。WinGet 报文以微软协议为准 |

实查 Nexus Repository Community `3.94.0-12` 的 `GET /service/rest/swagger.json`，该版本未提供 WinGet 仓库管理路径。
因此以微软参考服务做 WinGet 黑盒对照。下面列出的仓库策略和容量限制由 kkRepo 决定，不作为微软或 Nexus 的协议要求。

| Recipe | 用途 | 内容归属 |
| --- | --- | --- |
| `winget-hosted` | 发布和维护组织自己的清单 | kkRepo 保存校验通过的版本、安装项、语言信息及搜索字段 |
| `winget-proxy` | 读取另一个兼容的 REST 源 | 上游维护清单，kkRepo 按仓库配置缓存可复用的响应 |
| `winget-group` | 从一个只读入口查找多个源的软件 | 引用有序成员，只保存查询期间需要的状态 |

**清单与安装包。** 客户端从 `InstallerUrl` 下载普通安装项并核对 `InstallerSha256`。安装包既可随清单上传到 WinGet 仓库，也可从发布者站点下载。缓存清单本身不能保证离线安装。服务端不执行安装包。

本设计覆盖 [Microsoft.Rest][source]。暂不实现预建索引源、社区 YAML 同步或 Microsoft Store 交易和授权。

## 2. 客户端请求与版本协商

以下命令是 Windows 验收场景。测试源允许匿名读取，使用受信任的 HTTPS 证书，并预置可下载的 `Contoso.Tool`。

```powershell
winget source add --name kk-winget --arg https://repo.example.com/repository/winget-group --type Microsoft.Rest
winget search --source kk-winget Contoso
winget show --source kk-winget --id Contoso.Tool --exact --versions
winget download --source kk-winget --id Contoso.Tool --exact --version 1.2.3
```

客户端把[协议路径][constants]追加到源地址。下文所有路径都相对于 `/repository/{repo}`。
例如，添加源的第一个请求是 `GET /repository/winget-group/information`。上游部署在 `/api` 下时，
管理员应把该前缀包含在远端源地址中。

1. **发现源。** `GET /information` 返回 `Data` 对象。按 `SourceAuthentication` 的约定，客户端在取得认证要求之前即可读取发现信息。
   对已启用的源只公开合约和必要能力，不暴露成员、包名、上游地址和凭据。每个仓库持久化唯一的 `SourceIdentifier`，副本切换时保持不变，同名重建时重新分配。
2. **选择合约。** [客户端][client]按主、次版本匹配 `ServerSupportedVersions`，选择双方支持的最高版本。后续调用通过 `Version` 请求头指定合约。
   按[参考服务][header]处理缺省版本和无共同版本的情况，分别选用服务端最高版本和返回 400。只有通过兼容测试的合约才加入列表。
3. **搜索或直接解析。** 普通搜索调用 `POST /manifestSearch`。精确 ID 查询可能[直接读取清单][rest]，不能依赖此前的搜索会话。
4. **选择安装项。** 客户端根据版本、平台、架构、区域和安装范围选择安装项。服务端要保留影响选择和校验的字段。

以下展示允许匿名读取时的发现响应。`UnsupportedPackageMatchFields` 表达不支持的搜索字段，
`UnsupportedQueryParameters` 表达不支持的清单查询参数。仅在源确实要求相应条件时才设置 `RequiredPackageMatchFields` 或 `RequiredQueryParameters`。

```json
{
  "Data": {
    "SourceIdentifier": "kkrepo-33b99532-7d03-4d66-8bc0-82bc27eea246",
    "ServerSupportedVersions": ["1.10.0"],
    "Authentication": {"AuthenticationType": "none"},
    "UnsupportedQueryParameters": ["Channel"],
    "UnsupportedPackageMatchFields": ["Market", "NormalizedPackageNameAndPublisher"]
  }
}
```

### 端点与响应

下表按 [OpenAPI][schema] 列出首期的协议目标。权限列为 kkRepo 对应的仓库操作。Proxy 和 Group 仅开放前三项。

| 请求 | 权限 | 合约响应 |
| --- | --- | --- |
| `GET /information` | 公开发现 | 200 源信息，404 源不存在 |
| `POST /manifestSearch` | `READ` | 200 摘要数组，204 无结果，400 无效搜索 |
| `GET /packageManifests/{PackageIdentifier}` | `READ` | 200 单个组合清单，404 未找到 |
| `POST /packageManifests` | `ADD` | 201 创建，401 未认证，409 冲突 |
| `PUT /packageManifests/{PackageIdentifier}` | `EDIT` | 201 更新，401 未认证，409 冲突 |
| `DELETE /packageManifests/{PackageIdentifier}` | `DELETE` | 204 删除，401 未认证，404 未找到 |

成功的 JSON 响应使用 `Data` 包装，204 无正文。OpenAPI 的错误响应是由 `ErrorCode`（整数）和 `ErrorMessage`（字符串）组成的对象数组。
已知路径上的非法方法按 HTTP 语义返回 405 和 `Allow`。JSON 解析或字段错误返回 400，超限返回 413，媒体类型不支持返回 415。

### 实现前要固定的差异

| 场景 | 官方资料间的差异 | 验收办法 |
| --- | --- | --- |
| 清单写入 | OpenAPI 将 POST、PUT 列为 201。[参考函数][functions]使用的[响应类][result]默认返回 200 | 服务端按表中状态码实现。对照测试分别断言状态码和回读结果，不把所有 2xx 合并成一类 |
| 清单未命中 | OpenAPI 给出 404。[参考函数][functions]在零条记录时返回 204。[客户端][rest]专门把带 `code` 和 `message` 的 JSON 404 当作空结果 | 用真实客户端分别测试规范错误数组、参考服务 204 和客户端识别的 404。若规范 404 导致正常未命中被报为源故障，采用微软参考服务的 204 并记录差异。Proxy 识别两种确定缺失 |
| 频道 | OpenAPI 定义了 `Channel`，同时注明客户端尚不支持。[客户端清单校验][validation]会报告非空频道错误 | 首期声明该参数不支持，拒绝非空频道清单及相应查询，不能静默丢弃频道后合并版本 |
| 源认证 | OpenAPI 定义 `none` 和 `microsoftEntraId` | 默认 `none`，显式配置的私有源通过已有 OIDC realm 验证令牌 |

## 3. 搜索和清单

### 搜索

[客户端序列化器][serializer]把关键词写入 `KeyWord`。按[搜索模型][search]计算
`(Query OR Inclusions[0] OR …) AND Filters[0] AND …`。当 Query 和 Inclusions 都为空时，从全部可见包开始。
`FetchAllManifests` 请求全部候选时仍可分页。下例匹配名称等字段以 Contoso 开头、带有 cli 标签的包。

```json
{
  "Query": {"KeyWord": "Contoso", "MatchType": "StartsWith"},
  "Filters": [{"PackageMatchField": "Tag", "RequestMatch": {"KeyWord": "cli", "MatchType": "CaseInsensitive"}}],
  "MaximumResults": 20
}
```

```json
{
  "Data": [{
    "PackageIdentifier": "Contoso.Tool",
    "PackageName": "Contoso Tool",
    "Publisher": "Contoso",
    "Versions": [{"PackageVersion": "1.2.3"}]
  }]
}
```

- 通用查询按[参考服务][store]覆盖 ID、名称、发布者、Moniker、命令、标签、包族名、产品代码和升级代码。
  首期字段条件支持 `PackageIdentifier`、`PackageName`、`Moniker`、`Command`、`Tag`、`PackageFamilyName`、`ProductCode`、`UpgradeCode` 和 `HasInstallerType`。
- 按[参考谓词][predicate]区分大小写精确匹配 `Exact` 和忽略大小写的 `CaseInsensitive`、`StartsWith`、`Substring`。
  OpenAPI 还列出 `Wildcard`、`Fuzzy`、`FuzzySubstring`，参考实现的类型检查只接受前四种。其余模式在明确匹配语义前返回 400，不能自行定义近似算法或忽略条件。
- 同一层级的 AND 条件要由同一个版本或同一个安装项满足。SQL 预筛必须覆盖所有可能命中，任何 OR 分支无法安全缩小时保留整组候选。
  先授权和匹配，再统计不同包。摘要保留 `PackageFamilyNames`、`ProductCodes`、`AppsAndFeaturesEntryVersions` 和 `UpgradeCodes` 等应用关联信息。
- `MaximumResults` 是客户端希望获得的结果上限。缺省或零表示客户端未设上限，服务端仍按响应预算分页。
  [客户端][rest]把顶层 `ContinuationToken` 放入下次 POST 的同名请求头，并重发相同正文。只在有后续数据时发令牌，不能重复发同一个令牌。

### 读取组合清单

```http
GET /repository/winget-group/packageManifests/Contoso.Tool?Version=1.2.3&Market=US HTTP/1.1
Host: repo.example.com
Version: 1.10.0
Accept: application/json
```

请求头 `Version: 1.10.0` 选择 REST 合约，查询参数 `Version=1.2.3` 精确筛选软件版本。未指定版本时返回所有适用版本。
`Market` 是两个大写字母。按[参考服务的市场过滤][store]在安装项层处理允许列表、排除列表和未提供市场信息的情形。
指定市场时，参考实现排除没有市场信息的安装项。过滤掉无安装项的版本，全部被过滤时走未命中分支，不能返回空的 `Versions`。

[客户端反序列化器][deserializer]需要 `Data` 中的一个 `PackageIdentifier` 和非空 `Versions`。一次 GET 返回该 ID 所有符合条件的版本，
不能拆成客户端不会继续读取的多页。以下是写入使用的清单结构。示例摘要仅占位，验收要换成实际文件的 SHA-256。

```json
{
  "PackageIdentifier": "Contoso.Tool",
  "Versions": [{
    "PackageVersion": "1.2.3",
    "DefaultLocale": {
      "PackageLocale": "en-US",
      "Publisher": "Contoso",
      "PackageName": "Contoso Tool",
      "License": "MIT",
      "ShortDescription": "A command line tool for Contoso.",
      "Tags": ["cli"]
    },
    "Installers": [{
      "Architecture": "x64",
      "InstallerType": "msi",
      "InstallerUrl": "https://downloads.example.com/contoso-1.2.3.msi",
      "InstallerSha256": "0000000000000000000000000000000000000000000000000000000000000000",
      "Markets": {"AllowedMarkets": ["US"]}
    }]
  }]
}
```

### 清单校验

发布、代理回填和读取投影共用同一套协议校验。首先限制 JSON 字节数、深度、集合大小和重复键，再校验以下内容。

- `PackageIdentifier` 为 2 至 8 个点分段，每段 1 至 32 个字符，总长至多 128。`PackageVersion` 至多 128 个字符。遵守规范的字符限制及客户端的路径和版本校验。
- 每个版本有一个 `DefaultLocale`，包含 `PackageLocale`、`Publisher`、`PackageName`、`License` 和 `ShortDescription`。附加 `Locales` 不得重复。保留安装参数、依赖和协议条款。
- 每个可发布版本至少有一个安装项，最多 1,024 个。`Architecture` 取 `x86`、`x64`、`arm`、`arm64` 或 `neutral`。
  按[安装项模型][installer]分别处理下载项和 `msstore`。普通项要求 URL 和 64 个十六进制字符的 SHA-256，Store 项要求 `MSStoreProductIdentifier` 由 12 个字母或数字组成。
  支持 Store 元数据不代表提供商店服务。安装项自身的 `Authentication` 与源登录分开处理。
- **不能直接把 YAML 生成的校验器作为唯一标准。** 对上例运行 OpenAPI 3.0 校验时，`InstallerType` 的 `allOf` 要求两个不相交的枚举同时成立，
  `Markets` 的 `oneOf` 又因两个分支都没有必需属性而同时匹配。微软的[类型校验器][installer-type]合并类型枚举，[市场模型][markets]禁止同时提供允许和排除列表。
  按这两条官方实现规则建立独立的正反例，保留原始规范和差异记录。

## 4. Hosted 发布和资源管理

[微软发布工具][publish]先查已有清单。新包直接 POST，已有包在客户端合并版本后 PUT 完整集合。
请求体是上例中的清单本身，不带响应外层的 `Data`。路径 ID 必须与正文一致，任一版本无效则整批拒绝。
PUT 替换整个包，遗漏的旧版本也会移除。并发无条件替换以最后一次完整提交为准，发布工具须协调同一个包的读改写。

[参考服务][functions]的组合清单 DELETE 按包 ID 删除整包，单个版本有独立的[版本端点][versions]。
整包 DELETE 不接受查询选择器，有歧义的请求返回 400。细粒度管理使用下列官方资源，单独安排验收。

| 集合路径 | 单项路径在集合后追加 | 集合操作 | 单项操作 |
| --- | --- | --- | --- |
| `/packages` | `/{PackageIdentifier}` | GET、POST | GET、PUT、DELETE |
| `/packages/{PackageIdentifier}/versions` | `/{PackageVersion}` | GET、POST | GET、PUT、DELETE |
| `/packages/{PackageIdentifier}/versions/{PackageVersion}/locales` | `/{PackageLocale}` | GET、POST | GET、PUT、DELETE |
| `/packages/{PackageIdentifier}/versions/{PackageVersion}/installers` | `/{InstallerIdentifier}` | GET、POST | GET、PUT、DELETE |

按 OpenAPI 使用各资源的请求模型，GET 返回 200，POST 和 PUT 返回 201，DELETE 返回 204。
这四个集合的 GET 都在查询串中接收 `ContinuationToken`，搜索则通过同名请求头接收。细粒度写入可能只建立了包或版本，尚无安装项。
管理接口可返回这些中间状态，客户端搜索和清单读取只展示校验完整的版本。删除最后一个可用安装项后同步撤下该版本。

**发布事务。** 复用 Components API 的 multipart 请求和现有 Upload 文件选择器。`winget.asset` 接收一份微软 REST JSON，`winget.installer` 接收零个或多个安装包。调用者也可只使用微软的清单 API。
附件在事务外流式写入暂存文件，按 `InstallerSha256` 匹配并预写 Blob。目标文件名来自清单，不使用客户端提交的路径。任一附件不匹配则拒绝整批写入。
通过 `RepositoryDao.lockByName` 锁定仓库行，复核仓库身份、在线状态、目标授权和写策略。一次提交组件、清单资产、附件引用、索引与审计。失败时关闭已准备的文件。
整包替换只改动受影响的版本，同时撤下不再引用或摘要已变化的安装包。`ALLOW_ONCE` 允许新增资源，替换已有资源需 `ALLOW`。删除沿用通用组件和 Blob 引用管理。

Hosted 清单经 GET 再 PUT 时，按版本、本地路径和摘要核对已有附件，恢复原发布地址，只移除 kkRepo 为该入口生成的认证声明。多个安装项共用一个文件时，在同一版本及路径下按 `InstallerIdentifier` 区分原发布地址。改名前先计算所有待绑定路径，用 `BlobReferenceDao` 按 ID 顺序临时保留去重后的源 Blob，再写入所有目标路径。清理旧路径后释放临时引用。整个过程在同一个仓库事务中完成，支持连续改名和交换文件名。Browse 删除完整清单时获取同一仓库锁，在一个事务中清理该版本的附件和搜索组件。

## 5. Proxy

- 核对上游 `information`。上游要求额外必填条件、服务协议或 Entra ID 时不声明兼容。通过 `HttpRemoteFetcher` 发送 REST 请求，保留合约和续页头，不转发调用方的凭据。
- 仓库、缓存代次、合约、上游及完整查询决定一次清单命中。每个文件的标准属性记录验证时间、ETag、批次、数量和顺序。同一版本的精确请求与完整请求可以复用物理路径。范围变化或批次不完整会重新回源。市场投影使用 `manifest-US.json` 这样的独立文件名。
- 在同一数据库快照中读取当前缓存代次内仍有效的完整清单。按版本、原始 URL 和 SHA-256 匹配市场清单中的安装项，沿用完整清单确定的文件名。即使筛选隐藏了同名的其他安装包，也保留摘要前缀。写入市场清单缓存时，检查所有含可代理安装项的版本。任一版本缺少有效的完整清单，就按原版本范围重新验证一次不带 `Market` 的查询。即使之前缓存的整包清单尚未过期，它也可能缺少新发布的版本。命中市场缓存或所有相关版本均已有完整清单时，跳过这次查询。未匹配的安装项保留上游地址。
- 默认遵守上游缓存指令。仅在管理员取消勾选 **Respect upstream cache headers** 后允许仓库 TTL 覆盖 `no-store`。`private` 和 `Vary: *` 仍禁止缓存。发现结果及负缓存复用节点级缓存，持久化正缓存由所有副本共享。超时、限流、认证失败或无效 JSON 不作为未命中。
- 上游返回可缓存的完整清单时，用仓库现有的出站和重定向规则检查安装包 URL。客户端首次下载时按内容超时获取文件并核对 SHA-256。发布前复核内容代次和清单引用，安装包存入同一版本目录。校验失败不发布。内容 TTL 为零或响应不可缓存时从暂存文件返回并清理。
- 仅在当前缓存代次的完整清单仍有效时改写本地安装地址。元数据 TTL 为零时跳过所有已有绑定，包括预热过的版本。仅当地址与配置上游的安装包路径完全匹配，且唯一参数 `sha256` 与清单摘要一致时，才允许代理带查询参数的地址。回源时保留原始 URL，下载后仍校验实际文件摘要。
- 每次新搜索使用上游原始令牌读完摘要。清单缓存只包含访问过的包，不能代表完整目录。
- 节点按仓库、Blob ID 和批次 UUID 缓存清单原始字节，容量上限 16 MiB，空闲五分钟后过期。发布时预热本节点。每次请求仍从数据库读取当前绑定，逐项执行读取策略，再解析独立的 JSON 树改写地址。写入校验直接读取对象存储。

## 6. Group 与跨副本分页

- 按成员顺序合并包的不同版本。同一版本使用首个命中成员的完整记录，保持安装项、摘要和语言信息一致。入口清单的本地安装地址指向组，并携带所选安装包的 SHA-256。GET 和 HEAD 按路径和摘要匹配可用成员，从同一个核验过的 Blob 快照读取。Browse 的普通路径按成员顺序查找，跳过不符合代理条件的安装项。组不复制文件。
- Hosted 按 ID 分批合并完整版本集合。远端页没有全局顺序保证，先在 64 页、8 MiB 和 30 秒检查预算内收齐摘要，再与本地结果合并。去重和授权后应用 `MaximumResults`。任一远端失败或超限时返回错误。
- 复用现有 `SecretCipher` 生成五分钟有效的续页令牌，包含上次消费的 ID、剩余结果数及上下文指纹。副本使用同一个服务端密钥，复核用户、查询、成员顺序、配置、内容和授权版本。续页仅在上下文和摘要指纹都一致时，复用本节点已排序的远端摘要。所有上游页都必须允许复用，取最早的到期时间，上限为仓库元数据 TTL 和五分钟。每个 JVM 的缓存权重上限为 32 MiB，每页仍复核路由与读取权限。
- 首次访问其他副本、缓存被淘汰或本地指纹不同，均先重新回源构建摘要。只有重建结果与令牌指纹不一致时才返回 409。本地缓存可能属于上一次查询，不能据此判定当前游标失效。摘要有效期内，上游修改可能先在新搜索中可见。

## 7. 模块、存储与索引

`protocols/winget/spec` 负责微软协议及字段校验，`runtime` 负责路由、发布、代理和归并。管理与持久化使用现有服务和 DAO。MySQL、PostgreSQL 均无 WinGet 专用表或迁移。

| 对象 | 复用方式 |
| --- | --- |
| 软件源 | 仓库属性 `sourceIdentifier` 持久化源标识，重建同名仓库会分配新标识 |
| 组件 | 每个包 ID、版本一个 component。按规范化 ID 查找，原始拼写、顺序、关键词和搜索摘要放在组件属性中 |
| 文件 | `7zip.7zip/26.06/manifest.json` 与 `7zip.7zip/26.06/7z2606-x64.msi` 各是一条 asset，关联同一组件。未创建版本的包暂存为 `ID/package.json` |
| 内容 | 复用现有 Blob 存储、校验和、下载策略、引用计数、变更事件和清理。完整清单及安装包字节只保存在 Blob 中 |
| Browse 与 Search | 参照 [OHPM](ohpm-management.md) 的包、版本、文件布局。首层是文件夹，第二层是版本，文件使用通用详情。全局 Search 复用组件索引和版本链接 |
| 协议搜索 | 精确 ID 使用仓库名称索引并校验完整名称。PostgreSQL 同时匹配现有的前 191 个字符表达式索引。必要的 ID 前缀使用前缀索引。其他必要词在 SQL 中按规范化关键词做字面子串匹配。无必要词时保留有序扫描。取回候选包的全部版本，再复核完整的微软搜索条件 |

## 8. 鉴权、管理与运维

无凭据的 `GET /information` 可用于认证发现。`POST /manifestSearch` 与文件下载均要求 `READ`。匿名关闭或缺少入口读取授权时，搜索、清单和本地安装包下载均需认证。写入始终要求认证，创建、替换和删除分别核对 `ADD`、`EDIT`、`DELETE`。HTTP 调用通过已有 Basic 和 GenericToken。原生客户端可在匿名只读与已有 OIDC realm 上的 Entra ID 间选择，详见[使用指南](../repository-guides/winget.md)。
清单保留发布者 URL 和原始摘要。向客户端返回时，为存在本地文件的安装项生成入口仓库 URL，使用已有的转发头和仓库前缀策略。安装包请求独立鉴权。仅针对配置的私有源和相应的本地下载声明 Entra ID。
Admin 的 Asset Count 和 Logical size 统计本仓库实际资产，Group 不重复累计成员数据。缓存失效遵循仓库持久化代次。复用 `proxy_fetch_lease` 协调并发回源。清单按仓库、代次和完整查询区分，安装包按仓库、代次、路径和 SHA-256 区分。节点内通知减少轮询。等待者重读共享缓存并独立打开下载流。租约有效期 30 秒，持续续期，持有者故障后其他副本可接管。发布事务复核租约、代次及安装包绑定。访问上游期间不持有仓库锁。

Hosted 在节点内缓存有序的候选组件批次，包括空页。键包含持久化仓库版本、必要词、匹配策略、分页位置及批量上限。缓存权重上限 16 MiB，空闲 30 秒后过期，不缓存授权结果。返回前再次检查版本。首次查询不存在的子串或标签时，数据库仍可能扫描所有版本。

## 9. 实施与验收顺序

| 阶段 | 验收条件 |
| --- | --- |
| M0 协议基线 | 先在 `compat-test` 固定微软参考服务和 Windows 客户端的请求、状态、头和响应内容。覆盖源协商、空结果、精确查询、分页、市场与认证能力，记录第 2、3 节的规范差异 |
| M1 Hosted | 完成组合清单读写、搜索、授权与双库资产契约。两个副本并发创建同一包只成功一次，替换与删除无中间可见状态。校验失败不改变旧包，重建同名仓库不复用旧身份 |
| M2 Proxy | 用受控上游测条件请求、范围隔离、确定缺失、故障和配置变更。令牌与正文原样配对，跨副本读完多页，失败时不伪造目录或未命中 |
| M3 Group | 核对成员顺序、同包多版本、重复版本和权限变化。保存两库查询计划、首个非空页延迟、全量耗时和暂存峰值。测试重放、跨副本续页和到期 |
| M4 细粒度管理 | 按四类资源逐项验证 CRUD 及中间状态可见性，核对权限和 `ALLOW_ONCE`。公开管理入口前验证删除版本与删除整包的区别 |
| M5 性能验收 | 对比缓存前后的清单读取、搜索与分页、Group 合并和并发发布，按数据库和运行时提交可复现的性能基线 |

每个实现阶段都需在打包后的 JVM 和 Native 服务上覆盖 MySQL、PostgreSQL。用固定版本的 Windows 客户端执行第 2 节命令，
比对下载文件的 SHA-256，并在隔离环境安装、卸载测试程序。记录客户端版本、HTTP 轨迹和实际结果。
验收通过后同步中英文使用指南、客户端示例和兼容性矩阵。分别报告参考服务、模拟上游与真实客户端的结果。

### M5 性能验收

[最新双库性能实测](winget-performance-baseline.md)列出了已经执行的场景及尚未覆盖的目标。

从 M1 起随功能记录基线，M5 在同一提交上复测。以下是建议的测试规模和通过条件，实测数据随实现提交。

**对比方法。** 用固定种子生成 1 万和 10 万个包 ID，每包 3 个版本，固定查询集、返回内容、机器资源、认证和网络条件。
分别报告 JVM、Native 在 MySQL、PostgreSQL 上的结果。服务预热后以并发 1 和 16 各跑至少 3 轮，交替执行对照组和实验组。
单次 HTTP 操作每轮至少采集 250 个样本，记录 p50/p95 延迟、每秒成功请求数和错误率，按场景汇总各轮中位数。冷缓存样本每次都用未填充的键，热读预填充不计入耗时。禁用缓存的对照组跳过缓存读写，确认每次请求都从上游获取完整响应。

| 场景 | 测量方法 | 重点指标 |
| --- | --- | --- |
| Proxy 清单缓存前后 | 受控上游固定延迟。同一批 `GET /packageManifests/{PackageIdentifier}` 分别测直连上游、禁用代理缓存、首次回源、有效期内同副本命中和跨副本命中。分开测全版本、指定 `Version` 和 `Market` | 以禁用缓存为基准，比较冷读和两种热读的 p95 差值、吞吐比、命中率、回源请求数和字节数 |
| 刷新与失效 | 分别测 TTL 到期后 304 续期、200 更新、负缓存命中、主动失效后的首读，以及两个副本同时请求同一未缓存清单 | 刷新延迟、每个键实际回源次数、传输量和新版本可见时间 |
| 搜索 | 在 Hosted、Proxy 和 Group 上直接调用 `POST /manifestSearch`。覆盖精确 ID、名称前缀、子串、`Inclusions` 与 `Filters` 组合，以及高命中、稀疏命中和无结果。每类查询分开测首次和重复请求 | 按查询类型记录 p95、每秒查询数、扫描行数、每页 SQL 数和上游搜索次数 |
| 分页与 Group 合并 | 对比 `MaximumResults=1`、`MaximumResults=20` 和不设上限的完整遍历。比较单 Hosted、多个 Hosted 及含 Proxy 的组，成员包含重叠的包和版本，跨副本续页 | 首个非空页、后续页和全量遍历耗时，去重后包数、回源页数、临时存储和内存峰值 |
| 并发发布与读取 | 分别对同一包和不同包并发发布，另一副本持续搜索和读取清单。对照无写入时的搜索 | 写入 p95、锁等待、提交到可搜索的延迟，以及写入期间搜索 p95 的变化 |

每次独立搜索从无令牌的请求开始，续页和令牌重放单独计时。重复搜索只有确认命中搜索结果缓存时才能标为缓存命中。
另用隔离客户端环境测 `winget search` 和 `winget show` 的端到端耗时，记录实际 HTTP 请求。区分精确 ID 直接 GET 和搜索 POST，排除安装包下载耗时。

**通过条件与交付物**

- 校验状态码、包 ID、版本集合、安装项摘要、成员优先级和分页完整性。错误、超时、漏项、重复项或陈旧数据必须在报告中列出，不能算作性能改善。
- 在受控延迟下，有效期内的同副本和跨副本清单命中均须零回源，p95 低于禁用缓存时的基准。通过上游请求日志核实。
- 两库都保存 `EXPLAIN ANALYZE`。精确 ID 查询应走索引，翻页不重复扫描已消费的前缀，搜索不能为每条结果单独查库或回源取清单。
- 提交可复跑的脚本、数据生成参数、环境和提交 SHA、逐轮原始 JSON 及双语基线报告。后续用同环境下已验收的基线比较搜索和热读，建议 p95 不超过基线的 1.25 倍，吞吐不低于基线的 80%。

## 参考资料

- [Microsoft Learn 源命令][source]、[REST OpenAPI 1.10.0][schema]、[参考服务清单接口][functions]及[发布工具][publish]
- [WinGet 源协商][client]、[REST 请求流程][rest]、[搜索模型][search]、[清单校验][validation]
- [Sonatype 支持的格式][formats]及[仓库类型][types]、[kkRepo 黑盒兼容性测试](../nexus-compatibility-testing.md)

[source]: https://learn.microsoft.com/en-us/windows/package-manager/winget/source
[schema]: https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/documentation/WinGet-1.10.0.yaml
[functions]: https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/src/WinGet.RestSource.Functions/PackageManifestFunctions.cs
[result]: https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/src/WinGet.RestSource.Functions/Common/ApiObjectResult.cs
[header]: https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/src/WinGet.RestSource.Utils/Common/HeaderProcessor.cs
[store]: https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/src/WinGet.RestSource/Cosmos/CosmosDataStore.cs
[predicate]: https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/src/WinGet.RestSource/Cosmos/PredicateGenerator.cs
[publish]: https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/Tools/PowershellModule/src/Library/Add-WinGetManifest.ps1
[client]: https://github.com/microsoft/winget-cli/blob/v1.30.320/src/AppInstallerRepositoryCore/Rest/RestClient.cpp
[rest]: https://github.com/microsoft/winget-cli/blob/v1.30.320/src/AppInstallerRepositoryCore/Rest/Schema/1_0/RestInterface_1_0.cpp
[search]: https://github.com/microsoft/winget-cli/blob/v1.30.320/src/AppInstallerRepositoryCore/Public/winget/RepositorySearch.h
[validation]: https://github.com/microsoft/winget-cli/blob/v1.30.320/src/AppInstallerCommonCore/Manifest/ManifestValidation.cpp
[formats]: https://help.sonatype.com/en/formats.html
[types]: https://help.sonatype.com/en/repository-types.html
[constants]: https://github.com/microsoft/winget-cli/blob/v1.30.320/src/AppInstallerRepositoryCore/Rest/Schema/CommonRestConstants.h
[serializer]: https://github.com/microsoft/winget-cli/blob/v1.30.320/src/AppInstallerRepositoryCore/Rest/Schema/1_0/Json/SearchRequestSerializer_1_0.cpp
[deserializer]: https://github.com/microsoft/winget-cli/blob/v1.30.320/src/AppInstallerRepositoryCore/Rest/Schema/1_0/Json/ManifestDeserializer_1_0.cpp
[versions]: https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/src/WinGet.RestSource.Functions/VersionFunctions.cs
[installer]: https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/src/WinGet.RestSource.Utils/Models/Schemas/Installer.cs
[installer-type]: https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/src/WinGet.RestSource.Utils/Validators/EnumValidators/InstallerTypeValidator.cs
[markets]: https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/src/WinGet.RestSource.Utils/Models/Objects/Markets.cs
