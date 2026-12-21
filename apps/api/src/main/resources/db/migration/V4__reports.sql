-- Root-cause reports: the deterministic engine's output for one incident, stored once and never changed.
-- report_json is canonical JSON, exactly the bytes report_sha256 covers.
create table reports (
  id            uuid primary key,
  org_id        uuid not null references organisations(id),
  incident_id   uuid not null references incidents(id),
  engine        text not null,
  finding_count int  not null,
  created_by    uuid not null references users(id),
  created_at    timestamptz not null default now(),
  report_json   text not null,
  report_sha256 text not null
);
create index on reports (org_id, incident_id, created_at desc);

create function reports_immutable() returns trigger language plpgsql as $$
begin
  raise exception 'reports are immutable';
end $$;
create trigger reports_immutable before update or delete on reports
  for each row execute function reports_immutable();
create trigger reports_no_truncate before truncate on reports
  for each statement execute function reports_immutable();
