# 架构说明

kkrepo 是一个兼容 Nexus 的制品仓库，核心设计是 MySQL/PostgreSQL 共享元数据、OSS/S3-first blob 存储，以及适合多副本部署的运行时行为。

项目目标不是复制 Nexus 内部实现。kkrepo 保持客户端可见协议、权限模型和 `/repository/<repo>/...` URL 兼容，同时避免在生产运行时依赖 OrientDB、内嵌 Elasticsearch、Karaf、OSGi 和只能本地持久化的 blob 状态。

## 整体拓扑

```text
制品客户端
  Maven / npm / PyPI / Go / Helm / Cargo/Rust / Dart/Pub / Composer/PHP / Terraform / Swift / Ansible Galaxy / Conda / Docker/OCI / NuGet / RubyGems / Yum / Raw
        |
        v
负载均衡 / 反向代理
        |
        v
kkrepo 多副本
  server
  protocol modules
  admin-ui / browse-ui 静态资源
        |
        | 元数据、用户、权限、session、锁、迁移状态
        v
 MySQL 8 / PostgreSQL 12+
        |
        | blob 引用、checksum、object key
        v
  OSS / S3 / File blob storage
```

每个副本都可以服务仓库流量。正确性不能依赖某一个 JVM 独占进程内状态。

## 请求流

仓库客户端请求使用 Nexus 兼容路径：

```text
/repository/<repo>/<artifact-path>
```

Docker / OCI 客户端使用 Registry HTTP API V2 路由：

```text
/v2/<repo>/<image>/...
/v2/<image>/...
```

第二种形态用于仓库级 Docker connector port，本地监听端口会映射到一个 Docker 仓库。

服务端流程：

1. 安全过滤器完成 subject 认证、仓库路径规范化和权限校验。
2. `RepositoryProtocolController` 将已鉴权请求交给协议分派器。
3. 分派器从共享关系数据库元数据解析 `<repo>`，并按 format、type、HTTP method 和规范化路径选择
   `RepositoryProtocolHandler` route。
4. hosted 仓库通过关系数据库事务和 blob storage 读写 asset 与 metadata。
5. proxy 仓库拉取上游内容，持久化可缓存 asset，并在安全条件下使用 negative cache。
6. group 仓库按配置顺序解析 member，并缓存可重建的 member 命中结果。
7. 响应从 blob storage 流式返回，或返回生成的 metadata asset。

Admin UI 和 Browse UI 由 Spring Boot 服务提供静态资源：

- 管理控制台：`/admin/`
- 用户侧浏览器：`/browse/`
- 健康检查和指标：管理端口，通常是 `8081`

## 模块边界

根 POM 直接列出所有子模块。下表第一列是可用于 `mvn -pl` 的相对路径，目录调整不影响 Maven 坐标和 Java 包名。

每种格式在 `protocols/` 下各有一个目录。`spec` 模块定义协议规则，生产代码只依赖 `core`。
`runtime` 模块提供服务和 HTTP 路由。Raw 只有运行时模块。
例如，运行 `mvn -pl protocols/apt/spec -am test` 可验证 APT 规则，
运行 `mvn -pl protocols/apt/runtime -am test` 可连同服务层一起验证。
两个模块的 artifactId 仍是 `kkrepo-protocol-apt` 和 `kkrepo-protocol-apt-runtime`。

`storage/` 存放 Blob 存储实现，`persistence/` 存放 JDBC 和数据库适配器，
`management/` 存放应用服务。共享契约和 Spring Boot 启动入口保留在根目录。

| 模块目录 | 职责 |
| --- | --- |
| `core` | Repository、component、asset、blob、协议抽象和共享鉴权契约 |
| `storage/s3` | OSS/S3 兼容 blob 存储实现 |
| `storage/azure` | Azure Blob 存储实现 |
| `storage/file` | 本地/测试 File blob 存储实现 |
| `cache` | 可重建的进程内 TTL cache 抽象 |
| `protocols/maven/spec` | Maven 路径、metadata、layout、policy 辅助逻辑 |
| `protocols/npm/spec` | npm 路径和 metadata 辅助逻辑 |
| `protocols/pypi/spec` | PyPI 名称规范化、路径、simple index 解析与生成、Remote Index Path、请求路径解码和错误类型 |
| `protocols/go/spec` | Go module path/version 校验，以及 hosted、proxy、group 协议辅助逻辑 |
| `protocols/helm/spec` | Helm chart 和 index 辅助逻辑 |
| `protocols/cargo/spec` | Cargo sparse registry 路径、index、publish body、checksum 和错误模型辅助逻辑 |
| `protocols/pub/spec` | Dart Pub package name、hosted URL、路径、archive、version metadata 和错误模型辅助逻辑 |
| `protocols/composer/spec` | Composer 2 package name、metadata、dist path、URL rewrite 和错误模型辅助逻辑 |
| `protocols/terraform/spec` | Terraform Module/Provider Registry 路径、版本、平台、metadata、checksum 和 URL token 辅助逻辑 |
| `protocols/swift/spec` | Swift Package Registry v1 路径、media type、SemVer、identity、release model、Link 和 problem details |
| `protocols/ansible/spec` | Ansible Galaxy v3 路径、collection coordinate、SemVer、pagination、metadata model 和错误模型 |
| `protocols/conda/spec` | Conda channel/subdir 路径、package identity、VersionOrder、archive/repodata model、hash 和 media type |
| `protocols/ohpm/spec` | OHPM 包标识、归档和元数据规则 |
| `protocols/apt/spec` | APT 路径、Debian 版本、Deb822 和 Release 元数据 |
| `protocols/alpine/spec` | APK 包元数据、签名和版本排序 |
| `protocols/r/spec` | R 仓库路径、包元数据和版本排序 |
| `protocols/conan/spec` | Conan 包坐标、路径和清单 |
| `protocols/gitlfs/spec` | Git LFS 协议和请求路径 |
| `protocols/winget/spec` | WinGet REST 合约、清单校验和搜索条件 |
| `protocols/huggingface/spec` | Hugging Face 模型路径和元数据 |
| `protocols/docker/spec` | Docker Registry V2 / OCI 路径、digest、manifest、media type 和错误模型辅助逻辑 |
| `protocols/nuget/spec` | NuGet 路径辅助逻辑 |
| `protocols/rubygems/spec` | RubyGems Marshal specs/dependencies 索引编解码和限额 |
| `protocols/yum/spec` | RPM header 解析、RPM metadata/坐标模型和 Yum repodata 深度作用域 |
| `persistence/jdbc` | 公共 JDBC DAO 和数据库 dialect 契约 |
| `persistence/mysql` | MySQL dialect、驱动、迁移和契约测试 |
| `persistence/postgresql` | PostgreSQL dialect、驱动、迁移和契约测试 |
| `migration-nexus` | Nexus 元数据和安全数据迁移支持 |
| `repository-runtime` | 仓库快照、存储查找、共享 HTTP、缓存与传输服务、路由 SPI |
| `protocols/raw/runtime` | Raw 服务与处理器，以及供其他格式复用的资产读写逻辑 |
| `protocols/nuget/runtime`、`protocols/rubygems/runtime`、`protocols/huggingface/runtime` | 各格式服务和对应的 HTTP 处理器 |
| `protocols/yum/runtime`、`protocols/ohpm/runtime` | Yum 元数据、OHPM 仓库服务及各自的 HTTP 处理器 |
| `protocols/gitlfs/runtime` | Git LFS hosted 服务、访问检查和处理器 |
| `protocols/winget/runtime` | WinGet 发布、代理、组聚合、分页与处理器 |
| `protocols/helm/runtime` | Helm 服务、仓库请求处理和 Chart 上传专用路由 |
| `protocols/pypi/runtime` | PyPI 服务、Simple 索引控制器、包下载和传统上传接口 |
| `protocols/npm/runtime` | npm 包管理、搜索、发布、HTTP 处理器和由应用实现的登录接口 |
| `protocols/cargo/runtime` | Cargo 索引、搜索、crate 下载、发布、撤回与恢复 |
| `protocols/pub/runtime` | Pub 元数据、包下载和上传会话 |
| `protocols/composer/runtime` | Composer 元数据、过滤和分发归档 |
| `protocols/go/runtime` | Go 模块读取、托管发布和仓库路由 |
| `protocols/terraform/runtime` | Terraform 模块与提供者服务、签名和仓库路由 |
| `protocols/swift/runtime` | Swift 包服务、GitHub 代理、上传后台任务和仓库路由 |
| `protocols/conda/runtime` | 频道元数据、包传输、库存刷新、迁移写入和仓库路由 |
| `protocols/ansible/runtime` | Galaxy 集合、分段上传、导入后台任务、迁移写入和仓库路由 |
| `protocols/apt/runtime` | Debian 包、仓库签名、元数据发布、迁移和 APT 上传路由 |
| `protocols/alpine/runtime` | APK 包、索引签名、发布、迁移和 Alpine 上传路由 |
| `protocols/r/runtime` | R 包、索引、组成员绑定、发布、迁移和仓库路由 |
| `protocols/conan/runtime` | Conan 2 服务、仓库令牌、清单、迁移和仓库路由 |
| `protocols/maven/runtime` | Maven 托管、代理和组仓库服务、快照与元数据后台任务和仓库路由 |
| `protocols/docker/runtime` | 注册表 API、令牌、清单、blob、连接器、传输和 Docker 运维接口 |
| `repository-catalog` | 仓库视图、配置、只读查询、目录缓存、资产可见性和存储用量快照 |
| `management/security` | 认证、授权、请求过滤器、目录服务集成和安全管理 |
| `management/repository` | 仓库管理、路由规则和索引重建任务 |
| `management/migration` | Nexus 迁移接口、仓库数据迁移任务和制品写入 |
| `management/browse` | 仓库目录、组件搜索、资产接口和删除预览 |
| `management/cleanup` | 保留策略、用量跟踪、扫描、删除和 Quartz 调度 |
| `security-scan` | 扫描领域模型、策略和扫描器契约 |
| `scanner-adapter` | 独立运行扫描工具的服务 |
| `management/security-scan` | 扫描管理、任务调度、扫描器客户端和下载策略集成 |
| `management/component-upload` | Nexus 组件上传接口、格式分发和可选的旧版 UI 上传入口 |
| `management/storage` | Blob Store 管理、文件清理、下载卸载、客户端断连处理和指标 |
| `management/application` | 控制台入口、状态接口、界面设置和版本信息 |
| `server` | Spring Boot 启动、配置、运行时装配和全局 Native 提示 |
| `admin-ui` | 管理控制台静态资源 |
| `browse-ui` | 用户侧仓库浏览器静态资源 |
| `compat-test` | 黑盒和协议兼容性测试 |

协议服务实现客户端行为，各格式自行注册路由。精确路径和前缀路由优先于兜底路径，
相同优先级的冲突注册会直接失败。ArchUnit 测试保证控制器只依赖路由 SPI，
并禁止协议模块反向引用 `server`。

### 仓库运行时依赖

应用装配全部 25 个协议运行时和共享的 `repository-runtime`。NuGet、RubyGems、Hugging Face、
Yum、OHPM、Composer、Terraform、Swift、Conda、Ansible Galaxy、APT、Alpine、R 和 Conan 复用 Raw 的资产服务。
所有运行时模块均不依赖应用模块。`server` 负责 Spring Boot 启动和装配、数据库连接、出站 TLS、
Jackson 与 Tomcat 配置以及全局 Native 提示。运行时模块提供业务服务。
验证整个应用、数据库和 UI 资源的集成测试保留在 `server`。
共享运行时通过 `RepositoryRuntimeHints` 注册 JSON 绑定元数据。

`repository-catalog` 负责仓库读模型，以及浏览和权限检查共用的资产可见性规则。
Nexus 兼容控制器通过 `RepositoryQueries` 列出仓库和读取单个仓库，两个方法均由仓库管理服务实现。
各副本可以从数据库重建本地目录快照，跨副本变更通知仍由 JDBC 广播器负责。
仓库和 Blob Store 的用量快照也由该模块提供。各副本在 30 秒 TTL 到期后可以从数据库重建快照，
调用方每次请求都传入当前可见的 ID。`RepositoryCatalogHints` 注册仓库视图、命令、嵌套配置和用量记录的绑定元数据。

`management/repository` 实现 `RepositoryQueries`、仓库变更和路由策略，调用管理操作、
缓存失效和索引重建所需的格式服务。索引重建任务仍从共享数据库队列领取。
运行 `mvn -pl management/repository -am test` 可以验证这些服务及其上游模块。
管理控制器负责注册请求和路由规则记录的 Native 绑定，Composer 代理负责注册缓存的分发路由。

`management/migration` 负责 Nexus 迁移预检、试运行、元数据发现和包传输，
复用 `migration-nexus` 适配器并调用协议运行时中的格式写入器。
各副本通过共享数据库记录进度、领取任务和重试。迁移控制器注册请求与结果记录的 Native 绑定。
运行 `mvn -pl management/migration -am test` 可以验证迁移任务、写入器及其上游模块。

`management/browse` 提供目录列表、组件搜索、资产详情、删除预览和 Nexus 资产接口。
各控制器负责注册请求和响应记录的 Native 绑定。运行 `mvn -pl management/browse -am test`
可验证这些接口、权限过滤和删除契约。欢迎页与仓库格式目录的一致性仍由加载了 UI 资源的应用层测试验证。

`management/cleanup` 负责保留策略、保护规则、用量跟踪、清理对象扫描、执行和历史记录。
工作线程继续通过共享数据库领取任务。Quartz 仍使用集群 JDBC JobStore，已持久化的任务类全名不变。
该模块提供 Quartz 反射提示，管理控制器注册请求和响应的 Native 绑定。
运行 `mvn -pl management/cleanup -am test` 可验证清理模块及其依赖。

`management/security-scan` 负责将 `security-scan` 领域模型接入应用，提供管理接口、后台任务和下载策略检查。
它通过 HTTP 调用独立部署的 `scanner-adapter`。扫描器客户端负责注册 Native 绑定。
开关仍在运行时控制任务执行，同一份 Native 镜像可用于启用或禁用扫描的环境。
运行 `mvn -pl management/security-scan -am test` 可验证该模块及其依赖。

`management/component-upload` 提供上传表单定义，处理 multipart 请求并将发布操作委托给各格式服务。
旧版 UI 上传入口仍受原有开关控制。上传控制器负责注册上传表单的 Native 绑定。

`management/storage` 将 Blob Store 管理接口连接到 S3、Azure 和文件存储提供方，
实现下载卸载接口，处理传输指标和客户端断连。运行时存储注册仍由 `repository-runtime` 负责。

`management/application` 提供控制台入口、内部状态、界面设置和版本信息。
静态资源仍由各 UI 模块打包。使用
`mvn -pl management/component-upload,management/storage,management/application -am test`
可以一起验证上述三个应用服务模块及其依赖。

各服务的公开类型和事务边界保留在原入口。Swift 发布元数据和 Galaxy 文档投影由各自的协议模块处理。
仓库代理配置、身份源设置和权限模式匹配分别在所属模块内独立实现。
扫描管理服务将豁免操作、仓库可见性和分页委托给包内协作类。
`ServerAssemblyArchitectureTest` 单独检查应用模块的编译输出，将顶层类限制在启动入口、
Spring 配置、数据库连接支持和 Native 绑定注册范围内。

仓库过滤器通过共享接口调用 Git LFS 和 OHPM 的授权逻辑，响应仍由各协议生成。
浏览模块通过 `DeletionSubjectResolver` 查找待删除对象，清理模块实现该接口，并在删除前加锁复核。

Spring 在各个 JAR 中扫描 `com.github.klboke.kkrepo` 包，服务端仍作为单个应用部署。
使用 `mvn -pl protocols/cargo/runtime -am test` 可以单独验证 Cargo 和它的上游模块。
使用 `mvn -pl server -am test` 验证应用、数据库和跨模块交互。
共享运行时的测试 JAR 提供 `server.support` 下的公共工具和 `proxy.ProgressiveResponseFixture`。
Conda 和 APT 使用这一测试工具验证缓存发布前的校验顺序。
Yum 和 OHPM 的测试 JAR 只提供应用集成测试所需的 RPM 和归档文件生成工具。

`server.runtime` 负责仓库快照、存储查找、上游 HTTP 访问、负缓存和通用响应类型，
不依赖具体协议实现或其他 `server` 包。路由规则通过 `RepositoryRuntimeProjection`
对快照应用当前请求的限制。PyPI 的流式下载和缓冲读取统一返回 `RepositoryResponse`。
包下载先处理 Range，再处理条件请求。目录列表和 Simple 索引不应用 Range。

`repository-runtime` 负责仓库控制器、请求分派和通用 JSON 错误响应。分派器在选择路由前调用
`RepositoryDispatchPolicy`，策略优先使用过滤器已规范化的路径。PyPI、npm、Cargo、Pub、Swift、
Ansible Galaxy 和 Conan 的异常处理器随各自的协议运行时一起构建。Composer 复用通用的请求错误异常。
组件上传接口将各格式中语义相同的错误映射到一致的状态码和响应体。

对已缓冲的响应，`RepositoryResponse.bytes` 在 HEAD 请求中保留状态码、长度、内容类型和校验信息，
无需打开输入流。各格式自行选择校验信息。Git LFS 和 OHPM 准备好响应头后调用
`RepositoryRouteSupport.streamOrHandoff`。若宿主接管下载，输入流由宿主负责。否则由流式回调关闭，
客户端断开时也会关闭。Docker 保留响应头顺序、未知长度标记和针对镜像层范围请求的下载处理。

`management/security` 提供认证和授权服务、Servlet 过滤器、安全管理接口和 Nexus 兼容控制器。
该模块使用仓库目录和协议解析库。应用配置 Spring Session JDBC，各副本仍共享会话数据和缓存失效水位。
LDAP、会话序列化和动态 JSON 绑定的 Native 提示由安全模块提供。
OHPM 登录服务和认证服务共用 `repository-runtime` 中的 `OhpmLoginTokenPolicy`。

npm 处理器通过 `repository-runtime` 中的 `NpmTokenOperations` 将登录和退出交给
`management/security` 处理。处理器和过滤器共用
`protocols/npm/spec` 的 `NpmTokenPaths` 识别请求路径。`RepositoryRouteSupport` 负责解析 npm
和 Cargo 的正整数搜索参数，以及读取 Pub、APT 和 Alpine 上传请求中的表单字段。

Conan 运行时负责仓库路由、迁移写入和仓库范围内的令牌。宿主过滤器通过 `ConanBearerAuthentication`
调用运行时。运行时通过 `StoredSubjectAuthenticator` 核验当前身份和密钥版本，并监听 `ApiKeyRotatedEvent`。
管理 API 和清单策略共用 `RepositoryAttributes.ConanOverrides`，未填写的字段分别继承服务端默认值。

APT、Alpine 和 R 实现 `PackageRepository`，通过 `RepositoryRouteSupport` 共用 GET、HEAD、PUT
和 DELETE 的响应处理逻辑。各协议指定支持分段下载的包后缀。Alpine 和 R 在仓库根路径显示仓库信息，
APT 将根路径请求交给自己的服务。APT 和 Alpine 各自处理 hosted 仓库的表单上传。

每个发布任务持有独立的 `PublicationPoll`。查询仓库目录不会触发加载。没有目录快照时，发布任务正常轮询。
若快照中没有该格式，各副本仍会在四到五秒后的首个调度周期检查持久化队列。
目录刷新后若该格式出现，任务在下一次调度时恢复正常轮询。
R 通过 `RepositoryGroupPolicy` 判断当前请求是否有组路由限制，再根据已保存的组成员绑定读取包。

Conda 和 Ansible Galaxy 的运行时各自负责迁移时的包和集合写入。两个模块与 APT、Alpine、R
共用 `repository-runtime` 中的 `MigrationSourceMetadata`，由各格式指定校验和字段的别名和摘要长度。
`management/migration` 负责调度迁移。Ansible Galaxy 运行时为版本列表缓存注册 JSON 绑定提示。

Go、Terraform、Swift 和 Ansible Galaxy 在打开已存储的资产前通过 `RepositoryReadPolicy` 检查读取策略。
如果当前路由规则排除了之前绑定的组成员，Swift 会捕获 `RepositoryPathPolicy.Blocked`
并尝试其他可用成员。Swift 和 Terraform 在各自的服务上注册 JSON 绑定提示。

当旧缓存记录缺少与路由策略对应的版本标识时，Maven 通过 `RepositoryGroupPolicy`
检查组仓库的制品和合并元数据。组仓库的制品命中缓存时，`RepositoryReadPolicy.GroupCacheRead`
把入口组、实际来源和本次读取的 blob 传给宿主的下载策略。两类缓存保留各自的过期时间和版本标识。

全部 25 种格式都有明确的处理器。Git LFS 只注册 hosted 路由。其余 24 种格式各自注册处理器，
覆盖 `RepositoryProtocolController` 暴露的所有仓库类型和 HTTP 方法，并自行拒绝不支持的操作。
Helm hosted 的 `POST api/charts` 精确路由优先于通用 Helm 处理器。Maven 和 Docker 的路由顺序值仍为 1,000。
Docker 运行时在通用仓库 URL 下返回目录页和方法错误，注册表操作仍使用 `/v2`。

Docker 运行时负责连接器过滤器、令牌服务和注册表控制器。宿主通过 `RepositorySessionAuthentication`
核验会话和持久化身份，通过 `ManagementPermissionCheck` 判断管理权限。规范化路径交给
`RepositoryPathPolicy`，共享镜像层和待处理镜像交给 `OciReadPolicy`。blob 先处理请求的字节范围，
再由 `DownloadHandoff` 决定是否由宿主接管输出流。运维控制器为连接器状态、调优参数、
TLS 证书包和传输限制注册 Native JSON 绑定。

`ServerDependencyArchitectureTest` 按 `server` 下的一级包统计所有模块的生产代码依赖。
当任意直接依赖能沿依赖路径回到原包时，测试就会失败，不保留例外。
另有源码检查防止 Raw 再次引用会被编译器内联的 Yum 运行时常量。

## 数据归属

大型 JDBC facade 保持稳定的 API 契约，但会把独立职责委托给聚焦的 package-private collaborator。
安全扫描的仓库范围构造、运维汇总，以及 retention/blob 引用清理已与命令 facade 分离；后续独立的
安全扫描持久化职责应继续沿用该边界，避免 facade 再次膨胀。

所选关系数据库存储：

- 仓库定义和 group member。
- Component、asset、browse node 和 search index。
- Blob 引用、checksum、object key、size 和 content type。
- 用户、角色、权限、realm、API key、session 和审计日志。
- 迁移 job、迁移 asset、cursor、marker 和 checkpoint。
- Terraform Provider platform/revision/signing state、group source binding 和 publish lease。
- Swift 不可变 release/manifest、SCM URL mapping、GitHub source pin、group binding、repository revision、publish lease、tombstone 和 negative cache。
- Ansible collection coordinate、有上限的 metadata/dependency projection、import task、proxy validator/negative cache、group source binding、按 blob 引用的 signature 和 fenced lease。
- Conda package record、channel/subdir revision、tombstone、group source binding、proxy validator 和 fenced coordinate lease。
- Cache version 水位和跨副本协调状态。

Blob storage 存储：

- 制品字节内容。
- 缓存的上游制品。
- 生成或迁移的 blob object。
- Ansible collection tarball、完整 `MANIFEST.json`/`FILES.json`、超大上游 JSON 和 signature payload。
- Conda `.tar.bz2`/`.conda` package，以及缓存的压缩上游 repodata backing object。

数据库只保存 blob 引用，不保存大 blob 内容或无上限的协议 JSON。

## Blob 存储

生产部署建议使用 OSS/S3 兼容存储。File blob storage 用于本地试用、测试，以及经过谨慎管理的共享文件系统部署。

Blob 写入流程：

1. 将请求体或上游响应流写入临时位置。
2. 计算 checksum 和 size。
3. 在选定 blob store 中持久化或复用 blob object。
4. 在数据库事务中写入 asset/blob metadata。
5. 清理临时文件或废弃 staging object。

只有内容安全写入后，blob metadata 和 object 引用才应事务性可见。

## 多副本模型

kkrepo 默认按多个应用副本设计：

- HTTP session 使用 Spring Session JDBC。
- 认证 ticket 存在共享数据库中，生命周期很短。
- 仓库、安全和 blob-store catalog 变更会推进数据库支撑的 cache 水位。
- 节点本地 cache 可重建，并具备 TTL 或显式失效规则。
- 后台 worker 使用数据库 claim、marker 或 cursor，而不是只存在本地队列。
- 迁移进度和重试状态持久化在数据库中。

如果某个副本重启或丢失本地 cache，正确性不应受影响。可接受的最坏情况是 cache 回暖期间多读一些数据库或对象存储。

## 缓存层

默认 cache backend 是进程内 memory。缓存只用于性能，不作为正确性来源：

- Asset metadata cache。
- Repository token/version local cache。
- Group member hit cache。
- npm group packument cache。
- PyPI group simple index cache。
- Basic-auth 结果 cache，key 使用密钥派生的 HMAC。
- Security authorization cache。
- Repository/security/blob-store metadata 的 catalog snapshot。

缓存失效依赖 TTL 和数据库 version 水位。运维人员可以通过 `KKREPO_*` 环境变量调整 cache 大小和 TTL。

## 安全架构

认证来源包括：

- Local 用户。
- LDAP realm。
- OIDC realm。
- API key 和协议 token。
- HTTP session。

授权使用 Nexus 风格 repository privilege，动作包括 browse、read、add、edit、delete。安全敏感配置和用户可见 API-key payload 使用稳定部署密钥做静态加密。

详见 [安全模型](security-model.md)。

## 迁移架构

迁移分为两个主要入口：

- `Nexus Metadata`：源元数据 preflight 和迁移，包括用户、角色、权限、blob store 和 repository。
- `Nexus Repository Data`：仓库 asset 发现和 package/blob 迁移。

当普通 REST API 无法暴露必要数据时，元数据迁移可能使用源 Nexus Script REST API。仓库数据迁移先把源 asset 记录到共享数据库，再由 worker 迁移 blob，并支持重试和 checksum 校验。

详见 [迁移实战手册](migration-playbook.md)。

数据库选择、迁移和运维约束见[数据库后端](database-backends.md)与[数据库 Schema](database-schema.md)。

## 可观测性

管理端口暴露：

- `/actuator/health`
- `/actuator/metrics`
- `/actuator/prometheus`

仓库流量指标会尽量按 repository、format、method、status 和 operation family 打标签。详见 [监控观测指南](monitoring-observability-guide.md)。

## 不复制的 Nexus 内部机制

除非用户可见兼容性需要适配，kkrepo 不主动复制以下 Nexus 内部机制：

- OrientDB。
- 内嵌 Elasticsearch。
- Karaf 和 OSGi runtime model。
- 作为内部实现依赖的 Nexus task 子系统。
- 只能本地持久化的文件 blob 存储作为唯一生产 blob store。

兼容目标是客户端可见行为和迁移可用性，而不是内部实现一致。
