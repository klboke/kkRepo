# VS Code / Open VSX 仓库指南

kkRepo 实现 Eclipse Open VSX Registry HTTP API 以及 VS Code Gallery 兼容接口，支持
hosted、proxy、group 三种仓库类型。

## 仓库类型

| 场景 | Recipe | 说明 |
| --- | --- | --- |
| 私有扩展发布 | `openvsx-hosted` | 唯一接受发布的类型，使用 `.vsix` 发布，extension/version/targetPlatform 坐标不可变 |
| 镜像 `open-vsx.org` | `openvsx-proxy` | 元数据与 VSIX 按 TTL 缓存 |
| 聚合多个 Registry | `openvsx-group` | 按成员顺序读取，第一个在线成员命中版本 |

Proxy 默认远端为 `https://open-vsx.org/`。可通过管理界面或 `/internal/repositories` API 创建。

## 客户端配置

元数据地址：

```text
https://nexus.example.com/repository/openvsx-hosted/api/<namespace>/<extension>
```

VS Code 兼容编辑器可配置自定义 Gallery：

```json
{
  "extensionsGallery": {
    "serviceUrl": "https://nexus.example.com/repository/openvsx-group/vscode/gallery",
    "itemUrl": "https://nexus.example.com/repository/openvsx-group/vscode/item",
    "latestUrlTemplate": "https://nexus.example.com/repository/openvsx-group/vscode/gallery/{publisher}/{name}/latest"
  }
}
```

`latestUrlTemplate` 可省略。Gallery 返回每个目标平台的最新版本，编辑器请求时返回全部版本，因此支持
`--install-extension publisher.name@version`、平台专用包以及 `--pre-release`。预发布版本指使用
`vsce package --pre-release` 构建的包。

## 发布

只能发布到 hosted 仓库。proxy 和 group 会以 `405` 拒绝发布；group 没有写入目标，请将 `ovsx publish`
指向 hosted 成员。

创建域为 `OpenVsxToken` 的 API Key（管理界面的 API Keys，或 Browse 界面的 **My Token**），然后：

```bash
ovsx publish \
  --registryUrl https://nexus.example.com/repository/openvsx-hosted \
  --pat "$OPENVSX_TOKEN" \
  acme-demo-1.0.0.vsix
```

对应接口：

```text
POST /repository/openvsx-hosted/api/-/publish?token=<OpenVsxToken>
Content-Type: application/octet-stream
```

也支持 `Authorization: Bearer`、`X-API-Key` 以及 Components API/UI 的 `.vsix` 上传。

## 行为说明

- `.vsix` 必须包含 `extension/package.json`，并声明 `publisher`、`name`、`version`。
- 扩展标识取自归档内容，与提交的文件名无关；未知的目标平台会被拒绝。
- hosted 的 `verified` 为 `false`，因为 kkRepo 没有 namespace 所有权的依据；proxy 保留上游的发布者
  （`publishedBy`）和 `verified` 状态，经由 group 读取时也一样，上游未提供时为 `false`。
- proxy 不列出 kkRepo 未知目标平台的包。
- hosted 的扩展版本坐标不可变；重复发布会被拒绝。
- proxy 会缓存上游元数据和 VSIX，并把元数据中的 `files`、`allVersions`、`namespaceUrl`
  改写到当前仓库。
- `open-vsx.org` 会把 VSIX 下载重定向到 `openvsx.eclipsecontent.org`。请将该主机加入 proxy 的重定向
  允许列表（`proxy.allowedRedirectHosts`），否则只能读取元数据，下载会被拒绝。
- proxy 列出每个扩展最新的 100 个包（版本与目标平台的组合）；如果列表被预发布版本占满，还会补充各平台的
  最新正式版。更早的版本仍可通过明确的版本号访问。
- group 按成员顺序合并版本，第一个成员优先；支持嵌套 group 和循环检测。
  文件请求与元数据采用相同的选择：任一成员的精确平台包优先于靠前成员的 universal 包。
- 通过 group 请求明确的版本时，尚无该版本元数据的 proxy 成员会向其上游查询。
- group 只读：发布和删除返回 `405`。
- VSIX 会被纳入制品扫描；Browse/Search 展示扩展、版本、校验和与大小。

## 已知限制

- 不校验 VSIX 加密签名，不实现 publisher 所有权、trusted publishing、评分/评论等 Marketplace 功能。
- targetPlatform 变体按独立 component version 存储；针对某个平台的请求、
  版本列表和搜索只包含该平台的包，以及用于补足缺失版本的 universal 包。
- proxy/group 的搜索和 namespace 列表基于已缓存的扩展；冷启动不会全量爬取上游。
- Nexus 没有原生 Open VSX 格式，因此不涉及该格式的 Nexus 内容迁移。

## 相关文档

- [Open VSX API](https://open-vsx.org/v3/api-docs)
- [设计说明](../../en/dev/openvsx-repository-design.md)
