# WinGet REST 性能基线

[English](../../en/dev/winget-performance-baseline.md) · [设计和验收条件](winget-repository-design.md) · [使用指南](../repository-guides/winget.md)

## 环境与范围

在使用通用组件、资产和 Blob 的版本上，比较 `473a2ce7` 和 `708942b4`。每库通过发布 API 写入 10,000 个包、30,000 个版本。两个 JVM 共享同一数据库和测试文件存储，客户端匿名读取。环境为 macOS、Intel i9-9880H、64 GiB、Java 25，每个实例最多 570 MiB 堆、3 个活跃处理器。PostgreSQL 16.15 和 MySQL 8.0.46 使用本机 Docker 的内存文件系统，两组测试依次运行。

以下数据测量 HTTP 请求。代理测试读取完整清单，受控上游每次 GET 等待 20 ms。安装文件的传输时间、生产对象存储、真实广域网、Native 运行时和十万包规模仍待单独测量。

## 缓存和搜索

`708942b4`，8 个并发客户端，每项运行 3 轮。每轮每种读取模式 120 次，每条搜索 24 次。每列按轮取中位数，依次为延迟 p50、p95（毫秒）和吞吐量（请求/秒）。

| HTTP 操作 | MySQL | PostgreSQL |
| --- | ---: | ---: |
| 直连上游 | 30.83 / 37.15 / 247.19 | 31.64 / 36.00 / 243.63 |
| 关闭缓存 | 49.84 / 57.61 / 155.99 | 42.81 / 55.76 / 173.00 |
| 冷读并写入 | 147.47 / 179.27 / 51.34 | 158.00 / 215.00 / 47.64 |
| 同副本命中 | 29.85 / 37.03 / 252.17 | 21.48 / 27.78 / 358.27 |
| 跨副本命中 | 37.47 / 46.53 / 202.15 | 26.31 / 33.95 / 290.74 |
| 精确 ID | 35.78 / 41.18 / 209.55 | 35.60 / 47.70 / 200.64 |
| 名称前缀，20 项 | 49.56 / 86.94 / 127.67 | 27.41 / 34.09 / 261.76 |
| 名称子串，20 项 | 47.52 / 53.12 / 156.44 | 26.22 / 31.88 / 280.77 |
| 标签无结果 | 1564.82 / 1709.97 / 4.79 | 955.28 / 978.11 / 8.22 |

每库每种未命中模式（直连、禁用缓存、冷读）各触发 360 次上游清单 GET。冷读使用新的包 ID，包含写 Blob 和更新索引的开销。随后在原副本和另一副本重读相同的键，两库合计 1,440 次命中，回源次数为 0。读取结果校验包 ID、版本和安装包摘要。

### 搜索优化前后

相同查询的 p95（毫秒），左侧为 `473a2ce7`，右侧为 `708942b4`。

| 查询 | MySQL | PostgreSQL |
| --- | ---: | ---: |
| 精确 ID | 44.14 → 41.18 | 40.85 → 47.70 |
| 名称前缀 | 145.66 → 86.94 | 53.31 → 34.09 |
| 名称子串 | 1951.78 → 53.12 | 1353.10 → 31.88 |
| 无匹配标签 | 1879.59 → 1709.97 | 1639.55 → 978.11 |

搜索限定 20 个结果。读取批次按剩余结果数截断，遇到不符合权限或条件的候选时继续取下一批。复用组件关键词先排除明显不匹配的候选。名称子串 `P0000` 在目录前段有足够多命中，收益最大。精确 ID 的耗时变化很小。无匹配标签仍需扫描整个目录，不能用命中查询推算最慢响应。

### 跨副本翻页

同一次顺序遍历中，每页最多 100 个包，请求交替发给两个副本。下表为首屏和全部页面的总耗时（毫秒），每个目录执行一次。检查了续页令牌未循环、ID 无重复、总数符合预期。

| 入口 | 不同包 ID | 页数 | MySQL 首屏 / 全部 | PostgreSQL 首屏 / 全部 |
| --- | ---: | ---: | ---: | ---: |
| Hosted | 10,000 | 100 | 87.63 / 4250.80 | 33.12 / 2882.23 |
| Proxy | 126 | 2 | 34.70 / 72.73 | 23.50 / 53.17 |
| Group | 10,126 | 102 | 54.45 / 5508.90 | 39.76 / 3883.58 |

## 复现和原始记录

使用隔离的两个副本 `A` 和 `B`，`DB` 为 `mysql` 或 `postgresql`。设置空闲本机端口 `PORT`，允许实例访问该受控回环上游。创建空的 WinGet Hosted `perf`（允许写入）和两个指向 `http://127.0.0.1:$PORT/api` 的代理 `remote` 和 `nocache`，元数据和内容缓存时间分别设为 1,440 分钟和 0 分钟。创建 Group `big`，依次加入 `perf`、`remote`。给匿名角色读取权限。安装 Python `requests`，通过环境变量提供 `KKREPO_USER` 和 `KKREPO_PASSWORD` 用于写入。每个新目录只需执行一次 `--seed`。在仓库根目录运行[测试脚本](../../../scripts/perf/winget-rest.py)。

```sh
python3 scripts/perf/winget-rest.py "$A" "$B" --database "$DB" --port "$PORT" --size 10000 --seed
python3 scripts/perf/winget-rest.py "$A" "$B" --database "$DB" --port "$PORT" --size 10000 \
  --workers 8 --samples 120 --search-samples 24 --rounds 3 > "$DB-final.jsonl"
```

- 优化前 [MySQL](../../en/performance/winget/mysql-binary.jsonl) · [PostgreSQL](../../en/performance/winget/postgresql-binary.jsonl)
- 优化后 [MySQL](../../en/performance/winget/mysql-final.jsonl) · [PostgreSQL](../../en/performance/winget/postgresql-final.jsonl)

### 安装文件复用

[HTTPS 镜像测试](../../../scripts/ci/winget-installer-e2e.py)使用不可执行的测试文件。创建 WinGet Hosted 仓库 `cli` 和 Raw Proxy 仓库 `installer-raw`，使后者指向 `https://127.0.0.1:$PORT/downloads/` 并开启内容缓存。两个临时实例应共享存储、允许该回环地址并信任 `127.0.0.1` 测试证书。两个实例都配置 `KKREPO_WINGET_INSTALLER_MIRRORS=cli=installer-raw` 和 `KKREPO_EXTERNAL_BASE_URL=https://repo.example.test`。脚本发布临时清单，检查返回地址，分别从两个副本请求 Raw 路径并核对 SHA-256，要求只回源下载一次。脚本会删除临时清单，文件缓存遵循 Raw 代理的保留策略。

```sh
python3 scripts/ci/winget-installer-e2e.py "$A" "$B" --port "$PORT" --hosted cli --raw installer-raw \
  --external https://repo.example.test --cert "$CERT" --key "$KEY"
```
