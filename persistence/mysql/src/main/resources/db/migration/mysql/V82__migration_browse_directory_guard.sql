-- Acquire one InnoDB primary-key lock per cold directory creation. Slots are
-- populated on demand and reused. No repository or job data needs cleanup.
CREATE TABLE IF NOT EXISTS migration_browse_guard (
    slot SMALLINT UNSIGNED NOT NULL PRIMARY KEY
) ENGINE=InnoDB;
