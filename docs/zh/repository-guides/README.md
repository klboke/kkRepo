# 仓库使用指南

本页是 kkRepo 所有仓库格式的统一使用入口，集中提供包管理客户端配置、制品发布和依赖拉取说明。
使用下列文档时，请将示例域名、仓库名、用户名和令牌替换为实际部署配置。

需要发布私有制品时使用 **hosted** 仓库，需要缓存上游仓库时使用 **proxy** 仓库；对应格式支持
**group** 时，可将其作为按成员顺序解析的统一读取入口。各格式支持的仓库类型和协议边界以
[兼容性矩阵](../compatibility-matrix.md#仓库格式矩阵)为准。

## 仓库格式

| 格式 | 仓库类型 | 客户端配置与使用 | 仓库使用指南 |
| --- | --- | --- | --- |
| Maven | hosted / proxy / group | [Maven 使用示例](../client-recipes.md#maven) | [Maven 仓库使用指南](maven.md) |
| npm | hosted / proxy / group | [npm 使用示例](../client-recipes.md#npm) | [npm 仓库使用指南](npm.md) |
| OHPM / HarmonyOS | hosted / proxy / group | [OHPM 使用示例](../client-recipes.md#ohpm--harmonyos) | [OHPM 仓库使用指南](ohpm.md) |
| PyPI | hosted / proxy / group | [PyPI 使用示例](../client-recipes.md#pypi) | [PyPI 仓库使用指南](pypi.md) |
| Go | hosted / proxy / group | [Go 使用示例](../client-recipes.md#go) | [Go 仓库使用指南](go.md) |
| Helm | hosted / proxy / group | [Helm 使用示例](../client-recipes.md#helm) | [Helm 仓库使用指南](helm.md) |
| Cargo / Rust | hosted / proxy / group | [Cargo / Rust 使用示例](../client-recipes.md#cargo--rust) | [Cargo / Rust 仓库使用指南](cargo-rust.md) |
| Dart / Pub | hosted / proxy / group | [Dart / Pub 使用示例](../client-recipes.md#dart--pub) | [Dart / Pub 仓库使用指南](dart-pub.md) |
| Composer / PHP | hosted / proxy / group | [Composer / PHP 使用示例](../client-recipes.md#composer--php) | [Composer / PHP 仓库使用指南](composer-php.md) |
| Terraform Provider / Module Registry | hosted / proxy / group | [Terraform 使用示例](../client-recipes.md#terraform-provider--module-registry) | [Terraform 仓库使用指南](terraform.md) |
| Swift Package Registry | hosted / proxy / group | [Swift 使用示例](../client-recipes.md#swift-package-registry) | [Swift Package Registry 使用指南](swift-package-registry.md) |
| Ansible Galaxy | hosted / proxy / group | [Ansible Galaxy 使用示例](../client-recipes.md#ansible-galaxy) | [Ansible Galaxy 仓库使用指南](ansible-galaxy.md) |
| Conda | hosted / proxy / group | [Conda 使用示例](../client-recipes.md#conda) | [Conda 仓库使用指南](conda.md) |
| APT / Debian | hosted / proxy | [APT / Debian 使用示例](../client-recipes.md#apt--debian) | [APT / Debian 仓库使用指南](apt-debian.md) |
| Conan 2 | hosted / proxy / group | [Conan 2 使用示例](../client-recipes.md#conan-2) | [Conan 2 仓库使用指南](conan-2.md) |
| Alpine / APK | hosted / proxy / group | [Alpine / APK 使用示例](../client-recipes.md#alpine--apk) | [Alpine / APK 仓库使用指南](alpine-apk.md) |
| R / CRAN | hosted / proxy / group | [R / CRAN 使用示例](../client-recipes.md#r--cran) | [R / CRAN 仓库使用指南](r-cran.md) |
| Hugging Face Models | proxy | [Hugging Face Models 使用示例](../client-recipes.md#hugging-face-models) | [Hugging Face Models 仓库使用指南](hugging-face-models.md) |
| VS Code / Open VSX | hosted / proxy / group | Open VSX 与 VS Code Gallery 接口 | [VS Code / Open VSX 仓库使用指南](openvsx.md) |
| NuGet | hosted / proxy / group | [NuGet 使用示例](../client-recipes.md#nuget) | [NuGet 仓库使用指南](nuget.md) |
| RubyGems | hosted / proxy / group | [RubyGems 使用示例](../client-recipes.md#rubygems) | [RubyGems 仓库使用指南](rubygems.md) |
| Yum | hosted / proxy / group | [Yum 使用示例](../client-recipes.md#yum) | [Yum 仓库使用指南](yum.md) |
| Git LFS | hosted | [Git LFS 客户端配置](git-lfs.md#配置与上传) | [Git LFS 仓库使用指南](git-lfs.md) |
| Raw | hosted / proxy / group | [Raw 使用示例](../client-recipes.md#raw) | [Raw 仓库使用指南](raw.md) |
| Docker / OCI | hosted / proxy / group | [Docker / OCI 使用示例](../client-recipes.md#docker--oci) | [Docker / OCI 仓库使用指南](docker-oci.md) |

客户端使用示例涵盖常用访问地址、认证方式、发布命令和拉取命令。每份仓库指南还提供仓库创建、
proxy/group 行为、运维方式和已知限制等更完整的说明。

## 仓库状态

刷新管理端或浏览端的仓库列表即可查看当前状态。加载列表时不会向上游发送探测请求。

| 状态 | 对客户端的影响 |
| --- | --- |
| 在线 | 仓库接受请求，仍按权限和仓库策略处理。 |
| 离线 | 管理员取消勾选“在线”。直接访问此仓库的授权请求返回 HTTP 503，已缓存的包也无法直接下载。 |
| 在线，已阻止回源 | 管理员禁止了出站连接。代理仓库仍可提供已缓存的内容。 |
| 在线，已自动阻止回源 | 上游请求失败后，系统暂时停止回源，仍可提供已缓存的内容。等待期结束后，下次需要回源的请求可以重试。 |

开关作用于客户端直接请求的仓库。与 Nexus 一致，在线的 Raw 或 Maven 仓库组仍可提供离线成员中的内容。
维护时如需一并暂停这些访问，请将相关仓库组也设为离线，或从组中移除该成员。多副本部署中请留出仓库配置同步的时间。

## 通用仓库运维

- [Artifact Scanning 使用指南](../artifact-scanning-guide.md)说明扫描配置、策略判定和运维检查。
- [Cleanup Policy 使用指南](../cleanup-policy-guide.md)说明保留规则、预览、执行和多副本行为。
- [安全模型](../security-model.md)说明用户、角色、权限和 CI token。
- [Nexus 迁移说明](../nexus-migration-guide.md)说明仓库迁移和校验流程。
- [排障指南](../troubleshooting.md)说明常见部署问题和客户端问题的处理方式。

生产环境应使用 HTTPS，并优先使用用户专属 token 或 CI token，避免把密码写入客户端配置文件。
