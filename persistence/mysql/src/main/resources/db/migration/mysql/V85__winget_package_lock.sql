-- Mutations of one WinGet package (publish, replace, delete and the proxy cache replacement)
-- serialize on a per-package row keyed by repository and the case-normalized identifier, so a
-- concurrent delete-then-insert replacement cannot interleave two version sets, including when
-- the package has no rows yet.
CREATE TABLE IF NOT EXISTS winget_package_lock (
  repository_id BIGINT UNSIGNED NOT NULL,
  package_key VARCHAR(128) NOT NULL,
  PRIMARY KEY (repository_id, package_key),
  CONSTRAINT fk_winget_package_lock_repository
    FOREIGN KEY (repository_id) REFERENCES repository(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
