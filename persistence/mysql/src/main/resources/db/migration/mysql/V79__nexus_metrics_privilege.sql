-- A dedicated grant for authenticated system checks. Preserve existing roles and custom privileges.
INSERT IGNORE INTO security_privilege
  (privilege_id, name, description, type, read_only, properties_json)
VALUES ('nx-metrics-all', 'nx-metrics-all', 'All permissions for Metrics', 'application', 1,
        JSON_OBJECT('domain', 'metrics', 'actions', '*'));
