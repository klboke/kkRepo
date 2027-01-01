// The classic scripts (theme, login and fetch) run before either workspace module.
(function (createUrls) {
  if (typeof module === "object" && module.exports) module.exports = createUrls;
  else window.kkrepoUrls = createUrls(window.location.origin, document.currentScript.src);
})(function createUrls(origin, scriptUrl) {
  // This versioned asset is served at <context>/login/assets/urls.js.
  const context = new URL("../../", scriptUrl).pathname.slice(0, -1);

  // Only pass application routes here. An already published URL has its own base.
  function path(route) {
    if (!route.startsWith("/") || route.startsWith("//")) throw new TypeError("Expected an application path");
    return context + route;
  }

  function absolute(route) {
    return origin + path(route);
  }

  function repository(repo) {
    // The server knows both the mount and the configurable repository prefix.
    return repo?.url ? new URL(repo.url, origin).href : "";
  }

  function browse(hash = "") {
    return path("/browse/") + hash;
  }

  function admin(hash = "") {
    return path("/admin/") + hash;
  }

  const CONTROL_CHARACTERS = /[\u0000-\u001f\u007f-\u009f]/;

  function safeReturnTo(value, fallback) {
    const target = typeof value === "string" ? value : "";
    if (!target.startsWith("/")
        || target.startsWith("//")
        || target.includes("\\")
        || CONTROL_CHARACTERS.test(target)) {
      return fallback;
    }
    try {
      const resolved = new URL(target, origin);
      return resolved.origin === origin && resolved.pathname.startsWith(context + "/")
        ? target : fallback;
    } catch {
      return fallback;
    }
  }

  const welcome = browse("#browse/welcome");

  function login(returnTo) {
    const params = new URLSearchParams({ login: "1" });
    const target = safeReturnTo(returnTo, "");
    if (target) params.set("returnTo", target);
    return path("/browse/?" + params + "#browse/welcome");
  }

  function oidcLogin(returnTo) {
    return path("/internal/security/oidc/login?returnTo=" + encodeURIComponent(safeReturnTo(returnTo, welcome)));
  }

  function logout() {
    return path("/internal/security/logout?returnTo=" + encodeURIComponent(welcome));
  }

  return Object.freeze({ path, absolute, repository, browse, admin, welcome, login, oidcLogin, logout, safeReturnTo });
});
