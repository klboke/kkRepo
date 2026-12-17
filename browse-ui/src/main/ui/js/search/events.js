import { addSearchCriterion } from "./criteria.js";
import { activeSearchFormat, bindCustomSearchFormatCombobox, formatsState, selectedSearchFormat } from "./formats.js";
import { handleSearchResult, renderSearch, showSearch } from "./results.js";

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
  add.addEventListener("change", (event) => {
    const name = event.target.value;
    event.target.value = "";
    if (name) addSearchCriterion(name, selectedSearchFormat());
  });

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
