# 生产加固指南

本文汇总 kkrepo 生产部署建议。它不能替代你所在环境自己的安全评审、备份规划和压测。

## 部署基线

推荐生产基线：

- 至少两个 kkrepo 副本，前面有负载均衡。
- 独立 MySQL 8.0 或 PostgreSQL 12+ 实例/托管服务；生产使用仍在维护期内的 PostgreSQL 版本。
- OSS/S3 兼容 blob 存储。
- 在负载均衡或反向代理层终止 HTTPS。
- 管理端口只暴露给可信监控和运维网络。
- 定期备份数据库和 blob storage。

不要把 Docker Compose quickstart 配置直接用于公网可访问的生产部署。

## 必需密钥

写入生产数据前，先设置稳定且足够强的密钥：

```bash
KKREPO_CREDENTIAL_SECRET=<strong-random-string>
KKREPO_API_KEY_PAYLOAD_SECRET=<strong-random-string>
```

这些密钥保护：

- Blob-store access key。
- LDAP bind password。
- OIDC client secret。
- 用户可见 API-key payload。

写入数据后不要随意轮换这些密钥。如确需轮换，应设计并测试受控的重新加密流程。

## 关系数据库

使用外部 MySQL 或 PostgreSQL 实例，通过 `KKREPO_DATABASE_TYPE` 明确选择，并让所有副本使用同一个后端：

- MySQL 8.0 或 PostgreSQL 12+，或兼容托管服务。PostgreSQL 12 是兼容性下限，不是生产推荐版本。
- MySQL 使用 `utf8mb4`；PostgreSQL 使用 UTF-8，默认使用 `public` schema，除非部署规范提供等价独立 schema。
- 独立数据库和最小权限应用账号。
- 自动备份，并演练过恢复。
- 为所有副本和后台 worker 预留足够连接数。
- 监控 CPU、IOPS、慢查询、复制延迟、连接数和死锁。

需要时调整 Hikari：

```bash
KKREPO_HIKARI_MAXIMUM_POOL_SIZE=50
KKREPO_HIKARI_MINIMUM_IDLE=10
KKREPO_HIKARI_CONNECTION_TIMEOUT_MS=5000
```

大规模迁移场景下，先提升数据库能力，再提高迁移并发。

## Blob 存储

生产环境使用 OSS/S3 兼容存储：

- 独立 bucket。
- 如安全策略要求，启用服务端加密。
- 如果恢复要求需要，启用 versioning 或保留策略。
- 在理解 blob GC 行为后再配置 lifecycle 规则。
- Access key 只授予目标 bucket/prefix 的最小权限。
- 监控延迟、4xx/5xx、限流和请求量。

对象存储流量较高时，可调整 S3 client：

```bash
KKREPO_S3_MAX_CONNECTIONS=512
KKREPO_S3_MULTIPART_THRESHOLD_BYTES=67108864
KKREPO_S3_MULTIPART_PART_SIZE_BYTES=16777216
KKREPO_S3_MULTIPART_CONCURRENCY=4
```

普通生产环境不建议使用 File blob storage。如果必须使用，所有副本必须挂载同一个强一致共享文件系统，并显式打开生产 File 存储开关：

```bash
KKREPO_FILE_PRODUCTION_ENABLED=true
KKREPO_FILE_SHARED_FILESYSTEM=true
```

## 网络和反向代理

通过 HTTPS 暴露应用端口，通常是 `8080`。管理端口通常是 `8081`，应保持内网可见。

反向代理 checklist：

- 保留 `/repository/`、`/admin/`、`/browse/` 下的完整 path。
- 保留 `Authorization`、`Cookie` 和相关协议 header。
- 为大制品上传配置 body size。
- 为长时间上传和下载配置读写 timeout。
- 对客户端主动断开下载做合理日志分类，避免误判为服务端故障。
- 一致设置 `X-Forwarded-*` header。

详细 Nginx 配置和生成仓库 URL 验证方式见 [Nginx 反向代理配置注意事项](nginx-reverse-proxy.md)。

需要时设置 OIDC 外部 URL 和可信代理：

```bash
KKREPO_EXTERNAL_BASE_URL=https://nexus.example.com
KKREPO_TRUSTED_PROXIES=10.0.12.34,10.0.12.35
```

对于节点 IP 在固定专用代理网段内轮换的负载均衡器，该列表也支持 IPv4/IPv6 CIDR，例如 `10.0.12.0/24,2001:db8:1234::/48`。仅信任直接连接 kkRepo 的代理来源，限制后端访问，并为所有副本设置相同配置。校验规则及重启行为参见[可信代理配置](nginx-reverse-proxy.md#kkrepo-配置)。

## Session 和 Cookie 安全

生产环境使用 HTTPS，并启用 secure cookie：

```bash
KKREPO_SESSION_COOKIE_SECURE=true
KKREPO_CSRF_COOKIE_SECURE=true
KKREPO_HSTS_ENABLED=true
```

Session 状态保持 JDBC 存储，这是默认配置：

```bash
KKREPO_SESSION_STORE_TYPE=jdbc
```

## 认证和授权

生产 checklist：

- 除非明确需要公开读取，否则关闭 anonymous access。
- 人和 CI 都使用最小权限角色。
- 优先使用 CI token 或 API key，而不是共享用户密码。
- 定期审查角色、repository privilege 和长期未使用 API key。
- LDAP 或 OIDC 上线前，先验证 group/claim 映射。
- Local admin 凭据放在安全密码管理器中。

管理变更会记录审计日志，审计保留周期应符合你的合规要求。

## 出站代理安全

Proxy 仓库会访问远端内容。请保护出站访问：

- 将 remote URL 限制到预期公网或内网 host。
- 除非需要访问内网上游仓库，否则保持 private-address 出站访问关闭。
- 如需启用 private-address 访问，请设置明确 allowed hosts。

相关配置：

```bash
KKREPO_OUTBOUND_ALLOW_PRIVATE_ADDRESSES=false
KKREPO_OUTBOUND_ALLOWED_HOSTS=
```

Admin 和 Browse 页面默认会检查 GitHub 上的新版本。使用发行包部署时，可在 `conf/application.properties` 中设置以下属性，关闭对 `api.github.com` 的版本检查请求。

```properties
kkrepo.version-update.enabled=false
```

也可以设置以下环境变量。环境变量优先于配置文件。请在所有副本上使用相同的值，修改后重启 kkRepo。

```bash
KKREPO_VERSION_UPDATE_ENABLED=false
```

关闭后，每个页面只向 kkRepo 查询一次版本检查状态，随后隐藏更新链接并停止轮询。GitHub 暂时不可用时，页面会继续重试。重新开启检查后，请刷新已打开的页面。

## 资源规格

起步建议：

- kkrepo 副本：至少 2 CPU / 4 GB 内存。
- 关系数据库：至少 2 CPU / 4 GB 内存，根据仓库数、包数量和迁移负载扩容。
- Blob storage：容量和请求吞吐同时覆盖日常流量和迁移峰值。

并发提升时调整 Tomcat：

```bash
KKREPO_TOMCAT_THREADS_MAX=100
KKREPO_TOMCAT_MAX_CONNECTIONS=2000
KKREPO_TOMCAT_ACCEPT_COUNT=200
KKREPO_TOMCAT_CONNECTION_TIMEOUT=30s
```

## 上传限制

默认允许较大上传，但反向代理通常需要单独调整：

```bash
KKREPO_MULTIPART_MAX_FILE_SIZE=1024MB
KKREPO_MULTIPART_MAX_REQUEST_SIZE=1024MB
KKREPO_TOMCAT_MAX_PART_COUNT=200
KKREPO_UPLOAD_MAX_REQUEST_BYTES=1073741824
```

确保代理限制、应用限制和对象存储 multipart 参数一致。
PyPI 客户端（例如 Twine）会把重复的包元数据编码为独立的 multipart part。如果包含有异常多的元数据，
可以调高 `KKREPO_TOMCAT_MAX_PART_COUNT`；但应保持有界，因为每个被接受的 part 都会占用请求处理内存。

Ansible collection 上传还会应用 archive compressed/expanded size、entry size/count、compression ratio、inspection time 和 multipart overhead 限制。至少应检查 `KKREPO_ANSIBLE_ARCHIVE_MAX_COMPRESSED_BYTES`、`KKREPO_ANSIBLE_ARCHIVE_MAX_EXPANDED_BYTES`、`KKREPO_ANSIBLE_ARCHIVE_MAX_ENTRIES` 和 `KKREPO_ANSIBLE_MULTIPART_MAX_OVERHEAD_BYTES`。提高 HTTP body limit 不会绕过 archive 安全校验。完整 `MANIFEST.json`/`FILES.json` 与超大上游 JSON 应放在 blob storage，不能通过扩大关系数据库 JSON 列来容纳。

## 缓存

节点本地 cache 都是可重建缓存。正确性不能依赖本地内存作为唯一状态。

常用 cache 配置：

```bash
KKREPO_CACHE_BACKEND=memory
KKREPO_CACHE_MEMORY_MAXIMUM_SIZE=500000
KKREPO_SECURITY_AUTHORIZATION_CACHE_TTL_MINUTES=10
KKREPO_CATALOG_CACHE_BROADCAST_BACKEND=mysql
```

制品写入时，系统按存储路径更新仓库的 16 个数据库计数器之一。读端将这些计数器与原有的仓库计数器相加，得到缓存版本。整库失效时更新原有计数器。

从 1.5.2 滚动升级时，旧副本只读取原有计数器。若新副本更新或删除制品，旧副本可能沿用缓存的元数据，直到缓存到期或该副本退出。默认情况下，已找到的条目缓存 60 秒，未找到的条目缓存 5 秒。

如果怀疑缓存问题，逐个重启副本，并通过共享数据库状态验证行为。

## 监控

抓取管理端口：

```text
/actuator/health
/actuator/metrics
/actuator/prometheus
```

建议监控：

- 应用健康状态。
- 仓库请求量、状态码和延迟。
- 上传/下载错误。
- 数据库连接池、慢查询、锁等待和死锁。
- Blob-storage 延迟和错误。
- 迁移队列、失败 asset 和吞吐。
- JVM 内存、GC、线程和文件句柄。

详见 [监控观测指南](monitoring-observability-guide.md)。

## 升级和回滚

升级前：

- 阅读 `CHANGELOG.md`。
- 备份所选关系数据库。
- 确认 blob-storage 备份或 versioning 策略。
- 在 staging 环境使用接近生产的数据形态测试新版本。
- 确认 Flyway migration 符合预期。
- 执行代表性的客户端 pull 和 push。
- 检查 [Docker 读取选择器](repository-guides/docker-oci.md#升级前检查-docker-读取规则)。升级后按 Registry V2 请求路径匹配，旧的镜像名条件可能缩小或扩大读取范围。
- 对 Composer / PHP 执行 hosted archive 上传和 group `composer install --prefer-dist`，同时验证 `packages.json`、p2 metadata、dist 下载、HTTP Basic 和 lock replay。
- 对 Terraform 上传 hosted module/provider，并使用 Terraform 0.13 与当前稳定版从 group 执行 `terraform init`；验证 proxy Provider、SHA256SUMS、detached signature、lock file，以及诊断信息中的 URL token 脱敏。
- 对 Ansible 使用 2.9 和当前 ansible-core 构建/发布 collection，再通过 group 安装其依赖；验证重复版本拒绝、proxy install、artifact SHA-256、import task 恢复和另一副本读取。

从 1.4.0 升级时，请先停止所有 1.4.0 副本，再启动新版本。新版本会在启动时使用当前配置的 `kkrepo.security.encryption.credential-secret` 重新加密受影响的仓库代理凭据。旧副本仍可能使用旧密钥读写同一批凭据。

推荐发布流程：

1. 先部署一个新副本。
2. 验证 health、admin UI、browse UI 和核心仓库。
3. 滚动升级剩余副本。
4. 保留上一版本 artifact/image 以便回滚。

CLI user token：请在所有副本都升级到支持它的版本之后，再开始签发（Browse > **My Token**，`UserToken` 域）。旧版本副本不会把 user token 限制为只能用于 HTTP Basic，也不会检查使重置在所有副本上撤销 Docker 和 Conan bearer token 的 key generation。回滚时同理：请在回滚前或回滚后立即删除已有的 user token。

如果已经执行数据库 migration，回滚可能需要恢复数据库，而不仅仅是重新部署旧镜像。数据库专有恢复命令见[数据库后端](database-backends.md)。

## 安全披露和公开日志

不要在公开 issue 中发布凭据、token、cookie、私有包内容或迁移 dump。

可利用安全问题请按 [SECURITY.md](../../SECURITY.md) 私下报告。
