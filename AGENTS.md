# kkrepo Agent 指南

本项目由 Infra 在 AI 辅助下实现。必须把 Nexus 当作兼容性参考，而不是凭记忆重新发明行为。

## 产品目标

构建一个兼容 Nexus 的自托管制品仓库，包含：

- Maven、npm、PyPI、Go、Helm、Cargo/Rust、Dart/Pub、Composer/PHP、Terraform、Swift Package Registry、Docker/OCI、NuGet、RubyGems、Yum 和 Raw 制品支持；具体 hosted/proxy/group 边界以兼容性矩阵为准。
- 面向用户、用户组、角色、仓库权限和 CI token 的完整权限管理。
- 兼容 Nexus 的客户端协议行为和 `/repository/<repo>/...` URL 布局。
- 使用 MySQL 存储元数据、用户数据、权限数据、token 数据、审计数据和迁移状态。
- 使用 MySQL 承载跨副本 session、短生命周期协同状态和版本水位；使用进程内 TTL cache 作为可重建的节点本地热缓存。
- 使用 OSS/S3 或 Azure Blob Storage 存储所有制品 blob。
- 运行时不依赖 OrientDB、内嵌 Elasticsearch，也不要求本地持久化 blob 文件系统。
- 用于迁移现有 Nexus 仓库、元数据、权限和 blob 的迁移工具。
- 用户侧迁移尽可能接近无感。

## 强制开发规则

任何功能在设计和实现时都必须考虑分布式多副本部署。涉及状态、缓存、锁、后台任务、session、上传/删除、索引重建、metadata、negative cache 或权限判定的逻辑，默认不能依赖单个 JVM 进程内状态作为唯一真相；应使用 MySQL、OSS/S3、共享 TTL cache、分布式锁、marker 队列或其它可协调机制。允许使用进程内缓存作为节点本地热缓存，但必须满足：丢失后可自动恢复、不影响正确性、有明确 TTL 或失效条件，并在代码或文档中说明多副本语义。

所有业务模块的进程内缓存必须通过 `cache` 模块提供的统一抽象创建：强类型、可重建的节点本地热缓存使用 `LocalCacheFactory`，跨业务复用的字符串/JSON TTL、negative cache 和 per-pod 计数使用 `SharedCache`。业务模块禁止直接依赖或配置 Caffeine 等具体缓存库，也禁止用裸 `Map` 自行实现长期缓存。新增缓存策略时必须在 `cache` 模块实现，并同步补充 Native runtime hints 与对应测试；`CacheAbstractionBoundaryTest` 必须保持无业务模块例外。

实现任何类型仓库功能前，必须先检查该仓库的官方协议，保持和官方仓库协议对齐 ，不要自行发明协议行为。

`CHANGELOG.md` 仅在发版时统一更新。多个并行 PR 向同一个 `## Unreleased` 段落追加内容，即使代码逻辑互不相关，也容易产生合并冲突，增加重复解决冲突和重新验证的成本。因此，普通功能、修复和文档 PR 不新增或维护该段落；变更说明写入各自的 PR 描述，发版时根据已合并 PR 统一整理到对应版本。

### 界面选择器规范

- Admin、Browse 和共享登录界面禁止直接展示浏览器原生下拉框，包括静态页面、弹窗及 JavaScript 动态生成的表单。单选统一复用 `admin-ui/src/main/ui/shared/picker.js` 和 `picker.css`，例如 `<kk-picker><select id="example" hidden><option value="a">A</option></select></kk-picker>`。已有专用选择器可继续使用。原生 `select` 仅限隐藏在组件内部承载选项、表单值及校验。
- 允许自由输入的建议列表使用 `<input data-suggestions="options-id" role="combobox" aria-autocomplete="list" aria-expanded="false">`，以同名 `datalist` 提供数据。禁止使用原生 `input[list]`。新场景优先扩展共享组件。
- 日期时间字段统一复用 `admin-ui/src/main/ui/shared/date-time.js` 和 `date-time.css`，使用 `.date-time-field` 包裹带标签的文本输入框并调用 `bindDateTime`。禁止使用浏览器原生日期、时间、月份或周选择器。保留手动输入、清空和键盘操作，明确区分本地日期时间与 UTC 时间点，验证时区和范围边界。
- Admin、Browse 的文件和目录选择统一复用 `admin-ui/src/main/ui/shared/file-picker.js` 的 `uploadFileField` 和 `bindUploadFilePickers`。保留底层文件输入框的 `accept`、`required` 和键盘操作。目录选择使用 `webkitdirectory` 并保留相对路径。增删文件行时保留其余行的输入节点，避免丢失已选文件。
- 修改选择器后验证键盘选择、Esc 取消、焦点、禁用和必填状态、动态选项、表单重置、国际化和窄屏布局。运行 `mvn -pl admin-ui,browse-ui -am test` 检查两个界面的构建产物。

## 兼容性工作流

对每个协议功能：

1. 新增或更新面向 Nexus 参考实例运行的兼容性测试。
2. 在 `kkrepo` 中实现最小兼容行为。
3. 对比 HTTP 状态、相关 header、响应体语义、生成的元数据、checksum 和真实客户端行为。
4. 只有在协议允许时，才规范化 host、timestamp、排序或生成 ID 等非确定性值。

## 构建与测试注意事项

- 跑 `server` 模块的编译或测试时，默认带上 `-am`，例如 `mvn -pl server -am test` 或 `mvn -pl server -am -Dtest=RepositorySecurityFilterTest -Dsurefire.failIfNoSpecifiedTests=false test`。不要单独跑 `mvn -pl server ...`，否则 Maven 可能命中本地仓库里过期或缺失的 `0.1.0` 模块缓存，误报类似 `kkrepo-storage-file` 缺失的依赖解析错误。
- 指定单个 server 测试并使用 `-am` 时，加上 `-Dsurefire.failIfNoSpecifiedTests=false`，避免上游依赖模块因为没有匹配测试类而让 reactor 提前失败。
- 覆盖本地 38090 运行容器的 `/app/kkrepo.jar` 前，必须先生成 Spring Boot 可执行 jar，例如 `mvn -pl server -am -DskipTests package spring-boot:repackage`。普通 `server` 模块 jar 没有可执行入口，复制进容器后会报 `no main manifest attribute, in /app/kkrepo.jar` 并导致服务启动失败。

## 模块职责

下列路径相对项目根目录。协议规则位于 `protocols/<format>/spec`，服务和路由位于 `protocols/<format>/runtime`。Raw 只有运行时模块。应用服务按职责放在 `management/` 下，根 POM 直接声明各子模块。

- `core`：repository、component、asset、blob、metadata、协议抽象和共享鉴权契约。
- `storage/s3`：OSS/S3 blob 存储适配器。默认引擎是兼容 AWS S3 SDK 的访问方式；阿里云 OSS 部署使用 OSS Native SDK 引擎。
- `storage/azure`：Azure Blob Storage 适配器。优先使用 managed identity 和 workload identity 等无密钥凭据；大文件上传使用 block blob 协议。
- `storage/file`：本地/测试用 blob 存储适配器，只用于开发和测试替换，不作为必须的生产运行时依赖。
- `cache`：进程内 TTL 缓存抽象和实现，用于可重建的节点本地热缓存、negative cache 和 per-pod 限流计数。
- `protocols/maven/spec`：Maven 仓库行为。
- `protocols/npm/spec`：npm 仓库行为。
- `protocols/pypi/spec`：PyPI 仓库行为。
- `protocols/go/spec`：兼容 Go module proxy 的行为。
- `protocols/helm/spec`：Helm chart 仓库行为。
- `protocols/cargo/spec`：Cargo sparse registry、publish、index 和 crate 行为。
- `protocols/pub/spec`：Dart / Flutter Pub hosted repository 行为。
- `protocols/composer/spec`：Composer 2 repository metadata、dist、hosted、proxy 和 group 行为。
- `protocols/terraform/spec`：Terraform Module/Provider Registry path、metadata、版本、平台和 checksum 行为。
- `protocols/swift/spec`：Swift Package Registry v1 path、media type、identity、SemVer、release metadata、Link 和 problem details 行为。
- `protocols/docker/spec`：Docker Registry HTTP API V2 和 OCI 行为。
- `protocols/nuget/spec`：NuGet 仓库行为。
- `protocols/rubygems/spec`：RubyGems 仓库行为。
- `protocols/yum/spec`：Yum 仓库行为。
- `protocols/gitlfs/spec`：Git LFS Batch/verify 解析和宿主操作端口 `GitLfsHostOperations`（不依赖 servlet/Spring）。
- `plugin-api`：框架无关的插件 SPI：协议处理器、仓库格式、宿主服务端口，以及流式请求体/响应体。
- `plugin-loader`：通过 `ServiceLoader` 发现 classpath 内置插件，并在 `kkrepo.plugins.enabled=true` 时加载签名的外部插件 JAR；重复的插件 id、格式或路由（不论 order）都会使启动失败，插件不能替换内置实现。
- `plugin-gitlfs`：内置 Git LFS 协议插件，负责全部 Git LFS HTTP 行为；租约、配额、事务、审计、下载策略和 blob 引用由 `protocols/gitlfs/runtime` 的 `ServerGitLfsHostOperations` 提供，认证授权仍在仓库安全过滤器中。
- `security-scan`：安全扫描领域模型、指纹、状态机、扫描器契约和下载策略判定。
- `scanner-adapter`：隔离运行 Syft/Grype 的无状态扫描适配器；不得挂载 Docker socket，也不持有任务真相。
- `persistence/jdbc`：通用制品变更 outbox、通用 Blob 引用、共享 DAO 契约与双数据库 JDBC 实现；asset 写入路径不得依赖安全扫描表。
- `persistence/mysql`：MySQL dialect、Flyway migration 和数据库 contract test。
- `persistence/postgresql`：PostgreSQL dialect、Flyway migration 和数据库 contract test。
- `migration-nexus`：Nexus 迁移和校验工具。
- `admin-ui`：由 Spring Boot 服务提供的静态运维管理控制台。
- `browse-ui`：由 Spring Boot 服务提供的用户侧仓库浏览器。
- `server`：Spring Boot 运行时入口。
- `compat-test`：面向 Nexus 和 kkrepo 的黑盒兼容性测试。

## 设计约束

- 大 blob 只存储在对象存储中：OSS/S3 兼容存储或 Azure Blob Storage。MySQL 只存储元数据、状态、索引和引用。
- 协议逻辑不要放在 controller 中。Controller 应委托给协议适配器。
- 存储代码必须位于接口之后，以便 OSS、S3、Azure 和本地测试存储可以互换。
- Blob store 的运行时访问是可插拔的：新增后端时，在 `storage/` 下的模块中实现 `BlobStoreProvider`，不要在 `BlobStorageRegistry` 或其它运行时代码中按 store 类型分支。`BlobStoresController` 中的管理 API 仍按后端分别处理请求映射、校验和健康检查；新增后端时需要同步扩展这些逻辑。
- 对 path、package、version、asset、token 和 permission identity 使用 MySQL 事务和显式唯一约束。
- 把迁移视为幂等的产品功能，而不是一次性脚本。
- 每个迁移步骤都应支持 dry-run、resume、checksum 校验和报告。
- 除非有明确的兼容性需求，否则避免复制 Nexus 内部机制，例如 Karaf、OSGi、OrientDB、Elasticsearch 和 task 子系统。
- 保持 admin UI 可运维且信息密集。它应优先展示仓库状态、权限状态、存储健康、迁移进度和审计可见性，而不是装饰性页面。
- 实现匹配的服务端 endpoint 前，先在 `compat-test` 中跟踪 Nexus UI 到后端的映射。
