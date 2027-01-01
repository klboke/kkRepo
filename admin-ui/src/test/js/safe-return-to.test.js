const assert = require("node:assert/strict");
const test = require("node:test");
const fixtureUrls = require("../../../../scripts/ui/fixture-urls.cjs");

test("preserves ordinary local return paths", () => {
  const { safeReturnTo } = fixtureUrls();
  for (const target of [
    "/browse/#browse/welcome",
    "/admin/?tab=repositories#repository-list",
    "/repository/raw/archive.zip",
    "/%5Cencoded-backslash",
  ]) {
    assert.equal(safeReturnTo(target, "/fallback"), target);
  }
});

test("rejects external, protocol-relative, backslash, and control-character targets", () => {
  const { safeReturnTo } = fixtureUrls();
  for (const target of [
    "",
    "https://evil.example/login",
    "//evil.example/login",
    "/\\evil.example/login",
    "/\t/evil.example/login",
    "/browse/\u0000welcome",
    "javascript:alert(1)",
    null,
  ]) {
    assert.equal(safeReturnTo(target, "/fallback"), "/fallback");
  }
});
