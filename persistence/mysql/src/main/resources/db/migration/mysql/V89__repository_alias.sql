-- Former repository names that keep resolving after a rename. The primary key gives an alias one
-- owner; length and collation match repository.name so both namespaces compare names identically.
CREATE TABLE IF NOT EXISTS repository_alias (
  alias VARCHAR(200) NOT NULL,
  repository_id BIGINT UNSIGNED NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (alias),
  KEY idx_repository_alias_repository (repository_id),
  CONSTRAINT fk_repository_alias_repository FOREIGN KEY (repository_id) REFERENCES repository (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
