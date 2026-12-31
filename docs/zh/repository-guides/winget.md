# WinGet 仓库使用指南

[English](../../en/repository-guides/winget.md) · [仓库使用指南](README.md) · [实现设计](../dev/winget-repository-design.md)

WinGet 从 REST 源读取清单，再按 `InstallerUrl` 下载安装包，核对 `InstallerSha256`。kkRepo 可以把 MSI、EXE 等安装包和清单存放在同一版本目录，也可以保留指向发布者的地址。

## 创建软件源

在管理台的仓库页面创建所需仓库。以下名称可按实际情况替换。

| 仓库类型 | 配置 |
| --- | --- |
| `winget-hosted` | 发布完整 JSON 清单，或分开维护包、版本、语言和安装项。需要整包更新时选 `ALLOW` |
| `winget-proxy` | 远端填写最终的 REST 根地址，例如 `https://source.example.org/api`。上游须支持 `1.10.0` 合约 |
| `winget-group` | 按优先级加入 WinGet Hosted 和 Proxy 成员。不支持嵌套组或通过组写入 |

## 浏览、搜索和上传

- 在 **Browse** 展开 `7zip.7zip / 26.06`。发布时附带 MSI 的版本会同时显示 `manifest.json` 和 `7z2606-x64.msi`。点击版本可复制 WinGet 命令，点击文件可查看大小、摘要和来源。代理目录只显示已缓存的内容。
- 在 **Search → WinGet** 查找组件，搜索结果链接到版本目录。Admin 的 Asset Count 和 Logical size 分别统计本仓库的文件数与逻辑字节数。Group 引用成员，自身不重复计数。
- 在 **Upload** 选择 WinGet Hosted，选择一份 REST JSON 清单，并可多选安装包。文件按 SHA-256 与清单匹配，名称取自清单的 URL。任一附件不匹配时整次发布失败。未附带的安装项仍可指向原发布者。需要 `ADD`，已存在的包返回 409。

同版本中两个安装包同名但内容不同，kkRepo 会在文件名前加上各自的 SHA-256 和连字符。文件名过长时只截短原文件的主名，保留完整摘要和扩展名。用 `Market` 筛选清单时，匹配的本地安装包仍使用同一个下载地址，并保留入口仓库的认证声明。

增删架构、改名或交换文件名时，kkRepo 按 SHA-256 保留同一版本内仍匹配的附件。编辑 GET 返回的清单时，请保留每个安装项的 `InstallerIdentifier`。这样即使多个架构共用一个本地文件，也能分别保留原发布地址。可以读取 Hosted 清单，合并版本后再 PUT 回去。仓库会保留本地附件和原发布地址，不会将自动生成的 Entra 声明写入清单。

**在 Browse 删除 Hosted 的 `manifest.json` 会同时删除该版本的附件，并从 Search 移除该版本。** 单独删除安装包时，清单和原发布地址会保留。

## 安装和发布权限

只有 `GET /information` 允许无凭据发现源的认证方式。搜索、获取清单和下载本地安装包分别检查入口仓库的 `READ`。通过 Group 安装时，入口就是 Group。

| 使用场景 | 配置与凭据 |
| --- | --- |
| 允许匿名安装 | 开启匿名访问，给匿名角色授予入口仓库的 `READ`。原生 `winget` 可直接搜索、下载和安装 |
| 限制下载 | 关闭匿名访问或移除匿名角色对该入口的 `READ`。原生客户端使用下方的 Entra ID 配置，HTTP 工具可使用 GenericToken 或 Basic |
| 发布到 Hosted | 无论是否开启匿名访问，发布者都须认证并具备对应的写权限。浏览器使用登录会话，发布脚本可使用 **My Token → GenericToken** |

`winget install` 没有传入通用 Bearer 令牌的选项。[`--header`](https://learn.microsoft.com/zh-cn/windows/package-manager/winget/source) 设置 `Windows-Package-Manager` 请求头，值可能出现在[客户端详细日志](https://github.com/microsoft/winget-cli/blob/e83fda9e19f52f1fc302935f7338bb6f0444d4d1/src/AppInstallerRepositoryCore/Rest/RestClient.cpp#L49-L58)中。不要把令牌放进这个参数。使用外部 `InstallerUrl` 时，文件访问权限由目标站点决定。

关闭匿名访问会要求用户登录。默认情况下，已登录用户还会获得 `nx-anonymous` 角色，其初始权限允许读取所有仓库。若仅允许部分用户读取，请检查[默认角色](../content-selectors.md)，或在所有副本将 `KKREPO_DEFAULT_AUTHENTICATED_ROLE_ID` 设为空并显式授予 `READ`。此设置影响所有格式。只授权 Group 时，清单和安装包都使用 Group 地址。

### 为私有源配置原生客户端登录

原生 `winget` 没有类似 `docker login` 的命令来登录 kkRepo 本地账号。[`--authentication-account`](https://learn.microsoft.com/zh-cn/windows/package-manager/winget/install) 指定 Windows 登录时使用的账户，`--authentication-mode` 控制是否允许弹窗。脚本可通过 HTTPS 使用 HTTP Basic 直接提交 kkRepo 用户名和密码。

原生客户端可通过 [Microsoft Entra ID](https://github.com/microsoft/winget-cli-restsource/blob/main/Tools/PowershellModule/doc/WingetRestSource.md) 访问私有源。管理员先在现有 OIDC realm 配置颁发者、受众和签名密钥，给映射后的角色授予读取权限，再在所有副本设置以下参数。关闭匿名访问后，客户端仍可先发现源，再登录访问清单和本地安装包。请在自己的租户验证登录、下载和安装。

```properties
KKREPO_WINGET_ENTRA_SOURCES=winget-group
KKREPO_WINGET_ENTRA_RESOURCE=api://your-application-id
```

`KKREPO_WINGET_ENTRA_SCOPE` 可选。资源、作用域和 OIDC 的受众必须与租户配置相符。以上参数只声明客户端认证方式，不会自动创建租户、角色或授权。

## 发布软件包

在发布环境中从密钥管理工具注入 `KKREPO_TOKEN`，只给发布账号授予所需权限。可将清单和安装包一起提交。示例中的文件名应与清单中 `InstallerUrl` 的末段一致。`winget.installer` 可重复。清单使用微软 REST 的 `PackageIdentifier` 和 `Versions` 结构。

```sh
curl -fsS -H "Authorization: Bearer $KKREPO_TOKEN" -F 'winget.asset=@manifest.json;type=application/json' \
  -F 'winget.installer=@Contoso.Tool-1.2.3.msi' \
  'https://repo.example.com/service/rest/v1/components?repository=winget-hosted'
```

以下 PowerShell 示例只发布清单。先把 MSI 上传到 `InstallerUrl` 指定的 HTTPS 地址，再用本地文件计算 SHA-256。将示例路径和 URL 换成实际值。

```powershell
$installer = 'C:\release\Contoso.Tool-1.2.3.msi'
$sha = (Get-FileHash $installer -Algorithm SHA256).Hash
$manifest = @{
  PackageIdentifier = 'Contoso.Tool'
  Versions = @(@{
    PackageVersion = '1.2.3'
    DefaultLocale = @{
      PackageLocale = 'en-US'
      PackageName = 'Contoso Tool'
      Publisher = 'Contoso'
      License = 'MIT'
      ShortDescription = 'A command line tool for Contoso.'
      Tags = @('cli')
    }
    Installers = @(@{
      Architecture = 'x64'
      InstallerType = 'msi'
      InstallerUrl = 'https://downloads.example.com/releases/Contoso.Tool-1.2.3.msi'
      InstallerSha256 = $sha
    })
  })
} | ConvertTo-Json -Depth 12
$uri = 'https://repo.example.com/repository/winget-hosted/packageManifests'
$headers = @{ Authorization = "Bearer $env:KKREPO_TOKEN" }
Invoke-RestMethod $uri -Method Post -Headers $headers -ContentType 'application/json' -Body $manifest
Invoke-RestMethod "$uri/Contoso.Tool?Version=1.2.3" -Headers $headers
```

`POST /packageManifests` 要求 `ADD`，创建成功返回 201，包已存在返回 409。更新时先在发布端合并要保留的版本，再用 `EDIT` 权限执行 `PUT /packageManifests/{id}`。**整包替换会删除请求中省略的旧版本**，多个发布者需要协调更新。`DELETE /packageManifests/{id}` 要求 `DELETE`，删除整个包，不能附带查询参数。

只操作单个资源时，使用 `/packages`、`/packages/{id}/versions`，或者版本下的 `/packages/{id}/versions/{version}/locales` 和同级 `installers`。对集合执行 GET 或 POST，在集合路径后追加资源标识，执行 GET、PUT 或 DELETE。版本本身包含 `DefaultLocale`。附加语言以 `PackageLocale` 标识，安装项使用接口返回的 `InstallerIdentifier`。管理接口可以保存未完成的包，只有具备安装项的版本才会出现在搜索和清单中。`ALLOW_ONCE` 允许创建和删除，禁止 PUT。`DENY` 禁止写入。

## 接入客户端

在有管理员权限的 Windows 终端执行[源管理命令](https://learn.microsoft.com/zh-cn/windows/package-manager/winget/source)。源使用受信任的 HTTPS 证书，地址填写仓库根路径。

```powershell
winget source add --name kk-winget --arg https://repo.example.com/repository/winget-group --type Microsoft.Rest
winget search --source kk-winget Contoso
winget show --source kk-winget --id Contoso.Tool --exact --versions
winget download --source kk-winget --id Contoso.Tool --exact --version 1.2.3
winget install --source kk-winget --id Contoso.Tool --exact --version 1.2.3
```

[Windows 客户端脚本](../../../scripts/ci/winget-client-e2e.ps1) 默认仅下载和校验。现有的客户端 E2E 矩阵在独立 Windows 作业中用 GenericToken 发布测试 EXE 和清单，检查撤销与匿名开关，再从匿名可读的 HTTPS Group 添加源、搜索、下载、安装、运行和卸载。安装模式仅限回环地址上的专用测试包。

## 在内网缓存安装包

WinGet Proxy 在客户端请求安装包时才下载文件。仅改写已缓存完整清单中符合仓库出站规则的静态地址。上游之外的站点须符合现有的 HTTPS 及重定向策略。安装包写入版本目录前要核对清单中的 SHA-256。源没有可缓存的完整清单、带签名查询参数或声明独立身份验证时，保留原地址。使用相同版本和文件名但不同摘要时，旧附件随清单更新而撤下。

缓存 `Market` 的查询结果时，代理会检查所有含可代理安装项的版本。只要缺少某个版本的完整清单，就补查一次指定版本的完整清单。未指定 `Version` 时，一次查询覆盖所有版本，已缓存的旧版本不会阻止缓存新版本。只有版本、原始 URL 和 SHA-256 都与有效的完整清单一致，才复用本地安装包地址。即使筛选后只剩一个同名安装包，文件名也保持不变。

代理另一个 kkRepo Group 时，安装包地址可以带唯一的 `sha256` 查询参数。地址必须匹配配置的上游和对应的包名、版本、文件名，参数值必须等于 `InstallerSha256`。其他带查询参数的地址保持原样。符合条件的文件仍受仓库缓存策略约束。

**可选的 Raw 代理**
默认由 WinGet 直接从发布站点下载。对于文件路径包含版本且内容不变的安装包，可创建名为 `win-files` 的 `raw-proxy`，远端为 `https://downloads.example.com/releases/`，并为客户端授予该仓库的读取权限。给**每个副本**配置下列环境变量并重启。

```properties
KKREPO_EXTERNAL_BASE_URL=https://repo.example.com
KKREPO_WINGET_INSTALLER_MIRRORS=winget-group=win-files,winget-proxy=win-files
```

每项配置将一个入口仓库绑定到已有的 Raw 代理。按配置顺序选用首个匹配的 HTTPS 路径前缀，返回清单中的安装地址变为 `https://repo.example.com/repository/win-files/Contoso.Tool-1.2.3.msi`，保存的原清单和摘要保持不变。仅改写普通静态路径。含查询参数、签名、片段或转义字符的 URL、需要独立认证的安装项和 Store 项保留原地址。已绑定的仓库不存在、离线或上游未启用 HTTPS 时返回 503。建议为受信任的下载站点建立专用 Raw 代理。

首次下载写入 Raw 存储，后续请求受该仓库的权限、路由和缓存有效期约束。WinGet 在下载后按原 SHA-256 校验。不同版本复用可变的 URL 会导致缓存内容与摘要不一致，上游修正后须单独使 Raw 缓存失效。仅缓存清单无法保证离线安装，断网使用前应从目标网络做一次完整下载验证。

## 搜索、缓存与限制

- `POST /manifestSearch` 要求 `READ`，请求示例为 `{"Query":{"KeyWord":"Contoso","MatchType":"StartsWith"},"MaximumResults":20}`。`Query` 与 `Inclusions` 取并集，再应用全部 `Filters`。支持 `Exact`、`CaseInsensitive`、`StartsWith` 和 `Substring`，其他模式返回 400。
- 请求头 `Version: 1.10.0` 选择合约，查询参数 `?Version=1.2.3` 精确选择包版本。`Market=US` 会排除未声明适用市场的安装项。未命中按微软参考服务返回 204。不支持非空频道。
- Proxy 按需核对上游能力。上游要求额外条件、同意条款或 Entra ID 时无法代理。默认勾选 **Respect upstream cache headers**，遵守 `no-store` 等指令。仅在允许缓存的可信上游取消勾选，改用仓库 TTL。`private`、`Vary: *` 仍不缓存。元数据和内容缓存时间分别控制清单与安装包。元数据 TTL 为 0 时跳过清单缓存，已缓存过的版本也保留上游安装包地址。正缓存跨副本共享，未命中与发现结果按节点短期缓存。
- Group 按成员顺序合并版本，同版本使用第一个命中成员的完整记录。Group 清单中的本地安装包地址带有 `?sha256=…`，手动下载时请保留该参数，以获取与所选市场匹配的文件。Browse 按文件路径合并目录，下载时跳过无法提供该文件的成员。
- Group 搜索先收齐远端摘要，再按包 ID 与本地结果合并。远端任意一页失败会使搜索失败。新搜索会重新访问上游。每个副本可在上游缓存指令和元数据 TTL 允许时复用续页摘要，最长五分钟。首次访问另一副本可能需要重新读取所有上游页，重建后指纹不同则返回 409。每页都复核路由和权限。
- 并发读取同一个可缓存的清单或安装包时，多个副本协作回源一次，各请求独立返回内容。首次 HEAD 安装包也会下载完整文件并验证摘要。禁止缓存的响应可能需要为每次请求单独回源。
- 每页最多 100 个包，`MaximumResults` 限制整个结果集。搜索续页重发相同正文，并把返回的 `ContinuationToken` 放入同名请求头。管理集合使用同名查询参数。令牌有效期 5 分钟，过期或收到 409 时重新查询。
- 搜索请求最多 64 KiB，清单与响应最多 4 MiB。每版本最多 4,096 个检索词，单包搜索投影最多 512 KiB。上游搜索最多 64 页、8 MiB，在两次调用间检查 30 秒时限。详见[性能实测](../dev/winget-performance-baseline.md)。
- 本实现面向[微软 REST 源协议](https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/documentation/WinGet-1.10.0.yaml)。不支持预建索引社区源、YAML 同步、Store 交易或 Nexus 内容迁移。
