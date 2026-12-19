const declarations = require("../../../../scripts/ui/test-fixture.cjs")("browse");
const assert = require("node:assert/strict");
const test = require("node:test");
const vm = require("node:vm");

const context = declarations.context();
vm.runInContext(declarations(
  "escapeHtml", "formatBytes", "formatBytesDetail", "kv", "maybeKv", "shortDigest",
  "renderDockerMetadataPanel", "renderDockerPlatforms", "renderDockerDescriptorList", "renderDockerReferrers",
), context);

test("renders attestations separately and keeps unclassified manifest descriptors visible", () => {
  const imageDigest = "sha256:" + "a".repeat(64);
  const attestationDigest = "sha256:" + "b".repeat(64);
  const unknownDigest = "sha256:" + "c".repeat(64);
  const unknown = { digest: unknownDigest, platform: "unknown/unknown" };
  const attestation = { digest: attestationDigest, platform: "unknown/unknown", size_bytes: 841 };

  const html = context.renderDockerMetadataPanel({ docker: {
    platform_count: 2,
    cached_platform_count: 1,
    platforms: [{ digest: imageDigest, platform: "linux/amd64" }],
    manifest_descriptors: [attestation, unknown],
    attestations: [{ ...attestation, subject_platform: "linux/amd64" }],
  } });
  const [, attestationSection] = html.split('>Attestations<');
  const [attestationRows, childRows] = attestationSection.split('>Child manifests<');

  assert.match(html, /Cached platforms<\/span><span class="kv-val">1 \/ 2/);
  assert.match(attestationRows, /linux\/amd64/);
  assert.ok(attestationRows.includes(attestationDigest));
  assert.doesNotMatch(attestationRows, /unknown\/unknown/);
  assert.ok(!childRows.includes(attestationDigest));
  assert.ok(childRows.includes(unknownDigest));
  assert.match(childRows, /unknown\/unknown/);
});

test("shows a subject digest when the attestation's platform cannot be resolved", () => {
  const subjectDigest = "sha256:" + "d".repeat(64);
  const html = context.renderDockerMetadataPanel({ docker: {
    attestations: [{ digest: "sha256:" + "e".repeat(64), subject_digest: subjectDigest }],
  } });

  assert.match(html, />Attestations</);
  assert.ok(html.includes(context.shortDigest(subjectDigest)));
  assert.doesNotMatch(html, /unknown\/unknown/);
});
