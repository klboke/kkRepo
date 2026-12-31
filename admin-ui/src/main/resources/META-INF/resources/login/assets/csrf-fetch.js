(function () {
  installCsrfFetch();

  function installCsrfFetch() {
    if (window.__nexusPlusCsrfFetchInstalled) return;
    window.__nexusPlusCsrfFetchInstalled = true;
    // This shared script lives at <context>/login/assets/csrf-fetch.js in both workspaces.
    const script = document.currentScript?.src;
    const contextPath = script ? new URL("../../", script).pathname.replace(/\/$/, "") : "";
    window.kkrepoContextPath = contextPath;
    const nativeFetch = window.fetch.bind(window);
    window.fetch = (input, init = {}) => {
      // Only application API paths are relative to the mount. Leave external URLs,
      // Request objects and server-provided repository/download URLs untouched.
      if (contextPath && typeof input === "string"
          && (input.startsWith("/internal/") || input.startsWith("/service/rest/"))) {
        input = contextPath + input;
      }
      const method = String(init.method || "GET").toUpperCase();
      if (["POST", "PUT", "PATCH", "DELETE", "MKCOL"].includes(method) && sameOrigin(input)) {
        const token = csrfToken();
        if (token) {
          const headers = new Headers(init.headers || {});
          headers.set("X-Nexus-Plus-CSRF-Token", token);
          init = { ...init, headers };
        }
      }
      return nativeFetch(input, init);
    };
  }

  function sameOrigin(input) {
    const url = typeof input === "string" ? input : input.url;
    return new URL(url, window.location.origin).origin === window.location.origin;
  }

  function csrfToken() {
    return document.cookie
      .split(";")
      .map((part) => part.trim())
      .find((part) => part.startsWith("KKREPO_CSRF="))
      ?.substring("KKREPO_CSRF=".length) || "";
  }
})();
