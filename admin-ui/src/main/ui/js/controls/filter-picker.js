import { placeAnchoredPanel } from "#ui-shared/anchored-panel.js";

// Keep focus on the trigger so navigating options never changes the current filter.
export function bindFilterPicker(trigger, onSelect) {
  const panel = document.getElementById(trigger.getAttribute("aria-controls"));
  let release;
  let prefix = "";
  let lastTyped = 0;

  function highlight(option) {
    panel.querySelector(".is-active")?.classList.remove("is-active");
    option.classList.add("is-active");
    trigger.setAttribute("aria-activedescendant", option.id);
    option.scrollIntoView({ block: "nearest" });
  }

  function close() {
    if (!release) return;
    release();
    release = null;
    prefix = "";
    trigger.setAttribute("aria-expanded", "false");
    trigger.removeAttribute("aria-activedescendant");
  }

  function open() {
    if (release || !panel.firstElementChild) return;
    release = placeAnchoredPanel(trigger, panel, { alignEnd: true, maxHeight: 320, onDetach: close });
    trigger.setAttribute("aria-expanded", "true");
    highlight(panel.querySelector('[aria-selected="true"]') || panel.firstElementChild);
  }

  function choose(option) {
    if (!release || !option) return;
    close();
    if (option.dataset.value !== trigger.value) {
      panel.querySelector('[aria-selected="true"]')?.setAttribute("aria-selected", "false");
      option.setAttribute("aria-selected", "true");
      onSelect(option.dataset.value);
    }
    trigger.focus({ preventScroll: true });
  }

  trigger.addEventListener("click", () => release ? close() : open());
  panel.addEventListener("click", event => choose(event.target.closest('[role="option"]')));
  trigger.addEventListener("keydown", event => {
    const key = event.key;
    if (key === "Tab") return close();
    const active = panel.querySelector(".is-active");
    if (release && ["Escape", "Enter", " "].includes(key)) {
      event.preventDefault();
      event.stopPropagation();
      if (key === "Escape") close();
      else choose(active);
    } else if (["ArrowDown", "ArrowUp", "Home", "End"].includes(key)) {
      event.preventDefault();
      const wasOpen = Boolean(release);
      open();
      if (!release) return;
      if (key === "Home") highlight(panel.firstElementChild);
      else if (key === "End") highlight(panel.lastElementChild);
      else if (wasOpen && active) {
        const neighbor = key === "ArrowDown" ? active.nextElementSibling : active.previousElementSibling;
        if (neighbor) highlight(neighbor);
      }
    } else if (key.length === 1 && key !== " " && !event.ctrlKey && !event.metaKey && !event.altKey && !event.isComposing) {
      open();
      prefix = (event.timeStamp - lastTyped < 700 ? prefix : "") + key.toLowerCase();
      lastTyped = event.timeStamp;
      const match = Array.from(panel.children).find(row => row.textContent.trim().toLowerCase().startsWith(prefix));
      if (match) highlight(match);
    }
  });

  function dismiss(event) {
    if (release && !trigger.contains(event.target) && !panel.contains(event.target)) close();
  }
  document.addEventListener("click", dismiss);
  document.addEventListener("focusin", dismiss);
  window.addEventListener("hashchange", close);
}
