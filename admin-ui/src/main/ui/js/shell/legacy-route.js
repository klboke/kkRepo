import { urls } from "#ui-shared/urls.js";
if (window.location.hash === "#browse" || window.location.hash.startsWith("#browse/")) {
  window.location.replace(urls.browse(window.location.hash));
}
