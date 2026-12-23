-- Phase 10: several API replicas share the scheduled collector. A replica collects an instance only after claiming it
-- for the current interval, so each instance is collected once per interval however many replicas run.
alter table db_instances add column collect_claimed_at timestamptz;
