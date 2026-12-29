const declarations = require("../../../../scripts/ui/test-fixture.cjs")("browse");
const assert = require("node:assert/strict");
const test = require("node:test");
const vm = require("node:vm");

const extractFunction = name => declarations(name);

function render(downloadUrl) {
  const context = declarations.context({
    lucideIcon: () => "<svg></svg>",
  });
  vm.runInContext([
    "escapeHtml",
    "renderAssetDownloadLink",
  ].map(extractFunction).join("\n"), context);
  return context.renderAssetDownloadLink(downloadUrl);
}

test("asset download links escape attribute-breaking path content", () => {
  const payload = "/repository/raw/archive.zip\" onmouseover=\"alert(1)\" data-x=\"";
  const html = render(payload);

  assert.match(html, /href="\/repository\/raw\/archive\.zip&quot; onmouseover=&quot;alert\(1\)&quot; data-x=&quot;"/);
  assert.doesNotMatch(html, /" onmouseover="/);
  assert.match(html, /target="_blank" rel="noopener noreferrer"/);
});

test("asset download links ignore non-string or empty targets", () => {
  assert.equal(render(""), "");
  assert.equal(render(null), "");
  assert.equal(render({ href: "/repository/raw/archive.zip" }), "");
});

test("a published index can be downloaded and its public URL copied even when attributes are unavailable", async () => {
  const entry = { name: "PACKAGES.gz", path: "src/contrib/PACKAGES.gz", readOnly: true,
    downloadUrl: "/repository/r/src/contrib/PACKAGES.gz" };
  const publicUrl = "https://example.test" + entry.downloadUrl;
  let onCopy;
  let copied;
  const button = { addEventListener: (_, listener) => { onCopy = listener; } };
  const mount = { querySelector: selector => ({
    ".download-copy": button, ".download-row a": { href: publicUrl },
  }[selector]) };
  const context = declarations.context({
    detailPaneMount: () => mount, fetchAssetAttributes: async () => null,
    currentRepository: () => ({ format: "r" }), isDockerDetail: () => false,
    iconForFile: () => "", lucideIcon: () => "", detailCrumb: () => "",
    canDeleteBrowseContent: () => true, renderGenericAssetSummaryPanel: () => "",
    renderAttributesSection: () => "", renderUsageSection: () => "",
    bindDeleteControl: (_, target) => assert.equal(target, null),
    copyWithFeedback: (_, url) => { copied = url; },
  });
  vm.runInContext(declarations("showAssetDetail", "detailHead", "renderAssetDownloadLink", "escapeHtml"), context);

  await context.showAssetDetail(entry);
  assert.doesNotMatch(mount.innerHTML, /browse-delete-button/);
  assert.match(mount.innerHTML, /href="\/repository\/r\/src\/contrib\/PACKAGES.gz"/);
  assert.match(mount.innerHTML, /aria-label="Copy URL"/);
  onCopy();
  assert.equal(copied, publicUrl);
});

test("asset details only display real downloads and distinguish missing records from unavailable details", () => {
  const context = declarations.context({ formatInstant: value => "time " + value });
  vm.runInContext(declarations("escapeHtml", "kv", "lastDownloadedRow"), context);
  const detail = { lastUpdatedAt: "2026-08-24" };
  assert.match(context.lastDownloadedRow(detail), /Last downloaded.*No recorded download/);
  assert.doesNotMatch(context.lastDownloadedRow(detail), /2026-08-24/);
  assert.match(context.lastDownloadedRow({ ...detail, lastDownloadedAt: "2026-12-16" }), /time 2026-12-16/);
  assert.equal(context.lastDownloadedRow(null), "");
  assert.equal(context.lastDownloadedRow({ content: { generated: true } }), "");
});
