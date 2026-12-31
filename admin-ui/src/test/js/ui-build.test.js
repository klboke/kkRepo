const assert = require("node:assert/strict");
const { join } = require("node:path");
const { pathToFileURL } = require("node:url");
const test = require("node:test");

const cssModule = () => import(pathToFileURL(join(__dirname, "../../../../scripts/ui/css.mjs")).href);

test("normalizes CRLF input before expanding CSS imports", async () => {
  const { expandCssImports, normalizeLineEndings } = await cssModule();
  const entry = normalizeLineEndings('@import "./a.css";\r\n@import "#ui-shared/b.css";\r\n');
  assert.equal(entry.includes("\r"), false);
  const output = expandCssImports(entry, file => (file.endsWith("a.css") ? "a {}\n" : "b {}\n"));
  assert.equal(output, "a {}\nb {}\n");
});

test("expands url() CSS imports", async () => {
  const { expandCssImports } = await cssModule();
  const output = expandCssImports('@import url("./a.css");\n', () => "a {}\n");
  assert.equal(output, "a {}\n");
});

test("expands legal local @import variants", async () => {
  const { expandCssImports } = await cssModule();
  for (const entry of [
    '@IMPORT URL("./a.css");\n',
    '@import"./a.css";\n',
    "@import /* local */ url(./a.css);\n",
  ]) {
    assert.equal(expandCssImports(entry, () => "a {}\n"), "a {}\n", entry);
  }
});

test("fails on an unresolved url() import", async () => {
  const { expandCssImports, assertNoUnresolvedImports } = await cssModule();
  const css = expandCssImports('@import url("./a.css");\n', () => '@import url("./missing.css");\n');
  assert.throws(() => assertNoUnresolvedImports(css, "browse"), /Unresolved CSS @import in browse styles/);
});

test("fails when a comment separates @import from url()", async () => {
  const { expandCssImports, assertNoUnresolvedImports } = await cssModule();
  const css = expandCssImports('@import/**/url("https://cdn.example/theme.css");\n', () => null);
  assert.throws(() => assertNoUnresolvedImports(css, "browse"), /Unresolved CSS @import in browse styles/);
});

test("ignores a commented-out CSS import", async () => {
  const { expandCssImports, assertNoUnresolvedImports } = await cssModule();
  const css = expandCssImports('/* @import "example.css"; */\nbody { color: red; }\n', () => {
    throw new Error("commented imports must not be expanded");
  });
  assert.equal(css, '/* @import "example.css"; */\nbody { color: red; }\n');
  assert.doesNotThrow(() => assertNoUnresolvedImports(css, "admin"));
});

test("ignores @import text inside strings and url() values", async () => {
  const { expandCssImports, assertNoUnresolvedImports } = await cssModule();
  const source = 'content: "foo\\\n@import \'x\';";\nbackground: url(/images/@import.svg);\n';
  const css = expandCssImports(source, () => {
    throw new Error("@import text inside a string or url() must not be expanded");
  });
  assert.equal(css, source);
  assert.doesNotThrow(() => assertNoUnresolvedImports(css, "admin"));
});

test("keeps a media-qualified @import after an escaped @layer name", async () => {
  const { assertNoUnresolvedImports } = await cssModule();
  const css = '@layer "a\\"b"; @import "x.css" screen;\n';
  assert.throws(() => assertNoUnresolvedImports(css, "admin"), /Unresolved CSS @import in admin styles/);
});

test("keeps non-local url() imports unresolved", async () => {
  const { expandCssImports, assertNoUnresolvedImports } = await cssModule();
  const css = expandCssImports('@import url("https://cdn.example/x.css");\n', () => null);
  assert.throws(() => assertNoUnresolvedImports(css, "admin"), /Unresolved CSS @import/);
});
