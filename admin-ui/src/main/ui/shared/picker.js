import { placeAnchoredPanel } from "./anchored-panel.js";
import { lucideIcon } from "./markup.js";

let sequence = 0;
let popup;

// Keep the select as the form's source of truth, including option labels translated at runtime.
// The visible button is first so a wrapping label activates it instead of the hidden select.
function mountPicker(host) {
  const select = host.querySelector("select");
  const trigger = document.createElement("button");
  trigger.type = "button";
  trigger.id = (select.id || "picker-" + ++sequence) + "-trigger";
  trigger.className = "picker-trigger";
  trigger.setAttribute("role", "combobox");
  trigger.setAttribute("aria-expanded", "false");
  trigger.setAttribute("data-i18n-skip", "");
  const store = host.classList.contains("store-filter");
  trigger.innerHTML = (store ? lucideIcon("database") : "")
    + '<span class="picker-value"></span>' + lucideIcon("chevron-down");
  const value = trigger.querySelector(".picker-value");
  for (const label of Array.from(select.labels)) {
    if (label.htmlFor) label.htmlFor = trigger.id;
  }
  host.prepend(trigger);

  function sync() {
    if (popup?.trigger === trigger) closePicker();
    const text = select.selectedOptions[0]?.label || "";
    if (value.textContent !== text) value.textContent = text;
    trigger.disabled = select.disabled;
    trigger.classList.toggle("is-invalid", select.classList.contains("is-invalid"));
    for (const name of ["aria-label", "aria-labelledby", "aria-describedby", "aria-errormessage", "aria-invalid", "title"]) {
      if (select.hasAttribute(name)) trigger.setAttribute(name, select.getAttribute(name));
      else trigger.removeAttribute(name);
    }
    trigger.setAttribute("aria-required", String(select.required));
  }

  // Assignments in existing editors emit neither a mutation nor a change event.
  // Only delegate properties on this particular backing field, never on the prototype.
  for (const name of ["value", "selectedIndex"]) {
    const { get, set } = Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype, name);
    Object.defineProperty(select, name, {
      configurable: true, get,
      set(next) {
        const previous = this.selectedIndex;
        set.call(this, next);
        if (previous !== this.selectedIndex) sync();
      }
    });
  }
  select.focus = options => trigger.focus(options);
  select.addEventListener("change", sync);
  select.addEventListener("invalid", event => {
    event.preventDefault();
    trigger.setAttribute("aria-invalid", "true");
    if (!select.form || select.form.querySelector("input:invalid, select:invalid, textarea:invalid") === select) trigger.focus();
  });
  new MutationObserver(sync).observe(select, { attributes: true, childList: true, characterData: true, subtree: true });
  sync();
  return sync;
}

function closePicker() {
  if (!popup) return;
  const { trigger, panel, release, resize, suggestions } = popup;
  popup = null;
  resize.disconnect();
  suggestions?.disconnect();
  release();
  panel.remove();
  trigger.setAttribute("aria-expanded", "false");
  trigger.removeAttribute("aria-controls");
  trigger.removeAttribute("aria-activedescendant");
}

function highlight(row) {
  if (!row) return;
  popup.active?.classList.remove("is-active");
  popup.active = row;
  row.classList.add("is-active");
  popup.trigger.setAttribute("aria-activedescendant", row.id);
  row.scrollIntoView({ block: "nearest" });
}

function choose(row) {
  if (!row || row.getAttribute("aria-disabled") === "true") return;
  const { trigger, source, editable } = popup;
  const option = source.options[row.dataset.index];
  closePicker();
  if (!option || option.matches(":disabled") || trigger.matches(":disabled")) return;
  trigger.focus({ preventScroll: true });
  if (editable ? trigger.value === option.value : option.selected) return;
  if (editable) trigger.value = option.value;
  else source.selectedIndex = option.index;
  const field = editable ? trigger : source;
  field.dispatchEvent(new Event("input", { bubbles: true }));
  field.dispatchEvent(new Event("change", { bubbles: true }));
}

function openPicker(trigger, filter = "") {
  closePicker();
  const editable = trigger.hasAttribute("data-suggestions");
  const source = editable
    ? document.getElementById(trigger.dataset.suggestions)
    : trigger.closest("kk-picker").querySelector("select");
  if (!source || trigger.matches(":disabled") || trigger.readOnly || !trigger.getClientRects().length) return;
  if (!editable) trigger.focus({ preventScroll: true });
  const store = trigger.closest(".store-filter");
  const anchor = trigger.closest(".select-filter") || trigger;
  const panel = document.createElement("div");
  panel.id = "picker-options-" + ++sequence;
  panel.className = "picker-options";
  panel.setAttribute("role", "listbox");
  panel.style.setProperty("--picker-width", anchor.getBoundingClientRect().width + "px");
  panel.classList.toggle("compact", anchor.classList.contains("pagination-size"));
  panel.classList.toggle("stores", Boolean(store));
  panel.addEventListener("pointermove", () => panel.classList.remove("keyboard"));
  panel.setAttribute("popover", "manual");
  panel.setAttribute("data-i18n-skip", "");
  const label = trigger.labels[0];
  if (trigger.hasAttribute("aria-label")) panel.setAttribute("aria-label", trigger.getAttribute("aria-label"));
  else if (trigger.hasAttribute("aria-labelledby")) panel.setAttribute("aria-labelledby", trigger.getAttribute("aria-labelledby"));
  else if (label) {
    if (!label.id) label.id = "picker-label-" + sequence;
    panel.setAttribute("aria-labelledby", label.id);
  }
  const query = filter.trim().toLowerCase();
  const rows = [];
  let selected;
  Array.from(source.options).forEach((option, index) => {
    if (option.hidden || option.closest("optgroup[hidden]")) return;
    const label = editable && option.label && option.label !== option.value
      ? option.value + " · " + option.label : option.label || option.value;
    if (query && !label.toLowerCase().includes(query)) return;
    const row = document.createElement("div");
    row.id = panel.id + "-" + index;
    row.dataset.index = index;
    row.setAttribute("role", "option");
    const current = editable ? option.value === trigger.value : option.selected;
    row.setAttribute("aria-selected", String(current));
    if (store) row.innerHTML = lucideIcon(option.value ? "database" : "layers");
    const text = document.createElement("span");
    text.textContent = label;
    row.append(text);
    if (option.matches(":disabled")) row.setAttribute("aria-disabled", "true");
    else {
      rows.push(row);
      if (current) selected = row;
    }
    panel.append(row);
  });
  if (!panel.childElementCount) return;
  // A native dialog makes everything outside its subtree inert, including other popovers.
  (trigger.closest('dialog, [aria-modal="true"], .date-time-panel') || document.body).append(panel);
  const release = placeAnchoredPanel(anchor, panel, {
    alignEnd: Boolean(store) || panel.classList.contains("compact"), maxHeight: 320, onDetach: closePicker
  });
  const resize = new ResizeObserver(() => {
    if (popup?.trigger === trigger && !trigger.getClientRects().length) closePicker();
  });
  resize.observe(trigger);
  // Suggestions can be refreshed asynchronously while the user is typing.
  const suggestions = editable ? new MutationObserver(closePicker) : null;
  suggestions?.observe(source, { childList: true, subtree: true, attributes: true });
  popup = { trigger, source, editable, panel, rows, release, resize, suggestions, prefix: "", lastTyped: 0 };
  trigger.setAttribute("aria-expanded", "true");
  trigger.setAttribute("aria-controls", panel.id);
  if (!editable) highlight(selected || rows[0]);
  else if (selected) selected.scrollIntoView({ block: "nearest" });
}

const triggers = ".picker-trigger, input[data-suggestions]";

function pickerKeydown(event) {
  const { target, key } = event;
  if (!target.matches?.(triggers) || event.isComposing) return;
  const editable = target.hasAttribute("data-suggestions");
  const open = popup?.trigger === target;
  if (key === "Tab") return closePicker();
  if (open && key === "Escape") {
    closePicker();
  } else if (open && (key === "Enter" || (!editable && key === " "))) {
    if (editable && !popup.active) return closePicker();
    choose(popup.active);
  } else if (["ArrowDown", "ArrowUp"].includes(key) || (!editable && ["Home", "End"].includes(key))) {
    if (!open) openPicker(target);
    if (!popup) return;
    const { rows, active } = popup;
    if (key === "Home") highlight(rows[0]);
    else if (key === "End") highlight(rows.at(-1));
    else if (!active) highlight(key === "ArrowUp" ? rows.at(-1) : rows[0]);
    else if (open) highlight(rows[rows.indexOf(active) + (key === "ArrowDown" ? 1 : -1)]);
  } else if (!editable && key.length === 1 && key !== " " && !event.ctrlKey && !event.metaKey && !event.altKey) {
    if (!open) openPicker(target);
    if (!popup) return;
    popup.prefix = (event.timeStamp - popup.lastTyped < 700 ? popup.prefix : "") + key.toLowerCase();
    popup.lastTyped = event.timeStamp;
    highlight(popup.rows.find(row => row.textContent.trim().toLowerCase().startsWith(popup.prefix)));
  } else return;
  popup?.panel.classList.add("keyboard");
  event.preventDefault();
  event.stopPropagation();
}

export function bindPickers() {
  customElements.define("kk-picker", class extends HTMLElement {
    connectedCallback() {
      if (!this.sync) this.sync = mountPicker(this);
      else this.sync();
    }
    disconnectedCallback() {
      if (popup && this.contains(popup.trigger)) closePicker();
    }
  });
  // Delegate once for dynamically inserted role mappings, upload rows and detail panes.
  document.addEventListener("keydown", pickerKeydown, true);
  document.addEventListener("mousedown", event => {
    if (popup?.panel.contains(event.target)) event.preventDefault();
  });
  document.addEventListener("click", event => {
    if (popup?.panel.contains(event.target)) return choose(event.target.closest('[role="option"]'));
    const trigger = event.target.closest(triggers);
    if (trigger && trigger !== popup?.trigger) openPicker(trigger);
    else closePicker();
  });
  document.addEventListener("focusin", event => {
    if (popup && event.target !== popup.trigger) closePicker();
  });
  document.addEventListener("input", event => {
    if (event.target.matches("input[data-suggestions]") && event.isTrusted) openPicker(event.target, event.target.value);
  });
  document.addEventListener("reset", event => {
    closePicker();
    // A user-initiated reset runs the browser's default action after the event's microtasks.
    setTimeout(() => event.target.querySelectorAll("kk-picker").forEach(host => host.sync()), 0);
  });
  window.addEventListener("hashchange", closePicker);
}
