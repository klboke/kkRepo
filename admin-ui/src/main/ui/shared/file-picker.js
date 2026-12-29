import { escapeHtml, formatBytes, lucideIcon } from "./markup.js";

// The browser owns file selection, native drag-and-drop and validation. A directory
// can use an external label to keep the field's help icon outside the click target.
export function uploadFileField(label, inputMarkup, { directory = false } = {}) {
  const clear = directory ? "Clear directory" : "Clear file";
  const picker = `
    <span class="file-picker">
      ${inputMarkup}
      <span class="file-picker-prompt" aria-hidden="true">
        ${lucideIcon(directory ? "folder" : "upload")}
        <span>${directory ? "Choose directory" : "Choose file"}</span>
        <span class="file-picker-hint">or drop it here</span>
      </span>
    </span>`;
  return `
    <div class="upload-file">
      ${label ? `<label><span>${escapeHtml(label)}</span>${picker}</label>` : picker}
      <span class="file-picker-selection" role="status">
        ${lucideIcon(directory ? "folder" : "file-check")}
        <bdi class="file-picker-name" data-i18n-skip></bdi>
        <span class="file-picker-info">
          ${directory ? '<span class="file-picker-count"></span> <span class="file-picker-unit"></span> · ' : ""}
          <span class="file-picker-size" data-i18n-skip></span>
        </span>
      </span>
      <button type="button" class="file-picker-clear" aria-label="${clear}" title="${clear}">${lucideIcon("x")}</button>
    </div>
  `;
}

function syncFile(input) {
  const field = input.closest(".upload-file");
  const files = input.files;
  const first = files[0];
  const directory = input.hasAttribute("webkitdirectory");
  const name = directory ? first?.webkitRelativePath.split("/")[0] : first?.name;
  // File names are user content even if they happen to match a dictionary key.
  input.setAttribute("data-i18n-skip", "");
  input.title = name || "";
  field.classList.toggle("has-file", Boolean(first));
  field.querySelector(".file-picker-name").textContent = name || "";
  let bytes = 0;
  for (const file of files) bytes += file.size;
  field.querySelector(".file-picker-size").textContent = first ? formatBytes(bytes) : "";
  if (directory) {
    field.querySelector(".file-picker-count").textContent = files.length;
    field.querySelector(".file-picker-unit").textContent = files.length === 1 ? "file" : "files";
  }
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
