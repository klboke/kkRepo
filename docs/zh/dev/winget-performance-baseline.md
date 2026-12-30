# WinGet REST 性能基线

[English](../../en/dev/winget-performance-baseline.md) · [设计和验收条件](winget-repository-design.md) · [使用指南](../repository-guides/winget.md)

## 范围

首轮使用 `095fef31c` 的 JVM 可执行包。环境为 macOS 14.7.8、Intel i9-9880H、64 GiB 内存、Java 25。每个实例使用 3 个活跃处理器和最大 570 MiB 堆。MySQL 8.0.46 和 PostgreSQL 16.15 分别由两个副本共享。HTTP 客户端在本机运行，受控上游每次读取清单等待 20 ms。首轮测试与同机其他构建和数据库测试有重叠。

Hosted 使用 1 万个包 ID，每包 3 个版本。搜索分别测精确 ID、上限 20 项的名称前缀及子串、无匹配标签。Proxy 按不同的包 ID 读取完整清单，先用冷请求填充，再分别在同副本和另一副本读取相同的键。通过上游日志核对实际回源次数。独立搜索不携带续页令牌，未使用搜索结果缓存。

## 首轮实测

每项指标取 3 轮中位数，每轮、每个场景和并发度各 250 次 HTTP 请求。运行器会因状态或数据不符中止。两库合计 6,000 次热读均为零回源。并发 16 时，MySQL 跨副本热读 p95 为 104.01 ms，高于禁用缓存的 79.31 ms，未达到提议的延迟目标。仅凭耗时无法确定原因。

[MySQL 逐轮数据](../../en/performance/winget/mysql-initial.jsonl) · [PostgreSQL 逐轮数据](../../en/performance/winget/postgresql-initial.jsonl) · [MySQL 查询计划](../../en/performance/winget/mysql-plans.txt) · [PostgreSQL 查询计划](../../en/performance/winget/postgresql-plans.txt)

| 数据库 | 并发 | 请求 | p50 (ms) | p95 (ms) | 请求/秒 |
| --- | ---: | --- | ---: | ---: | ---: |
| MySQL | 1 | 直连上游 | 27.18 | 31.98 | 36.39 |
| MySQL | 1 | 禁用缓存 | 45.92 | 61.45 | 21.05 |
| MySQL | 1 | 首次回源 | 52.73 | 86.33 | 17.22 |
| MySQL | 1 | 同副本命中 | 16.56 | 21.99 | 55.01 |
| MySQL | 1 | 跨副本命中 | 17.84 | 26.87 | 50.22 |
| MySQL | 1 | 精确 ID | 23.49 | 34.81 | 39.96 |
| MySQL | 1 | 名称前缀 | 29.34 | 51.01 | 29.32 |
| MySQL | 1 | 名称子串 | 27.98 | 39.18 | 35.61 |
| MySQL | 1 | 标签无命中 | 13.45 | 16.05 | 76.59 |
| MySQL | 16 | 直连上游 | 38.52 | 51.11 | 382.80 |
| MySQL | 16 | 禁用缓存 | 60.25 | 79.31 | 247.08 |
| MySQL | 16 | 首次回源 | 89.76 | 145.52 | 161.81 |
| MySQL | 16 | 同副本命中 | 40.72 | 67.29 | 341.44 |
| MySQL | 16 | 跨副本命中 | 44.79 | 104.01 | 262.98 |
| MySQL | 16 | 精确 ID | 53.65 | 76.49 | 283.57 |
| MySQL | 16 | 名称前缀 | 64.86 | 106.92 | 226.07 |
| MySQL | 16 | 名称子串 | 64.79 | 85.68 | 232.75 |
| MySQL | 16 | 标签无命中 | 39.91 | 135.22 | 293.41 |
| PostgreSQL | 1 | 直连上游 | 28.63 | 31.41 | 35.31 |
| PostgreSQL | 1 | 禁用缓存 | 35.21 | 40.55 | 27.52 |
| PostgreSQL | 1 | 首次回源 | 37.61 | 45.31 | 25.54 |
| PostgreSQL | 1 | 同副本命中 | 7.34 | 9.30 | 123.83 |
| PostgreSQL | 1 | 跨副本命中 | 7.74 | 11.62 | 117.52 |
| PostgreSQL | 1 | 精确 ID | 9.91 | 13.37 | 90.68 |
| PostgreSQL | 1 | 名称前缀 | 14.61 | 21.35 | 62.48 |
| PostgreSQL | 1 | 名称子串 | 13.51 | 18.28 | 69.25 |
| PostgreSQL | 1 | 标签无命中 | 6.75 | 8.79 | 132.13 |
| PostgreSQL | 16 | 直连上游 | 33.61 | 44.51 | 446.69 |
| PostgreSQL | 16 | 禁用缓存 | 45.53 | 62.85 | 325.39 |
| PostgreSQL | 16 | 首次回源 | 45.78 | 70.70 | 325.49 |
| PostgreSQL | 16 | 同副本命中 | 28.30 | 50.84 | 491.43 |
| PostgreSQL | 16 | 跨副本命中 | 29.14 | 53.74 | 485.19 |
| PostgreSQL | 16 | 精确 ID | 32.00 | 50.01 | 458.16 |
| PostgreSQL | 16 | 名称前缀 | 36.63 | 62.66 | 357.79 |
| PostgreSQL | 16 | 名称子串 | 36.98 | 72.91 | 330.67 |
| PostgreSQL | 16 | 标签无命中 | 28.75 | 45.96 | 515.26 |

交替访问两个副本，Hosted 共 100 页。加入 126 个无序的上游结果后，混合组共 102 页，没有重复或遗漏。MySQL 和 PostgreSQL 首个组页面分别耗时 56.42 ms 和 36.07 ms，全量遍历分别用时 5.56 s 和 3.58 s。两库的深分页均使用主键范围扫描。

## 复测

在 `a7701632b` 上暂停其他构建后复测 16 并发，并在同一数据库中另建了一个含 10 万个包的仓库。原 1 万包仓库按名称搜索时，MySQL 的执行计划发生了变化。对高命中查询，数据库先关联并排序 1 万行，才取至多 128 行。`a1e49f0b3` 改为先对命中键去重、排序、限制数量，再读取对应摘要。压测上游也改为在开始监听前设置 TCP 连接队列长度。早期有一轮使用默认队列时连接被重置，未计入统计。

保留两个仓库，按每项 250 次有效请求跑三轮，下表为修改后各项中位数。MySQL 名称前缀的 p95 从 997.83 降到 94.70 毫秒，子串从 1,153.35 降到 89.28 毫秒。两库共 3,000 次热读全部零回源。MySQL 跨副本热读 p95 在前一次复测中优于禁用缓存（55.65 与 69.00 毫秒），本次仍未达标（71.80 与 65.74 毫秒）。本次部分时段主机还在下载验收样本，现有数据不足以确认 MySQL 跨副本热读延迟能稳定改善。

| 数据库 | 并发 | 请求 | p50 (ms) | p95 (ms) | 请求/秒 |
| --- | ---: | --- | ---: | ---: | ---: |
| MySQL | 16 | 直连上游 | 35.84 | 44.51 | 425.58 |
| MySQL | 16 | 禁用缓存 | 52.27 | 65.74 | 289.13 |
| MySQL | 16 | 首次回源 | 61.89 | 86.50 | 247.82 |
| MySQL | 16 | 同副本命中 | 32.95 | 56.83 | 445.43 |
| MySQL | 16 | 跨副本命中 | 35.02 | 71.80 | 350.88 |
| MySQL | 16 | 精确 ID | 47.31 | 76.83 | 282.31 |
| MySQL | 16 | 名称前缀 | 69.40 | 94.70 | 214.45 |
| MySQL | 16 | 名称子串 | 60.94 | 89.28 | 246.64 |
| MySQL | 16 | 标签无命中 | 42.71 | 61.63 | 359.48 |
| PostgreSQL | 16 | 直连上游 | 32.40 | 40.02 | 472.51 |
| PostgreSQL | 16 | 禁用缓存 | 41.98 | 53.37 | 361.80 |
| PostgreSQL | 16 | 首次回源 | 41.98 | 62.77 | 347.41 |
| PostgreSQL | 16 | 同副本命中 | 24.13 | 42.56 | 602.50 |
| PostgreSQL | 16 | 跨副本命中 | 26.52 | 43.68 | 560.42 |
| PostgreSQL | 16 | 精确 ID | 28.96 | 42.59 | 522.09 |
| PostgreSQL | 16 | 名称前缀 | 40.17 | 63.37 | 369.93 |
| PostgreSQL | 16 | 名称子串 | 34.96 | 48.09 | 439.14 |
| PostgreSQL | 16 | 标签无命中 | 27.10 | 36.95 | 557.27 |

[MySQL 复测](../../en/performance/winget/mysql-repeat.jsonl) · [PostgreSQL 复测](../../en/performance/winget/postgresql-repeat.jsonl) · [MySQL 修改后](../../en/performance/winget/mysql-optimized.jsonl) · [PostgreSQL 修改后](../../en/performance/winget/postgresql-optimized.jsonl) · [MySQL 新计划](../../en/performance/winget/mysql-optimized-plans.txt) · [PostgreSQL 新计划](../../en/performance/winget/postgresql-optimized-plans.txt)

### 10 万包遍历

在 `a7701632b` 上使用独立仓库，每个包有三个版本，两个副本交替处理翻页请求。两库 Hosted 都返回 1,000 页共 100,000 个不同 ID，混合 Group 都返回 1,002 页共 100,126 个不同 ID。Group 首屏在 [MySQL](../../en/performance/winget/mysql-large.jsonl) 和 [PostgreSQL](../../en/performance/winget/postgresql-large.jsonl) 上分别耗时 37.01 和 26.99 毫秒，完整遍历分别耗时 26.25 和 19.20 秒。每种数据库只做了一次遍历。在独立的 10 万包数据集上加 `--size 100000 --rounds 0` 可以单独复跑分页检查。

## 复现

使用隔离数据库、两个已初始化的 JVM 实例，允许匿名读取和测试用的本机回环地址回源。`A` 和 `B` 为服务根地址，`DB` 为 `mysql` 或 `postgresql`，`PORT` 为本机空闲端口，`KKREPO_PASSWORD` 为测试管理员密码。创建空 Hosted 仓库 `perf`，两个上游均为 `http://127.0.0.1:$PORT/api` 的代理 `remote` 和 `nocache`，元数据有效期分别为 1440 和 0 分钟。创建按顺序包含 `perf` 和 `remote` 的组 `big`。[运行器](../../../scripts/perf/winget-rest.py) 依赖 Python 3 和 requests。

```sh
python3 scripts/perf/winget-rest.py "$A" "$B" --database "$DB" --port "$PORT" --seed
python3 scripts/perf/winget-seed.py "$DB" 10000 > seed.sql
# Load seed.sql with mysql or psql on the disposable database.
python3 scripts/perf/winget-rest.py "$A" "$B" --database "$DB" --port "$PORT" > "$DB.jsonl"
```

[数据生成器](../../../scripts/perf/winget-seed.py) 在隔离库内复制一份真实发布的清单及检索词，每种规模使用新环境。按实际仓库 ID 调整[执行计划查询](../../../scripts/perf/winget-plans.sql)。另用[双副本场景](../../../scripts/ci/winget-rest-e2e.py) 验证并发发布、条件刷新、故障和失效。以上数据不涵盖 Native、Windows CLI 或 10 万包规模的性能门槛，也不能作为生产容量承诺。

### 安装文件复用

[HTTPS 镜像测试](../../../scripts/ci/winget-installer-e2e.py)使用不可执行的测试文件。创建 WinGet Hosted 仓库 `cli` 和 Raw Proxy 仓库 `installer-raw`，使后者指向 `https://127.0.0.1:$PORT/downloads/` 并开启内容缓存。两个临时实例应共享存储、允许该回环地址并信任 `127.0.0.1` 测试证书。两个实例都配置 `KKREPO_WINGET_INSTALLER_MIRRORS=cli=installer-raw` 和 `KKREPO_EXTERNAL_BASE_URL=https://repo.example.test`。脚本发布临时清单，检查返回地址，分别从两个副本请求 Raw 路径并核对 SHA-256，要求只回源下载一次。脚本会删除临时清单，文件缓存遵循 Raw 代理的保留策略。

```sh
python3 scripts/ci/winget-installer-e2e.py "$A" "$B" --port "$PORT" --hosted cli --raw installer-raw \
  --external https://repo.example.test --cert "$CERT" --key "$KEY"
```
