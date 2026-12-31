# WinGet 仓库指南

kkRepo 实现 WinGet REST source API（`/api/...`），支持 `hosted`、`proxy` 和 `group` 三种仓库。
WinGet 客户端可以通过 HTTP 搜索包、解析精确版本并读取合并后的包清单。

## 创建仓库

| 用途 | Recipe | 建议配置 |
| --- | --- | --- |
| 私有清单 | `winget-hosted` | 清单保存在元数据表中；创建时仍需已配置的 blob store |
| 上游镜像 | `winget-proxy` | Remote URL 指向另一个 WinGet REST source |
| 统一入口 | `winget-group` | Hosted 在前，Proxy 在后 |

创建这几种仓库时必须提供已存在的 `blobStoreName`：清单本身保存为 SQL 元数据、不会写入 blob
store，但仓库创建总是要求配置一个存储。

Proxy 的 remote 是 `Microsoft.Rest` 类型的 WinGet source（REST source API，而不是预索引的社区包
目录）。Remote URL 是上游 REST source 的根地址。WinGet 会在 source 地址后追加
`/information`、`/manifestSearch` 和 `/packageManifests`；kkRepo 同时接受仓库根路径和参考实现使用的
`/api/` 前缀形式。kkRepo 只缓存清单：安装程序由客户端按清单中的 `InstallerUrl` 下载，缓存清单
并不等于离线安装包镜像。

## 配置客户端

```bash
winget source add \
  --name kkrepo \
  --arg https://nexus.example.com/repository/winget-group \
  --type Microsoft.Rest
winget source list
winget search --source kkrepo contoso
winget install --source kkrepo --id Contoso.Tool --version 1.2.3
```

`--arg` 只填写仓库 URL。WinGet 会追加 `/information`、`/manifestSearch` 和 `/packageManifests`；
kkRepo 同时接受这些路径和参考 REST source 使用的 `/api` 前缀形式。

私有 source 可以通过 WinGet 自定义 header 传入 kkRepo API token：

```bash
winget source add --name kkrepo-private \
  --arg https://nexus.example.com/repository/winget-hosted \
  --type Microsoft.Rest \
  --header "Bearer $KKREPO_TOKEN"
```

kkRepo 将 `Windows-Package-Manager` 的值识别为 API token（可带或不带 `Bearer ` 前缀），
同时也支持常规 `Authorization` header。

## 发布清单

Hosted 仓库接受 WinGet 使用的合并清单：

```bash
curl --fail-with-body \
  -H "Authorization: Bearer $KKREPO_TOKEN" \
  -H "Content-Type: application/json" \
  --data @manifest.json \
  https://nexus.example.com/repository/winget-hosted/api/packageManifests
```

`POST /api/packageManifests` 追加版本，已存在相同
`(PackageIdentifier, PackageVersion, Channel)` 时返回 `409`。
`PUT /api/packageManifests/{id}` 替换该包的全部版本；
`DELETE /api/packageManifests/{id}` 删除整个包或通过查询参数删除指定 `PackageVersion`。
在 hosted 仓库上，`POST` 需要 add 权限，`PUT` 会替换已有版本，因此需要 edit 权限，
`DELETE` 需要 delete 权限。

## API 行为

- `GET /api/information` 返回支持的契约版本，不要求认证。
- `POST /api/manifestSearch` 是只读操作，需要 read 权限；支持 query、inclusions、filters、
  maximum results 和 continuation token。
- `GET /api/packageManifests/{PackageIdentifier}` 返回合并清单，可用查询参数 `Version` 和
  `Channel` 过滤。
- 非法 JSON、未知匹配字段、标识不一致和重复版本会返回 JSON 错误体。
- Proxy 和 group 只读。Proxy 清单按仓库 content TTL 缓存在共享元数据表中；group 按配置顺序
  合并成员结果。

## 运维与排查

- WinGet 清单是元数据而不是 Blob；Cleanup、制品扫描和 Browse 资产视图不适用于该格式。（Browse
  的欢迎页目录会显示 winget 包及数量与图标；没有清单详情视图。）
- Hosted 搜索在还有剩余结果时返回 `ContinuationToken`。Proxy 搜索每次响应最多合并十个上游页，
  满足客户端的 `MaximumResults` 时会提前停止；上游仍有结果时返回 `ContinuationToken`。
  与 WinGet 客户端一样，在 `ContinuationToken` 请求 header 中回传该 token 即可继续。Group 搜索
  每次请求返回一个有界页面，成员仍有结果时返回可续传的 `ContinuationToken`。
- 上游故障时，Proxy 搜索使用缓存清单应答，且回退页面会携带缓存偏移量的 `ContinuationToken`，
  剩余位置可以跨请求、跨副本续传。继续上游位置 token 的请求除外：此时返回 `502`，
  而不会从第一条结果重新开始。
- Proxy 仓库把配置的 Remote URL 视为 WinGet source 地址：协议端点
  （`/manifestSearch`、`/packageManifests/{id}`）直接追加在该地址之后，与客户端配置同一
  source 时的请求路径一致；以 `/api` 结尾的 source 保持原有布局。
- `packageManifests` 返回 `404` 表示标识或版本不存在；发布返回 `409` 表示相同版本和通道已存在，
  应发布新版本或使用 `PUT` 替换。
- `415` 表示请求的 `Content-Type` 不是 `application/json`。
- 如果 `winget search` 没有结果，确认 source 地址能访问
  `.../repository/<name>/information`（或 `/api/information`），并确认客户端信任 HTTPS 证书。

## 相关文档

- [WinGet REST source 参考](https://github.com/microsoft/winget-cli-restsource)
- [WinGet 清单 schema](https://github.com/microsoft/winget-cli/tree/master/schemas/JSON/manifests)
- [兼容性矩阵](../compatibility-matrix.md#repository-format-matrix)
