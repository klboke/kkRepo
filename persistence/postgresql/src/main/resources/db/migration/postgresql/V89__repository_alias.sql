-- Former repository names that keep resolving after a rename. The primary key gives an alias one
-- owner; length and collation match repository.name so both namespaces compare names identically.
CREATE TABLE repository_alias (
  alias VARCHAR(200) NOT NULL,
  repository_id BIGINT NOT NULL,
  created_at TIMESTAMPTZ(3) DEFAULT CURRENT_TIMESTAMP NOT NULL,
  CONSTRAINT pk_repository_alias PRIMARY KEY (alias),
  CONSTRAINT fk_repository_alias_repository FOREIGN KEY (repository_id) REFERENCES repository (id) ON DELETE CASCADE
);

CREATE INDEX idx_repository_alias_repository ON repository_alias (repository_id);
