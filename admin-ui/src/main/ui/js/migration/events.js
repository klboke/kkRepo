import { bindDateTime } from "#ui-shared/date-time.js";
import { bindRequiredFieldErrors } from "../controls/fields.js";
import { showCreateBlobStoreForm } from "../storage/blob-stores.js";
import { loadNexusMigrationTarget, nexusMigrationRequiredFields, runNexusMigration, runNexusMigrationPreflight } from "./nexus.js";
import {
  continueRepositoryDataMetadataMigration,
  loadRepositoryDataMigrationJobs,
  repositoryDataMigrationRequiredFields,
  retryRepositoryDataFailedPackages,
  startRepositoryDataMetadataMigration,
  startRepositoryDataPackageMigration,
} from "./repository-data.js";

function bindNexusMigrationTarget() {
  const targetName = document.getElementById("migration-target-name");
  const migrationView = document.getElementById("nexus-migration-view");
  document.getElementById("migration-target-create").addEventListener("click", () => {
    showCreateBlobStoreForm({ fixedName: targetName.textContent });
  });
  document.getElementById("migration-target-refresh").addEventListener("click", loadNexusMigrationTarget);
  document.getElementById("blobstore-form").addEventListener("kkrepo:blob-store-created", (event) => {
    if (migrationView.classList.contains("is-active") && event.detail.name === targetName.textContent) {
      loadNexusMigrationTarget();
      document.getElementById("migration-source-url").focus();
    }
  });
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden && migrationView.classList.contains("is-active")) loadNexusMigrationTarget();
  });
}

export function bindMigrationEvents() {
  bindDateTime("repository-data-migration-metadata-since");
  bindNexusMigrationTarget();
  document.getElementById("nexus-migration-form").addEventListener("submit", (event) => {
    event.preventDefault();
    runNexusMigrationPreflight();
  });
  bindRequiredFieldErrors(nexusMigrationRequiredFields);
  document.getElementById("migration-preflight-button").addEventListener("click", runNexusMigrationPreflight);
  document.getElementById("migration-run-button").addEventListener("click", runNexusMigration);
  document.getElementById("repository-data-migration-form").addEventListener("submit", (event) => {
    event.preventDefault();
    startRepositoryDataMetadataMigration();
  });
  bindRequiredFieldErrors(repositoryDataMigrationRequiredFields);
  document.getElementById("repository-data-migration-start-button").addEventListener("click", startRepositoryDataMetadataMigration);
  document.getElementById("repository-data-migration-metadata-button").addEventListener("click", continueRepositoryDataMetadataMigration);
  document.getElementById("repository-data-migration-packages-button").addEventListener("click", startRepositoryDataPackageMigration);
  document.getElementById("repository-data-migration-retry-failed-button").addEventListener("click", retryRepositoryDataFailedPackages);
  document.getElementById("repository-data-migration-refresh-button").addEventListener("click", loadRepositoryDataMigrationJobs);
}
