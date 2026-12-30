# WinGet 仓库使用指南

[English](../../en/repository-guides/winget.md) · [仓库使用指南](README.md) · [实现设计](../dev/winget-repository-design.md)

使用 `Microsoft.Rest` 源分发 Windows 应用清单。WinGet 在客户端选择安装项，并用 `InstallerSha256` 校验下载的文件。REST 源管理清单，可另用 Raw 仓库存放或代理安装包。

## 创建软件源

在管理台的仓库页面创建所需仓库。以下名称可按实际情况替换。

| 仓库类型 | 配置 |
| --- | --- |
| `winget-hosted` | 发布完整 JSON 清单，或分开维护包、版本、语言和安装项。需要整包更新时选 `ALLOW` |
| `winget-proxy` | 远端填写最终的 REST 根地址，例如 `https://source.example.org/api`。上游须支持 `1.10.0` 合约 |
| `winget-group` | 按优先级加入 WinGet Hosted 和 Proxy 成员。不支持嵌套组或通过组写入 |

原生 WinGet 客户端使用允许匿名读取的源。请确认包可以向该网络内的用户开放，再给匿名角色授予入口仓库的 `READ` 权限。默认仅 `GET /information` 公开。源声明 `AuthenticationType=none`。直接调用 HTTP 接口可用 Basic 和 GenericToken，原生客户端不会自动把这些凭据传给安装包站点。

## 发布软件包

先把 MSI 上传到 `InstallerUrl` 指定的 HTTPS 地址，也可以使用启用 HTTPS 的 Raw Hosted 仓库。将下例中的路径和 URL 换成实际值。脚本直接读取本地安装包的摘要。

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
$credential = Get-Credential
Invoke-RestMethod $uri -Method Post -Credential $credential -ContentType 'application/json' -Body $manifest
Invoke-RestMethod "$uri/Contoso.Tool?Version=1.2.3" -Credential $credential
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
```

自动化验收可向 [winget-client-e2e.ps1](../../../scripts/ci/winget-client-e2e.ps1) 传入 `-Source`、`-Package`、`-Version` 和 `-Sha256`。脚本创建临时源，搜索、查看版本、[下载](https://learn.microsoft.com/zh-cn/windows/package-manager/winget/download)并校验文件，随后清除测试数据，不会执行安装程序。

## 在内网缓存安装包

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
- 代理首次访问时检查源能力。需要额外必填条件、同意条款或 Entra ID 的上游不可用。地址必须包含部署前缀且不能依赖跳转。清单和确定未命中结果由数据库跨副本共享。元数据缓存时间设为零可禁用缓存。回源失败返回 502，手工使缓存失效也会使相关的分页令牌失效。
- Group 按成员顺序合并版本，同版本使用第一个命中成员的完整记录。先收齐远端搜索摘要，再按包 ID 与本地结果合并。远端任意一页失败会使搜索失败。新搜索会重新访问上游。
- 每页最多 100 个包，`MaximumResults` 限制整个结果集。搜索续页重发相同正文，并把返回的 `ContinuationToken` 放入同名请求头。管理集合使用同名查询参数。令牌有效期 5 分钟，过期或收到 409 时重新查询。
- 搜索请求上限 64 KiB，清单与响应上限 4 MiB，单包搜索投影上限 512 KiB 和 4,096 个不同检索词。上游搜索最多 64 页、8 MiB，在两次调用间检查 30 秒时限。每个仓库最多同时保留 256 个搜索会话、64 MiB 快照。超限返回 503 时请缩小查询范围。
- 本实现面向[微软 REST 源协议](https://github.com/microsoft/winget-cli-restsource/blob/1.10.1/documentation/WinGet-1.10.0.yaml)。暂不支持预建索引社区源、YAML 同步、Store 交易、通用组件上传、Browse 清单详情、自动清理已发布清单或 Nexus 内容迁移。
