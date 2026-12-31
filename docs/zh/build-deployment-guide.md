# 构建部署指南

本文档说明 kkrepo 的本地启动、发行构建、压缩包部署、生产部署架构和资源规格建议。开发热重载和协议测试见 [开发指南](development-guide.md)。

## 前置要求

- JDK 25
- Maven 3.9 或兼容版本
- MySQL 8.0 或 PostgreSQL 12+（生产使用仍在维护期的 PostgreSQL 版本）
- 可选：Docker，用于构建镜像或运行容器化依赖；构建 Native 镜像或 Native 压缩包时必须启动 Docker daemon，并允许拉取 Cloud Native Buildpacks 的 builder/run 镜像

服务运行时依赖一个共享关系数据库：默认使用 MySQL，也支持 PostgreSQL。blob store 本地试用可以使用 File，生产环境建议使用 OSS/S3。详见[数据库后端](database-backends.md)。

## Docker Compose 快速试用

如果只是想快速体验，可以用公开发行镜像一条命令拉起 kkrepo 和 MySQL：

```bash
curl -fsSL https://raw.githubusercontent.com/klboke/kkrepo/main/scripts/quickstart.sh | bash
```

如需改用 PostgreSQL：

```bash
curl -fsSL https://raw.githubusercontent.com/klboke/kkrepo/main/scripts/quickstart.sh \
  | KKREPO_DATABASE_TYPE=postgresql bash
```

默认使用 JVM 运行时。如需改用 Native 镜像：

```bash
curl -fsSL https://raw.githubusercontent.com/klboke/kkrepo/main/scripts/quickstart.sh \
  | KKREPO_RUNTIME=native bash
```

运行时和数据库可以独立选择。使用 Native 镜像和 PostgreSQL 启动：

```bash
curl -fsSL https://raw.githubusercontent.com/klboke/kkrepo/main/scripts/quickstart.sh \
  | KKREPO_RUNTIME=native KKREPO_DATABASE_TYPE=postgresql bash
```

`KKREPO_RUNTIME=jvm` 选择 `ghcr.io/klboke/kkrepo:1.9.0`，`KKREPO_RUNTIME=native` 选择 `ghcr.io/klboke/kkrepo:1.9.0-native`。两种镜像均发布 Linux `amd64` 和 `arm64` 架构。显式设置 `KKREPO_IMAGE_TAG` 时，会覆盖对应运行时的默认 tag。

该脚本会逐步打印日志并执行：

1. 检查 Docker、Docker Compose 和 curl。
2. 创建 `kkrepo-quickstart/` 工作目录。
3. 生成 `.env`，保存运行时、镜像 tag、端口和本地试用密钥。
4. 下载 `docker-compose.quickstart.yml`。
5. 检查宿主机端口占用。
6. 拉取镜像并执行 `docker compose up -d`。
7. 等待 `/actuator/health` 返回 `UP`，然后打印访问地址和常用命令。

如果希望先检查脚本内容，可以改用两步执行：

```bash
curl -fsSLO https://raw.githubusercontent.com/klboke/kkrepo/main/scripts/quickstart.sh
bash quickstart.sh
```

MySQL 和 PostgreSQL 部署都可以在首次安装时执行 `KKREPO_VERSION_UPDATE_ENABLED=false bash quickstart.sh` 关闭 GitHub 版本检查。Quickstart 会将该设置保存到 `.env`，默认值为 `true`。已有部署请修改 `.env`，使用支持该设置的镜像重新运行 Quickstart。已有 `.env` 时，命令行传入的环境变量只对本次运行生效。

默认会启动：

- `ghcr.io/klboke/kkrepo:1.9.0` 中的 JVM 运行时
- MySQL 8.0
- 持续探测应用就绪状态的 `kkrepo-health` sidecar
- 用于本地试用的持久化 MySQL volume 和 File blob storage volume

启动后访问：

- 管理控制台：`http://127.0.0.1:19090/admin/`
- 用户侧浏览器：`http://127.0.0.1:19090/browse/`
- 健康检查：`http://127.0.0.1:19091/actuator/health`
- Prometheus 指标：`http://127.0.0.1:19091/actuator/prometheus`

首次进入页面时，在 UI 中创建初始 `Local/admin` 管理员密码。进入管理控制台后，先创建名为 `default` 的 blob store；本地试用可以选择 File，生产环境建议使用 OSS/S3。

两份 quickstart Compose 文件均包含 `kkrepo-health`，每 15 秒检查一次 `http://kkrepo:8081/actuator/health/readiness`。探测在 Alpine sidecar 中执行，因此同时兼容 JVM 和无 shell 的 Native 镜像。通过 `KKREPO_MANAGEMENT_PORT` 修改宿主机映射端口时，容器内端口仍为 `8081`。

在 quickstart 目录中查看就绪状态：

```bash
docker compose -f docker-compose.quickstart.yml ps kkrepo-health
```

PostgreSQL 请使用 `docker-compose.quickstart-postgresql.yml`。`healthy` / `unhealthy` 状态属于 `kkrepo-health`，应用容器本身仍显示 `running`。启动完整环境并等待就绪，可执行 `docker compose -f docker-compose.quickstart.yml up -d --wait`。需要等待 kkRepo 就绪的其他服务，应使用 `condition: service_healthy` 依赖 `kkrepo-health`。此健康检查用于报告就绪状态，检查失败不会自动重启 kkRepo。

停止试用环境：

```bash
docker compose -f docker-compose.quickstart.yml down
```

清空试用数据：

```bash
docker compose -f docker-compose.quickstart.yml down -v
```

脚本生成的 `.env` 加密密钥仅用于本地试用。对外部署时必须替换 `KKREPO_CREDENTIAL_SECRET` 和 `KKREPO_API_KEY_PAYLOAD_SECRET`，并使用独立 MySQL/PostgreSQL 与 OSS/S3 blob store。

如果默认端口被占用，可以覆盖端口后启动：

```bash
curl -fsSL https://raw.githubusercontent.com/klboke/kkrepo/main/scripts/quickstart.sh | KKREPO_HTTP_PORT=19190 KKREPO_MANAGEMENT_PORT=19191 bash
```

## 在共享域名下部署

在每个应用副本上设置 `KKREPO_CONTEXT_PATH=/kkrepo` 后重启。快速试用的 Compose 配置也会读取 `.env` 中的这个变量。默认值为 `/`。其他路径以斜杠开头，末尾不加斜杠。原有的 Spring Boot 配置 `server.servlet.context-path`（环境变量 `SERVER_SERVLET_CONTEXT_PATH`）仍然有效，显式配置时优先使用。

| 入口 | 配置 `/kkrepo` 后的示例 |
| --- | --- |
| 浏览页和管理页 | `/kkrepo/browse/` 和 `/kkrepo/admin/` |
| 仓库管理 API | `/kkrepo/service/rest/v1/repositories` |
| Maven 客户端地址 | `https://example.org/kkrepo/repository/maven-public/` |

`kkrepo.compatibility.repository-url-prefix` 只控制仓库路径段。将它设为 `/packages` 时，仓库地址为 `/kkrepo/packages/maven-public/`。仓库名称和已存储的制品路径无需修改。变更部署路径时，请同步更新客户端地址和书签。独立管理端口的健康检查仍为 `/actuator/health`。

代理转发、Docker 入口和 OIDC 回调配置见 [Nginx 应用上下文路径](nginx-reverse-proxy.md#应用上下文路径)。

## 源码本地快速启动

创建本地数据库和账号：

```sql
CREATE DATABASE IF NOT EXISTS kkrepo DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE USER IF NOT EXISTS 'kkrepo'@'%' IDENTIFIED BY 'kkrepo';
GRANT ALL PRIVILEGES ON kkrepo.* TO 'kkrepo'@'%';
FLUSH PRIVILEGES;
```

默认配置连接 `127.0.0.1:13306/kkrepo` 的 MySQL。如果本地数据库使用其他端口或账号，可以通过 Spring Boot 环境变量覆盖，并声明类型：

```bash
export SPRING_DATASOURCE_URL='jdbc:mysql://127.0.0.1:3306/kkrepo?useUnicode=true&characterEncoding=utf8&useSSL=false&serverTimezone=Asia/Shanghai'
export SPRING_DATASOURCE_USERNAME=kkrepo
export SPRING_DATASOURCE_PASSWORD=kkrepo
export KKREPO_DATABASE_TYPE=mysql
```

PostgreSQL 使用 `KKREPO_DATABASE_TYPE=postgresql` 和 `jdbc:postgresql://...` URL。

构建并启动：

```bash
mvn -pl server -am -DskipTests package spring-boot:repackage
java -jar server/target/kkrepo-server-*.jar
```

启动后访问：

- 管理控制台：`http://127.0.0.1:8080/admin/`
- 用户侧浏览器：`http://127.0.0.1:8080/browse/`
- 健康检查：`http://127.0.0.1:8081/actuator/health`
- Prometheus 指标：`http://127.0.0.1:8081/actuator/prometheus`

首次进入管理控制台后，先创建名为 `default` 的 blob store；本地试用可以选择 File，生产环境建议使用 OSS/S3。

## Spring Boot 可执行 Jar

打包可执行 jar：

```bash
mvn -pl server -am -DskipTests package spring-boot:repackage
```

产物路径：

```text
server/target/kkrepo-server-<version>.jar
```

注意：普通 `server` 模块 jar 没有 Spring Boot 可执行入口。需要复制或部署 `server/target/kkrepo-server-*.jar` 时，必须先执行 `spring-boot:repackage`。

## Docker 镜像

拉取最新公开发行镜像：

```bash
docker pull ghcr.io/klboke/kkrepo:1.9.0
```

也可以使用 `latest` 跟随最新公开发行版本：

```bash
docker pull ghcr.io/klboke/kkrepo:latest
```

Native 镜像使用独立 tag：

```bash
docker pull ghcr.io/klboke/kkrepo:1.9.0-native
docker pull ghcr.io/klboke/kkrepo:native-latest
```

构建默认镜像：

```bash
./scripts/build-docker-image.sh
```

指定镜像 tag：

```bash
./scripts/build-docker-image.sh kkrepo:local
```

构建当前 Docker 主机架构的 Native 镜像：

```bash
./scripts/build-docker-image.sh --native kkrepo:native-local
docker image inspect kkrepo:native-local \
  --format '{{.Os}}/{{.Architecture}} {{json .Config.Entrypoint}}'
```

该命令通过 Spring Boot Cloud Native Buildpacks 在容器中完成 GraalVM 编译，本机不需要预装 GraalVM。它生成的是可直接运行的 OCI 镜像，而不是供现有 `Dockerfile` 再次复制的中间二进制，因此不需要新增 Native 专用 Dockerfile。首次构建需要下载 builder、run image 和 Native 工具链，耗时与内存占用会明显高于 JVM 镜像构建。

容器化部署仍建议使用独立 MySQL 和 OSS/S3 blob store，不建议把容器本地文件系统作为长期生产 blob 存储。

## GraalVM Native Image

`native` Maven profile 会先执行 Spring AOT 处理，再使用 GraalVM Native Image 编译服务端。构建本地可执行文件前，需要安装包含 `native-image` 工具的 GraalVM JDK 25，然后执行：

```bash
mvn -Pnative -pl server -am -DskipTests package
./server/target/kkrepo
```

如果不想在本机安装 GraalVM，也可以通过 Cloud Native Buildpacks 在容器中完成原生编译：

```bash
mvn -Pnative -pl server -am -DskipTests \
  -DskipNativeBuild=true \
  -Dspring-boot.build-image.imageName=kkrepo:native \
  clean install spring-boot:build-image-no-fork
```

本项目是多模块 Maven reactor，构建镜像时应使用 `build-image-no-fork`。这里必须使用 `-DskipTests`，不能使用 `-Dmaven.test.skip=true`，因为下游 persistence 模块仍需要 reactor 中编译并附加的 test-jar。生成的 `kkrepo:native` 镜像沿用 JVM 镜像的数据库、密钥、存储和服务端配置。

推荐使用封装了上述参数和镜像存在性检查的辅助脚本：

```bash
./scripts/build-docker-image.sh --native kkrepo:native
```

如果需要一次 Native 编译同时生成发行压缩包并保留对应镜像，可以执行：

```bash
KKREPO_NATIVE_IMAGE=kkrepo:native \
KKREPO_KEEP_NATIVE_IMAGE=true \
  ./scripts/build-dist.sh --native
```

`KKREPO_NATIVE_IMAGE` 指定中间及最终保留的镜像 tag；默认情况下 `build-dist.sh --native` 会在提取可执行文件后清理临时镜像，只有将 `KKREPO_KEEP_NATIVE_IMAGE` 显式设为 `true` 才会保留。

以上本地命令只生成 Docker daemon 当前平台的镜像，例如在 x86_64 Linux Docker 主机上生成 `linux/amd64`，在 ARM64 Linux Docker 主机上生成 `linux/arm64`。它不通过模拟器交叉编译 Native 二进制。正式发行由 GitHub `Release Packages` 工作流分别在原生 `amd64` 和 `arm64` runner 上构建，再合并为多架构 manifest。

不传 `--native` 时，脚本仍构建 JVM 镜像。Native 打包已在 MySQL 和 PostgreSQL 上通过完整真实客户端 E2E 矩阵。用于生产前，应验证实际部署使用的可选集成，尤其是外部 Apollo 配置中心及 OSS/S3 存储提供方。实测差异和当前建议见 [Native Image 与 JVM 选型指南](native-vs-jvm-guide.md)。

## 压缩包部署

默认压缩包中包含可执行 jar、启动脚本、停止脚本、重启脚本、状态检查脚本和外部配置文件，适合快速试用、传统 VM 部署或需要接入 systemd 的环境。

在仓库根目录执行：

```bash
./scripts/build-dist.sh
```

构建完成后会生成：

```text
server/target/kkrepo-<release-version>.tar.gz
server/target/kkrepo-<release-version>.zip
```

通过 Docker 和 Cloud Native Buildpacks 显式构建对应平台的 Native 压缩包：

```bash
./scripts/build-dist.sh --native
```

该可选构建会同时生成带平台后缀的两种压缩格式：

```text
server/target/kkrepo-<release-version>-native-linux-<architecture>.tar.gz
server/target/kkrepo-<release-version>-native-linux-<architecture>.zip
```

手动触发 GitHub 的 `Release Packages` 工作流后，它只接受已经合并到 `main` 的版本，并构建公开发行矩阵：一组平台无关的 JVM 压缩包、Native Linux `amd64` 和 `arm64` 压缩包，以及一份合并的 SHA-256 清单。同一批对应架构的 Native 构建会先推送 `<version>-native-amd64` 和 `<version>-native-arm64` 镜像，再合成为公开使用的版本化 `<version>-native` 和滚动更新的 `native-latest` 多架构 manifest。创建 GitHub Release 和上传压缩包资产仍是后续独立、显式的发行步骤。

默认仍是 JVM 打包。JVM 压缩包包含 `lib/kkrepo.jar`，Native 压缩包包含可执行文件 `lib/kkrepo`。共用的 `bin/start.sh` 会自动选择包内运行时，因此服务命令和外部配置目录保持一致。Native 压缩包的目标机器不需要 Java，但操作系统和 CPU 架构必须与包名一致。

如果后续开发版本使用 Maven `-SNAPSHOT` 后缀，构建脚本会自动在压缩包文件名和解压目录中去掉该后缀。

压缩包结构：

```text
kkrepo-<release-version>/
  bin/
    start.sh
    stop.sh
    restart.sh
    status.sh
    start.cmd
    stop.cmd
    restart.cmd
    status.cmd
  conf/
    application.properties
  lib/
    kkrepo.jar        # JVM 压缩包
    kkrepo-launcher.jar  # Windows JVM 启停工具
    # 或 kkrepo       # Native 压缩包
  logs/
  data/
```

`logs/` 和 `data/` 目录由启动脚本自动创建。

解压：

```bash
tar -xzf kkrepo-<release-version>.tar.gz
cd kkrepo-<release-version>
```

编辑外部配置：

```bash
vi conf/application.properties
```

至少需要确认以下配置：

```properties
server.port=8080
management.server.port=8081

spring.datasource.url=jdbc:mysql://127.0.0.1:3306/kkrepo?useUnicode=true&characterEncoding=utf8&useSSL=false&serverTimezone=Asia/Shanghai
spring.datasource.username=kkrepo
spring.datasource.password=kkrepo

kkrepo.security.encryption.credential-secret=CHANGE_ME_credential_secret_at_least_32_chars
kkrepo.security.encryption.api-key-payload-secret=CHANGE_ME_api_key_payload_secret_at_least_32_chars
```

`credential-secret` 和 `api-key-payload-secret` 必须替换成稳定的强随机字符串。它们用于加密 blob store 凭据、认证 realm 密钥和 API key payload；已经写入数据后不要随意更换。

常用脚本：

```bash
bin/start.sh
bin/status.sh
bin/restart.sh
bin/stop.sh
```

启动脚本默认以解压目录作为 `KKREPO_HOME`。可以通过环境变量覆盖常用路径：

| 环境变量 | 默认值 | 说明 |
| --- | --- | --- |
| `KKREPO_HOME` | 解压目录 | 应用主目录 |
| `KKREPO_CONF_DIR` | `$KKREPO_HOME/conf` | 外部配置目录 |
| `KKREPO_LOG_DIR` | `$KKREPO_HOME/logs` | 日志目录 |
| `KKREPO_PID_FILE` | `$KKREPO_LOG_DIR/kkrepo.pid` | PID 文件 |
| `KKREPO_RUNTIME` | `auto` | 存在 `lib/kkrepo` 时选择 `native`，否则选择 `jvm` |
| `KKREPO_JAR_FILE` | `$KKREPO_HOME/lib/kkrepo.jar` | JVM 可执行 jar |
| `KKREPO_NATIVE_FILE` | `$KKREPO_HOME/lib/kkrepo` | Native 可执行文件 |
| `JAVA_OPTS` | 空 | 仅用于 JVM 的参数 |
| `KKREPO_NATIVE_OPTS` | 空 | Native 可执行文件参数 |

JVM 示例：

```bash
export JAVA_OPTS='-Xms2g -Xmx4g -XX:+UseG1GC'
bin/start.sh
```

### Windows

使用包含 `bin\start.cmd` 的 JVM 发行包 `kkrepo-<版本>.zip`。Windows 脚本需要 JDK 25 和可访问的 MySQL 或 PostgreSQL。解压到当前用户可写的本地目录，保留 `bin`、`lib` 和 `conf` 的相对位置。脚本优先使用 `JAVA_HOME`，未设置时从 `PATH` 查找 `java.exe`。

1. 在解压目录打开 PowerShell 或 CMD。运行 `notepad .\conf\application.properties`，按上文设置数据库连接、两个独立的加密密钥和端口。
   如果 `JAVA_OPTS` 中包含带空格的路径，请用双引号包住路径。PowerShell 示例为 `$env:JAVA_OPTS = '-Xmx2g -Dlogging.file.name="C:\kkRepo logs\kkrepo.log"'`。
2. 运行以下命令启动并检查状态。

```powershell
.\bin\start.cmd
.\bin\status.cmd
```

启动命令返回时服务可能仍在初始化。等到状态显示 `health=UP` 后，打开 [管理控制台](http://127.0.0.1:8080/admin/) 设置管理员密码。若持续显示 `health=UNKNOWN`，检查 `logs\console.log`、`logs\kkrepo.log` 和管理端口（默认 `8081`）。

修改配置后运行 `.\bin\restart.cmd`，停止时运行 `.\bin\stop.cmd`。重复启动会保留当前进程。停止命令默认等待 30 秒，超时会报错并取消后续启动。可通过 `KKREPO_STOP_TIMEOUT_SECONDS` 调整等待时间。

这些脚本管理本机后台进程，不会注册 Windows 服务。每个实例使用独立的本地日志目录和 PID 文件，避免在多台主机间共享进程控制文件。

## systemd 示例

可以用 systemd 托管压缩包部署：

```ini
[Unit]
Description=kkrepo
After=network.target

[Service]
Type=forking
User=kkrepo
Group=kkrepo
Environment="JAVA_OPTS=-Xms2g -Xmx4g -XX:+UseG1GC"
WorkingDirectory=/opt/kkrepo
ExecStart=/opt/kkrepo/bin/start.sh
ExecStop=/opt/kkrepo/bin/stop.sh
PIDFile=/opt/kkrepo/logs/kkrepo.pid
Restart=on-failure
RestartSec=10

[Install]
WantedBy=multi-user.target
```

## S3 认证

HTTPS S3/MinIO 或上游仓库使用内部 CA 时，请参考[自定义 CA 证书](outbound-tls.md)。JVM 和 Native 均可通过 `KKREPO_TLS_CA_CERTIFICATES` 指定 PEM 证书包。

如需免静态密钥访问存储，请参阅 [S3 与 OSS 凭据](s3-credentials.md)。该指南覆盖 EC2 实例角色、EKS Pod Identity、IRSA、阿里云 ECS RAM 角色和 ACK RRSA。

## Azure Blob Storage

如需将 blob 存储在 Azure 存储账户中，请参阅 [Azure Blob Storage Blob Store](azure-blob-storage.md)。Azure Blob Storage 没有 S3 兼容端点，因此使用专用的 `azure` blob store 类型。该指南涵盖 managed identity 与 workload identity、所需的 Azure 角色，以及 block blob 上传语义。

## 生产部署架构

生产部署建议使用多副本 kkrepo 服务、独立 MySQL 或 PostgreSQL 和 OSS/S3 blob store：

```text
Maven/npm/PyPI/Go/Helm/Cargo/Pub/Composer/Terraform/Ansible Galaxy/Conda/APT/Docker/OCI/NuGet/RubyGems/Yum clients
        |
DNS / Load Balancer / Reverse Proxy
        |
kkrepo replicas
        |---------------- MySQL 8 / PostgreSQL 12+
        |---------------- OSS / S3 blob store
```

kkrepo 运行时不依赖 OrientDB、内嵌 Elasticsearch 或本地持久化 blob 文件系统。仓库、组件、asset、用户、权限、token、审计、迁移状态和跨副本协调状态存储在所选关系数据库；包括 Ansible collection archive、完整 manifest/files JSON、Conda package/repodata，以及 APT package/immutable signed metadata snapshot 在内的大 blob 存储在 OSS/S3；进程内 TTL 缓存只作为可重建热缓存。

## 生产资源建议

- kkrepo 服务实例：生产环境建议单实例至少 2C4G；如果需要高可用，建议至少部署 2 个副本，并根据请求量继续横向扩容。
- 数据库：生产环境建议至少 2C4G，使用独立 MySQL/PostgreSQL 实例，并按仓库数量、包数量、索引规模和迁移任务量扩容 CPU、内存、磁盘和 IOPS。
- blob 存储：生产环境建议使用 OSS/S3；File blob store 更适合本地开发、测试或有强一致共享文件系统的特定部署。
- 生产环境建议使用独立关系数据库和独立 OSS/S3 bucket，不建议把 File blob store 作为长期生产存储。
- 多副本部署时，session、认证 ticket、catalog 水位、锁和迁移进度通过数据库协调；节点本地缓存丢失不影响正确性。
- 迁移大仓库时，`Nexus Repository Data` 页面建议把 `Concurrency` 从默认 `8` 调整到 `32`，并根据源 Nexus、网络和对象存储压力继续调优。

## 升级建议

如果使用压缩包部署，建议升级流程：

1. 解压新版本到新的目录。
2. 复制旧版本的 `conf/application.properties`。
3. 停止旧版本。
4. 启动新版本。
5. 通过 `/actuator/health`、`/admin/`、`/browse/` 和关键仓库拉包验证。

继续使用同一个数据库和 OSS/S3 blob store 时，升级前请备份两者，并确认新版本对应数据库的 Flyway migration 符合预期。
