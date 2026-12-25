import { bindRequiredFieldErrors, clearRequiredFieldErrors, validateRequiredFields } from "../controls/fields.js";
import { showToast } from "../controls/toast.js";
import { fetchJson, responseErrorMessage } from "../shell/http.js";

const settingsUrl = "/internal/security/anonymous";
const requiredFields = [
  { id: "security-anonymous-user-id", label: "User ID" },
];
let saved = null;
let loadVersion = 0;
let saving = false;

function control(name) {
  return document.getElementById("security-anonymous-" + name);
}

function validSettings(settings) {
  return typeof settings?.enabled === "boolean" && typeof settings.userId === "string"
    && settings.userId.trim() !== "" && typeof settings.realmName === "string" && settings.realmName.trim() !== ""
    && Array.isArray(settings.allowedSources) && settings.allowedSources.every(entry => typeof entry === "string");
}

function updateSourceEditor() {
  const editor = control("sources");
  const lines = editor.innerText.split(/\r?\n/);
  const count = lines.filter(line => line.trim()).length;
  editor.classList.toggle("is-empty", !editor.innerText);
  control("source-count").textContent = count + " / 256";
  const numbers = control("lines");
  const rows = Math.max(3, lines.length);
  if (numbers.dataset.rows !== String(rows)) {
    numbers.dataset.rows = String(rows);
    numbers.textContent = Array.from({ length: rows }, (_, i) => i + 1).join("\n");
  }
  editor.removeAttribute("aria-invalid");
  control("source-error").hidden = true;
  control("source-error").textContent = "";
}

function draftSettings() {
  return {
    enabled: control("enabled").checked,
    userId: control("user-id").value.trim(),
    allowedSources: control("sources").innerText.split(/\r?\n/).map(entry => entry.trim()).filter(Boolean),
  };
}

function hasChanges(draft) {
  return saved && (draft.enabled !== saved.enabled || draft.userId !== saved.userId || sourcesChanged(draft));
}

function sourcesChanged(draft) {
  return draft.allowedSources.length !== saved.allowedSources.length
    || draft.allowedSources.some((entry, i) => entry !== saved.allowedSources[i]);
}

function updateDraft(message) {
  const draft = draftSettings();
  const dirty = hasChanges(draft);
  control("effect").textContent = draft.enabled
    ? "Unauthenticated requests use this account’s repository read permissions."
    : "Turning off anonymous reads keeps the account settings below.";
  control("edit-status").textContent = message || (dirty ? "Save to apply changes." : "No changes");
  control("discard").disabled = !dirty || saving;
  document.getElementById("save-security-anonymous-button").disabled = !dirty || saving;
}

function displaySaved(message) {
  control("realm-id").textContent = saved.realmName;
  control("enabled").checked = saved.enabled;
  control("user-id").value = saved.userId;
  const editor = control("sources");
  editor.textContent = saved.allowedSources.join("\n");
  editor.parentElement.scrollTo(0, 0);
  updateSourceEditor();
  clearRequiredFieldErrors(requiredFields);
  updateDraft(message);
}

export async function loadSecurityAnonymous(focusAfterRetry = false) {
  if (saving) return;
  const version = ++loadVersion;
  saved = null;
  control("form").hidden = true;
  control("load").hidden = false;
  control("retry").hidden = true;
  control("load-status").textContent = "Loading…";
  const settings = await fetchJson(settingsUrl, null, "Failed to load anonymous settings");
  if (version !== loadVersion) return;
  if (!validSettings(settings)) {
    control("load-status").textContent = "Failed to load anonymous settings";
    control("retry").hidden = false;
    if (focusAfterRetry) control("retry").focus();
    return;
  }
  saved = settings;
  control("load").hidden = true;
  control("form").hidden = false;
  displaySaved();
  if (focusAfterRetry) control("enabled").focus();
}

async function saveAnonymous(event) {
  event.preventDefault();
  const draft = draftSettings();
  if (saving || !hasChanges(draft) || !validateRequiredFields(requiredFields)) return;
  // An account-only edit must not undo another administrator's network policy.
  if (!sourcesChanged(draft)) delete draft.allowedSources;
  if (draft.allowedSources?.length === 0 && !await window.kkrepoConfirmDelete({
    title: "Remove all source restrictions?",
    description: "When anonymous access is enabled, this account will be available from any IP address.",
    warning: "This change applies to all repositories.",
    confirmLabel: "Remove all",
  })) return;
  saving = true;
  control("fields").disabled = true;
  // A fieldset does not disable a contenteditable descendant.
  const editor = control("sources");
  editor.contentEditable = "false";
  editor.setAttribute("aria-disabled", "true");
  updateDraft("Saving…");
  let applied = null;
  try {
    const response = await fetch(settingsUrl + "/account", {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(draft),
    });
    if (!response.ok) {
      const message = await responseErrorMessage(response);
      if (response.status === 400 && draft.allowedSources) {
        editor.setAttribute("aria-invalid", "true");
        control("source-error").textContent = message;
        control("source-error").hidden = false;
      }
      throw new Error(message);
    }
    const result = await response.json();
    if (!validSettings(result)) throw new Error("Invalid anonymous settings");
    applied = result;
  } catch (error) {
    showToast(`Save failed: ${error.message}`, "error");
  } finally {
    saving = false;
    control("fields").disabled = false;
    editor.contentEditable = "plaintext-only";
    editor.removeAttribute("aria-disabled");
    if (editor.hasAttribute("aria-invalid")) editor.focus();
    if (applied) {
      saved = applied;
      displaySaved("Anonymous access saved.");
    } else {
      updateDraft("Save failed");
    }
    if (document.activeElement === document.body) control("edit-status").focus();
  }
}

export function bindAnonymousEditor() {
  bindRequiredFieldErrors(requiredFields);
  control("sources").addEventListener("input", updateSourceEditor);
  control("retry").addEventListener("click", () => loadSecurityAnonymous(true));
  control("form").addEventListener("input", () => updateDraft());
  control("form").addEventListener("change", () => updateDraft());
  control("form").addEventListener("submit", saveAnonymous);
  control("discard").addEventListener("click", () => {
    if (!saved || saving) return;
    displaySaved("Changes discarded");
    control("edit-status").focus();
  });
}
