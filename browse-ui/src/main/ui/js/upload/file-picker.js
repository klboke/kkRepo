import { lucideIcon } from "#ui-shared/markup.js";
import { escapeHtml, formatBytes } from "../details/format.js";

// The real input covers the drop target. The browser still owns file selection,
// drag-and-drop, validation and keyboard activation. Keep Clear outside the label.
export function uploadFileField(label, inputMarkup) {
  return `
    <div class="upload-file">
      <label>
        <span>${escapeHtml(label)}</span>
        <span class="file-picker">
          ${inputMarkup}
          <span class="file-picker-prompt" aria-hidden="true">
            ${lucideIcon("upload")}
            <span>Choose file</span>
            <span class="file-picker-hint">or drop it here</span>
          </span>
        </span>
      </label>
      <span class="file-picker-selection" role="status" data-i18n-skip>
        ${lucideIcon("file-check")}
        <bdi class="file-picker-name"></bdi>
        <span class="file-picker-size"></span>
      </span>
      <button type="button" class="file-picker-clear" aria-label="Clear file" title="Clear file">${lucideIcon("x")}</button>
    </div>
  `;
}

function syncFile(input) {
  const field = input.closest(".upload-file");
  const file = input.files[0];
  // File names are user content even if they happen to match a dictionary key.
  input.setAttribute("data-i18n-skip", "");
  input.title = file?.name || "";
  field.classList.toggle("has-file", Boolean(file));
  field.querySelector(".file-picker-name").textContent = file?.name || "";
  field.querySelector(".file-picker-size").textContent = file ? formatBytes(file.size) : "";
}

export function bindUploadFilePickers(form) {
  const selector = '.file-picker input[type="file"]';
  form.addEventListener("change", event => {
    if (event.target.matches(selector)) syncFile(event.target);
  });
  form.addEventListener("click", event => {
    const clear = event.target.closest(".file-picker-clear");
    if (!clear) return;
    const input = clear.closest(".upload-file").querySelector(selector);
    if (input.matches(":disabled")) return;
    input.value = "";
    input.dispatchEvent(new Event("change", { bubbles: true }));
    input.focus();
  });
  form.addEventListener("reset", () => {
    queueMicrotask(() => form.querySelectorAll(selector).forEach(syncFile));
  });
  for (const type of ["dragenter", "dragleave", "drop"]) {
    form.addEventListener(type, event => {
      if (event.target.matches(selector)) {
        event.target.closest(".file-picker").classList.toggle("is-dragging", type === "dragenter");
      }
    });
  }
}
