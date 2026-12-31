const assert = require("node:assert/strict");
const test = require("node:test");
const fixtureUrls = require("../../../../scripts/ui/fixture-urls.cjs");

const origin = "https://repo.example:8443";
for (const mount of ["", "/kkrepo", "/tools/kkrepo", "/admin", "/browse"]) {
  test("workspace links and auth round trips under " + (mount || "/"), () => {
    const urls = fixtureUrls(origin, mount);
    const target = mount + "/admin/#admin/repository/repositories?tab=a%2Bb&name=demo";
    assert.equal(urls.admin("#admin/repository/repositories?tab=a%2Bb&name=demo"), target);
    assert.equal(urls.browse("#browse/search/all"), mount + "/browse/#browse/search/all");
    assert.equal(urls.absolute("/internal/security/oidc/callback"), origin + mount + "/internal/security/oidc/callback");
    const login = new URL(urls.login(target), origin);
    assert.equal(login.pathname + login.hash, mount + "/browse/#browse/welcome");
    assert.equal(login.searchParams.get("returnTo"), target);
    assert.equal(urls.oidcLogin(target), mount + "/internal/security/oidc/login?returnTo=" + encodeURIComponent(target));
    assert.equal(urls.logout(), mount + "/internal/security/logout?returnTo=" + encodeURIComponent(urls.welcome));
    assert.equal(urls.welcome, mount + "/browse/#browse/welcome");
    assert.equal(urls.repository({ url: mount + "/packages/raw/" }), origin + mount + "/packages/raw/");
    assert.equal(urls.repository({ url: "https://cdn.example/file?sig=a%2Bb" }), "https://cdn.example/file?sig=a%2Bb");
    assert.equal(urls.repository({ name: "raw" }), "");
    assert.throws(() => urls.path("//cdn.example/"), TypeError);
  });
}
