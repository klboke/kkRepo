# 客户端配置示例

本文提供 kkrepo 常见客户端配置示例。请把 `https://nexus.example.com`、仓库名、用户名和 token 替换为你自己的部署值。

主要客户端 URL 形态是：

```text
https://nexus.example.com/repository/<repo>/
```

生产环境请使用 HTTPS，避免把密码写入源码仓库。能使用用户 token 或 CI token 时，优先使用 token。

## Maven

依赖解析通常使用 group 仓库，发布使用 hosted 仓库。

`settings.xml`：

```xml
<settings>
  <mirrors>
    <mirror>
      <id>kkrepo</id>
      <mirrorOf>*</mirrorOf>
      <url>https://nexus.example.com/repository/maven-public/</url>
    </mirror>
  </mirrors>

  <servers>
    <server>
      <id>maven-releases</id>
      <username>alice</username>
      <password>${env.KKREPO_PASSWORD}</password>
    </server>
    <server>
      <id>maven-snapshots</id>
      <username>alice</username>
      <password>${env.KKREPO_PASSWORD}</password>
    </server>
  </servers>
</settings>
```

`pom.xml` 发布配置：

```xml
<distributionManagement>
  <repository>
    <id>maven-releases</id>
    <url>https://nexus.example.com/repository/maven-releases/</url>
  </repository>
  <snapshotRepository>
    <id>maven-snapshots</id>
    <url>https://nexus.example.com/repository/maven-snapshots/</url>
  </snapshotRepository>
</distributionManagement>
```

发布：

```bash
mvn deploy
```

手工 PUT 上传：

```bash
curl -u alice:"$KKREPO_PASSWORD" \
  --upload-file app-1.0.0.jar \
  https://nexus.example.com/repository/maven-releases/com/acme/app/1.0.0/app-1.0.0.jar
```

### sbt、Ivy 和 Coursier

这些客户端按 host 和 Basic challenge 的 realm 选择已保存的凭据。如果凭据文件是为 Nexus 编写的，请在所有 kkrepo 副本上保留 Nexus 的 realm：

```bash
KKREPO_COMPATIBILITY_BASIC_REALM="Sonatype Nexus Repository Manager"
```

默认 realm 为 `kkrepo`。

## npm

项目级 `.npmrc`：

```ini
registry=https://nexus.example.com/repository/npm-group/
always-auth=true
```

登录 hosted 仓库：

```bash
npm login --registry=https://nexus.example.com/repository/npm-hosted/
```

发布：

```bash
npm publish --registry=https://nexus.example.com/repository/npm-hosted/
```

scope 包配置：

```ini
@acme:registry=https://nexus.example.com/repository/npm-group/
//nexus.example.com/repository/npm-group/:_authToken=${NPM_TOKEN}
```

可以用 `npm whoami --registry=...` 验证凭据。

## OHPM / HarmonyOS

使用 hosted 发布私有包，使用 group 安装依赖。在 **Admin → Security → Keys & Tokens → API Tokens** 为已有用户创建 `GenericToken`，并给该用户分配所需仓库权限。此流程无需登记公钥。

```ini
# .ohpmrc：替换占位符，不要将真实 Token 提交到代码仓库。
registry=https://repo.example.com/repository/ohpm-all/
publish_registry=https://repo.example.com/repository/ohpm-hosted/
//repo.example.com/repository/ohpm-all/:_auth=<GenericToken>
//repo.example.com/repository/ohpm-hosted/:_auth=<GenericToken>
```

```bash
ohpm publish ./example.har
ohpm install @scope/example@1.0.0
```

OHPM 将 Token 作为原始 `Authorization` 值发送，不加 `Bearer ` 前缀。Proxy/group 只读。上游配置、HSP、权限、导入与可选签名登录见 [OHPM 仓库使用指南](repository-guides/ohpm.md)。

## PyPI

`pip.conf`：

```ini
[global]
index-url = https://nexus.example.com/repository/pypi-group/simple
trusted-host = nexus.example.com
```

`~/.pypirc`：

```ini
[distutils]
index-servers =
    kkrepo

[kkrepo]
repository = https://nexus.example.com/repository/pypi-hosted/
username = alice
password = ${KKREPO_PASSWORD}
```

安装：

```bash
pip install --index-url https://nexus.example.com/repository/pypi-group/simple demo-package
```

使用 twine 上传：

```bash
python -m build
twine upload -r kkrepo dist/*
```

## Go

把 Go module group 配置为客户端统一读取入口：

```bash
go env -w GOPROXY=https://nexus.example.com/repository/go-group/,direct
```

私有 module 示例：

```bash
go env -w GOPRIVATE=git.example.com/acme/*
go env -w GONOSUMDB=git.example.com/acme/*
```

拉取：

```bash
go list -m github.com/pkg/errors@latest
go mod download github.com/pkg/errors
```

向 hosted 仓库发布规范 module ZIP。Archive 必须只有一个 `<module>@<version>/` root，
上传文件名必须为 `<version>.zip`：

```bash
curl --fail-with-body \
  -u "$KKREPO_USER:$KKREPO_PASSWORD" \
  --upload-file v1.2.3.zip \
  https://nexus.example.com/repository/go-hosted/v1.2.3.zip
```

建议在 `go-group` 中把 `go-hosted` 放在 `go-proxy` 前，让私有 module 优先于公共上游。
Archive 校验、write policy、Cleanup 和 Artifact Scanning 语义见
[Go 仓库使用指南](repository-guides/go.md)。

## Helm

读取时添加 group 仓库，使私有 chart 优先于配置的公共上游：

```bash
helm repo add acme https://nexus.example.com/repository/helm-group/
helm repo update
helm search repo acme
```

向 hosted 仓库推送 chart：

```bash
helm package ./charts/demo
curl -u alice:"$KKREPO_PASSWORD" \
  --upload-file demo-1.0.0.tgz \
  https://nexus.example.com/repository/helm-hosted/demo-1.0.0.tgz
```

如果使用 Helm push 插件，目标地址使用：

```text
https://nexus.example.com/repository/helm-hosted/
```

在 `helm-group` 中把 `helm-hosted` 放在 `helm-proxy` 前。如果多个成员发布相同 chart 名称和
版本，合并后的 `index.yaml` 保留第一个成员的 release。

## Cargo / Rust

依赖解析使用 group 或 proxy 仓库，发布使用 hosted 仓库。

`.cargo/config.toml`：

```toml
[registries.kkrepo]
index = "sparse+https://nexus.example.com/repository/cargo-group/"

[registries.kkrepo_hosted]
index = "sparse+https://nexus.example.com/repository/cargo-hosted/"
```

凭据使用 `CargoToken` domain 创建的 token。非交互客户端可以使用环境变量：

```bash
export CARGO_REGISTRIES_KKREPO_TOKEN="$CARGO_TOKEN"
export CARGO_REGISTRIES_KKREPO_HOSTED_TOKEN="$CARGO_TOKEN"
```

本地 Cargo 凭据存储可以使用：

```bash
cargo login --registry kkrepo_hosted "$CARGO_TOKEN"
```

搜索和拉取：

```bash
cargo search serde --registry kkrepo
cargo fetch
```

发布和管理 hosted crate version：

```bash
cargo publish --registry kkrepo_hosted
cargo yank demo-crate --version 1.0.0 --registry kkrepo_hosted
cargo yank demo-crate --version 1.0.0 --undo --registry kkrepo_hosted
```

Cargo source replacement 只适合替换源与原始源内容等价的场景。如果 group 同时混合私有 hosted crate 和 crates.io proxy，优先通过 `[registries]` 使用 alternate registry。

## Dart / Pub

依赖解析使用 group 或 proxy 仓库，发布使用 hosted 仓库。

先为 hosted 仓库添加 token，命令提示输入时粘贴完整的 `PubToken.<secret>` 值：

```bash
dart pub token add https://nexus.example.com/repository/pub-hosted
```

依赖解析可以使用 group 仓库：

```bash
PUB_HOSTED_URL=https://nexus.example.com/repository/pub-group dart pub get
```

Flutter 项目使用同一个 hosted URL：

```bash
PUB_HOSTED_URL=https://nexus.example.com/repository/pub-group flutter pub get
```

在 `pubspec.yaml` 中配置单个私有依赖：

```yaml
dependencies:
  demo_package:
    hosted:
      url: https://nexus.example.com/repository/pub-group
      name: demo_package
    version: ^1.0.0
```

发布到 hosted 仓库时设置 `publish_to`：

```yaml
name: demo_package
version: 1.0.0
publish_to: https://nexus.example.com/repository/pub-hosted
```

然后执行发布：

```bash
dart pub publish
```

如果要通过 kkrepo 搜索发现包，可以在 Browse UI 选择 Pub 格式过滤，或调用 component search API 时带上 `format=pub`。

## Composer / PHP

依赖解析使用 group 或 proxy 仓库。Composer 没有标准 package publish 命令；私有包通过管理端上传或 Nexus-compatible Components API 上传到 hosted 仓库。

项目 `composer.json`：

```json
{
  "repositories": [
    {"type": "composer", "url": "https://nexus.example.com/repository/composer-group", "canonical": true},
    {"packagist.org": false}
  ],
  "require": {
    "acme/demo": "^1.0"
  }
}
```

私有仓库建议通过 `COMPOSER_AUTH` 或 Composer `auth.json` 配置 HTTP Basic，不要把密码写进项目文件：

```bash
export COMPOSER_AUTH='{"http-basic":{"nexus.example.com":{"username":"alice","password":"'"$KKREPO_PASSWORD"'"}}}'
composer install --prefer-dist --no-interaction
composer show acme/demo --locked
```

上传包含 `composer.json` 的 zip/tar archive：

```bash
curl -u alice:"$KKREPO_PASSWORD" \
  -F "composer.asset=@acme-demo-1.0.0.zip;type=application/zip" \
  -F "composer.name=acme/demo" \
  -F "composer.version=1.0.0" \
  "https://nexus.example.com/service/rest/v1/components?repository=composer-hosted"
```

Composer 2 使用 `packages.json` 和 `p2/<vendor>/<package>.json`。Hosted、proxy 和 group 都保持 `/repository/<repo>/...` URL；Browse 页的 Usage 会生成可复制的项目配置。

## Terraform Provider / Module Registry

创建 `terraform-hosted`、`terraform-proxy` 和 `terraform-group` 仓库，再把 group 配置为 module/provider source 所使用 registry hostname 的服务端点。kkRepo 与 Nexus 一样采用 Terraform CLI 显式 `host.services` 配置，不抢占部署根路径的 `/.well-known/terraform.json`：

```hcl
# Linux/macOS: ~/.terraformrc；Windows: terraform.rc
disable_checkpoint = true

host "registry.terraform.io" {
  services = {
    "modules.v1"   = "https://repo.example.com/repository/terraform-group/v1/modules/<generic-token>/"
    "providers.v1" = "https://repo.example.com/repository/terraform-group/v1/providers/<generic-token>/"
  }
}
```

在 **My Token** 创建 `GenericToken` 并替换 `<generic-token>`，把 CLI 配置文件权限设为 `0600`，不要提交到版本库。匿名仓库可省略 token segment。服务端也接受 Basic 认证；生成的下载 metadata 会携带编码后的 URL token，使 Terraform 在不添加自定义 header 的情况下继续访问 archive、checksum 和 signature URL。

Terraform 项目继续使用标准 source address：

```hcl
terraform {
  required_providers {
    null = {
      source  = "registry.terraform.io/hashicorp/null"
      version = "3.2.4"
    }
  }
}

module "network" {
  source  = "registry.terraform.io/acme/network/aws"
  version = "1.0.0"
}
```

然后通过已配置的 group 解析：

```bash
terraform init -backend=false
```

Hosted module/provider 可通过 Browse/Admin 或 Nexus 兼容 PUT 路径上传。Provider 上传必须指定精确 platform path 和安全的 `Content-Disposition` filename：

```bash
curl -u user:password --upload-file network-1.0.0.zip \
  https://repo.example.com/repository/terraform-hosted/v1/modules/acme/network/aws/1.0.0/network-1.0.0.zip

curl -u user:password \
  -H 'Content-Disposition: attachment; filename=terraform-provider-demo_1.0.0_linux_amd64.zip' \
  -H 'X-Terraform-Provider-Protocols: 6.0' \
  --upload-file terraform-provider-demo_1.0.0_linux_amd64.zip \
  https://repo.example.com/repository/terraform-hosted/v1/providers/acme/demo/1.0.0/download/linux/amd64
```

兼容 Nexus 的 Provider PUT 未携带 `X-Terraform-Provider-Protocols` 时保留 Nexus 的 `5.0`
默认值。仅支持 protocol 6 的 Provider 必须显式发送该 header；Browse/Admin 与 component upload
API 使用同一 `terraform.protocols` 字段。一个 release 同时支持两个大版本时可传
`5.0,6.0`，同一 Provider version 的所有 platform 必须声明相同协议集合。kkRepo 不会执行上传的
Provider binary 来猜测该 metadata。

kkRepo 将 hosted Provider SHA256SUMS 与 detached GPG signature 作为同一 revision 生成。Proxy 会保留并校验上游 checksum/signing metadata；group source binding 保证 metadata 与 archive 下载来自同一个 member。

## Swift Package Registry

创建 `swift-hosted`、`swift-proxy` 和 `swift-group` 仓库。发布使用 hosted URL，依赖解析使用 group URL。生产环境的 SwiftPM login 必须使用 HTTPS：

```bash
swift package-registry set \
  https://nexus.example.com/repository/swift-group/

swift package-registry login \
  https://nexus.example.com/repository/swift-group/login \
  --username alice \
  --password "$KKREPO_PASSWORD" \
  --no-confirm
```

Swift registry 规范将 `POST /login` 定义为可选能力，未实现该能力的服务端可返回 `501 Not Implemented`。kkrepo 已实现该端点：有效 Basic 或 Bearer/`GenericToken` 凭据返回 `200`，无效凭据返回 `401`。SwiftPM 5.8+ 可在 HTTPS 上执行 login 命令；因此 `501` 只是协议参考分支，不是 kkrepo 的预期结果。

在 package 目录中发布不可变 source archive。Archive 必须只有一个顶层 package root，并包含合法 `Package.swift`；版本化 `Package@swift-X.Y.swift` manifest 会原样保留：

```bash
swift package-registry publish acme.demo 1.2.3 \
  --url https://nexus.example.com/repository/swift-hosted/ \
  --metadata-path package-metadata.json
```

在 `Package.swift` 中使用 registry identity：

```swift
dependencies: [
    .package(id: "acme.demo", exact: "1.2.3")
]
```

然后通过已配置的 group 解析和构建。GitHub SCM dependency 可通过 registry `/identifiers` mapping 转换：

```bash
swift package resolve
swift build
swift package resolve --replace-scm-with-registry
```

CI 可创建 `GenericToken`，并使用 `swift package-registry login --token <token>`。GitHub-backed proxy 接受 GitHub HTTPS/SSH repository identity，首次观察 tag 后固定 commit 和 archive checksum；上游 tag 移动不会改写已缓存 release。

## Ansible Galaxy

创建 `ansiblegalaxy-hosted`、`ansiblegalaxy-proxy` 和 `ansiblegalaxy-group`。发布使用 hosted，安装/下载使用 group：

```ini
# ansible.cfg
[galaxy]
server_list = kkrepo

[galaxy_server.kkrepo]
url = https://nexus.example.com/repository/ansible-group/
token = GenericToken.REDACTED
```

```bash
ansible-galaxy collection build --output-path dist
ansible-galaxy collection publish dist/acme-tools-1.0.0.tar.gz \
  --server https://nexus.example.com/repository/ansible-hosted/ \
  --token "$KKREPO_ANSIBLE_TOKEN"
ansible-galaxy collection install acme.tools:1.0.0 \
  --server https://nexus.example.com/repository/ansible-group/ \
  --token "$KKREPO_ANSIBLE_TOKEN"
```

Ansible 2.9 可能把 token 选项命名为 `--api-key`。Collection version 不可变；group 会保证 dependency、checksum、signature、metadata 和 artifact 读取绑定到同一优先成员。`requirements.yml`、Nexus 兼容凭据/PUT 上传、proxy、迁移、存储上限和排障见 [Ansible Galaxy 仓库使用指南](repository-guides/ansible-galaxy.md)。

## Conda

创建 `conda-hosted`、`conda-proxy` 和 `conda-group`。Proxy remote 指向 `https://repo.anaconda.com/pkgs/main/` 这类 channel root，group 中把 hosted 排在 proxy 前面，然后把 group 配置成客户端 channel：

```yaml
# ~/.condarc
channels:
  - https://nexus.example.com/repository/conda-group
channel_priority: strict
show_channel_urls: true
```

私有仓库不要把密码写进 `.condarc`，使用标准 netrc 文件：

```text
# ~/.netrc
machine nexus.example.com
  login alice
  password <password>
```

执行 `chmod 600 ~/.netrc` 保护文件。随后通过 group 搜索和安装；Conda 会自动请求当前平台 subdir 与 `noarch` metadata：

```bash
conda search --override-channels \
  -c https://nexus.example.com/repository/conda-group demo
conda create -y -n demo-env --override-channels \
  -c https://nexus.example.com/repository/conda-group demo=1.0.0
conda list -n demo-env demo
```

Conda 没有 package publish 命令。可以通过管理 UI/Components API 上传已校验的 `.conda` 或 `.tar.bz2` archive，也可以使用 Nexus 兼容 hosted PUT；路径格式为 `<可选-channel>/<subdir>/<filename>`：

```bash
curl -u "alice:$KKREPO_PASSWORD" \
  --upload-file demo-1.0.0-py_0.conda \
  https://nexus.example.com/repository/conda-hosted/team/release/noarch/demo-1.0.0-py_0.conda
```

Package filename、`info/index.json` 中的 name/version/build 和目标 subdir 必须一致。kkRepo 会重建 `repodata.json`、`repodata.json.bz2`、`repodata.json.zst`、`current_repodata.json*` 与 `channeldata.json`，不要把生成的 metadata 当作 package content 上传。

## APT / Debian

把仓库公钥下载到独立 keyring：

```bash
sudo install -d -m 0755 /etc/apt/keyrings
curl --fail --show-error -u alice:"$KKREPO_PASSWORD" \
  -o /tmp/kkrepo-apt.asc \
  https://nexus.example.com/repository/apt-hosted/gpg.key
sudo install -m 0644 /tmp/kkrepo-apt.asc /etc/apt/keyrings/kkrepo.asc
rm -f /tmp/kkrepo-apt.asc
```

配置 `/etc/apt/sources.list.d/kkrepo.list`：

```text
deb [signed-by=/etc/apt/keyrings/kkrepo.asc] https://nexus.example.com/repository/apt-hosted stable main
```

私有仓库不要把凭据放进 URL，应写入 `/etc/apt/auth.conf.d/kkrepo.conf`：

```text
machine nexus.example.com/repository/apt-hosted/
login alice
password <password-or-token>
```

```bash
chmod 0600 /etc/apt/auth.conf.d/kkrepo.conf
apt-get update
apt-get install demo-package
```

通过 Nexus 兼容的仓库根 endpoint 上传二进制 package：

```bash
curl -u alice:"$KKREPO_PASSWORD" \
  -H 'Content-Type: multipart/form-data' \
  --data-binary @demo-package_1.0.0-1_amd64.deb \
  https://nexus.example.com/repository/apt-hosted/
```

Components API 和 Admin UI 使用唯一的 `apt.asset` 字段。只有 `apt-hosted`
接受上传；`apt-proxy` 只读，系统不暴露 APT group。

```bash
curl -u alice:"$KKREPO_PASSWORD" \
  -F apt.asset=@demo-package_1.0.0-1_amd64.deb \
  'https://nexus.example.com/service/rest/v1/components?repository=apt-hosted'
```

签名密钥生命周期、异步发布状态、Proxy 模式、snapshot 保留、清理、迁移与恢复说明见
[APT / Debian 仓库使用指南](repository-guides/apt-debian.md)。

## Conan 2

读取使用 group，发布使用 hosted 仓库：

```bash
conan remote add kkrepo \
  https://nexus.example.com/repository/conan-group
conan remote add kkrepo-hosted \
  https://nexus.example.com/repository/conan-hosted
conan remote login kkrepo alice -p "$KKREPO_PASSWORD"
conan remote login kkrepo-hosted alice -p "$KKREPO_PASSWORD"
```

创建并上传 recipe，再通过 group 解析：

```bash
conan create . \
  --name=demo --version=1.0.0 --user=team --channel=stable
conan upload 'demo/1.0.0@team/stable' \
  --remote=kkrepo-hosted --confirm
conan list 'demo/1.0.0@team/stable#*:*#*' --remote=kkrepo
conan install --requires='demo/1.0.0@team/stable' --remote=kkrepo
```

Revision 提交语义、Browse 路径、清理、安全扫描、proxy/group、迁移和排障说明见
[Conan 仓库使用指南](repository-guides/conan-2.md)。

## Alpine / APK

使用 group 配置的精确文件名安装仓库作用域公钥：

```bash
curl -u alice:"$KKREPO_PASSWORD" \
  -o kkrepo-alpine-group.rsa.pub \
  https://nexus.example.com/internal/repositories/alpine-group/alpine/public-key
sudo install -m 0644 kkrepo-alpine-group.rsa.pub \
  /etc/apk/keys/kkrepo-alpine-group.rsa.pub
```

配置 group，然后使用标准客户端更新、查看、下载和安装：

```bash
echo 'https://nexus.example.com/repository/alpine-group/v3.23/main' \
  | sudo tee /etc/apk/repositories
apk update
apk policy acme-agent
apk fetch acme-agent=1.2.3-r0
apk add acme-agent=1.2.3-r0
apk info -e acme-agent=1.2.3-r0
```

向 hosted namespace 发布不可变 APK v2 package：

```bash
curl -u alice:"$KKREPO_PASSWORD" \
  -H 'Content-Type: application/vnd.alpine.apk' \
  --upload-file acme-agent-1.2.3-r0.apk \
  https://nexus.example.com/repository/alpine-hosted/v3.23/main/x86_64/acme-agent-1.2.3-r0.apk
```

认证 URL 应保存在受保护的客户端配置中。Hosted/group index 由本地 key 签名，passthrough proxy 保持上游签名。详见 [Alpine / APK 仓库使用指南](repository-guides/alpine-apk.md)。

## R / CRAN

在 `.Rprofile` 中把 R group 配成常用 source repository：

```r
local({
  repos <- getOption("repos")
  repos["KKRepo"] <- "https://nexus.example.com/repository/r-group"
  options(repos = repos)
})
```

向 hosted 发布 source package：

```bash
R CMD build acmepkg
curl -u alice:"$KKREPO_PASSWORD" \
  -H 'Content-Type: application/x-gzip' \
  --upload-file acmepkg_1.2.3.tar.gz \
  https://nexus.example.com/repository/r-hosted/src/contrib/acmepkg_1.2.3.tar.gz
```

通过 group 查询并安装：

```r
available.packages(repos = getOption("repos")["KKRepo"], type = "source")
install.packages("acmepkg", repos = getOption("repos")["KKRepo"], type = "source")
```

Hosted/group 仅支持 source；上游 `.zip`、`.tgz` 或 `PACKAGES.rds` 需要直连 proxy。详见
[R / CRAN 仓库使用指南](repository-guides/r-cran.md)。

## WinGet

使用允许匿名读取的 HTTPS 仓库。发布和安装包缓存配置见 [WinGet 仓库使用指南](repository-guides/winget.md)。

```powershell
winget source add --name kk-winget --arg https://repo.example.com/repository/winget-group --type Microsoft.Rest
winget search --source kk-winget Contoso
winget show --source kk-winget --id Contoso.Tool --exact --versions
winget download --source kk-winget --id Contoso.Tool --exact --version 1.2.3
```

## Hugging Face Models

创建 Models-only `huggingface-proxy`，再把 Hub 客户端指向仓库根路径：

```bash
export HF_ENDPOINT='https://nexus.example.com/repository/huggingface-models'
export HF_HUB_DOWNLOAD_TIMEOUT=120
export HF_HUB_ETAG_TIMEOUT=1800

hf download sshleifer/tiny-gpt2 config.json
hf download sshleifer/tiny-gpt2 --include '*.json' '*.safetensors'
```

本地认证使用只有 read 权限的 kkRepo `GenericToken`，并通过 `HF_TOKEN` 提供给客户端；只有
上游 model 为 private/gated 时，才在仓库上单独配置 remote bearer token。
`huggingface_hub`、Transformers 与 Diffusers 都会继承同一个 `HF_ENDPOINT`。详见
[Hugging Face Models 仓库使用指南](repository-guides/hugging-face-models.md)。

## NuGet

添加 source：

```bash
dotnet nuget add source \
  https://nexus.example.com/repository/nuget-group/v3/index.json \
  --name kkrepo
```

添加带凭据的 source：

```bash
dotnet nuget add source \
  https://nexus.example.com/repository/nuget-hosted/v3/index.json \
  --name kkrepo-hosted \
  --username alice \
  --password "$KKREPO_PASSWORD" \
  --store-password-in-clear-text
```

发布：

```bash
dotnet nuget push bin/Release/Demo.1.0.0.nupkg \
  --source https://nexus.example.com/repository/nuget-hosted/ \
  --api-key "$KKREPO_API_KEY"
```

`--api-key` 推荐使用 `NuGetApiKey` token；如果环境暂未启用 NuGet API key，也可以使用带用户名/密码的 source。

恢复依赖：

```bash
dotnet restore --source https://nexus.example.com/repository/nuget-group/v3/index.json
```

## RubyGems

添加 source：

```bash
gem sources --add https://nexus.example.com/repository/rubygems-group/ --remove https://rubygems.org/
gem sources --list
```

使用 Basic authentication 发布：

```bash
gem push demo-1.0.0.gem \
  --host https://alice:${KKREPO_PASSWORD}@nexus.example.com/repository/rubygems-hosted/
```

使用 RubyGems API key 发布：

```yaml
# ~/.gem/credentials
:kkrepo: $KKREPO_RUBYGEMS_API_KEY
```

```bash
chmod 0600 ~/.gem/credentials
gem push demo-1.0.0.gem \
  --host https://nexus.example.com/repository/rubygems-hosted/ \
  --key kkrepo
```

在 **My Token** 中创建 `RubyGemsApiKey` token，并把完整生成 token 值写入 credentials 文件，例如 `RubyGemsApiKey.<secret>`。RubyGems 会把选中的 key 作为请求 `Authorization` 值发送。

对于不绑定特定协议 token 格式的 CI、脚本和 HTTP 客户端，可以创建 `GenericToken`，并通过配置的 API-key header 把完整生成 token 传给 hosted 上传 endpoint：

```bash
curl -H "X-Nexus-Plus-Token: $KKREPO_GENERIC_TOKEN" \
  --data-binary @demo-1.0.0.gem \
  https://nexus.example.com/repository/rubygems-hosted/api/v1/gems
```

不要把凭据提交到代码仓库。

低层 HTTP 客户端的发布 endpoint：

```bash
curl -u "alice:${KKREPO_PASSWORD}" \
  --data-binary @demo-1.0.0.gem \
  https://nexus.example.com/repository/rubygems-hosted/api/v1/gems
```

安装：

```bash
gem install demo --source https://nexus.example.com/repository/rubygems-group/
```

## Yum

仓库文件 `/etc/yum.repos.d/kkrepo.repo`：

```ini
[kkrepo]
name=kkrepo
baseurl=https://nexus.example.com/repository/yum-group/
enabled=1
gpgcheck=0
```

安装：

```bash
yum clean all
yum install demo-package
```

上传 RPM 到 hosted 仓库：

```bash
curl -u alice:"$KKREPO_PASSWORD" \
  --upload-file demo-1.0.0-1.x86_64.rpm \
  https://nexus.example.com/repository/yum-hosted/Packages/demo-1.0.0-1.x86_64.rpm
```

## Raw

上传：

```bash
curl -u alice:"$KKREPO_PASSWORD" \
  --upload-file archive.tar.gz \
  https://nexus.example.com/repository/raw-hosted/releases/archive.tar.gz
```

下载：

```bash
curl -O https://nexus.example.com/repository/raw-group/releases/archive.tar.gz
```

## Docker / OCI

Docker / OCI Registry 使用 Registry HTTP API V2 的 `/v2/...` 路由，不走普通制品仓库的 `/repository/<repo>/...` 路由。

共享入口或反向代理部署可以使用 path-based repository routing：

```text
<host>:<shared-port>/<repo>/<image>:<tag>
```

示例：

```bash
docker login nexus.example.com
docker pull nexus.example.com/docker-proxy/library/alpine:3.20
docker tag alpine:3.20 nexus.example.com/docker-hosted/team/alpine:3.20
docker push nexus.example.com/docker-hosted/team/alpine:3.20
docker pull nexus.example.com/docker-group/team/alpine:3.20
```

配置仓库级 Docker connector port 后，也可以暴露标准 Docker image 形态：

```text
<host>:<repo-port>/<image>:<tag>
```

本地开发环境可以用真实客户端矩阵脚本做 hosted push/pull、proxy pull、group pull
以及可选的 ORAS/Skopeo smoke：

```bash
scripts/docker-compat/client-compat.sh
```

不要假设 Docker pull/push 可以通过 `/repository/<repo>/...` 工作。

## 客户端配置排障

- `401` 通常表示缺少凭据或凭据无效。
- `403` 通常表示已认证，但缺少仓库权限。
- group 仓库上的 `404` 可能表示没有任何 member 包含目标 asset。
- 上传需要 hosted 仓库和 add/edit 权限。
- 大文件上传可能需要调整反向代理 body size 和 timeout。
- 如果客户端行为和 Nexus 不一致，请提交 compatibility issue，并附上两个系统的精确请求和响应。
