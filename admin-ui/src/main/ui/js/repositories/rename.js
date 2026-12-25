import { escapeHtml, lucideIcon } from "../controls/display.js";
import { clearRequiredFieldErrors, validateRequiredFields } from "../controls/fields.js";
import { closeFormModal, openFormModal } from "../controls/modal.js";
import { showToast } from "../controls/toast.js";
import { listRepositoryAliases, removeRepositoryAlias, renameRepository } from "./api.js";
import { loadRepositories } from "./list.js";

const requiredFields = [{ id: "repository-rename-name", label: "New name" }];
let renamingRepository = null;

function showRenameForm(name) {
  renamingRepository = name;
  document.getElementById("repository-rename-current").value = name;
  document.getElementById("repository-rename-name").value = name;
  document.getElementById("repository-rename-keep-alias").checked = true;
  clearRequiredFieldErrors(requiredFields);
  openFormModal("repository-rename-form", "repository-rename-name");
  return loadAliases(name);
}

async function loadAliases(name) {
  const list = document.getElementById("repository-rename-aliases");
  list.innerHTML = "<li>Loading…</li>";
  let html;
  try {
    const aliases = await listRepositoryAliases(name);
    html = aliases.map(({ alias }) => `<li><code data-i18n-skip>${escapeHtml(alias)}</code>
      <button class="member-action" type="button" data-alias="${escapeHtml(alias)}" title="Delete alias"
        aria-label="Delete alias ${escapeHtml(alias)}">${lucideIcon("x")}</button></li>`).join("")
      || "<li>No former names.</li>";
  } catch {
    html = "<li>Unable to load former names.</li>";
  }
  // Another repository may have been opened while this response was on its way.
  if (renamingRepository === name) list.innerHTML = html;
}

async function saveRename() {
  if (!validateRequiredFields(requiredFields)) return;
  const save = document.getElementById("repository-rename-save");
  save.disabled = true;
  try {
    await renameRepository(renamingRepository,
      document.getElementById("repository-rename-name").value.trim(),
      document.getElementById("repository-rename-keep-alias").checked);
    closeFormModal("repository-rename-form");
    await loadRepositories();
    showToast("Repository renamed.", "ok");
  } catch (error) {
    showToast(`Rename failed: ${error.message}`, "error");
  } finally {
    save.disabled = false;
  }
}

async function deleteAlias(alias) {
  const repository = renamingRepository;
  if (!await window.kkrepoConfirmDelete({
    title: "Delete alias?",
    description: "URLs that use this name stop working, and another repository can take it.",
    details: [{ label: "Repository", value: repository }, { label: "Alias", value: alias }],
  })) return;
  try {
    await removeRepositoryAlias(repository, alias);
    showToast("Alias deleted.", "ok");
  } catch (error) {
    showToast(`Delete failed: ${error.message}`, "error");
  }
  await loadAliases(repository);
}

function bindRepositoryRename() {
  document.getElementById("repository-rename-form").addEventListener("submit", (event) => {
    event.preventDefault();
    saveRename();
  });
  document.getElementById("repository-rename-aliases").addEventListener("click", (event) => {
    const button = event.target.closest("[data-alias]");
    if (button) deleteAlias(button.dataset.alias);
  });
}

export {
  bindRepositoryRename,
  showRenameForm,
};
