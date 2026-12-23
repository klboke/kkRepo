import { placeAnchoredPanel } from "#ui-shared/anchored-panel.js";

export function syncWritableMember(candidate) {
  const trigger = document.getElementById("repository-writable-member");
  // Reordering may invalidate an explicit choice, but must never select the new first member.
  if (trigger.value !== candidate) trigger.value = "";
  trigger.disabled = !candidate;
  const selected = Boolean(trigger.value);
  document.getElementById("writable-member-placeholder").hidden = selected;
  const name = document.getElementById("writable-member-name");
  name.hidden = !selected;
  name.textContent = trigger.value;
  document.getElementById("writable-member-candidate").textContent = candidate;
  document.getElementById("writable-member-none").setAttribute("aria-selected", String(!selected));
  document.getElementById("writable-member-hosted").setAttribute("aria-selected", String(selected));
}

export function bindWritableMemberPicker() {
  const trigger = document.getElementById("repository-writable-member");
  const panel = document.getElementById("writable-member-popover");
  const readOnly = document.getElementById("writable-member-none");
  const hosted = document.getElementById("writable-member-hosted");
  let active;
  let release;

  function highlight(row) {
    active?.classList.remove("is-active");
    active = row;
    active.classList.add("is-active");
    trigger.setAttribute("aria-activedescendant", active.id);
    active.scrollIntoView({ block: "nearest" });
  }

  function close() {
    release?.();
    release = null;
    trigger.setAttribute("aria-expanded", "false");
    trigger.removeAttribute("aria-activedescendant");
  }

  function open() {
    if (trigger.disabled) return;
    release = placeAnchoredPanel(trigger, panel, { matchWidth: true, onDetach: close });
    trigger.setAttribute("aria-expanded", "true");
    highlight(trigger.value ? hosted : readOnly);
  }

  function select(row) {
    if (!release || trigger.disabled) return;
    const candidate = document.getElementById("writable-member-candidate").textContent;
    trigger.value = row === hosted ? candidate : "";
    syncWritableMember(candidate);
    close();
    trigger.focus({ preventScroll: true });
  }

  trigger.addEventListener("click", () => release ? close() : open());
  trigger.addEventListener("keydown", event => {
    if (event.key === "Tab") return close();
    if (["ArrowDown", "ArrowUp", "Home", "End"].includes(event.key)) {
      event.preventDefault();
      if (!release) open();
      highlight(event.key === "ArrowDown" || event.key === "End" ? hosted : readOnly);
    } else if (release && ["Enter", " ", "Escape"].includes(event.key)) {
      event.preventDefault();
      event.stopPropagation();
      if (event.key === "Escape") close();
      else select(active);
    }
  });
  readOnly.addEventListener("click", () => select(readOnly));
  hosted.addEventListener("click", () => select(hosted));
  function dismissOutside(event) {
    if (release && !trigger.contains(event.target) && !panel.contains(event.target)) close();
  }
  document.addEventListener("pointerdown", dismissOutside);
  document.addEventListener("focusin", dismissOutside);
  window.addEventListener("hashchange", close);
}
