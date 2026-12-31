const assert = require("node:assert/strict");
const test = require("node:test");
const load = require("../../../../scripts/ui/module-fixture.cjs");

const digest = "sha256:" + "a".repeat(64);

async function fixture({ allowed = true, repositories, reply } = {}) {
  const fields = {};
  const calls = [];
  const el = id => fields[id] ??= {
    value: "", querySelector: el, reset() { this.onreset(); },
    replaceChildren(...options) { this.options = options; },
    add(option) { this.options.push(option); },
  };
  const input = name => el("docker-import-" + name);
  const api = load("admin", "repositories/docker-import", {
    document: { getElementById: el },
    Option: class {
      constructor(text, value) { Object.assign(this, { text, value, dataset: {} }); }
    },
    canAdmin: privilege => allowed && privilege === "nexus:repository-admin:docker:*:edit",
    listRepositories: async () => repositories ?? [
      { name: "upstream", format: "docker", type: "PROXY", online: true },
      { name: "local", format: "docker", type: "hosted", online: true },
      { name: "offline", format: "docker", type: "proxy", online: false },
      { name: "other", format: "raw", type: "HOSTED", online: true },
    ],
    fetch: async (url, { method, body }) => {
      calls.push({ url, method, body: JSON.parse(body) });
      const status = url.endsWith("/preview") ? "READY" : "IMPORTED";
      return { ok: true, json: () => reply ? reply() : { status, digest } };
    },
  });
  await api.loadDockerImport();
  input("source").value = "upstream";
  input("target").value = "local";
  input("image").value = "library/alpine";
  input("tag").value = "latest";
  return {
    calls, el, input,
    preview: () => input("form").onsubmit({ preventDefault() {} }),
    apply: () => input("apply").onclick(),
  };
}

test("only online Docker repositories can be selected and edit permission is required", async () => {
  const { input } = await fixture();
  assert.deepEqual(input("source").options.map(option => option.value), ["", "upstream"]);
  assert.deepEqual(input("target").options.map(option => option.value), ["", "local"]);
  assert.equal((await fixture({ repositories: [] })).el("fieldset").disabled, true);
  assert.equal((await fixture({ allowed: false })).el("docker-import").hidden, true);
});

test("confirm applies the exact previewed digest and cannot run twice", async () => {
  const { input, calls, preview, apply } = await fixture();
  await apply();
  assert.equal(calls.length, 0);
  await preview();
  const body = { sourceRepository: "upstream", targetRepository: "local",
    image: "library/alpine", tag: "latest", targetImage: "library/alpine" };
  assert.deepEqual(calls[0], { method: "POST", url: "/internal/docker/import/preview", body });
  assert.equal(input("apply").disabled, false);
  await Promise.all([apply(), apply()]);
  assert.deepEqual(calls[1], { method: "POST", url: "/internal/docker/import/apply", body: { ...body, digest } });
  assert.equal(calls.length, 2);
  assert.equal(input("status").textContent, "Image imported.");
  assert.equal(input("apply").disabled, true);
});

test("editing or resetting discards a preview, including a silent change before confirmation", async () => {
  const { input, calls, preview, apply } = await fixture();
  input("destination").value = "mirror/alpine";
  await preview();
  assert.equal(calls[0].body.targetImage, "mirror/alpine");
  input("form").oninput();
  assert.equal(input("apply").disabled, true);
  await preview();
  input("tag").value = "other";
  await apply();
  assert.equal(calls.length, 2);
  await preview();
  input("form").reset();
  assert.equal(input("apply").disabled, true);
});

test("unchanged, conflicting and invalid previews never enable import", async () => {
  for (const result of [{ status: "UNCHANGED", digest }, { status: "CONFLICT", digest },
    { status: "READY", digest: "invalid" }]) {
    const { calls, input, preview, apply } = await fixture({ reply: () => result });
    await preview();
    assert.equal(input("apply").disabled, true);
    await apply();
    assert.equal(calls.length, 1);
  }
});

test("a failed confirmation consumes the preview and never reports a different digest as imported", async () => {
  const results = [{ status: "READY", digest }, { status: "IMPORTED", digest: "sha256:" + "b".repeat(64) }];
  const { calls, input, preview, apply } = await fixture({ reply: () => results.shift() });
  await preview();
  await apply();
  assert.equal(input("status").textContent, "Failed");
  assert.equal(input("apply").disabled, true);
  await apply();
  assert.equal(calls.length, 2);
});
