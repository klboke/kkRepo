import { login } from "./session.js";
import { showRepositoryList } from "../repositories/list.js";
import { setSearchSubnavOpen } from "../search/formats.js";
import { applyHashRoute, showWelcome } from "./routes.js";
import { handleLoginSuccess } from "./start.js";
import { showUpload } from "../upload/catalog.js";

export function bindShellEvents() {
  document.querySelectorAll(".side-item").forEach((item) => {
    item.addEventListener("click", () => {
      const view = item.dataset.view;
      if (view === "search") {
        const subnav = document.getElementById("search-subnav");
        setSearchSubnavOpen(subnav ? subnav.hidden : true);
        return;
      }
      if (view === "browse") showRepositoryList();
      else if (view === "upload") showUpload();
      else if (view === "welcome") showWelcome();
    });
  });

  // Back/forward can deliver both events for the same navigation. Capture the URL before
  // applying the route, which may rewrite a legacy search link with replaceState.
  let popstateUrl = null;
  window.addEventListener("popstate", () => {
    popstateUrl = window.location.href;
    applyHashRoute();
  });
  window.addEventListener("hashchange", (event) => {
    const handled = event.newURL === popstateUrl;
    popstateUrl = null;
    if (!handled) applyHashRoute();
  });

  window.addEventListener("kkrepo:login-success", handleLoginSuccess);
}
