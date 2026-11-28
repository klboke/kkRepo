const declarations = require("../../../../scripts/ui/test-fixture.cjs")("browse");
const assert = require("node:assert/strict");
const test = require("node:test");
const vm = require("node:vm");

test("file deletion waits for confirmation and cancels after the selection changes", async () => {
  for (const selectionChanged of [false, true]) {
    let answer;
    const requests = [];
    const state = { repo: "hosted", path: "release/a" };
    const context = declarations.context({
      state, URLSearchParams, canDeleteBrowseDirectory: () => false,
      currentRepository: () => ({ format: "raw" }),
      window: { kkrepoConfirmDelete: () => new Promise(resolve => { answer = resolve; }) },
      fetch: async (...args) => { requests.push(args); return { ok: true }; },
      refreshTreeAfterDeletion: async () => {},
    });
    vm.runInContext(declarations("deleteBrowseEntry"), context);
    const pending = context.deleteBrowseEntry({ path: "release/a", leaf: true }, { isConnected: true });
    assert.equal(requests.length, 0);
    if (selectionChanged) state.path = "release/b";
    answer(true);
    await pending;
    assert.equal(requests.length, selectionChanged ? 0 : 1);
    if (!selectionChanged) {
      assert.equal(requests[0][0], "/internal/browse/hosted?path=release%2Fa");
      assert.equal(requests[0][1].method, "DELETE");
    }
  }
});

class Element {
  constructor() { this.listeners = {}; this.disabled = false; this.value = ""; this.hidden = true; this.isConnected = true; }
  addEventListener(name, fn) { this.listeners[name] = fn; }
  async fire(name) { return this.listeners[name]?.({ preventDefault() {} }); }
  setAttribute() {}
  showModal() { this.open = true; }
  close() { this.open = false; this.listeners.close?.(); }
  remove() { this.removed = true; }
  focus() {}
}
const deleted = (deletedAssets, complete = true, continuationToken = null) =>
  ({ ok: true, json: async () => ({ deletedAssets, complete, continuationToken }) });

function dialogContext(response, previewOverrides = {}) {
  const dialog = new Element();
  const controls = Object.fromEntries(["input", "form", "[data-delete-confirm]", "[data-delete-cancel]",
    "[data-delete-refresh]", ".directory-delete-error", ".directory-delete-progress", "progress",
    ".directory-delete-progress-text"].map(key => [key, new Element()]));
  controls["[data-delete-confirm]"].disabled = true;
  dialog.querySelector = selector => controls[selector];
  const requests = [];
  const refreshes = [];
  const removed = [];
  const location = {};
  const navigation = new Map();
  const context = declarations.context({
    document: { createElement: () => dialog, body: { appendChild() {} } },
    state: { repo: "hosted", path: "release" },
    escapeHtml: value => String(value).replaceAll("<", "&lt;"), formatBytes: size => String(size),
    fetch: async (...args) => {
      requests.push(args);
      return Array.isArray(response) ? response[requests.length - 1] : response;
    },
    refreshTreeAfterDeletion: async (...args) => { refreshes.push(args); },
    deleteError: async () => "Directory contents changed",
    sessionStorage: { removeItem: key => removed.push(key) }, AUTH_SNAPSHOT_KEY: "auth",
    window: { location,
      addEventListener: (name, listener) => navigation.set(name, listener),
      removeEventListener: name => navigation.delete(name),
    },
  });
  vm.runInContext(declarations("directoryDeletionGroups", "showDirectoryDeletionDialog"), context);
  context.showDirectoryDeletionDialog("hosted", { path: "release" }, {
    path: "release", assetCount: 2, componentCount: 1, estimatedBytes: 10, metadataAssetCount: 0,
    selectionToken: "reviewed-token", items: [{ path: "release/<a>", action: "DELETE" }],
    ...previewOverrides,
  }, new Element());
  return { context, controls, dialog, requests, refreshes, removed, location, navigation };
}

test("navigation cancels a directory preview without deleting and releases listeners", () => {
  const { dialog, requests, navigation } = dialogContext({ ok: true });
  navigation.get("hashchange")();
  assert.equal(dialog.removed, true);
  assert.equal(requests.length, 0);
  assert.equal(navigation.size, 0);
});

test("directory action is limited to hosted supported formats and administrators", () => {
  let repo = { type: "hosted", format: "raw" }; let authorized = true;
  const context = declarations.context({ currentRepository: () => repo, canDeleteBrowseContent: () => authorized });
  vm.runInContext(declarations("canDeleteBrowseDirectory", "canDeleteBrowseComponentDirectory"), context);
  const entry = { path: "release", leaf: false };
  assert.equal(context.canDeleteBrowseDirectory(entry), true);
  for (const type of ["proxy", "group"]) { repo = { type, format: "raw" }; assert.equal(context.canDeleteBrowseDirectory(entry), false); }
  for (const format of ["conan", "helm"]) {
    repo = { type: "hosted", format }; assert.equal(context.canDeleteBrowseDirectory(entry), false);
  }
  // Docker image folders: hosted content and proxy caches, never a merged group view.
  for (const [type, allowed] of [["hosted", true], ["proxy", true], ["group", false]]) {
    repo = { type, format: "docker" };
    assert.equal(context.canDeleteBrowseDirectory({ path: "team/app", leaf: false }), allowed, type);
  }
  repo = { type: "proxy", format: "raw" }; assert.equal(context.canDeleteBrowseDirectory(entry), false);
  repo = { type: "hosted", format: "raw" }; authorized = false; assert.equal(context.canDeleteBrowseDirectory(entry), false);
  authorized = true; assert.equal(context.canDeleteBrowseDirectory({ leaf: true, path: "file" }), false);
  assert.equal(context.canDeleteBrowseDirectory({ leaf: false, path: "" }), false);
});

test("confirmation requires exact path and binds execution to the previewed repository", async () => {
  const { context, controls, requests, dialog } = dialogContext(deleted(2));
  const input = controls.input; const confirm = controls["[data-delete-confirm]"];
  assert.match(dialog.innerHTML, /release\/&lt;a>/);
  await controls.form.fire("submit"); assert.equal(requests.length, 0);
  input.value = "Release"; await input.fire("input"); assert.equal(confirm.disabled, true);
  input.value = "release"; await input.fire("input"); assert.equal(confirm.disabled, false);
  context.state.repo = "other";
  await controls.form.fire("submit");
  assert.equal(requests[0][0], "/internal/browse/hosted/directory-deletion");
  assert.deepEqual(JSON.parse(requests[0][1].body), { path: "release", confirmationPath: "release", selectionToken: "reviewed-token" });
  assert.equal(dialog.removed, true);
});

test("a rejected or ambiguous delete requires a new preview, never a blind retry", async () => {
  const { controls, requests } = dialogContext({ ok: false, status: 409 });
  controls.input.value = "release"; await controls.input.fire("input");
  await controls.form.fire("submit");
  assert.equal(controls["[data-delete-confirm]"].disabled, true);
  assert.equal(controls["[data-delete-refresh]"].hidden, false);
  await controls.input.fire("input"); await controls.form.fire("submit");
  assert.equal(requests.length, 1);
  assert.match(controls[".directory-delete-error"].textContent, /changed/);
});

test("cancel closes preview without making a mutation", async () => {
  const { controls, requests, dialog } = dialogContext({ ok: true });
  await controls["[data-delete-cancel]"].fire("click");
  assert.equal(dialog.removed, true); assert.equal(requests.length, 0);
});

test("large deletions follow continuation tokens until complete and report progress", async () => {
  const { controls, requests, refreshes, dialog } = dialogContext(
    [deleted(500, false, "continue-1"), deleted(300)], { assetCount: 800, batchCount: 2 });
  controls.input.value = "release"; await controls.input.fire("input");
  await controls.form.fire("submit");
  assert.deepEqual(requests.map(([, init]) => JSON.parse(init.body).selectionToken), ["reviewed-token", "continue-1"]);
  assert.equal(controls[".directory-delete-progress"].hidden, false);
  assert.equal(controls[".directory-delete-progress-text"].textContent, "Deleted 500 of 800 files…");
  assert.equal(dialog.removed, true);
  assert.equal(refreshes.length, 1, "refreshed once after completion");
});

test("a run whose directory changed stops, requires a new review and refreshes the tree", async () => {
  const { controls, requests, refreshes } = dialogContext(
    [deleted(500, false, null)], { assetCount: 800, batchCount: 2 });
  controls.input.value = "release"; await controls.input.fire("input");
  await controls.form.fire("submit");
  assert.equal(requests.length, 1);
  assert.match(controls[".directory-delete-error"].textContent, /changed during deletion/);
  assert.equal(controls["[data-delete-confirm]"].disabled, true);
  assert.equal(controls["[data-delete-refresh]"].hidden, false);
  assert.equal(refreshes.length, 0);
  await controls["[data-delete-cancel]"].fire("click");
  assert.equal(refreshes.length, 1, "closing after partial deletion refreshes the tree");
});

test("preview explains large directories by folder and marks truncated listings", () => {
  const { dialog } = dialogContext(deleted(0), {
    assetCount: 900, batchCount: 2, itemCount: 900, groupCount: 5,
    groups: [{ name: "1.0-SNAPSHOT/", directory: true, assetCount: 899, estimatedBytes: 30 },
      { name: "", directory: false, assetCount: 1, estimatedBytes: 1 }],
  });
  assert.match(dialog.innerHTML, /Contents by folder/);
  assert.match(dialog.innerHTML, /1\.0-SNAPSHOT\//);
  assert.match(dialog.innerHTML, /Files in this directory/);
  assert.match(dialog.innerHTML, /Showing 2 of 5 folders\./);
  assert.match(dialog.innerHTML, /Showing the first 1 of 900 paths\./);
  assert.match(dialog.innerHTML, /deleted in several batches/);
  const small = dialogContext(deleted(0)).dialog.innerHTML;
  assert.doesNotMatch(small, /Contents by folder|several batches|Showing the first/);
  assert.match(small, /Files added after this review are not deleted/);
});

test("docker preview explains images, manifests and tags and deletes images", async () => {
  const { dialog, controls, requests } = dialogContext(
    [deleted(400, false, "continue-1"), deleted(200)], {
      format: "docker", path: "team/app", componentCount: 1, assetCount: 600, tagCount: 3, batchCount: 2,
      groups: [{ name: "team/app", directory: true, assetCount: 600, tagCount: 3, estimatedBytes: 1 }],
      items: [{ path: "team/app/manifests/latest", action: "TAG" }],
    });
  assert.match(dialog.innerHTML, /Images: 1 · Manifests: 600 · Tags: 3/);
  assert.match(dialog.innerHTML, /All tags and manifests of the selected images will be deleted/);
  assert.match(dialog.innerHTML, /Contents by image/);
  assert.match(dialog.innerHTML, /<th>Image<\/th>/);
  assert.match(dialog.innerHTML, /\(tag\)/);
  assert.match(dialog.innerHTML, /background blob cleanup/);
  assert.match(dialog.innerHTML, />Delete images</);
  assert.match(dialog.innerHTML, /Delete Docker images\?/);
  assert.match(dialog.innerHTML, /Type the exact path shown above to confirm:/);
  assert.doesNotMatch(dialog.innerHTML, /Delete directory contents\?|<dt>Directory<\/dt>/);
  assert.doesNotMatch(dialog.innerHTML, /Files added after this review/);
  controls.input.value = "team/app"; await controls.input.fire("input");
  await controls.form.fire("submit");
  assert.equal(requests.length, 2);
  assert.equal(controls[".directory-delete-progress-text"].textContent, "Deleted 400 of 600 manifests…");
});

test("tree labels and the detail crumb are user content and skip UI translation", () => {
  const created = [];
  const element = () => {
    const node = { dataset: {}, style: {}, children: [], classList: { add() {} },
      appendChild(child) { node.children.push(child); }, addEventListener() {}, setAttribute() {} };
    created.push(node);
    return node;
  };
  const context = declarations.context({
    document: { createElement: element }, state: { repo: "hosted" }, expanded: new Set(),
    treeNodeEntries: new Map(), iconForFile: () => "", iconForDir: () => "", setTreeToggleIcon() {},
    escapeHtml: value => String(value),
  });
  vm.runInContext(declarations("buildTreeNode", "detailCrumb"), context);
  // "Files" and "Tags" are also dictionary keys; as folder or tag names they must stay verbatim.
  for (const entry of [{ name: "Files", path: "Files", leaf: false }, { name: "Tags", path: "app/Tags", leaf: true }]) {
    created.length = 0;
    context.buildTreeNode(entry);
    const label = created.find(node => node.className === "tree-label");
    assert.equal(label.textContent, entry.name);
    assert.equal(label.dataset.i18nSkip, "");
  }
  assert.match(context.detailCrumb("", "Files"), /<span data-i18n-skip>Files<\/span>/);
});

test("deletion refresh preserves scroll and surviving expanded directories", async () => {
  const tree = { scrollTop: 850, scrollLeft: 20 };
  const root = { style: { minHeight: "" }, scrollHeight: 1200, isConnected: true, querySelector: () => null };
  const state = { repo: "hosted", path: "release/a", source: "" };
  const expanded = new Set(["hosted::release", "hosted::other", "hosted::release/a"]);
  const detail = {};
  const context = declarations.context({
    state, expanded, treeCache: new Map(),
    document: { querySelector: () => tree, getElementById: () => root },
    loadAndRenderTreeLevel: async () => { assert.equal(root.style.minHeight, "1200px"); tree.scrollTop = 0; },
    settleExpandedTreeLoads: async () => {},
    pathSelectorValue: path => path, pathSegments: path => path.split("/"),
    window: { history: { replaceState() {} } }, repositoryBrowseHash: () => "#browse/repository/hosted",
    detailPaneMount: () => detail,
  });
  vm.runInContext(declarations("refreshTreeAfterDeletion"), context);
  await context.refreshTreeAfterDeletion("hosted", { path: "release/a" });
  assert.equal(tree.scrollTop, 850); assert.equal(tree.scrollLeft, 20);
  assert.equal(root.style.minHeight, "");
  assert.equal(expanded.has("hosted::release"), true); assert.equal(expanded.has("hosted::other"), true);
  assert.equal(expanded.has("hosted::release/a"), false);
});

test("ordinary directories without package coordinates still render their action panel", async () => {
  let rendered;
  const context = declarations.context({
    state: { repo: "hosted", path: "releases" }, detailPaneMount: () => ({ isConnected: true }),
    usageDetailForEntry: async () => null, repositoryFormatIcon: () => "icon", canDeleteBrowseDirectory: () => true,
    renderDetailPane: detail => { rendered = detail; },
  });
  vm.runInContext(declarations("showComponentDetail"), context);
  await context.showComponentDetail({ path: "releases", leaf: false });
  assert.equal(rendered.crumbText, "releases");
  assert.equal(rendered.deleteEntry.path, "releases");
  assert.equal(rendered.summaryRows[0][1], "hosted");
});

test("expired session closes confirmation, clears authentication and redirects", async () => {
  const { controls, dialog, removed, location } = dialogContext({ ok: false, status: 401 });
  controls.input.value = "release";
  await controls.form.fire("submit");
  assert.equal(dialog.removed, true);
  assert.deepEqual(removed, ["auth"]);
  assert.equal(location.href, "/browse/#browse/welcome");
  assert.equal(controls["[data-delete-refresh]"].hidden, true);
});

test("expired preview clears authentication without opening a dialog or reporting a delete error", async () => {
  const removed = []; const location = {}; const button = { disabled: false, textContent: "Delete" };
  const context = declarations.context({
    canDeleteBrowseDirectory: () => true, state: { repo: "hosted", path: "release" },
    URLSearchParams, fetch: async () => ({ ok: false, status: 401 }),
    sessionStorage: { removeItem: key => removed.push(key) }, AUTH_SNAPSHOT_KEY: "auth",
    window: { location, alert: () => assert.fail("must redirect to reauthenticate") },
    showDirectoryDeletionDialog: () => assert.fail("expired session must not open preview"),
    deleteError: () => assert.fail("401 is not a deletion error"),
  });
  vm.runInContext(declarations("previewDirectoryDeletion"), context);
  await context.previewDirectoryDeletion({ path: "release" }, button);
  assert.deepEqual(removed, ["auth"]);
  assert.equal(location.href, "/browse/#browse/welcome");
  assert.equal(button.disabled, false);
  assert.equal(button.textContent, "Delete");
});

test("usage snippets for unsupported prefixes never grant a delete action", async () => {
  let repo; let rendered; let entry;
  const state = { repo: "repo", path: "" };
  const context = declarations.context({
    state, currentRepository: () => repo, canDeleteBrowseContent: () => true,
    pathSegments: path => path.split("/").filter(Boolean), VERSION_DIR_RE: /^\d/,
    hasDirectoryUsage: () => false,
    detailPaneMount: () => ({ isConnected: true }),
    usageDetailForEntry: async () => ({ crumbText: "Has usage", snippets: [] }),
    repositoryFormatIcon: () => "icon", renderDetailPane: data => { rendered = data; },
    window: { kkrepoConfirmDelete: () => assert.fail("unsupported directory must not confirm deletion") },
    fetch: () => assert.fail("unsupported directory must not call the legacy DELETE endpoint"),
  });
  vm.runInContext(declarations("canDeleteBrowseDirectory", "canDeleteBrowseComponentDirectory"), context);
  vm.runInContext(declarations("showComponentDetail"), context);
  vm.runInContext(declarations("deleteBrowseEntry"), context);
  for (const format of ["huggingface", "conan", "raw", "terraform"]) {
    for (const type of ["hosted", "proxy", "group"]) {
      for (const path of ["", "123", "owner/model", "v1"]) {
        repo = { format, type }; entry = { path, leaf: false }; state.path = path;
        await context.showComponentDetail(entry);
        const bounded = format === "raw" && type === "hosted" && path !== "";
        assert.equal(rendered.deleteEntry, bounded ? entry : null, `${format}/${type}/${path}`);
        if (!bounded) await context.deleteBrowseEntry(entry, { isConnected: true });
      }
    }
  }
  for (const [format, path] of [["maven2", "org/example/demo/1.0"], ["nuget", "demo/1.0"],
      ["swift", "scope/demo/1.0"], ["terraform", "v1/modules/acme/demo/aws/1.0"],
      ["terraform", "v1/providers/acme/demo/1.0"]]) {
    repo = { format, type: "proxy" }; entry = { path, leaf: false }; state.path = path;
    await context.showComponentDetail(entry);
    assert.equal(rendered.deleteEntry, entry, `${format} component action retained`);
  }
});
