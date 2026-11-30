const {
  close: closeUserMenu,
  open: openUserMenu,
  scheduleClose: scheduleCloseUserMenu,
  toggle: toggleUserMenu,
} = window.nexusPlusAccountMenu;

// Live data backing the /browse UI.
//   state.mode = "repos" → repo list
//   state.mode = "tree" → Nexus-style expandable tree for state.repo (root = "")
// Children of each path are fetched lazily on first expand and cached in `treeCache`.

const state = { mode: "repos", repo: null, path: "", source: "" };
const treeCache = new Map(); // key = `${repo}::${source}::${path}`, value = entries[]
const expanded = new Set();   // keys (same shape as treeCache) currently expanded
const treeMountLoads = new WeakMap();
const treeNodeEntries = new WeakMap();

let repositoriesCache = [];
let initialDataLoaded = false;
let discoveryVersion = 0;
let uploadRepositoriesCache = [];
let uploadRepositoriesLoaded = false;
let uploadRepositoriesPromise = null;
let componentsCache = [];
let searchRequestSeq = 0;
let uploadSpecsCache = new Map();
let uploadAssetCount = 1;
let repositorySort = { key: "name", direction: "asc" };
let activeSearchFormat = "maven2";
let activeCustomSearchFormat = "maven2";
let activeCustomSearchFormatOption = null;
let currentSession = null;
let currentPermissions = [];
let adminBootstrapStatus = null;
let currentApiKeysCache = [];
let currentApiKeysLoaded = false;
let latestGeneratedApiToken = "";

const APP_HASH_PREFIX = "browse";
const BROWSE_HASH = `${APP_HASH_PREFIX}/browse`;
const DEFAULT_SEARCH_FORMAT = "maven2";
const ALL_SEARCH_FORMAT = "all";
const CUSTOM_SEARCH_FORMAT = "custom";
const COMPONENT_SEARCH_LIMIT = 20;
const AUTH_SNAPSHOT_KEY = "nexusPlus.authSnapshot";
const AUTH_SNAPSHOT_MAX_AGE_MS = 10 * 60 * 1000;
let pendingLoginReturnTo = readPendingLoginReturnTo();
const SEARCH_ROUTE_FORMAT = {
  all: "all",
  custom: "custom",
  cargo: "cargo",
  go: "go",
  helm: "helm",
  maven2: "maven2",
  nuget: "nuget",
  pub: "pub",
  composer: "composer",
  terraform: "terraform",
  swift: "swift",
  ansiblegalaxy: "ansiblegalaxy",
  conda: "conda",
  conan: "conan",
  apt: "apt",
  alpine: "alpine",
  r: "r",
  huggingface: "huggingface",
  gitlfs: "gitlfs",
  openvsx: "openvsx",
  pypi: "pypi",
  rubygems: "rubygems",
  yum: "yum",
  npm: "npm",
  ohpm: "ohpm",
  docker: "docker",
  raw: "raw",
};
const FORMAT_ROUTE_SEGMENT = {
  all: "all",
  custom: "custom",
  cargo: "cargo",
  go: "go",
  helm: "helm",
  maven2: "maven2",
  nuget: "nuget",
  pub: "pub",
  composer: "composer",
  terraform: "terraform",
  swift: "swift",
  ansiblegalaxy: "ansiblegalaxy",
  conda: "conda",
  conan: "conan",
  apt: "apt",
  alpine: "alpine",
  r: "r",
  huggingface: "huggingface",
  gitlfs: "gitlfs",
  openvsx: "openvsx",
  pypi: "pypi",
  rubygems: "rubygems",
  yum: "yum",
  npm: "npm",
  ohpm: "ohpm",
  docker: "docker",
  raw: "raw",
};
const SEARCH_FORMAT_LABEL = {
  all: "All components",
  custom: "Custom search",
  cargo: "Cargo",
  go: "Go",
  helm: "Helm",
  maven2: "Maven",
  nuget: "NuGet",
  pub: "Pub",
  composer: "Composer",
  terraform: "Terraform",
  swift: "Swift",
  ansiblegalaxy: "Ansible Galaxy",
  conda: "Conda",
  conan: "Conan 2",
  apt: "APT / Debian",
  alpine: "APK / Alpine",
  r: "R / CRAN",
  huggingface: "Hugging Face Models",
  gitlfs: "Git LFS",
  openvsx: "VS Code / Open VSX",
  pypi: "PyPI",
  rubygems: "RubyGems",
  yum: "Yum",
  npm: "npm",
  ohpm: "OHPM / HarmonyOS",
  docker: "Docker / OCI",
  raw: "Raw",
};

function browseListHash() {
  return `#${BROWSE_HASH}`;
}

function viewHash(view) {
  return `#${APP_HASH_PREFIX}/${view}`;
}

function normalizeSearchFormat(format) {
  return SEARCH_ROUTE_FORMAT[format] || DEFAULT_SEARCH_FORMAT;
}

function normalizeCustomSearchFormat(format) {
  const normalized = SEARCH_ROUTE_FORMAT[format];
  if (!normalized || normalized === ALL_SEARCH_FORMAT || normalized === CUSTOM_SEARCH_FORMAT) {
    return DEFAULT_SEARCH_FORMAT;
  }
  return normalized;
}

function searchFormatLabel(format) {
  return SEARCH_FORMAT_LABEL[normalizeSearchFormat(format)];
}

function searchPageTitle(format) {
  const normalized = normalizeSearchFormat(format);
  if (normalized === ALL_SEARCH_FORMAT) return "Search all components";
  if (normalized === CUSTOM_SEARCH_FORMAT) return "Custom search";
  return `Search ${searchFormatLabel(normalized)}`;
}

function searchHash(format, keyword = "", customFormat = DEFAULT_SEARCH_FORMAT) {
  const normalized = normalizeSearchFormat(format);
  const base = `#${APP_HASH_PREFIX}/search/${FORMAT_ROUTE_SEGMENT[normalized]}`;
  const params = new URLSearchParams();
  if (normalized === CUSTOM_SEARCH_FORMAT) {
    params.set("format", normalizeCustomSearchFormat(customFormat));
  }
  const q = String(keyword || "").trim();
  if (q) params.set("q", q);
  const query = params.toString();
  return query ? `${base}?${query}` : base;
}

function repositoryBrowseHash(repoName, path = "", sourceRepository = "") {
  const hash = `#${BROWSE_HASH}:${encodeURIComponent(repoName)}`;
  const params = new URLSearchParams();
  if (path) params.set("path", path);
  if (sourceRepository && sourceRepository !== repoName) {
    params.set("source", sourceRepository);
  }
  const query = params.toString();
  return query ? `${hash}?${query}` : hash;
}

function componentBrowsePath(component) {
  const storedPath = (component.browsePath || "").trim();
  if (storedPath) return storedPath;
  const format = (component.format || "").toLowerCase();
  const group = (component.group || "").trim();
  const name = (component.name || "").trim();
  const version = (component.version || "").trim();
  if (!name) return "";
  if (format === "maven2") {
    return [group ? group.replaceAll(".", "/") : "", name, version].filter(Boolean).join("/");
  }
  if (format === "pypi") {
    return [name, version].filter(Boolean).join("/");
  }
  if (format === "npm") {
    return group ? `@${group}/${name}` : name;
  }
  if (format === "cargo") {
    return ["crates", name, version].filter(Boolean).join("/");
  }
  if (format === "go") {
    return name;
  }
  if (format === "pub") {
    return version ? `packages/${name}/versions/${version}.tar.gz` : `packages/${name}`;
  }
  if (format === "composer" && component.kind !== "composer-package") {
    return name;
  }
  if (format === "terraform") return name;
  if (format === "swift") {
    return [group, name, version].filter(Boolean).join("/");
  }
  if (format === "ansiblegalaxy") {
    return [group, name, version].filter(Boolean).join("/");
  }
  if (format === "conda") {
    return [group, name, version].filter(Boolean).join("/");
  }
  if (format === "conan") {
    const user = group.split("/", 1)[0] || "_";
    return [user, name, version].filter(Boolean).join("/");
  }
  if (format === "apt") {
    return [group, name, version].filter(Boolean).join("/");
  }
  if (format === "alpine") {
    return [group, name, version].filter(Boolean).join("/");
  }
  if (format === "huggingface") {
    return [group, name, version].filter(Boolean).join("/");
  }
  if (format === "openvsx") {
    return [group, name, version].filter(Boolean).join("/");
  }
  return "";
}

function parseBrowseHash() {
  const hash = window.location.hash.replace(/^#/, "");
  if (!hash) return null;
  if (hash === APP_HASH_PREFIX || hash === BROWSE_HASH) return { view: "browse", repo: null };
  if (hash === `${APP_HASH_PREFIX}/welcome`) return { view: "welcome" };
  if (hash === `${APP_HASH_PREFIX}/upload`) return { view: "upload" };
  if (hash === `${APP_HASH_PREFIX}/my-token`) return { view: "my-token" };
  if (hash === `${APP_HASH_PREFIX}/search`) {
    return { view: "search", searchFormat: DEFAULT_SEARCH_FORMAT, keyword: "" };
  }
  if (hash.startsWith(`${APP_HASH_PREFIX}/search/`)) {
    const routeValue = hash.slice(`${APP_HASH_PREFIX}/search/`.length);
    const separator = routeValue.indexOf("?");
    const rawFormat = separator === -1 ? routeValue : routeValue.slice(0, separator);
    const query = separator === -1 ? "" : routeValue.slice(separator + 1);
    const params = new URLSearchParams(query);
    let searchFormat = normalizeSearchFormat(rawFormat);
    // Before Custom search gained a format selector, this route represented all formats.
    if (searchFormat === CUSTOM_SEARCH_FORMAT && !params.has("format")) {
      searchFormat = ALL_SEARCH_FORMAT;
    }
    return {
      view: "search",
      searchFormat,
      customSearchFormat: searchFormat === CUSTOM_SEARCH_FORMAT
        ? normalizeCustomSearchFormat(params.get("format"))
        : undefined,
      keyword: params.get("q") || "",
    };
  }
  const prefix = `${BROWSE_HASH}:`;
  if (!hash.startsWith(prefix)) return null;
  const routeValue = hash.slice(prefix.length);
  const separator = routeValue.indexOf("?");
  const encodedRepo = separator === -1 ? routeValue : routeValue.slice(0, separator);
  const query = separator === -1 ? "" : routeValue.slice(separator + 1);
  if (!encodedRepo) return { view: "browse", repo: null };
  const params = new URLSearchParams(query);
  const path = params.get("path") || "";
  const source = params.get("source") || "";
  try {
    return { view: "browse", repo: decodeURIComponent(encodedRepo), path, source };
  } catch {
    return { view: "browse", repo: encodedRepo, path, source };
  }
}

function pushBrowseRoute(hash) {
  const target = `/browse/${hash}`;
  const current = `${window.location.pathname}${window.location.search}${window.location.hash}`;
  if (current !== target) {
    window.history.pushState(null, "", target);
  }
}

function canonicalizeBrowseRoute() {
  if (!window.location.hash.startsWith(`#${APP_HASH_PREFIX}`)) return;
  window.history.replaceState(null, "", `/browse/${window.location.hash}`);
}

function repositoryExists(repoName) {
  return repositoriesCache.some((repo) => repo.name === repoName);
}

function currentRepository() {
  return repositoriesCache.find((repo) => repo.name === state.repo) || null;
}

function currentReturnTo() {
  return `${window.location.pathname}${window.location.search}${window.location.hash}` || "/browse/";
}

function safeLocalReturnTo(value) {
  return window.kkrepoSafeReturnTo(value, "");
}

function readPendingLoginReturnTo() {
  const params = new URLSearchParams(window.location.search);
  if (params.get("login") !== "1") return "";
  return safeLocalReturnTo(params.get("returnTo")) || "/browse/#browse/welcome";
}

function openPendingLoginIfRequested() {
  if (!pendingLoginReturnTo || currentSession || adminBootstrapStatus?.required) return;
  const returnTo = pendingLoginReturnTo;
  pendingLoginReturnTo = "";
  const hash = window.location.hash && window.location.hash.startsWith(`#${APP_HASH_PREFIX}`)
    ? window.location.hash
    : "#browse/welcome";
  window.history.replaceState(null, "", `/browse/${hash}`);
  window.nexusPlusLogin.open(returnTo);
}

function sessionIdentity(session) {
  if (!session || !session.userId) return "";
  return `${session.source || ""}:${session.realmId || ""}:${session.userId}`;
}

function displaySource(source) {
  return source == null ? "" : String(source);
}

function accountSourceLabel(source) {
  const value = displaySource(source).trim();
  if (!value) return "Authenticated account";
  return `${value.charAt(0).toUpperCase()}${value.slice(1)} account`;
}

function readAuthSnapshot() {
  try {
    const raw = sessionStorage.getItem(AUTH_SNAPSHOT_KEY);
    if (!raw) return null;
    const snapshot = JSON.parse(raw);
    if (!snapshot || !snapshot.session || !snapshot.session.userId) return null;
    if (Date.now() - Number(snapshot.savedAt || 0) > AUTH_SNAPSHOT_MAX_AGE_MS) {
      sessionStorage.removeItem(AUTH_SNAPSHOT_KEY);
      return null;
    }
    return snapshot;
  } catch {
    sessionStorage.removeItem(AUTH_SNAPSHOT_KEY);
    return null;
  }
}

function writeAuthSnapshot() {
  if (!currentSession || !currentSession.userId) {
    sessionStorage.removeItem(AUTH_SNAPSHOT_KEY);
    return;
  }
  sessionStorage.setItem(AUTH_SNAPSHOT_KEY, JSON.stringify({
    session: currentSession,
    permissions: currentPermissions,
    savedAt: Date.now(),
  }));
}

function hydrateAuthSnapshot() {
  const snapshot = readAuthSnapshot();
  if (!snapshot) return null;
  currentSession = snapshot.session;
  currentPermissions = Array.isArray(snapshot.permissions)
    ? snapshot.permissions.filter(Boolean)
    : [];
  updateTopbarAuth();
  return snapshot.session;
}

async function fetchUiContext() {
  const res = await fetch("/internal/security/context", {
    headers: { Accept: "application/json" },
    cache: "no-store",
  });
  if (!res.ok) throw new Error(`Failed to load UI context: ${res.status}`);
  return res.json();
}

async function fetchAdminBootstrapStatus() {
  const res = await fetch("/internal/security/bootstrap", {
    headers: { Accept: "application/json" },
    cache: "no-store",
  });
  if (!res.ok) throw new Error(`Failed to load administrator bootstrap status: ${res.status}`);
  return res.json();
}

function renderAdminBootstrap() {
  const panel = document.getElementById("admin-bootstrap-panel");
  if (!panel) return;
  const required = Boolean(adminBootstrapStatus && adminBootstrapStatus.required);
  panel.hidden = !required;
  const userInput = document.getElementById("admin-bootstrap-user");
  if (userInput && adminBootstrapStatus) {
    userInput.value = `${adminBootstrapStatus.source || "Local"}/${adminBootstrapStatus.userId || "admin"}`;
  }
  const anonymousInput = document.getElementById("admin-bootstrap-anonymous-enabled");
  if (anonymousInput && adminBootstrapStatus) {
    anonymousInput.checked = Boolean(adminBootstrapStatus.anonymousAccessEnabled);
  }
}

function setAdminBootstrapStatus(message, type = "") {
  const status = document.getElementById("admin-bootstrap-status");
  if (!status) return;
  status.textContent = message || "";
  status.classList.toggle("error", type === "error");
  status.classList.toggle("ok", type === "ok");
}

async function responseMessage(response, fallback) {
  try {
    const payload = await response.json();
    return payload.message || payload.error || fallback;
  } catch {
    return fallback;
  }
}

async function submitAdminBootstrap(event) {
  event.preventDefault();
  const passwordInput = document.getElementById("admin-bootstrap-password");
  const confirmInput = document.getElementById("admin-bootstrap-password-confirm");
  const anonymousInput = document.getElementById("admin-bootstrap-anonymous-enabled");
  const submitButton = document.getElementById("admin-bootstrap-submit");
  const password = passwordInput ? passwordInput.value : "";
  const passwordConfirm = confirmInput ? confirmInput.value : "";
  const minLength = adminBootstrapStatus && adminBootstrapStatus.minPasswordLength
    ? adminBootstrapStatus.minPasswordLength
    : 8;

  if (password.length < minLength) {
    setAdminBootstrapStatus(`Password must be at least ${minLength} characters.`, "error");
    passwordInput?.focus();
    return;
  }
  if (password !== passwordConfirm) {
    setAdminBootstrapStatus("Password confirmation does not match.", "error");
    confirmInput?.focus();
    return;
  }

  submitButton.disabled = true;
  setAdminBootstrapStatus("Creating administrator...");
  try {
    const createResponse = await fetch("/internal/security/bootstrap/admin", {
      method: "POST",
      headers: { "Content-Type": "application/json", Accept: "application/json" },
      cache: "no-store",
      body: JSON.stringify({
        password,
        passwordConfirm,
        anonymousAccessEnabled: Boolean(anonymousInput && anonymousInput.checked),
      }),
    });
    if (!createResponse.ok) {
      throw new Error(await responseMessage(createResponse, `Administrator setup failed: ${createResponse.status}`));
    }
    const loginResponse = await fetch("/internal/security/login", {
      method: "POST",
      headers: { "Content-Type": "application/json", Accept: "application/json" },
      cache: "no-store",
      body: JSON.stringify({
        username: `${adminBootstrapStatus?.source || "Local"}/${adminBootstrapStatus?.userId || "admin"}`,
        password,
        returnTo: "/admin/#admin/repository/repositories",
      }),
    });
    if (!loginResponse.ok) {
      throw new Error(await responseMessage(loginResponse, `Administrator created, but login failed: ${loginResponse.status}`));
    }
    const loginResult = await loginResponse.json();
    sessionStorage.removeItem(AUTH_SNAPSHOT_KEY);
    setAdminBootstrapStatus("Administrator created.", "ok");
    window.location.href = loginResult.returnTo || "/admin/#admin/repository/repositories";
  } catch (error) {
    setAdminBootstrapStatus(error.message || "Administrator setup failed.", "error");
    submitButton.disabled = false;
  }
}

async function fetchPermissions() {
  if (!currentSession) return [];
  const res = await fetch("/internal/security/permissions", {
    headers: { Accept: "application/json" },
    cache: "no-store",
  });
  if (res.status === 401 || res.status === 403) return [];
  if (!res.ok) throw new Error(`Failed to load permissions: ${res.status}`);
  const payload = await res.json();
  return payload.map((permission) => permission.id || permission).filter(Boolean);
}

function applyUiContext(context) {
  adminBootstrapStatus = context?.bootstrap || null;
  currentSession = context?.session || null;
  currentPermissions = Array.isArray(context?.permissions)
    ? context.permissions.filter(Boolean)
    : [];
  renderAdminBootstrap();
  writeAuthSnapshot();
  updateTopbarAuth();
}

function permissionPartMatches(grantedPart, requestedPart, action = false) {
  const normalize = (part) => {
    const value = (part || "*").trim().toLowerCase();
    if (!action) return value;
    if (value === "create") return "add";
    if (value === "update") return "edit";
    return value === "all" ? "*" : value;
  };
  const requested = normalize(requestedPart);
  return (grantedPart || "*").split(",").some((part) => {
    // Backend ALL grants concrete actions, but only a literal * satisfies a wildcard request.
    if (action && (requestedPart || "*").trim() === "*") return part.trim() === "*";
    const normalized = normalize(part);
    return normalized === "*" || normalized === requested;
  });
}

function permissionMatches(granted, requested) {
  const grantedParts = (granted || "").toLowerCase().split(":");
  const requestedParts = (requested || "").toLowerCase().split(":");
  const domain = requestedParts[1];
  const actionIndex = ["repository-view", "repository-admin"].includes(domain) ? 4
    : domain === "repository-content-selector" ? 5
    : grantedParts[0] === "nexus" && requestedParts[0] === "nexus" ? 2 : -1;
  const length = Math.max(grantedParts.length, requestedParts.length);
  for (let index = 0; index < length; index += 1) {
    if (!permissionPartMatches(grantedParts[index], requestedParts[index], index === actionIndex)) return false;
  }
  return true;
}

function can(permission) {
  return currentPermissions.some((granted) => permissionMatches(granted, permission));
}

function canDeleteBrowseContent() {
  return Boolean(currentSession && can("nexus:*"));
}

function canDeleteBrowseDirectory(entry) {
  const repo = currentRepository();
  return canDeleteBrowseContent() && entry && !entry.leaf && Boolean(entry.path)
    && String(repo?.type).toLowerCase() === "hosted"
    && ["maven2", "npm", "pypi", "nuget", "yum", "rubygems", "raw"].includes(repo?.format);
}

// Usage snippets can describe arbitrary prefixes; they do not establish a deletable component.
function canDeleteBrowseComponentDirectory(entry) {
  if (!canDeleteBrowseContent() || !entry || entry.leaf || !entry.path) return false;
  const format = currentRepository()?.format;
  const parts = pathSegments(entry.path);
  if (format === "ohpm") {
    const packageParts = parts[0]?.startsWith("@") ? 2 : 1;
    return parts.length === packageParts
      || (parts.length === packageParts + 1 && VERSION_DIR_RE.test(parts.at(-1)));
  }
  if (["pypi", "npm", "cargo", "go", "pub", "composer"].includes(format)) {
    return hasDirectoryUsage(entry);
  }
  if (format === "maven2") return parts.length >= 3 && VERSION_DIR_RE.test(parts.at(-1));
  if (format === "nuget") return parts.length === 2 && VERSION_DIR_RE.test(parts.at(-1));
  if (format === "swift") return parts.length === 3 && VERSION_DIR_RE.test(parts.at(-1));
  if (format === "terraform") {
    return parts[0] === "v1" && VERSION_DIR_RE.test(parts.at(-1))
      && ((parts[1] === "modules" && parts.length === 6)
        || (parts[1] === "providers" && parts.length === 5));
  }
  if (format === "docker") {
    return Boolean(imageNameFromDockerPath(entry.path)) && parts.at(-2) === "manifests";
  }
  return false;
}

function hasUploadPermission() {
  return can("nexus:component:create") || hasRepositoryUploadPermission();
}

function hasRepositoryUploadPermission() {
  return currentPermissions.some((permission) => {
    const parts = (permission || "").toLowerCase().split(":");
    if (parts.length < 5) return false;
    if (parts[0] !== "nexus" || parts[1] !== "repository-view") return false;
    return permissionPartMatches(parts[4], "add");
  });
}

// The Upload entry is offered to signed-in users that hold an add/create permission. Whether
// any repository can actually take a web upload is explained on the page itself instead of
// silently redirecting away from it.
function canShowUploadNav() {
  return Boolean(currentSession && hasUploadPermission());
}

// Deliberately neutral: the Upload entry is gated on add/create permissions, while the backend
// lists a repository as uploadable only when the account may edit it, so the page cannot tell
// a missing repository from a missing permission and must not recommend a specific grant.
function uploadEmptyStateMessage() {
  return "No repository is available for web upload with your current account. Web upload needs an "
    + "online hosted repository in a format that supports it (for example Raw, Maven, npm or PyPI) "
    + "and permission to edit it; ask an administrator if you expect one. Docker images are pushed "
    + "with \"docker push\" instead.";
}

function adminEntryUrl() {
  if (can("nexus:*")) return "/admin/";
  if (can("nexus:security-scanning:read")) return "/admin/#admin/security/artifact-scanning";
  if (["read", "create", "update", "delete"].some(action => can(`nexus:selectors:${action}`))) {
    return "/admin/#admin/repository/content-selectors";
  }
  return can("nexus:settings:read") ? "/admin/#admin/system/proxy-settings" : null;
}

function updateTopbarAuth() {
  const adminLink = document.getElementById("admin-workspace-link");
  const loginButton = document.getElementById("login-button");
  const userMenu = document.getElementById("user-menu");
  const userMenuTrigger = document.getElementById("user-menu-trigger");
  const currentUser = document.getElementById("current-user");
  const userMenuName = document.getElementById("user-menu-name");
  const userMenuSource = document.getElementById("user-menu-source");
  const uploadNav = document.getElementById("upload-nav");

  const signedIn = Boolean(currentSession && currentSession.userId);
  if (adminLink) {
    const entryUrl = adminEntryUrl();
    adminLink.hidden = !signedIn || !entryUrl;
    adminLink.href = entryUrl || "/admin/";
  }
  loginButton.hidden = signedIn;
  userMenu.hidden = !signedIn;
  if (!signedIn) closeUserMenu();
  if (signedIn) {
    const userId = String(currentSession.userId);
    const source = displaySource(currentSession.source).trim();
    const sourceLabel = accountSourceLabel(source);
    const qualifiedUser = source ? `${source}/${userId}` : userId;

    currentUser.textContent = userId;
    userMenuName.textContent = userId;
    userMenuSource.textContent = sourceLabel;
    userMenuTrigger.title = `Account menu for ${qualifiedUser}`;
    userMenuTrigger.setAttribute("aria-label", `Account menu for ${qualifiedUser}`);
  }

  uploadNav.hidden = !canShowUploadNav();
  if (!signedIn && document.getElementById("upload-view").classList.contains("is-active")) {
    showRepositoryList();
  }
  if (!signedIn && document.getElementById("my-token-view").classList.contains("is-active")) {
    showWelcome();
  }
}

function login() {
  window.nexusPlusLogin.open(currentReturnTo());
}

function logout() {
  sessionStorage.removeItem(AUTH_SNAPSHOT_KEY);
  window.location.href = `/internal/security/logout?returnTo=${encodeURIComponent("/browse/#browse/welcome")}`;
}

function repositoryBaseUrl(repoName = state.repo) {
  const repository = repositoriesCache.find(repo => repo.name === repoName);
  const path = repository?.url || `/repository/${encodeURIComponent(repoName)}/`;
  return new URL(path, window.location.origin).href;
}

function dockerRepositoryBaseUrl(repo = currentRepository()) {
  if (!repo) return "";
  const docker = repo.docker || {};
  if ((docker.connectorEnabled || docker.httpsConnectorEnabled) && docker.connectorPublicUrl) {
    return docker.connectorPublicUrl.replace(/\/+$/, "");
  }
  if (docker.httpsConnectorEnabled && docker.httpsConnectorPort) {
    return `https://${window.location.hostname}:${docker.httpsConnectorPort}`;
  }
  if (docker.connectorEnabled && docker.connectorPort) {
    return `http://${window.location.hostname}:${docker.connectorPort}`;
  }
  return new URL(`/v2/${encodeURIComponent(repo.name)}`, window.location.origin).href.replace(/\/+$/, "");
}

async function fetchRepositories() {
  const res = await fetch("/internal/repositories", { headers: { Accept: "application/json" }, cache: "no-store" });
  if (!res.ok) throw new Error(`Failed to load repositories: ${res.status}`);
  const data = await res.json();
  return data.map(normalizeRepository);
}

async function fetchUploadableRepositories() {
  if (!currentSession) return [];
  const res = await fetch("/internal/repositories/uploadable", {
    headers: { Accept: "application/json" },
    cache: "no-store",
  });
  if (res.status === 401 || res.status === 403) return [];
  if (!res.ok) throw new Error(`Failed to load upload repositories: ${res.status}`);
  const data = await res.json();
  return data.map(normalizeRepository);
}

function normalizeRepository(repo) {
  return {
    name: repo.name,
    type: (repo.type || "").toLowerCase(),
    format: (repo.format || "").toLowerCase(),
    online: repo.online,
    url: repo.url,
    docker: repo.docker || null,
    apt: repo.apt || null,
    hostedVersionPolicy: repo.hosted ? repo.hosted.versionPolicy : null,
    status: repo.online ? "Online" : "Offline",
  };
}

async function fetchUploadSpecs() {
  const res = await fetch("/service/rest/v1/formats/upload-specs", { headers: { Accept: "application/json" } });
  if (!res.ok) throw new Error(`Failed to load upload specs: ${res.status}`);
  const specs = await res.json();
  return new Map(specs.map((spec) => [spec.format, spec]));
}

async function fetchChildren(repo, path) {
  const source = state.repo === repo ? state.source : "";
  const key = `${repo}::${source}::${path}`;
  if (treeCache.has(key)) return treeCache.get(key);
  const params = new URLSearchParams();
  if (path) params.set("path", path);
  if (source) params.set("source", source);
  const query = params.toString();
  const url = `/internal/browse/${encodeURIComponent(repo)}${query ? `?${query}` : ""}`;
  const res = await fetch(url, { headers: { Accept: "application/json" } });
  if (!res.ok) throw new Error(`Browse failed: ${res.status}`);
  const data = await res.json();
  treeCache.set(key, data.entries);
  return data.entries;
}

function componentSearchParams(format, keyword, customFormat = DEFAULT_SEARCH_FORMAT) {
  const params = new URLSearchParams();
  const q = (keyword || "").trim();
  if (q) params.set("q", q);
  const normalizedFormat = normalizeSearchFormat(format);
  const effectiveFormat = normalizedFormat === CUSTOM_SEARCH_FORMAT
    ? normalizeCustomSearchFormat(customFormat)
    : normalizedFormat;
  if (effectiveFormat !== ALL_SEARCH_FORMAT) params.set("format", effectiveFormat);
  params.set("limit", String(COMPONENT_SEARCH_LIMIT));
  return params;
}

async function fetchSearchComponents(format, keyword, customFormat = DEFAULT_SEARCH_FORMAT, dockerCursor = null) {
  const params = componentSearchParams(format, keyword, customFormat);
  if (dockerCursor) params.set("dockerCursor", dockerCursor);
  const res = await fetch(`/internal/search/components?${params.toString()}`, {
    headers: { Accept: "application/json" },
    cache: "no-store",
  });
  if (!res.ok) throw new Error(`Search failed: ${res.status}`);
  return res.json();
}

function lucideIcon(name, className = "") {
  return `<span class="lucide-icon icon-${name}${className ? ` ${className}` : ""}" aria-hidden="true"></span>`;
}

function repoIcon(type) {
  if (type === "group") return lucideIcon("boxes", "repo-icon group");
  if (type === "proxy") return lucideIcon("cloud-download", "repo-icon proxy");
  return lucideIcon("package", "repo-icon hosted");
}

const FORMAT_ICON_NAMES = Object.freeze({
  maven2: "maven",
  npm: "npm",
  ohpm: "ohpm",
  pypi: "pypi",
  cargo: "cargo",
  pub: "pub",
  composer: "composer",
  terraform: "terraform",
  swift: "swift",
  ansiblegalaxy: "ansiblegalaxy",
  conda: "conda",
  conan: "conan",
  apt: "apt",
  alpine: "alpine",
  r: "r",
  huggingface: "huggingface",
  gitlfs: "gitlfs",
  openvsx: "openvsx",
  go: "go",
  helm: "helm",
  docker: "docker",
  nuget: "nuget",
  rubygems: "rubygems",
  yum: "yum",
  raw: "raw",
});

function formatIconName(format) {
  return FORMAT_ICON_NAMES[String(format || "").toLowerCase()] || "raw";
}

function formatBadge(format) {
  const normalized = String(format || "").toLowerCase();
  const icon = formatIconName(normalized);
  return `<span class="format-cell"><span class="format-logo format-logo-${icon}" aria-hidden="true"></span><span class="format-cell-label">${escapeHtml(normalized)}</span></span>`;
}

const FILE_ICON_RULES = Object.freeze([
  Object.freeze({
    icon: "file-key",
    suffixes: Object.freeze([".tgz.prov", ".prov", ".asc", ".sig", ".key", ".vsix"]),
  }),
  Object.freeze({
    icon: "file-check",
    suffixes: Object.freeze([".sha1", ".sha256", ".sha512", ".md5"]),
  }),
  Object.freeze({
    icon: "file-json",
    suffixes: Object.freeze([".json", ".module", ".info"]),
  }),
  Object.freeze({
    icon: "file-code",
    suffixes: Object.freeze([".pom", ".xml", ".nuspec"]),
  }),
  Object.freeze({
    icon: "file-text",
    suffixes: Object.freeze([".mod", ".sum", ".list", ".yaml", ".yml"]),
  }),
  Object.freeze({
    icon: "layers",
    suffixes: Object.freeze([".safetensors"]),
  }),
  Object.freeze({
    icon: "binary",
    suffixes: Object.freeze([".bin"]),
  }),
  Object.freeze({
    icon: "file-box",
    suffixes: Object.freeze([".whl", ".egg", ".nupkg", ".snupkg", ".crate", ".gem", ".rpm"]),
  }),
  Object.freeze({
    icon: "file-java-archive",
    suffixes: Object.freeze([".jar", ".war", ".ear", ".aar"]),
  }),
  Object.freeze({
    icon: "file-archive",
    suffixes: Object.freeze([
      ".zip", ".tar.bz2", ".tbz", ".tar.gz", ".tgz",
      ".tlz", ".tar.lz", ".tar.lzma", ".tar.xz", ".txz", ".tar.z", ".tz", ".taz",
      ".tar", ".gemspec.rz", ".rz", ".xml.gz", ".sqlite.bz2", ".gz",
    ]),
  }),
]);

function fileIconName(name, repositoryFormat = "") {
  const normalized = String(name || "").toLowerCase();
  const format = String(repositoryFormat || "").toLowerCase();
  if (format === "alpine" && normalized.endsWith(".apk")) return "file-apk";
  if (format === "r" && normalized.endsWith(".tar.gz")) return "file-archive";
  if (format === "cargo" && normalized && !normalized.includes(".")) return "file-json";
  if (format === "go" && normalized === "list") return "file-text";
  if (format === "go" && normalized === "@latest") return "file-json";
  if (format === "rubygems" && (normalized === "versions" || normalized === "names")) {
    return "file-text";
  }
  if (format === "docker"
      && (/^[a-f0-9]{64}$/.test(normalized) || /^sha256:[a-f0-9]{64}$/.test(normalized))) {
    return "binary";
  }
  const rule = FILE_ICON_RULES.find(({ suffixes }) =>
    suffixes.some((suffix) => normalized.endsWith(suffix)));
  return rule?.icon || "file";
}

const ICON_FOLDER = lucideIcon("folder", "tree-icon");
const ICON_ARCHIVE = lucideIcon("archive", "tree-icon");

const VERSION_DIR_RE = /^\d/;

function iconForDir(name) {
  // Nexus uses an orange archive box for version directories (1.6, 1.7.0, 1.0-SNAPSHOT…),
  // yellow folder for everything else.
  return VERSION_DIR_RE.test(name) ? ICON_ARCHIVE : ICON_FOLDER;
}

function iconForFile(name, className = "tree-icon") {
  return lucideIcon(fileIconName(name, currentRepository()?.format), className);
}

// --- repo list ---------------------------------------------------------------

function repositoryRows(repos, filter, hostedOnly) {
  const needle = (filter || "").trim().toLowerCase();
  return repos.filter((repo) => {
    if (hostedOnly && repo.type !== "hosted") return false;
    if (!needle) return true;
    return `${repo.name} ${repo.type} ${repo.format} ${repo.status}`.toLowerCase().includes(needle);
  });
}

function sortRepositoryRows(rows) {
  return [...rows].sort((a, b) => {
    const left = (a[repositorySort.key] || "").toString();
    const right = (b[repositorySort.key] || "").toString();
    const primary = left.localeCompare(right, undefined, { numeric: true, sensitivity: "base" });
    const fallback = a.name.localeCompare(b.name, undefined, { numeric: true, sensitivity: "base" });
    const result = primary || fallback;
    return repositorySort.direction === "asc" ? result : -result;
  });
}

function toggleRepositorySort(key) {
  if (repositorySort.key === key) {
    repositorySort = {
      key,
      direction: repositorySort.direction === "asc" ? "desc" : "asc",
    };
  } else {
    repositorySort = { key, direction: "asc" };
  }
  renderRepoList();
}

function updateRepositorySortHeaders() {
  document.querySelectorAll("[data-repo-sort]").forEach((button) => {
    const active = button.dataset.repoSort === repositorySort.key;
    const direction = active ? repositorySort.direction : null;
    const indicator = button.querySelector(".repo-sort-indicator");
    button.classList.toggle("is-active", active);
    button.setAttribute("aria-label", `${button.dataset.repoSort} sort ${direction || "none"}`);
    button.closest("th").setAttribute(
      "aria-sort",
      !active ? "none" : direction === "asc" ? "ascending" : "descending",
    );
    if (indicator) {
      indicator.classList.add("lucide-icon");
      indicator.classList.toggle("icon-arrow-up-down", !active);
      indicator.classList.toggle("icon-arrow-up", active && direction === "asc");
      indicator.classList.toggle("icon-arrow-down", active && direction === "desc");
    }
  });
}

function repositoryClientUrl(repo) {
  if (repo.format === "docker") {
    return dockerRepositoryBaseUrl(repo);
  }
  const path = repo.url || `/repository/${encodeURIComponent(repo.name)}/`;
  try {
    return new URL(path, window.location.origin).href;
  } catch {
    return path;
  }
}

function renderBrowseHeading() {
  const browseView = document.getElementById("browse-view");
  browseView.querySelector(".page-heading").innerHTML = `
    <span class="heading-icon">${lucideIcon("library")}</span>
    <h1>Browse</h1>
    <span class="heading-copy">Browse assets and components</span>
  `;
}

function restoreBrowseListLayout() {
  const browseView = document.getElementById("browse-view");
  renderBrowseHeading();
  const tools = browseView.querySelector(".table-tools");
  if (tools) tools.style.display = "";
  const frame = document.getElementById("repository-table").parentElement.parentElement;
  frame.style.display = "";
  const drill = document.getElementById("browse-drill");
  if (drill) drill.remove();
}

function showRepositoryList(syncHash = true) {
  if (syncHash) pushBrowseRoute(browseListHash());
  switchView("browse");
  state.mode = "repos";
  state.repo = null;
  state.path = "";
  state.source = "";
  expanded.clear();
  restoreBrowseListLayout();
  renderRepoList();
}

function showRepositoryTree(repoName, syncHash = true, path = "", sourceRepository = "") {
  if (!repoName) {
    showRepositoryList(syncHash);
    return;
  }
  if (syncHash) pushBrowseRoute(repositoryBrowseHash(repoName, path, sourceRepository));
  switchView("browse");
  state.mode = "tree";
  state.repo = repoName;
  state.path = path || "";
  state.source = sourceRepository || "";
  expanded.clear();
  treeCache.clear();
  renderTree();
}

function showWelcome(syncHash = true) {
  if (syncHash) pushBrowseRoute(viewHash("welcome"));
  switchView("welcome");
}

function showUpload(syncHash = true) {
  if (!currentSession) {
    showRepositoryList(true);
    return;
  }
  if (syncHash) pushBrowseRoute(viewHash("upload"));
  switchView("upload");
  renderUpload();
  ensureUploadableRepositories();
}

function showMyToken(syncHash = true) {
  if (!currentSession || !currentSession.userId) {
    showWelcome(true);
    return;
  }
  if (syncHash) pushBrowseRoute(viewHash("my-token"));
  switchView("my-token");
  renderMyToken();
  if (!currentApiKeysLoaded) {
    loadCurrentApiKeys();
  }
}

function currentOwnerLabel() {
  if (!currentSession || !currentSession.userId) return "";
  const source = currentSession.source ? `${displaySource(currentSession.source)}/` : "";
  return `${source}${currentSession.userId}`;
}

function setMyTokenStatus(message, type = "") {
  const status = document.getElementById("my-token-status");
  if (!status) return;
  status.textContent = message || "";
  status.classList.toggle("ok", type === "ok");
  status.classList.toggle("error", type === "error");
}

function markMyTokenDisplayNameValidity(invalid) {
  const input = document.getElementById("my-token-display-name");
  if (!input) return;
  input.classList.toggle("is-invalid", invalid);
  input.setAttribute("aria-invalid", String(invalid));
}

function setMyTokenBusy(busy) {
  document.getElementById("my-token-create").disabled = busy;
  document.querySelectorAll("[data-token-reset], [data-token-delete]").forEach((button) => {
    button.disabled = busy;
  });
}

function clearMyTokenSecret() {
  latestGeneratedApiToken = "";
  document.getElementById("my-token-secret").hidden = true;
  document.getElementById("my-token-value").value = "";
}

function revealGeneratedToken(token) {
  latestGeneratedApiToken = token || "";
  const panel = document.getElementById("my-token-secret");
  document.getElementById("my-token-value").value = latestGeneratedApiToken;
  document.getElementById("my-token-usage").hidden =
    !/^[A-Za-z0-9]{10}:[A-Za-z0-9_-]{43}$/.test(latestGeneratedApiToken);
  panel.hidden = !latestGeneratedApiToken;
}

function expireCurrentSession() {
  currentSession = null;
  currentPermissions = [];
  currentApiKeysCache = [];
  currentApiKeysLoaded = false;
  clearMyTokenSecret();
  writeAuthSnapshot();
  updateTopbarAuth();
  showWelcome();
}

async function fetchCurrentApiKeys() {
  const res = await fetch("/internal/security/api-keys/current", {
    headers: { Accept: "application/json" },
    cache: "no-store",
  });
  if (res.status === 401 || res.status === 403) {
    expireCurrentSession();
    throw new Error("Session expired.");
  }
  if (!res.ok) throw new Error(await responseMessage(res, `Failed to load API keys: ${res.status}`));
  return res.json();
}

async function loadCurrentApiKeys() {
  if (!currentSession || !currentSession.userId) return;
  setMyTokenStatus("Loading...");
  try {
    currentApiKeysCache = await fetchCurrentApiKeys();
    currentApiKeysLoaded = true;
    renderMyToken();
    setMyTokenStatus("");
  } catch (error) {
    if (currentSession) {
      setMyTokenStatus(error.message || "Failed to load API keys.", "error");
    }
  }
}

function renderMyToken() {
  const table = document.getElementById("my-token-table");
  if (!table) return;
  if (!currentSession || !currentSession.userId) {
    table.innerHTML = '<tr><td colspan="8" class="muted-row">Sign in required.</td></tr>';
    return;
  }
  if (!currentApiKeysLoaded) {
    table.innerHTML = '<tr><td colspan="8" class="muted-row">Loading...</td></tr>';
    return;
  }
  if (!currentApiKeysCache.length) {
    table.innerHTML = '<tr><td colspan="8" class="muted-row">No API keys.</td></tr>';
    return;
  }
  table.innerHTML = currentApiKeysCache.map((apiKey) => {
    const owner = `${apiKey.ownerSource || ""}/${apiKey.ownerUserId || ""}`.replace(/^\//, "");
    const scopes = Array.isArray(apiKey.scopes) && apiKey.scopes.length ? apiKey.scopes.join(", ") : "-";
    const id = Number(apiKey.id);
    return `
      <tr>
        <td>${escapeHtml(apiKey.domain || "")}</td>
        <td>${escapeHtml(apiKey.displayName || "-")}</td>
        <td>${escapeHtml(owner || currentOwnerLabel())}</td>
        <td>${escapeHtml(apiKey.status || "")}</td>
        <td><code>${escapeHtml(apiKey.tokenPrefix || "-")}</code></td>
        <td>${escapeHtml(scopes)}</td>
        <td>${escapeHtml(formatInstant(apiKey.updatedAt || apiKey.createdAt) || "-")}</td>
        <td>
          <div class="token-actions">
            <button class="secondary-button" type="button" data-token-reset="${id}">Reset</button>
            <button class="secondary-button token-danger-button" type="button" data-token-delete="${id}">Delete</button>
          </div>
        </td>
      </tr>
    `;
  }).join("");
  table.querySelectorAll("[data-token-reset]").forEach((button) => {
    button.addEventListener("click", () => resetCurrentApiKey(button.dataset.tokenReset));
  });
  table.querySelectorAll("[data-token-delete]").forEach((button) => {
    button.addEventListener("click", () => deleteCurrentApiKey(button.dataset.tokenDelete));
  });
}

async function createCurrentApiKey(event) {
  event.preventDefault();
  if (!currentSession || !currentSession.userId) {
    showWelcome();
    return;
  }
  const domain = document.getElementById("my-token-domain").value || "NpmToken";
  const displayNameInput = document.getElementById("my-token-display-name");
  const displayName = displayNameInput.value.trim();
  if (!displayName) {
    markMyTokenDisplayNameValidity(true);
    setMyTokenStatus("Display name is required.", "error");
    displayNameInput.focus();
    return;
  }
  markMyTokenDisplayNameValidity(false);
  setMyTokenBusy(true);
  setMyTokenStatus("Generating...");
  try {
    const res = await fetch("/internal/security/api-keys/current", {
      method: "POST",
      headers: { "Content-Type": "application/json", Accept: "application/json" },
      cache: "no-store",
      body: JSON.stringify({ domain, displayName, scopes: [] }),
    });
    if (res.status === 401 || res.status === 403) {
      expireCurrentSession();
      return;
    }
    if (res.status === 409) {
      clearMyTokenSecret();
      currentApiKeysLoaded = false;
      await loadCurrentApiKeys();
      if (!currentSession) return;
    }
    if (!res.ok) throw new Error(await responseMessage(res, `Failed to generate API key: ${res.status}`));
    const payload = await res.json();
    revealGeneratedToken(payload.token || "");
    currentApiKeysLoaded = false;
    await loadCurrentApiKeys();
    setMyTokenStatus("Generated.", "ok");
  } catch (error) {
    setMyTokenStatus(error.message || "Failed to generate API key.", "error");
  } finally {
    setMyTokenBusy(false);
  }
}

async function resetCurrentApiKey(id) {
  if (!id) return;
  setMyTokenBusy(true);
  setMyTokenStatus("Resetting...");
  try {
    const res = await fetch(`/internal/security/api-keys/current/${encodeURIComponent(id)}/reset`, {
      method: "POST",
      headers: { Accept: "application/json" },
      cache: "no-store",
    });
    if (res.status === 401 || res.status === 403) {
      expireCurrentSession();
      return;
    }
    if (!res.ok) throw new Error(await responseMessage(res, `Failed to reset API key: ${res.status}`));
    const payload = await res.json();
    revealGeneratedToken(payload.token || "");
    currentApiKeysLoaded = false;
    await loadCurrentApiKeys();
    setMyTokenStatus("Reset.", "ok");
  } catch (error) {
    setMyTokenStatus(error.message || "Failed to reset API key.", "error");
  } finally {
    setMyTokenBusy(false);
  }
}

async function deleteCurrentApiKey(id) {
  if (!id || !await window.kkrepoConfirmDelete({
    title: "Delete API key?",
    description: "Clients and CI jobs using this key will no longer be able to authenticate with it.",
    details: [{ label: "API key ID", value: String(id) }]
  })) return;
  setMyTokenBusy(true);
  setMyTokenStatus("Deleting...");
  try {
    const res = await fetch(`/internal/security/api-keys/current/${encodeURIComponent(id)}`, {
      method: "DELETE",
      headers: { Accept: "application/json" },
      cache: "no-store",
    });
    if (res.status === 401 || res.status === 403) {
      expireCurrentSession();
      return;
    }
    if (!res.ok) throw new Error(await responseMessage(res, `Failed to delete API key: ${res.status}`));
    clearMyTokenSecret();
    currentApiKeysLoaded = false;
    await loadCurrentApiKeys();
    setMyTokenStatus("Deleted.", "ok");
  } catch (error) {
    setMyTokenStatus(error.message || "Failed to delete API key.", "error");
  } finally {
    setMyTokenBusy(false);
  }
}

async function copyGeneratedToken() {
  if (!latestGeneratedApiToken) return;
  const button = document.getElementById("my-token-copy");
  await copyTextToClipboard(latestGeneratedApiToken);
  button.textContent = "Copied";
  setTimeout(() => { button.textContent = "Copy"; }, 1200);
}

function activateSearch(
    format = DEFAULT_SEARCH_FORMAT,
    syncHash = true,
    customFormat = activeCustomSearchFormat) {
  const normalized = normalizeSearchFormat(format);
  activeCustomSearchFormat = normalizeCustomSearchFormat(customFormat);
  if (syncHash) pushBrowseRoute(searchHash(normalized, "", activeCustomSearchFormat));
  setSearchSubnavOpen(true);
  switchView("search");
  selectSearchFormat(normalized, activeCustomSearchFormat);
  return normalized;
}

function showSearch(
    format = DEFAULT_SEARCH_FORMAT,
    syncHash = true,
    keyword = null,
    customFormat = activeCustomSearchFormat) {
  if (keyword !== null) document.getElementById("component-keyword").value = keyword;
  renderSearch(
      activateSearch(format, syncHash, customFormat),
      activeCustomSearchFormat);
}

function openSearchResult(component) {
  if (!component || !component.repository) return;
  showRepositoryTree(component.repository, true, componentBrowsePath(component), component.details?.sourceRepository || "");
}

function renderRepoList() {
  const filter = document.getElementById("repository-filter").value;
  const rows = sortRepositoryRows(repositoryRows(repositoriesCache, filter, false));
  restoreBrowseListLayout();
  updateRepositorySortHeaders();
  document.getElementById("repository-table").innerHTML = rows.map((repo) => {
    const clientUrl = repositoryClientUrl(repo);
    return `
    <tr data-repo="${repo.name}" class="repo-row">
      <td class="icon-column">${repoIcon(repo.type)}</td>
      <td>${repo.name}</td>
      <td>${repo.type}</td>
      <td>${formatBadge(repo.format)}</td>
      <td>${repo.status}</td>
      <td class="repo-url-cell">
        <div class="repo-url-content">
          <a class="repo-url-link" href="${escapeHtml(clientUrl)}" target="_blank" rel="noopener">${escapeHtml(clientUrl)}</a>
          <button type="button" class="repo-copy-button" data-repository-url="${escapeHtml(clientUrl)}" title="Copy repository URL" aria-label="Copy repository URL">${lucideIcon("copy")}</button>
        </div>
      </td>
    </tr>
  `;
  }).join("");
  document.querySelectorAll("#repository-table .repo-copy-button").forEach((button) => {
    button.addEventListener("click", async (event) => {
      event.stopPropagation();
      await copyRepositoryUrl(button);
    });
  });
  document.querySelectorAll("#repository-table tr.repo-row").forEach((tr) => {
    tr.addEventListener("click", (event) => {
      if (event.target.closest("button, a")) return;
      showRepositoryTree(tr.dataset.repo);
    });
  });
}

async function copyTextToClipboard(text) {
  if (navigator.clipboard && navigator.clipboard.writeText) {
    try {
      await navigator.clipboard.writeText(text);
      return;
    } catch {
      // Fall through to the legacy path when browser permissions block Clipboard API.
    }
  }
  const textarea = document.createElement("textarea");
  textarea.value = text;
  textarea.setAttribute("readonly", "");
  textarea.style.position = "fixed";
  textarea.style.opacity = "0";
  document.body.appendChild(textarea);
  textarea.select();
  document.execCommand("copy");
  textarea.remove();
}

async function copyRepositoryUrl(button) {
  const url = button.dataset.repositoryUrl;
  if (!url) return;
  if (button.copyResetTimer) clearTimeout(button.copyResetTimer);
  try {
    await copyTextToClipboard(url);
    button.classList.add("copied");
    button.classList.remove("copy-failed");
    button.innerHTML = lucideIcon("check");
    button.title = "Copied";
    button.setAttribute("aria-label", "Repository URL copied");
    announceRepositoryCopyStatus("Repository URL copied");
    button.copyResetTimer = setTimeout(() => resetRepositoryCopyButton(button), 1200);
  } catch {
    button.classList.add("copy-failed");
    button.classList.remove("copied");
    button.innerHTML = lucideIcon("x");
    button.title = "Copy failed";
    button.setAttribute("aria-label", "Unable to copy repository URL");
    announceRepositoryCopyStatus("Unable to copy repository URL");
    button.copyResetTimer = setTimeout(() => resetRepositoryCopyButton(button), 1400);
  }
}

function resetRepositoryCopyButton(button) {
  button.copyResetTimer = null;
  button.classList.remove("copied", "copy-failed");
  button.innerHTML = lucideIcon("copy");
  button.title = "Copy repository URL";
  button.setAttribute("aria-label", "Copy repository URL");
}

function announceRepositoryCopyStatus(message) {
  const status = document.getElementById("repository-copy-status");
  if (!status) return;
  status.textContent = "";
  requestAnimationFrame(() => { status.textContent = message; });
}

// --- tree view ---------------------------------------------------------------

function repoTopIcon() {
  return lucideIcon("database", "crumb-icon");
}

function repositoryFormatIcon(repo = currentRepository()) {
  return `<span class="format-logo crumb-format-logo format-logo-${formatIconName(repo?.format)}" aria-hidden="true"></span>`;
}

function renderTree() {
  const browseView = document.getElementById("browse-view");
  renderBrowseHeading();
  // Hide the repository list controls; the tree renders its own breadcrumb/action row.
  const origFrame = document.getElementById("repository-table").parentElement.parentElement;
  origFrame.style.display = "none";
  const tools = browseView.querySelector(".table-tools");
  if (tools) tools.style.display = "none";

  let drill = document.getElementById("browse-drill");
  if (!drill) {
    drill = document.createElement("div");
    drill.id = "browse-drill";
    browseView.appendChild(drill);
  }
  drill.innerHTML = `
    <div class="tree-header">
      <div class="tree-crumbs">
        ${repoTopIcon()}
        <button type="button" class="crumb crumb-browse" data-crumb-root="1">Browse</button>
        <span class="crumb-sep">/</span>
        ${repositoryFormatIcon()}
        <span class="crumb-current">${state.repo}</span>
      </div>
      <div class="tree-actions">
        <a class="tree-link" href="/service/rest/repository/browse/${encodeURIComponent(state.repo)}/" target="_blank">HTML View</a>
        <a class="tree-link" href="#" id="advanced-search-link">Advanced search…</a>
      </div>
    </div>
    <div class="browse-split">
      <div class="tree-left">
        <div class="tree-root" id="tree-root">Loading…</div>
      </div>
      <div class="split-handle" role="separator" aria-orientation="vertical" aria-label="Resize tree and detail panes" tabindex="0"></div>
      <aside class="detail-right" id="detail-right">
        <div class="detail-placeholder">Select a component or file in the tree to view details.</div>
      </aside>
    </div>
  `;
  initSplitResizer(drill.querySelector(".browse-split"));
  drill.querySelector(".crumb[data-crumb-root]").addEventListener("click", () => showRepositoryList());
  drill.querySelector("#advanced-search-link").addEventListener("click", (e) => {
    e.preventDefault();
    showSearch(currentRepository()?.format || DEFAULT_SEARCH_FORMAT);
  });
  ensureTreeLevelLoaded("", document.getElementById("tree-root"), 0).then(() => selectInitialTreePath());
}

// Drag (or arrow-key) the handle between tree and detail panes. The width is a per-browser
// preference only, so localStorage failures are ignored and the default 60% is used.
// The preferred percentage is kept separately from the effective (clamped) one so that the
// panes honour their minimum width again after the container shrinks or grows back.
const SPLIT_WIDTH_KEY = "kkrepo.browse.treePaneWidthPct";
const SPLIT_DEFAULT_PCT = 60;
const SPLIT_MIN_PANE_PX = 220;

function clampSplitPct(pct, totalPx) {
  const total = totalPx > 0 ? totalPx : 1;
  const min = Math.min(45, (SPLIT_MIN_PANE_PX / total) * 100);
  return Math.max(min, Math.min(100 - min, pct));
}

function initSplitResizer(split) {
  const handle = split?.querySelector(".split-handle");
  const tree = split?.querySelector(".tree-left");
  if (!handle || !tree) return;

  const splitWidth = () => split.getBoundingClientRect().width;
  const currentPct = () => (tree.getBoundingClientRect().width / (splitWidth() || 1)) * 100;

  let preferredPct = SPLIT_DEFAULT_PCT;
  try {
    const stored = parseFloat(localStorage.getItem(SPLIT_WIDTH_KEY));
    if (Number.isFinite(stored)) preferredPct = stored;
  } catch { /* ignore */ }

  // Renders the effective width for the current container size without touching the preference.
  const render = () => {
    const value = clampSplitPct(preferredPct, splitWidth());
    split.style.setProperty("--tree-pane-width", `${value}%`);
    handle.setAttribute("aria-valuenow", String(Math.round(value)));
    return value;
  };
  // Records a user-chosen width as the new preference, optionally persisting it.
  const setPreferred = (pct, persist) => {
    preferredPct = clampSplitPct(pct, splitWidth());
    render();
    if (persist) {
      try { localStorage.setItem(SPLIT_WIDTH_KEY, String(preferredPct)); } catch { /* ignore */ }
    }
  };
  render();

  // The tree is rebuilt on every repository render, so stop observing once this split is detached.
  if (typeof ResizeObserver === "function") {
    const observer = new ResizeObserver(() => {
      if (!split.isConnected) {
        observer.disconnect();
        return;
      }
      render();
    });
    observer.observe(split);
  }

  handle.addEventListener("pointerdown", (event) => {
    if (event.button !== 0) return;
    event.preventDefault();
    handle.setPointerCapture(event.pointerId);
    split.classList.add("is-resizing");
    const onMove = (e) => {
      const rect = split.getBoundingClientRect();
      setPreferred(((e.clientX - rect.left) / rect.width) * 100, false);
    };
    const onEnd = (e) => {
      handle.removeEventListener("pointermove", onMove);
      handle.removeEventListener("pointerup", onEnd);
      handle.removeEventListener("pointercancel", onEnd);
      try { handle.releasePointerCapture(e.pointerId); } catch { /* ignore */ }
      split.classList.remove("is-resizing");
      setPreferred(preferredPct, true);
    };
    handle.addEventListener("pointermove", onMove);
    handle.addEventListener("pointerup", onEnd);
    handle.addEventListener("pointercancel", onEnd);
  });

  handle.addEventListener("keydown", (event) => {
    if (event.key === "ArrowLeft") setPreferred(currentPct() - 2, true);
    else if (event.key === "ArrowRight") setPreferred(currentPct() + 2, true);
    else if (event.key === "Home" || event.key === "Enter") setPreferred(SPLIT_DEFAULT_PCT, true);
    else return;
    event.preventDefault();
  });
  handle.addEventListener("dblclick", () => setPreferred(SPLIT_DEFAULT_PCT, true));
}

async function loadAndRenderTreeLevel(path, mountEl, depth) {
  let entries;
  try {
    entries = await fetchChildren(state.repo, path);
  } catch (e) {
    mountEl.innerHTML = `<div class="tree-error">Failed to load: ${e.message}</div>`;
    return;
  }
  if (!entries.length) {
    mountEl.innerHTML = depth === 0
      ? '<div class="tree-empty">(empty)</div>'
      : '<div class="tree-empty-child">(empty)</div>';
    return;
  }
  const ul = document.createElement("ul");
  ul.className = depth === 0 ? "tree tree-root-ul" : "tree";
  for (const entry of entries) {
    ul.appendChild(buildTreeNode(entry));
  }
  mountEl.replaceChildren(ul);
}

async function ensureTreeLevelLoaded(path, mountEl, depth) {
  if (!mountEl) return false;
  if (mountEl.dataset.loaded) {
    const pending = treeMountLoads.get(mountEl);
    if (pending) await pending;
    return true;
  }
  mountEl.dataset.loaded = "1";
  mountEl.innerHTML = '<div class="tree-loading">Loading…</div>';
  const pending = loadAndRenderTreeLevel(path, mountEl, depth).finally(() => {
    treeMountLoads.delete(mountEl);
  });
  treeMountLoads.set(mountEl, pending);
  await pending;
  return true;
}

async function activateTreeBranch(entry, toggleExpand) {
  const expansion = toggleExpand();
  await showComponentDetail(entry);
  await expansion;
}

function buildTreeNode(entry) {
  const li = document.createElement("li");
  li.className = entry.leaf ? "tree-node leaf" : "tree-node branch";
  li.dataset.path = entry.path;
  treeNodeEntries.set(li, entry);

  const row = document.createElement("div");
  row.className = "tree-row";
  const key = `${state.repo}::${entry.path}`;
  const isExpanded = expanded.has(key);

  const toggle = document.createElement("button");
  toggle.type = "button";
  toggle.className = "tree-toggle";
  toggle.disabled = entry.leaf;
  if (entry.leaf) {
    toggle.setAttribute("aria-hidden", "true");
    toggle.tabIndex = -1;
  } else {
    setTreeToggleIcon(toggle, isExpanded);
  }
  row.appendChild(toggle);

  const icon = document.createElement("span");
  icon.className = "tree-icon-wrap";
  icon.innerHTML = entry.leaf ? iconForFile(entry.name) : iconForDir(entry.name);
  row.appendChild(icon);

  const label = document.createElement("span");
  label.className = "tree-label";
  label.textContent = entry.name;
  row.appendChild(label);

  if (entry.leaf) {
    label.classList.add("clickable");
    label.addEventListener("click", async () => {
      selectRow(row);
      syncTreePath(entry);
      await showAssetDetail(entry);
    });
  }

  li.appendChild(row);

  if (!entry.leaf) {
    const childMount = document.createElement("div");
    childMount.className = "tree-children";
    childMount.style.display = isExpanded ? "" : "none";
    li.appendChild(childMount);
    const ensureLoaded = async () => {
      await ensureTreeLevelLoaded(entry.path, childMount, 1);
    };
    const setExpanded = async (open) => {
      if (open) {
        expanded.add(key);
        setTreeToggleIcon(toggle, true);
        childMount.style.display = "";
        await ensureLoaded();
      } else {
        expanded.delete(key);
        setTreeToggleIcon(toggle, false);
        childMount.style.display = "none";
      }
    };
    const toggleExpand = () => setExpanded(!expanded.has(key));
    toggle.addEventListener("click", toggleExpand);
    label.classList.add("clickable");
    label.addEventListener("click", async () => {
      selectRow(row);
      syncTreePath(entry);
      await activateTreeBranch(entry, toggleExpand);
    });
    if (isExpanded) {
      ensureLoaded();
    }
  }

  return li;
}

function setTreeToggleIcon(toggle, open) {
  const label = open ? "Collapse folder" : "Expand folder";
  toggle.innerHTML = lucideIcon(open ? "minus" : "plus");
  toggle.title = label;
  toggle.setAttribute("aria-label", label);
}

function selectRow(row) {
  document.querySelectorAll(".tree-row.is-selected").forEach((el) => el.classList.remove("is-selected"));
  row.classList.add("is-selected");
}

function syncTreePath(entry) {
  if (!state.repo || !entry || !entry.path) return;
  state.path = entry.path;
  const target = `/browse/${repositoryBrowseHash(state.repo, entry.path, state.source)}`;
  const current = `${window.location.pathname}${window.location.search}${window.location.hash}`;
  if (current !== target) {
    window.history.replaceState(null, "", target);
  }
}

function parentTreePaths(path) {
  const parts = pathSegments(path);
  return parts.slice(0, -1).map((_, index) => parts.slice(0, index + 1).join("/"));
}

function pathSelectorValue(path) {
  if (window.CSS && typeof window.CSS.escape === "function") return window.CSS.escape(path);
  return String(path).replaceAll("\\", "\\\\").replaceAll('"', '\\"');
}

function centerTreeRow(row) {
  const tree = row?.closest?.(".tree-left");
  if (!tree) return;
  const treeRect = tree.getBoundingClientRect();
  const rowRect = row.getBoundingClientRect();
  const target = tree.scrollTop
    + rowRect.top + (rowRect.height / 2)
    - treeRect.top - (tree.clientHeight / 2);
  const maxScrollTop = Math.max(0, tree.scrollHeight - tree.clientHeight);
  tree.scrollTop = Math.min(maxScrollTop, Math.max(0, target));
}

async function selectInitialTreePath() {
  if (!state.path) return;
  await revealTreePath(state.path);
  const node = document.querySelector(`.tree-node[data-path="${pathSelectorValue(state.path)}"]`);
  const row = node?.querySelector(":scope > .tree-row");
  if (!row) return;
  selectRow(row);
  centerTreeRow(row);
  const entry = treeNodeEntries.get(node) || findCachedTreeEntry(state.path);
  if (!entry) return;
  if (entry.leaf) await showAssetDetail(entry);
  else await showComponentDetail(entry);
}

async function revealTreePath(path) {
  for (const parentPath of parentTreePaths(path)) {
    const key = `${state.repo}::${parentPath}`;
    expanded.add(key);
    const node = document.querySelector(`.tree-node[data-path="${pathSelectorValue(parentPath)}"]`);
    if (!node) return;
    const toggle = node.querySelector(":scope > .tree-row > .tree-toggle");
    const childMount = node.querySelector(":scope > .tree-children");
    if (!childMount) return;
    if (toggle) setTreeToggleIcon(toggle, true);
    childMount.style.display = "";
    await ensureTreeLevelLoaded(parentPath, childMount, 1);
  }
}

function findCachedTreeEntry(path) {
  for (const entries of treeCache.values()) {
    const match = entries.find((entry) => entry.path === path);
    if (match) return match;
  }
  return null;
}

function escapeHtml(value) {
  return (value ?? "").toString()
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;")
    .replaceAll('"', "&quot;");
}

function formatBytes(size) {
  if (size == null || isNaN(size)) return "";
  if (size < 1024) return `${size} B`;
  if (size < 1024 * 1024) return `${(size / 1024).toFixed(1)} KiB`;
  if (size < 1024 * 1024 * 1024) return `${(size / (1024 * 1024)).toFixed(1)} MiB`;
  return `${(size / (1024 * 1024 * 1024)).toFixed(2)} GiB`;
}

function formatBytesDetail(size) {
  if (size == null || isNaN(size)) return "-";
  return `${formatBytes(Number(size))} (${Number(size)} bytes)`;
}

function formatInstant(text) {
  if (!text) return "";
  try { return new Date(text).toLocaleString(); } catch { return text; }
}

function detailPaneMount() {
  return document.getElementById("detail-right");
}

function detailCrumb(iconSvg, text) {
  return `<div class="detail-crumb">${iconSvg}<span>${escapeHtml(text)}</span></div>`;
}

function detailHead(iconSvg, text, deleteEntry) {
  const deleteButton = canDeleteBrowseContent() && deleteEntry
    ? '<button type="button" class="detail-delete-button" id="browse-delete-button">Delete</button>'
    : "";
  return `<div class="detail-head-row">${detailCrumb(iconSvg, text)}${deleteButton}</div>`;
}

function kv(label, value, opts = {}) {
  const cls = opts.locked ? "kv-val kv-locked" : "kv-val";
  const inner = opts.raw ? value : escapeHtml(value);
  return `<div class="kv"><span class="kv-key">${escapeHtml(label)}</span><span class="${cls}">${inner}</span></div>`;
}

function maybeKv(label, value, opts = {}) {
  if (value === null || value === undefined || value === "") return "";
  return kv(label, value, opts);
}

function codeValue(value) {
  return value ? `<code>${escapeHtml(value)}</code>` : "-";
}

function shortDigest(value) {
  const text = value || "";
  if (text.startsWith("sha256:") && text.length > 26) {
    return `${text.slice(0, 19)}...${text.slice(-8)}`;
  }
  return text;
}

function parseGav(path) {
  const segments = (path || "").split("/").filter(Boolean);
  if (segments.length < 2) return null;
  const version = segments[segments.length - 1];
  const artifactId = segments[segments.length - 2];
  const groupId = segments.slice(0, segments.length - 2).join(".");
  return { groupId, artifactId, version };
}

function colorizeSnippet(text) {
  return escapeHtml(text)
    .replace(/(&lt;\/?)([a-zA-Z][\w.-]*)/g, '$1<span class="x-tag">$2</span>');
}

function usageSnippet(displayName, snippetText, description = "") {
  return { displayName, snippetText, description };
}

function renderSummaryRows(rows) {
  return rows.map((row) => kv(row[0], row[1], row[2] || {})).join("");
}

function formatAttributeValue(value) {
  if (value == null) return "";
  if (Array.isArray(value)) return value.join(", ");
  if (typeof value === "object") return JSON.stringify(value);
  return String(value);
}

function renderAttributeGroup(title, values) {
  const entries = Object.entries(values || {}).filter(([, value]) => value !== null && value !== undefined);
  if (!entries.length) return "";
  return `
    <div class="attr-group">
      <div class="attr-group-title">${escapeHtml(title)}</div>
      ${entries.map(([key, value]) => kv(key, formatAttributeValue(value))).join("")}
    </div>`;
}

function renderAttributesSection(detail, opts = {}) {
  if (!detail) return "";
  const body = [
    renderAttributeGroup("Checksum", detail.checksum),
    renderAttributeGroup("Content", detail.content),
    opts.hideDocker ? "" : renderAttributeGroup("Docker", detail.docker),
    renderAttributeGroup("Npm", detail.npm),
    renderAttributeGroup("OHPM", detail.ohpm),
    renderAttributeGroup("Pub", detail.pub),
    renderAttributeGroup("Composer", detail.composer),
    renderAttributeGroup("Conda", detail.conda),
    renderAttributeGroup("Alpine", detail.alpine),
    renderAttributeGroup("R / CRAN", detail.r),
    renderAttributeGroup("Hugging Face", detail.huggingface),
    renderAttributeGroup("Swift", detail.swift),
    renderAttributeGroup("Ansible Galaxy", detail.ansible),
    renderAttributeGroup("Provenance", detail.provenance),
  ].filter(Boolean).join("");
  if (!body) return "";
  return `
      <section class="panel">
        <header class="panel-head">Attributes</header>
        <div class="panel-body attr-panel">
          ${body}
        </div>
      </section>`;
}

function renderUsageSection(snippets) {
  if (!snippets || !snippets.length) return "";
  const first = snippets[0];
  return `
      <section class="panel">
        <header class="panel-head">Usage</header>
        <div class="panel-body">
          <div class="usage-row">
            <select class="usage-pick" id="usage-pick">
              ${snippets.map((snippet, index) =>
                `<option value="${index}">${escapeHtml(snippet.displayName)}</option>`).join("")}
            </select>
            <button type="button" class="usage-copy" id="usage-copy" title="Copy" aria-label="Copy usage snippet">${lucideIcon("copy")}</button>
          </div>
          <p class="usage-hint" id="usage-hint">${escapeHtml(first.description || "")}</p>
          <pre class="snippet"><code id="usage-snippet">${colorizeSnippet(first.snippetText)}</code></pre>
        </div>
      </section>`;
}

function bindUsageControls(mount, snippets) {
  if (!snippets || !snippets.length) return;
  const pick = mount.querySelector("#usage-pick");
  const code = mount.querySelector("#usage-snippet");
  const hint = mount.querySelector("#usage-hint");
  const copy = mount.querySelector("#usage-copy");
  if (!pick || !code || !hint || !copy) return;
  const selected = () => snippets[Number(pick.value)] || snippets[0];
  pick.addEventListener("change", () => {
    const snippet = selected();
    code.innerHTML = colorizeSnippet(snippet.snippetText);
    hint.textContent = snippet.description || "";
  });
  copy.addEventListener("click", async () => {
    try {
      await navigator.clipboard.writeText(selected().snippetText);
      copy.classList.add("copied");
      copy.innerHTML = lucideIcon("check");
      copy.title = "Copied";
      copy.setAttribute("aria-label", "Usage snippet copied");
      setTimeout(() => {
        copy.classList.remove("copied");
        copy.innerHTML = lucideIcon("copy");
        copy.title = "Copy";
        copy.setAttribute("aria-label", "Copy usage snippet");
      }, 1200);
    } catch {
      /* clipboard blocked */
    }
  });
}

function bindDeleteControl(mount, entry) {
  const button = mount.querySelector("#browse-delete-button");
  if (!button || !entry) return;
  button.addEventListener("click", () => deleteBrowseEntry(entry, button));
}

async function deleteBrowseEntry(entry, button) {
  if (!entry || !entry.path || !state.repo) return;
  if (canDeleteBrowseDirectory(entry)) return previewDirectoryDeletion(entry, button);
  if (!entry.leaf && !canDeleteBrowseComponentDirectory(entry)) return;
  const repository = state.repo;
  const sourceRepository = entry.sourceRepository || repository;
  const path = entry.path;
  const description = currentRepository()?.format === "gitlfs"
    ? "Deleting this LFS object may break checkouts of Git commits that reference it."
    : currentRepository()?.format === "ohpm"
      ? "This unpublishes the selected package or version, including its HAR, paired HSP and distribution tags. Existing installations may no longer be reproducible."
    : entry.leaf
      ? "The selected file will be removed. Depending on the package format, associated files may also be deleted. Builds and clients that depend on them may fail."
      : "The selected component and its associated files will be removed. Builds and clients that depend on them may fail.";
  if (!await window.kkrepoConfirmDelete({
    title: entry.leaf ? "Delete file?" : "Delete component?",
    description,
    details: [{ label: "Repository", value: sourceRepository }, { label: "Path", value: path }]
  })) return;
  if (state.repo !== repository || state.path !== path || !button.isConnected) return;
  button.disabled = true;
  const originalText = button.textContent;
  button.textContent = "Deleting";
  const params = new URLSearchParams({ path });
  if (entry.sourceRepository) params.set("source", entry.sourceRepository);
  try {
    const res = await fetch(`/internal/browse/${encodeURIComponent(repository)}?${params.toString()}`, {
      method: "DELETE",
      headers: { Accept: "application/json" },
      cache: "no-store",
    });
    if (res.status === 401) {
      sessionStorage.removeItem(AUTH_SNAPSHOT_KEY);
      window.location.href = "/browse/#browse/welcome";
      return;
    }
    if (!res.ok) {
      throw new Error(await deleteError(res));
    }
    await refreshTreeAfterDeletion(repository, entry);
  } catch (error) {
    button.disabled = false;
    button.textContent = originalText;
    window.alert(`Delete failed: ${error.message}`);
  }
}

async function previewDirectoryDeletion(entry, button) {
  if (!canDeleteBrowseDirectory(entry)) return;
  const repository = state.repo;
  const originalText = button.textContent;
  button.disabled = true;
  button.textContent = "Reviewing…";
  try {
    const params = new URLSearchParams({ path: entry.path });
    const response = await fetch(`/internal/browse/${encodeURIComponent(repository)}/directory-deletion?${params}`, {
      headers: { Accept: "application/json" }, cache: "no-store",
    });
    if (response.status === 401) {
      sessionStorage.removeItem(AUTH_SNAPSHOT_KEY);
      window.location.href = "/browse/#browse/welcome";
      return;
    }
    if (!response.ok) throw new Error(await deleteError(response));
    const preview = await response.json();
    if (state.repo !== repository || state.path !== entry.path) return;
    showDirectoryDeletionDialog(repository, entry, preview, button);
  } catch (error) {
    window.alert(`Cannot delete directory: ${error.message}`);
  } finally {
    button.disabled = false;
    button.textContent = originalText;
  }
}

function showDirectoryDeletionDialog(repository, entry, preview, trigger) {
  const dialog = document.createElement("dialog");
  dialog.className = "kk-confirm-dialog directory-delete-dialog";
  dialog.setAttribute("aria-labelledby", "directory-delete-title");
  dialog.setAttribute("aria-describedby", "directory-delete-warning");
  dialog.innerHTML = `
    <form>
      <div class="kk-confirm-heading">
        <span class="kk-confirm-icon lucide-icon icon-triangle-alert" aria-hidden="true"></span>
        <h2 id="directory-delete-title">Delete directory contents?</h2>
      </div>
      <dl class="kk-confirm-details">
        <dt>Repository</dt><dd><code data-i18n-skip>${escapeHtml(repository)}</code></dd>
        <dt>Directory</dt><dd><code data-i18n-skip>${escapeHtml(preview.path)}</code></dd>
        <dt>Contents</dt><dd><strong>${preview.assetCount}</strong> <span>${preview.assetCount === 1 ? "file" : "files"}</span> ·
          <strong>${preview.componentCount}</strong> <span>${preview.componentCount === 1 ? "component" : "components"}</span> · ${formatBytes(preview.estimatedBytes)}</dd>
      </dl>
      <p>The selected files will be deleted, including files in subdirectories.</p>
      <p id="directory-delete-warning" class="kk-confirm-warning">Deletion is permanent. This action cannot be undone.</p>
      ${preview.metadataAssetCount ? `<p><strong>${preview.metadataAssetCount}</strong> <span>generated metadata files may remain or be regenerated by the package protocol.</span></p>` : ""}
      <details><summary>Review all affected paths</summary>
        <ul class="directory-delete-paths">${preview.items.map((item) => `<li><code data-i18n-skip>${escapeHtml(item.path)}</code>${item.action === "PROTOCOL_METADATA" ? " <span>(protocol metadata)</span>" : ""}</li>`).join("")}</ul>
      </details>
      <label for="directory-delete-confirmation">Type the exact directory path to confirm:</label>
      <input id="directory-delete-confirmation" type="text" autocomplete="off" spellcheck="false" required>
      <p class="directory-delete-error" role="alert"></p>
      <div class="kk-confirm-actions directory-delete-actions">
        <button type="button" class="kk-confirm-cancel" data-delete-cancel autofocus>Cancel</button>
        <button type="button" class="kk-confirm-cancel" data-delete-refresh hidden>Review again</button>
        <button type="submit" class="kk-confirm-delete" data-delete-confirm disabled>Delete files</button>
      </div>
    </form>`;
  document.body.appendChild(dialog);
  const input = dialog.querySelector("input");
  const confirm = dialog.querySelector("[data-delete-confirm]");
  const cancel = dialog.querySelector("[data-delete-cancel]");
  const refresh = dialog.querySelector("[data-delete-refresh]");
  const error = dialog.querySelector(".directory-delete-error");
  let deleting = false;
  let invalidated = false;
  const navigate = () => { if (!deleting) dialog.close(); };
  window.addEventListener("hashchange", navigate);
  window.addEventListener("pagehide", navigate);
  input.addEventListener("input", () => {
    confirm.disabled = deleting || invalidated || input.value !== preview.path;
  });
  cancel.addEventListener("click", () => dialog.close());
  dialog.addEventListener("cancel", (event) => { if (deleting) event.preventDefault(); });
  dialog.addEventListener("close", () => {
    window.removeEventListener("hashchange", navigate);
    window.removeEventListener("pagehide", navigate);
    dialog.remove();
    if (trigger.isConnected) trigger.focus({ preventScroll: true });
  });
  refresh.addEventListener("click", () => {
    dialog.close();
    if (state.repo === repository && state.path === entry.path) previewDirectoryDeletion(entry, trigger);
  });
  dialog.querySelector("form").addEventListener("submit", async (event) => {
    event.preventDefault();
    if (deleting || invalidated || input.value !== preview.path) return;
    // Capture the repository and path from the reviewed preview, never from changing navigation.
    deleting = true;
    confirm.disabled = true;
    cancel.disabled = true;
    input.disabled = true;
    confirm.textContent = "Deleting…";
    error.textContent = "";
    try {
      const response = await fetch(`/internal/browse/${encodeURIComponent(repository)}/directory-deletion`, {
        method: "POST",
        headers: { Accept: "application/json", "Content-Type": "application/json" },
        body: JSON.stringify({ path: preview.path, confirmationPath: input.value, selectionToken: preview.selectionToken }),
      });
      if (response.status === 401) {
        sessionStorage.removeItem(AUTH_SNAPSHOT_KEY);
        dialog.close();
        window.location.href = "/browse/#browse/welcome";
        return;
      }
      if (!response.ok) throw new Error(await deleteError(response));
      dialog.close();
      try {
        await refreshTreeAfterDeletion(repository, entry);
      } catch (refreshFailure) {
        window.alert(`Directory deleted, but Browse could not refresh: ${refreshFailure.message}. Reload the page.`);
      }
    } catch (failure) {
      // An ambiguous network failure may follow a committed deletion. Always require a fresh
      // preview before retrying, including when the server rejects a changed selection (409).
      invalidated = true;
      error.textContent = failure.message;
      refresh.hidden = false;
    } finally {
      deleting = false;
      cancel.disabled = false;
      confirm.textContent = "Delete files";
    }
  });
  window.kkrepoI18n?.apply(dialog);
  dialog.showModal();
  cancel.focus();
}

async function refreshTreeAfterDeletion(repository, entry) {
  treeCache.clear();
  const deletedKey = `${repository}::${entry.path}`;
  for (const key of Array.from(expanded)) {
    if (key === deletedKey || key.startsWith(`${deletedKey}/`)) expanded.delete(key);
  }
  if (state.repo !== repository) return;
  const tree = document.querySelector(".tree-left");
  const root = document.getElementById("tree-root");
  if (!tree || !root) return;
  const position = { top: tree.scrollTop, left: tree.scrollLeft };
  const selectedPath = state.path;
  const oldMinHeight = root.style.minHeight;
  // Preserve the scroll extent while expanded branches are being reloaded asynchronously.
  root.style.minHeight = `${root.scrollHeight}px`;
  try {
    await loadAndRenderTreeLevel("", root, 0);
    await settleExpandedTreeLoads(root);
    if (state.repo !== repository || !root.isConnected) return;
    if (state.path === selectedPath) {
      let path = selectedPath;
      let node;
      while (path && !(node = root.querySelector(`.tree-node[data-path="${pathSelectorValue(path)}"]`))) {
        path = pathSegments(path).slice(0, -1).join("/");
      }
      if (node) {
        const selectedEntry = treeNodeEntries.get(node);
        selectRow(node.querySelector(":scope > .tree-row"));
        syncTreePath(selectedEntry);
        if (selectedEntry.leaf) await showAssetDetail(selectedEntry);
        else await showComponentDetail(selectedEntry);
      } else {
        state.path = "";
        window.history.replaceState(null, "", `/browse/${repositoryBrowseHash(repository, "", state.source)}`);
        detailPaneMount().innerHTML = '<div class="detail-placeholder">Select a component or file in the tree to view details.</div>';
      }
    }
  } finally {
    root.style.minHeight = oldMinHeight;
    if (state.repo === repository && root.isConnected) {
      tree.scrollTop = position.top;
      tree.scrollLeft = position.left;
    }
  }
}

async function settleExpandedTreeLoads(root) {
  const pending = Array.from(root.querySelectorAll(".tree-children"))
    .map((mount) => treeMountLoads.get(mount)).filter(Boolean);
  if (!pending.length) return;
  await Promise.all(pending);
  await settleExpandedTreeLoads(root);
}

async function deleteError(response) {
  const text = await response.text();
  if (!text) return `HTTP ${response.status}`;
  try {
    const json = JSON.parse(text);
    return json.message || json.error || text;
  } catch (_) {
    return text;
  }
}

function renderDetailPane({ crumbIcon, crumbText, summaryRows, snippets, deleteEntry }) {
  const mount = detailPaneMount();
  if (!mount) return;
  mount.innerHTML = `
    <div class="detail-pane">
      ${detailHead(crumbIcon, crumbText, deleteEntry)}
      <button type="button" class="analyze-btn">${lucideIcon("settings")} Analyze application</button>
      <section class="panel">
        <header class="panel-head">Summary</header>
        <div class="panel-body">
          ${renderSummaryRows(summaryRows)}
        </div>
      </section>
      ${renderUsageSection(snippets)}
    </div>`;
  bindUsageControls(mount, snippets);
  bindDeleteControl(mount, deleteEntry);
}

function pathSegments(path) {
  return (path || "").split("/").filter(Boolean);
}

function latestVersion(versions) {
  return versions
    .filter(Boolean)
    .sort((a, b) => a.localeCompare(b, undefined, { numeric: true, sensitivity: "base" }))
    .at(-1) || "";
}

function hasDirectoryUsage(entry) {
  const repo = currentRepository();
  if (!repo || entry.leaf) return false;
  const parts = pathSegments(entry.path);
  if (repo.format === "pypi") {
    return parts.length >= 1 && parts[0] !== "simple";
  }
  if (repo.format === "npm") {
    return Boolean(npmPackageName(entry.path));
  }
  if (repo.format === "cargo") {
    return Boolean(cargoCoordinates(entry).name);
  }
  if (repo.format === "go") {
    return goModulePath(entry.path) === entry.path;
  }
  if (repo.format === "pub") {
    return Boolean(pubCoordinates(entry).name);
  }
  if (repo.format === "composer") {
    const reserved = new Set(["p2", "providers", "packages", "_composer"]);
    return (parts.length === 2 || parts.length === 3) && !reserved.has(parts[0]);
  }
  if (repo.format === "terraform") {
    return parts[0] === "v1";
  }
  return false;
}

function mavenUsageDetail(entry) {
  const gav = parseGav(entry.path);
  if (!gav) return null;
  const { groupId, artifactId, version } = gav;
  const mavenSnippet =
`<dependency>
    <groupId>${groupId}</groupId>
    <artifactId>${artifactId}</artifactId>
    <version>${version}</version>
</dependency>`;
  const gradleSnippet = `implementation '${groupId}:${artifactId}:${version}'`;
  const gradleKtsSnippet = `implementation("${groupId}:${artifactId}:${version}")`;
  const sbtSnippet = `libraryDependencies += "${groupId}" % "${artifactId}" % "${version}"`;
  const ivySnippet = `<dependency org="${groupId}" name="${artifactId}" rev="${version}" />`;
  return {
    crumbText: entry.path,
    summaryRows: [
      ["Repository", state.repo],
      ["Format", "maven2"],
      ["Group", groupId],
      ["Name", artifactId],
      ["Version", version],
      ["Most popular version", "", { locked: true }],
      ["Age", "", { locked: true }],
      ["Popularity", "", { locked: true }],
    ],
    snippets: [
      usageSnippet("Apache Maven", mavenSnippet, "Insert this snippet into your pom.xml"),
      usageSnippet("Gradle Groovy DSL", gradleSnippet, "Add to dependencies { } in build.gradle"),
      usageSnippet("Gradle Kotlin DSL", gradleKtsSnippet, "Add to dependencies { } in build.gradle.kts"),
      usageSnippet("Apache Ivy", ivySnippet, "Insert into ivy.xml <dependencies>"),
      usageSnippet("sbt", sbtSnippet, "Add to build.sbt"),
    ],
  };
}

async function pypiUsageDetail(entry) {
  const parts = pathSegments(entry.path);
  if (!parts.length || parts[0] === "simple") return null;
  const name = parts[0];
  const children = !entry.leaf && parts.length === 1 ? await fetchChildren(state.repo, entry.path) : [];
  const version = parts[1] || latestVersion(children.filter((child) => !child.leaf).map((child) => child.name));
  const pin = version ? `${name}==${version}` : name;
  return {
    crumbText: entry.path,
    summaryRows: [
      ["Repository", state.repo],
      ["Format", "pypi"],
      ["Name", name],
      ["Version", version || "latest"],
      ["Most popular version", "", { locked: true }],
      ["Age", "", { locked: true }],
      ["Popularity", "", { locked: true }],
    ],
    snippets: [
      usageSnippet("pip", `pip install ${pin}`),
      usageSnippet("easy_install", `easy_install ${pin}`),
      usageSnippet("pipenv", `pipenv install ${pin}`),
      usageSnippet("requirements.txt", version ? `${name} == ${version}` : name),
    ],
  };
}

function npmPackageName(path) {
  const clean = (path || "").split("/-/")[0];
  const parts = pathSegments(clean);
  if (!parts.length) return "";
  if (parts[0].startsWith("@")) {
    return parts.length >= 2 ? `${parts[0]}/${parts[1]}` : "";
  }
  return parts[0];
}

function npmVersionFromTarball(path, packageName) {
  const filename = pathSegments(path).at(-1) || "";
  if (!filename.endsWith(".tgz")) return "";
  const base = filename.slice(0, -4);
  const packageBase = pathSegments(packageName).at(-1) || packageName;
  const prefix = `${packageBase}-`;
  return base.startsWith(prefix) ? base.slice(prefix.length) : "";
}

async function npmUsageDetail(entry) {
  const name = npmPackageName(entry.path);
  if (!name) return null;
  let version = npmVersionFromTarball(entry.path, name);
  if (!version && !entry.leaf) {
    const children = await fetchChildren(state.repo, name);
    version = latestVersion(children
      .filter((child) => child.leaf)
      .map((child) => npmVersionFromTarball(child.path, name)));
  }
  const installTarget = version ? `${name}@${version}` : name;
  return {
    crumbText: entry.path,
    summaryRows: [
      ["Repository", state.repo],
      ["Format", "npm"],
      ["Name", name],
      ["Version", version || "latest"],
      ["Most popular version", "", { locked: true }],
      ["Age", "", { locked: true }],
      ["Popularity", "", { locked: true }],
    ],
    snippets: [
      usageSnippet("npm", `npm install ${installTarget}`, "Install runtime dependency"),
      usageSnippet("Yarn", `yarn add ${installTarget}`, "Install runtime dependency"),
      usageSnippet("package.json", `"${name}": "${version || "latest"}"`,
        "Install runtime dependency to the package.json dependencies section"),
    ],
  };
}

function cargoCoordinates(entry) {
  const parts = pathSegments(entry.path);
  if (!parts.length || parts[0] === "config.json") {
    return { name: "", version: "" };
  }
  if (parts[0] === "crates" && parts.length >= 2) {
    const name = parts[1] || "";
    let version = parts[2] || "";
    const file = parts.at(-1) || "";
    if (!version && file.endsWith(".crate")) {
      version = cargoVersionFromCrateFile(file, name);
    }
    return { name, version };
  }
  if (parts[0] === "api" && parts[1] === "v1" && parts[2] === "crates") {
    return { name: parts[3] || "", version: parts[4] || "" };
  }
  const leaf = parts.at(-1) || "";
  return parts.join("/") === cargoIndexPathForCrate(leaf)
    ? { name: leaf, version: "" }
    : { name: "", version: "" };
}

function cargoVersionFromCrateFile(filename, crateName) {
  if (!filename || !filename.endsWith(".crate")) return "";
  const base = filename.slice(0, -".crate".length);
  const prefix = `${crateName}-`;
  return base.startsWith(prefix) ? base.slice(prefix.length) : "";
}

function cargoIndexPathForCrate(crateName) {
  const name = String(crateName || "").toLowerCase();
  if (!/^[a-z0-9_-]+$/.test(name)) return "";
  if (name.length === 1) return `1/${name}`;
  if (name.length === 2) return `2/${name}`;
  if (name.length === 3) return `3/${name[0]}/${name}`;
  return `${name.slice(0, 2)}/${name.slice(2, 4)}/${name}`;
}

function cargoSourceName(repoName) {
  return (repoName || "kkrepo")
    .replace(/[^A-Za-z0-9_-]+/g, "-")
    .replace(/^-+|-+$/g, "") || "kkrepo";
}

function tomlString(value) {
  return `"${String(value || "").replaceAll("\\", "\\\\").replaceAll('"', '\\"')}"`;
}

function cargoSourceTable(sourceName) {
  return /^[A-Za-z0-9_-]+$/.test(sourceName) ? sourceName : tomlString(sourceName);
}

async function latestCargoVersion(cratePath) {
  try {
    const children = await fetchChildren(state.repo, cratePath);
    return latestVersion(children
      .filter((child) => !child.leaf)
      .map((child) => child.name));
  } catch {
    return "";
  }
}

async function cargoUsageDetail(entry) {
  const coordinates = cargoCoordinates(entry);
  if (!coordinates.name) return null;
  const name = coordinates.name;
  const cratePath = `crates/${name}`;
  const version = coordinates.version || (!entry.leaf && entry.path === cratePath
    ? await latestCargoVersion(cratePath)
    : "");
  const sourceName = cargoSourceName(state.repo);
  const sourceTable = cargoSourceTable(sourceName);
  const repoUrl = repositoryBaseUrl();
  const registryUrl = `sparse+${repoUrl}`;
  const addTarget = version ? `${name}@${version}` : name;
  const dependency = version ? `${name} = "${version}"` : `${name} = "*"`;
  const alternateDependency = version
    ? `${name} = { version = "${version}", registry = "${sourceName}" }`
    : `${name} = { version = "*", registry = "${sourceName}" }`;
  return {
    crumbText: entry.path,
    summaryRows: [
      ["Repository", state.repo],
      ["Format", "cargo"],
      ["Name", name],
      ["Version", version || "latest"],
      ["Registry URL", repoUrl],
    ],
    snippets: [
      usageSnippet(".cargo/config.toml", `[source.crates-io]
replace-with = "${sourceName}"

[source.${sourceTable}]
registry = "${registryUrl}"`, "Route crates.io dependencies through this repository"),
      usageSnippet("cargo add", `cargo add ${addTarget}`),
      usageSnippet("Cargo.toml", dependency),
      usageSnippet("Named registry config", `[registries.${sourceTable}]
index = "${registryUrl}"`, "Add to .cargo/config.toml when using this repository as an explicit registry"),
      usageSnippet("Cargo.toml registry", alternateDependency),
    ],
  };
}

function helmChartFromAsset(name) {
  if (!/\.t(?:ar\.)?gz$/i.test(name || "")) return null;
  const base = name.replace(/\.t(?:ar\.)?gz$/i, "");
  const match = base.match(/^(.+)-((?:v)?\d.*)$/);
  if (!match) return null;
  return { name: match[1], version: match[2] };
}

function releaseName(chartName) {
  return (chartName || "release").toLowerCase().replace(/[^a-z0-9-]+/g, "-").replace(/^-|-$/g, "") || "release";
}

async function helmUsageDetail(entry) {
  const chart = helmChartFromAsset(entry.name);
  if (!chart) return null;
  const repoUrl = repositoryBaseUrl();
  return {
    crumbText: entry.path,
    summaryRows: [
      ["Repository", state.repo],
      ["Format", "helm"],
      ["Name", chart.name],
      ["Version", chart.version],
      ["Repository URL", repoUrl],
    ],
    snippets: [
      usageSnippet("helm repo add", `helm repo add ${state.repo} ${repoUrl}`),
      usageSnippet("helm install", `helm install ${releaseName(chart.name)} ${chart.name} --repo ${repoUrl} --version ${chart.version}`),
      usageSnippet("Chart.yaml", `dependencies:
  - name: ${chart.name}
    version: ${chart.version}
    repository: ${repoUrl}`),
    ],
  };
}

function goModulePath(path) {
  const marker = "/@v/";
  if ((path || "").includes(marker)) return path.slice(0, path.indexOf(marker));
  if ((path || "").endsWith("/@latest")) return path.slice(0, -"/@latest".length);
  const parts = pathSegments(path);
  if (parts.length < 2 || parts.includes("@v")) return "";
  return parts.join("/");
}

function goVersionFromPath(path) {
  const filename = pathSegments(path).at(-1) || "";
  const match = filename.match(/^(v[^/]+)\.(?:info|mod|zip)$/);
  return match ? match[1] : "";
}

async function latestGoVersion(modulePath) {
  try {
    const children = await fetchChildren(state.repo, `${modulePath}/@v`);
    return latestVersion(children.map((child) => goVersionFromPath(child.path)));
  } catch {
    return "";
  }
}

async function goUsageDetail(entry) {
  const modulePath = goModulePath(entry.path);
  if (!modulePath) return null;
  const version = goVersionFromPath(entry.path) || await latestGoVersion(modulePath);
  const repoUrl = repositoryBaseUrl();
  const target = `${modulePath}@${version || "latest"}`;
  const snippets = [
    usageSnippet("go get", `GOPROXY=${repoUrl} go get ${target}`),
    usageSnippet("go env", `go env -w GOPROXY=${repoUrl},direct`),
  ];
  if (version) {
    snippets.push(usageSnippet("go.mod", `require ${modulePath} ${version}`));
  }
  return {
    crumbText: entry.path,
    summaryRows: [
      ["Repository", state.repo],
      ["Format", "go"],
      ["Name", modulePath],
      ["Version", version || "latest"],
      ["Repository URL", repoUrl],
    ],
    snippets,
  };
}

function pubVersionFromArchiveFile(filename, packageName) {
  if (!filename || !filename.endsWith(".tar.gz")) return "";
  const base = filename.slice(0, -".tar.gz".length);
  const prefix = `${packageName}-`;
  if (base.startsWith(prefix)) return base.slice(prefix.length);
  return base === packageName ? "" : base;
}

function pubCoordinates(entry) {
  const parts = pathSegments(entry.path);
  if (!parts.length) return { name: "", version: "" };
  if (parts[0] === "packages") {
    const name = parts[1] || "";
    if (parts[2] !== "versions") return { name, version: "" };
    const file = parts[3] || "";
    return { name, version: file.endsWith(".tar.gz") ? file.slice(0, -".tar.gz".length) : "" };
  }
  if (parts[0] === "api" && parts[1] === "archives") {
    const file = parts[2] || "";
    const base = file.endsWith(".tar.gz") ? file.slice(0, -".tar.gz".length) : "";
    const separator = base.indexOf("-");
    return separator > 0 ? { name: base.slice(0, separator), version: base.slice(separator + 1) } : { name: "", version: "" };
  }
  const name = parts[0] || "";
  if (!name || name === "api") return { name: "", version: "" };
  const version = parts[1] || "";
  const file = parts[2] || "";
  if (file === "version.json") return { name, version };
  if (file.endsWith(".tar.gz")) return { name, version: pubVersionFromArchiveFile(file, name) || version };
  return { name, version: parts.length >= 2 ? version : "" };
}

async function latestPubVersion(entry, packageName) {
  const parts = pathSegments(entry.path);
  const candidates = [];
  if (parts[0] === "packages" && packageName) {
    candidates.push(`packages/${packageName}/versions`);
  }
  if (parts.length === 1 && packageName) {
    candidates.push(packageName);
  }
  if (parts.length === 2 && parts[0] === packageName) {
    return parts[1] || "";
  }
  for (const path of candidates) {
    try {
      const children = await fetchChildren(state.repo, path);
      const versions = children.map((child) => {
        if (child.leaf) return pubCoordinates(child).version;
        return child.name;
      });
      const latest = latestVersion(versions);
      if (latest) return latest;
    } catch {
      // Leave version blank when browse children are unavailable.
    }
  }
  return "";
}

async function pubUsageDetail(entry) {
  const coordinates = pubCoordinates(entry);
  if (!coordinates.name) return null;
  const name = coordinates.name;
  const version = coordinates.version || (!entry.leaf ? await latestPubVersion(entry, name) : "");
  const repoUrl = repositoryBaseUrl();
  const dependencyVersion = version || "any";
  const addTarget = version ? `${name}:${version}` : name;
  return {
    crumbText: entry.path,
    summaryRows: [
      ["Repository", state.repo],
      ["Format", "pub"],
      ["Name", name],
      ["Version", version || "latest"],
      ["Repository URL", repoUrl],
    ],
    snippets: [
      usageSnippet("pubspec.yaml", `dependencies:
  ${name}:
    hosted:
      url: ${repoUrl}
      name: ${name}
    version: ${dependencyVersion}`, "Declare a dependency from this hosted Pub repository"),
      usageSnippet("dart pub add", `dart pub add ${addTarget} --hosted-url ${repoUrl}`),
      usageSnippet("PUB_HOSTED_URL", `PUB_HOSTED_URL=${repoUrl} dart pub get`),
      usageSnippet("publish_to", `publish_to: ${repoUrl}`),
    ],
  };
}

function composerCoordinates(entry, detail = null) {
  const composer = detail?.composer || {};
  let name = composer.package_name || "";
  let version = composer.version || "";
  const parts = pathSegments(entry.path);
  if (!name) {
    if (parts[0] === "p2" && parts.length >= 3) {
      const file = parts.at(-1) || "";
      const packageLeaf = file.replace(/~dev\.json$|\.json$/, "");
      name = `${parts.slice(1, -1).join("/")}/${packageLeaf}`;
    } else if (parts.length >= 2 && !["p2", "providers", "packages", "_composer"].includes(parts[0])) {
      name = `${parts[0]}/${parts[1]}`;
      if (!version && parts.length >= 3) version = parts[2];
    }
  }
  return { name, version };
}

function composerRepositoryKey(repoName) {
  return String(repoName || "kkrepo").replace(/[^A-Za-z0-9_.-]+/g, "-") || "kkrepo";
}

function composerUsageDetail(entry, detail = null) {
  const coordinates = composerCoordinates(entry, detail);
  if (!coordinates.name) return null;
  const repoUrl = repositoryBaseUrl();
  const requirement = coordinates.version
    ? `${coordinates.name}:${coordinates.version}`
    : coordinates.name;
  const constraint = coordinates.version || "*";
  const repositoryKey = composerRepositoryKey(state.repo);
  return {
    crumbText: entry.path,
    summaryRows: [
      ["Repository", state.repo],
      ["Format", "composer"],
      ["Name", coordinates.name],
      ["Version", coordinates.version || "latest"],
      ["Repository URL", repoUrl],
    ],
    snippets: [
      usageSnippet("composer require", `composer require ${requirement}`, "Install this package"),
      usageSnippet("composer config", `composer config repositories.${repositoryKey} composer ${repoUrl}`,
        "Add this repository to the current project"),
      usageSnippet("composer.json", `"repositories": [
  {"type": "composer", "url": "${repoUrl}"}
],
"require": {
  "${coordinates.name}": "${constraint}"
}`, "Add the repository and dependency to composer.json"),
    ],
  };
}

function dockerCoordinates(entry, detail = null) {
  const docker = detail?.docker || {};
  const image = docker.image_name || imageNameFromDockerPath(entry.path);
  const reference = docker.reference || dockerTagFromDockerPath(entry.path) || "latest";
  return { image, reference, digest: docker.digest || docker.raw_bytes_digest || "" };
}

function isDockerDetail(detail) {
  return currentRepository()?.format === "docker" || !!detail?.docker?.asset_kind;
}

function imageNameFromDockerPath(path) {
  const parts = pathSegments(path);
  const manifests = parts.lastIndexOf("manifests");
  if (manifests > 0) {
    const start = parts[0] === "v2" ? 1 : parts[0] === "docker" && parts[1] === "manifests" ? 2 : 0;
    return parts.slice(start, manifests).join("/");
  }
  const blobs = parts.lastIndexOf("blobs");
  if (blobs > 0) {
    const start = parts[0] === "v2" ? 1 : 0;
    return parts.slice(start, blobs).join("/");
  }
  return "";
}

function dockerTagFromDockerPath(path) {
  const parts = pathSegments(path);
  const manifests = parts.lastIndexOf("manifests");
  if (manifests >= 0 && parts[manifests + 1]) {
    const reference = parts[manifests + 1];
    return reference.includes(":") ? "" : reference;
  }
  return "";
}

function dockerImageReferenceBase(repo = currentRepository()) {
  if (!repo) return "";
  const docker = repo.docker || {};
  if ((docker.connectorEnabled || docker.httpsConnectorEnabled) && docker.connectorPublicUrl) {
    const value = docker.connectorPublicUrl.trim();
    try {
      const url = new URL(/^https?:\/\//i.test(value) ? value
        : value.startsWith("//") ? `${window.location.protocol}${value}` : `https://${value}`);
      if (url.host && !url.username && !url.password) {
        return `${url.host}${url.pathname.replace(/\/+$/, "").replace(/\/v2$/, "")}`;
      }
    } catch (_) {
      // Old saved configurations may contain an invalid public URL; retain usable routing below.
    }
  }
  if (docker.httpsConnectorEnabled && docker.httpsConnectorPort) {
    return `${window.location.hostname}:${docker.httpsConnectorPort}`;
  }
  if (docker.connectorEnabled && docker.connectorPort) {
    return `${window.location.hostname}:${docker.connectorPort}`;
  }
  return `${window.location.host}/${repo.name}`;
}

function dockerUsageDetail(entry, detail = null) {
  const { image, reference, digest } = dockerCoordinates(entry, detail);
  if (!image) return null;
  const base = dockerImageReferenceBase();
  const byTag = `${base}/${image}:${reference || "latest"}`;
  const snippets = [
    usageSnippet("docker pull", `docker pull ${byTag}`),
    usageSnippet("docker tag", `docker tag ${image}:${reference || "latest"} ${byTag}`),
    usageSnippet("docker push", `docker push ${byTag}`),
  ];
  if (digest) {
    snippets.push(usageSnippet("docker pull digest", `docker pull ${base}/${image}@${digest}`));
  }
  return {
    crumbText: entry.path,
    summaryRows: [
      ["Repository", state.repo],
      ["Format", "docker"],
      ["Image", image],
      ["Reference", reference || digest || "-"],
      ["Digest", digest || "-"],
      ["Registry URL", base],
    ],
    snippets,
  };
}

function dockerKindLabel(kind) {
  const normalized = (kind || "").toString().toUpperCase();
  if (normalized === "MANIFEST") return "Manifest";
  if (normalized === "BLOB") return "Blob";
  return normalized || "-";
}

function dockerActorRows(detail) {
  const uploader = detail?.uploader || "-";
  const uploaderIp = detail?.uploaderIp || "";
  const proxy = uploader === "proxy";
  return `
    ${kv(proxy ? "Cached by" : "Uploaded by", uploader)}
    ${uploaderIp ? kv(proxy ? "Remote" : "Uploader IP", uploaderIp) : ""}
  `;
}

function dockerSizeRows(docker, detail, entry) {
  const manifestSize = docker?.manifest_size_bytes ?? detail?.size ?? entry.size;
  const blobSize = docker?.blob_size_bytes ?? detail?.size ?? entry.size;
  if ((docker?.asset_kind || "").toString().toUpperCase() === "BLOB") {
    return kv("Blob size", formatBytesDetail(blobSize));
  }
  return `
    ${kv("Manifest size", formatBytesDetail(manifestSize))}
    ${docker?.layer_size_bytes != null ? kv("Image size", formatBytesDetail(docker.layer_size_bytes)) : ""}
    ${docker?.cached_image_size_bytes != null ? kv("Cached image size", formatBytesDetail(docker.cached_image_size_bytes)) : ""}
  `;
}

function renderDockerSummaryPanel(entry, detail, sourceRepository) {
  const docker = detail?.docker || {};
  const { image, reference, digest } = dockerCoordinates(entry, detail);
  return `
    <section class="panel">
      <header class="panel-head">Summary</header>
      <div class="panel-body">
        ${kv("Repository", state.repo)}
        ${sourceRepository && sourceRepository !== state.repo ? kv("Source repository", sourceRepository) : ""}
        ${kv("Path", entry.path)}
        ${maybeKv("Image", image)}
        ${maybeKv("Reference", reference || digest || "-")}
        ${kv("Digest", codeValue(digest || docker.raw_bytes_digest || "-"), { raw: true })}
        ${kv("Asset type", dockerKindLabel(docker.asset_kind))}
        ${dockerSizeRows(docker, detail, entry)}
        ${maybeKv("Cached platform", docker.cached_image_platform)}
        ${dockerActorRows(detail)}
        ${kv("Last updated", formatInstant(detail?.lastUpdatedAt || entry.lastUpdatedAt))}
      </div>
    </section>`;
}

function renderGenericAssetSummaryPanel(entry, detail, sourceRepository, uploader, uploaderIp) {
  return `
    <section class="panel">
      <header class="panel-head">Summary</header>
      <div class="panel-body">
        ${kv("Repository", state.repo)}
        ${sourceRepository && sourceRepository !== state.repo ? kv("Source repository", sourceRepository) : ""}
        ${kv("Path", entry.path)}
        ${kv("Uploader", uploader)}
        ${uploaderIp ? kv("Uploader IP", uploaderIp) : ""}
        ${kv("Size", formatBytesDetail(detail?.size ?? entry.size))}
        ${kv("Content-Type", detail?.contentType || entry.contentType || "-")}
        ${kv("Last updated", formatInstant(detail?.lastUpdatedAt || entry.lastUpdatedAt))}
        ${kv("SHA-1", codeValue(detail?.checksum?.sha1 || entry.sha1 || "-"), { raw: true })}
      </div>
    </section>`;
}

function renderDockerMetadataPanel(detail) {
  const docker = detail?.docker || {};
  if (!Object.keys(docker).length) return "";
  const platforms = Array.isArray(docker.platforms) ? docker.platforms : [];
  const configs = Array.isArray(docker.config_descriptors) ? docker.config_descriptors : [];
  const layers = Array.isArray(docker.layer_descriptors) ? docker.layer_descriptors : [];
  const manifests = Array.isArray(docker.manifest_descriptors) ? docker.manifest_descriptors : [];
  const referrers = Array.isArray(docker.referrers) ? docker.referrers : [];
  const cachedPlatforms = docker.cached_platform_count != null
    ? `${docker.cached_platform_count}${docker.platform_count ? ` / ${docker.platform_count}` : ""}`
    : "";
  return `
    <section class="panel">
      <header class="panel-head">Docker metadata</header>
      <div class="panel-body">
        ${maybeKv("Media type", docker.media_type || detail?.contentType)}
        ${maybeKv("Layers", docker.layer_count)}
        ${maybeKv("Cached layers", docker.cached_layer_count != null && docker.layer_count ? `${docker.cached_layer_count} / ${docker.layer_count}` : docker.cached_layer_count)}
        ${maybeKv("Layer size", docker.layer_size_bytes != null ? formatBytesDetail(docker.layer_size_bytes) : "")}
        ${maybeKv("Cached layer size", docker.cached_layer_size_bytes != null ? formatBytesDetail(docker.cached_layer_size_bytes) : "")}
        ${maybeKv("Referenced size", docker.referenced_size_bytes != null ? formatBytesDetail(docker.referenced_size_bytes) : "")}
        ${maybeKv("Platforms", docker.platform_count)}
        ${maybeKv("Cached platforms", cachedPlatforms)}
        ${maybeKv("Platform summary", docker.platform_summary)}
        ${maybeKv("Descriptors", docker.descriptor_count)}
        ${maybeKv("Tags", Array.isArray(docker.tags) ? docker.tags.join(", ") : "")}
        ${maybeKv("Referrers", docker.referrer_count)}
        ${renderDockerPlatforms(platforms)}
        ${renderDockerDescriptorList("Config", configs)}
        ${renderDockerDescriptorList("Layers", layers)}
        ${renderDockerDescriptorList("Child manifests", manifests)}
        ${renderDockerReferrers(referrers)}
      </div>
    </section>`;
}

function renderDockerPlatforms(platforms) {
  if (!platforms.length) return "";
  const rows = platforms.map((platform) => `
    <div class="platform-row">
      <span class="platform-name">${escapeHtml(platform.platform || "-")}</span>
      <code class="platform-digest">${escapeHtml(shortDigest(platform.digest || ""))}</code>
      <span class="platform-size">${escapeHtml(platform.cached_image_size_bytes != null
        ? formatBytes(platform.cached_image_size_bytes)
        : platform.manifest_size_bytes != null ? formatBytes(platform.manifest_size_bytes) : "-")}</span>
    </div>`).join("");
  return `<div class="platform-list">${rows}</div>`;
}

function renderDockerDescriptorList(title, descriptors) {
  if (!descriptors.length) return "";
  const rows = descriptors.map((descriptor) => `
    <div class="docker-descriptor-row">
      <code class="descriptor-digest" title="${escapeHtml(descriptor.digest || "")}">${escapeHtml(shortDigest(descriptor.digest || ""))}</code>
      <span class="descriptor-media" title="${escapeHtml(descriptor.media_type || "")}">${escapeHtml(descriptor.media_type || "-")}</span>
      <span class="descriptor-size">${escapeHtml(descriptor.size_bytes != null ? formatBytes(descriptor.size_bytes) : "-")}</span>
      ${descriptor.platform ? `<span class="descriptor-platform">${escapeHtml(descriptor.platform)}</span>` : ""}
    </div>`).join("");
  return `
    <div class="docker-descriptor-list">
      <div class="docker-descriptor-title">${escapeHtml(title)}</div>
      ${rows}
    </div>`;
}

function renderDockerReferrers(referrers) {
  if (!referrers.length) return "";
  const rows = referrers.map((referrer) => `
    <div class="docker-descriptor-row docker-referrer-row">
      <code class="descriptor-digest" title="${escapeHtml(referrer.digest || "")}">${escapeHtml(shortDigest(referrer.digest || ""))}</code>
      <span class="descriptor-media" title="${escapeHtml(referrer.artifact_type || referrer.media_type || "")}">${escapeHtml(referrer.artifact_type || referrer.media_type || "-")}</span>
      <span class="descriptor-size">${escapeHtml(referrer.size_bytes != null ? formatBytes(referrer.size_bytes) : "-")}</span>
      <span class="descriptor-platform">${escapeHtml(referrer.image_name || "")}</span>
    </div>`).join("");
  return `
    <div class="docker-descriptor-list">
      <div class="docker-descriptor-title">Referrers</div>
      ${rows}
    </div>`;
}

function terraformUsageDetail(entry) {
  const parts = pathSegments(entry.path);
  if (parts[0] !== "v1") return null;
  const repoUrl = repositoryBaseUrl().replace(/\/+$/, "");
  const host = window.location.host;
  const section = parts[1] || "";
  const isModule = section === "modules";
  const isProvider = section === "providers";
  const summaryRows = [
    ["Repository", state.repo],
    ["Format", "terraform"],
    ["Path", entry.path],
    ["Scope", isModule ? "Terraform modules" : isProvider ? "Terraform providers" : "Terraform registry"],
  ];
  const snippets = [];

  if (isModule) {
    const [namespace, name, system, version] = parts.slice(2, 6);
    if (namespace) summaryRows.push(["Namespace", namespace]);
    if (name) summaryRows.push(["Name", name]);
    if (system) summaryRows.push(["System", system]);
    if (version) summaryRows.push(["Version", version]);
    snippets.push(usageSnippet(
      "Terraform CLI config",
      `host "${host}" {\n  services = {\n    "modules.v1" = "${repoUrl}/v1/modules/"\n  }\n}`,
    ));
    if (namespace && name && system) {
      snippets.push(usageSnippet(
        "module",
        `module "${name}" {\n  source  = "${host}/${namespace}/${name}/${system}"\n  version = "${version || "latest"}"\n}`,
      ));
    }
  } else if (isProvider) {
    const [namespace, type, version] = parts.slice(2, 5);
    if (namespace) summaryRows.push(["Namespace", namespace]);
    if (type) summaryRows.push(["Type", type]);
    if (version) summaryRows.push(["Version", version]);
    snippets.push(usageSnippet(
      "Terraform CLI config",
      `host "${host}" {\n  services = {\n    "providers.v1" = "${repoUrl}/v1/providers/"\n  }\n}`,
    ));
    if (namespace && type) {
      snippets.push(usageSnippet(
        "required_providers",
        `terraform {\n  required_providers {\n    ${type} = {\n      source  = "${host}/${namespace}/${type}"\n      version = "${version || "latest"}"\n    }\n  }\n}`,
      ));
    }
  } else if (section) {
    summaryRows.push(["Scope", `Terraform path: ${section}`]);
  } else {
    snippets.push(usageSnippet(
      "Terraform CLI config",
      `host "${host}" {\n  services = {\n    "modules.v1" = "${repoUrl}/v1/modules/"\n    "providers.v1" = "${repoUrl}/v1/providers/"\n  }\n}`,
    ));
  }

  return {
    crumbText: entry.path,
    summaryRows,
    snippets,
  };
}

function swiftUsageDetail(entry) {
  const parts = pathSegments(entry.path);
  const scope = parts[0] || "";
  const name = parts[1] || "";
  const rawVersion = parts[2] || "";
  const archiveAsset = entry.leaf === true && parts.length === 3;
  const version = archiveAsset && rawVersion.endsWith(".zip")
    ? rawVersion.slice(0, -4)
    : rawVersion;
  const identity = scope && name ? `${scope}.${name}` : "";
  const repoUrl = repositoryBaseUrl();
  const summaryRows = [
    ["Repository", state.repo],
    ["Format", "swift"],
    ["Scope", scope || "-"],
    ["Name", name || "-"],
    ["Version", version || "latest"],
    ["Registry URL", repoUrl],
  ];
  const snippets = [
    usageSnippet("Configure registry", `swift package-registry set "${repoUrl}"`),
    usageSnippet("Login", `swift package-registry login "${repoUrl}" --username <username>`),
    usageSnippet(
      "registries.json",
      JSON.stringify({
        registries: {
          "[default]": {
            url: repoUrl,
            supportsAvailability: false,
          },
        },
        version: 1,
      }, null, 2),
      "Nexus-compatible Swift registry configuration",
    ),
  ];
  if (identity) {
    snippets.push(usageSnippet(
      "Package.swift",
      `.package(id: "${identity}", from: "${version || "1.0.0"}")`,
      "Declare a registry identity dependency",
    ));
  }
  if (currentRepository()?.type === "hosted" && identity && version) {
    snippets.push(usageSnippet(
      "Publish",
      `swift package-registry publish ${identity} ${version}`,
      "Publishes the source archive through the configured registry",
    ));
  }
  if (window.location.protocol !== "https:") {
    summaryRows.push(["Transport warning", "Use HTTPS in production for credentials and archive integrity"]);
  }
  return { crumbText: entry.path, summaryRows, snippets };
}

function ansibleGalaxyUsageDetail(entry) {
  const parts = pathSegments(entry.path);
  const namespace = parts[0] || "";
  const name = parts[1] || "";
  const rawVersion = parts[2] || "";
  const version = rawVersion.endsWith(".tar.gz") ? rawVersion.slice(0, -7) : rawVersion;
  const collection = namespace && name ? `${namespace}.${name}` : "namespace.collection";
  const repoUrl = repositoryBaseUrl();
  const serverName = String(state.repo || "kkrepo").replace(/[^A-Za-z0-9_]/g, "_");
  const summaryRows = [
    ["Repository", state.repo],
    ["Format", "ansiblegalaxy"],
    ["Collection", namespace && name ? collection : "-"],
    ["Version", version || "latest"],
    ["Galaxy server URL", repoUrl],
  ];
  const snippets = [
    usageSnippet(
      "ansible.cfg",
      `[galaxy]\nserver_list = ${serverName}\n\n[galaxy_server.${serverName}]\nurl = ${repoUrl}\ntoken = GenericToken.<token>`,
      "Use a GenericToken/API key in preference to a reusable password",
    ),
    usageSnippet(
      "requirements.yml",
      `collections:\n  - name: ${collection}\n    version: "${version || ">=1.0.0"}"\n    source: ${repoUrl}`,
    ),
    usageSnippet(
      "Install",
      `ansible-galaxy collection install ${collection}${version ? `:${version}` : ""} --server ${repoUrl}`,
    ),
  ];
  if (currentRepository()?.type === "hosted") {
    snippets.push(usageSnippet(
      "Publish",
      `ansible-galaxy collection publish ${namespace || "namespace"}-${name || "collection"}-${version || "1.0.0"}.tar.gz --server ${repoUrl}`,
      "The archive filename and MANIFEST.json identity must match",
    ));
  }
  if (window.location.protocol !== "https:") {
    summaryRows.push(["Transport warning", "Use HTTPS in production for Galaxy credentials"]);
  }
  return { crumbText: entry.path, summaryRows, snippets };
}

function condaUsageDetail(entry, detail = null) {
  const metadata = detail?.conda || {};
  const parts = pathSegments(entry.path);
  const logicalPackage = parts.length >= 5;
  const subdirIndex = logicalPackage ? parts.length - 5 : -1;
  const channel = metadata.channel ?? (subdirIndex > 0 ? parts.slice(0, subdirIndex).join("/") : "");
  const subdir = metadata.subdir || (subdirIndex >= 0 ? parts[subdirIndex] : "");
  const name = metadata.name || (logicalPackage ? parts[parts.length - 4] : "");
  const version = metadata.version || (logicalPackage ? parts[parts.length - 3] : "");
  const build = metadata.build || (logicalPackage ? parts[parts.length - 2] : "");
  const filename = metadata.filename || (entry.leaf ? parts[parts.length - 1] : "");
  const repositoryUrl = repositoryBaseUrl().replace(/\/+$/, "");
  const channelUrl = channel ? `${repositoryUrl}/${channel}` : repositoryUrl;
  const summaryRows = [
    ["Repository", state.repo],
    ["Format", "conda"],
    ["Channel", channel || "root"],
    ["Subdir", subdir || "-"],
    ["Package", name || "-"],
    ["Version", version || "-"],
    ["Build", build || "-"],
    ["Channel URL", channelUrl],
  ];
  const snippets = [
    usageSnippet(
      ".condarc",
      `channels:\n  - ${channelUrl}\nchannel_priority: strict`,
      "Use an API key or scoped token through .netrc when authentication is required",
    ),
    usageSnippet(
      "Search",
      `conda search --override-channels -c ${channelUrl} ${name || "<package>"}`,
    ),
    usageSnippet(
      "Install",
      `conda install --override-channels -c ${channelUrl} ${name || "<package>"}${version ? `=${version}` : ""}`,
    ),
  ];
  if (currentRepository()?.type === "hosted" && filename && subdir) {
    const packageUrl = `${channelUrl}/${subdir}/${filename}`;
    snippets.push(usageSnippet(
      "Publish",
      `curl --fail --user '<username>:<token>' --upload-file '${filename}' '${packageUrl}'`,
      "The archive identity and URL subdir are validated before publication",
    ));
  }
  if (metadata.sha256) summaryRows.push(["SHA-256", metadata.sha256]);
  if (metadata.size != null) summaryRows.push(["Size", formatBytesDetail(metadata.size)]);
  return { crumbText: entry.path, summaryRows, snippets };
}

function conanUsageDetail(entry) {
  const parts = pathSegments(entry.path);
  const user = parts[0] || "_";
  const name = parts[1] || "";
  const version = parts[2] || "";
  const revisionSegment = parts[3] || "";
  const revisionSeparator = revisionSegment.lastIndexOf("#");
  const channel = revisionSeparator >= 0
    ? revisionSegment.slice(0, revisionSeparator)
    : revisionSegment;
  const rrev = revisionSeparator >= 0
    ? revisionSegment.slice(revisionSeparator + 1)
    : "";
  const packagesIndex = parts.indexOf("packages", 4);
  const packageId = packagesIndex >= 0 ? parts[packagesIndex + 1] || "" : "";
  const packageRevisionsIndex = packagesIndex >= 0
    ? parts.indexOf("revisions", packagesIndex + 2)
    : -1;
  const prev = packageRevisionsIndex >= 0 ? parts[packageRevisionsIndex + 1] || "" : "";
  const recipe = name && version
    ? `${name}/${version}${user !== "_" ? `@${user}${channel !== "_" ? `/${channel}` : ""}` : ""}`
    : "<name>/<version>";
  const recipeRevision = `${recipe}${rrev ? `#${rrev}` : ""}`;
  const packageReference = packageId
    ? `${recipeRevision}:${packageId}${prev ? `#${prev}` : ""}`
    : recipeRevision;
  const repositoryUrl = repositoryBaseUrl().replace(/\/+$/, "");
  const remoteName = String(state.repo || "kkrepo").replace(/[^A-Za-z0-9_-]/g, "-");
  const summaryRows = [
    ["Repository", state.repo],
    ["Format", "conan"],
    ["Recipe", recipe],
    ["RREV", rrev || "-"],
    ["Package ID", packageId || "-"],
    ["PREV", prev || "-"],
    ["Remote URL", repositoryUrl],
  ];
  const snippets = [
    usageSnippet(
      "Configure remote",
      `conan remote add ${remoteName} '${repositoryUrl}' --force`,
    ),
    usageSnippet(
      "Login",
      `conan remote login ${remoteName} '<username>' -p '<password-or-token>'`,
      "Use a scoped CI/API credential and do not place credentials in the repository URL",
    ),
    usageSnippet("List", `conan list '${packageReference}${packageId ? "" : ":*"}' -r=${remoteName}`),
    usageSnippet("Download", `conan download '${packageReference}${packageId ? "" : ":*"}' -r=${remoteName}`),
    usageSnippet("Install", `conan install --requires='${recipe}' -r=${remoteName}`),
  ];
  if (currentRepository()?.type === "hosted" && name && version) {
    snippets.push(usageSnippet(
      "Publish",
      `conan upload '${recipe}:*' -r=${remoteName} --confirm`,
      "The server commits each recipe or package revision only when its manifest arrives",
    ));
  }
  return { crumbText: entry.path, summaryRows, snippets };
}

function aptUsageDetail(entry, detail = null) {
  const metadata = detail?.apt || {};
  const repo = currentRepository();
  const settings = repo?.apt || {};
  const distribution = metadata.distribution || settings.distribution || "stable";
  const component = metadata.component || settings.component || "main";
  const architecture = metadata.architecture || "-";
  const packageName = metadata.package || metadata.name || "<package>";
  const version = metadata.version || "";
  const repositoryUrl = repositoryBaseUrl().replace(/\/+$/, "");
  const keyring = `/etc/apt/keyrings/${state.repo}.gpg`;
  const summaryRows = [
    ["Repository", state.repo],
    ["Format", "apt"],
    ["Distribution", distribution || "multi-distribution proxy"],
    ["Component", component],
    ["Package", packageName],
    ["Version", version || "-"],
    ["Architecture", architecture],
  ];
  if (metadata.sourcePackage) summaryRows.push(["Source package", metadata.sourcePackage]);
  if (metadata.section) summaryRows.push(["Section", metadata.section]);
  if (metadata.priority) summaryRows.push(["Priority", metadata.priority]);
  if (metadata.sha256) summaryRows.push(["SHA-256", metadata.sha256]);
  const snippets = [
    usageSnippet(
      "Scoped keyring",
      `curl --fail '${repositoryUrl}/gpg.key' | gpg --dearmor | sudo tee '${keyring}' >/dev/null`,
      "For private repositories, place credentials in /etc/apt/auth.conf.d instead of the URL",
    ),
    usageSnippet(
      "sources.list.d",
      `deb [signed-by=${keyring}] ${repositoryUrl} ${distribution || "<distribution>"} ${component}`,
    ),
    usageSnippet("Update", "sudo apt-get update"),
    usageSnippet(
      "Install",
      `sudo apt-get install '${packageName}${version ? `=${version}` : ""}'`,
    ),
  ];
  if (repo?.type === "hosted") {
    snippets.push(usageSnippet(
      "Publish",
      `curl --fail --user '<username>:<token>' -F 'apt.asset=@package.deb' '${window.location.origin}/service/rest/v1/components?repository=${encodeURIComponent(state.repo)}'`,
      "Package identity and canonical pool path are read from the .deb control archive",
    ));
  }
  return { crumbText: entry.path, summaryRows, snippets };
}

function alpineUsageDetail(entry, detail = null) {
  const metadata = detail?.alpine || {};
  const repo = currentRepository();
  const settings = repo?.alpine || {};
  const distribution = metadata.distribution || settings.distributions?.[0] || "v3.23";
  const channel = metadata.channel || settings.channels?.[0] || "main";
  const repositoryArchitecture = metadata.repository_architecture
    || settings.architectures?.[0] || "x86_64";
  const packageName = metadata.package || "<package>";
  const version = metadata.version || "";
  const repositoryUrl = `${repositoryBaseUrl().replace(/\/+$/, "")}/${distribution}/${channel}`;
  const keyFilename = settings.keyFilename || `${state.repo}.rsa.pub`;
  const summaryRows = [
    ["Repository", state.repo],
    ["Format", "alpine"],
    ["Distribution", distribution],
    ["Channel", channel],
    ["Repository architecture", repositoryArchitecture],
    ["Package", packageName],
    ["Version", version || "-"],
    ["Package architecture", metadata.package_architecture || "-"],
  ];
  if (metadata.identity) summaryRows.push(["APK identity", metadata.identity]);
  if (metadata.sha256) summaryRows.push(["SHA-256", metadata.sha256]);
  const snippets = [
    usageSnippet(
      "Trust key",
      `sudo cp '/path/to/${keyFilename}' '/etc/apk/keys/${keyFilename}'`,
      "An administrator can export the scoped public key from the repository settings",
    ),
    usageSnippet(
      "repositories",
      `echo '${repositoryUrl}' | sudo tee -a /etc/apk/repositories`,
      "For private repositories, use an apk-compatible Basic/token credential source; do not commit credentials in URLs",
    ),
    usageSnippet("Update", "sudo apk update"),
    usageSnippet(
      "Install",
      `sudo apk add '${packageName}${version ? `=${version}` : ""}'`,
    ),
    usageSnippet(
      "Fetch",
      `apk fetch --repository '${repositoryUrl}' '${packageName}${version ? `=${version}` : ""}'`,
    ),
  ];
  if (repo?.type === "hosted") {
    snippets.push(usageSnippet(
      "Publish",
      `curl --fail --user '<username>:<token>' -F 'alpine.distribution=${distribution}' -F 'alpine.channel=${channel}' -F 'alpine.repositoryArchitecture=${repositoryArchitecture}' -F 'alpine.asset=@package.apk' '${window.location.origin}/service/rest/v1/components?repository=${encodeURIComponent(state.repo)}'`,
      "The server validates APK v2 members, .PKGINFO, filename, architecture, datahash, and package identity",
    ));
  }
  return { crumbText: entry.path, summaryRows, snippets };
}

function rUsageDetail(entry, detail = null) {
  const metadata = detail?.r || {};
  const repo = currentRepository();
  const repositoryUrl = repositoryBaseUrl().replace(/\/+$/, "");
  const packageName = metadata.package || entry.name || "<package>";
  const version = metadata.version || entry.version || "";
  const namespace = metadata.namespace || "src/contrib";
  const source = namespace === "src/contrib";
  const packageType = namespace.startsWith("bin/windows/") ? "win.binary"
    : namespace.startsWith("bin/macosx/") ? "mac.binary" : "source";
  const location = source ? `repos = '${repositoryUrl}'`
    : `contriburl = '${repositoryUrl}/${namespace}'`;
  const extension = packageType === "win.binary" ? ".zip" : packageType === "mac.binary" ? ".tgz" : ".tar.gz";
  const filename = metadata.filename || `${packageName}_${version || "1.0.0"}${extension}`;
  const summaryRows = [
    ["Repository", state.repo],
    ["Format", "r"],
    ["Namespace", namespace],
    ["Package", packageName],
    ["Version", version || "-"],
  ];
  if (metadata.license) summaryRows.push(["License", metadata.license]);
  if (metadata.md5) summaryRows.push(["MD5", metadata.md5]);
  if (metadata.sha256) summaryRows.push(["SHA-256", metadata.sha256]);
  const snippets = [
    usageSnippet(
      ".Rprofile",
      `options(repos = c(KKRepo = '${repositoryUrl}'))`,
      "Use a credential helper or netrc for private repositories; do not commit tokens in URLs",
    ),
    usageSnippet(
      "Available packages",
      `available.packages(${location}, type = '${packageType}')`,
    ),
    usageSnippet(
      "Install",
      `install.packages('${packageName}', ${location}, type = '${packageType}')`,
    ),
  ];
  if (String(repo?.type || "").toLowerCase() === "hosted") {
    snippets.push(usageSnippet(
      "Publish",
      `curl --fail --user '<username>:<token>' -F 'r.asset.pathId=${namespace}' -F 'r.asset=@${filename}' '${window.location.origin}/service/rest/v1/components?repository=${encodeURIComponent(state.repo)}'`,
      "The server validates DESCRIPTION and archive limits without executing package code",
    ));
  }
  return { crumbText: entry.path, summaryRows, snippets };
}

function huggingFaceUsageDetail(entry, detail = null) {
  const metadata = detail?.huggingface || {};
  const parts = pathSegments(entry.path);
  const commitIndex = parts.findIndex((part) => /^[0-9a-f]{40,64}$/i.test(part));
  const repoId = metadata.repoId || (commitIndex > 0 ? parts.slice(0, commitIndex).join("/") : "<namespace>/<model>");
  const commit = metadata.commit || (commitIndex >= 0 ? parts[commitIndex] : "<commit>");
  const filePath = metadata.filePath || (commitIndex >= 0 ? parts.slice(commitIndex + 1).join("/") : entry.name || "<file>");
  const endpoint = repositoryBaseUrl().replace(/\/+$/, "");
  const summaryRows = [
    ["Repository", state.repo],
    ["Format", "huggingface"],
    ["Model", repoId],
    ["Commit", commit],
    ["File", filePath],
    ["File kind", metadata.fileKind || "-"],
    ["Cache state", metadata.cacheState || "READY"],
  ];
  if (metadata.lfsSha256) summaryRows.push(["LFS SHA-256", metadata.lfsSha256]);
  if (metadata.gitOid) summaryRows.push(["Git OID", metadata.gitOid]);
  const snippets = [
    usageSnippet(
      "Environment",
      `export HF_ENDPOINT='${endpoint}'`,
      "All Hub API and file traffic stays behind the repository permission boundary",
    ),
    usageSnippet(
      "Python file download",
      `python -c \"from huggingface_hub import hf_hub_download; print(hf_hub_download('${repoId}', '${filePath}', revision='${commit}'))\"`,
    ),
    usageSnippet(
      "Snapshot download",
      `hf download '${repoId}' --revision '${commit}'`,
    ),
  ];
  return { crumbText: entry.path, summaryRows, snippets };
}

async function usageDetailForEntry(entry, detail = null) {
  const repo = currentRepository();
  if (!repo) return null;
  if (repo.format === "maven2") return mavenUsageDetail(entry);
  if (repo.format === "pypi") return pypiUsageDetail(entry);
  if (repo.format === "npm") return npmUsageDetail(entry);
  if (repo.format === "cargo") return cargoUsageDetail(entry);
  if (repo.format === "helm") return helmUsageDetail(entry);
  if (repo.format === "go") return goUsageDetail(entry);
  if (repo.format === "pub") return pubUsageDetail(entry);
  if (repo.format === "composer") return composerUsageDetail(entry, detail);
  if (repo.format === "terraform") return terraformUsageDetail(entry);
  if (repo.format === "swift") return swiftUsageDetail(entry);
  if (repo.format === "ansiblegalaxy") return ansibleGalaxyUsageDetail(entry);
  if (repo.format === "conda") return condaUsageDetail(entry, detail);
  if (repo.format === "conan") return conanUsageDetail(entry);
  if (repo.format === "apt") return aptUsageDetail(entry, detail);
  if (repo.format === "alpine") return alpineUsageDetail(entry, detail);
  if (repo.format === "r") return rUsageDetail(entry, detail);
  if (repo.format === "gitlfs") return {
    crumbText: entry.path,
    summaryRows: [["Repository", state.repo], ["Format", "Git LFS"], ["OID (SHA-256)", entry.path]],
    snippets: [
      usageSnippet("Configure", `git config -f .lfsconfig lfs.url '${repositoryBaseUrl().replace(/\/+$/, "")}/info/lfs'`, "Keep the Git remote on your Git server; use a credential helper for kkRepo access"),
      usageSnippet("Verify", "git lfs fetch --all\ngit lfs fsck", "Deleting an LFS object can break checkout of historical commits. Automatic cleanup is disabled."),
    ],
  };
  if (repo.format === "huggingface") return huggingFaceUsageDetail(entry, detail);
  if (repo.format === "docker") return dockerUsageDetail(entry);
  return null;
}

async function showComponentDetail(entry) {
  const mount = detailPaneMount();
  if (!mount) return;
  const repository = state.repo;
  const detail = await usageDetailForEntry(entry);
  if (state.repo !== repository || state.path !== entry.path || !mount.isConnected) return;
  renderDetailPane({
    crumbIcon: repositoryFormatIcon(),
    crumbText: detail?.crumbText || entry.path,
    summaryRows: detail?.summaryRows || [
      ["Repository", repository],
      ["Directory", entry.path],
    ],
    snippets: detail?.snippets || [],
    // Preserve existing protocol component actions; only supported hosted formats gain a
    // delete action for arbitrary directories without component coordinates.
    deleteEntry: canDeleteBrowseDirectory(entry) || canDeleteBrowseComponentDirectory(entry) ? entry : null,
  });
}

async function showAssetDetail(entry) {
  const mount = detailPaneMount();
  if (!mount) return;
  const detail = await fetchAssetAttributes(entry);
  const browseOnly = !entry.downloadUrl;
  const usage = browseOnly ? null : await usageDetailForEntry(entry, detail);
  const dockerUsage = currentRepository()?.format === "docker" ? dockerUsageDetail(entry, detail) : null;
  const uploader = detail?.uploader || "-";
  const uploaderIp = detail?.uploaderIp || "";
  const sourceRepository = detail?.sourceRepository || entry.sourceRepository || "";
  const dockerDetail = isDockerDetail(detail);
  const downloadUrl = dockerDetail ? (entry.downloadUrl || detail?.downloadUrl) : (detail?.downloadUrl || entry.downloadUrl);
  const download = renderAssetDownloadLink(downloadUrl);
  mount.innerHTML = `
    <div class="detail-pane">
      ${detailHead(iconForFile(entry.name || entry.path, "crumb-icon"), entry.path, browseOnly ? null : entry)}
      ${dockerDetail
        ? renderDockerSummaryPanel(entry, detail, sourceRepository)
        : renderGenericAssetSummaryPanel(entry, detail, sourceRepository, uploader, uploaderIp)}
      ${dockerDetail ? renderDockerMetadataPanel(detail) : ""}
      ${renderUsageSection((dockerUsage || usage) ? (dockerUsage || usage).snippets : [])}
      ${renderAttributesSection(detail, { hideDocker: dockerDetail })}
      ${download}
    </div>`;
  if (dockerUsage || usage) bindUsageControls(mount, (dockerUsage || usage).snippets);
  bindDeleteControl(mount, browseOnly ? null : entry);
}

function renderAssetDownloadLink(downloadUrl) {
  const target = typeof downloadUrl === "string" ? downloadUrl : "";
  if (!target) return "";
  return `<div class="download-row">
      <a class="copy-button" href="${escapeHtml(target)}" target="_blank" rel="noopener noreferrer">${lucideIcon("download")} Download</a>
    </div>`;
}

async function fetchAssetAttributes(entry) {
  if (!entry || !entry.leaf || !state.repo || !entry.path) return null;
  const params = new URLSearchParams({ path: entry.path });
  if (entry.sourceRepository) params.set("source", entry.sourceRepository);
  try {
    const res = await fetch(`/internal/browse/${encodeURIComponent(state.repo)}/attributes?${params.toString()}`, {
      headers: { Accept: "application/json" },
      cache: "no-store",
    });
    if (res.status === 401) {
      sessionStorage.removeItem(AUTH_SNAPSHOT_KEY);
      window.location.href = "/browse/#browse/welcome";
      return null;
    }
    if (!res.ok) return null;
    return await res.json();
  } catch {
    return null;
  }
}

// --- upload ---------------------------------------------------------------

function renderUpload() {
  const select = document.getElementById("upload-repository");
  const submit = document.getElementById("upload-submit");
  if (!uploadRepositoriesLoaded) {
    select.disabled = true;
    submit.disabled = true;
    select.innerHTML = '<option value="">Loading repositories...</option>';
    document.getElementById("upload-fields").innerHTML =
      '<div class="muted-row upload-empty">Loading upload repositories...</div>';
    setUploadStatus("");
    return;
  }

  const uploadRepos = uploadableRepositories(repositoryRows(uploadRepositoriesCache, "", true));
  const previous = select.value;
  select.innerHTML = uploadRepos.map((repo) =>
    `<option value="${escapeHtml(repo.name)}">${escapeHtml(repo.name)} (${escapeHtml(repo.format)})</option>`).join("");
  select.disabled = false;
  submit.disabled = uploadRepos.length === 0;
  if (previous && uploadRepos.some((repo) => repo.name === previous)) {
    select.value = previous;
  } else if (uploadRepos.length) {
    select.value = uploadRepos[0].name;
  }
  renderUploadFields();
  if (uploadRepos.length === 0) {
    select.innerHTML = '<option value="">No repositories available</option>';
    select.disabled = true;
    document.getElementById("upload-fields").innerHTML =
      `<div class="muted-row upload-empty" role="note">${escapeHtml(uploadEmptyStateMessage())}</div>`;
  }
  updateUploadPath();
}

function uploadableRepositories(repos) {
  return repos.filter((repo) => {
    if (!repo.online) return false;
    if (!uploadSpecsCache.has(repo.format)) return false;
    return !(repo.format === "maven2" && repo.hostedVersionPolicy === "SNAPSHOT");
  });
}

function selectedUploadRepository() {
  const name = document.getElementById("upload-repository").value;
  return uploadRepositoriesCache.find((repo) => repo.name === name) || null;
}

function selectedUploadSpec(repo = selectedUploadRepository()) {
  return repo ? uploadSpecsCache.get(repo.format) || null : null;
}

function renderUploadFields() {
  const repo = selectedUploadRepository();
  const fields = document.getElementById("upload-fields");
  if (!repo) {
    fields.innerHTML = '<div class="muted-row upload-empty">No supported hosted repository selected.</div>';
    return;
  }
  if (repo.format === "ohpm") {
    fields.innerHTML = `
      <label class="upload-file">
        <span>HAR archive or HSP bundle</span>
        <input id="upload-file" type="file" accept=".har,.tgz,.tar.gz" required>
      </label>
      <label class="upload-file">
        <span>Paired HSP (required for an interface HAR)</span>
        <input id="upload-ohpm-hsp" type="file" accept=".hsp">
      </label>
      <label>
        <span>Distribution tag</span>
        <input id="upload-ohpm-tag" type="text" value="latest" required>
      </label>
      <p class="upload-help">Select a HAR with its paired HSP, or a complete HSP tgz bundle. Package name and version come from the HAR. Existing versions cannot be overwritten.</p>
      <label class="upload-path">
        <span>Selected archive</span>
        <input id="upload-path" type="text" readonly>
      </label>`;
    return;
  }
  if (repo.format === "maven2") {
    fields.innerHTML = `
      <label>
        <span>Group ID</span>
        <input id="upload-group-id" type="text" placeholder="com.acme" required>
      </label>
      <label>
        <span>Artifact ID</span>
        <input id="upload-artifact-id" type="text" placeholder="demo" required>
      </label>
      <label>
        <span>Version</span>
        <input id="upload-version" type="text" placeholder="1.0.0" required>
      </label>
      <label>
        <span>Packaging</span>
        <input id="upload-packaging" type="text" placeholder="jar">
      </label>
      <label class="upload-check">
        <input id="upload-generate-pom" type="checkbox">
        <span>Generate POM</span>
      </label>
      <div class="upload-assets" id="upload-assets">
        ${mavenAssetRows()}
      </div>
      <button class="secondary-button upload-add-asset" id="upload-add-asset" type="button">Add asset</button>
      <label class="upload-path">
        <span>Path</span>
        <textarea id="upload-path" readonly></textarea>
      </label>
      <datalist id="upload-extension-options">
        <option value="jar"></option>
        <option value="pom"></option>
        <option value="xml"></option>
        <option value="zip"></option>
        <option value="asc"></option>
      </datalist>
    `;
    document.getElementById("upload-add-asset").addEventListener("click", () => {
      uploadAssetCount += 1;
      document.getElementById("upload-assets").innerHTML = mavenAssetRows();
      updateUploadPath();
    });
    bindRemoveAssetButtons();
    return;
  }
  if (repo.format === "conan") {
    uploadAssetCount = Math.max(uploadAssetCount, 3);
    fields.innerHTML = `
      <label>
        <span>Recipe name</span>
        <input id="upload-conan-name" type="text" placeholder="demo" required>
      </label>
      <label>
        <span>Recipe version</span>
        <input id="upload-conan-version" type="text" placeholder="1.0.0" required>
      </label>
      <label>
        <span>User (optional)</span>
        <input id="upload-conan-user" type="text" placeholder="acme">
      </label>
      <label>
        <span>Channel (optional)</span>
        <input id="upload-conan-channel" type="text" placeholder="stable">
      </label>
      <label>
        <span>Recipe revision (RREV)</span>
        <input id="upload-conan-rrev" type="text" placeholder="revision hash" required>
      </label>
      <label>
        <span>Package ID (binary only)</span>
        <input id="upload-conan-package-id" type="text" placeholder="package ID">
      </label>
      <label>
        <span>Package revision (PREV)</span>
        <input id="upload-conan-prev" type="text" placeholder="package revision">
      </label>
      <div class="muted-row full-width">Upload one complete recipe or binary revision. Include exactly one <code>conanmanifest.txt</code>; binary revisions also require <code>conaninfo.txt</code> and one <code>conan_package.tgz</code>, <code>.txz</code>, or <code>.tzst</code>. Publish a recipe before its binaries.</div>
      <div class="upload-assets" id="upload-conan-assets">
        ${conanAssetRows()}
      </div>
      <button class="secondary-button upload-add-asset" id="upload-conan-add-asset" type="button">Add revision file</button>
      <label class="upload-path">
        <span>Nexus-compatible Browse path</span>
        <textarea id="upload-path" readonly></textarea>
      </label>
    `;
    document.getElementById("upload-conan-add-asset").addEventListener("click", () => {
      uploadAssetCount += 1;
      document.getElementById("upload-conan-assets").innerHTML = conanAssetRows();
      bindConanAssetRows();
      updateUploadPath();
    });
    ["upload-conan-name", "upload-conan-version", "upload-conan-user",
      "upload-conan-channel", "upload-conan-rrev", "upload-conan-package-id",
      "upload-conan-prev"].forEach((id) => {
      document.getElementById(id).addEventListener("input", updateUploadPath);
    });
    bindConanAssetRows();
    updateUploadPath();
    return;
  }
  if (repo.format === "terraform") {
    fields.innerHTML = `
      <label>
        <span>Package kind</span>
        <select id="upload-terraform-kind" required>
          <option value="module">Module</option>
          <option value="provider">Provider</option>
        </select>
      </label>
      <label>
        <span>Namespace</span>
        <input id="upload-terraform-namespace" type="text" placeholder="acme" required>
      </label>
      <label>
        <span>Name</span>
        <input id="upload-terraform-name" type="text" placeholder="network" required>
      </label>
      <label>
        <span>Version</span>
        <input id="upload-terraform-version" type="text" placeholder="1.0.0" required>
      </label>
      <label data-terraform-kind="module">
        <span>Target system</span>
        <input id="upload-terraform-system" type="text" placeholder="aws" required>
      </label>
      <label data-terraform-kind="provider" hidden>
        <span>Operating system</span>
        <input id="upload-terraform-os" type="text" placeholder="linux">
      </label>
      <label data-terraform-kind="provider" hidden>
        <span>Architecture</span>
        <input id="upload-terraform-arch" type="text" placeholder="amd64">
      </label>
      <label data-terraform-kind="provider" hidden>
        <span>Provider protocols</span>
        <input id="upload-terraform-protocols" type="text" value="5.0" placeholder="5.0 or 6.0">
      </label>
      <label class="upload-file">
        <span>File</span>
        <input id="upload-file" type="file" accept=".zip" required>
      </label>
      <label class="upload-path">
        <span>Asset</span>
        <input id="upload-path" type="text" readonly>
      </label>
    `;
    document.getElementById("upload-terraform-kind")
      .addEventListener("change", updateTerraformUploadKind);
    updateTerraformUploadKind();
    return;
  }
  if (repo.format === "swift") {
    fields.innerHTML = `
      <label>
        <span>Scope</span>
        <input id="upload-swift-scope" type="text" placeholder="acme" required>
      </label>
      <label>
        <span>Package name</span>
        <input id="upload-swift-name" type="text" placeholder="library" required>
      </label>
      <label>
        <span>Version</span>
        <input id="upload-swift-version" type="text" placeholder="1.0.0" required>
      </label>
      <label class="full-width">
        <span>Registry metadata JSON</span>
        <textarea id="upload-swift-metadata" rows="4" placeholder='{"repositoryURLs":["https://github.com/acme/library"]}'>{}</textarea>
      </label>
      <label>
        <span>Signature format</span>
        <input id="upload-swift-signature-format" type="text" value="cms-1.0.0" placeholder="cms-1.0.0">
      </label>
      <label class="upload-file">
        <span>Source archive</span>
        <input id="upload-file" type="file" accept=".zip,application/zip" required>
      </label>
      <label class="upload-file">
        <span>Source archive signature (optional)</span>
        <input id="upload-swift-source-signature" type="file">
      </label>
      <label class="upload-file">
        <span>Metadata signature (optional)</span>
        <input id="upload-swift-metadata-signature" type="file">
      </label>
      <label class="upload-path">
        <span>Release coordinate</span>
        <input id="upload-path" type="text" readonly>
      </label>
    `;
    return;
  }
  if (repo.format === "conda") {
    fields.innerHTML = `
      <label>
        <span>Channel path (optional)</span>
        <input id="upload-conda-channel" type="text" placeholder="team/release">
      </label>
      <label>
        <span>Subdir</span>
        <input id="upload-conda-subdir" type="text" value="noarch" placeholder="linux-64 or noarch" required>
      </label>
      <label class="upload-file">
        <span>Conda package</span>
        <input id="upload-file" type="file" accept=".conda,.tar.bz2,application/zip,application/x-bzip2" required>
      </label>
      <div class="muted-row full-width">Upload a canonical <code>.conda</code> or <code>.tar.bz2</code> package. The server validates <code>info/index.json</code>, filename, subdir, checksums, and archive limits.</div>
      <label class="upload-path">
        <span>Package path</span>
        <input id="upload-path" type="text" readonly>
      </label>
    `;
    return;
  }
  if (repo.format === "apt") {
    fields.innerHTML = `
      <label class="upload-file">
        <span>Debian binary package</span>
        <input id="upload-file" type="file" accept=".deb,application/vnd.debian.binary-package" required>
      </label>
      <div class="muted-row full-width">The server safely inspects the control archive, validates package identity and architecture, stores the canonical pool asset, then atomically publishes signed metadata.</div>
      <label class="upload-path">
        <span>Package path</span>
        <input id="upload-path" type="text" value="Canonical pool path is determined from package control metadata" readonly>
      </label>
    `;
    return;
  }
  if (repo.format === "alpine") {
    const settings = repo.alpine || {};
    fields.innerHTML = `
      <label>
        <span>Distribution</span>
        <input id="upload-alpine-distribution" type="text" value="${escapeHtml(settings.distributions?.[0] || "v3.23")}" required>
      </label>
      <label>
        <span>Channel</span>
        <input id="upload-alpine-channel" type="text" value="${escapeHtml(settings.channels?.[0] || "main")}" required>
      </label>
      <label>
        <span>Repository architecture</span>
        <input id="upload-alpine-architecture" type="text" value="${escapeHtml(settings.architectures?.[0] || "x86_64")}" required>
      </label>
      <label class="upload-file">
        <span>APK v2 package</span>
        <input id="upload-file" type="file" accept=".apk,application/vnd.alpine.apk" required>
      </label>
      <div class="muted-row full-width">The server safely inspects concatenated gzip/tar members and validates <code>.PKGINFO</code>, datahash, filename, architecture, checksums, and resource limits before publishing a signed index snapshot.</div>
      <label class="upload-path">
        <span>Package path</span>
        <input id="upload-path" type="text" value="Package filename is read from the selected APK" readonly>
      </label>
    `;
    return;
  }
  if (repo.format === "r") {
    fields.innerHTML = `
      <label class="upload-file">
        <span>R package</span>
        <input id="upload-file" type="file" accept=".tar.gz,.tgz,.zip,application/gzip,application/x-gzip,application/zip" required>
      </label>
      <p class="upload-help">Upload a source <code>.tar.gz</code>, Windows <code>.zip</code>, macOS <code>.tgz</code>, or Linux <code>.tar.gz</code> package. Choose a directory matching the target platform and R version.</p>
      <label class="upload-path">
        <span>Package path</span>
        <input id="upload-r-namespace" type="text" value="src/contrib" list="upload-r-namespaces" required>
        <datalist id="upload-r-namespaces">
          <option value="src/contrib">Source</option>
          <option value="bin/windows/contrib/4.5">Windows / R 4.5</option>
          <option value="bin/macosx/big-sur-arm64/contrib/4.5">macOS ARM64 / R 4.5</option>
          <option value="bin/linux/noble-x86_64/4.5/src/contrib">Linux noble x86_64 / R 4.5</option>
        </datalist>
      </label>
    `;
    return;
  }
  if (repo.format === "ansiblegalaxy") {
    fields.innerHTML = `
      <label class="upload-file">
        <span>Collection artifact</span>
        <input id="upload-file" type="file" accept=".tar.gz,application/gzip,application/x-gzip" required>
      </label>
      <div class="muted-row full-width">Use the canonical <code>namespace-name-version.tar.gz</code> artifact produced by <code>ansible-galaxy collection build</code>. The server validates MANIFEST.json, FILES.json, identity, and checksums.</div>
      <label class="upload-path">
        <span>Collection artifact</span>
        <input id="upload-path" type="text" readonly>
      </label>
    `;
    return;
  }
  renderUploadSpecFields(repo);
}

function uploadSpecFieldLabel(name) {
  const labels = {
    asset: "File",
    directory: "Directory",
    filename: "Filename",
  };
  return labels[name] || name
    .replaceAll("-", " ")
    .replace(/\b\w/g, (character) => character.toUpperCase());
}

function uploadSpecComponentField(field) {
  const label = uploadSpecFieldLabel(field.name);
  const id = `upload-spec-component-${field.name}`;
  if (field.type === "BOOLEAN") {
    return `
      <label class="upload-check">
        <input id="${escapeHtml(id)}" data-upload-component-field="${escapeHtml(field.name)}" type="checkbox">
        <span>${escapeHtml(label)}</span>
      </label>
    `;
  }
  const value = field.name === "directory" ? "/" : "";
  return `
    <label class="${field.name === "directory" ? "full-width" : ""}">
      <span>${escapeHtml(label)}</span>
      <input id="${escapeHtml(id)}" data-upload-component-field="${escapeHtml(field.name)}"
        type="text" value="${escapeHtml(value)}"
        placeholder="${escapeHtml(field.description || "")}" ${field.optional ? "" : "required"}>
    </label>
  `;
}

function uploadSpecAssetRow(spec, index) {
  const fields = [...(spec.assetFields || [])]
    .sort((left, right) => (left.type === "FILE" ? -1 : right.type === "FILE" ? 1 : 0))
    .map((field) => {
      const label = uploadSpecFieldLabel(field.name);
      if (field.type === "FILE") {
        return `
          <label class="upload-file">
            <span>${escapeHtml(label)}</span>
            <input class="upload-spec-file" data-upload-asset-field="${escapeHtml(field.name)}"
              type="file" ${field.optional ? "" : "required"}>
          </label>
        `;
      }
      return `
        <label>
          <span>${escapeHtml(label)}</span>
          <input class="upload-spec-asset-field" data-upload-asset-field="${escapeHtml(field.name)}"
            data-upload-autofill="${field.name === "filename" ? "true" : "false"}"
            type="text" placeholder="${escapeHtml(field.description || "")}" ${field.optional ? "" : "required"}>
        </label>
      `;
    }).join("");
  return `
    <div class="upload-asset-row upload-spec-asset-row" data-asset-index="${index}">
      ${fields}
      ${spec.multipleUpload
        ? `<button class="secondary-button upload-spec-remove-asset" type="button">Remove</button>`
        : ""}
    </div>
  `;
}

function renderUploadSpecFields(repo) {
  const fields = document.getElementById("upload-fields");
  const spec = selectedUploadSpec(repo);
  if (!spec) {
    fields.innerHTML = '<div class="muted-row upload-empty">No upload definition is available.</div>';
    return;
  }
  fields.innerHTML = `
    ${(spec.componentFields || []).map(uploadSpecComponentField).join("")}
    <div class="upload-assets" id="upload-spec-assets">
      ${Array.from({ length: uploadAssetCount }, (_, index) => uploadSpecAssetRow(spec, index + 1)).join("")}
    </div>
    ${spec.multipleUpload
      ? '<button class="secondary-button upload-add-asset" id="upload-spec-add-asset" type="button">Add asset</button>'
      : ""}
    <label class="upload-path">
      <span>Path</span>
      <textarea id="upload-path" readonly></textarea>
    </label>
  `;
  document.querySelectorAll(".upload-spec-asset-row").forEach(bindUploadSpecAssetRow);
  syncUploadSpecRemoveButtons();
  document.getElementById("upload-spec-add-asset")?.addEventListener("click", () => {
    uploadAssetCount += 1;
    const assets = document.getElementById("upload-spec-assets");
    assets.insertAdjacentHTML("beforeend", uploadSpecAssetRow(spec, uploadAssetCount));
    bindUploadSpecAssetRow(assets.lastElementChild);
    syncUploadSpecRemoveButtons();
    updateUploadPath();
  });
}

function bindUploadSpecAssetRow(row) {
  const file = row.querySelector(".upload-spec-file");
  const filename = row.querySelector('[data-upload-asset-field="filename"]');
  file?.addEventListener("change", () => {
    if (filename && (filename.dataset.uploadAutofill === "true" || !filename.value.trim())) {
      filename.value = file.files?.[0]?.name || "";
      filename.dataset.uploadAutofill = "true";
    }
    updateUploadPath();
  });
  filename?.addEventListener("input", () => {
    filename.dataset.uploadAutofill = "false";
  });
  row.querySelector(".upload-spec-remove-asset")?.addEventListener("click", () => {
    if (document.querySelectorAll(".upload-spec-asset-row").length <= 1) return;
    row.remove();
    uploadAssetCount = document.querySelectorAll(".upload-spec-asset-row").length;
    syncUploadSpecRemoveButtons();
    updateUploadPath();
  });
}

function syncUploadSpecRemoveButtons() {
  const disabled = document.querySelectorAll(".upload-spec-asset-row").length <= 1;
  document.querySelectorAll(".upload-spec-remove-asset").forEach((button) => {
    button.disabled = disabled;
  });
}

function updateTerraformUploadKind() {
  const kind = uploadFieldValue("upload-terraform-kind") || "module";
  document.querySelectorAll("[data-terraform-kind]").forEach((label) => {
    const active = label.dataset.terraformKind === kind;
    label.hidden = !active;
    const input = label.querySelector("input");
    if (input) input.required = active;
  });
  updateUploadPath();
}

function mavenAssetRows() {
  return Array.from({ length: uploadAssetCount }, (_, index) => {
    const number = index + 1;
    return `
      <div class="upload-asset-row" data-asset-index="${number}">
        <label>
          <span>Classifier</span>
          <input class="upload-classifier" type="text">
        </label>
        <label>
          <span>Extension</span>
          <input class="upload-extension" list="upload-extension-options" type="text" value="${number === 1 ? "jar" : ""}" required>
        </label>
        <label class="upload-file">
          <span>File</span>
          <input class="upload-file-input" type="file" required>
        </label>
        <button class="secondary-button upload-remove-asset" type="button" ${uploadAssetCount === 1 ? "disabled" : ""}>Remove</button>
      </div>
    `;
  }).join("");
}

function conanAssetRows() {
  return Array.from({ length: uploadAssetCount }, (_, index) => {
    const number = index + 1;
    const suggested = number === 1
      ? "conanfile.py"
      : number === 2 ? "conanmanifest.txt" : "";
    return `
      <div class="upload-asset-row conan-upload-asset-row" data-asset-index="${number}">
        <label>
          <span>Relative path</span>
          <input class="upload-conan-filename" type="text" value="${suggested}" placeholder="conan_package.tgz">
        </label>
        <label class="upload-file">
          <span>File</span>
          <input class="upload-conan-file" type="file" required>
        </label>
        <button class="secondary-button upload-remove-asset upload-conan-remove-asset" type="button" ${uploadAssetCount === 1 ? "disabled" : ""}>Remove</button>
      </div>
    `;
  }).join("");
}

function bindConanAssetRows() {
  document.querySelectorAll(".upload-conan-filename, .upload-conan-file").forEach((input) => {
    input.addEventListener("input", updateUploadPath);
    input.addEventListener("change", updateUploadPath);
  });
  document.querySelectorAll(".upload-conan-remove-asset").forEach((button) => {
    button.addEventListener("click", () => {
      if (uploadAssetCount <= 1) return;
      uploadAssetCount -= 1;
      document.getElementById("upload-conan-assets").innerHTML = conanAssetRows();
      bindConanAssetRows();
      updateUploadPath();
    });
  });
}

function bindRemoveAssetButtons() {
  document.querySelectorAll(".upload-remove-asset").forEach((button) => {
    button.addEventListener("click", () => {
      if (uploadAssetCount <= 1) return;
      uploadAssetCount -= 1;
      document.getElementById("upload-assets").innerHTML = mavenAssetRows();
      bindRemoveAssetButtons();
      updateUploadPath();
    });
  });
}

function uploadFieldValue(id) {
  const node = document.getElementById(id);
  return node ? node.value.trim() : "";
}

function computedUploadPaths() {
  const repo = selectedUploadRepository();
  if (!repo) return [];
  const specRows = Array.from(document.querySelectorAll(".upload-spec-asset-row"));
  if (specRows.length) {
    const directory = document.querySelector('[data-upload-component-field="directory"]')?.value || "/";
    const prefix = directory.trim().replaceAll("\\", "/").replace(/^\/+|\/+$/g, "");
    return specRows.map((row) => {
      const filename = row.querySelector('[data-upload-asset-field="filename"]')?.value?.trim()
        || row.querySelector(".upload-spec-file")?.files?.[0]?.name;
      return filename ? `/${[prefix, filename.replace(/^\/+/, "")].filter(Boolean).join("/")}` : "";
    }).filter(Boolean);
  }
  if (repo.format === "conan") {
    const name = uploadFieldValue("upload-conan-name");
    const version = uploadFieldValue("upload-conan-version");
    const user = uploadFieldValue("upload-conan-user") || "_";
    const channel = uploadFieldValue("upload-conan-channel") || "_";
    const rrev = uploadFieldValue("upload-conan-rrev");
    const packageId = uploadFieldValue("upload-conan-package-id");
    const prev = uploadFieldValue("upload-conan-prev");
    if (!name || !version || !rrev) return [];
    let root = `${user}/${name}/${version}/${channel}#${rrev}`;
    if (packageId && prev) root += `/packages/${packageId}/revisions/${prev}/files`;
    return Array.from(document.querySelectorAll(".conan-upload-asset-row"))
      .map((row) => {
        const file = row.querySelector(".upload-conan-file")?.files?.[0];
        const path = row.querySelector(".upload-conan-filename")?.value?.trim() || file?.name;
        return path ? `${root}/${path}` : "";
      })
      .filter(Boolean);
  }
  if (repo.format === "terraform") {
    const kind = uploadFieldValue("upload-terraform-kind");
    const namespace = uploadFieldValue("upload-terraform-namespace");
    const name = uploadFieldValue("upload-terraform-name");
    const version = uploadFieldValue("upload-terraform-version");
    const file = document.getElementById("upload-file")?.files?.[0];
    if (!kind || !namespace || !name || !version || !file) return [];
    if (kind === "module") {
      const system = uploadFieldValue("upload-terraform-system");
      return system
        ? [`v1/modules/${namespace}/${name}/${system}/${version}/${file.name}`]
        : [];
    }
    const os = uploadFieldValue("upload-terraform-os");
    const arch = uploadFieldValue("upload-terraform-arch");
    return os && arch
      ? [`v1/providers/${namespace}/${name}/${version}/download/${os}/${arch}`]
      : [];
  }
  if (repo.format === "swift") {
    const scope = uploadFieldValue("upload-swift-scope");
    const name = uploadFieldValue("upload-swift-name");
    const version = uploadFieldValue("upload-swift-version");
    const archive = document.getElementById("upload-file")?.files?.[0];
    return scope && name && version && archive ? [`${scope}/${name}/${version}`] : [];
  }
  if (repo.format === "conda") {
    const channel = uploadFieldValue("upload-conda-channel").replace(/^\/+|\/+$/g, "");
    const subdir = uploadFieldValue("upload-conda-subdir");
    const file = document.getElementById("upload-file")?.files?.[0];
    return subdir && file ? [[channel, subdir, file.name].filter(Boolean).join("/")] : [];
  }
  if (repo.format === "ansiblegalaxy") {
    const file = document.getElementById("upload-file")?.files?.[0];
    return file ? [file.name] : [];
  }
  if (repo.format !== "maven2") {
    const file = document.getElementById("upload-file")?.files?.[0];
    return file ? [file.name] : [];
  }
  const groupId = uploadFieldValue("upload-group-id");
  const artifactId = uploadFieldValue("upload-artifact-id");
  const version = uploadFieldValue("upload-version");
  if (!groupId || !artifactId || !version) return [];
  const paths = [];
  document.querySelectorAll(".upload-asset-row").forEach((row) => {
    const classifier = row.querySelector(".upload-classifier").value.trim();
    const extension = row.querySelector(".upload-extension").value.trim() || "jar";
    const filename = `${artifactId}-${version}${classifier ? `-${classifier}` : ""}.${extension.replace(/^\.+/, "")}`;
    paths.push(`${groupId.replaceAll(".", "/")}/${artifactId}/${version}/${filename}`);
  });
  const generatePom = document.getElementById("upload-generate-pom")?.checked;
  const hasPom = paths.some((path) => path.endsWith(".pom"));
  if (generatePom && !hasPom) {
    paths.push(`${groupId.replaceAll(".", "/")}/${artifactId}/${version}/${artifactId}-${version}.pom`);
  }
  return paths;
}

function updateUploadPath() {
  const target = document.getElementById("upload-path");
  if (!target) return;
  const value = computedUploadPaths().join("\n");
  target.value = value;
}

function setUploadStatus(message, tone = "") {
  const status = document.getElementById("upload-status");
  status.textContent = message;
  status.className = `upload-status ${tone}`.trim();
}

async function uploadSelectedAsset(event) {
  event.preventDefault();
  const repo = selectedUploadRepository();
  if (!repo) {
    setUploadStatus("Repository is required.", "error");
    return;
  }
  const form = new FormData();
  try {
    buildUploadForm(repo, form);
  } catch (error) {
    setUploadStatus(error.message, "error");
    return;
  }
  const submit = document.getElementById("upload-submit");
  submit.disabled = true;
  setUploadStatus("Uploading...");
  try {
    const response = await fetch(`/service/rest/v1/components?repository=${encodeURIComponent(repo.name)}`, {
      method: "POST",
      body: form,
    });
    if (!response.ok) {
      throw new Error(await uploadError(response));
    }
    treeCache.clear();
    clearUploadForm();
    setUploadStatus(`Uploaded to ${repo.name}`, "ok");
  } catch (error) {
    setUploadStatus(`Upload failed: ${error.message}`, "error");
  } finally {
    submit.disabled = false;
  }
}

function clearUploadForm() {
  uploadAssetCount = 1;
  renderUploadFields();
  updateUploadPath();
}

function buildUploadForm(repo, form) {
  if (repo.format === "ohpm") {
    const har = document.getElementById("upload-file")?.files?.[0];
    const hsp = document.getElementById("upload-ohpm-hsp")?.files?.[0];
    const bundle = har && /\.(tgz|tar\.gz)$/.test(har.name);
    if (!har || (!bundle && !har.name.endsWith(".har")) || (hsp && !hsp.name.endsWith(".hsp")) || (bundle && hsp)) {
      throw new Error("Select a HAR archive with its paired HSP, or one complete HSP tgz bundle.");
    }
    form.append("ohpm.asset", har, har.name);
    if (hsp) form.append("ohpm.hsp", hsp, hsp.name);
    form.append("ohpm.tag", uploadFieldValue("upload-ohpm-tag") || "latest");
    return;
  }
  if (repo.format === "maven2") {
    const groupId = uploadFieldValue("upload-group-id");
    const artifactId = uploadFieldValue("upload-artifact-id");
    const version = uploadFieldValue("upload-version");
    if (!groupId || !artifactId || !version) {
      throw new Error("Group ID, Artifact ID, and Version are required.");
    }
    form.append("maven2.groupId", groupId);
    form.append("maven2.artifactId", artifactId);
    form.append("maven2.version", version);
    const packaging = uploadFieldValue("upload-packaging");
    if (packaging) form.append("maven2.packaging", packaging);
    if (document.getElementById("upload-generate-pom")?.checked) {
      form.append("maven2.generate-pom", "true");
    }
    const rows = Array.from(document.querySelectorAll(".upload-asset-row"));
    if (!rows.length) throw new Error("At least one asset is required.");
    rows.forEach((row, index) => {
      const file = row.querySelector(".upload-file-input").files[0];
      const extension = row.querySelector(".upload-extension").value.trim();
      const classifier = row.querySelector(".upload-classifier").value.trim();
      if (!file || !extension) throw new Error("Each Maven asset requires File and Extension.");
      const assetKey = `maven2.asset${index + 1}`;
      form.append(assetKey, file, file.name);
      form.append(`${assetKey}.extension`, extension.replace(/^\.+/, ""));
      if (classifier) form.append(`${assetKey}.classifier`, classifier);
    });
    return;
  }
  if (repo.format === "conan") {
    const name = uploadFieldValue("upload-conan-name");
    const version = uploadFieldValue("upload-conan-version");
    const user = uploadFieldValue("upload-conan-user");
    const channel = uploadFieldValue("upload-conan-channel");
    const rrev = uploadFieldValue("upload-conan-rrev");
    const packageId = uploadFieldValue("upload-conan-package-id");
    const prev = uploadFieldValue("upload-conan-prev");
    if (!name || !version || !rrev) {
      throw new Error("Recipe name, Recipe version, and RREV are required.");
    }
    if (Boolean(packageId) !== Boolean(prev)) {
      throw new Error("Package ID and PREV must either both be provided or both be empty.");
    }
    if (channel && !user) throw new Error("A Conan channel requires a user.");
    const rows = Array.from(document.querySelectorAll(".conan-upload-asset-row"));
    const files = rows.map((row) => ({
      file: row.querySelector(".upload-conan-file")?.files?.[0],
      path: row.querySelector(".upload-conan-filename")?.value?.trim(),
    }));
    if (!files.length || files.some((entry) => !entry.file)) {
      throw new Error("Every Conan revision row requires a file.");
    }
    files.forEach((entry) => {
      if (!entry.path) entry.path = entry.file.name;
    });
    if (files.filter((entry) => entry.path === "conanmanifest.txt").length !== 1) {
      throw new Error("A Conan revision requires exactly one conanmanifest.txt.");
    }
    form.append("conan.name", name);
    form.append("conan.version", version);
    if (user) form.append("conan.user", user);
    if (channel) form.append("conan.channel", channel);
    form.append("conan.rrev", rrev);
    if (packageId) form.append("conan.package-id", packageId);
    if (prev) form.append("conan.prev", prev);
    files.forEach((entry, index) => {
      const key = `conan.asset${index + 1}`;
      form.append(key, entry.file, entry.file.name);
      form.append(`${key}.filename`, entry.path);
    });
    return;
  }
  if (repo.format === "terraform") {
    const kind = uploadFieldValue("upload-terraform-kind");
    const namespace = uploadFieldValue("upload-terraform-namespace");
    const name = uploadFieldValue("upload-terraform-name");
    const version = uploadFieldValue("upload-terraform-version");
    const file = document.getElementById("upload-file")?.files?.[0];
    if (!kind || !namespace || !name || !version || !file) {
      throw new Error("Package kind, Namespace, Name, Version, and File are required.");
    }
    form.append("terraform.kind", kind);
    form.append("terraform.namespace", namespace);
    form.append("terraform.name", name);
    form.append("terraform.version", version);
    if (kind === "module") {
      const system = uploadFieldValue("upload-terraform-system");
      if (!system) throw new Error("Target system is required for a Terraform module.");
      form.append("terraform.system", system);
    } else if (kind === "provider") {
      const os = uploadFieldValue("upload-terraform-os");
      const arch = uploadFieldValue("upload-terraform-arch");
      const protocols = uploadFieldValue("upload-terraform-protocols");
      if (!os || !arch) {
        throw new Error("Operating system and Architecture are required for a Terraform provider.");
      }
      form.append("terraform.os", os);
      form.append("terraform.arch", arch);
      if (protocols) form.append("terraform.protocols", protocols);
    } else {
      throw new Error("Package kind must be module or provider.");
    }
    form.append("terraform.asset", file, file.name);
    return;
  }
  if (repo.format === "swift") {
    const scope = uploadFieldValue("upload-swift-scope");
    const name = uploadFieldValue("upload-swift-name");
    const version = uploadFieldValue("upload-swift-version");
    const archive = document.getElementById("upload-file")?.files?.[0];
    if (!scope || !name || !version || !archive) {
      throw new Error("Scope, Package name, Version, and Source archive are required.");
    }
    form.append("swift.scope", scope);
    form.append("swift.name", name);
    form.append("swift.version", version);
    const metadata = uploadFieldValue("upload-swift-metadata");
    if (metadata) form.append("swift.metadata", metadata);
    const sourceSignature = document.getElementById("upload-swift-source-signature")?.files?.[0];
    const metadataSignature = document.getElementById("upload-swift-metadata-signature")?.files?.[0];
    const signatureFormat = uploadFieldValue("upload-swift-signature-format");
    if (sourceSignature) {
      form.append("swift.source-archive-signature", sourceSignature, sourceSignature.name);
      if (signatureFormat) form.append("swift.signature-format", signatureFormat);
    }
    if (metadataSignature) {
      form.append("swift.metadata-signature", metadataSignature, metadataSignature.name);
    }
    form.append("swift.source-archive", archive, archive.name);
    return;
  }
  if (repo.format === "conda") {
    const channel = uploadFieldValue("upload-conda-channel").replace(/^\/+|\/+$/g, "");
    const subdir = uploadFieldValue("upload-conda-subdir");
    const file = document.getElementById("upload-file")?.files?.[0];
    if (!subdir || !file || !(file.name.endsWith(".conda") || file.name.endsWith(".tar.bz2"))) {
      throw new Error("Subdir and a .conda or .tar.bz2 package are required.");
    }
    if (channel) form.append("conda.channel", channel);
    form.append("conda.subdir", subdir);
    form.append("conda.asset", file, file.name);
    return;
  }
  if (repo.format === "ansiblegalaxy") {
    const file = document.getElementById("upload-file")?.files?.[0];
    if (!file || !/^[A-Za-z0-9_]+-[A-Za-z0-9_]+-[0-9A-Za-z.+-]+\.tar\.gz$/.test(file.name)) {
      throw new Error("A canonical namespace-name-version.tar.gz collection artifact is required.");
    }
    form.append("ansiblegalaxy.asset", file, file.name);
    return;
  }
  if (repo.format === "apt") {
    const file = document.getElementById("upload-file")?.files?.[0];
    if (!file || !file.name.toLowerCase().endsWith(".deb")) {
      throw new Error("A .deb package is required.");
    }
    form.append("apt.asset", file, file.name);
    return;
  }
  if (repo.format === "alpine") {
    const file = document.getElementById("upload-file")?.files?.[0];
    const distribution = uploadFieldValue("upload-alpine-distribution");
    const channel = uploadFieldValue("upload-alpine-channel");
    const architecture = uploadFieldValue("upload-alpine-architecture");
    if (!distribution || !channel || !architecture
        || !file || !file.name.toLowerCase().endsWith(".apk")) {
      throw new Error("Distribution, channel, architecture, and an .apk package are required.");
    }
    form.append("alpine.distribution", distribution);
    form.append("alpine.channel", channel);
    form.append("alpine.repositoryArchitecture", architecture);
    form.append("alpine.asset", file, file.name);
    return;
  }
  if (repo.format === "r") {
    const file = document.getElementById("upload-file")?.files?.[0];
    const namespace = document.getElementById("upload-r-namespace")?.value?.trim();
    if (!namespace || !file || !/\.(tar\.gz|tgz|zip)$/.test(file.name)) {
      throw new Error("An R package (.tar.gz, .tgz or .zip) and Package Path are required.");
    }
    form.append("r.asset.pathId", namespace);
    form.append("r.asset", file, file.name);
    return;
  }
  const spec = selectedUploadSpec(repo);
  const rows = Array.from(document.querySelectorAll(".upload-spec-asset-row"));
  if (!spec || !rows.length) throw new Error("Upload definition is unavailable.");
  (spec.componentFields || []).forEach((field) => {
    const node = document.querySelector(`[data-upload-component-field="${CSS.escape(field.name)}"]`);
    const value = field.type === "BOOLEAN" ? (node?.checked ? "true" : "") : node?.value?.trim();
    if (!field.optional && !value) throw new Error(`${uploadSpecFieldLabel(field.name)} is required.`);
    if (value) form.append(`${repo.format}.${field.name}`, value);
  });
  if (!spec.multipleUpload && rows.length !== 1) {
    throw new Error("This repository format accepts exactly one asset.");
  }
  rows.forEach((row, index) => {
    const fileField = (spec.assetFields || []).find((field) => field.type === "FILE");
    const fileInput = fileField
      ? row.querySelector(`[data-upload-asset-field="${CSS.escape(fileField.name)}"]`)
      : null;
    const file = fileInput?.files?.[0];
    if (!fileField || !file) throw new Error("File is required.");
    const assetKey = spec.multipleUpload && fileField.name === "asset"
      ? `${repo.format}.asset${index + 1}`
      : `${repo.format}.${fileField.name}`;
    form.append(assetKey, file, file.name);
    (spec.assetFields || []).filter((field) => field.type !== "FILE").forEach((field) => {
      const node = row.querySelector(`[data-upload-asset-field="${CSS.escape(field.name)}"]`);
      const value = field.type === "BOOLEAN" ? (node?.checked ? "true" : "") : node?.value?.trim();
      if (!field.optional && !value) throw new Error(`${uploadSpecFieldLabel(field.name)} is required.`);
      if (value) form.append(`${assetKey}.${field.name}`, value);
    });
  });
}

async function uploadError(response) {
  const text = await response.text();
  if (!text) return `HTTP ${response.status}`;
  try {
    const json = JSON.parse(text);
    return json.error || json.message || text;
  } catch (_) {
    return text;
  }
}

async function renderSearch(
    format = DEFAULT_SEARCH_FORMAT,
    customFormat = activeCustomSearchFormat,
    dockerCursor = null,
    previousRows = []) {
  const seq = ++searchRequestSeq;
  const normalizedFormat = normalizeSearchFormat(format);
  activeCustomSearchFormat = normalizeCustomSearchFormat(customFormat);
  const keyword = document.getElementById("component-keyword").value.trim().toLowerCase();
  const target = `/browse/${searchHash(normalizedFormat, keyword, activeCustomSearchFormat)}`;
  const current = `${window.location.pathname}${window.location.search}${window.location.hash}`;
  if (current !== target) window.history.replaceState(null, "", target);
  window.kkrepoGlobalComponentSearch?.setKeyword(document, keyword);
  document.getElementById("component-table").innerHTML =
    '<tr><td colspan="7" class="muted-row">Searching...</td></tr>';
  let payload;
  try {
    payload = await fetchSearchComponents(
        normalizedFormat,
        keyword,
        activeCustomSearchFormat,
        dockerCursor);
  } catch (error) {
    if (seq !== searchRequestSeq) return;
    document.getElementById("component-total").textContent = "0";
    document.getElementById("component-table").innerHTML =
      `<tr><td colspan="7" class="muted-row">Search failed: ${escapeHtml(error.message)}</td></tr>`;
    return;
  }
  if (seq !== searchRequestSeq) return;
  const rows = [...previousRows, ...(payload.items || [])];
  componentsCache = rows;
  document.getElementById("component-total").textContent = rows.length.toLocaleString("en-US");
  if (!rows.length) {
    document.getElementById("component-table").innerHTML =
      `<tr><td colspan="7" class="muted-row">${payload.dockerCursor ? "No matching components in this page." : "No components found."}</td></tr>`;
  } else {
    document.getElementById("component-table").innerHTML = rows.map((component, index) => {
      const browsePath = componentBrowsePath(component);
      const title = browsePath
        ? `Open ${component.repository}/${browsePath} in Browse`
        : `Open ${component.repository} in Browse`;
      return `
      <tr class="component-result-row" data-component-result-index="${index}" tabindex="0" title="${escapeHtml(title)}">
        <td class="icon-column">${lucideIcon("package-search", "component-icon")}</td>
        <td>${escapeHtml(component.name)}</td>
        <td>${component.group ? escapeHtml(component.group) : lucideIcon("circle-slash", "health-muted")}</td>
        <td>${escapeHtml(component.version)}</td>
        <td>${escapeHtml(component.format)}</td>
        <td>${escapeHtml(component.repository)}${component.details?.sourceRepository && component.details.sourceRepository !== component.repository
          ? ` <span class="health-muted">(${escapeHtml(component.details.sourceRepository)})</span>` : ""}</td>
        <td class="expand-column">${lucideIcon("chevron-right")}</td>
      </tr>
    `;
    }).join("");
  }
  if (payload.dockerCursor) {
    const table = document.getElementById("component-table");
    table.insertAdjacentHTML("beforeend", '<tr><td colspan="7"><button type="button" id="continue-docker-search">Continue Docker search</button></td></tr>');
    document.getElementById("continue-docker-search").addEventListener("click", () => {
      const unchanged = document.getElementById("component-keyword").value.trim().toLowerCase() === keyword;
      return renderSearch(normalizedFormat, activeCustomSearchFormat,
          unchanged ? payload.dockerCursor : null, unchanged ? rows : []);
    });
  }
  document.querySelectorAll("#component-table .component-result-row").forEach((tr) => {
    const result = rows[Number(tr.dataset.componentResultIndex)];
    tr.addEventListener("click", () => openSearchResult(result));
    tr.addEventListener("keydown", (event) => {
      if (event.key !== "Enter" && event.key !== " ") return;
      event.preventDefault();
      openSearchResult(result);
    });
  });
}

function switchView(view) {
  document.querySelectorAll(".view").forEach((item) => {
    item.classList.toggle("is-active", item.id === `${view}-view`);
  });
  document.querySelectorAll(".side-item").forEach((item) => {
    item.classList.toggle("is-active", view !== "search" && item.dataset.view === view);
  });
  if (view !== "search") clearSearchFormatSelection();
  // when leaving Browse, restore the original tools/frame
  if (view !== "browse") {
    const drill = document.getElementById("browse-drill");
    if (drill) drill.remove();
    const tools = document.querySelector("#browse-view .table-tools");
    if (tools) tools.style.display = "";
    const frame = document.getElementById("repository-table").parentElement.parentElement;
    frame.style.display = "";
  }
}

function setSearchSubnavOpen(open) {
  const toggle = document.querySelector('.side-item[data-view="search"]');
  const subnav = document.getElementById("search-subnav");
  if (!toggle || !subnav) return;
  toggle.classList.toggle("is-expanded", open);
  toggle.setAttribute("aria-expanded", open ? "true" : "false");
  subnav.hidden = !open;
}

function clearSearchFormatSelection() {
  document.querySelectorAll(".side-subitem").forEach((entry) => {
    entry.classList.remove("is-active");
  });
}

function customSearchFormatOptionElements() {
  return Array.from(document.querySelectorAll("[data-custom-search-format]"));
}

function visibleCustomSearchFormatOptionElements() {
  return customSearchFormatOptionElements().filter((option) => !option.hidden);
}

function setActiveCustomSearchFormatOption(format, scroll = false) {
  const filter = document.getElementById("component-custom-format-filter");
  activeCustomSearchFormatOption = format || null;
  let activeOption = null;
  customSearchFormatOptionElements().forEach((option) => {
    const active = !option.hidden
      && option.dataset.customSearchFormat === activeCustomSearchFormatOption;
    option.classList.toggle("is-active", active);
    if (active) activeOption = option;
  });
  if (activeOption) {
    filter.setAttribute("aria-activedescendant", activeOption.id);
    if (scroll) activeOption.scrollIntoView({ block: "nearest" });
  } else {
    filter.removeAttribute("aria-activedescendant");
  }
}

function filterCustomSearchFormatOptions() {
  const filter = document.getElementById("component-custom-format-filter");
  const empty = document.getElementById("component-custom-format-empty");
  const query = filter.value.trim().toLowerCase();
  customSearchFormatOptionElements().forEach((option) => {
    const searchable = `${option.dataset.customSearchFormat} ${option.textContent}`.toLowerCase();
    option.hidden = Boolean(query) && !searchable.includes(query);
  });
  const visible = visibleCustomSearchFormatOptionElements();
  empty.hidden = visible.length > 0;
  const currentActive = visible.find(
      (option) => option.dataset.customSearchFormat === activeCustomSearchFormatOption);
  const selected = visible.find(
      (option) => option.dataset.customSearchFormat === activeCustomSearchFormat);
  setActiveCustomSearchFormatOption(
      (currentActive || selected || visible[0])?.dataset.customSearchFormat || null);
}

function syncCustomSearchFormatCombobox() {
  const select = document.getElementById("component-custom-format");
  const value = document.getElementById("component-custom-format-value");
  const normalized = normalizeCustomSearchFormat(activeCustomSearchFormat);
  activeCustomSearchFormat = normalized;
  select.value = normalized;
  value.innerHTML = `
    <span class="format-logo format-logo-${formatIconName(normalized)}" aria-hidden="true"></span>
    <span>${escapeHtml(searchFormatLabel(normalized))}</span>
  `;
  customSearchFormatOptionElements().forEach((option) => {
    option.setAttribute(
        "aria-selected",
        String(option.dataset.customSearchFormat === normalized));
  });
}

function openCustomSearchFormatCombobox() {
  const trigger = document.getElementById("component-custom-format-trigger");
  const popover = document.getElementById("component-custom-format-popover");
  const filter = document.getElementById("component-custom-format-filter");
  if (!popover.hidden) return;
  syncCustomSearchFormatCombobox();
  filter.value = "";
  activeCustomSearchFormatOption = activeCustomSearchFormat;
  filterCustomSearchFormatOptions();
  popover.hidden = false;
  trigger.setAttribute("aria-expanded", "true");
  filter.setAttribute("aria-expanded", "true");
  setTimeout(() => {
    filter.focus();
    setActiveCustomSearchFormatOption(activeCustomSearchFormatOption, true);
  }, 0);
}

function closeCustomSearchFormatCombobox(focusTrigger = false) {
  const trigger = document.getElementById("component-custom-format-trigger");
  const popover = document.getElementById("component-custom-format-popover");
  const filter = document.getElementById("component-custom-format-filter");
  popover.hidden = true;
  trigger.setAttribute("aria-expanded", "false");
  filter.setAttribute("aria-expanded", "false");
  filter.removeAttribute("aria-activedescendant");
  activeCustomSearchFormatOption = null;
  if (focusTrigger) trigger.focus();
}

function toggleCustomSearchFormatCombobox() {
  const popover = document.getElementById("component-custom-format-popover");
  if (popover.hidden) openCustomSearchFormatCombobox();
  else closeCustomSearchFormatCombobox(true);
}

function selectCustomSearchFormat(format) {
  const select = document.getElementById("component-custom-format");
  select.value = normalizeCustomSearchFormat(format);
  select.dispatchEvent(new Event("change", { bubbles: true }));
  closeCustomSearchFormatCombobox(true);
}

function moveActiveCustomSearchFormatOption(offset) {
  const options = visibleCustomSearchFormatOptionElements();
  if (options.length === 0) return;
  let currentIndex = options.findIndex(
      (option) => option.dataset.customSearchFormat === activeCustomSearchFormatOption);
  if (currentIndex < 0) currentIndex = offset > 0 ? -1 : 0;
  const nextIndex = (currentIndex + offset + options.length) % options.length;
  setActiveCustomSearchFormatOption(options[nextIndex].dataset.customSearchFormat, true);
}

function bindCustomSearchFormatCombobox() {
  const root = document.getElementById("component-custom-format-combobox");
  const select = document.getElementById("component-custom-format");
  const trigger = document.getElementById("component-custom-format-trigger");
  const filter = document.getElementById("component-custom-format-filter");
  const options = document.getElementById("component-custom-format-options");

  syncCustomSearchFormatCombobox();
  customSearchFormatOptionElements().forEach((option) => { option.tabIndex = -1; });
  trigger.addEventListener("click", toggleCustomSearchFormatCombobox);
  trigger.addEventListener("keydown", (event) => {
    if (event.key === "ArrowDown" || event.key === "ArrowUp") {
      event.preventDefault();
      openCustomSearchFormatCombobox();
      return;
    }
    if (event.key === "Escape") {
      event.preventDefault();
      closeCustomSearchFormatCombobox(true);
    }
  });
  select.addEventListener("change", (event) => {
    activeCustomSearchFormat = normalizeCustomSearchFormat(event.target.value);
    syncCustomSearchFormatCombobox();
  });
  filter.addEventListener("input", filterCustomSearchFormatOptions);
  filter.addEventListener("keydown", (event) => {
    if (event.key === "ArrowDown" || event.key === "ArrowUp") {
      event.preventDefault();
      moveActiveCustomSearchFormatOption(event.key === "ArrowDown" ? 1 : -1);
      return;
    }
    if (event.key === "Home" || event.key === "End") {
      event.preventDefault();
      const visible = visibleCustomSearchFormatOptionElements();
      const target = event.key === "Home" ? visible[0] : visible.at(-1);
      setActiveCustomSearchFormatOption(target?.dataset.customSearchFormat || null, true);
      return;
    }
    if (event.key === "Enter") {
      event.preventDefault();
      if (activeCustomSearchFormatOption) {
        selectCustomSearchFormat(activeCustomSearchFormatOption);
      }
      return;
    }
    if (event.key === "Escape") {
      event.preventDefault();
      closeCustomSearchFormatCombobox(true);
      return;
    }
    if (event.key === "Tab") closeCustomSearchFormatCombobox();
  });
  options.addEventListener("mousemove", (event) => {
    const option = event.target.closest("[data-custom-search-format]");
    if (option) setActiveCustomSearchFormatOption(option.dataset.customSearchFormat);
  });
  options.addEventListener("click", (event) => {
    const option = event.target.closest("[data-custom-search-format]");
    if (option) selectCustomSearchFormat(option.dataset.customSearchFormat);
  });
  document.addEventListener("click", (event) => {
    if (!root.contains(event.target)) closeCustomSearchFormatCombobox();
  });
}

function selectSearchFormat(format, customFormat = activeCustomSearchFormat) {
  activeSearchFormat = normalizeSearchFormat(format);
  activeCustomSearchFormat = normalizeCustomSearchFormat(customFormat);
  document.getElementById("component-search-title").textContent =
    searchPageTitle(activeSearchFormat);
  const customField = document.getElementById("component-custom-format-field");
  if (customField) customField.hidden = activeSearchFormat !== CUSTOM_SEARCH_FORMAT;
  syncCustomSearchFormatCombobox();
  if (activeSearchFormat !== CUSTOM_SEARCH_FORMAT) closeCustomSearchFormatCombobox();
  document.querySelectorAll(".side-subitem").forEach((entry) => {
    entry.classList.toggle("is-active", entry.dataset.searchFormat === activeSearchFormat);
  });
}

function applyHashRoute() {
  const route = parseBrowseHash();
  // Resolve data-dependent routes only after session and repository discovery. In particular,
  // an empty startup cache must not redirect signed-in users or discard repository deep links.
  if (!initialDataLoaded) {
    switchView(!route || route.view === "welcome" ? "welcome" : "loading");
    return Boolean(route);
  }
  if (!route) return false;
  if (route.view === "welcome") {
    showWelcome(false);
    canonicalizeBrowseRoute();
    return true;
  }
  if (route.view === "upload") {
    showUpload(false);
    canonicalizeBrowseRoute();
    return true;
  }
  if (route.view === "my-token") {
    showMyToken(false);
    canonicalizeBrowseRoute();
    return true;
  }
  if (route.view === "search") {
    showSearch(route.searchFormat, false, route.keyword, route.customSearchFormat);
    return true;
  }
  switchView("browse");
  if (route.repo && repositoryExists(route.repo)) {
    showRepositoryTree(route.repo, false, route.path || "", route.source || "");
  }
  else showRepositoryList(false);
  canonicalizeBrowseRoute();
  return true;
}

async function bootstrap() {
  const version = ++discoveryVersion;
  applyHashRoute();
  hydrateAuthSnapshot();

  const contextPromise = fetchUiContext()
    .then((context) => {
      if (version !== discoveryVersion) return false;
      applyUiContext(context);
      return true;
    })
    .catch(() => false);
  const repositoriesPromise = Promise.all([
      fetchRepositories(),
      fetchUploadSpecs(),
    ])
    .then(([repositories, uploadSpecs]) => {
      if (version !== discoveryVersion) return false;
      repositoriesCache = repositories;
      uploadSpecsCache = uploadSpecs;
      return true;
    })
    .catch((error) => {
      if (version !== discoveryVersion) return false;
      repositoriesCache = [];
      uploadSpecsCache = new Map();
      document.getElementById("repository-table").innerHTML =
        `<tr><td colspan="6" class="muted-row">Failed to load repositories: ${error.message}</td></tr>`;
      return false;
    });

  await Promise.all([contextPromise, repositoriesPromise]);
  if (version !== discoveryVersion) return;
  initialDataLoaded = true;
  // Re-read the current hash: the user may have navigated while the requests were pending.
  if (!applyHashRoute()) showWelcome(false);
  openPendingLoginIfRequested();
}

function ensureUploadableRepositories(force = false) {
  if (!currentSession) {
    uploadRepositoriesCache = [];
    uploadRepositoriesLoaded = true;
    updateTopbarAuth();
    renderUpload();
    return Promise.resolve();
  }
  if (!force && uploadRepositoriesLoaded) return Promise.resolve();
  if (uploadRepositoriesPromise) return uploadRepositoriesPromise;
  uploadRepositoriesLoaded = false;
  renderUpload();
  uploadRepositoriesPromise = fetchUploadableRepositories()
    .then((repositories) => {
      uploadRepositoriesCache = repositories;
    })
    .catch(() => {
      uploadRepositoriesCache = [];
    })
    .finally(() => {
      uploadRepositoriesLoaded = true;
      uploadRepositoriesPromise = null;
      updateTopbarAuth();
      renderUpload();
    });
  return uploadRepositoriesPromise;
}

async function handleLoginSuccess(event) {
  // A successful login starts a newer discovery. Its data and route must not wait for,
  // or be overwritten by, an earlier anonymous bootstrap or login refresh.
  const version = ++discoveryVersion;
  const target = safeLocalReturnTo(event.detail?.returnTo) || currentReturnTo();
  try {
    const [context, repositories, uploadSpecs] = await Promise.all([
      fetchUiContext(),
      fetchRepositories(),
      fetchUploadSpecs(),
    ]);
    if (version !== discoveryVersion) return;
    applyUiContext(context);
    repositoriesCache = repositories;
    uploadSpecsCache = uploadSpecs;
    uploadRepositoriesLoaded = false;
    uploadRepositoriesCache = [];
    initialDataLoaded = true;
    if (!applyHashRoute()) showWelcome(false);
  } catch (error) {
    if (version !== discoveryVersion) return;
    window.location.href = target;
    return;
  }
  const current = `${window.location.pathname}${window.location.search}${window.location.hash}`;
  if (target !== current) window.location.href = target;
}

document.querySelectorAll(".side-item").forEach((item) => {
  item.addEventListener("click", () => {
    const view = item.dataset.view;
    if (view === "search") {
      const subnav = document.getElementById("search-subnav");
      setSearchSubnavOpen(subnav ? subnav.hidden : true);
      return;
    }
    if (view === "browse") showRepositoryList();
    else if (view === "upload") showUpload();
    else if (view === "welcome") showWelcome();
  });
});

document.querySelectorAll(".side-subitem").forEach((item) => {
  item.addEventListener("click", () => {
    showSearch(item.dataset.searchFormat);
  });
});

document.getElementById("repository-filter").addEventListener("input", () => {
  if (state.mode === "repos") renderRepoList();
});
bindCustomSearchFormatCombobox();
document.querySelectorAll("[data-repo-sort]").forEach((button) => {
  button.addEventListener("click", () => toggleRepositorySort(button.dataset.repoSort));
});
document.getElementById("upload-repository").addEventListener("change", () => {
  uploadAssetCount = 1;
  renderUploadFields();
  updateUploadPath();
});
document.getElementById("upload-fields").addEventListener("input", updateUploadPath);
document.getElementById("upload-fields").addEventListener("change", updateUploadPath);
document.getElementById("component-search-form").addEventListener("submit", (event) => {
  event.preventDefault();
  renderSearch(activeSearchFormat, activeCustomSearchFormat);
});
document.getElementById("upload-form").addEventListener("submit", uploadSelectedAsset);
document.getElementById("my-token-form").addEventListener("submit", createCurrentApiKey);
document.getElementById("my-token-display-name").addEventListener("input", (event) => {
  if (event.target.value.trim()) {
    markMyTokenDisplayNameValidity(false);
    setMyTokenStatus("");
  }
});
document.getElementById("my-token-copy").addEventListener("click", copyGeneratedToken);
document.getElementById("admin-bootstrap-panel").addEventListener("submit", submitAdminBootstrap);
document.getElementById("login-button").addEventListener("click", login);
document.getElementById("user-menu").addEventListener("mouseenter", openUserMenu);
document.getElementById("user-menu").addEventListener("mouseleave", scheduleCloseUserMenu);
document.getElementById("user-menu-trigger").addEventListener("click", (event) => {
  event.stopPropagation();
  toggleUserMenu();
});
document.getElementById("my-token-menu-item").addEventListener("click", () => {
  closeUserMenu();
  showMyToken();
});
document.getElementById("signout-button").addEventListener("click", logout);
document.addEventListener("click", (event) => {
  if (!document.getElementById("user-menu").contains(event.target)) closeUserMenu();
});
document.addEventListener("keydown", (event) => {
  if (event.key === "Escape") closeUserMenu();
});
window.addEventListener("hashchange", applyHashRoute);
window.addEventListener("popstate", applyHashRoute);
window.addEventListener("kkrepo:login-success", handleLoginSuccess);

bootstrap();
