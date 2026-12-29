const declarations = require("../../../../scripts/ui/test-fixture.cjs")("browse");
const assert = require("node:assert/strict");
const test = require("node:test");
const vm = require("node:vm");

function uploadSpec(format, multipleUpload, componentFields, assetFields) {
  return { format, multipleUpload, componentFields, assetFields };
}

test("R binary upload submits the selected namespace using the Nexus asset field", () => {
  const file = new File(["fixture"], "demo_1.0.0.zip");
  const namespace = { value: "bin/windows/contrib/4.5" };
  const context = loadUploadHelpers({
    getElementById(id) {
      if (id === "upload-file") return { files: [file] };
      if (id === "upload-r-namespace") return namespace;
      return null;
    },
  });
  const form = new FormData();
  context.buildUploadForm({ format: "r" }, form);
  assert.equal(form.get("r.asset.pathId"), "bin/windows/contrib/4.5");
  assert.equal(form.get("r.asset").name, "demo_1.0.0.zip");
  namespace.value = "";
  assert.throws(() => context.buildUploadForm({ format: "r" }, new FormData()), /Package Path/);
});

function field(name, type, optional = false, description = "") {
  return { name, type, optional, description };
}

function loadUploadHelpers(documentRef = {}) {

  const context = declarations.context({
    CSS: { escape: (value) => value },
    document: documentRef,
    selectedUploadRepository: () => documentRef.selectedRepository,
  });
  vm.runInContext(`
    var uploadAssetCount = 1;
    var uploadSpecsCache = new Map();
    ${declarations("selectedUploadSpec", "escapeHtml", "lucideIcon", "uploadFileField")}
    ${declarations(
      "uploadSpecFieldLabel", "uploadSpecComponentField", "uploadSpecAssetRow", "renderUploadSpecFields",
      "bindUploadSpecAssetRow", "syncUploadSpecRemoveButtons",
    )}
    ${declarations("computedUploadPaths")}
    ${declarations("buildUploadForm")}
    globalThis.setUploadSpecs = (specs) => { uploadSpecsCache = new Map(specs); };
    globalThis.renderUploadSpecFields = renderUploadSpecFields;
    globalThis.computedUploadPaths = computedUploadPaths;
    globalThis.buildUploadForm = buildUploadForm;
  `, context);
  return context;
}

function rawSpec() {
  return uploadSpec(
    "raw",
    true,
    [field("directory", "STRING")],
    [field("filename", "STRING"), field("asset", "FILE")],
  );
}

function row(filename, fileName) {
  const file = new File(["fixture"], fileName, { type: "application/octet-stream" });
  return {
    querySelector(selector) {
      if (selector === '[data-upload-asset-field="asset"]') return { files: [file] };
      if (selector === '[data-upload-asset-field="filename"]') return { value: filename };
      if (selector === ".upload-spec-file") return { files: [file] };
      return null;
    },
  };
}

test("renders directory and multi-asset controls only when the upload spec declares them", () => {
  const mount = { innerHTML: "" };
  const documentRef = {
    getElementById(id) {
      if (id === "upload-fields") return mount;
      return null;
    },
    querySelectorAll() { return []; },
  };
  const context = loadUploadHelpers(documentRef);
  const raw = rawSpec();
  const npm = uploadSpec("npm", false, [], [field("asset", "FILE")]);
  context.setUploadSpecs([["raw", raw], ["npm", npm]]);

  context.renderUploadSpecFields({ format: "raw" });
  assert.match(mount.innerHTML, /data-upload-component-field="directory"/);
  assert.match(mount.innerHTML, /value="\/"/);
  assert.match(mount.innerHTML, /data-upload-asset-field="filename"/);
  assert.match(mount.innerHTML, /id="upload-spec-add-asset"/);
  assert.match(mount.innerHTML, /class="file-picker"/);
  assert.match(mount.innerHTML, /type="file" required/);

  context.renderUploadSpecFields({ format: "npm" });
  assert.doesNotMatch(mount.innerHTML, /data-upload-component-field="directory"/);
  assert.doesNotMatch(mount.innerHTML, /data-upload-asset-field="filename"/);
  assert.doesNotMatch(mount.innerHTML, /id="upload-spec-add-asset"/);
  assert.match(mount.innerHTML, /data-upload-asset-field="asset"/);
  assert.match(mount.innerHTML, /class="file-picker-clear"/);

  npm.assetFields[0].optional = true;
  context.renderUploadSpecFields({ format: "npm" });
  assert.doesNotMatch(mount.innerHTML, /type="file" required/);
});

test("builds Raw multi-file keys and previews each destination path", () => {
  const rows = [row("one.zip", "local-one.zip"), row("two.zip", "local-two.zip")];
  const directory = { value: " /team/releases/ " };
  const documentRef = {
    selectedRepository: { format: "raw" },
    querySelector(selector) {
      if (selector === '[data-upload-component-field="directory"]') return directory;
      return null;
    },
    querySelectorAll(selector) {
      return selector === ".upload-spec-asset-row" ? rows : [];
    },
  };
  const context = loadUploadHelpers(documentRef);
  context.setUploadSpecs([["raw", rawSpec()]]);
  const form = new FormData();

  context.buildUploadForm({ format: "raw" }, form);

  assert.deepEqual(Array.from(form.keys()), [
    "raw.directory",
    "raw.asset1",
    "raw.asset1.filename",
    "raw.asset2",
    "raw.asset2.filename",
  ]);
  assert.equal(form.get("raw.directory"), "/team/releases/");
  assert.equal(form.get("raw.asset1").name, "local-one.zip");
  assert.equal(form.get("raw.asset2.filename"), "two.zip");
  assert.deepEqual(Array.from(context.computedUploadPaths()), [
    "/team/releases/one.zip",
    "/team/releases/two.zip",
  ]);
});

test("keeps a single-asset format on its unnumbered multipart key", () => {
  const rows = [row("", "package.tgz")];
  const documentRef = {
    querySelector() { return null; },
    querySelectorAll(selector) {
      return selector === ".upload-spec-asset-row" ? rows : [];
    },
  };
  const context = loadUploadHelpers(documentRef);
  const npm = uploadSpec("npm", false, [], [field("asset", "FILE")]);
  context.setUploadSpecs([["npm", npm]]);
  const form = new FormData();

  context.buildUploadForm({ format: "npm" }, form);

  assert.deepEqual(Array.from(form.keys()), ["npm.asset"]);
  assert.equal(form.get("npm.asset").name, "package.tgz");
});
