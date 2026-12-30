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

**安装包仍由清单指定的站点提供。** 对普通安装项，客户端依据 `InstallerUrl` 直接下载文件并核对 `InstallerSha256`。
例如，发布者可先将 MSI 放入启用 HTTPS 的 Raw 仓库，再发布含 URL 和摘要的 WinGet 清单。两次访问独立鉴权，
源的凭据不会附加到安装地址。缓存清单不能保证离线安装，kkRepo 不执行安装包。

本设计只覆盖 [Microsoft.Rest][source]。预建索引源 `Microsoft.PreIndexed.Package`、社区 YAML 仓库同步、安装包镜像、
Microsoft Store 交易和授权服务均在范围外。管理接口按整包清单和细粒度资源分阶段交付。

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

首期面向允许匿名读取的源，发现响应示例如下。`UnsupportedPackageMatchFields` 表达不支持的搜索字段，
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
| 源认证 | OpenAPI 定义 `none` 和 `microsoftEntraId`。参考部署另有 Azure Functions 密钥 | 首期只声明 `none`，不为需要 Entra ID、用户同意或其他未实现要求的源宣称兼容 |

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

**事务和写策略。** 在事务外完成报文解析，在短事务内先用 `RepositoryDao.lockByName` 锁定仓库行，复核仓库 ID、在线状态、权限及写策略，
再按包、版本、子资源的固定顺序更新。对细粒度写入还需对照已存数据验证组合结果。一次提交资源、可见性、搜索字段和内容修订号。
仓库级锁使同仓库的元数据写串行化，首期通过并发发布测试评估代价。事务中不访问外部服务。

`ALLOW` 允许获授权的写入，`DENY` 拒绝所有写入。`ALLOW_ONCE` 允许创建未占用的资源和获授权的删除，禁止替换。
仅开放整包 API 时，给已有包追加版本需要 PUT，因而需要 `ALLOW`。细粒度接口交付后可通过 POST 创建新版本。
删除仓库时锁定相同仓库行，在通用组件检查之外检查未清空的 Hosted 资源，外键保护已有清单，保留 Group 成员引用检查。

## 5. Proxy

- 配置远端 REST 源地址，读取 `information` 并核对共同合约、条件、认证和 `SourceAgreements`。无法满足授权、协议条款或必填条件时，拒绝启用代理。
  本地源有独立标识。代理只开放客户端读接口，不代发管理写请求。只有本地和上游都支持的能力才能对外声明。
- 复用 `HttpRemoteFetcher`、`OutboundRequestPolicy`、仓库远端身份、TLS、超时和重定向检查。为出站请求增加受限的合约版本和续页头支持。
  不转发客户端身份、cookie 或任意自定义头，不向其他来源重发搜索正文或令牌。
- 清单缓存按仓库、远端配置代次、合约、包 ID、版本和市场隔离。未指定版本与精确版本分开，市场筛选结果也不能覆盖完整清单。
  校验成功后才发布。遵守上游缓存指令与仓库 TTL，304 只续期匹配的表示。确定缺失时使覆盖该范围的旧缓存失效，再按配置记录负缓存。
- 超时、限流、认证失败和无效 JSON 不写负缓存。首期回源失败不以过期清单替代，返回脱敏错误。配置变化或手工清缓存增加代次，迟到的旧响应无法写入新代次。
- 搜索按相同正文和上游返回的原始令牌续读。按需暂存尚未交付的页内结果，不把搜索摘要当作可安装清单，也不从曾读取的零散清单拼出上游目录。

## 6. Group 与跨副本分页

Group 是 kkRepo 对多个 REST 源的组合策略。初期接受同格式的 Hosted 和 Proxy，按管理员保存的顺序选择来源。

- **清单。** 对同一 ID 汇总不同版本。相同版本取首个符合条件的成员的完整记录，URL、摘要、安装项和语言信息必须来自同一记录。
  精确版本命中即可停止。全版本请求需完成合并。上游错误导致无法确定结果时返回 502，不能将其缓存为不存在。
- **搜索。** 只对外声明成员共同支持的查询条件。合并各成员实际返回的摘要，不为每个匹配项再请求清单。相同 ID 只出现在一页内，版本冲突沿用成员顺序。
  Hosted 按 ID 键分批归并。远端页没有全局有序保证。含 Proxy 的组先在限定的时间、页数和字节预算内收齐查询对应的远端摘要，再与 Hosted 候选合并。
  成员查询不以客户端的结果数提前裁剪，去重后再应用结果上限。预算不足返回 503，避免把不完整的结果作为成功响应。需实测冷查询首屏延迟后再开放混合组。
- **续页。** OpenAPI 允许至多 4,096 字符的令牌。客户端只接收短的随机引用，上游令牌、成员位置、未消费摘要和下一页留在共享数据库。
  引用绑定仓库、主体、合约、查询、成员顺序、配置与内容修订号。每次续页重新授权，过期或上下文变化时明确拒绝并要求重新搜索。
- **重试与回收。** 用数据库短租约协调同一页的生成，在事务外回源，提交前复核租约代次。同一输入令牌重试可读到已生成的相同页。
  为每个主体和仓库限制会话数量，按数据库时钟及过期索引分批回收。清空进程缓存或切换副本不能使读取位置丢失。

## 7. 模块、存储与索引

| 模块 | 职责 |
| --- | --- |
| `core`、`repository-catalog` | 新增 `RepositoryFormat.WINGET`，向 `RepositoryRecipes` 分阶段注册已验收的能力 |
| `protocols/winget/spec` | 路径、版本、模型、校验、搜索谓词与响应组装，独立于 Spring 和数据库 |
| `protocols/winget/runtime`、`repository-runtime` | `RepositoryProtocolHandler` 及三类服务、远端调用和分页。Controller 只分发 |
| `management/security`、`management/repository` | 操作授权、配置校验、上下线、成员调整、失效和删除 |
| `persistence/jdbc`、`persistence/mysql`、`persistence/postgresql` | 公共 DAO、事务、两种数据库的迁移、索引和契约测试 |
| `server`、`admin-ui`、`browse-ui`、`compat-test` | 装配、Native hints、管理和浏览、兼容性与客户端测试 |

| 逻辑数据 | 关键约束与访问路径 |
| --- | --- |
| 源状态 | 仓库 ID 主键，源标识唯一。持久化配置代次和内容修订号 |
| 包、版本及子资源 | 唯一键 `(repo, id_key)`、`(repo, id_key, version_key)`，语言和安装项按父版本及各自标识唯一。清单 JSON 大小受限 |
| 搜索投影 | 每包一行摘要，`(repo, field, value_key, id_key)` 支持字段检索。按 ID 键推进候选，批量读取版本摘要，避免深 OFFSET 和逐包 SQL |
| 代理缓存 | 仓库、代次、合约和完整查询范围唯一，保存有效期、校验器与失效状态 |
| 搜索会话 | 令牌唯一，按会话、成员和包键检索暂存结果，按到期时间清理 |

身份键在协议层统一生成，原始拼写用于回显及 `Exact`。两库使用相同的二进制键比较，避免由默认排序规则决定软件身份。
ID 和版本的大小写等价性用参考服务和 Windows 用例固定。版本保留原始字符串，不用 SemVer 归一化或替客户端选择最新版本。
共享状态在 MySQL 或 PostgreSQL 中，本地仅允许经 `LocalCacheFactory` 或 `SharedCache` 创建有明确有效期的可重建缓存。
两套 Flyway 脚本在实现时分配相同版本，覆盖空库、升级、重复启动和历史校验和。

## 8. 鉴权、管理与运维

- 除发现端点外，所有请求按[仓库权限](../security-model.md)校验。匿名读取取决于匿名配置与角色。显式无效凭据返回 401，已认证但无权返回 403。
  管理写入使用 kkRepo 的 Basic 或 GenericToken，按 POST、PUT、DELETE 分别检查 `ADD`、`EDIT`、`DELETE`。搜索 POST 始终要求 `READ`。
- [源的自定义头][source]为 `Windows-Package-Manager`。不把它自动解释为 kkRepo 令牌。源认证、管理 API 凭据和安装项认证各自独立。
  不承诺 Azure 密钥或原生 Entra ID 登录。后续引入私有源时须单独验证认证发现和客户端登录。
- 路径只解码一次。[内容选择器](../content-selectors.md)按操作目标校验，搜索命中按清单路径批量检查后再计数。Group 权限作用于入口仓库，不授予成员直连权限。
  [路由规则](../routing-rules.md)同样约束缓存命中。组内跳过被阻止的成员。
- Admin 复用现有创建流程和存储配置。Browse 只展示已交付能力。外部下载没有本地 asset，不得显示已扫描或已阻断。
  过期缓存回收独立于已发布内容的 Cleanup。首期不开放通用组件上传、自动清理或 Nexus 内容迁移。
- 为请求字节、展开后的响应、候选批次、回源次数、总时限及会话容量设置上限。在双库压测中记录这些上限及超限行为，避免把局部结果当作完整集合。
  审计发布、替换和删除，记录查询耗时、候选量、缓存命中、远端状态和过期回收延迟。
  凭据、令牌和请求正文不写入日志或指标标签。

## 9. 实施与验收顺序

| 阶段 | 验收条件 |
| --- | --- |
| M0 协议基线 | 先在 `compat-test` 固定微软参考服务和 Windows 客户端的请求、状态、头和响应内容。覆盖源协商、空结果、精确查询、分页、市场与认证能力，记录第 2、3 节的规范差异 |
| M1 Hosted | 完成组合清单读写、搜索、权限和双库迁移。两个副本并发创建同一包只成功一次，替换与删除无中间可见状态。校验失败不改变旧包，重建同名仓库不复用旧身份 |
| M2 Proxy | 用受控上游测条件请求、范围隔离、确定缺失、故障和配置变更。令牌与正文原样配对，跨副本读完多页，失败时不伪造目录或未命中 |
| M3 Group | 核对成员顺序、同包多版本、重复版本和权限变化。保存两库查询计划、首个非空页延迟、全量耗时和暂存峰值。测试重放、接管和会话回收 |
| M4 细粒度管理 | 按四类资源逐项验证 CRUD 及中间状态可见性，核对权限和 `ALLOW_ONCE`。公开管理入口前验证删除版本与删除整包的区别 |
| M5 性能验收 | 对比缓存前后的清单读取、搜索与分页、Group 合并和并发发布，按数据库和运行时提交可复现的性能基线 |

每个实现阶段都需在打包后的 JVM 和 Native 服务上覆盖 MySQL、PostgreSQL。用固定版本的 Windows 客户端执行第 2 节命令，
比对下载文件的 SHA-256，并在隔离环境安装、卸载测试程序。记录客户端版本、HTTP 轨迹和实际结果。
验收通过后同步中英文使用指南、客户端示例和兼容性矩阵。分别报告参考服务、模拟上游与真实客户端的结果。

### M5 性能验收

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
