import { placeAnchoredPanel } from "./anchored-panel.js";
import { lucideIcon } from "./markup.js";

const pad = number => String(number).padStart(2, "0");
const dateKey = date => date.toISOString().slice(0, 10);
let dismiss;

// Validate calendar fields without applying the browser's timezone or normalizing Feb 30.
function localDateTime(value) {
  const text = value.trim().replace(" ", "T");
  if (!text) return "";
  if (!/^\d{4}-\d\d-\d\dT\d\d:\d\d(:\d\d)?$/.test(text) || text.startsWith("0000")) return null;
  const date = new Date(text + "Z");
  return Number.isFinite(date.getTime()) && date.toISOString().startsWith(text) ? text : null;
}

function wallTime(instant, timeZone) {
  const fmt = new Intl.DateTimeFormat("en-GB", {
    timeZone, hourCycle: "h23", year: "numeric", month: "2-digit", day: "2-digit",
    hour: "2-digit", minute: "2-digit", second: "2-digit"
  });
  const parts = Object.fromEntries(fmt.formatToParts(instant).map(({ type, value }) => [type, value]));
  return `${parts.year.padStart(4, "0")}-${parts.month}-${parts.day} ${parts.hour}:${parts.minute}:${parts.second}`;
}

function invalidTime(input, message = "Enter a valid date and time") {
  input.setCustomValidity(window.kkrepoI18n?.text(message) || message);
  input.setAttribute("aria-invalid", "true");
  input.reportValidity();
}

function setDateTime(input, value) {
  input.value = value;
  input.dispatchEvent(new Event("input", { bubbles: true }));
  input.dispatchEvent(new Event("change", { bubbles: true }));
}

function timePart(name, count) {
  const options = Array.from({ length: count }, (_, index) => `<option>${pad(index)}</option>`);
  return `<kk-picker><select aria-label="${name}" hidden>${options.join("")}</select></kk-picker>`;
}

function bindDateTime(id, { onRange, startOfDay = false } = {}) {
  const input = document.getElementById(id);
  const field = input.closest(".date-time-field");
  const toggle = document.createElement("button");
  toggle.type = "button";
  toggle.className = "date-time-toggle";
  toggle.title = "Choose date and time";
  toggle.setAttribute("aria-label", "Choose date and time");
  toggle.setAttribute("aria-expanded", "false");
  toggle.setAttribute("aria-haspopup", "dialog");
  toggle.innerHTML = '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" aria-hidden="true"><rect x="3" y="5" width="18" height="16" rx="3"/><path d="M8 3v4m8-4v4M3 11h18"/></svg>';
  field.append(toggle);

  function open(focusDay) {
    if (input.matches(":disabled") || input.readOnly || !input.getClientRects().length) return;
    dismiss?.();
    const timeZone = input.form?.dataset.timeZone;
    const now = () => wallTime(new Date(), timeZone);
    const current = now();
    const initial = localDateTime(input.value) || (startOfDay ? current.slice(0, 10) + " 00:00" : current);
    let day = initial.slice(0, 10);
    let month = new Date(day.slice(0, 7) + "-01T00:00:00Z");
    const locale = document.documentElement.lang || navigator.language;
    const region = new Intl.Locale(locale);
    const first = (region.getWeekInfo?.() || region.weekInfo)?.firstDay ?? 1;
    const format = options => new Intl.DateTimeFormat(locale, { ...options, timeZone: "UTC", calendar: "gregory" });
    const monthName = format({ month: "long", year: "numeric" });
    const weekday = format({ weekday: "short" });
    const fullDate = format({ dateStyle: "full" });
    const panel = document.createElement("div");
    panel.className = "date-time-panel";
    panel.id = id + "-calendar";
    panel.setAttribute("popover", "manual");
    panel.setAttribute("role", "dialog");
    panel.setAttribute("aria-label", input.labels[0].textContent.trim());
    panel.innerHTML = `
      ${onRange ? `<div class="date-ranges">
        <button type="button" data-hours="1">Last hour</button>
        <button type="button" data-hours="24">Last 24 hours</button>
        <button type="button" data-hours="168">Last 7 days</button>
      </div>` : ""}
      <div class="date-heading">
        <strong aria-live="polite" data-i18n-skip></strong>
        <button type="button" data-step="-1" aria-label="Previous month" title="Previous month">${lucideIcon("chevron-left")}</button>
        <button type="button" data-step="1" aria-label="Next month" title="Next month">${lucideIcon("chevron-right")}</button>
      </div>
      <div class="date-week" data-i18n-skip></div>
      <div class="date-days" data-i18n-skip></div>
      <div class="date-clock">
        <span class="date-zone" data-i18n-skip></span>
        ${timePart("Hour", 24)} : ${timePart("Minute", 60)} : ${timePart("Second", 60)}
      </div>
      <div class="date-footer">
        <button type="button" data-action="clear">Clear</button>
        <button type="button" data-action="today">Today</button>
        <button type="button" data-action="now">Now</button>
        <button type="button" class="create-button" data-action="apply">Apply</button>
      </div>`;
    const zone = panel.querySelector(".date-zone");
    zone.title = zone.textContent = timeZone || Intl.DateTimeFormat().resolvedOptions().timeZone;
    const clock = Array.from(panel.querySelectorAll("select"));
    clock.forEach((part, index) => { part.value = initial.slice(11).split(":")[index] || "00"; });
    const week = panel.querySelector(".date-week");
    for (let i = 0; i < 7; i++) {
      const label = document.createElement("span");
      // 1 January 2023 was a Sunday.
      label.textContent = weekday.format(Date.UTC(2023, 0, 1 + first + i));
      week.append(label);
    }
    const days = panel.querySelector(".date-days");
    function render() {
      panel.querySelector(".date-heading strong").textContent = monthName.format(month);
      const cursor = new Date(month);
      cursor.setUTCDate(1 - (7 + month.getUTCDay() - first) % 7);
      const buttons = [];
      for (let i = 0; i < 42; i++, cursor.setUTCDate(cursor.getUTCDate() + 1)) {
        const key = dateKey(cursor);
        const button = document.createElement("button");
        button.type = "button";
        button.textContent = cursor.getUTCDate();
        button.dataset.day = key;
        button.disabled = cursor.getUTCFullYear() < 1 || cursor.getUTCFullYear() > 9999;
        button.classList.toggle("adjacent", cursor.getUTCMonth() !== month.getUTCMonth());
        button.setAttribute("aria-label", fullDate.format(cursor));
        button.setAttribute("aria-pressed", String(key === day));
        if (key === current.slice(0, 10)) button.setAttribute("aria-current", "date");
        buttons.push(button);
      }
      const tabStop = buttons.find(button => button.dataset.day === day)
        || buttons.find(button => !button.classList.contains("adjacent"));
      for (const button of buttons) button.tabIndex = button === tabStop ? 0 : -1;
      days.replaceChildren(...buttons);
      return tabStop;
    }

    const selected = render();
    (input.closest('dialog, [aria-modal="true"]') || document.body).append(panel);
    const release = placeAnchoredPanel(input.closest(".audit-field") || field, panel, { onDetach: close });
    const listeners = new AbortController();
    const options = { signal: listeners.signal };
    function close(restore = false) {
      listeners.abort();
      release();
      panel.remove();
      toggle.setAttribute("aria-expanded", "false");
      toggle.removeAttribute("aria-controls");
      dismiss = null;
      if (restore === true) input.focus({ preventScroll: true });
    }
    dismiss = close;
    toggle.setAttribute("aria-controls", panel.id);
    toggle.setAttribute("aria-expanded", "true");
    if (focusDay) selected.focus({ preventScroll: true });

    function selectDay(key) {
      day = key;
      month = new Date(day.slice(0, 7) + "-01T00:00:00Z");
      render().focus({ preventScroll: true });
    }
    panel.addEventListener("click", event => {
      const button = event.target.closest("button");
      if (!button) return;
      const { hours, step, day: key, action } = button.dataset;
      if (hours) {
        close(true);
        onRange(Number(hours));
      } else if (step) {
        const next = new Date(month);
        next.setUTCMonth(month.getUTCMonth() + Number(step));
        if (next.getUTCFullYear() < 1 || next.getUTCFullYear() > 9999) return;
        month = next;
        render();
      } else if (key) selectDay(key);
      else if (action === "today") selectDay(now().slice(0, 10));
      else if (action) {
        const time = clock.map(part => part.value).join(":");
        const value = action === "clear" ? "" : action === "now" ? now() : day + " " + time;
        close(true);
        setDateTime(input, value);
      }
    });
    days.addEventListener("keydown", event => {
      const delta = { ArrowLeft: -1, ArrowRight: 1, ArrowUp: -7, ArrowDown: 7 }[event.key];
      if (!delta) return;
      event.preventDefault();
      const target = new Date(event.target.dataset.day);
      target.setUTCDate(target.getUTCDate() + delta);
      if (target.getUTCFullYear() >= 1 && target.getUTCFullYear() <= 9999) selectDay(dateKey(target));
    });
    const outside = event => {
      if (!panel.contains(event.target) && !field.contains(event.target)) close();
    };
    document.addEventListener("pointerdown", outside, options);
    document.addEventListener("focusin", outside, options);
    window.addEventListener("hashchange", close, options);
    document.addEventListener("keydown", event => {
      if (event.key === "Escape") {
        event.preventDefault();
        event.stopPropagation();
        close(true);
      }
    }, options);
  }

  input.addEventListener("input", () => {
    input.setCustomValidity("");
    input.removeAttribute("aria-invalid");
    dismiss?.();
  });
  input.addEventListener("click", () => open(false));
  input.addEventListener("keydown", event => {
    if (event.key === "ArrowDown") {
      event.preventDefault();
      open(true);
    } else if (event.key === "Enter") dismiss?.();
  });
  toggle.addEventListener("click", () => toggle.getAttribute("aria-expanded") === "true" ? dismiss(true) : open(true));
}

export { bindDateTime, invalidTime, localDateTime, setDateTime, wallTime };
