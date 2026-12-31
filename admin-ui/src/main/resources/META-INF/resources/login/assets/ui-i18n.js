(function () {
  const STORAGE_KEY = "kkrepo.uiSettings";
  // UI languages in display order; keep in sync with UiSettingsDao.LANGUAGES and the
  // ck_ui_settings_default_language constraint. Every language but English and Chinese is
  // loaded on demand from login/assets/i18n/<language>.js.
  const LANGUAGES = ["en", "zh-CN", "fr", "de", "es", "it", "pt-BR", "nl", "pl", "ru", "uk", "ja", "ko", "tr"];
  const SUPPORTED_DEFAULT_LANGUAGES = new Set(["browser", ...LANGUAGES]);
  const DICTIONARY_BASE = globalThis.kkrepoUrls.path("/login/assets/i18n/");
  const DICTIONARY_VERSION = document.documentElement?.dataset?.dictionaryVersion || "20261224-cleanup-download";
  const DEFAULT_LANGUAGE = "en";
  const DEFAULT_THEME = "default";
  const THEME_ID_PATTERN = /^[a-z0-9][a-z0-9-]{0,63}$/;
  const ATTRIBUTE_NAMES = ["aria-label", "placeholder", "title"];
  const SKIP_TEXT_TAGS = new Set(["SCRIPT", "STYLE", "TEXTAREA", "CODE", "PRE", "KBD", "SAMP"]);
  const textOriginals = new WeakMap();
  const attributeOriginals = new WeakMap();
  let settings = readCachedSettings();
  let currentLanguage = resolveLanguage(settings.defaultLanguage);
  let applying = false;
  let observing = false;
  let observer = null;
  let readyResolve;
  const readyPromise = new Promise((resolve) => {
    readyResolve = resolve;
  });
  const originalTitle = document.title;

  const zh = {
    "Last updated": "最后更新",
    "Last downloaded": "最后下载",
    "No recorded download": "无下载记录",
    "Use the last update when no download is recorded": "无下载记录时使用最后更新时间",
    "Only successful authorized GET requests count. HEAD requests do not count. Cleanup waits for the full observation period and safety lag.": "仅统计已授权且成功的 GET 请求。HEAD 请求不计入下载。完整观察期和安全延迟结束后才会清理。",
    "Release type": "版本类型",
    "All versions": "所有版本",
    "Stable releases": "正式版",
    "Prereleases": "预发布版",
    "Execution limits": "执行上限",
    "Per repository, per run": "每个仓库每次运行独立计算",
    "Scan limit": "扫描上限",
    "Delete limit": "删除上限",
    "SNAPSHOT metadata limit": "SNAPSHOT 元数据上限",
    "Items to inspect (1–10,000). Try Run can use a lower limit.": "最多检查的项目数（1–10,000）。试运行时可以调低。",
    "Matching items to delete (1–1,000). Try Run never deletes items.": "最多删除的匹配项数（1–1,000）。试运行不会删除任何项目。",
    "Base SNAPSHOT versions to check (1–512). Builds of the same version share one lookup.": "最多检查的 SNAPSHOT 基础版本数（1–512）。同一版本的多个构建共用一次查询。",
    "Changing rules, execution limits or target repositories pauses the schedule until you re-enable it.": "修改规则、执行上限或目标仓库会暂停定时执行，需手动重新启用。",
    "Cleanup policy saved. Changes to rules, limits or repositories pause its schedule.": "清理策略已保存。修改规则、上限或仓库会暂停定时执行。",
    "Scan limit / repository": "每仓库扫描上限",
    "Delete limit / repository": "每仓库删除上限",
    "SNAPSHOT metadata limit / repository": "每仓库 SNAPSHOT 元数据上限",
    "Not applied in Try Run": "试运行不适用",
    "Run notes": "运行说明",
    "Scan was truncated.": "扫描已截断。",
    "Results cover only the scanned range.": "结果仅覆盖已扫描的范围。",
    "Enter a whole number between 1 and {1}.": "请输入 1 到 {1} 之间的整数。",
    "Docker cleanup target": "Docker 清理对象",
    "Manifest and its tags": "清单及其标签",
    "Matching tags only": "仅匹配的标签",
    "Tag pattern": "标签匹配模式",
    "Protected tag pattern": "受保护标签模式",
    "All columns": "全部列",
    "Repository actions": "仓库操作",
    "Move up": "上移",
    "Move down": "下移",
    "Copy failed. Select the command and copy it manually.": "复制失败。请选择命令并手动复制。",
    "Usage snippet copied": "已复制使用命令",
    "Copy usage snippet": "复制使用命令",
    "Show password": "显示密码",
    "Hide password": "隐藏密码",
    "Show": "显示",
    "Hide": "隐藏",
    "Required": "必填",
    "Copy failed": "复制失败",
    "Source directory": "源目录",
    "Choose directory": "选择目录",
    "Clear directory": "清除所选目录",
    "Drop a single directory here.": "请一次拖放一个目录。",
    "Select the original directory to continue.": "请选择原来的目录以继续。",
    "HAR/HSP pairs or HSP tgz bundles": "HAR/HSP 文件对或 HSP tgz 压缩包",
    "Choose file": "选择文件",
    "or drop it here": "或拖放到此处",
    "Clear file": "清除所选文件",
    "Choose date and time": "选择日期和时间",
    "Last hour": "最近 1 小时",
    "Last 24 hours": "最近 24 小时",
    "Last 7 days": "最近 7 天",
    "Previous month": "上个月",
    "Next month": "下个月",
    "Hour": "时",
    "Minute": "分",
    "Second": "秒",
    "Today": "今天",
    "Now": "现在",
    "Apply": "应用",
    "Enter a valid date and time": "请输入有效的日期和时间",
    "End time must be at or after start time": "结束时间不能早于开始时间",
    "Clear": "清除",
    "Usage": "使用方式",
    "Navigation": "导航",
    "No repositories available.": "暂无可用仓库。",
    "Repository URL copied": "已复制仓库 URL",
    "Unable to copy repository URL": "无法复制仓库 URL",
    "Copy repository URL": "复制仓库 URL",
    "Enable signed login in the server configuration before creating, rotating or enabling keys.": "请先在服务器配置中启用签名登录，再创建、轮换或启用密钥。",
    "Enable signed login in the server configuration on every replica to create, rotate or enable keys. Existing keys cannot authenticate while it is disabled.": "请先在所有副本的服务器配置中启用签名登录，再创建、轮换或启用密钥。未启用时，现有密钥也无法用于认证。",
    "User": "用户",
    "Enable": "启用",
    "Disable": "禁用",
    "Previous": "上一页",
    "Next": "下一页",
    "Keys & Tokens": "密钥与令牌",
    "Keys and tokens sections": "密钥与令牌分类",
    "API Tokens": "API 令牌",
    "OHPM Public Keys": "OHPM 公钥",
    "Optional": "可选",
    "Bind RSA public keys to existing users for signed publication": "绑定 RSA 公钥到现有用户，用于签名发布",
    "Search and select…": "搜索并选择…",
    "Loading users…": "正在加载用户…",
    "No existing users available.": "暂无可选择的现有用户。",
    "Select an existing user from the list.": "请从列表中选择现有用户。",
    "Select an option from the list.": "请从列表中选择一项。",
    "No matches. Refine your search.": "没有匹配项，请调整搜索条件。",
    "API key permissions are determined by the owner's roles. To limit access, assign the owner only the required roles.": "API Key 权限由所属用户的角色决定。如需限制访问，请仅为该用户分配必要的角色。",
    "Signed login is enabled on this server.": "此服务器已启用签名登录。",
    "Signed login is disabled on this server.": "此服务器尚未启用签名登录。",
    "Enabled keys can authenticate signed publication.": "已启用的密钥可用于签名发布认证。",
    "Preconfigured keys cannot authenticate until signed login is enabled in the server configuration on every replica.": "预先登记的密钥暂时无法用于认证。请先在所有副本的服务器配置中启用签名登录。",
    "Register public key": "登记公钥",
    "Rotate public key": "轮换公钥",
    "Cancel rotation": "取消轮换",
    "Bind a public key to an existing user. To replace a registered key, use Rotate in the key list.": "将公钥绑定到现有用户。要替换已登记的密钥，请使用密钥列表中的“轮换”。",
    "RSA public key (X.509 PEM, 2048–8192 bits)": "RSA 公钥（X.509 PEM，2048–8192 位）",
    "Paste the public key only. Keep the private key on the publishing machine.": "仅粘贴公钥。私钥应保留在执行发布的机器上。",
    "Registered keys": "已登记的密钥",
    "Publish ID": "发布 ID",
    "SHA-256 fingerprint": "SHA-256 指纹",
    "No public keys registered.": "尚未登记公钥。",
    "Register a public key to use OHPM signed login.": "登记公钥以使用 OHPM 签名登录。",
    "Key enabled": "密钥已启用",
    "Key enabled · Login unavailable": "密钥已启用 · 签名登录不可用",
    "Key disabled": "密钥已禁用",
    "Rotate": "轮换",
    "Loading signing keys…": "正在加载签名密钥…",
    "Saving public key…": "正在保存公钥…",
    "Updating signing key…": "正在更新签名密钥…",
    "Public key saved.": "公钥已保存。",
    "Rotation cancelled.": "已取消轮换。",
    "Enter the replacement public key.": "请输入替换公钥。",
    "Public key rotated. Current enabled state preserved; previous signed-login tokens revoked.": "公钥已轮换，启用状态保持不变，原签名登录令牌已撤销。",
    "Signing key deleted.": "签名密钥已删除。",
    "Signing key disabled.": "签名密钥已禁用。",
    "Signing key enabled.": "签名密钥已启用。",
    "Delete cancelled.": "已取消删除。",
    "Disable cancelled.": "已取消禁用。",
    "Enter an existing user source and user ID.": "请输入现有用户的来源和用户 ID。",
    "Provide an X.509 PEM public key. Keep the private key on the publishing machine.": "请提供 X.509 PEM 格式的公钥。私钥应保留在执行发布的机器上。",
    "Rotate signing key?": "轮换签名密钥？",
    "Disable signing key?": "禁用签名密钥？",
    "Delete signing key?": "删除签名密钥？",
    "Publishing jobs using the current signed-login token will need to authenticate again.": "使用当前签名登录令牌的发布任务需要重新认证。",

    "Routing rule migration blockers": "路由规则迁移阻塞项",
    "Routing rule bindings": "路由规则绑定",
    "Routing policy checksum": "路由策略校验值",
    "Routing Rules": "路由规则",
    "Routing Rule": "路由规则",
    "Routing rule": "路由规则",
    "Control which paths proxy repositories can serve": "控制代理仓库可提供的路径",
    "Create rule": "创建规则",
    "Create routing rule": "创建路由规则",
    "Edit routing rule": "编辑路由规则",
    "Save rule": "保存规则",
    "Filter routing rules": "筛选路由规则",
    "Mode": "模式",
    "Matchers": "匹配表达式",
    "Block matching paths": "阻止匹配的路径",
    "Allow only matching paths": "仅允许匹配的路径",
    "Repository-relative path": "仓库相对路径",
    "Test path": "测试路径",
    "No routing rules found.": "没有找到路由规则。",
    "This rule is not assigned to a repository.": "此规则尚未分配给仓库。",
    "Testing path…": "正在测试路径…",
    "Routing rule saved.": "路由规则已保存。",
    "Delete routing rule?": "删除路由规则？",
    "Rules assigned to proxy repositories cannot be deleted. Remove those assignments first.": "已分配给代理仓库的规则不能删除，请先解除分配。",
    "Loading routing rules…": "正在加载路由规则…",
    "Loading rules…": "正在加载规则…",
    "One Java regular expression per line. Match the entire path, starting with /. Any matching expression activates the rule. Query parameters are included.": "每行输入一个 Java 正则表达式，匹配以 / 开头的完整路径（包含查询参数）。任意表达式匹配即触发规则。",

    "Updated": "更新时间",
    "No matching repositories.": "没有匹配的仓库。",
    "Loading usage…": "正在加载用量…",
    "Usage unavailable. Refresh to retry.": "用量暂不可用，请刷新重试。",
    "Some asset sizes are unknown; this is a lower bound.": "部分制品大小未知，此数值为已知大小的下限。",
    "Matching blob stores": "匹配的 Blob 存储",
    "Matching repositories": "匹配的仓库",
    "Stored blob size": "Blob 存储用量",
    "Logical asset size": "制品逻辑用量",
    "Pending cleanup": "待回收",
    "blobs": "个 Blob",
    "All blob stores": "全部 Blob 存储",
    "Filter by blob store": "按 Blob 存储筛选",
    "Logical size": "逻辑用量",
    "Stored size": "存储用量",
    "Engine / Type": "引擎 / 类型",
    "Storage location": "存储位置",
    "Copy URL": "复制 URL",
    "Copy storage location": "复制存储位置",
    "Expand or collapse full value": "展开或收起完整内容",
    "Copy failed. Expand the value to select and copy it manually.": "复制失败，请展开完整内容后选择并手动复制。",
    "No blob stores found.": "没有找到 Blob 存储。",
    "Stored files, including metadata and this repository’s own cache.": "已存储文件，包括元数据和本仓库自身的缓存。",
    "Sum of asset sizes; shared content is counted per asset. This is not physical storage usage.": "制品文件大小之和，共享内容按制品分别计入，不代表物理存储占用。",
    "Registered blobs; shared blobs count once. Includes blobs awaiting cleanup.": "已登记的 Blob，共享 Blob 只计一次，包含待回收的 Blob。",
    "Soft-deleted blobs still waiting for physical cleanup. This space has not been freed yet.": "已软删除但尚待物理清理的 Blob，这部分空间尚未释放。",
    "Stored blob size includes pending cleanup and excludes temporary uploads and bucket version history.": "Blob 存储用量包含待回收数据，不含临时上传和存储桶历史版本。",
    "Logical asset size includes metadata and cached files. Shared content can be counted in multiple repositories. Group repositories are excluded from usage totals.": "制品逻辑用量包含元数据和缓存文件，共享内容可能在多个仓库中分别计入；Group 仓库不计入用量汇总。",
    "Stored files in hosted and proxy repositories, including metadata and cached files. Group repositories are excluded from usage totals.": "Hosted 和 Proxy 仓库中已存储的文件，包括元数据和缓存文件；Group 仓库不计入用量汇总。",
    "Not applicable to group repositories. Inspect member repositories for usage.": "Group 仓库不适用，请查看成员仓库的用量。",
    "Snapshots are cached for 30 seconds. Refresh reloads the latest available snapshot.": "统计快照缓存 30 秒，刷新会重新加载当前可用的最新快照。",
    "Refresh": "刷新",
    "View": "查看",
    "Edit": "编辑",
    "Delete": "删除",
    "Delete this item?": "删除此项目？",
    "The selected item will be deleted.": "将删除所选项目。",
    "Deletion is permanent. This action cannot be undone.": "删除操作不可逆，删除后无法恢复。",
    "Type the exact name to confirm:": "请输入完整名称以确认删除：",
    "Delete file?": "删除文件？",
    "Delete component?": "删除组件？",
    "Delete directory contents?": "删除目录内容？",
    "Delete repository?": "删除仓库？",
    "Delete blob store?": "删除 Blob 存储？",
    "Delete user?": "删除用户？",
    "Delete role?": "删除角色？",
    "Delete privilege?": "删除权限？",
    "Delete API key?": "删除 API Key？",
    "Delete scan policy?": "删除扫描策略？",
    "Delete security scan waiver?": "删除安全扫描豁免？",
    "Replace individual waivers?": "替换单独的豁免？",
    "Yes, replace": "是，替换",
    "Deleted waivers cannot be restored.": "删除的豁免无法恢复。",
    "Delete cleanup policy?": "删除清理策略？",
    "Delete content selector?": "删除内容选择器？",
    "This removes the configuration only. Storage files and buckets are not deleted.": "仅删除配置，不会删除存储文件和存储桶。",
    "The repository configuration and its repository-specific privileges will be removed. Repositories that still contain components cannot be deleted.": "将删除仓库配置及其专属权限。仍有组件的仓库无法删除。",
    "This removes the user's kkRepo account and API keys. It does not delete accounts from an external identity provider.": "将删除该用户在 kkRepo 中的账户和 API 密钥，不会删除外部身份提供方中的账户。",
    "Run cleanup policy?": "运行清理策略？",
    "Artifacts matching this policy may be permanently deleted. Review a Try Run before continuing.": "匹配此策略的制品可能被永久删除，建议先查看试运行结果。",
    "Run cleanup": "执行清理",
    "Users and roles that rely on this role may lose access.": "依赖此角色的用户和角色可能失去相应访问权限。",
    "Roles that rely on this privilege may lose access.": "依赖此权限的角色可能失去相应访问权限。",
    "Clients and CI jobs using this key will no longer be able to authenticate with it.": "使用此密钥的客户端和 CI 任务将无法再通过此密钥认证。",
    "This deletes the policy and all its revisions. Referenced policies cannot be deleted.": "将删除此策略及其所有修订版本。仍被引用的策略无法删除。",
    "The waived findings will be subject to the scan policy again, which may block downloads.": "已豁免的发现将重新受扫描策略约束，可能导致下载被阻止。",
    "This removes the cleanup policy. Historical runs remain available.": "将删除清理策略，历史执行记录仍然保留。",
    "This removes the content selector. Selectors referenced by privileges cannot be deleted.": "将删除内容选择器。仍被权限引用的选择器无法删除。",
    "Deleting this LFS object may break checkouts of Git commits that reference it.": "删除此 LFS 对象可能导致引用它的 Git 提交无法正常检出。",
    "The selected file will be removed. Depending on the package format, associated files may also be deleted. Builds and clients that depend on them may fail.": "将删除选中的文件。根据制品格式，相关文件也可能被删除，依赖这些文件的构建和客户端可能失败。",
    "The selected component and its associated files will be removed. Builds and clients that depend on them may fail.": "将删除所选组件及其关联文件，依赖它们的构建和客户端可能因此失败。",
    "The selected files will be deleted, including files in subdirectories.": "将删除选中的文件，包括子目录中的文件。",
    "generated metadata files may remain or be regenerated by the package protocol.": "个生成的元数据文件可能保留，或由包协议重新生成。",
    "Review all affected paths": "查看所有受影响的路径",
    "(protocol metadata)": "（协议元数据）",
    "Type the exact directory path to confirm:": "请输入完整目录路径以确认删除：",
    "Delete files": "删除文件",
    "Review again": "重新预览",
    "Deleting…": "正在删除…",
    "Contents": "内容",
    "files": "个文件",
    "file": "个文件",
    "components": "个组件",
    "component": "个组件",
    "API key ID": "API Key ID",
    "Waiver ID": "豁免 ID",
    "Policy": "策略",
    "All repositories": "全部仓库",
    "Content Selectors": "内容选择器",
    "Grant access to selected repository content": "按内容范围授予仓库访问权限",
    "Create selector": "创建选择器",
    "Edit selector": "编辑选择器",
    "View selector": "查看选择器",
    "Save selector": "保存选择器",
    "Content selector": "内容选择器",
    "Expression": "表达式",
    "Used by privileges": "引用此选择器的权限",
    "Filter selectors": "筛选选择器",
    "Selector privileges add access. Broader repository grants, including inherited roles, still apply.": "选择器权限会叠加授权。已有的整仓库权限（包括继承的角色权限）仍然生效。",
    "CSEL supports path and format; ==, !=, =^ (prefix), =~ (regex), and/or, and parentheses. Paths start with /. Use maven2 for Maven.": "CSEL 支持 path 和 format，以及 ==、!=、=^（前缀）、=~（正则）、and/or 和括号。路径以 / 开头，Maven 格式使用 maven2。",
    "Imported expressions retain their existing behavior. Changed CSEL expressions must use path and format.": "导入的表达式保留已有行为。修改 CSEL 表达式时需使用 path 和 format。",
    "Preview stored assets": "预览已存储制品",
    "Preview": "预览",
    "Preview shows up to 10 stored assets. Group access is evaluated through the group URL; preview member repositories here.": "最多预览 10 个已存储制品。Group 权限通过 Group 地址判断；此处请选择成员仓库预览。",
    "Create selector privilege": "创建内容选择器权限",
    "Repository scope": "仓库范围",
    "Assign the new privilege to a role in Security → Roles, then assign that role to users.": "在“安全 → 角色”中为角色添加新权限，再将角色分配给用户。",
    "No content selectors found.": "没有找到内容选择器。",
    "Selector read permission is required to view the list.": "查看列表需要内容选择器读取权限。",
    "Loading preview…": "正在加载预览…",
    "Preview is limited. Narrow the expression or repository to see more specific matches.": "预览已达到上限。请缩小表达式或仓库范围以查看更精确的匹配。",
    "Preview complete.": "预览完成。",
    "No matching stored assets.": "没有匹配的已存储制品。",
    "Content selector saved.": "内容选择器已保存。",
    "Privilege created. Assign it to a role in Security → Roles.": "权限已创建。请在“安全 → 角色”中将其分配给角色。",
    "Loading content selectors…": "正在加载内容选择器…",
    "Select at least one action.": "请至少选择一项操作。",
    "Repository no longer exists. Refresh and try again.": "仓库已不存在，请刷新后重试。",
    "kkrepo administration": "kkrepo 管理后台",
    "kkrepo browse": "kkrepo 浏览",
    "kkrepo Repository Manager": "kkrepo 仓库管理器",
    "Workspace": "工作区",
    "Administration navigation": "管理导航",
    "Browse navigation": "浏览导航",
    "Browse": "浏览",
    "Admin": "管理",
    "Search components": "搜索组件",
    "All formats": "全部格式",
    "Repository": "仓库",
    "Repositories": "仓库",
    "Manage repositories": "管理仓库",
    "Create repository": "创建仓库",
    "Save repository": "保存仓库",
    "Edit repository": "编辑仓库",
    "Delete repository": "删除仓库",
    "Recipe": "配方",
    "Name": "名称",
    "Blob store": "Blob 存储",
    "Blob Stores": "Blob 存储",
    "Blob Count": "Blob 数量",
    "Asset Count": "制品文件数",
    "Manage blob stores": "管理 Blob 存储",
    "Create blob store": "创建 Blob 存储",
    "Save blob store": "保存 Blob 存储",
    "Delete blob store": "删除 Blob 存储",
    "More actions": "更多操作",
    "Save this Blob Store configuration.": "保存此 Blob 存储配置。",
    "Engine": "引擎",
    "Endpoint": "端点",
    "Region": "区域",
    "Bucket": "存储桶",
    "Prefix": "前缀",
    "Path": "路径",
    "Access key": "Access key",
    "Secret key": "Secret key",
    "Path style access": "Path-style 访问",
    "Type": "类型",
    "Health": "健康状态",
    "Bucket / Path": "存储桶 / 路径",
    "Prefix / Resolved path": "前缀 / 解析路径",
    "Path style": "Path style",
    "Connector status and transfers on the responding node": "当前响应节点的连接器状态与传输情况",
    "Import image": "导入镜像",
    "Copy all platforms from a proxy without replacing existing tags.": "从代理仓库复制所有平台的镜像，保留已有标签。",
    "Source proxy repository": "源仓库（Proxy）",
    "Target hosted repository": "目标仓库（Hosted）",
    "Source image": "源镜像",
    "Tag": "标签",
    "Target image (optional)": "目标镜像（可选）",
    "Same as source": "与源镜像相同",
    "Confirm import": "确认导入",
    "Importing image…": "正在导入镜像…",
    "The target tag already has this digest.": "目标标签已指向同一摘要。",
    "The target tag has a different digest. Nothing was overwritten.": "目标标签的摘要不同，已跳过导入。",
    "Image imported.": "镜像已导入。",
    "An online Docker proxy and hosted repository are required.": "需要一个在线的 Docker 代理仓库和一个在线的 Docker 托管仓库。",
    "Repository connectors": "仓库连接器",
    "Sync connectors": "同步连接器",
    "Listener": "监听端口",
    "Transfers": "传输情况",
    "Uploads": "上传",
    "Downloads": "下载",
    "Active": "活跃",
    "Limit": "上限",
    "in progress": "项进行中",
    "Docker repositories with cache cleared": "已清理缓存的 Docker 仓库数",
    "Node diagnostics": "节点诊断",
    "Node ID": "节点 ID",
    "Cache maintenance": "缓存维护",
    "Invalidate cached content lookups and metadata across all Docker repositories.": "使所有 Docker 仓库的内容查询缓存和元数据缓存失效。",
    "Clear cache for all Docker repositories?": "清理所有 Docker 仓库的缓存？",
    "Cached misses are cleared too. Stored images and tags are preserved.": "未命中记录的缓存也将清理。已存储的镜像和标签会保留。",
    "Globally disabled": "全局已停用",
    "Repository disabled": "仓库已停用",
    "Port conflict": "端口冲突",
    "Certificate fingerprint": "证书指纹",
    "Not set": "未设置",
    "Docker Registry": "Docker Registry",
    "Manage Docker connector runtime and repository cache": "管理 Docker 连接器运行时和仓库缓存",
    "Refresh connectors": "刷新连接器",
    "Clear Docker cache": "清理 Docker 缓存",
    "Connector runtime": "连接器运行时",
    "Transfer limits": "传输限制",
    "Repository entrypoints": "仓库入口",
    "Use the Browse, Search, and Upload areas with Nexus-compatible repository URLs.": "通过 Nexus 兼容的仓库 URL 使用浏览、搜索和上传功能。",
    "Repository Manager": "仓库管理器",
    "Repodata Depth": "元数据目录深度",
    "0 generates metadata at the repository root; 1 uses folders such as fedora-45. Changing the depth rebuilds metadata.": "0 在仓库根目录生成元数据；1 在 fedora-45 等子目录生成。修改深度后会重建元数据。",
    "Hosted settings": "Hosted 设置",
    "Proxy settings": "Proxy 设置",
    "Docker connector": "Docker 连接器",
    "Optional compatibility entrypoint for repository-specific Docker traffic. Leave it disabled to use path-based Docker routing on the main service port; enable it only when clients need a dedicated /v2/ port or isolated upload/download traffic.": "用于仓库级 Docker 流量的可选兼容入口。禁用时将使用主服务端口上的路径式 Docker 路由；仅当客户端需要独立的 /v2/ 端口或隔离上传下载流量时才需启用。",
    "Enable HTTP connector": "启用 HTTP 连接器",
    "Enable HTTPS connector": "启用 HTTPS 连接器",
    "HTTPS connector port": "HTTPS 连接器端口",
    "TLS configuration": "TLS 配置",
    "Configure the certificate chain and private key on every kkRepo node, then restart. For a PEM configuration named registry, set spring.ssl.bundle.pem.registry.keystore.certificate and spring.ssl.bundle.pem.registry.keystore.private-key to the certificate and key file paths, then enter registry here. Leave this field empty only when KKREPO_TLS_DEFAULT_BUNDLE (or server.ssl.bundle) names a configured bundle. Certificates are configured on the server, not uploaded in this form.": "在每个 kkRepo 节点上配置证书链和私钥，然后重启。例如，将 spring.ssl.bundle.pem.registry.keystore.certificate 和 spring.ssl.bundle.pem.registry.keystore.private-key 分别设置为证书和私钥文件路径，再在此输入 registry。只有 KKREPO_TLS_DEFAULT_BUNDLE（或 server.ssl.bundle）已指向配置好的证书时，才可留空使用默认值。证书在服务端配置，不在此表单上传。",
    "Optional shared external registry URL for both connectors, including a reverse-proxy address. Used in displayed URLs, copied Docker commands, and upload Location responses. It must be reachable by clients using either connector. HTTP and HTTPS can both listen on different ports. When empty, responses follow the request address; displayed URLs prefer HTTPS when enabled.": "两个连接器共用的可选外部 Registry 地址，也可填写反向代理地址。用于界面展示、复制 Docker 命令和上传响应的 Location。使用任一连接器的客户端都必须能访问此地址。HTTP 和 HTTPS 可在不同端口同时监听。留空时，响应使用实际请求地址，界面展示优先使用已启用的 HTTPS。",
    "TLS configuration not found:": "未找到 TLS 配置：",
    "No default TLS configuration is set. Select a configured name here or set the deployment default.": "尚未设置默认 TLS 配置。请选择已配置的名称，或先在部署中设置默认值。",
    "Default TLS configuration": "默认 TLS 配置",
    "Node": "节点",
    "Configure server certificates in deployment settings. HTTP and HTTPS use different ports.": "在部署配置中设置服务端证书。HTTP 和 HTTPS 使用不同端口。",
    "Configure a default inbound TLS bundle before enabling HTTPS": "启用 HTTPS 前，请配置默认的入站 TLS 证书。",
    "Connector port": "连接器端口",
    "Connector port (optional)": "连接器端口（可选）",
    "Public URL": "公网 URL",
    "Remote bearer token": "远端 Bearer token",
    "Clear saved bearer token": "清除已保存的 Bearer token",
    "Cargo settings": "Cargo 设置",
    "Conan 2 settings": "Conan 2 设置",
    "Conan 2 status": "Conan 2 状态",
    "Repository contents and upload sessions. Refresh reloads these statistics.": "仓库内容与上传会话统计，点击刷新可重新获取。",
    "Manifest entry limit": "Manifest 条目数上限",
    "Manifest size limit (bytes)": "Manifest 字节数上限",
    "Maximum entries in a manifest.": "Manifest 清单的条目数上限。",
    "Maximum manifest text size in bytes, not the package archive size.": "Manifest 清单文本的字节数上限，不是压缩包体积。",
    "Current findings": "当前漏洞结果",
    "Only findings from scans applicable to current artifact content. Uncheck to include historical findings.": "仅显示适用于当前制品内容的扫描结果，取消勾选可包含历史漏洞结果。",
    "Hide waived": "隐藏已豁免",
    "Hide findings whose affected artifacts are all covered by active waivers.": "隐藏所有受影响制品均已被有效豁免覆盖的漏洞结果。",
    "Group by package": "按软件包分组",
    "Group findings by vulnerable package and installed version.": "按存在漏洞的软件包及其安装版本对漏洞结果分组。",
    "Group by artifact": "按制品分组",
    "Group findings by artifact, then by artifact version, or by package when package grouping is also on.": "按制品分组，再按制品版本分组；同时启用软件包分组时改为按软件包分组。",
    "Current source": "当前生效来源",
    "Source after saving": "保存后生效来源",
    "Server default": "服务端默认配置",
    "Repository override": "当前仓库配置",
    "Clear this field to inherit the server default; its value reappears when you leave the field.": "清空此项即可恢复继承服务端默认配置，离开输入框时会回显默认值。",
    "Saving applies to subsequent manifest validations without a restart.": "保存后无需重启，后续 Manifest 校验使用新设置。",
    "Effective Conan limits unavailable. Reload the page to retry; saved overrides are unchanged.": "暂时无法读取 Conan 生效限制。请刷新页面重试，已保存的仓库配置保持不变。",
    "Inherit server default": "继承服务端默认值",
    "Controls the Cargo registry `auth-required` client hint. Repository access is still decided by anonymous settings and security privileges.": "控制 Cargo registry `auth-required` 客户端提示。仓库访问仍由匿名访问设置和安全权限决定。",
    "Authentication requirements": "认证要求",
    "Writable repository": "可写仓库",
    "Put a Docker hosted repository first, then select it here to enable pushes.": "将 Docker 托管仓库排在首位，然后在此选择该仓库以启用推送。",
    "Group members": "组成员",
    "Available": "可用",
    "Selected": "已选",
    "Granted": "已授予",
    "Given": "已赋予",
    "Contained": "已包含",
    "drag to reorder · priority top → bottom": "拖拽排序 · 优先级从上到下",
    "Move members": "移动成员",
    "Move user roles": "移动用户角色",
    "Move privileges": "移动权限",
    "Move roles": "移动角色",
    "Add all": "全部添加",
    "Add selected": "添加所选",
    "Remove selected": "移除所选",
    "Remove all": "全部移除",
    "Filter by name…": "按名称过滤…",
    "Filter roles...": "过滤角色...",
    "Filter privileges...": "过滤权限...",
    "Filter": "过滤",
    "Source": "来源",
    "All sources": "全部来源",
    "Online": "在线",
    "Online - Remote Blocked": "在线，已阻止回源",
    "Online - Remote Auto Blocked": "在线，已自动阻止回源",
    "Offline": "离线",
    "Status": "状态",
    "URL": "URL",
    "Actions": "操作",
    "Recipe": "配方",
    "Format": "格式",
    "Write policy": "写入策略",
    "Allow redeploy": "允许重复部署",
    "Disable redeploy": "禁止重复部署",
    "Read-only": "只读",
    "Version policy": "版本策略",
    "Release": "Release",
    "Snapshot": "Snapshot",
    "Mixed": "Mixed",
    "Layout policy": "布局策略",
    "Strict": "严格",
    "Permissive": "宽松",
    "Remote URL": "远端 URL",
    "Upstream authentication": "上游认证方式",
    "NTLM domain": "NTLM 域",
    "NTLM workstation (optional)": "NTLM 工作站（可选）",
    "Remote username": "远端用户名",
    "Remote password": "远端密码",
    "Content max age (min)": "内容最大缓存时间（分钟）",
    "How long cached artifact files (such as JARs and tarballs) stay fresh before checking upstream on request. 1440 minutes = 24 hours. Where supported, 0 makes the cache immediately stale and -1 skips age-based checks.": "缓存的制品文件（如 JAR 和 tarball）可视为最新的时长。到期后，下次请求时检查上游。1440 分钟 = 24 小时。在支持的仓库格式中，0 表示缓存立即过期，-1 表示跳过基于缓存时长的检查。",
    "Metadata max age (min)": "元数据最大缓存时间（分钟）",
    "How long cached metadata (such as package indexes and version lists) stays fresh before checking upstream on request. 1440 minutes = 24 hours. Where supported, 0 makes the cache immediately stale and -1 skips age-based checks.": "缓存的元数据（如包索引和版本列表）可视为最新的时长。到期后，下次请求时检查上游。1440 分钟 = 24 小时。在支持的仓库格式中，0 表示缓存立即过期，-1 表示跳过基于缓存时长的检查。",
    "Auto-block remote": "自动阻断远端",
    "Block outbound connections": "阻断回源",
    "Stop contacting the remote repository and serve only eligible cached content.": "停止向远端仓库发起请求，仅提供符合策略的本地缓存。",
    "Clear saved password": "清除已保存密码",
    "Outbound network proxy": "出站网络代理",
    "Proxy Settings": "代理设置",
    "Proxy mode": "代理模式",
    "Use system settings": "使用系统配置",
    "Use repository settings": "使用仓库配置",
    "Direct connection": "直接连接",
    "Not configured": "未配置",
    "Configure the network proxy used to reach repository upstreams.": "统一配置代理仓库访问上游时使用的网络出口。",
    "System proxy defaults": "系统默认代理",
    "Enable system proxy": "启用系统代理",
    "Applies to repositories that use system settings.": "仅影响选择使用系统配置的仓库。",
    "System proxy settings": "系统代理设置",
    "Proxy requires authentication": "代理需要认证",
    "Bypass hosts": "直连例外域名",
    "Matching hosts connect directly. Use *.example.com for subdomains.": "命中的主机直连。使用 *.example.com 匹配子域名。",
    "Repository usage": "仓库使用情况",
    "View repository proxies": "查看仓库代理",
    "Switch in bulk": "批量切换",
    "Repository proxies": "仓库代理",
    "All proxy modes": "全部代理模式",
    "Filter by proxy mode": "按代理模式筛选",
    "Upstream route": "上游访问线路",
    "Edit proxy": "编辑代理",
    "Save proxy": "保存代理",
    "Switch repositories to system settings": "批量切换为使用系统配置",
    "Select eligible direct repositories": "勾选可切换的直连仓库",
    "Current route": "当前线路",
    "After switching": "切换后线路",
    "Preview changes": "预览变更",
    "Confirm switch": "确认切换",
    "Saved repository proxy settings are kept for later use.": "仓库原有的专用代理配置会保留。",
    "Test upstream": "测试上游",
    "Tests the current form settings against the selected upstream.": "使用当前表单配置探测所选上游。",
    "Start test": "开始测试",
    "System proxy disabled": "系统代理已停用",
    "Bypass host": "命中直连例外",
    "Remove bypass host": "移除直连例外域名",
    "Loading proxy settings…": "正在加载代理设置…",
    "Proxy settings saved.": "代理设置已保存。",
    "No proxy repositories found.": "此模式下没有代理仓库。",
    "This repository requires a direct connection.": "当前重定向规则要求该仓库直连。",
    "Repository proxy saved.": "仓库代理已保存。",
    "Repositories now use system proxy settings.": "所选仓库已切换为使用系统配置。",
    "Testing connection…": "正在测试连接…",
    "Proxy authentication failed": "代理认证失败",
    "Upstream authentication required": "上游要求认证",
    "Reached upstream": "已到达上游",
    "Proxy connection failed": "代理连接失败",
    "Connection timed out": "连接超时",
    "Connection failed": "连接失败",
    "Via proxy": "通过代理",
    "Route upstream fetches for this proxy repository through an HTTP or SOCKS proxy (e.g. a corporate Clash on the LAN). Useful when the remote registry (hub.docker.com, pypi.org, ...) is unreachable from the server.": "通过 HTTP 或 SOCKS 代理转发此 proxy 仓库的上游拉取（例如局域网内的企业 Clash）。当远端仓库（hub.docker.com、pypi.org 等）在服务器上无法直接访问时非常有用。",
    "Proxy type": "代理类型",
    "Direct (no proxy)": "直连（不使用代理）",
    "Proxy host": "代理主机",
    "Proxy port": "代理端口",
    "Proxy username": "代理用户名",
    "Proxy password": "代理密码",
    "Clear saved proxy password": "清除已保存的代理密码",
    "Saved proxy password unchanged": "代理密码保持不变",
    "Strict content type validation": "严格校验内容类型",
    "Raw settings": "Raw 设置",
    "Content disposition": "内容展示方式",
    "Attachment": "附件下载",
    "Inline": "浏览器内展示",
    "Choose Inline to display HTML pages in the browser. Only use it for trusted content.": "选择浏览器内展示以打开 HTML 页面。仅对可信内容启用。",
    "Cancel": "取消",
    "Close": "关闭",
    "Check": "检查",
    "edit": "编辑",
    "delete": "删除",
    "view": "查看",
    "Security": "安全",
    "Users": "用户",
    "Manage local and external security users": "管理本地和外部安全用户",
    "Create user": "创建用户",
    "Save user": "保存用户",
    "User ID": "用户 ID",
    "First name": "名",
    "Last name": "姓",
    "Email": "邮箱",
    "Password": "密码",
    "Roles": "角色",
    "Role ID": "角色 ID",
    "Description": "描述",
    "Manage role privileges and inherited roles": "管理角色权限和继承角色",
    "Create role": "创建角色",
    "Save role": "保存角色",
    "Privileges": "权限",
    "Manage Nexus-compatible wildcard and repository privileges": "管理 Nexus 兼容通配符和仓库权限",
    "Create privilege": "创建权限",
    "Save privilege": "保存权限",
    "Privilege ID": "权限 ID",
    "Permission": "权限",
    "Properties JSON": "属性 JSON",
    "Realms": "认证源",
    "Manage local, LDAP and OIDC authentication priority": "管理本地、LDAP 和 OIDC 认证优先级",
    "Higher realms take priority when they support the same sign-in method.": "支持相同登录方式时，排在前面的认证源优先。",
    "Authentication order": "认证顺序",
    "{1} enabled": "已启用 {1} 个",
    "Disabled realms": "已停用的认证源",
    "Local account · Password": "本地账号 · 密码登录",
    "LDAP · Directory password": "LDAP · 目录密码登录",
    "OpenID Connect · Single sign-on": "OpenID Connect · 单点登录",
    "Use for sign-in": "参与认证",
    "Always enabled": "始终启用",
    "No changes": "暂无更改",
    "Save to apply changes.": "保存后更改才会生效。",
    "Discard changes": "放弃更改",
    "Save changes": "保存更改",
    "Changes discarded": "已放弃更改",
    "Saving…": "正在保存…",
    "Save realm order": "保存 Realm 顺序",
    "Local realm is required.": "Local Realm 必须启用。",
    "Enabled": "启用",
    "Priority": "优先级",
    "Realm": "认证源",
    "LDAP": "LDAP",
    "Manage LDAP connection, user mapping, and group roles": "管理 LDAP 连接、用户映射和组角色",
    "Realm settings": "Realm 设置",
    "Enable the realm and control its place in the authentication order.": "启用 Realm 并控制其在认证顺序中的位置。",
    "System managed": "系统管理",
    "Source LDAP, system managed": "来源 LDAP，由系统管理",
    "Source OIDC, system managed": "来源 OIDC，由系统管理",
    "Server connection": "服务器连接",
    "Use a complete URL, or configure the protocol, host, port, and search base separately.": "使用完整 URL，或分别配置协议、主机、端口和搜索基准。",
    "Bind account": "绑定账户",
    "Leave blank to keep existing": "留空以保留现有值",
    "User mapping": "用户映射",
    "Group mapping": "组映射",
    "Advanced settings": "高级设置",
    "Protocol": "协议",
    "Host": "主机",
    "Port": "端口",
    "Use trust store": "使用 trust store",
    "Search base": "搜索基准",
    "Auth scheme": "认证方案",
    "Auth realm": "认证 Realm",
    "Auth username": "认证用户名",
    "Auth password": "认证密码",
    "Connection timeout": "连接超时",
    "Retry delay": "重试延迟",
    "Max incidents": "最大异常次数",
    "User base DN": "用户 Base DN",
    "User subtree": "用户子树",
    "User object class": "用户对象类",
    "User filter": "用户过滤器",
    "User ID attribute": "用户 ID 属性",
    "Real name attribute": "真实姓名属性",
    "MemberOf attribute": "MemberOf 属性",
    "Email attribute": "邮箱属性",
    "Password attribute": "密码属性",
    "Groups as roles": "组作为角色",
    "Group type": "组类型",
    "Group base DN": "组 Base DN",
    "Group subtree": "组子树",
    "Group ID attribute": "组 ID 属性",
    "Group member attribute": "组成员属性",
    "Group member format": "组成员格式",
    "Group object class": "组对象类",
    "Attributes JSON": "属性 JSON",
    "Save LDAP settings": "保存 LDAP 设置",
    "Configuration JSON": "配置 JSON",
    "Form and valid JSON changes sync automatically. Existing secrets are masked.": "表单与有效 JSON 会自动双向同步；现有密钥将脱敏显示。",
    "Synced": "已同步",
    "Waiting for valid JSON": "等待有效 JSON",
    "LDAP configuration JSON": "LDAP 配置 JSON",
    "OIDC": "OIDC",
    "Manage OIDC issuer, token validation, and claim mapping": "管理 OIDC Issuer、Token 校验和声明映射",
    "Provider settings": "提供方设置",
    "Configure the issuer and keys used to validate identity tokens.": "配置用于校验身份令牌的 Issuer 和密钥。",
    "Client configuration": "客户端配置",
    "Claim mapping": "Claim 映射",
    "Issuer": "Issuer",
    "JWKS URI": "JWKS URI",
    "Audience": "Audience",
    "Client ID": "Client ID",
    "Client secret": "Client Secret",
    "Scopes": "Scopes",
    "Authorization endpoint": "授权端点",
    "Token endpoint": "Token 端点",
    "Redirect URI": "回调 URI",
    "User ID claim": "用户 ID Claim",
    "First name claim": "名 Claim",
    "Last name claim": "姓 Claim",
    "Email claim": "邮箱 Claim",
    "Groups claim": "组 Claim",
    "Roles claim": "角色 Claim",
    "Clock skew seconds": "时钟偏移秒数",
    "JWKS cache seconds": "JWKS 缓存秒数",
    "OIDC configuration JSON": "OIDC 配置 JSON",
    "Save OIDC settings": "保存 OIDC 设置",
    "Anonymous": "匿名",
    "Unauthenticated requests use this account’s repository read permissions.": "未登录请求使用此账号的仓库读取权限。",
    "Turning off anonymous reads keeps the account settings below.": "关闭匿名读取后，下方的账号配置会保留。",
    "Allowed IPs and CIDRs": "允许的 IP 地址和 CIDR 网段",
    "This restriction applies only to the anonymous account. Its existing permissions still apply.": "仅限制匿名账号的访问来源，账号原有权限仍然生效。",
    "Enter one IPv4 or IPv6 address or CIDR per line. Leave blank to allow all sources.": "每行填写一个 IPv4、IPv6 地址或 CIDR 网段。留空表示允许所有来源。",
    "Remove all source restrictions?": "移除所有来源限制？",
    "When anonymous access is enabled, this account will be available from any IP address.": "开启匿名访问后，任何 IP 地址都可以使用此账号。",
    "This change applies to all repositories.": "此变更对所有仓库生效。",
    "Anonymous identity": "匿名身份",
    "Identifies anonymous requests. Permissions come from the local account.": "用于标识匿名请求。访问权限来自本地账号。",
    "Use an active local account.": "使用已启用的本地账号。",
    "Retry": "重试",
    "Local Authenticating Realm": "本地认证 Realm",
    "Local Authorizing Realm": "本地授权 Realm",
    "LDAP Realm": "LDAP Realm",
    "OIDC Realm": "OIDC Realm",
    "Invalid anonymous settings": "匿名访问配置无效",
    "Anonymous Access": "匿名访问",
    "Configure the anonymous user used for unauthenticated repository reads": "配置用于未认证仓库读取的匿名用户",
    "User source": "用户来源",
    "Anonymous users always use the built-in Local source.": "匿名用户始终使用内置 Local 来源。",
    "Realm name": "Realm 名称",
    "Save anonymous access": "保存匿名访问",
    "API Keys": "API Key",
    "Manage API key ownership and domains": "管理 API Key 所有者和域",
    "Create API key": "创建 API Key",
    "Domain": "域",
    "Owner source": "所有者来源",
    "Owner user ID": "所有者用户 ID",
    "Display name": "显示名称",
    "Generate": "生成",
    "Current API keys": "当前 API Key",
    "Generated token": "已生成 Token",
    "Shown once after generate or reset.": "仅在生成或重置后显示一次。",
    "Copy": "复制",
    "Copied": "已复制",
    "Reset": "重置",
    "Updated": "更新时间",
    "Owner": "所有者",
    "Scopes": "Scopes",
    "Audit Log": "审计日志",
    "Search management mutations recorded in MySQL": "搜索 MySQL 中记录的管理变更操作",
    "Search actor, path, permission, details": "搜索操作者、路径、权限、详情",
    "Actor": "操作者",
    "Outcome": "结果",
    "All": "全部",
    "From": "开始",
    "To": "结束",
    "Search": "搜索",
    "Time": "时间",
    "Remote": "远端",
    "Method": "方法",
    "Details": "详情",
    "Rows": "行数",
    "Migration": "迁移",
    "Target blob store": "目标 Blob 存储",
    "Configured": "已配置",
    "Create this store first. kkRepo uses its settings for every blob store migrated from Nexus.": "请先创建此存储。迁移时，kkRepo 会以它的配置为模板，为 Nexus 中的各个 Blob 存储创建同名存储。",
    "Create a blob store named 'default' in Repository > Blob Stores before migrating. kkRepo uses its settings for every blob store migrated from Nexus.": "请先在「仓库 > Blob 存储」中创建名为 'default' 的存储。迁移时，kkRepo 会以它的配置为模板，为 Nexus 中的各个 Blob 存储创建同名存储。",
    "Nexus Metadata": "Nexus 元数据",
    "Migrate Nexus users, roles, permissions, blob stores, and repository definitions": "迁移 Nexus 用户、角色、权限、Blob 存储和仓库定义",
    "Source URL": "源 URL",
    "Source username": "源用户名",
    "Source password": "源密码",
    "Run preflight": "运行预检",
    "Run migration": "运行迁移",
    "Nexus Repository Data": "Nexus 仓库数据",
    "Discover and migrate hosted repository assets from Nexus": "发现并迁移 Nexus hosted 仓库资产",
    "Page size": "分页大小",
    "Concurrency": "并发数",
    "Metadata since": "元数据起始时间",
    "Validate asset size": "校验资产大小",
    "Compare downloaded file sizes with the sizes recorded by the source. Yum maven-metadata.xml is always checked against the recorded size and SHA-256 when available. Hosted Yum repositories also check and repair bare checksum files. Proxy backups keep the source bytes.": "将下载文件的大小与源端记录的大小进行比较。只要源端有记录，Yum maven-metadata.xml 始终会校验大小和 SHA-256。Yum hosted 仓库还会检查并修复仅含摘要的校验和文件。Proxy 备份保留源端字节。",
    "Optional proxy repositories": "可选 Proxy 仓库",
    "Sync metadata": "同步元数据",
    "Continue metadata": "继续元数据",
    "Sync packages": "同步包",
    "Retry failed": "重试失败项",
    "Refresh jobs": "刷新任务",
    "System": "系统",
    "UI Settings": "界面设置",
    "Configure the default UI language and theme shared by all replicas": "配置所有副本共享的默认界面语言和主题",
    "Default language": "默认语言",
    "Default theme": "默认主题",
    "Default": "默认",
    "Follow browser": "跟随浏览器",
    "Chinese": "中文",
    "English": "英文",
    "Save UI settings": "保存界面设置",
    "These preferences are stored in the database and apply to the administration, browse, and sign-in UI on every replica. The current kkRepo design is provided as the default CSS theme template.": "这些设置存储在数据库中，对所有副本的管理、浏览和登录界面均生效。当前 kkRepo 设计作为默认 CSS 主题模板提供。",
    "Theme preview is active. Save UI settings to make it the default.": "正在预览所选主题。保存界面设置后，它才会成为默认主题。",
    "Welcome": "欢迎",
    "Enterprise-grade artifact management for modern software delivery": "面向现代软件交付的企业级制品管理",
    "Initial administrator setup": "初始管理员设置",
    "Administrator": "管理员",
    "Confirm password": "确认密码",
    "Allow anonymous repository reads": "允许匿名读取仓库",
    "Users can browse and download readable repository content without signing in. You can change this later in Administration > Security > Anonymous Access.": "用户无需登录即可浏览和下载有读取权限的仓库内容。之后可在“管理后台 > 安全 > 匿名访问”中调整。",
    "Create administrator": "创建管理员",
    "Browse assets and components": "浏览资产和组件",
    "Copy": "复制",
    "Search for components by attribute": "按属性搜索组件",
    "Keyword": "关键字",
    "Add criterion": "添加条件",
    "Group ID": "组 ID",
    "Artifact ID": "构件 ID",
    "Show more": "显示更多",
    "Docker images can only be searched by keyword.": "Docker 镜像只能按关键字搜索。",
    "Any": "任意",
    "Only showing the first 20 of": "仅显示前 20 条，共",
    "results": "条结果",
    "Group": "组",
    "Version": "版本",
    "Upload": "上传",
    "Upload content to the repository": "上传内容到仓库",
    "Directory": "目录",
    "Filename": "文件名",
    "Add asset": "添加文件",
    "Remove": "移除",
    "My Token": "我的 Token",
    "API keys for package clients": "包客户端使用的 API Key",
    "NpmToken": "NpmToken",
    "RubyGemsApiKey": "RubyGemsApiKey",
    "GenericToken": "GenericToken",
    "npm token": "npm token",
    "Sign in": "登录",
    "Sign out": "退出登录",
    "Current user": "当前用户",
    "My Token": "我的 Token",
    "Sign-in method": "登录方式",
    "Local / LDAP": "本地 / LDAP",
    "Local": "本地",
    "Sign in with SSO": "使用 SSO 登录",
    "Username": "用户名",
    "Disabled": "禁用",
    "Yes": "是",
    "No": "否",
    "Loading": "加载中",
    "Loading...": "加载中...",
    "Loading…": "加载中…",
    "Searching...": "搜索中...",
    "Failed": "失败",
    "Healthy": "健康",
    "Checking": "检查中",
    "Not saved": "未保存",
    "Read/write check passed.": "读写检查通过。",
    "Persist configuration before checking.": "请先保存配置后再检查。",
    "No repositories yet. Create your first one.": "还没有仓库，请创建第一个仓库。",
    "No blob stores": "没有 Blob 存储",
    "No Docker connector ports configured.": "未配置 Docker 连接器端口。",
    "No users.": "没有用户。",
    "No roles.": "没有角色。",
    "No privileges.": "没有权限。",
    "No API keys.": "没有 API Key。",
    "No audit records.": "没有审计记录。",
    "No matches": "没有匹配项",
    "No available roles": "没有可用角色",
    "No roles granted": "没有已授予角色",
    "No available privileges": "没有可用权限",
    "No privileges given": "没有已赋予权限",
    "No contained roles": "没有已包含角色",
    "No eligible members": "没有符合条件的成员",
    "No source blob stores were reported; the default target blob store will be used.": "源端未报告 Blob 存储；将使用默认目标 Blob 存储。",
    "No supported repositories were found in the source inventory.": "源清单中没有支持的仓库。",
    "No repository jobs.": "没有仓库任务。",
    "No repository data migration jobs.": "没有仓库数据迁移任务。",
    "No repository data migration job selected.": "未选择仓库数据迁移任务。",
    "No supported hosted repository selected.": "未选择支持的 hosted 仓库。",
    "Sign in required.": "需要登录。",
    "No components found.": "未找到组件。",
    "Select a component or file in the tree to view details.": "选择树中的组件或文件查看详情。",
    "No component coordinates for this path.": "此路径没有组件坐标。",
    "Loading repositories...": "正在加载仓库...",
    "Loading upload repositories...": "正在加载可上传仓库...",
    "No supported hosted repository selected.": "未选择支持的 hosted 仓库。",
    "Active ports": "活跃端口",
    "Active uploads": "活跃上传",
    "Max uploads": "最大上传数",
    "Active downloads": "活跃下载",
    "Max downloads": "最大下载数",
    "Runtime errors": "运行时错误",
    "Last refreshed": "上次刷新",
    "Sequence": "序列",
    "Unlimited": "无限制",
    "Repository metadata sync started.": "仓库元数据同步已启动。",
    "Metadata worker triggered": "元数据 worker 已触发",
    "Package sync triggered": "包同步已触发",
    "Failed package retry triggered": "失败包重试已触发",
    "Running preflight...": "正在运行预检...",
    "Preflight finished.": "预检完成。",
    "Running migration...": "正在运行迁移...",
    "Migration finished.": "迁移完成。",
    "Blob store check completed.": "Blob 存储检查完成。",
    "Blob store created.": "Blob 存储已创建。",
    "Blob store updated.": "Blob 存储已更新。",
    "Blob store is still used by a repository": "Blob 存储仍被仓库使用",
    "Blob store still has registered blobs, including pending deletions": "Blob 存储仍有已登记的 Blob，包括待删除的 Blob",
    "Blob store still has upload sessions": "Blob 存储仍有上传会话",
    "Blob store is still referenced and cannot be deleted": "Blob 存储仍被引用，无法删除",
    "Blob store not found": "Blob 存储不存在",
    "Repository created.": "仓库已创建。",
    "Repository updated.": "仓库已更新。",
    "Repository deleted.": "仓库已删除。",
    "User saved.": "用户已保存。",
    "User deleted.": "用户已删除。",
    "Role saved.": "角色已保存。",
    "Role deleted.": "角色已删除。",
    "Privilege saved.": "权限已保存。",
    "Privilege deleted.": "权限已删除。",
    "Realms saved.": "Realm 已保存。",
    "LDAP settings saved.": "LDAP 设置已保存。",
    "OIDC settings saved.": "OIDC 设置已保存。",
    "Anonymous access saved.": "匿名访问已保存。",
    "API key deleted.": "API Key 已删除。",
    "API key imported.": "API Key 已导入。",
    "Docker connectors refreshed.": "Docker 连接器已刷新。",
    "Docker cache clear failed.": "Docker 缓存清理失败。",
    "Docker connector refresh failed.": "Docker 连接器刷新失败。",
    "Docker operations request failed.": "Docker 操作请求失败。",
    "Docker operations request failed": "Docker 操作请求失败",
    "UI settings saved.": "界面设置已保存。",
    "Session check failed": "Session 检查失败",
    "Save failed": "保存失败",
    "Create failed": "创建失败",
    "Delete failed": "删除失败",
    "Check failed": "检查失败",
    "Preflight failed": "预检失败",
    "Migration failed": "迁移失败",
    "Metadata sync failed": "元数据同步失败",
    "Worker trigger failed": "Worker 触发失败",
    "Load jobs failed": "任务加载失败",
    "Load status failed": "状态加载失败",
    "Failed to load recipes": "加载配方失败",
    "Failed to load repositories": "加载仓库失败",
    "Failed to load blob stores": "加载 Blob 存储失败",
    "Failed to load users": "加载用户失败",
    "Failed to load roles": "加载角色失败",
    "Failed to load privileges": "加载权限失败",
    "Failed to load realms": "加载 Realm 失败",
    "Failed to load LDAP settings": "加载 LDAP 设置失败",
    "Failed to load OIDC settings": "加载 OIDC 设置失败",
    "Failed to load anonymous settings": "加载匿名设置失败",
    "Failed to load API keys": "加载 API Key 失败",
    "Failed to load audit log": "加载审计日志失败",
    "Failed to refresh realms": "刷新 Realm 失败",
    "Failed to load session": "加载 Session 失败",
    "Failed to load administrator bootstrap status": "加载管理员初始化状态失败",
    "Failed to load permissions": "加载权限失败",
    "Failed to load upload repositories": "加载可上传仓库失败",
    "Failed to load upload specs": "加载上传规格失败",
    "Failed to generate API key": "生成 API Key 失败",
    "Failed to reset API key": "重置 API Key 失败",
    "Failed to delete API key": "删除 API Key 失败",
    "Search failed": "搜索失败",
    "Upload failed": "上传失败",
    "Delete this API key?": "删除这个 API Key？",
    "Invalid username or password.": "用户名或密码无效。",
    "Username and password are required.": "用户名和密码为必填项。",
    "Sign in failed": "登录失败",
    "Authentication required.": "需要认证。",
    "Pick a recipe before saving.": "保存前请选择配方。",
    "Name already exists.": "名称已存在。",
    "Blob store name already exists.": "Blob 存储名称已存在。",
    "Blob store no longer exists. Refresh and try again.": "Blob 存储已不存在，请刷新后重试。",
    "Blob store is fixed after repository creation.": "仓库创建后 Blob 存储不可修改。",
    "Invalid JSON": "JSON 无效",
    "JSON must be an object": "JSON 必须是对象",
    "User ID is required.": "用户 ID 为必填项。",
    "Role ID is required.": "角色 ID 为必填项。",
    "Privilege ID is required.": "权限 ID 为必填项。",
    "Owner user ID is required.": "所有者用户 ID 为必填项。",
    "LDAP is enabled but URL or Host is required.": "启用 LDAP 时必须填写 URL 或 Host。",
    "LDAP URL or host is required when LDAP is enabled.": "启用 LDAP 时必须填写 LDAP URL 或主机。",
    "OIDC is enabled but required fields are missing": "OIDC 已启用，但缺少必填字段",
    "Password reset required": "需要重置密码",
    "Password hash": "密码哈希",
    "Password resets": "密码重置",
    "Content selectors": "内容选择器",
    "Proxy remotes": "Proxy 远端",
    "Manual actions": "手动操作",
    "Package progress": "包进度",
    "Migration result": "迁移结果",
    "Preflight result": "预检结果",
    "Latest repository data migration": "最近一次仓库数据迁移",
    "Ready for package sync": "可同步包",
    "Verifying": "正在校验",
    "Completed": "已完成",
    "Completed with failures": "已完成但有失败项",
    "Pending": "待处理",
    "Migrated": "已迁移",
    "Discovered": "已发现",
    "Missing": "缺失",
    "Error": "错误",
    "Message": "消息",
    "Phase": "阶段",
    "Progress": "进度",
    "Cursor": "游标",
    "Total": "总数",
    "Failed": "失败",
    "Idle": "空闲",
    "ACTIVE": "ACTIVE",
    "DISABLED": "DISABLED",
    "SUCCESS": "SUCCESS",
    "FAILURE": "FAILURE",
    "File": "文件",
    "AWS S3 SDK": "AWS S3 SDK",
    "Credentials": "凭据",
    "Default AWS credentials": "AWS 默认凭据",
    "Static access key / secret key": "静态访问密钥对",
    "ECS RAM role": "ECS 实例 RAM 角色",
    "OIDC role ARN (RRSA)": "OIDC 角色 ARN（RRSA）",
    "Default AWS credentials can use EC2, EKS Pod Identity or IRSA. OSS roles use ECS or ACK RRSA. These options clear saved keys.": "AWS 默认凭据可使用 EC2 实例角色、EKS Pod Identity 或 IRSA。OSS 角色使用 ECS 实例身份或 ACK RRSA。选择这些方式会清除已保存的密钥。",
    "OSS Native SDK": "OSS Native SDK",
    // Templates of the dynamic patterns below ({1}, {2}… are captured groups).
    "Token lifetime: {1}s. Timestamp tolerance: {2}s.": "令牌有效期：{1} 秒。时间戳容差：{2} 秒。",
    "Page {1}": "第 {1} 页",
    "Keys {1}–{2}": "密钥 {1}–{2}",
    "Rotate {1}. The publish ID and enabled state are preserved. Existing signed-login tokens will be revoked.": "轮换 {1} 的公钥。发布 ID 和启用状态保持不变，原签名登录令牌将被撤销。",
    "All {1} repositories": "全部 {1} 仓库",
    "Delete content selector \"{1}\"?": "删除内容选择器“{1}”？",
    "Page {1} / {2}": "第 {1} 页 / 共 {2} 页",
    "{1}-{2} of {3}": "{1}-{2} / 共 {3}",
    "{1} sort ascending": "{1}排序：升序",
    "{1} sort descending": "{1}排序：降序",
    "{1} sort none": "{1}排序：无排序",
    "Copy {1}": "复制 {1}",
    "Open {1} in Browse": "在浏览中打开 {1}",
    "Delete repository \"{1}\"?": "删除仓库“{1}”？",
    "Delete role \"{1}\"?": "删除角色“{1}”？",
    "Delete privilege \"{1}\"?": "删除权限“{1}”？",
    "Delete user \"{1}\"?": "删除用户“{1}”？",
    "Delete {1}?": "删除 {1}？",
    "Edit repository: {1}": "编辑仓库：{1}",
    "Edit blob store: {1}": "编辑 Blob 存储：{1}",
    "More actions for {1}": "更多操作：{1}",
    "Delete blob store \"{1}\"? This removes the configuration only. Storage files and buckets are not deleted.": "删除 Blob 存储“{1}”？只会删除配置，存储文件和存储桶不会删除。",
    "Deleting blob store {1}...": "正在删除 Blob 存储 {1}...",
    "Blob store {1} deleted.": "Blob 存储 {1} 已删除。",
    "Edit user: {1}": "编辑用户：{1}",
    "Edit role: {1}": "编辑角色：{1}",
    "Edit privilege: {1}": "编辑权限：{1}",
    "API key created: {1}": "API Key 已创建：{1}",
    "Docker cache cleared for {1}": "已清理 {1} 的 Docker 缓存",
    "Current language: {1}": "当前语言：{1}",
    "New version {1} available. View release.": "有新版本 {1} 可更新，查看发布页面。",
    "Updated: {1}": "更新于：{1}",
    "Delete failed: {1}": "删除失败：{1}",
    "{label}: {detail}": "{label}：{detail}"
  };

  const prefixTranslations = [
    "Session check failed",
    "Save failed",
    "Create failed",
    "Delete failed",
    "Check failed",
    "Preflight failed",
    "Migration failed",
    "Metadata sync failed",
    "Worker trigger failed",
    "Load jobs failed",
    "Load status failed",
    "Failed to load recipes",
    "Failed to load repositories",
    "Failed to load blob stores",
    "Failed to load users",
    "Failed to load roles",
    "Failed to load privileges",
    "Failed to load realms",
    "Failed to load LDAP settings",
    "Failed to load OIDC settings",
    "Failed to load anonymous settings",
    "Failed to load API keys",
    "Failed to load audit log",
    "Failed to refresh realms",
    "Failed to load session",
    "Failed to load administrator bootstrap status",
    "Failed to load permissions",
    "Failed to load upload repositories",
    "Failed to load upload specs",
    "Failed to generate API key",
    "Failed to reset API key",
    "Failed to delete API key",
    "Search failed",
    "Upload failed",
    "Invalid JSON",
    "Sign in failed",
    "OIDC is enabled but required fields are missing",
    "Docker repositories with cache cleared",
    "Last runtime error"
  ];

  // Dynamic strings, evaluated in order. Each language translates the "key" template; groups listed
  // in "translate" are themselves translated before insertion.
  const PATTERNS = [
    { re: /^Enter a whole number between 1 and (\d+)\.$/, key: "Enter a whole number between 1 and {1}." },
    { re: /^(\d+) enabled$/, key: "{1} enabled" },
    { re: /^Token lifetime: (\d+)s\. Timestamp tolerance: (\d+)s\.$/, key: "Token lifetime: {1}s. Timestamp tolerance: {2}s." },
    { re: /^Page (\d+)$/, key: "Page {1}" },
    { re: /^Keys (\d+)–(\d+)$/, key: "Keys {1}–{2}" },
    { re: /^Rotate (.+)\. The publish ID and enabled state are preserved\. Existing signed-login tokens will be revoked\.$/, key: "Rotate {1}. The publish ID and enabled state are preserved. Existing signed-login tokens will be revoked." },
    { re: /^All (.+) repositories$/, key: "All {1} repositories" },
    { re: /^Delete content selector "(.+)"\?$/, key: "Delete content selector \"{1}\"?" },
    { re: /^Page (\d+) \/ (\d+)$/, key: "Page {1} / {2}" },
    { re: /^(\d+)-(\d+) of (\d+)$/, key: "{1}-{2} of {3}" },
    { re: /^(.+) sort ascending$/, key: "{1} sort ascending", translate: [1] },
    { re: /^(.+) sort descending$/, key: "{1} sort descending", translate: [1] },
    { re: /^(.+) sort none$/, key: "{1} sort none", translate: [1] },
    { re: /^Copy (.+)$/, key: "Copy {1}" },
    { re: /^Open (.+) in Browse$/, key: "Open {1} in Browse" },
    { re: /^Delete repository "(.+)"\?$/, key: "Delete repository \"{1}\"?" },
    { re: /^Delete role "(.+)"\?$/, key: "Delete role \"{1}\"?" },
    { re: /^Delete privilege "(.+)"\?$/, key: "Delete privilege \"{1}\"?" },
    { re: /^Delete user "(.+)"\?$/, key: "Delete user \"{1}\"?" },
    { re: /^Delete (.+)\?$/, key: "Delete {1}?" },
    { re: /^Edit repository: (.+)$/, key: "Edit repository: {1}" },
    { re: /^Edit blob store: (.+)$/, key: "Edit blob store: {1}" },
    { re: /^More actions for (.+)$/, key: "More actions for {1}" },
    { re: /^Delete blob store "(.+)"\? This removes the configuration only\. Storage files and buckets are not deleted\.$/, key: "Delete blob store \"{1}\"? This removes the configuration only. Storage files and buckets are not deleted." },
    { re: /^Deleting blob store (.+)\.\.\.$/, key: "Deleting blob store {1}..." },
    { re: /^Blob store (.+) deleted\.$/, key: "Blob store {1} deleted." },
    { re: /^Edit user: (.+)$/, key: "Edit user: {1}" },
    { re: /^Edit role: (.+)$/, key: "Edit role: {1}" },
    { re: /^Edit privilege: (.+)$/, key: "Edit privilege: {1}" },
    { re: /^API key created: (.+)$/, key: "API key created: {1}" },
    { re: /^Docker cache cleared for (.+)$/, key: "Docker cache cleared for {1}" },
    { re: /^Current language: (.+)$/, key: "Current language: {1}", translate: [1] },
    { re: /^New version (v[^ ]+) available\. View release\.$/, key: "New version {1} available. View release." }
  ];

  const dictionaries = { "zh-CN": zh };
  const dictionaryLoads = {};

  function registerDictionary(language, dictionary) {
    if (!LANGUAGES.includes(language) || language === "en") return;
    if (!dictionary || typeof dictionary !== "object") return;
    dictionaries[language] = dictionary;
  }

  function ensureDictionary(language) {
    if (language === "en" || dictionaries[language]) return Promise.resolve();
    if (!dictionaryLoads[language]) {
      dictionaryLoads[language] = new Promise((resolve) => {
        const script = document.createElement("script");
        script.src = `${DICTIONARY_BASE}${encodeURIComponent(language)}.js?v=${DICTIONARY_VERSION}`;
        script.async = true;
        script.onload = () => resolve();
        script.onerror = () => {
          delete dictionaryLoads[language];
          resolve();
        };
        (document.head || document.documentElement).appendChild(script);
      });
    }
    return dictionaryLoads[language];
  }

  // Loads the active dictionary when needed, re-applies the page and, if it had to be fetched,
  // notifies "kkrepo:i18n-change" listeners again: text they composed from the first notification
  // (tooltips, dynamic labels) was built while translations still fell back to English.
  function refreshLanguage() {
    const language = currentLanguage;
    const needsLoad = language !== "en" && !dictionaries[language];
    return ensureDictionary(language).then(() => {
      if (language !== currentLanguage || language === "en") return;
      apply();
      if (needsLoad && dictionaries[language]) dispatchChange();
    });
  }

  function translating() {
    return currentLanguage !== "en" && Boolean(dictionaries[currentLanguage]);
  }

  function fill(template, values) {
    return template.replace(/\{(\w+)\}/g, (placeholder, name) =>
      Object.prototype.hasOwnProperty.call(values, name) ? String(values[name]) : placeholder);
  }

  function readCachedSettings() {
    try {
      const cached = JSON.parse(localStorage.getItem(STORAGE_KEY) || "{}");
      return normalizeSettings(cached);
    } catch {
      return normalizeSettings({});
    }
  }

  function normalizeSettings(value) {
    const defaultLanguage = normalizeDefaultLanguage(value?.defaultLanguage);
    const supportedDefaultThemes = normalizeSupportedDefaultThemes(value?.supportedDefaultThemes);
    const defaultTheme = normalizeDefaultTheme(value?.defaultTheme, supportedDefaultThemes);
    return {
      defaultLanguage,
      supportedDefaultLanguages: Array.isArray(value?.supportedDefaultLanguages)
        ? value.supportedDefaultLanguages
        : ["browser", ...LANGUAGES],
      defaultTheme,
      supportedDefaultThemes,
      updatedAt: value?.updatedAt || null
    };
  }

  function normalizeDefaultLanguage(value) {
    if (value === "zh" || value === "zh-cn" || value === "zh_CN" || value === "zh-CN") return "zh-CN";
    if (value === "en" || value === "en-US") return "en";
    if (value === "browser") return "browser";
    if (SUPPORTED_DEFAULT_LANGUAGES.has(value)) return value;
    const candidate = String(value || "").trim().replace("_", "-").toLowerCase();
    if (candidate === "pt") return "pt-BR";
    return LANGUAGES.find((language) => language.toLowerCase() === candidate) || DEFAULT_LANGUAGE;
  }

  function normalizeSupportedDefaultThemes(value) {
    const themes = Array.isArray(value)
      ? value.map((theme) => String(theme || "").trim().toLowerCase())
        .filter((theme) => THEME_ID_PATTERN.test(theme))
      : [];
    if (!themes.includes(DEFAULT_THEME)) themes.unshift(DEFAULT_THEME);
    return [...new Set(themes)];
  }

  function normalizeDefaultTheme(value, supportedThemes) {
    const normalized = String(value || "").trim().toLowerCase();
    return THEME_ID_PATTERN.test(normalized) && supportedThemes.includes(normalized)
      ? normalized
      : DEFAULT_THEME;
  }

  function resolveLanguage(defaultLanguage) {
    const mode = normalizeDefaultLanguage(defaultLanguage);
    if (mode !== "browser") return mode;
    const languages = navigator.languages && navigator.languages.length ? navigator.languages : [navigator.language];
    for (const preferred of languages) {
      const tag = String(preferred || "").toLowerCase();
      const exact = LANGUAGES.find((language) => language.toLowerCase() === tag);
      if (exact) return exact;
      const primary = tag.split("-")[0];
      if (primary === "zh") return "zh-CN";
      if (primary === "pt") return "pt-BR";
      const match = LANGUAGES.find((language) => language.toLowerCase() === primary);
      if (match) return match;
    }
    return "en";
  }

  function updateSettings(nextSettings, options = {}) {
    settings = normalizeSettings(nextSettings);
    localStorage.setItem(STORAGE_KEY, JSON.stringify(settings));
    window.kkrepoTheme?.applySettings(settings);
    const nextLanguage = resolveLanguage(settings.defaultLanguage);
    const changed = nextLanguage !== currentLanguage || options.force;
    currentLanguage = nextLanguage;
    if (changed) {
      apply();
      refreshLanguage();
    }
    dispatchChange();
    return settings;
  }

  async function loadSettings() {
    try {
      const response = await fetch("/internal/ui-settings", {
        headers: { Accept: "application/json" },
        cache: "no-store"
      });
      if (!response.ok) throw new Error(`HTTP ${response.status}`);
      return updateSettings(await response.json());
    } catch {
      dispatchChange();
      return settings;
    }
  }

  async function saveSettings(defaultLanguage, defaultTheme) {
    const normalizedLanguage = normalizeDefaultLanguage(defaultLanguage);
    const normalizedTheme = normalizeDefaultTheme(defaultTheme, settings.supportedDefaultThemes);
    const response = await fetch("/internal/ui-settings", {
      method: "PUT",
      headers: {
        Accept: "application/json",
        "Content-Type": "application/json"
      },
      body: JSON.stringify({
        defaultLanguage: normalizedLanguage,
        defaultTheme: normalizedTheme
      }),
      cache: "no-store"
    });
    if (!response.ok) {
      throw new Error(await responseMessage(response, `HTTP ${response.status}`));
    }
    return updateSettings(await response.json(), { force: true });
  }

  function saveDefaultLanguage(defaultLanguage) {
    return saveSettings(defaultLanguage, settings.defaultTheme);
  }

  function saveDefaultTheme(defaultTheme) {
    return saveSettings(settings.defaultLanguage, defaultTheme);
  }

  async function responseMessage(response, fallback) {
    try {
      const text = await response.text();
      if (!text) return fallback;
      const json = JSON.parse(text);
      return json.message || json.error || text;
    } catch {
      return fallback;
    }
  }

  function setDefaultLanguage(defaultLanguage) {
    return updateSettings({ ...settings, defaultLanguage }, { force: true });
  }

  function setDefaultTheme(defaultTheme) {
    return updateSettings({ ...settings, defaultTheme }, { force: true });
  }

  function translate(value) {
    if (!translating()) return String(value ?? "");
    return translateBody(normalizeBody(value));
  }

  function translateBody(body) {
    const dictionary = dictionaries[currentLanguage];
    if (!body || !dictionary) return body;
    if (body.startsWith("Updated: ") && dictionary["Updated: {1}"]) {
      return fill(dictionary["Updated: {1}"], { 1: body.slice(9) });
    }
    if (dictionary[body]) return dictionary[body];
    if (body.startsWith("Delete failed: Blob store ") && dictionary["Delete failed: {1}"]) {
      return fill(dictionary["Delete failed: {1}"], { 1: translateBody(body.slice("Delete failed: ".length)) });
    }
    let match = body.match(/^([^A-Za-z0-9\u4e00-\u9fff]+)\s+(.+)$/);
    if (match) {
      const translated = translateBody(match[2]);
      if (translated !== match[2]) return `${match[1]} ${translated}`;
    }
    for (const prefix of prefixTranslations) {
      if (body === prefix) return dictionary[prefix] || prefix;
      if (body.startsWith(`${prefix}: `)) {
        return fill(dictionary["{label}: {detail}"] || "{label}: {detail}", {
          label: dictionary[prefix] || prefix,
          detail: body.slice(prefix.length + 2)
        });
      }
    }
    for (const pattern of PATTERNS) {
      match = body.match(pattern.re);
      if (!match) continue;
      const template = dictionary[pattern.key];
      if (!template) return body;
      const values = {};
      match.slice(1).forEach((value, index) => {
        values[index + 1] = pattern.translate?.includes(index + 1) ? translateBody(value) : value;
      });
      return fill(template, values);
    }
    return body;
  }

  function normalizeBody(value) {
    return String(value ?? "").trim().replace(/\s+/g, " ");
  }

  function translateWithWhitespace(original) {
    const body = normalizeBody(original);
    if (!body) return original;
    const translated = translateBody(body);
    if (translated === body) return original;
    const leading = String(original).match(/^\s*/)?.[0] || "";
    const trailing = String(original).match(/\s*$/)?.[0] || "";
    return `${leading}${translated}${trailing}`;
  }

  function apply(root = document.body || document.documentElement) {
    if (!root) return;
    applying = true;
    try {
      document.documentElement.lang = translating() ? currentLanguage : "en";
      document.title = translating()
        ? translateBody(normalizeBody(originalTitle))
        : originalTitle;
      applyNode(root);
    } finally {
      applying = false;
    }
  }

  function applyNode(node) {
    if (!node) return;
    if (node.nodeType === Node.TEXT_NODE) {
      if (isI18nSkipped(node.parentElement)) return;
      applyTextNode(node);
      return;
    }
    if (node.nodeType !== Node.ELEMENT_NODE) return;
    if (isI18nSkipped(node)) return;
    applyAttributes(node);
    if (SKIP_TEXT_TAGS.has(node.tagName)) return;
    node.childNodes.forEach(applyNode);
  }

  function isI18nSkipped(element) {
    return Boolean(element?.closest?.("[data-i18n-skip]"));
  }

  function applyTextNode(node) {
    const original = textOriginals.get(node) || node.nodeValue;
    if (!textOriginals.has(node)) textOriginals.set(node, original);
    const nextValue = translating() ? translateWithWhitespace(original) : original;
    if (node.nodeValue !== nextValue) {
      node.nodeValue = nextValue;
    }
  }

  function applyAttributes(element) {
    for (const name of ATTRIBUTE_NAMES) {
      if (!element.hasAttribute(name)) continue;
      let originals = attributeOriginals.get(element);
      if (!originals) {
        originals = {};
        attributeOriginals.set(element, originals);
      }
      if (!(name in originals)) originals[name] = element.getAttribute(name);
      const original = originals[name];
      const nextValue = translating() ? translateWithWhitespace(original) : original;
      if (element.getAttribute(name) !== nextValue) {
        element.setAttribute(name, nextValue);
      }
    }
  }

  function isExpectedTranslatedText(node) {
    if (!textOriginals.has(node)) return false;
    const original = textOriginals.get(node);
    const expected = translating() ? translateWithWhitespace(original) : original;
    return node.nodeValue === expected;
  }

  function isExpectedTranslatedAttribute(element, name) {
    const originals = attributeOriginals.get(element);
    if (!originals || !(name in originals)) return false;
    const original = originals[name];
    const expected = translating() ? translateWithWhitespace(original) : original;
    return element.getAttribute(name) === expected;
  }

  function rememberChangedAttribute(element, name) {
    let originals = attributeOriginals.get(element);
    if (!originals) {
      originals = {};
      attributeOriginals.set(element, originals);
    }
    originals[name] = element.getAttribute(name);
  }

  function observe() {
    if (observing || !document.body) return;
    observer = new MutationObserver((records) => {
      if (applying) return;
      applying = true;
      try {
        for (const record of records) {
          if (record.type === "characterData") {
            if (isI18nSkipped(record.target.parentElement)) continue;
            if (isExpectedTranslatedText(record.target)) continue;
            textOriginals.set(record.target, record.target.nodeValue);
            applyTextNode(record.target);
          } else if (record.type === "attributes") {
            if (isI18nSkipped(record.target)) continue;
            if (isExpectedTranslatedAttribute(record.target, record.attributeName)) continue;
            rememberChangedAttribute(record.target, record.attributeName);
            applyAttributes(record.target);
          } else {
            record.addedNodes.forEach(applyNode);
          }
        }
      } finally {
        applying = false;
      }
    });
    observer.observe(document.body, {
      attributes: true,
      attributeFilter: ATTRIBUTE_NAMES,
      characterData: true,
      childList: true,
      subtree: true
    });
    observing = true;
  }

  function dispatchChange() {
    window.dispatchEvent(new CustomEvent("kkrepo:i18n-change", {
      detail: {
        defaultLanguage: settings.defaultLanguage,
        defaultTheme: settings.defaultTheme,
        currentLanguage,
        settings
      }
    }));
  }

  function installDialogWrappers() {
    const nativeAlert = window.alert.bind(window);
    const nativeConfirm = window.confirm.bind(window);
    window.alert = (message) => nativeAlert(translate(message));
    window.confirm = (message) => nativeConfirm(translate(message));
  }

  function onReady() {
    apply();
    observe();
    refreshLanguage().then(() => readyResolve(settings));
    loadSettings();
  }

  window.kkrepoI18n = {
    apply,
    currentLanguage: () => currentLanguage,
    languages: () => LANGUAGES.slice(),
    registerDictionary,
    defaultLanguage: () => settings.defaultLanguage,
    defaultTheme: () => settings.defaultTheme,
    loadSettings,
    ready: () => readyPromise,
    saveDefaultLanguage,
    saveDefaultTheme,
    saveSettings,
    setDefaultLanguage,
    setDefaultTheme,
    settings: () => settings,
    text: translate
  };

  installDialogWrappers();
  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", onReady, { once: true });
  } else {
    onReady();
  }
})();
