import { placeAnchoredPanel } from "#ui-shared/anchored-panel.js";
import { escapeHtml, lucideIcon } from "#ui-shared/markup.js";
import { addSearchCriterion, searchCriterionChoices } from "./criteria.js";
import { activeSearchFormat, bindCustomSearchFormatCombobox, formatsState, selectedSearchFormat } from "./formats.js";
import { handleSearchResult, renderSearch, showSearch } from "./results.js";

function bindCriterionMenu(trigger) {
  const menu = document.getElementById("component-criterion-menu");
  let release;

  function close() {
    if (!release) return;
    release();
    release = null;
    menu.replaceChildren();
    trigger.setAttribute("aria-expanded", "false");
  }

  function open(last = false) {
    if (release) return;
    const format = selectedSearchFormat();
    menu.replaceChildren(...searchCriterionChoices(format).map(choice => {
      const item = document.createElement("button");
      item.type = "button";
      item.tabIndex = -1;
      item.setAttribute("role", "menuitem");
      item.innerHTML = `${lucideIcon(choice.icon)}<span>${escapeHtml(choice.label)}</span>
        ${choice.field ? '<span class="lucide-icon icon-check" role="img" aria-label="Selected"></span>' : ""}`;
      item.addEventListener("click", () => {
        close();
        addSearchCriterion(choice, format);
      });
      return item;
    }));
    release = placeAnchoredPanel(trigger, menu, { onDetach: close });
    trigger.setAttribute("aria-expanded", "true");
    (last ? menu.lastElementChild : menu.firstElementChild).focus();
  }

  trigger.addEventListener("click", () => release ? close() : open());
  trigger.addEventListener("keydown", event => {
    if (event.key === "ArrowDown" || event.key === "ArrowUp") {
      event.preventDefault();
      open(event.key === "ArrowUp");
    }
  });
  menu.addEventListener("keydown", event => {
    if (event.key === "Escape" || event.key === "Tab") {
      // Let Tab continue from the trigger in either direction.
      if (event.key === "Escape") event.preventDefault();
      close();
      trigger.focus();
      return;
    }
    let next;
    if (event.key === "ArrowDown") next = event.target.nextElementSibling || menu.firstElementChild;
    else if (event.key === "ArrowUp") next = event.target.previousElementSibling || menu.lastElementChild;
    else if (event.key === "Home") next = menu.firstElementChild;
    else if (event.key === "End") next = menu.lastElementChild;
    else return;
    event.preventDefault();
    next.focus();
  });

  function dismiss(event) {
    if (release && !trigger.contains(event.target) && !menu.contains(event.target)) close();
  }
  document.addEventListener("click", dismiss);
  document.addEventListener("focusin", dismiss);
  window.addEventListener("popstate", close);
  window.addEventListener("hashchange", close);
}

export function bindSearchEvents() {
  document.querySelectorAll(".side-subitem").forEach((item) => {
    item.addEventListener("click", () => {
      showSearch(item.dataset.searchFormat);
    });
  });

  bindCustomSearchFormatCombobox();

  const table = document.getElementById("component-table");
  table.addEventListener("click", handleSearchResult);
  table.addEventListener("keydown", handleSearchResult);

  const add = document.getElementById("component-criterion-add");
  bindCriterionMenu(add);

  document.getElementById("component-criteria").addEventListener("click", (event) => {
    const row = event.target.closest("[data-remove-criterion]")?.closest(".search-criterion");
    if (!row) return;
    const neighbor = row.nextElementSibling || row.previousElementSibling;
    row.remove();
    (neighbor?.querySelector("input") || add).focus();
  });

  document.getElementById("component-search-form").addEventListener("submit", (event) => {
    event.preventDefault();
    renderSearch(activeSearchFormat, formatsState.activeCustomSearchFormat);
  });
}
