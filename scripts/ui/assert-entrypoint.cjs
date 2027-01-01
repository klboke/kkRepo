const assert = require("node:assert/strict");
const { readFileSync, readdirSync } = require("node:fs");
const { resolve } = require("node:path");

// Cover static markup and JS templates in the same bundles the server actually ships.
function assertCustomPickers(source, file) {
  const hint = file + " must use kk-picker or data-suggestions (see AGENTS.md)";
  for (const [tag] of source.matchAll(/<select\b[^>]*>/gi)) {
    assert.match(tag, /\shidden(?=[\s>])/, hint + " " + tag);
  }
  assert.doesNotMatch(source,
    /(?:<input\b[^>]*\stype\s*=|\.type\s*=|\.setAttribute\(\s*["'`]type["'`]\s*,)\s*["'`]?(?:date|time|datetime-local|month|week)(?=["'`\s/>])/i,
    file + " must use the shared date-time picker (see AGENTS.md)");
  assert.doesNotMatch(source, /<input\b[^>]*\slist\s*=|\.createElement\(\s*["'`]select["'`]|\.setAttribute\(\s*["'`]list["'`]/i, hint);
}

function assertUrlBoundary(page) {
  const root = resolve(__dirname, "../../", page + "-ui/src/main");
  for (const name of readdirSync(root, { recursive: true })) {
    if (!name.endsWith(".js")) continue;
    const code = readFileSync(resolve(root, name), "utf8");
    assert.doesNotMatch(code, /\b(?:kkrepoContextPath|contextPath)\b/,
      name + " must use the shared URL helpers");
    if (name.startsWith("ui/") || name.startsWith("ui\\")) {
      assert.doesNotMatch(code, /["'`]\/(?:browse|admin|repository)\//,
        name + " must use urls.browse(), urls.admin() or the repository URL from the server");
    }
  }
}

module.exports = function assertSharedScriptOrder(page) {
  assertUrlBoundary(page);
  const base = resolve(__dirname, "../../", `${page}-ui/target/generated-ui/META-INF/resources/${page}`);
  const html = readFileSync(resolve(base, "index.html"), "utf8");
  const scripts = [...html.matchAll(/<script (?:type="module" )?src="([^"]+)"/g)].map((match) => match[1]);
  const csrfIndex = scripts.findIndex((src) => src.startsWith("../login/assets/csrf-fetch.js?"));
  const themeIndex = scripts.findIndex((src) => src.startsWith("../login/assets/ui-theme.js?"));
  const urlsIndex = scripts.findIndex((src) => src.startsWith("../login/assets/urls.js?"));
  const confirmationIndex = scripts.findIndex((src) => src.startsWith("../login/assets/delete-confirmation.js?"));
  const consumerIndex = scripts.findIndex((src) => src.includes(`/assets/${page}.js?`));
  assert.ok(csrfIndex >= 0 && csrfIndex < themeIndex && themeIndex < consumerIndex);
  assert.ok(urlsIndex >= 0 && urlsIndex < csrfIndex);
  assert.ok(confirmationIndex >= 0 && confirmationIndex < consumerIndex);
  const source = readFileSync(resolve(base, `assets/${page}.js`), "utf8");
  assertCustomPickers(html, page + "/index.html");
  assertCustomPickers(source, page + ".js");
  if (page === "admin") {
    const login = resolve(__dirname, "../../admin-ui/src/main/resources/META-INF/resources/login");
    for (const file of readdirSync(login, { recursive: true })) {
      if (/\.(?:js|html)$/.test(file)) assertCustomPickers(readFileSync(resolve(login, file), "utf8"), file);
    }
  }
  assert.ok(source.includes("function toggleUserMenu"));
  assert.ok(!source.includes("function installCsrfFetch"));
  if (page === "browse") {
    const loginModalIndex = scripts.findIndex((src) => src.includes("login-modal.js?"));
    assert.ok(urlsIndex < loginModalIndex);
    assert.ok(csrfIndex < loginModalIndex);
  }
};
