import { contextPath } from "#ui-shared/context-path.js";
import { fetchCriteriaComponents, fetchSearchComponents } from "./api.js";
import { lucideIcon } from "../controls/icons.js";
import { enteredSearchCriteria, hasCoordinateCriteria, showSearchCriteria } from "./criteria.js";
import { escapeHtml } from "../details/format.js";
import { formatsState, selectSearchFormat, selectedSearchFormat, setSearchSubnavOpen } from "./formats.js";
import {
  ALL_SEARCH_FORMAT,
  DEFAULT_SEARCH_FORMAT,
  componentBrowsePath,
  normalizeCustomSearchFormat,
  normalizeSearchFormat,
  pushBrowseRoute,
  searchHash,
  switchView,
} from "../shell/routes.js";
import { showRepositoryTree } from "../tree/browser.js";

const componentsCache = [];

let searchRequestSeq = 0;

function activateSearch(
    format = DEFAULT_SEARCH_FORMAT,
    syncHash = true,
    customFormat = formatsState.activeCustomSearchFormat) {
  const normalized = normalizeSearchFormat(format);
  formatsState.activeCustomSearchFormat = normalizeCustomSearchFormat(customFormat);
  if (syncHash) pushBrowseRoute(searchHash(normalized, [], formatsState.activeCustomSearchFormat));
  setSearchSubnavOpen(true);
  switchView("search");
  selectSearchFormat(normalized, formatsState.activeCustomSearchFormat);
  return normalized;
}

function showSearch(
    format = DEFAULT_SEARCH_FORMAT,
    syncHash = true,
    keyword = null,
    customFormat = formatsState.activeCustomSearchFormat,
    criteria = []) {
  if (keyword !== null) document.getElementById("component-keyword").value = keyword;
  const activeFormat = activateSearch(format, syncHash, customFormat);
  showSearchCriteria(criteria, selectedSearchFormat());
  renderSearch(activeFormat, formatsState.activeCustomSearchFormat);
}

function openSearchResult(component) {
  if (!component || !component.repository) return;
  showRepositoryTree(component.repository, true, componentBrowsePath(component), component.details?.sourceRepository || "");
}

async function renderSearch(
    format = DEFAULT_SEARCH_FORMAT,
    customFormat = formatsState.activeCustomSearchFormat,
    cursor = null) {
  const seq = ++searchRequestSeq;
  const normalizedFormat = normalizeSearchFormat(format);
  formatsState.activeCustomSearchFormat = normalizeCustomSearchFormat(customFormat);
  const criteria = enteredSearchCriteria();
  const searchedFormat = selectedSearchFormat();
  const keyword = document.getElementById("component-keyword").value.trim();
  const byCoordinates = hasCoordinateCriteria(criteria);
  const target = `${contextPath}/browse/${searchHash(normalizedFormat, criteria, formatsState.activeCustomSearchFormat)}`;
  const current = `${window.location.pathname}${window.location.search}${window.location.hash}`;
  if (current !== target) window.history.replaceState(null, "", target);
  window.kkrepoGlobalComponentSearch?.setKeyword(document, keyword);
  document.getElementById("component-result-note").hidden = byCoordinates;
  document.getElementById("component-criteria-note").hidden = !byCoordinates || searchedFormat !== ALL_SEARCH_FORMAT;
  const table = document.getElementById("component-table");
  const pager = document.getElementById("component-pager");
  const more = document.getElementById("continue-search");
  const pageError = document.getElementById("component-page-error");
  pageError.textContent = "";
  if (cursor) {
    more.disabled = true;
  } else {
    componentsCache.length = 0;
    pager.hidden = true;
    more.onclick = null;
    table.innerHTML = '<tr><td colspan="7" class="muted-row">Searching...</td></tr>';
  }
  let payload;
  try {
    payload = byCoordinates
      ? await fetchCriteriaComponents(criteria, searchedFormat, cursor)
      : await fetchSearchComponents(
          normalizedFormat,
          keyword,
          formatsState.activeCustomSearchFormat,
          cursor);
  } catch (error) {
    if (seq !== searchRequestSeq) return;
    if (cursor) {
      more.disabled = false;
      pageError.textContent = `Search failed: ${error.message}`;
      return;
    }
    document.getElementById("component-total").textContent = "0";
    table.innerHTML =
      `<tr><td colspan="7" class="muted-row">Search failed: ${escapeHtml(error.message)}</td></tr>`;
    return;
  }
  if (seq !== searchRequestSeq) return;
  const items = payload.items || [];
  const offset = componentsCache.length;
  componentsCache.push(...items);
  document.getElementById("component-total").textContent = componentsCache.length.toLocaleString("en-US");
  const nextCursor = payload.dockerCursor || payload.continuationToken;
  if (!componentsCache.length) {
    table.innerHTML =
      `<tr><td colspan="7" class="muted-row">${nextCursor ? "No matching components in this page." : "No components found."}</td></tr>`;
  } else if (items.length) {
    if (!offset) table.innerHTML = "";
    table.insertAdjacentHTML("beforeend", items.map((component, index) => {
      const browsePath = componentBrowsePath(component);
      const title = browsePath
        ? `Open ${component.repository}/${browsePath} in Browse`
        : `Open ${component.repository} in Browse`;
      return `
      <tr class="component-result-row" data-component-result-index="${offset + index}" tabindex="0" title="${escapeHtml(title)}">
        <td class="icon-column">${lucideIcon("package-search", "component-icon")}</td>
        <td>${escapeHtml(component.name)}</td>
        <td>${component.group ? escapeHtml(component.group) : lucideIcon("circle-slash", "health-muted")}</td>
        <td>${escapeHtml(component.version)}</td>
        <td>${escapeHtml(component.format)}</td>
        <td>${escapeHtml(component.repository)}${component.details?.sourceRepository && component.details.sourceRepository !== component.repository
          ? ` <span class="health-muted">(${escapeHtml(component.details.sourceRepository)})</span>` : ""}</td>
        <td class="expand-column">${lucideIcon("chevron-right")}</td>
      </tr>
    `;
    }).join(""));
  }
  pager.hidden = !nextCursor;
  more.disabled = false;
  more.onclick = null;
  if (!nextCursor) return;
  more.textContent = byCoordinates ? "Show more" : "Continue Docker search";
  more.onclick = () => {
    // A cursor only continues the search that returned it.
    const unchanged = selectedSearchFormat() === searchedFormat
      && JSON.stringify(enteredSearchCriteria()) === JSON.stringify(criteria);
    return renderSearch(normalizedFormat, formatsState.activeCustomSearchFormat, unchanged ? nextCursor : null);
  };
}

function handleSearchResult(event) {
  const row = event.target.closest(".component-result-row");
  if (!row) return;
  if (event.type === "keydown") {
    if (event.key !== "Enter" && event.key !== " ") return;
    event.preventDefault();
  }
  openSearchResult(componentsCache[Number(row.dataset.componentResultIndex)]);
}

export {
  handleSearchResult,
  renderSearch,
  showSearch,
};
