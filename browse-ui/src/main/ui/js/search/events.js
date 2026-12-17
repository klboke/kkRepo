import { addSearchCriterion } from "./criteria.js";
import { activeSearchFormat, bindCustomSearchFormatCombobox, formatsState, selectedSearchFormat } from "./formats.js";
import { renderSearch, showSearch } from "./results.js";

export function bindSearchEvents() {
  document.querySelectorAll(".side-subitem").forEach((item) => {
    item.addEventListener("click", () => {
      showSearch(item.dataset.searchFormat);
    });
  });

  bindCustomSearchFormatCombobox();

  document.getElementById("component-criterion-add").addEventListener("change", (event) => {
    const name = event.target.value;
    event.target.value = "";
    if (name) addSearchCriterion(name, selectedSearchFormat());
  });

  document.getElementById("component-criteria").addEventListener("click", (event) => {
    event.target.closest("[data-remove-criterion]")?.closest(".search-criterion").remove();
  });

  document.getElementById("component-search-form").addEventListener("submit", (event) => {
    event.preventDefault();
    renderSearch(activeSearchFormat, formatsState.activeCustomSearchFormat);
  });
}
