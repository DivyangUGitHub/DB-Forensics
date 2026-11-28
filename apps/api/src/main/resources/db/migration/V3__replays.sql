-- A replay rebuilds the shape of an incident on synthetic data in a throwaway database. It is never exact.
create table replays (
  id          uuid primary key default gen_random_uuid(),
  org_id      uuid not null references organisations(id),
  incident_id uuid references incidents(id),
  scenario    text not null check (scenario in ('LOCK_CHAIN', 'DEADLOCK', 'SLOW_QUERY')),
  seed        bigint not null,
  params      text not null,
  status      text not null check (status in ('queued', 'running', 'done', 'failed')),
  exact       boolean not null default false,
  created_by  uuid not null references users(id),
  created_at  timestamptz not null default now(),
  started_at  timestamptz,
  finished_at timestamptz,
  result_json text,
  error       text
);
create index on replays (org_id, created_at desc);
