-- A dedicated grant for authenticated system checks. Preserve existing roles and custom privileges.
INSERT INTO security_privilege
  (privilege_id, name, description, type, read_only, properties_json)
VALUES ('nx-metrics-all', 'nx-metrics-all', 'All permissions for Metrics', 'application', true,
        '{"domain": "metrics", "actions": "*"}')
ON CONFLICT DO NOTHING;
