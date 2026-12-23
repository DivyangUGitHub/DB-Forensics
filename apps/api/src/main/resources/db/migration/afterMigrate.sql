-- Runs as the database owner after every Flyway migrate (each API start). Applies DBF_EVIDENCE_RETENTION_DAYS, so the
-- application's own restricted role never decides how long evidence is kept. The cast refuses anything but an integer.
update evidence_policy
set retention_days = '${evidenceRetentionDays}'::int, updated_at = now()
where retention_days <> '${evidenceRetentionDays}'::int;
