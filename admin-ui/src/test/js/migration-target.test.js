const declarations = require("../../../../scripts/ui/test-fixture.cjs")("admin");
const assert = require("node:assert/strict");
const test = require("node:test");
const vm = require("node:vm");

function migrationPage() {
  const fields = new Map();
  function element(id) {
    if (!fields.has(id)) fields.set(id, { dataset: {} });
    return fields.get(id);
  }
  const calls = [];
  const context = declarations.context({
    document: { getElementById: element },
    fetchJson: async () => null,
    validateRequiredFields: () => true,
    migrationPayload: () => ({}),
    fetch: async (path) => { calls.push(path); return { status: 400, ok: false }; },
    responseErrorMessage: async () => "Missing storage",
    renderMigrationError() {},
    showToast() {},
  });
  vm.runInContext(declarations(
    "nexusTargetCheck", "setNexusTargetState", "loadNexusMigrationTarget", "nexusMigrationRequiredFields",
    "runNexusMigrationPreflight", "runNexusMigration",
  ), context);

  function assertState(expected) {
    assert.equal(element("migration-target").dataset.state, expected);
    assert.equal(element("migration-preflight-button").disabled, expected !== "ready");
    assert.equal(element("migration-run-button").disabled, expected !== "ready");
    assert.equal(element("migration-target-refresh").disabled, expected === "checking");
    assert.equal(element("migration-target-create").hidden, expected !== "missing");
    assert.equal(element("migration-target-hint").hidden, expected !== "missing");
  }
  return { context, element, assertState, calls };
}

test("missing target blocks preflight and migration until the required store is created", async () => {
  const { context, element, assertState, calls } = migrationPage();
  const listeners = {};
  for (const id of ["migration-target-create", "migration-target-refresh", "blobstore-form"]) {
    element(id).addEventListener = (type, handler) => { listeners[id + ":" + type] = handler; };
  }
  context.document.addEventListener = (type, handler) => { listeners[type] = handler; };
  element("nexus-migration-view").classList = { contains: (name) => name === "is-active" };
  element("migration-source-url").focus = () => {};
  let requestedName;
  context.showCreateBlobStoreForm = options => { requestedName = options.fixedName; };
  vm.runInContext(declarations("bindNexusMigrationTarget"), context);
  context.bindNexusMigrationTarget();
  element("migration-source-url").value = "https://nexus.example.org";
  let exists = false;
  context.fetchJson = async () => ({ name: "default", exists });
  const pending = context.loadNexusMigrationTarget();
  assertState("checking");
  await pending;
  assertState("missing");
  assert.equal(element("migration-target-name").textContent, "default");
  await context.runNexusMigrationPreflight();
  await context.runNexusMigration();
  assert.deepEqual(calls, []);
  listeners["migration-target-create:click"]();
  assert.equal(requestedName, "default");
  const created = listeners["blobstore-form:kkrepo:blob-store-created"];
  created({ detail: { name: "other" } });
  assertState("missing");
  exists = true;
  created({ detail: { name: requestedName } });
  await new Promise(setImmediate);
  assertState("ready");
  assert.equal(element("migration-source-url").value, "https://nexus.example.org");
  exists = false;
  listeners.visibilitychange();
  await new Promise(setImmediate);
  assertState("missing");
});

test("failed and incomplete checks allow retry without suggesting a duplicate store", async () => {
  const { context, assertState } = migrationPage();
  for (const result of [null, { name: "default" }, { name: "default", exists: "false" }]) {
    context.fetchJson = async () => result;
    await context.loadNexusMigrationTarget();
    assertState("error");
  }
  context.fetchJson = async () => ({ name: "default", exists: true });
  await context.loadNexusMigrationTarget();
  assertState("ready");
});

test("an older target response cannot override a newer check", async () => {
  const { context, assertState } = migrationPage();
  let finish;
  context.fetchJson = () => new Promise(resolve => { finish = resolve; });
  const older = context.loadNexusMigrationTarget();
  context.fetchJson = async () => ({ name: "default", exists: true });
  await context.loadNexusMigrationTarget();
  finish({ name: "default", exists: false });
  await older;
  assertState("ready");
});

for (const [action, path] of [["runNexusMigrationPreflight", "preflight"], ["runNexusMigration", "run"]]) {
  test(path + " rechecks the target after a bad request if the store was removed", async () => {
    const { context, assertState, calls } = migrationPage();
    let exists = true;
    context.fetchJson = async () => ({ name: "default", exists });
    await context.loadNexusMigrationTarget();
    assertState("ready");
    exists = false;
    await context[action]();
    assert.deepEqual(calls, ["/internal/migration/nexus/" + path]);
    assertState("missing");
  });
}
