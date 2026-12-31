import { contextPath } from "#ui-shared/context-path.js";
if (window.location.hash === "#browse" || window.location.hash.startsWith("#browse/")) {
  window.location.replace(`${contextPath}/browse/${window.location.hash}`);
}
