-- NULL retains unrestricted source eligibility for existing anonymous accounts.
ALTER TABLE security_anonymous_config ADD COLUMN allowed_sources_json JSONB NULL;
